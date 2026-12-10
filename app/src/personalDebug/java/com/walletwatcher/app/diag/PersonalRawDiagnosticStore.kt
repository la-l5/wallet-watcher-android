package com.walletwatcher.app.diag

import com.walletwatcher.app.core.SecureKeyCipher
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PersonalDiagRecord(
    val id: String = UUID.randomUUID().toString().take(12),
    val timestampMs: Long,
    val kind: String,
    val sourceRole: String,
    val pkg: String,
    val decision: String,
    val reasonCode: String,
    val hasRawBody: Boolean,
    val title: String = "",
    val content: String = "",
    val lines: List<String> = emptyList(),
    val meta: Map<String, String> = emptyMap()
)

data class EphemeralUnknownCandidate(
    val id: String = UUID.randomUUID().toString().take(10),
    val timestampMs: Long,
    val pkg: String,
    val appName: String,
    val sourceRole: String,
    val title: String,
    val content: String,
    val lines: List<String>,
    val decision: String
)

data class PersonalDiagStatusSnapshot(
    val samplingActive: Boolean,
    val recordCount: Int,
    val rawBodyCount: Int,
    val unknownCandidateCount: Int,
    val clearWaterlineMs: Long
)

data class ExitReasonSample(
    val timestampMs: Long,
    val reasonCode: String
)

/**
 * Local-only encrypted rolling diagnostic store for `personalDebug`.
 * - Persists strictly under `noBackupFilesDir/personal_diag` (never backed up, never synced to cloud).
 * - Encrypts `records.enc` via AndroidKeyStore AES-256-GCM (injectable [SecureKeyCipher] for JVM tests).
 * - Enforces 7-day TTL, max record count, and max byte size on startup, read, and write.
 * - Uses a single-writer bounded async queue so production paths never block and failures only drop tail.
 * - Enforces monotonic [clearEpoch] barrier and persisted [clearWaterlineMs] so cleared records and
 *   pre-clear OS exit reasons never resurrect after process restart.
 */
class PersonalRawDiagnosticStore(
    private val storageDir: File,
    private val cipher: SecureKeyCipher,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val fileDeleter: (File) -> Boolean = { f -> !f.exists() || f.delete() }
) {
    private val stateLock = Any()
    private val clearEpoch = AtomicLong(1L)
    private var contentRevision: Long = 0L
    private val pausedFlag = AtomicBoolean(false) // Default ON in personalDebug!
    private val recordsCache = ArrayDeque<PersonalDiagRecord>()
    private val ephemeralUnknowns = ArrayDeque<EphemeralUnknownCandidate>()
    private val recordedExitTimestamps = LinkedHashSet<Long>()
    private var clearWaterlineMs: Long = 0L

    private val pendingDataTasks = java.util.concurrent.atomic.AtomicInteger(0)

    private val writerExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        { r -> Thread(r, "ww-personal-diag-writer").apply { isDaemon = true } }
    )

    private val recordsFile: File get() = File(storageDir, RECORDS_FILE_NAME)
    private val recordsTmpFile: File get() = File(storageDir, "$RECORDS_FILE_NAME.tmp")
    private val stateFile: File get() = File(storageDir, STATE_FILE_NAME)
    private val stateTmpFile: File get() = File(storageDir, "$STATE_FILE_NAME.tmp")

    init {
        loadFromDiskSynchronously()
    }

    fun isSamplingActive(): Boolean = !pausedFlag.get()

    fun currentClearEpoch(): Long = clearEpoch.get()

    fun setPaused(paused: Boolean): Boolean {
        pausedFlag.set(paused)
        val epoch = clearEpoch.get()
        val latch = CountDownLatch(1)
        var ok = false
        val submitted = submitBarrierTask {
            try {
                if (clearEpoch.get() == epoch) {
                    ok = persistStateLockedOnWriter()
                }
            } finally {
                latch.countDown()
            }
        }
        if (!submitted) return false
        runCatching { latch.await(3L, TimeUnit.SECONDS) }
        return ok
    }

    fun getStatusSnapshot(): PersonalDiagStatusSnapshot {
        val now = nowProvider()
        val (snap, pruned, epoch) = synchronized(stateLock) {
            val removed = pruneMemoryLocked(now)
            val s = PersonalDiagStatusSnapshot(
                samplingActive = !pausedFlag.get(),
                recordCount = recordsCache.size,
                rawBodyCount = recordsCache.count { it.hasRawBody },
                unknownCandidateCount = ephemeralUnknowns.size,
                clearWaterlineMs = clearWaterlineMs
            )
            Triple(s, removed, clearEpoch.get())
        }
        if (pruned) {
            scheduleDiskConvergence(epoch)
        }
        return snap
    }

    fun listRecordsSnapshot(): List<PersonalDiagRecord> {
        val now = nowProvider()
        val (list, pruned, epoch) = synchronized(stateLock) {
            val removed = pruneMemoryLocked(now)
            Triple(recordsCache.toList(), removed, clearEpoch.get())
        }
        if (pruned) {
            scheduleDiskConvergence(epoch)
        }
        return list
    }

    fun listEphemeralUnknowns(): List<EphemeralUnknownCandidate> = synchronized(stateLock) {
        ephemeralUnknowns.toList().reversed()
    }

    fun enqueueRecord(record: PersonalDiagRecord) {
        if (pausedFlag.get()) return
        val bounded = clipRecord(record)
        val epochAtSubmit = clearEpoch.get()
        submitBoundedDataTask {
            if (clearEpoch.get() != epochAtSubmit || pausedFlag.get()) return@submitBoundedDataTask
            val now = nowProvider()
            val (snapshotToPersist, revAtPersist) = synchronized(stateLock) {
                if (clearEpoch.get() != epochAtSubmit || pausedFlag.get()) return@submitBoundedDataTask
                if (bounded.timestampMs < clearWaterlineMs) return@submitBoundedDataTask
                recordsCache.addLast(bounded)
                contentRevision++
                pruneMemoryLocked(now)
                recordsCache.toList() to contentRevision
            }
            if (clearEpoch.get() != epochAtSubmit) return@submitBoundedDataTask
            runCatching { persistRecordsAtomicOnWriter(snapshotToPersist, epochAtSubmit, revAtPersist) }
        }
    }

    fun offerEphemeralUnknown(candidate: EphemeralUnknownCandidate) {
        if (pausedFlag.get()) return
        val clipped = candidate.copy(
            title = candidate.title.take(MAX_FIELD_CHARS),
            content = candidate.content.take(MAX_FIELD_CHARS),
            lines = candidate.lines.take(MAX_LINES).map { it.take(MAX_LINE_CHARS) }
        )
        synchronized(stateLock) {
            if (clipped.timestampMs < clearWaterlineMs) return
            ephemeralUnknowns.addLast(clipped)
            while (ephemeralUnknowns.size > MAX_EPHEMERAL_UNKNOWNS) {
                ephemeralUnknowns.removeFirst()
            }
        }
    }

    /**
     * Explicit 1-tap user save of a single chosen unknown-source item from RAM into the encrypted store.
     * Atomically binds the picked candidate to [clearEpoch] inside [stateLock] and re-verifies both
     * epoch and [clearWaterlineMs] on the writer before committing so clearAll() races can never resurrect it.
     */
    fun saveSingleUnknownCandidate(
        candidateId: String,
        beforeWriterSubmitHook: (() -> Unit)? = null
    ): Boolean {
        val (picked, epochAtPick) = synchronized(stateLock) {
            val found = ephemeralUnknowns.firstOrNull { it.id == candidateId } ?: return false
            if (found.timestampMs < clearWaterlineMs) {
                ephemeralUnknowns.remove(found)
                return false
            }
            ephemeralUnknowns.remove(found)
            found to clearEpoch.get()
        }
        beforeWriterSubmitHook?.invoke()
        val record = clipRecord(
            PersonalDiagRecord(
                timestampMs = picked.timestampMs,
                kind = "UNKNOWN_USER_SAVED",
                sourceRole = picked.sourceRole,
                pkg = picked.pkg,
                decision = picked.decision,
                reasonCode = "USER_EXPLICIT_SINGLE_SAVE",
                hasRawBody = true,
                title = picked.title,
                content = picked.content,
                lines = picked.lines,
                meta = mapOf("appName" to picked.appName.take(40))
            )
        )
        val latch = CountDownLatch(1)
        var saved = false
        val submitted = submitBarrierTask {
            try {
                if (clearEpoch.get() != epochAtPick) return@submitBarrierTask
                val now = nowProvider()
                val (snapshot, revAtPersist) = synchronized(stateLock) {
                    if (clearEpoch.get() != epochAtPick || record.timestampMs < clearWaterlineMs) {
                        return@synchronized null
                    }
                    recordsCache.addLast(record)
                    contentRevision++
                    pruneMemoryLocked(now)
                    recordsCache.toList() to contentRevision
                } ?: return@submitBarrierTask
                saved = persistRecordsAtomicOnWriter(snapshot, epochAtPick, revAtPersist)
            } finally {
                latch.countDown()
            }
        }
        if (!submitted) return false
        runCatching { latch.await(4L, TimeUnit.SECONDS) }
        return saved
    }

    fun recordExitReasons(samples: List<ExitReasonSample>) {
        if (samples.isEmpty() || pausedFlag.get()) return
        val epochAtSubmit = clearEpoch.get()
        submitBoundedDataTask {
            if (clearEpoch.get() != epochAtSubmit || pausedFlag.get()) return@submitBoundedDataTask
            val now = nowProvider()
            val pairToPersist: Pair<List<PersonalDiagRecord>, Long>? = synchronized(stateLock) {
                if (clearEpoch.get() != epochAtSubmit || pausedFlag.get()) return@submitBoundedDataTask
                var added = false
                for (sample in samples.sortedBy { it.timestampMs }) {
                    if (sample.timestampMs <= clearWaterlineMs) continue
                    if (sample.timestampMs in recordedExitTimestamps) continue
                    recordedExitTimestamps.add(sample.timestampMs)
                    recordsCache.addLast(
                        PersonalDiagRecord(
                            timestampMs = sample.timestampMs,
                            kind = "OS_EXIT",
                            sourceRole = "SYSTEM",
                            pkg = "system",
                            decision = "EXIT",
                            reasonCode = sample.reasonCode.take(48),
                            hasRawBody = false
                        )
                    )
                    added = true
                }
                if (!added) {
                    null
                } else {
                    contentRevision++
                    pruneMemoryLocked(now)
                    recordsCache.toList() to contentRevision
                }
            }
            if (pairToPersist != null && clearEpoch.get() == epochAtSubmit) {
                runCatching { persistRecordsAtomicOnWriter(pairToPersist.first, epochAtSubmit, pairToPersist.second) }
            }
        }
    }

    /**
     * Synchronous epoch-barrier purge:
     * 1. Advances [clearEpoch] immediately so queued pre-clear writes become no-ops.
     * 2. Clears RAM caches and RAM-only unknown candidates.
     * 3. Serially purges disk files and persists monotonic [clearWaterlineMs] on the writer thread.
     * 4. Waits for disk confirmation before returning; returns false on any purge/persist failure.
     */
    fun clearAll(
        nowMs: Long = nowProvider(),
        afterStateClearedHook: (() -> Unit)? = null
    ): Boolean {
        val latch = CountDownLatch(1)
        var confirmed = false
        val targetEpoch: Long
        val submitted: Boolean
        synchronized(stateLock) {
            targetEpoch = clearEpoch.incrementAndGet()
            recordsCache.clear()
            ephemeralUnknowns.clear()
            recordedExitTimestamps.clear()
            contentRevision++
            clearWaterlineMs = maxOf(clearWaterlineMs, nowMs)
            // Submit clear barrier BEFORE releasing stateLock so epoch advance, RAM clear,
            // and barrier ordering are strictly serialized.
            submitted = submitBarrierTask {
                try {
                    if (clearEpoch.get() < targetEpoch) return@submitBarrierTask
                    val delRec = runCatching { fileDeleter(recordsFile) }.getOrDefault(false)
                    val delTmp = runCatching { fileDeleter(recordsTmpFile) }.getOrDefault(false)
                    val stateOk = persistStateLockedOnWriter()
                    // If a newer post-clear record already entered RAM concurrently, re-persist it
                    // atomically so deleting the pre-clear file can never drop post-clear records.
                    val postClearResync = synchronized(stateLock) {
                        if (recordsCache.isNotEmpty()) {
                            Triple(recordsCache.toList(), clearEpoch.get(), contentRevision)
                        } else {
                            null
                        }
                    }
                    val resyncOk = if (postClearResync != null) {
                        persistRecordsAtomicOnWriter(
                            postClearResync.first,
                            postClearResync.second,
                            postClearResync.third
                        )
                    } else {
                        !recordsFile.exists()
                    }
                    confirmed = delRec && delTmp && stateOk && resyncOk
                } finally {
                    latch.countDown()
                }
            }
        }
        afterStateClearedHook?.invoke()
        if (!submitted) return false
        val completed = runCatching { latch.await(5L, TimeUnit.SECONDS) }.getOrDefault(false)
        return completed && confirmed
    }

    /**
     * Flushes all currently queued tasks (for deterministic unit tests and clean export).
     */
    fun flushPending(timeoutMs: Long = 3_000L): Boolean {
        val latch = CountDownLatch(1)
        val submitted = submitBarrierTask { latch.countDown() }
        if (!submitted) return false
        return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    fun shutdown() {
        runCatching { writerExecutor.shutdownNow() }
    }

    fun exportAllAsText(): String {
        if (!flushPending(3_000L)) {
            throw IllegalStateException("诊断写入队列繁忙，导出前同步超时，请稍后重试")
        }
        val snapshot = listRecordsSnapshot()
        val status = getStatusSnapshot()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return buildString {
            appendLine("=== Wallet Watcher personalDebug 本地原文诊断日志 ===")
            appendLine("声明：仅限个人本地调试包（personalDebug），严禁原样提交至公开仓库或测试用例。")
            appendLine("状态：samplingActive=${status.samplingActive} records=${status.recordCount} rawBodyRecords=${status.rawBodyCount} clearWaterlineMs=${status.clearWaterlineMs}")
            appendLine()
            if (snapshot.isEmpty()) {
                appendLine("(暂无记录)")
            } else {
                for (r in snapshot) {
                    val ts = fmt.format(Date(r.timestampMs))
                    val metaStr = if (r.meta.isEmpty()) "" else " " + r.meta.entries.joinToString(" ") { "${it.key}=${it.value}" }
                    appendLine("[$ts] kind=${r.kind} role=${r.sourceRole} pkg=${r.pkg} decision=${r.decision} reason=${r.reasonCode} hasRaw=${r.hasRawBody}$metaStr")
                    if (r.hasRawBody) {
                        if (r.title.isNotEmpty()) appendLine("  title: ${r.title}")
                        if (r.content.isNotEmpty()) appendLine("  content: ${r.content}")
                        if (r.lines.isNotEmpty()) {
                            appendLine("  lines(${r.lines.size}):")
                            r.lines.forEachIndexed { idx, line ->
                                appendLine("    [$idx] $line")
                            }
                        }
                    }
                }
            }
        }.trimEnd()
    }

    private fun submitBoundedDataTask(task: () -> Unit) {
        if (pendingDataTasks.incrementAndGet() > MAX_PENDING_QUEUE) {
            pendingDataTasks.decrementAndGet()
            return
        }
        try {
            writerExecutor.execute {
                try {
                    task()
                } finally {
                    pendingDataTasks.decrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
            pendingDataTasks.decrementAndGet()
        }
    }

    /**
     * Control/barrier tasks (clearAll, setPaused, saveSingleUnknownCandidate, flushPending) are never
     * blocked by data-queue saturation and NEVER drop queued tasks from other callers.
     */
    private fun submitBarrierTask(task: () -> Unit): Boolean {
        return runCatching { writerExecutor.execute(task) }.isSuccess
    }

    private fun loadFromDiskSynchronously() {
        val now = nowProvider()
        runCatching {
            if (stateFile.isFile) {
                val obj = JSONObject(stateFile.readText(Charsets.UTF_8))
                pausedFlag.set(obj.optBoolean("paused", false))
                val wl = obj.optLong("clearWaterlineMs", 0L)
                synchronized(stateLock) {
                    clearWaterlineMs = maxOf(clearWaterlineMs, wl)
                }
            }
        }
        val loaded = runCatching {
            if (!recordsFile.isFile || recordsFile.length() <= 0L || recordsFile.length() > maxBytes * 2L) {
                emptyList()
            } else {
                val encrypted = recordsFile.readBytes()
                val plain = cipher.decrypt(encrypted, AAD_BYTES)
                parseRecordsJson(String(plain, Charsets.UTF_8))
            }
        }.getOrElse {
            // Corrupted or undecryptable file: fail cleanly and drop unreadable records without crashing app
            runCatching { fileDeleter(recordsFile) }
            emptyList()
        }

        val prunedChanged: Boolean
        val postPrune: List<PersonalDiagRecord>
        synchronized(stateLock) {
            recordsCache.clear()
            recordedExitTimestamps.clear()
            for (r in loaded) {
                if (r.timestampMs < clearWaterlineMs) continue
                recordsCache.addLast(r)
                if (r.kind == "OS_EXIT") {
                    recordedExitTimestamps.add(r.timestampMs)
                }
            }
            val before = recordsCache.size
            pruneMemoryLocked(now)
            prunedChanged = recordsCache.size != loaded.size || before != loaded.size
            postPrune = recordsCache.toList()
        }
        if (prunedChanged && recordsFile.exists()) {
            val epoch = clearEpoch.get()
            if (postPrune.isEmpty()) {
                runCatching { fileDeleter(recordsFile) }
            } else {
                runCatching { persistRecordsAtomicOnWriter(postPrune, epoch) }
            }
        }
    }

    /**
     * Test-only helper to block the single writer thread deterministically with a latch.
     */
    internal fun submitWriterBlockForTest(onEntered: () -> Unit, releaseLatch: CountDownLatch) {
        writerExecutor.execute {
            onEntered()
            runCatching { releaseLatch.await(5L, TimeUnit.SECONDS) }
        }
    }

    private fun scheduleDiskConvergence(expectedEpoch: Long) {
        try {
            writerExecutor.execute {
                if (clearEpoch.get() != expectedEpoch) return@execute
                val (currentSnapshot, currentRev) = synchronized(stateLock) {
                    if (clearEpoch.get() != expectedEpoch) return@execute
                    pruneMemoryLocked(nowProvider())
                    recordsCache.toList() to contentRevision
                }
                if (clearEpoch.get() != expectedEpoch) return@execute
                if (currentSnapshot.isEmpty()) {
                    if (recordsFile.exists()) {
                        runCatching { fileDeleter(recordsFile) }
                    }
                } else {
                    runCatching { persistRecordsAtomicOnWriter(currentSnapshot, expectedEpoch, currentRev) }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Queue full: next write will converge
        }
    }

    private fun pruneMemoryLocked(nowMs: Long): Boolean {
        val cutoff = nowMs - maxAgeMs
        val sizeBefore = recordsCache.size
        // Prune ALL expired records regardless of insertion order (out-of-order late events at tail included).
        val it = recordsCache.iterator()
        while (it.hasNext()) {
            val r = it.next()
            if (r.timestampMs < cutoff || r.timestampMs < clearWaterlineMs) {
                it.remove()
            }
        }
        while (recordsCache.size > maxRecords) {
            recordsCache.removeFirst()
        }
        var approxBytes = recordsCache.sumOf { estimateRecordBytes(it) }
        while (recordsCache.size > 1 && approxBytes > maxBytes) {
            val removed = recordsCache.removeFirst()
            approxBytes -= estimateRecordBytes(removed)
        }
        return recordsCache.size != sizeBefore
    }

    private fun estimateRecordBytes(r: PersonalDiagRecord): Int {
        var total = 180 + r.pkg.length + r.decision.length + r.reasonCode.length +
            r.title.length * 3 + r.content.length * 3
        for (l in r.lines) total += l.length * 3 + 6
        for ((k, v) in r.meta) total += (k.length + v.length) * 3 + 8
        return total
    }

    private fun clipRecord(r: PersonalDiagRecord): PersonalDiagRecord {
        return if (!r.hasRawBody) {
            r.copy(
                title = "",
                content = "",
                lines = emptyList(),
                meta = r.meta.entries.take(12).associate { it.key.take(32) to it.value.take(96) }
            )
        } else {
            r.copy(
                title = r.title.take(MAX_FIELD_CHARS),
                content = r.content.take(MAX_FIELD_CHARS),
                lines = r.lines.take(MAX_LINES).map { it.take(MAX_LINE_CHARS) },
                meta = r.meta.entries.take(12).associate { it.key.take(32) to it.value.take(96) }
            )
        }
    }

    private fun persistStateLockedOnWriter(): Boolean {
        return runCatching {
            if (!storageDir.exists()) storageDir.mkdirs()
            val wl = synchronized(stateLock) { clearWaterlineMs }
            val json = JSONObject().apply {
                put("paused", pausedFlag.get())
                put("clearWaterlineMs", wl)
            }.toString()
            writeAtomic(stateTmpFile, stateFile, json.toByteArray(Charsets.UTF_8))
        }.getOrDefault(false)
    }

    private fun persistRecordsAtomicOnWriter(
        records: List<PersonalDiagRecord>,
        expectedEpoch: Long,
        expectedRevision: Long = Long.MIN_VALUE
    ): Boolean {
        if (clearEpoch.get() != expectedEpoch) return false
        return runCatching {
            if (!storageDir.exists()) storageDir.mkdirs()
            val working = ArrayList(records)
            var encrypted = cipher.encrypt(serializeRecordsJson(working).toByteArray(Charsets.UTF_8), AAD_BYTES)
            // Enforce exact encrypted byte ceiling (handles heavy JSON escaping / UTF-8 expansion accurately)
            while (encrypted.size > maxBytes && working.size > 1) {
                val dropCount = (working.size / 4).coerceAtLeast(1)
                repeat(dropCount) { if (working.size > 1) working.removeAt(0) }
                encrypted = cipher.encrypt(serializeRecordsJson(working).toByteArray(Charsets.UTF_8), AAD_BYTES)
            }
            if (working.size != records.size) {
                synchronized(stateLock) {
                    if (clearEpoch.get() == expectedEpoch &&
                        (expectedRevision == Long.MIN_VALUE || contentRevision == expectedRevision)
                    ) {
                        recordsCache.clear()
                        recordsCache.addAll(working)
                    }
                }
            }
            if (clearEpoch.get() != expectedEpoch) return false
            writeAtomic(recordsTmpFile, recordsFile, encrypted)
        }.getOrDefault(false)
    }

    private fun writeAtomic(tmp: File, target: File, bytes: ByteArray): Boolean {
        tmp.writeBytes(bytes)
        val tmpPath = tmp.toPath()
        val targetPath = target.toPath()
        return try {
            try {
                java.nio.file.Files.move(
                    tmpPath,
                    targetPath,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    tmpPath,
                    targetPath,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }
            true
        } catch (_: Exception) {
            // Never delete target before replacement succeeds; clean up tmp only.
            runCatching { tmp.delete() }
            false
        }
    }

    private fun serializeRecordsJson(records: List<PersonalDiagRecord>): String {
        val arr = JSONArray()
        for (r in records) {
            val obj = JSONObject().apply {
                put("id", r.id)
                put("ts", r.timestampMs)
                put("kind", r.kind)
                put("role", r.sourceRole)
                put("pkg", r.pkg)
                put("dec", r.decision)
                put("reason", r.reasonCode)
                put("raw", r.hasRawBody)
                if (r.hasRawBody) {
                    if (r.title.isNotEmpty()) put("title", r.title)
                    if (r.content.isNotEmpty()) put("content", r.content)
                    if (r.lines.isNotEmpty()) {
                        val la = JSONArray()
                        r.lines.forEach { la.put(it) }
                        put("lines", la)
                    }
                }
                if (r.meta.isNotEmpty()) {
                    val mo = JSONObject()
                    for ((k, v) in r.meta) mo.put(k, v)
                    put("meta", mo)
                }
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun parseRecordsJson(json: String): List<PersonalDiagRecord> {
        val arr = JSONArray(json)
        val out = ArrayList<PersonalDiagRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val hasRaw = obj.optBoolean("raw", false)
            val lines = if (hasRaw) {
                val la = obj.optJSONArray("lines")
                if (la != null) {
                    (0 until la.length()).map { la.optString(it) }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }
            val meta = LinkedHashMap<String, String>()
            val mo = obj.optJSONObject("meta")
            if (mo != null) {
                val keys = mo.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    meta[k] = mo.optString(k)
                }
            }
            out.add(
                PersonalDiagRecord(
                    id = obj.optString("id", UUID.randomUUID().toString().take(12)),
                    timestampMs = obj.optLong("ts", 0L),
                    kind = obj.optString("kind", "EVENT"),
                    sourceRole = obj.optString("role", "UNKNOWN"),
                    pkg = obj.optString("pkg", ""),
                    decision = obj.optString("dec", ""),
                    reasonCode = obj.optString("reason", ""),
                    hasRawBody = hasRaw,
                    title = if (hasRaw) obj.optString("title", "") else "",
                    content = if (hasRaw) obj.optString("content", "") else "",
                    lines = lines,
                    meta = meta
                )
            )
        }
        return out
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 7L * 24L * 3600L * 1000L
        const val DEFAULT_MAX_RECORDS = 2000
        const val DEFAULT_MAX_BYTES = 4 * 1024 * 1024
        private const val MAX_PENDING_QUEUE = 256
        private const val MAX_EPHEMERAL_UNKNOWNS = 10
        private const val MAX_FIELD_CHARS = 1000
        private const val MAX_LINES = 60
        private const val MAX_LINE_CHARS = 160
        private const val RECORDS_FILE_NAME = "records.enc"
        private const val STATE_FILE_NAME = "state.json"
        private val AAD_BYTES = "ww-personal-diag-v1".toByteArray(Charsets.UTF_8)
    }
}

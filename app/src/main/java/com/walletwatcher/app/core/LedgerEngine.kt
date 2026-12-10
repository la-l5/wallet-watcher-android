package com.walletwatcher.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.max

sealed class EditTransactionResult {
    data class Updated(
        val transaction: Transaction,
        val change: TransactionChange,
        val ruleSaved: Boolean
    ) : EditTransactionResult()

    data class RuleOnlySaved(val transaction: Transaction) : EditTransactionResult()
    object NoChange : EditTransactionResult()
    object RevisionConflict : EditTransactionResult()
    object NotFound : EditTransactionResult()
}

class LedgerEngine(
    val store: LedgerStore,
    private val isNetworkAvailable: () -> Boolean = { true },
    var dedupWindowMs: Long = 10_000L,
    var mirrorWindowMs: Long = 180_000L,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val parse: ((AiConfig, UserProfile, MergedPayload) -> AiParseResult)? = null,
    private val forceLocalOnly: Boolean = false,
    private val creditRepaymentPolicyProvider: () -> CreditRepaymentPolicy = { CreditRepaymentPolicy.IGNORE_AS_INTERNAL },
    private val cloudAiStore: SecureCloudAiStore? = null,
    private val autoMergeHighConfidenceProvider: () -> Boolean = { false },
    private val gatekeeperEvaluator: (
        SecureCloudAiStore,
        String,
        GatekeeperOutboundProjection,
        TxDirection,
        UserProfile,
        () -> Boolean,
        ((() -> Unit) -> Unit)?
    ) -> GatekeeperResult = DeepSeekGatekeeperClient::evaluateForQueue,
    private val diagnosticLogs: DiagnosticLogBuffer? = null,
    private val personalDiag: PersonalDiagnosticSink = NoOpPersonalDiagnosticSink
) {
    private sealed class DeferredEvent {
        data class Notif(val raw: RawNotification) : DeferredEvent()
        data class Screen(val capture: ScreenBillCapture) : DeferredEvent()
    }

    private sealed class MergeBoundaryLookup {
        data class ExactMatch(
            val boundaryOpId: String,
            val parentBoundaryOpId: String?,
            val prevPrimary: Transaction,
            val prevIncoming: Transaction,
            val restoredLinks: List<TransactionSourceLink>,
            val expectedIncomingStatus: String, // "ABSENT" or "REVERTED"
            val expectedIncomingRev: Int?
        ) : MergeBoundaryLookup()
        object PostMergeModified : MergeBoundaryLookup()
        object NoBoundaryMerge : MergeBoundaryLookup()
    }

    private data class CausalBoundaryAuth(
        val boundaryOpId: String,
        val parentBoundaryOpId: String?,
        val primaryTxId: String,
        val incomingTxId: String,
        val authorizedPrimaryRev: Int,
        val expectedIncomingStatus: String,
        val expectedIncomingRev: Int?,
        val mergeChange: TransactionChange,
        val mergeInverse: JSONObject
    )

    private data class SingleBankSourceEvidence(
        val source: TransactionSource,
        val role: ChannelRole,
        val canonicalBank: String,
        val cardTail: String,
        val eventTimeMs: Long,
        val balanceMinor: Long?
    )

    private enum class BackfillResult {
        ALREADY_EXISTS,
        BACKFILLED,
        AMBIGUOUS,
        NO_MATCH
    }

    private data class SmsExactDedupKey(
        val appPackage: String,
        val notificationId: String,
        val normTitle: String,
        val normContent: String
    )

    private data class RecentSmsShapeMeta(
        val appPackage: String,
        val notificationId: String,
        val fromSummary: Boolean,
        val notifWhenMs: Long,
        val notifGroupKeyHash: String,
        val amountMinor: Long?,
        val currency: String,
        val observedAtMs: Long
    )

    private enum class BufferEnqueueOutcome {
        FILTERED,
        DURABLE,
        FAILED
    }

    private class QueueLease(val queueId: String) {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val abortRef = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)

        fun registerAbort(fn: () -> Unit) {
            abortRef.set(fn)
            if (cancelled.get()) {
                abortRef.getAndSet(null)?.let { runCatching { it() } }
            }
        }

        fun cancelAndAbort() {
            cancelled.set(true)
            abortRef.getAndSet(null)?.let { runCatching { it() } }
        }
    }

    // Strict lock hierarchy: restoreBarrierLock -> replayLock -> finalizeLock -> bufferLock
    private val restoreBarrierLock = Any()
    private val replayLock = Any()
    private val finalizeLock = Any()
    private val bufferLock = Any()
    private val ledgerEpoch = java.util.concurrent.atomic.AtomicLong(1L)
    private val summaryUnpackSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeQueueLeases = java.util.concurrent.ConcurrentHashMap<String, QueueLease>()
    private val buffers = LinkedHashMap<String, BufferedGroup>()
    private val delivered = LinkedHashMap<Pair<String, String>, Pair<Long, Pair<String, String>>>()
    private val smsExactDedupCache = LinkedHashMap<SmsExactDedupKey, Long>()
    private val recentSmsShapeCache = ArrayDeque<RecentSmsShapeMeta>()
    private var lastSmsShapeDiagAtMs: Long = Long.MIN_VALUE / 2
    private var smsShapeDiagCount: Int = 0
    private val deferredDuringRestore = mutableListOf<DeferredEvent>()
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()
    private val restoreGateListeners = CopyOnWriteArrayList<(RestoreGateState) -> Unit>()
    @Volatile
    private var restoreGateState: RestoreGateState = RestoreGateState(open = true, gateSeq = 1L, clearEpoch = 1L)

    fun currentLedgerEpoch(): Long = ledgerEpoch.get()

    fun currentRestoreGateState(): RestoreGateState = synchronized(bufferLock) { restoreGateState }

    /**
     * Subscribes to replayable restore gate transitions and immediately returns the current
     * [RestoreGateState] so callers can close the race between DEFERRED and listener registration.
     */
    fun addRestoreGateListener(listener: (RestoreGateState) -> Unit): RestoreGateState {
        restoreGateListeners.add(listener)
        return currentRestoreGateState()
    }

    fun removeRestoreGateListener(listener: (RestoreGateState) -> Unit) {
        restoreGateListeners.remove(listener)
    }

    private fun publishRestoreGateState(state: RestoreGateState) {
        for (l in restoreGateListeners) {
            runCatching { l(state) }
        }
    }

    fun abortAllQueueGatekeeperCalls() {
        for (lease in activeQueueLeases.values.toList()) {
            lease.cancelAndAbort()
        }
    }

    @Volatile
    private var restoring: Boolean = false

    @Volatile
    var profile: UserProfile = store.loadProfile()
        private set

    private fun effectiveAiConfig(config: AiConfig): AiConfig =
        if (forceLocalOnly) config.copy(mode = AiConfig.MODE_LOCAL) else config

    @Volatile
    var aiConfig: AiConfig = effectiveAiConfig(store.loadAiConfig())
        private set

    fun addOnChangeListener(listener: () -> Unit) {
        changeListeners.add(listener)
    }

    fun removeOnChangeListener(listener: () -> Unit) {
        changeListeners.remove(listener)
    }

    private fun notifyChanged() {
        for (l in changeListeners) {
            runCatching { l() }
        }
    }

    fun updateProfile(newProfile: UserProfile) {
        profile = newProfile
        store.saveProfile(newProfile)
        store.addLog("CONFIG", "已更新本地自己人档案（仅保存在此设备）")
        notifyChanged()
    }

    fun updateAiConfig(newConfig: AiConfig, persistConfig: AiConfig = newConfig) {
        val applied = effectiveAiConfig(newConfig)
        aiConfig = applied
        store.saveAiConfig(persistConfig)
        store.addLog("CONFIG", "AI 引擎已更新为：${applied.displayLabel}")
        notifyChanged()
    }

    /**
     * Pauses ingestion, flushing, and queue replay while an atomic database restore executes.
     * Events arriving mid-restore preserve their original type and are ALWAYS replayed after the
     * restore outcome is settled (both on success and on failure/rollback).
     */
    fun <T> withRestoreBarrier(block: () -> T): T {
        val pendingAfterRestore: List<DeferredEvent>
        var result: T? = null
        var failure: Throwable? = null
        // Serialize concurrent restores from gate-close through lock-free abort, DB swap, and gate-reopen
        // under dedicated top-level restoreBarrierLock (never acquired by queue commits or ingestion).
        synchronized(restoreBarrierLock) {
            // 1. Atomically close the restore gate and advance ledgerEpoch under finalizeLock -> bufferLock
            //    so no concurrent queue snapshot can observe the new epoch with pre-restore items.
            val closedGateState: RestoreGateState
            synchronized(finalizeLock) {
                closedGateState = synchronized(bufferLock) {
                    restoring = true
                    val next = restoreGateState.copy(open = false, gateSeq = restoreGateState.gateSeq + 1L)
                    restoreGateState = next
                    next
                }
                ledgerEpoch.incrementAndGet()
            }
            publishRestoreGateState(closedGateState)
            var capturedDeferred: List<DeferredEvent> = emptyList()
            var reopenedGateState: RestoreGateState? = null
            try {
                // 2. Abort all in-flight queue gatekeeper HTTP calls OUTSIDE queue locks while restoring remains true.
                abortAllQueueGatekeeperCalls()
                // 3. Execute restore and buffer cleanup under strict lock hierarchy (replayLock -> finalizeLock -> bufferLock).
                synchronized(replayLock) {
                    synchronized(finalizeLock) {
                        try {
                            result = block()
                            synchronized(bufferLock) {
                                buffers.clear()
                                delivered.clear()
                                smsExactDedupCache.clear()
                                recentSmsShapeCache.clear()
                            }
                            profile = store.loadProfile()
                            aiConfig = effectiveAiConfig(store.loadAiConfig())
                            // Advance epoch once more after restore settles before reopening the gate
                            ledgerEpoch.incrementAndGet()
                        } catch (t: Throwable) {
                            failure = t
                        } finally {
                            synchronized(bufferLock) {
                                restoring = false
                                val next = restoreGateState.copy(open = true, gateSeq = restoreGateState.gateSeq + 1L)
                                restoreGateState = next
                                reopenedGateState = next
                                capturedDeferred = deferredDuringRestore.toList()
                                deferredDuringRestore.clear()
                            }
                        }
                    }
                }
            } finally {
                // Safety net if abortAllQueueGatekeeperCalls() ever threw unexpectedly before entering inner finally
                synchronized(finalizeLock) {
                    synchronized(bufferLock) {
                        if (restoring) {
                            restoring = false
                            val next = restoreGateState.copy(open = true, gateSeq = restoreGateState.gateSeq + 1L)
                            restoreGateState = next
                            reopenedGateState = next
                            capturedDeferred = deferredDuringRestore.toList()
                            deferredDuringRestore.clear()
                        }
                    }
                }
            }
            pendingAfterRestore = capturedDeferred
            reopenedGateState?.let { publishRestoreGateState(it) }
        }
        var failedReplays = 0
        var lastReplayError: String? = null
        for (ev in pendingAfterRestore) {
            val replayRes = runCatching {
                when (ev) {
                    is DeferredEvent.Notif -> {
                        val ack = ingestNotification(ev.raw, deferOnRestore = false)
                        if (ack == IngestAck.FAILED || ack == IngestAck.DEFERRED) {
                            failedReplays++
                            lastReplayError = "IngestAck.${ack.name}"
                        }
                    }
                    is DeferredEvent.Screen -> ingestScreenCapture(ev.capture)
                }
            }
            if (replayRes.isFailure) {
                failedReplays++
                lastReplayError = replayRes.exceptionOrNull()?.javaClass?.simpleName ?: "UnknownError"
            }
        }
        if (failedReplays > 0) {
            runCatching {
                store.addLog(
                    "RESTORE_REPLAY_ERR",
                    "恢复屏障结束后有 $failedReplays 条延迟事件重放失败（最后异常：$lastReplayError）"
                )
            }
        }
        notifyChanged()
        if (personalDiag.isSamplingActive()) {
            personalDiag.onServiceLifecycle("LEDGER", "RESTORE_BARRIER_DONE")
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /**
     * Atomically verifies [expectedClearEpoch] and restore gate status under the same
     * `finalizeLock -> bufferLock` boundary shared by [clearAllData] and [withRestoreBarrier],
     * then strictly persists a visible `NOTIFY_GAP` audit entry.
     */
    fun recordNotificationOverflowGap(
        reason: String,
        droppedCount: Int,
        expectedClearEpoch: Long
    ): IngestAck {
        if (droppedCount <= 0) return IngestAck.FILTERED
        val fastReject: IngestAck? = synchronized(bufferLock) {
            when {
                restoreGateState.clearEpoch != expectedClearEpoch -> IngestAck.STALE_EPOCH
                !restoreGateState.open || restoring -> IngestAck.DEFERRED
                else -> null
            }
        }
        if (fastReject != null) return fastReject
        return synchronized(finalizeLock) {
            val gate = synchronized(bufferLock) { restoreGateState }
            if (gate.clearEpoch != expectedClearEpoch) {
                return@synchronized IngestAck.STALE_EPOCH
            }
            if (!gate.open || restoring) {
                return@synchronized IngestAck.DEFERRED
            }
            val written = runCatching {
                store.addLogStrict(
                    "NOTIFY_GAP",
                    "通知处理队列已满（$reason），可能有 $droppedCount 条通知未能入队，请稍后核对账单"
                )
            }.getOrDefault(false)
            if (written) IngestAck.DURABLE else IngestAck.FAILED
        }
    }

    fun ingestNotification(
        notif: RawNotification,
        deferOnRestore: Boolean = true,
        expectedClearEpoch: Long? = null
    ): IngestAck {
        val entryGate: IngestAck? = synchronized(bufferLock) {
            if (expectedClearEpoch != null && restoreGateState.clearEpoch != expectedClearEpoch) {
                IngestAck.STALE_EPOCH
            } else if (restoring) {
                if (deferOnRestore) {
                    deferredDuringRestore.add(DeferredEvent.Notif(notif))
                }
                IngestAck.DEFERRED
            } else {
                null
            }
        }
        if (entryGate != null) return entryGate

        if (notif.isGroupSummary && notif.subMessages.isNotEmpty()) {
            runCatching {
                store.addLog("UNPACK", "展开折叠通知（${notif.appName}，共 ${notif.subMessages.size} 条子消息）")
            }
            val batchSeq = summaryUnpackSeq.incrementAndGet()
            var anyStale = false
            var anyDeferred = false
            var anyFailed = false
            var anyDurable = false
            notif.subMessages.forEachIndexed { idx, line ->
                val subReceiptId = notif.observationReceiptId?.takeIf { it.isNotBlank() }?.let { "$it#$idx" }
                val subAck = ingestSingle(
                    notif.copy(
                        content = line,
                        timestampMs = notif.timestampMs + idx * 50L,
                        isGroupSummary = false,
                        subMessages = emptyList(),
                        fromSummary = true,
                        notificationId = "${notif.notificationId}#b$batchSeq/$idx",
                        observationReceiptId = subReceiptId
                    ),
                    deferOnRestore = deferOnRestore,
                    expectedClearEpoch = expectedClearEpoch
                )
                when (subAck) {
                    IngestAck.STALE_EPOCH -> anyStale = true
                    IngestAck.DEFERRED -> anyDeferred = true
                    IngestAck.FAILED -> anyFailed = true
                    IngestAck.DURABLE -> anyDurable = true
                    IngestAck.FILTERED -> Unit
                }
            }
            return when {
                anyStale -> IngestAck.STALE_EPOCH
                anyDeferred -> IngestAck.DEFERRED
                anyFailed -> IngestAck.FAILED
                anyDurable -> IngestAck.DURABLE
                else -> IngestAck.FILTERED
            }
        }
        return ingestSingle(notif, deferOnRestore = deferOnRestore, expectedClearEpoch = expectedClearEpoch)
    }

    /**
     * Concurrency-safe ingestion of a read-only accessibility screen capture.
     * - Serialized under finalizeLock (obeying replayLock -> finalizeLock -> bufferLock).
     * - BILL_DETAIL can ONLY merge into an existing buffer or backfill a uniquely matched committed tx
     *   with a reliable page transaction timestamp; it has NO code path to create a new transaction.
     * - Live PAY_SUCCESS / RECEIVE_SUCCESS checks active externalId idempotency across both buffers
     *   and committed active links before attempting buffer merge, backfill, or new enqueue.
     */
    fun ingestScreenCapture(capture: ScreenBillCapture): ScreenIngestOutcome {
        val raw = capture.toRawNotification()
        val clue = extractClue(raw)
        if (clue.amountMinor == null) return ScreenIngestOutcome.IGNORED

        val outcome = synchronized(replayLock) {
            synchronized(finalizeLock) {
                val extId = capture.externalId
                val rcptKey = capture.receiptDedupKey

                // 0. Check restore barrier before any read/write (restoring cannot toggle while finalizeLock is held)
                val deferredAtEntry = synchronized(bufferLock) {
                    if (restoring) {
                        deferredDuringRestore.add(DeferredEvent.Screen(capture))
                        true
                    } else {
                        false
                    }
                }
                if (deferredAtEntry) return@synchronized ScreenIngestOutcome.DEFERRED_RESTORE

                // 1. BILL_DETAIL pre-check BEFORE touching any buffer or DB:
                //    must carry a reliable page transaction timestamp; never match/merge using browse time!
                if (capture.pageKind == ScreenPageKind.BILL_DETAIL && capture.eventTimeMs == null) {
                    store.addLog(
                        "SCREEN_SKIP",
                        "账单详情页(${capture.appName} ${MoneyMath.formatUnsignedMinor(capture.amountMinor, capture.currency, capture.scale)})缺少可信交易时间，已跳过自动回填"
                    )
                    return@synchronized ScreenIngestOutcome.SKIPPED_NO_MATCH
                }

                // 2. Check active externalId & dual-second receiptDedupKey idempotency in DB BEFORE touching buffers
                if (!extId.isNullOrBlank() && store.hasActiveSourceExternalId(extId)) {
                    return@synchronized ScreenIngestOutcome.ALREADY_EXISTS
                }
                if (!rcptKey.isNullOrBlank() && store.hasActiveSourceFingerprint(rcptKey)) {
                    return@synchronized ScreenIngestOutcome.ALREADY_EXISTS
                }

                // 3. Atomic check for in-buffer idempotency and screen-safe buffer merge
                val bufferStep = synchronized(bufferLock) {
                    if (!extId.isNullOrBlank()) {
                        val inBuffer = buffers.values.any { g -> g.clues.any { it.raw.externalId == extId } }
                        if (inBuffer) return@synchronized ScreenIngestOutcome.ALREADY_EXISTS
                    }
                    if (!rcptKey.isNullOrBlank()) {
                        val inBuffer = buffers.values.any { g -> g.clues.any { it.sourceRecord.shortFingerprint == rcptKey } }
                        if (inBuffer) return@synchronized ScreenIngestOutcome.ALREADY_EXISTS
                    }
                    tryMergeScreenIntoExistingBufferLocked(capture, raw, clue)
                }
                if (bufferStep != null) return@synchronized bufferStep

                // 4. Attempt atomic in-place backfill against a uniquely matched committed transaction
                when (tryBackfillCommittedLocked(capture, raw, clue)) {
                    BackfillResult.ALREADY_EXISTS -> return@synchronized ScreenIngestOutcome.ALREADY_EXISTS
                    BackfillResult.BACKFILLED -> return@synchronized ScreenIngestOutcome.BACKFILLED_COMMITTED
                    BackfillResult.AMBIGUOUS -> {
                        if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
                            return@synchronized ScreenIngestOutcome.SKIPPED_AMBIGUOUS
                        }
                    }
                    BackfillResult.NO_MATCH -> {
                        if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
                            store.addLog(
                                "SCREEN_SKIP",
                                "账单详情页(${capture.appName} ${MoneyMath.formatUnsignedMinor(capture.amountMinor, capture.currency, capture.scale)})未匹配到可回填账单，未新增记录"
                            )
                            return@synchronized ScreenIngestOutcome.SKIPPED_NO_MATCH
                        }
                    }
                }

                // 4b. Guard against re-opening an old (>5 min) WeChat transfer receipt bubble without creating a duplicate tx
                if (capture.pageKind == ScreenPageKind.RECEIVE_SUCCESS &&
                    capture.eventTimeMs != null &&
                    (capture.observedAtMs - capture.eventTimeMs) > 300_000L
                ) {
                    store.addLog(
                        "SCREEN_SKIP",
                        "收款详情时间早于当前 5 分钟(${capture.appName} ${MoneyMath.formatUnsignedMinor(capture.amountMinor, capture.currency, capture.scale)})，判定为翻看历史气泡，未重复入账"
                    )
                    return@synchronized ScreenIngestOutcome.SKIPPED_NO_MATCH
                }

                // 5. Only live PAY_SUCCESS / recent RECEIVE_SUCCESS may enqueue a brand-new transaction
                val deferred = synchronized(bufferLock) {
                    if (restoring) {
                        deferredDuringRestore.add(DeferredEvent.Screen(capture))
                        true
                    } else {
                        enqueueIntoBufferLocked(raw, clue)
                        false
                    }
                }
                if (deferred) ScreenIngestOutcome.DEFERRED_RESTORE else ScreenIngestOutcome.ENQUEUED_NEW
            }
        }

        if (outcome == ScreenIngestOutcome.MERGED_INTO_BUFFER ||
            outcome == ScreenIngestOutcome.BACKFILLED_COMMITTED ||
            outcome == ScreenIngestOutcome.ENQUEUED_NEW
        ) {
            notifyChanged()
        }
        return outcome
    }

    /**
     * Merges a screen capture into an ALREADY EXISTING matching buffer under bufferLock.
     * - Enforces strong externalId conflict isolation, cross-platform isolation (WeChat != Alipay),
     *   strict acquirer/channel match for BILL_DETAIL, and unique-candidate requirement for BILL_DETAIL.
     * - Never creates a new buffer.
     */
    private fun tryMergeScreenIntoExistingBufferLocked(
        capture: ScreenBillCapture,
        raw: RawNotification,
        clue: ParsedClue
    ): ScreenIngestOutcome? {
        val key = raw.appPackage to raw.notificationId
        val event = raw.timestampMs to (raw.title to raw.content)
        if (delivered[key] == event) return ScreenIngestOutcome.ALREADY_EXISTS

        // Ambiguous screen amounts (hasAmbiguousAmounts): NEVER silently merge into an existing buffer
        // or pollute candidate uniqueness; preserve as an independent NEEDS_REVIEW observation for live
        // PAY_SUCCESS / RECEIVE_SUCCESS, and skip without creating for BILL_DETAIL.
        if (capture.hasAmbiguousAmounts || clue.ambiguityReason != null) {
            return if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
                store.addLog("SCREEN_SKIP", "账单详情页金额存在歧义，跳过缓冲合并且不新建账单")
                ScreenIngestOutcome.SKIPPED_AMBIGUOUS
            } else {
                null
            }
        }

        val amountMinor = clue.amountMinor ?: return null
        val refTime = if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
            capture.eventTimeMs ?: return ScreenIngestOutcome.SKIPPED_NO_MATCH
        } else {
            capture.eventTimeMs ?: capture.observedAtMs
        }
        val extId = capture.externalId
        val screenMerchant = notificationMerchant(raw)

        val candidates = buffers.values.filter { group ->
            if (abs(refTime - group.createdAtMs) > dedupWindowMs) return@filter false
            val gAmt = group.amountMinor ?: return@filter false
            if (gAmt != amountMinor || group.currency != clue.currency) return@filter false

            val sameDir = group.roughDirection == clue.roughDirection ||
                group.roughDirection == "UNKNOWN" || clue.roughDirection == "UNKNOWN" ||
                (group.roughDirection == "REFUND" && clue.roughDirection == "IN") ||
                (group.roughDirection == "IN" && clue.roughDirection == "REFUND")
            if (!sameDir) return@filter false

            // Never merge into a buffer carrying a DIFFERENT genuine platform order ID
            if (!extId.isNullOrBlank()) {
                val conflictingOrder = group.clues.any {
                    !it.raw.externalId.isNullOrBlank() && it.raw.externalId != extId
                }
                if (conflictingOrder) return@filter false
            }

            // Never merge WeChat capture into Alipay buffer or vice versa
            val otherPlatform = if (capture.appPackage == ScreenBillParser.PKG_WECHAT) {
                ScreenBillParser.PKG_ALIPAY
            } else {
                ScreenBillParser.PKG_WECHAT
            }
            if (group.clues.any { it.raw.appPackage == otherPlatform }) return@filter false

            // Cross-app auto-merge redline: screen capture may only merge into a different app's buffer
            // when they share a non-empty strong platform externalId; same-package merge remains allowed.
            val samePackage = group.clues.any { it.raw.appPackage == capture.appPackage }
            val sharedStrongId = !extId.isNullOrBlank() && group.clues.any { it.raw.externalId == extId }
            if (!samePackage && !sharedStrongId) return@filter false

            if (group.clues.any { it.cardTail != null && clue.cardTail != null && it.cardTail != clue.cardTail }) {
                return@filter false
            }

            val merchantConflict = group.clues.any { prior ->
                val other = notificationMerchant(prior.raw)
                !isGenericMerchantName(screenMerchant) &&
                    !isGenericMerchantName(other) &&
                    !screenMerchant.contains(other) &&
                    !other.contains(screenMerchant)
            }
            if (merchantConflict) return@filter false

            // Avoid merging a second accessibility capture from the same app into the same buffer
            val existingSources = group.clues.map { it.raw.appPackage to it.raw.sourceType }.toSet()
            if ((raw.appPackage to raw.sourceType) in existingSources) return@filter false

            true
        }

        if (candidates.isEmpty()) return null
        if (candidates.size > 1) {
            store.addLog(
                "SCREEN_SKIP",
                "缓冲窗内存在 ${candidates.size} 笔同额候选，为防错配跳过自动合并"
            )
            return if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
                ScreenIngestOutcome.SKIPPED_AMBIGUOUS
            } else {
                // Live PAY_SUCCESS / RECEIVE_SUCCESS with multiple buffer candidates MUST NOT pick closest
                // and swallow an independent payment; let it proceed as an independent observation.
                null
            }
        }

        val matched = candidates.single()
        if (!mergeClueIntoBufferLocked(matched, raw, clue, key, event)) {
            return null
        }
        return ScreenIngestOutcome.MERGED_INTO_BUFFER
    }

    private fun tryMergeIntoExistingBufferLocked(raw: RawNotification, clue: ParsedClue, nowMs: Long): BufferEnqueueOutcome? {
        val key = raw.appPackage to raw.notificationId
        val event = raw.timestampMs to (raw.title to raw.content)
        if (delivered[key] == event) return BufferEnqueueOutcome.FILTERED

        val matched = findMatchingBuffer(clue, raw.timestampMs) ?: return null
        return if (mergeClueIntoBufferLocked(matched, raw, clue, key, event, nowMs)) {
            BufferEnqueueOutcome.DURABLE
        } else {
            BufferEnqueueOutcome.FAILED
        }
    }

    private fun mergeClueIntoBufferLocked(
        matched: BufferedGroup,
        raw: RawNotification,
        clue: ParsedClue,
        key: Pair<String, String>,
        event: Pair<Long, Pair<String, String>>,
        nowMs: Long = nowProvider()
    ): Boolean {
        // Build an isolated candidate copy BEFORE touching store so a failed commit NEVER mutates live buffer state.
        val candidateClues = ArrayList<ParsedClue>(matched.clues.size + 1).apply {
            addAll(matched.clues)
            add(clue)
        }
        val candidateRoughDir = when {
            clue.roughDirection == "REFUND" -> "REFUND"
            matched.roughDirection == "UNKNOWN" && clue.roughDirection != "UNKNOWN" -> clue.roughDirection
            else -> matched.roughDirection
        }
        val candidateGroup = matched.copy(
            roughDirection = candidateRoughDir,
            clues = candidateClues
        )
        val payload = buildMergedPayload(candidateGroup)
        val receiptId = raw.observationReceiptId?.takeIf { it.isNotBlank() }
        val persisted = runCatching {
            store.runInTransaction {
                val ok = store.enqueueOffline(OfflineQueueItem(candidateGroup.groupId, nowMs, payload))
                if (!ok) return@runInTransaction false
                if (receiptId != null) {
                    store.recordIngestReceipt(receiptId, nowMs)
                } else {
                    true
                }
            }
        }.getOrDefault(false)
        if (!persisted) return false

        // Publish into RAM state ONLY after outermost persistence commit succeeded.
        matched.clues.clear()
        matched.clues.addAll(candidateClues)
        matched.roughDirection = candidateRoughDir
        delivered[key] = event
        if (delivered.size > 256) delivered.remove(delivered.keys.first())
        registerSmsExactDedupLocked(raw, nowMs)
        recordRecentSmsShapeLocked(raw, clue.amountMinor, clue.currency, nowMs)
        runCatching {
            store.addLog(
                "DEDUP_MERGE",
                "防重合并命中！将【${raw.appName}/${raw.sourceType}】合入已有同笔缓冲（共 ${matched.clues.size} 条，${MoneyMath.formatUnsignedMinor(matched.amountMinor ?: 0L, matched.currency, matched.scale)}）"
            )
        }
        return true
    }

    private fun matchesPlatformAcquirer(appPackage: String, text: String): Boolean {
        return when (appPackage) {
            ScreenBillParser.PKG_WECHAT -> text.contains("财付通") || text.contains("微信")
            ScreenBillParser.PKG_ALIPAY -> text.contains("支付宝")
            else -> false
        }
    }

    private fun isGenericMerchantName(merchant: String): Boolean {
        return merchant.isBlank() ||
            merchant == "未知商户" ||
            merchant in AiClient.GENERIC_GATEWAY_MERCHANTS ||
            merchant in setOf("微信收款", "支付宝收款")
    }

    private fun normalizeSmsRepushText(raw: String): String {
        return raw.replace("\r\n", "\n").replace('\r', '\n').trim()
    }

    /**
     * Pure read-only query for exact same-key SMS reposts within the fixed 60s window.
     * Separated from [registerSmsExactDedupLocked] so a failed DB commit NEVER poisons the dedup cache.
     */
    private fun isDuplicateSmsRepostQueryLocked(raw: RawNotification, nowMs: Long): Boolean {
        if (raw.sourceType != "sms" || raw.isGroupSummary || raw.notificationId.isBlank()) return false
        val dedupKey = SmsExactDedupKey(
            appPackage = raw.appPackage,
            notificationId = raw.notificationId,
            normTitle = normalizeSmsRepushText(raw.title),
            normContent = normalizeSmsRepushText(raw.content)
        )
        val firstAcceptedMs = smsExactDedupCache[dedupKey] ?: return false
        val elapsed = nowMs - firstAcceptedMs
        if (elapsed in 0L..SMS_EXACT_DEDUP_WINDOW_MS) {
            return true
        }
        smsExactDedupCache.remove(dedupKey)
        return false
    }

    private fun registerSmsExactDedupLocked(raw: RawNotification, nowMs: Long) {
        if (raw.sourceType != "sms" || raw.isGroupSummary || raw.notificationId.isBlank()) return
        val dedupKey = SmsExactDedupKey(
            appPackage = raw.appPackage,
            notificationId = raw.notificationId,
            normTitle = normalizeSmsRepushText(raw.title),
            normContent = normalizeSmsRepushText(raw.content)
        )
        if (dedupKey !in smsExactDedupCache) {
            smsExactDedupCache[dedupKey] = nowMs
        }
        if (smsExactDedupCache.size > MAX_SMS_EXACT_DEDUP_ENTRIES) {
            val expiredIt = smsExactDedupCache.entries.iterator()
            while (expiredIt.hasNext() && smsExactDedupCache.size > MAX_SMS_EXACT_DEDUP_ENTRIES) {
                val entry = expiredIt.next()
                val age = nowMs - entry.value
                if (age < 0L || age > SMS_EXACT_DEDUP_WINDOW_MS) {
                    expiredIt.remove()
                }
            }
            while (smsExactDedupCache.size > MAX_SMS_EXACT_DEDUP_ENTRIES) {
                val oldest = smsExactDedupCache.keys.firstOrNull() ?: break
                smsExactDedupCache.remove(oldest)
            }
        }
    }

    private fun recordRecentSmsShapeLocked(
        raw: RawNotification,
        amountMinor: Long?,
        currency: String,
        nowMs: Long
    ) {
        if (raw.sourceType != "sms") return
        recentSmsShapeCache.addLast(
            RecentSmsShapeMeta(
                appPackage = raw.appPackage,
                notificationId = raw.notificationId,
                fromSummary = raw.fromSummary,
                notifWhenMs = raw.notifWhenMs,
                notifGroupKeyHash = raw.notifGroupKeyHash,
                amountMinor = amountMinor,
                currency = currency,
                observedAtMs = nowMs
            )
        )
        while (recentSmsShapeCache.size > MAX_RECENT_SMS_SHAPE_META) {
            recentSmsShapeCache.removeFirst()
        }
    }

    private fun findRecentSmsShapeMatchLocked(
        appPackage: String,
        amountMinor: Long?,
        currency: String,
        nowMs: Long
    ): RecentSmsShapeMeta? {
        if (amountMinor == null) return null
        return recentSmsShapeCache.lastOrNull {
            it.appPackage == appPackage &&
                it.amountMinor == amountMinor &&
                it.currency == currency &&
                abs(nowMs - it.observedAtMs) <= SMS_EXACT_DEDUP_WINDOW_MS
        }
    }

    private fun emitSmsRepostShapeDiagIfAllowed(
        keyShape: String,
        whenShape: String,
        groupShape: String,
        nowMs: Long
    ) {
        val diag = diagnosticLogs ?: return
        val allowed = synchronized(bufferLock) {
            if (smsShapeDiagCount >= MAX_SMS_SHAPE_DIAG_PER_PROCESS) {
                false
            } else if (nowMs - lastSmsShapeDiagAtMs < SMS_SHAPE_DIAG_RATE_LIMIT_MS) {
                false
            } else {
                lastSmsShapeDiagAtMs = nowMs
                smsShapeDiagCount++
                true
            }
        }
        if (allowed) {
            runCatching {
                diag.record(
                    category = "NOTIFY",
                    action = "SMS_REPOST_SHAPE",
                    fields = mapOf(
                        "keyShape" to keyShape,
                        "whenShape" to whenShape,
                        "groupShape" to groupShape
                    )
                )
            }
        }
    }

    private fun computeWhenShape(prevWhenMs: Long, currWhenMs: Long): String = when {
        prevWhenMs <= 0L || currWhenMs <= 0L -> "WHEN_MISSING"
        prevWhenMs == currWhenMs -> "WHEN_EQ"
        else -> "WHEN_DIFF"
    }

    private fun computeGroupShape(prevGroupHash: String, currGroupHash: String): String = when {
        prevGroupHash.isBlank() || currGroupHash.isBlank() -> "GROUP_NONE"
        prevGroupHash == currGroupHash -> "GROUP_EQ"
        else -> "GROUP_DIFF"
    }

    private fun enqueueIntoBufferLocked(raw: RawNotification, clue: ParsedClue): BufferEnqueueOutcome {
        val nowMs = nowProvider()
        val receiptId = raw.observationReceiptId?.takeIf { it.isNotBlank() }
        if (receiptId != null && runCatching { store.hasIngestReceipt(receiptId) }.getOrDefault(false)) {
            return BufferEnqueueOutcome.DURABLE
        }
        val key = raw.appPackage to raw.notificationId
        val event = raw.timestampMs to (raw.title to raw.content)
        if (delivered[key] == event) return BufferEnqueueOutcome.FILTERED
        if (isDuplicateSmsRepostQueryLocked(raw, nowMs)) {
            val prevShape = findRecentSmsShapeMatchLocked(raw.appPackage, clue.amountMinor, clue.currency, nowMs)
            val whenShape = computeWhenShape(prevShape?.notifWhenMs ?: 0L, raw.notifWhenMs)
            val groupShape = computeGroupShape(prevShape?.notifGroupKeyHash.orEmpty(), raw.notifGroupKeyHash)
            // Rate-limited closed-set telemetry emitted lock-free via post-check helper is safe because
            // diagnosticLogs uses its own leaf lock and never calls back into engine.
            emitSmsRepostShapeDiagLocked("SAME_KEY", whenShape, groupShape, nowMs)
            return BufferEnqueueOutcome.FILTERED
        }
        val mergeOutcome = tryMergeIntoExistingBufferLocked(raw, clue, nowMs)
        if (mergeOutcome != null) return mergeOutcome

        val gid = UUID.randomUUID().toString()
        val baseExpiry = max(raw.timestampMs, nowMs)
        val group = BufferedGroup(
            groupId = gid,
            createdAtMs = raw.timestampMs,
            expiresAtMs = baseExpiry + dedupWindowMs,
            amountMinor = clue.amountMinor,
            currency = clue.currency,
            scale = clue.scale,
            roughDirection = clue.roughDirection,
            clues = mutableListOf(clue)
        )
        val payload = buildMergedPayload(group)
        val persisted = runCatching {
            store.runInTransaction {
                val ok = store.enqueueOffline(OfflineQueueItem(group.groupId, nowMs, payload))
                if (!ok) return@runInTransaction false
                if (receiptId != null) {
                    store.recordIngestReceipt(receiptId, nowMs)
                } else {
                    true
                }
            }
        }.getOrDefault(false)
        if (!persisted) return BufferEnqueueOutcome.FAILED

        buffers[gid] = group
        delivered[key] = event
        if (delivered.size > 256) delivered.remove(delivered.keys.first())
        registerSmsExactDedupLocked(raw, nowMs)
        recordRecentSmsShapeLocked(raw, clue.amountMinor, clue.currency, nowMs)
        return BufferEnqueueOutcome.DURABLE
    }

    private fun emitSmsRepostShapeDiagLocked(
        keyShape: String,
        whenShape: String,
        groupShape: String,
        nowMs: Long
    ) {
        val diag = diagnosticLogs ?: return
        if (smsShapeDiagCount >= MAX_SMS_SHAPE_DIAG_PER_PROCESS) return
        if (nowMs - lastSmsShapeDiagAtMs < SMS_SHAPE_DIAG_RATE_LIMIT_MS) return
        lastSmsShapeDiagAtMs = nowMs
        smsShapeDiagCount++
        runCatching {
            diag.record(
                category = "NOTIFY",
                action = "SMS_REPOST_SHAPE",
                fields = mapOf(
                    "keyShape" to keyShape,
                    "whenShape" to whenShape,
                    "groupShape" to groupShape
                )
            )
        }
    }

    private fun tryBackfillCommittedLocked(
        capture: ScreenBillCapture,
        raw: RawNotification,
        clue: ParsedClue
    ): BackfillResult {
        // Ambiguous screen amounts MUST NEVER mutate an existing committed transaction, attach links,
        // bump revisions, or clear existing review reasons.
        if (capture.hasAmbiguousAmounts || clue.ambiguityReason != null) {
            store.addLog("SCREEN_SKIP", "屏幕抓屏存在多金额歧义，跳过对既有账单的自动回填")
            return if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
                BackfillResult.AMBIGUOUS
            } else {
                BackfillResult.NO_MATCH
            }
        }

        val extId = capture.externalId
        if (!extId.isNullOrBlank() && store.hasActiveSourceExternalId(extId)) {
            return BackfillResult.ALREADY_EXISTS
        }

        // BILL_DETAIL requires a reliable page transaction timestamp; never backfill by browse time!
        val refTime: Long
        val windowMs: Long
        if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
            val pageTime = capture.eventTimeMs
            if (pageTime == null) {
                store.addLog(
                    "SCREEN_SKIP",
                    "账单详情页(${capture.appName} ${MoneyMath.formatUnsignedMinor(capture.amountMinor, capture.currency, capture.scale)})缺少可信交易时间，已跳过自动回填"
                )
                return BackfillResult.NO_MATCH
            }
            refTime = pageTime
            windowMs = 300_000L
        } else {
            refTime = capture.eventTimeMs ?: capture.observedAtMs
            windowMs = 90_000L
        }

        val sanitizedMerchant = PrivacySanitizer.sanitize(capture.merchant, profile).first.trim()
        val hasConcreteScreenMerchant = sanitizedMerchant.length >= 2 &&
            sanitizedMerchant != "未知商户" &&
            sanitizedMerchant !in AiClient.GENERIC_GATEWAY_MERCHANTS

        val rawCandidates = store.findBackfillCandidates(
            amountMinor = capture.amountMinor,
            currency = capture.currency,
            sinceMs = refTime - windowMs,
            untilMs = refTime + windowMs
        )
        val candidates = rawCandidates.filter { tx ->
            val dirMatches = when (capture.directionHint) {
                "OUT" -> tx.direction == TxDirection.EXPENSE
                "IN" -> tx.direction == TxDirection.INCOME || tx.direction == TxDirection.REIMBURSEMENT_OFFSET
                "REFUND" -> tx.direction == TxDirection.REFUND
                else -> false
            }
            if (!dirMatches) return@filter false

            val existingSources = store.listSourcesForTransaction(tx.id)
            val otherPlatform = if (capture.appPackage == ScreenBillParser.PKG_WECHAT) {
                ScreenBillParser.PKG_ALIPAY
            } else {
                ScreenBillParser.PKG_WECHAT
            }
            if (existingSources.any { it.first.appPackage == otherPlatform }) return@filter false

            // Cross-app auto-backfill redline: require same source package OR shared non-empty strong externalId.
            // Legacy migrated rows with zero sources may still match strictly on exact same platform channel.
            val samePackage = existingSources.any { it.first.appPackage == capture.appPackage } ||
                (tx.legacyMissingSources && existingSources.isEmpty() && tx.sourceChannels == listOf(capture.appName))
            val sharedStrongId = !extId.isNullOrBlank() && existingSources.any { it.first.externalId == extId }
            if (!samePackage && !sharedStrongId) return@filter false

            // Never merge into a transaction that already holds a DIFFERENT genuine platform order ID
            if (!extId.isNullOrBlank()) {
                val conflictingOrder = existingSources.any { (src, _) ->
                    !src.externalId.isNullOrBlank() && src.externalId != extId
                }
                if (conflictingOrder) return@filter false
            }

            val existingMerchantGeneric = tx.merchant == "未知商户" ||
                tx.merchant in AiClient.GENERIC_GATEWAY_MERCHANTS ||
                tx.merchant in setOf("微信收款", "支付宝收款")
            val merchantCompatible = existingMerchantGeneric ||
                !hasConcreteScreenMerchant ||
                tx.merchant.contains(sanitizedMerchant) ||
                sanitizedMerchant.contains(tx.merchant)
            if (!merchantCompatible) return@filter false

            if (capture.pageKind != ScreenPageKind.BILL_DETAIL &&
                existingSources.any { it.first.sourceType == ScreenBillParser.SOURCE_TYPE_ACCESSIBILITY }
            ) {
                return@filter false
            }
            if (capture.pageKind == ScreenPageKind.BILL_DETAIL &&
                !existingMerchantGeneric &&
                existingSources.any { it.first.sourceType == ScreenBillParser.SOURCE_TYPE_ACCESSIBILITY }
            ) {
                return@filter false
            }
            true
        }

        if (candidates.size > 1) {
            store.addLog(
                "SCREEN_SKIP",
                "时间窗内存在 ${candidates.size} 笔同额候选，为防错配跳过自动回填"
            )
            return BackfillResult.AMBIGUOUS
        }
        if (candidates.isEmpty()) return BackfillResult.NO_MATCH

        val target = candidates.single()
        val updated = store.runInTransaction {
            val existing = store.getTransaction(target.id) ?: return@runInTransaction null
            val existingPaired = store.listSourcesForTransaction(existing.id)
            val existingLinks = existingPaired.map { it.second }
            val now = nowProvider()

            val existingMerchantGeneric = existing.merchant == "未知商户" ||
                existing.merchant in AiClient.GENERIC_GATEWAY_MERCHANTS ||
                existing.merchant in setOf("微信收款", "支付宝收款")
            val shouldUpgradeMerchant = hasConcreteScreenMerchant && existingMerchantGeneric
            val finalMerchant = if (shouldUpgradeMerchant) sanitizedMerchant else existing.merchant

            val sanitizedLocalItem = capture.itemDescription
                .takeIf { it.length >= 2 }
                ?.let { PrivacySanitizer.sanitize(it, profile).first.trim() }
                ?.takeIf { it.length >= 2 }

            val genericCategories = setOf("日用", "副业/其他收入", "人情转账")
            val userRule = AiClient.matchUserMerchantRule(store.listUserRules(), finalMerchant, existing.direction)
            val finalCategory = when {
                userRule != null -> userRule.category
                shouldUpgradeMerchant && existing.category in genericCategories -> {
                    AiClient.inferCategory("${capture.structuredNoteTag} ${sanitizedLocalItem.orEmpty()} $finalMerchant", finalMerchant, existing.direction)
                }
                else -> existing.category
            }

            val finalSummary = if (shouldUpgradeMerchant && existing.itemSummary.startsWith("未知商户")) {
                sanitizedLocalItem ?: "$finalMerchant 交易"
            } else {
                existing.itemSummary
            }

            val updatedChannels = (existing.sourceChannels + capture.appName).distinct()
            val noteSuffix = if (shouldUpgradeMerchant) {
                " [屏幕回填商户:$finalMerchant]"
            } else {
                " [已关联${capture.appName}屏幕证据]"
            }

            val newTx = existing.copy(
                merchant = finalMerchant,
                category = finalCategory,
                itemSummary = finalSummary,
                sourceChannels = updatedChannels,
                mergedNotifications = existing.mergedNotifications + 1,
                updatedAtMs = now,
                revision = existing.revision + 1,
                aiReasoning = existing.aiReasoning + noteSuffix
            )

            val screenSrc = clue.sourceRecord.copy(
                merchantHint = if (hasConcreteScreenMerchant) sanitizedMerchant else clue.sourceRecord.merchantHint
            )
            val link = TransactionSourceLink(
                transactionId = newTx.id,
                sourceId = screenSrc.id,
                linkRole = SourceLinkRole.CORROBORATING_CHANNEL,
                candidateId = clue.primaryCandidateId
            )

            val change = TransactionChange(
                opType = ChangeOpType.MERGE,
                affectedTxIds = listOf(existing.id),
                beforeRevisions = mapOf(existing.id to existing.revision),
                afterRevisions = mapOf(existing.id to newTx.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().put(BackupCodec.txToJson(existing)))
                    put("restoreLinksTxIds", JSONArray().put(existing.id))
                    put("restoreLinks", JSONArray().apply {
                        for (l in existingLinks) {
                            put(JSONObject().apply {
                                put("transactionId", l.transactionId)
                                put("sourceId", l.sourceId)
                                put("linkRole", l.linkRole.name)
                                put("candidateId", l.candidateId ?: JSONObject.NULL)
                            })
                        }
                    })
                }.toString(),
                createdAtMs = now
            )

            store.saveTransactionBundle(
                transactions = listOf(newTx),
                sources = listOf(screenSrc),
                links = listOf(link),
                change = change
            )
            newTx
        }

        return if (updated != null) {
            store.addLog(
                "SCREEN_BACKFILL",
                "屏幕增强已合并到既有账单(${updated.id.take(8)})：${updated.merchant} ${MoneyMath.formatUnsignedMinor(updated.amountMinor, updated.currency, updated.scale)} (${updated.category})"
            )
            BackfillResult.BACKFILLED
        } else {
            BackfillResult.NO_MATCH
        }
    }

    private fun ingestSingle(
        notif: RawNotification,
        deferOnRestore: Boolean = true,
        expectedClearEpoch: Long? = null
    ): IngestAck {
        val combined = "${notif.title} ${notif.content}".trim()
        val extraction = AmountCandidateExtractor.extract(combined)
        if (!isFinanceRelated(combined, notif.appPackage, extraction)) {
            if (personalDiag.isSamplingActive()) {
                personalDiag.onNotificationEngineDecision(
                    pkg = notif.appPackage,
                    sourceType = notif.sourceType,
                    timestampMs = notif.timestampMs,
                    decision = "REJECTED",
                    detail = "REJECT_NOT_FINANCE"
                )
            }
            return IngestAck.FILTERED
        }

        val clue = extractClue(notif, extraction)
        if (clue.amountMinor == null && !clue.isZeroAuth) {
            if (personalDiag.isSamplingActive()) {
                personalDiag.onNotificationEngineDecision(
                    pkg = notif.appPackage,
                    sourceType = notif.sourceType,
                    timestampMs = notif.timestampMs,
                    decision = "REJECTED",
                    detail = "REJECT_NO_AMOUNT"
                )
            }
            return IngestAck.FILTERED
        }
        // Consumer e-commerce / food-delivery / ride-hailing apps are NOT cash income accounts:
        // never let promo red packets or vague "到账" notices from these apps book as INCOME.
        if (notif.sourceType != ScreenBillParser.SOURCE_TYPE_ACCESSIBILITY &&
            clue.roughDirection == "IN" &&
            (notif.appPackage in NON_FINANCIAL_CONSUMER_PACKAGES || isConsumerPlatformPromoRedPacketSms(notif, clue.decisionText))
        ) {
            if (personalDiag.isSamplingActive()) {
                personalDiag.onNotificationEngineDecision(
                    pkg = notif.appPackage,
                    sourceType = notif.sourceType,
                    timestampMs = notif.timestampMs,
                    decision = "REJECTED",
                    detail = "REJECT_CONSUMER_PROMO_IN"
                )
            }
            return IngestAck.FILTERED
        }
        // Fail-closed guard for non-accessibility notifications:
        // if neither transaction direction nor primary amount role can be identified (and not zero-auth/internal),
        // reject rather than booking arbitrary non-transactional notifications containing numbers.
        if (notif.sourceType != ScreenBillParser.SOURCE_TYPE_ACCESSIBILITY &&
            !clue.isZeroAuth &&
            clue.preInternalReason == null &&
            clue.roughDirection == "UNKNOWN"
        ) {
            val primaryRole = clue.primaryCandidateId?.let { cid ->
                clue.candidates.firstOrNull { it.candidateId == cid }?.role
            }
            if (primaryRole == null || primaryRole == AmountRole.UNKNOWN) {
                if (personalDiag.isSamplingActive()) {
                    personalDiag.onNotificationEngineDecision(
                        pkg = notif.appPackage,
                        sourceType = notif.sourceType,
                        timestampMs = notif.timestampMs,
                        decision = "REJECTED",
                        detail = "REJECT_UNKNOWN_DIR_AND_ROLE"
                    )
                }
                return IngestAck.FILTERED
            }
        }
        val (previewSanitized, _) = PrivacySanitizer.sanitize(
            "[${notif.appName}] ${notif.title}: ${notif.content}",
            profile
        )

        if (clue.isZeroAuth) {
            val receiptId = notif.observationReceiptId?.takeIf { it.isNotBlank() }
            val zeroOutcome: IngestAck = synchronized(finalizeLock) {
                val gateOutcome: IngestAck? = synchronized(bufferLock) {
                    if (expectedClearEpoch != null && restoreGateState.clearEpoch != expectedClearEpoch) {
                        IngestAck.STALE_EPOCH
                    } else if (restoring) {
                        if (deferOnRestore) {
                            deferredDuringRestore.add(DeferredEvent.Notif(notif))
                        }
                        IngestAck.DEFERRED
                    } else {
                        null
                    }
                }
                if (gateOutcome != null) return@synchronized gateOutcome
                if (receiptId != null && runCatching { store.hasIngestReceipt(receiptId) }.getOrDefault(false)) {
                    return@synchronized IngestAck.DURABLE
                }
                val group = BufferedGroup(
                    groupId = UUID.randomUUID().toString(),
                    createdAtMs = notif.timestampMs,
                    expiresAtMs = notif.timestampMs,
                    amountMinor = clue.amountMinor,
                    currency = clue.currency,
                    scale = clue.scale,
                    roughDirection = "ZERO_AUTH",
                    clues = mutableListOf(clue)
                )
                val persisted = runCatching {
                    store.runInTransaction {
                        val processed = processGroup(group)
                        val durable = processed != null || store.listOfflineQueue().any { it.queueId == group.groupId }
                        if (!durable) return@runInTransaction false
                        if (receiptId != null) {
                            store.recordIngestReceipt(receiptId, nowProvider())
                        } else {
                            true
                        }
                    }
                }.getOrDefault(false)
                if (persisted) IngestAck.DURABLE else IngestAck.FAILED
            }
            if (zeroOutcome == IngestAck.DURABLE) {
                runCatching {
                    store.addLog(
                        "CAPTURE",
                        "捕获动账通知：${notif.appName} | 预提金额=${clue.amountMinor?.let { MoneyMath.formatUnsignedMinor(it, clue.currency, clue.scale) } ?: "未知"} | 粗判=${clue.roughDirection}",
                        previewSanitized
                    )
                }
                notifyChanged()
            }
            return zeroOutcome
        }

        val ack: IngestAck = synchronized(bufferLock) {
            if (expectedClearEpoch != null && restoreGateState.clearEpoch != expectedClearEpoch) {
                IngestAck.STALE_EPOCH
            } else if (restoring) {
                if (deferOnRestore) {
                    deferredDuringRestore.add(DeferredEvent.Notif(notif))
                }
                IngestAck.DEFERRED
            } else {
                when (enqueueIntoBufferLocked(notif, clue)) {
                    BufferEnqueueOutcome.DURABLE -> IngestAck.DURABLE
                    BufferEnqueueOutcome.FILTERED -> IngestAck.FILTERED
                    BufferEnqueueOutcome.FAILED -> IngestAck.FAILED
                }
            }
        }
        // Post-commit audit logging and UI notifications run OUTSIDE engine locks and MUST NEVER downgrade DURABLE -> FAILED.
        if (ack == IngestAck.DURABLE) {
            runCatching {
                store.addLog(
                    "CAPTURE",
                    "捕获动账通知：${notif.appName} | 预提金额=${clue.amountMinor?.let { MoneyMath.formatUnsignedMinor(it, clue.currency, clue.scale) } ?: "未知"} | 粗判=${clue.roughDirection}",
                    previewSanitized
                )
            }
            notifyChanged()
        }
        if (personalDiag.isSamplingActive()) {
            personalDiag.onNotificationEngineDecision(
                pkg = notif.appPackage,
                sourceType = notif.sourceType,
                timestampMs = notif.timestampMs,
                decision = "ACK_${ack.name}",
                detail = "DIR_${clue.roughDirection}"
            )
        }
        return ack
    }

    fun activeBufferCount(): Int = synchronized(bufferLock) { buffers.size }

    fun flushExpired(forceAll: Boolean = false, nowMs: Long = nowProvider()): List<Transaction> {
        var shouldTriggerAsyncReplay = false
        val created = synchronized(replayLock) {
            if (restoring) return emptyList()
            val ready = mutableListOf<BufferedGroup>()
            synchronized(bufferLock) {
                val it = buffers.entries.iterator()
                while (it.hasNext()) {
                    val g = it.next().value
                    if (forceAll || nowMs >= g.expiresAtMs) {
                        ready.add(g)
                        it.remove()
                    }
                }
            }
            if (ready.isEmpty()) return emptyList()

            val out = mutableListOf<Transaction>()
            for (group in ready) {
                val result = processGroup(group)
                if (result != null) {
                    out.addAll(result)
                    store.removeOfflineItem(group.groupId)
                } else {
                    shouldTriggerAsyncReplay = true
                }
            }
            notifyChanged()
            out
        }
        if (shouldTriggerAsyncReplay && !restoring && cloudAiStore?.currentAutoGateAuthId() != null && isNetworkAvailable()) {
            replayOfflineQueue()
        }
        return created
    }

    fun clearAllData() {
        clearAllDataWithDiagResult()
    }

    /**
     * Single owner for clearing both ledger tables and personal diagnostic storage (when enabled),
     * returning true iff personal diagnostic disk purge succeeded (always true on NoOp builds).
     */
    fun clearAllDataWithDiagResult(): Boolean {
        ledgerEpoch.incrementAndGet()
        abortAllQueueGatekeeperCalls()
        val updatedGateState: RestoreGateState
        synchronized(replayLock) {
            synchronized(finalizeLock) {
                updatedGateState = synchronized(bufferLock) {
                    buffers.clear()
                    delivered.clear()
                    smsExactDedupCache.clear()
                    recentSmsShapeCache.clear()
                    deferredDuringRestore.clear()
                    store.clearLedgerAndLogs()
                    val next = restoreGateState.copy(
                        gateSeq = restoreGateState.gateSeq + 1L,
                        clearEpoch = restoreGateState.clearEpoch + 1L
                    )
                    restoreGateState = next
                    next
                }
            }
            notifyChanged()
        }
        publishRestoreGateState(updatedGateState)
        return if (personalDiag.isPersonalBuild) {
            runCatching { personalDiag.onLedgerCleared(nowProvider()) }.getOrDefault(false)
        } else {
            true
        }
    }

    /**
     * Atomically captures the current ledgerEpoch together with the non-buffered pending queue
     * under [finalizeLock] (the same synchronization boundary used by [withRestoreBarrier]).
     */
    private fun snapshotNonBufferedQueueWithEpoch(): Pair<Long, List<OfflineQueueItem>> = synchronized(finalizeLock) {
        if (restoring) return@synchronized ledgerEpoch.get() to emptyList()
        val epoch = ledgerEpoch.get()
        val items = synchronized(bufferLock) {
            store.listOfflineQueue().filter { it.queueId !in buffers }
        }
        epoch to items
    }

    private fun queueItemMatchesSnapshot(existing: OfflineQueueItem, snapshot: OfflineQueueItem): Boolean {
        return existing.queueId == snapshot.queueId &&
            existing.enqueuedAtMs == snapshot.enqueuedAtMs &&
            existing.autoGateAuthId == snapshot.autoGateAuthId &&
            existing.payload.groupId == snapshot.payload.groupId &&
            existing.payload.createdAtMs == snapshot.payload.createdAtMs &&
            existing.payload.amountMinor == snapshot.payload.amountMinor &&
            existing.payload.sanitizedText == snapshot.payload.sanitizedText
    }

    /**
     * Updates a queue item's retry/pause metadata ONLY inside [finalizeLock] when epoch, lease ownership,
     * and exact queue-item identity (not just queueId) all still hold.
     */
    private fun updateQueueItemStatusIfOwned(
        expectedSnapshot: OfflineQueueItem,
        updated: OfflineQueueItem,
        startEpoch: Long,
        lease: QueueLease
    ): Boolean = synchronized(finalizeLock) {
        if (ledgerEpoch.get() != startEpoch || restoring || lease.cancelled.get()) return@synchronized false
        if (activeQueueLeases[expectedSnapshot.queueId] !== lease) return@synchronized false
        val current = store.listOfflineQueue().firstOrNull { it.queueId == expectedSnapshot.queueId }
            ?: return@synchronized false
        if (!queueItemMatchesSnapshot(current, expectedSnapshot)) return@synchronized false
        store.enqueueOffline(updated)
        true
    }

    /**
     * Replays persisted offline queue items WITHOUT holding engine locks during network I/O.
     * - Queue snapshot and [ledgerEpoch] are captured atomically under [finalizeLock].
     * - Per-item [QueueLease] guarantees single-flight exclusion between replay, restore, and manual local fallback.
     * - Items with [OfflineQueueItem.autoGateAuthId] == null (legacy or restored items) NEVER auto-transmit.
     * - Items eligible for AI gatekeeping verify persisted non-reusable authId + ledgerEpoch + lease ownership +
     *   item existence both before HTTP send and inside the atomic commit/status-update boundary.
     */
    fun replayOfflineQueue(): Int {
        val (startEpoch, queued) = snapshotNonBufferedQueueWithEpoch()
        if (queued.isEmpty()) return 0

        var replayed = 0
        try {
            for (item in queued) {
                if (restoring || ledgerEpoch.get() != startEpoch) break
                val lease = QueueLease(item.queueId)
                if (activeQueueLeases.putIfAbsent(item.queueId, lease) != null) continue
                try {
                    if (ledgerEpoch.get() != startEpoch || restoring) break
                    val expectedAuthId = item.autoGateAuthId
                    if (expectedAuthId != null) {
                        val aiStore = cloudAiStore
                        if (item.pausedByAuth) continue
                        val currentAuthId = aiStore?.currentAutoGateAuthId()
                        if (aiStore == null || currentAuthId == null || currentAuthId != expectedAuthId) {
                            if (updateQueueItemStatusIfOwned(
                                    expectedSnapshot = item,
                                    updated = item.copy(pausedByAuth = true, lastErrorCode = "AUTH_PAUSED"),
                                    startEpoch = startEpoch,
                                    lease = lease
                                )
                            ) {
                                notifyChanged()
                            }
                            continue
                        }
                        val nowMs = nowProvider()
                        if (nowMs < item.nextRetryAtMs) continue
                        if (!isNetworkAvailable()) {
                            if (item.lastErrorCode != "OFFLINE" &&
                                updateQueueItemStatusIfOwned(
                                    expectedSnapshot = item,
                                    updated = item.copy(lastErrorCode = "OFFLINE"),
                                    startEpoch = startEpoch,
                                    lease = lease
                                )
                            ) {
                                notifyChanged()
                            }
                            continue
                        }
                        if (processAutoGateQueueItem(item, aiStore, expectedAuthId, startEpoch, lease)) {
                            replayed++
                        }
                    } else {
                        // Legacy or backup-restored queue item: NEVER auto-transmit under newly enabled cloud gate
                        if (aiConfig.isRealApiEnabled && !isNetworkAvailable()) continue
                        try {
                            if (commitQueueItemLocallyAtomic(item, startEpoch, lease, forceLocal = false)) {
                                replayed++
                            }
                        } catch (_: java.io.IOException) {
                            if (item.failures < 2) {
                                updateQueueItemStatusIfOwned(
                                    expectedSnapshot = item,
                                    updated = item.copy(failures = item.failures + 1),
                                    startEpoch = startEpoch,
                                    lease = lease
                                )
                                break
                            }
                            val local = AiClient.parseMock(profile, item.payload, creditRepaymentPolicyProvider()).copy(
                                needsReview = true,
                                aiModeUsed = "retry_limit",
                                reasoning = "网络补发连续失败，已转本地待核对"
                            )
                            val committedFallback = synchronized(finalizeLock) {
                                if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring) return@synchronized false
                                if (activeQueueLeases[item.queueId] !== lease) return@synchronized false
                                store.runInTransaction {
                                    if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring) return@runInTransaction false
                                    val current = store.listOfflineQueue().firstOrNull { it.queueId == item.queueId }
                                        ?: return@runInTransaction false
                                    if (!queueItemMatchesSnapshot(current, item)) return@runInTransaction false
                                    if (!isGroupAlreadyCommitted(item.queueId, item.payload)) {
                                        commitParsedTransactions(item.payload, local)
                                    }
                                    store.removeOfflineItem(item.queueId)
                                    true
                                }
                            }
                            if (committedFallback) replayed++
                        }
                    }
                } finally {
                    activeQueueLeases.remove(item.queueId, lease)
                }
            }
        } finally {
            if (replayed > 0) {
                store.addLog("OFFLINE_REPLAY", "已自动补发并入账 $replayed 笔待处理队列记录")
                notifyChanged()
            }
        }
        return replayed
    }

    /**
     * Explicit user fallback: atomically snapshots queue + ledgerEpoch BEFORE preempting any in-flight
     * AI gatekeeper HTTP call, then commits each queued item locally only if epoch, lease ownership,
     * and queue-item existence still hold inside [finalizeLock].
     */
    fun commitPendingQueueLocally(): Int {
        val (startEpoch, queued) = snapshotNonBufferedQueueWithEpoch()
        if (queued.isEmpty()) return 0

        var committed = 0
        for (item in queued) {
            if (restoring || ledgerEpoch.get() != startEpoch) break
            val localLease = QueueLease(item.queueId)
            // Preempt and abort any concurrent AI gatekeeper lease for this queueId
            activeQueueLeases.put(item.queueId, localLease)?.cancelAndAbort()
            try {
                if (commitQueueItemLocallyAtomic(item, startEpoch, localLease, forceLocal = true)) {
                    committed++
                }
            } finally {
                activeQueueLeases.remove(item.queueId, localLease)
            }
        }
        if (committed > 0) {
            store.addLog("OFFLINE_REPLAY", "用户手动触发本地兜底，已将 $committed 笔待审队列记录转本地入账")
            notifyChanged()
        }
        return committed
    }

    private fun processAutoGateQueueItem(
        item: OfflineQueueItem,
        aiStore: SecureCloudAiStore,
        expectedAuthId: String,
        startEpoch: Long,
        lease: QueueLease
    ): Boolean {
        val localParse = runLocalParse(item.payload)
        val candidates = collectGatekeeperCandidates(item.payload, localParse)
        val primaryRole = item.payload.sources.firstOrNull()?.let {
            classifyChannelRole(it.appPackage, it.appName, it.sourceType).name
        } ?: "OTHER"

        val projResult = DeepSeekGatekeeperClient.buildOutboundProjection(
            channelRole = primaryRole,
            localMerchant = localParse.merchant,
            sanitizedTextForHints = item.payload.decisionTextForHints.ifBlank { item.payload.sanitizedText },
            direction = localParse.direction,
            profile = profile,
            candidateInputs = candidates
        )

        val decision: GatekeeperDecision? = when (projResult) {
            is GatekeeperProjectionResult.NotProjectable -> null
            is GatekeeperProjectionResult.Ready -> {
                val res = gatekeeperEvaluator(
                    aiStore,
                    expectedAuthId,
                    projResult.projection,
                    localParse.direction,
                    profile,
                    { lease.cancelled.get() || ledgerEpoch.get() != startEpoch || restoring || activeQueueLeases[item.queueId] !== lease },
                    { abortFn -> lease.registerAbort(abortFn) }
                )
                when (res) {
                    is GatekeeperResult.Success -> res.decision
                    is GatekeeperResult.RetryableFailure -> {
                        val backoffMs = res.retryAfterMs
                            ?: (15_000L shl item.failures.coerceAtMost(4)).coerceAtMost(DeepSeekGatekeeperClient.MAX_RETRY_AFTER_MS)
                        if (updateQueueItemStatusIfOwned(
                                expectedSnapshot = item,
                                updated = item.copy(
                                    failures = item.failures + 1,
                                    nextRetryAtMs = nowProvider() + backoffMs,
                                    lastErrorCode = res.errorCode
                                ),
                                startEpoch = startEpoch,
                                lease = lease
                            )
                        ) {
                            notifyChanged()
                        }
                        return false
                    }
                    is GatekeeperResult.AuthPausedFailure -> {
                        if (updateQueueItemStatusIfOwned(
                                expectedSnapshot = item,
                                updated = item.copy(
                                    pausedByAuth = true,
                                    lastErrorCode = res.errorCode
                                ),
                                startEpoch = startEpoch,
                                lease = lease
                            )
                        ) {
                            store.addLog("AI_GATE_PAUSED", "AI 审单授权异常(${res.errorCode})，已暂停自动重试，可检查 Key 或改用本地入账")
                            notifyChanged()
                        }
                        return false
                    }
                    is GatekeeperResult.LocalFallback -> {
                        if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring || activeQueueLeases[item.queueId] !== lease) {
                            return false
                        }
                        null
                    }
                }
            }
        }

        // Re-verify epoch, lease ownership, exact queue-item identity, and persisted authId inside atomic commit
        return synchronized(finalizeLock) {
            if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring) return@synchronized false
            if (activeQueueLeases[item.queueId] !== lease) return@synchronized false
            if (decision != null && aiStore.currentAutoGateAuthId() != expectedAuthId) return@synchronized false
            store.runInTransaction {
                if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring) return@runInTransaction false
                if (activeQueueLeases[item.queueId] !== lease) return@runInTransaction false
                val current = store.listOfflineQueue().firstOrNull { it.queueId == item.queueId }
                    ?: return@runInTransaction false
                if (!queueItemMatchesSnapshot(current, item)) return@runInTransaction false
                if (!isGroupAlreadyCommitted(item.queueId, item.payload)) {
                    val effectiveDecision = sanitizeGatekeeperDecisionForLocalVoucher(
                        local = localParse,
                        payload = item.payload,
                        decision = decision,
                        candidateInputs = candidates
                    )
                    val enriched = applyGatekeeperDecisionSafely(localParse, effectiveDecision)
                    commitParsedTransactions(
                        payload = item.payload,
                        ai = enriched,
                        aiGateDecision = effectiveDecision,
                        localNeedsReviewBeforeGate = localParse.needsReview
                    )
                }
                store.removeOfflineItem(item.queueId)
                true
            }
        }
    }

    private fun commitQueueItemLocallyAtomic(
        item: OfflineQueueItem,
        startEpoch: Long,
        lease: QueueLease,
        forceLocal: Boolean
    ): Boolean {
        val parsed = if (forceLocal) {
            AiClient.parseMock(profile, item.payload, creditRepaymentPolicyProvider())
        } else {
            runLocalParse(item.payload)
        }
        return synchronized(finalizeLock) {
            if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring) return@synchronized false
            if (activeQueueLeases[item.queueId] !== lease) return@synchronized false
            store.runInTransaction {
                if (ledgerEpoch.get() != startEpoch || lease.cancelled.get() || restoring) return@runInTransaction false
                if (activeQueueLeases[item.queueId] !== lease) return@runInTransaction false
                val current = store.listOfflineQueue().firstOrNull { it.queueId == item.queueId }
                    ?: return@runInTransaction false
                if (!queueItemMatchesSnapshot(current, item)) return@runInTransaction false
                if (!isGroupAlreadyCommitted(item.queueId, item.payload)) {
                    commitParsedTransactions(item.payload, parsed)
                }
                store.removeOfflineItem(item.queueId)
                true
            }
        }
    }

    private fun runLocalParse(payload: MergedPayload): AiParseResult {
        val cfg = effectiveAiConfig(aiConfig)
        val customParser = parse
        if (customParser != null) {
            return customParser(cfg, profile, payload)
        }
        return if (cfg.mode == AiConfig.MODE_LOCAL) {
            AiClient.parseMock(profile, payload, creditRepaymentPolicy = creditRepaymentPolicyProvider())
        } else {
            AiClient.parse(cfg, profile, payload)
        }
    }

    private fun collectGatekeeperCandidates(
        payload: MergedPayload,
        localParse: AiParseResult
    ): List<Pair<Transaction, Long>> {
        if (localParse.amountMinor <= 0L) return emptyList()
        if (localParse.direction != TxDirection.EXPENSE &&
            localParse.direction != TxDirection.INCOME &&
            localParse.direction != TxDirection.REFUND
        ) return emptyList()

        val recent = store.findBackfillCandidates(
            amountMinor = localParse.amountMinor,
            currency = localParse.currency,
            sinceMs = payload.createdAtMs - CROSS_CHANNEL_DEDUP_WINDOW_MS,
            untilMs = payload.createdAtMs + CROSS_CHANNEL_DEDUP_WINDOW_MS
        )
        return recent.filter { cand ->
            cand.direction == localParse.direction &&
                abs(payload.createdAtMs - cand.occurredAtMs) <= CROSS_CHANNEL_DEDUP_WINDOW_MS
        }
            .sortedBy { abs(it.occurredAtMs - payload.createdAtMs) }
            .take(DeepSeekGatekeeperClient.MAX_CANDIDATES)
            .map { cand -> cand to ((cand.occurredAtMs - payload.createdAtMs) / 1000L) }
    }

    /**
     * Hard local guardrail before applying any cloud gatekeeper result:
     * - Cloud SUGGEST_NOISE is ignored entirely (along with contradictory reason/merchant/category)
     *   when local parsing has no local noise/ambiguity basis.
     * - Cloud SUGGEST_MERGE must reference an actual valid same-amount/currency/direction candidate.
     */
    private fun sanitizeGatekeeperDecisionForLocalVoucher(
        local: AiParseResult,
        payload: MergedPayload,
        decision: GatekeeperDecision?,
        candidateInputs: List<Pair<Transaction, Long>>
    ): GatekeeperDecision? {
        if (decision == null) return null
        val hasLocalNoiseBasis = local.needsReview ||
            payload.ambiguityReason != null ||
            local.reasoning.contains("模糊")
        if (decision.action == GatekeeperAction.SUGGEST_NOISE && !hasLocalNoiseBasis) {
            return null
        }
        if (decision.action == GatekeeperAction.SUGGEST_MERGE) {
            val targetId = decision.suggestedTargetTxId
            val validTarget = !targetId.isNullOrBlank() && candidateInputs.any { it.first.id == targetId }
            if (!validTarget) {
                return decision.copy(
                    action = GatekeeperAction.KEEP_NEW,
                    suggestedTargetTxId = null,
                    reasonCode = if (decision.reasonCode == GatekeeperReasonCode.NOISE_CANDIDATE) {
                        GatekeeperReasonCode.UNCERTAIN_KEEP_REVIEW
                    } else {
                        decision.reasonCode
                    }
                )
            }
        }
        return decision
    }

    /**
     * Enforces strict Code > LLM boundaries:
     * - Model NEVER alters amount, currency, direction, refund, or internal status.
     * - Model NEVER silently swallows/merges or ignores an active financial notification.
     * - Without a local noise basis, SUGGEST_NOISE is completely ignored and KEEP_NEW with low
     *   confidence (< 0.70) NEVER promotes a reliable local voucher to NEEDS_REVIEW.
     * - Displayed reason comes strictly from local closed-set [GatekeeperReasonCode.localSummary].
     */
    private fun applyGatekeeperDecisionSafely(
        local: AiParseResult,
        decision: GatekeeperDecision?
    ): AiParseResult {
        if (decision == null) return local
        val hasLocalNoiseBasis = local.needsReview || local.reasoning.contains("模糊")
        if (decision.action == GatekeeperAction.SUGGEST_NOISE && !hasLocalNoiseBasis) {
            return local
        }
        val genericCategories = setOf("日用", "副业/其他收入", "人情转账")
        val finalCategory = if (decision.suggestedCategory != null &&
            decision.confidence >= 0.75 &&
            local.category in genericCategories &&
            decision.reasonCode != GatekeeperReasonCode.NOISE_CANDIDATE
        ) {
            decision.suggestedCategory
        } else {
            local.category
        }
        val extraNeedsReview = when (decision.action) {
            GatekeeperAction.SUGGEST_MERGE -> !decision.suggestedTargetTxId.isNullOrBlank()
            GatekeeperAction.SUGGEST_NOISE -> hasLocalNoiseBasis
            GatekeeperAction.KEEP_NEW -> false
        }
        val merchantSuggestionSuffix = if (decision.suggestedMerchant != null &&
            isGenericMerchantName(local.merchant) &&
            decision.reasonCode != GatekeeperReasonCode.NOISE_CANDIDATE
        ) {
            "（参考商户:${decision.suggestedMerchant}）"
        } else {
            ""
        }
        val effectiveReasonCode = if (!hasLocalNoiseBasis && decision.reasonCode == GatekeeperReasonCode.NOISE_CANDIDATE) {
            GatekeeperReasonCode.MERCHANT_CATEGORY_CONFIDENT
        } else {
            decision.reasonCode
        }
        val closedReason = "${local.reasoning} [${effectiveReasonCode.localSummary}$merchantSuggestionSuffix]"
        return local.copy(
            category = finalCategory,
            needsReview = local.needsReview || extraNeedsReview,
            reasoning = closedReason,
            aiModeUsed = "deepseek_gatekeeper"
        )
    }

    private fun isGroupAlreadyCommitted(queueId: String, payload: MergedPayload): Boolean {
        if (store.getTransaction(queueId) != null) return true
        // Also check if any source in this group was already linked into an existing transaction (e.g. split funding)
        for (s in payload.sources) {
            if (store.listLinksForSource(s.id).isNotEmpty()) return true
        }
        return false
    }

    fun rescueIgnored(
        txId: String,
        newDirection: TxDirection = TxDirection.EXPENSE,
        expectedRevision: Int? = null
    ): Transaction? = synchronized(finalizeLock) {
        val result = store.runInTransaction {
            val old = store.getTransaction(txId) ?: return@runInTransaction null
            if (expectedRevision != null && old.revision != expectedRevision) return@runInTransaction null
            val now = nowProvider()
            val rescued = old.copy(
                direction = newDirection,
                status = TxStatus.RECORDED,
                category = when (newDirection) {
                    TxDirection.EXPENSE -> "日用"
                    TxDirection.INCOME -> "副业/其他收入"
                    TxDirection.REIMBURSEMENT_OFFSET -> "AA/报销冲抵"
                    TxDirection.REFUND -> "退款冲抵"
                    else -> old.category
                },
                ignoreReason = "",
                rescuedByUser = true,
                updatedAtMs = now,
                revision = old.revision + 1,
                aiReasoning = "[用户手动捞回主账本] ${old.aiReasoning}"
            )
            val change = TransactionChange(
                opType = ChangeOpType.RESCUE,
                affectedTxIds = listOf(old.id),
                beforeRevisions = mapOf(old.id to old.revision),
                afterRevisions = mapOf(old.id to rescued.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().put(BackupCodec.txToJson(old)))
                }.toString(),
                createdAtMs = now
            )
            store.saveTransaction(rescued)
            store.saveChange(change)
            rescued
        }
        if (result != null) {
            store.addLog("USER_RESCUE", "手动将【${result.merchant} ${MoneyMath.formatUnsignedMinor(result.amountMinor, result.currency, result.scale)}】捞回主账本")
            notifyChanged()
        }
        result
    }

    fun markAsInternal(
        txId: String,
        reason: String = "用户手动标为内部互转",
        expectedRevision: Int? = null
    ): TransactionChange? = synchronized(finalizeLock) {
        val change = store.runInTransaction {
            val old = store.getTransaction(txId) ?: return@runInTransaction null
            if (expectedRevision != null && old.revision != expectedRevision) return@runInTransaction null
            val now = nowProvider()
            val updated = old.copy(
                direction = TxDirection.INTERNAL_TRANSFER,
                status = TxStatus.IGNORED,
                category = "内部流转",
                ignoreReason = reason,
                updatedAtMs = now,
                revision = old.revision + 1
            )
            val ch = TransactionChange(
                opType = ChangeOpType.MARK_INTERNAL,
                affectedTxIds = listOf(old.id),
                beforeRevisions = mapOf(old.id to old.revision),
                afterRevisions = mapOf(old.id to updated.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().put(BackupCodec.txToJson(old)))
                }.toString(),
                createdAtMs = now
            )
            store.saveTransaction(updated)
            store.saveChange(ch)
            ch
        }
        if (change != null) notifyChanged()
        change
    }

    fun markAsIgnored(
        txId: String,
        reason: String = "用户手动标为误记/非交易通知",
        expectedRevision: Int? = null
    ): TransactionChange? = synchronized(finalizeLock) {
        val change = store.runInTransaction {
            val old = store.getTransaction(txId) ?: return@runInTransaction null
            if (expectedRevision != null && old.revision != expectedRevision) return@runInTransaction null
            if (old.status == TxStatus.IGNORED && old.direction == TxDirection.IGNORED) return@runInTransaction null
            val now = nowProvider()
            val updated = old.copy(
                direction = TxDirection.IGNORED,
                status = TxStatus.IGNORED,
                category = "忽略提醒",
                ignoreReason = reason,
                updatedAtMs = now,
                revision = old.revision + 1
            )
            val ch = TransactionChange(
                opType = ChangeOpType.EDIT,
                affectedTxIds = listOf(old.id),
                beforeRevisions = mapOf(old.id to old.revision),
                afterRevisions = mapOf(old.id to updated.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().put(BackupCodec.txToJson(old)))
                }.toString(),
                createdAtMs = now
            )
            store.saveTransaction(updated)
            store.saveChange(ch)
            ch
        }
        if (change != null) {
            store.addLog("USER_IGNORE", "手动将账单(${txId.take(8)})标为误记并移出主账本")
            notifyChanged()
        }
        change
    }

    fun saveMerchantCategoryRule(
        merchant: String,
        category: String,
        direction: TxDirection = TxDirection.EXPENSE
    ): UserMerchantRule? = synchronized(finalizeLock) {
        if (direction != TxDirection.EXPENSE && direction != TxDirection.INCOME) return null
        if (category !in AiClient.ALLOWED_CATEGORIES) return null
        if (AiClient.isGenericMerchant(merchant)) return null
        val normKey = AiClient.normalizeMerchantKey(merchant)
        if (normKey.length < 2) return null

        val (saved, _) = store.runInTransaction {
            upsertMerchantRuleLocked(normKey, category, direction.name, nowProvider())
        }
        store.addLog("USER_RULE", "已更新商户分类规则：作用域=${direction.name} -> 分类=$category")
        notifyChanged()
        saved
    }

    private fun upsertMerchantRuleLocked(
        normKey: String,
        category: String,
        scope: String,
        nowMs: Long
    ): Pair<UserMerchantRule, Boolean> {
        val existing = store.listUserRules().filter {
            it.normalizedMerchant == normKey && it.sourceScope.equals(scope, ignoreCase = true)
        }
        if (existing.size == 1 && existing.first().category == category) {
            return existing.first() to false
        }
        val keepId = existing.firstOrNull()?.id ?: UUID.randomUUID().toString()
        for (dup in existing.drop(1)) {
            store.deleteUserRule(dup.id)
        }
        val rule = UserMerchantRule(
            id = keepId,
            sourceScope = scope,
            normalizedMerchant = normKey,
            category = category,
            ruleVersion = (existing.firstOrNull()?.ruleVersion ?: 0) + 1,
            createdAtMs = nowMs
        )
        store.saveUserRule(rule)
        return rule to true
    }

    /**
     * Atomically edits user-facing fields (merchant, category, item summary, direction, review confirmation)
     * with optimistic revision guard and full undo support (including atomic rollback of any saved UserMerchantRule).
     * Audit logs record only op type, short transaction ID, and structured result — never raw user-typed merchant text.
     */
    fun editTransaction(
        txId: String,
        expectedRevision: Int? = null,
        newMerchant: String? = null,
        newCategory: String? = null,
        newItemSummary: String? = null,
        newDirection: TxDirection? = null,
        confirmReviewed: Boolean = false,
        saveMerchantRule: Boolean = false
    ): EditTransactionResult = synchronized(finalizeLock) {
        var savedRuleLogMeta: Pair<String, String>? = null
        val outcome = store.runInTransaction {
            val old = store.getTransaction(txId) ?: return@runInTransaction EditTransactionResult.NotFound
            if (expectedRevision != null && old.revision != expectedRevision) {
                return@runInTransaction EditTransactionResult.RevisionConflict
            }

            val finalMerchant = newMerchant?.trim()?.takeIf { it.isNotEmpty() } ?: old.merchant
            val finalDirection = newDirection ?: old.direction
            val finalSummary = newItemSummary?.trim()?.takeIf { it.isNotEmpty() } ?: old.itemSummary

            val requestedCategory = newCategory?.trim()?.takeIf { it in AiClient.ALLOWED_CATEGORIES }
            val finalCategory = when {
                requestedCategory != null -> requestedCategory
                finalDirection != old.direction -> when (finalDirection) {
                    TxDirection.INTERNAL_TRANSFER -> "内部流转"
                    TxDirection.IGNORED -> "忽略提醒"
                    TxDirection.REFUND -> "退款冲抵"
                    TxDirection.REIMBURSEMENT_OFFSET -> "AA/报销冲抵"
                    TxDirection.INCOME -> AiClient.inferCategory(finalSummary, finalMerchant, TxDirection.INCOME)
                    TxDirection.EXPENSE -> AiClient.inferCategory(finalSummary, finalMerchant, TxDirection.EXPENSE)
                }
                else -> old.category
            }

            val finalStatus = when {
                finalDirection == TxDirection.INTERNAL_TRANSFER || finalDirection == TxDirection.IGNORED -> TxStatus.IGNORED
                old.status == TxStatus.IGNORED -> TxStatus.RECORDED
                confirmReviewed && old.status == TxStatus.NEEDS_REVIEW -> TxStatus.RECORDED
                else -> old.status
            }
            val finalIgnoreReason = when {
                finalStatus != TxStatus.IGNORED -> ""
                old.ignoreReason.isNotBlank() && finalDirection == old.direction -> old.ignoreReason
                finalDirection == TxDirection.INTERNAL_TRANSFER -> "用户手动标为内部互转"
                else -> "用户手动标为误记/非交易通知"
            }
            val finalRescued = old.rescuedByUser || (old.status == TxStatus.IGNORED && finalStatus != TxStatus.IGNORED)
            val finalRelatedTxId = if (confirmReviewed &&
                old.status == TxStatus.NEEDS_REVIEW &&
                old.aiModeUsed == OfficialBillImporter.SOURCE_TYPE_OFFICIAL_BILL &&
                finalDirection != TxDirection.REFUND &&
                finalDirection != TxDirection.REIMBURSEMENT_OFFSET
            ) {
                null
            } else {
                old.relatedTxId
            }

            val changed = finalMerchant != old.merchant ||
                finalCategory != old.category ||
                finalSummary != old.itemSummary ||
                finalDirection != old.direction ||
                finalStatus != old.status ||
                finalIgnoreReason != old.ignoreReason ||
                finalRelatedTxId != old.relatedTxId

            val now = nowProvider()
            var savedRule: UserMerchantRule? = null
            var savedRuleModified = false
            var priorRulesForUndo: List<UserMerchantRule> = emptyList()
            if (saveMerchantRule &&
                (finalDirection == TxDirection.EXPENSE || finalDirection == TxDirection.INCOME) &&
                !AiClient.isGenericMerchant(finalMerchant) &&
                finalCategory in AiClient.ALLOWED_CATEGORIES
            ) {
                val normKey = AiClient.normalizeMerchantKey(finalMerchant)
                if (normKey.length >= 2) {
                    priorRulesForUndo = store.listUserRules().filter {
                        it.normalizedMerchant == normKey && it.sourceScope.equals(finalDirection.name, ignoreCase = true)
                    }
                    val (rule, modified) = upsertMerchantRuleLocked(normKey, finalCategory, finalDirection.name, now)
                    savedRule = rule
                    savedRuleModified = modified
                    if (modified) {
                        savedRuleLogMeta = finalDirection.name to finalCategory
                    }
                }
            }

            if (!changed) {
                return@runInTransaction if (savedRule != null) {
                    EditTransactionResult.RuleOnlySaved(old)
                } else {
                    EditTransactionResult.NoChange
                }
            }

            val updated = old.copy(
                merchant = finalMerchant,
                category = finalCategory,
                itemSummary = finalSummary,
                direction = finalDirection,
                status = finalStatus,
                ignoreReason = finalIgnoreReason,
                rescuedByUser = finalRescued,
                relatedTxId = finalRelatedTxId,
                updatedAtMs = now,
                revision = old.revision + 1
            )
            val inverseObj = JSONObject().apply {
                put("transactions", JSONArray().put(BackupCodec.txToJson(old)))
                if (savedRule != null && savedRuleModified) {
                    put("ruleUndo", JSONObject().apply {
                        put("expectedRuleId", savedRule.id)
                        put("expectedRuleVersion", savedRule.ruleVersion)
                        put("normalizedMerchant", savedRule.normalizedMerchant)
                        put("sourceScope", savedRule.sourceScope)
                        put("restoreRules", JSONArray().apply {
                            for (pr in priorRulesForUndo) {
                                put(JSONObject().apply {
                                    put("id", pr.id)
                                    put("sourceScope", pr.sourceScope)
                                    put("normalizedMerchant", pr.normalizedMerchant)
                                    put("category", pr.category)
                                    put("ruleVersion", pr.ruleVersion)
                                    put("createdAtMs", pr.createdAtMs)
                                })
                            }
                        })
                    })
                }
            }
            val ch = TransactionChange(
                opType = ChangeOpType.EDIT,
                affectedTxIds = listOf(old.id),
                beforeRevisions = mapOf(old.id to old.revision),
                afterRevisions = mapOf(old.id to updated.revision),
                inversePayloadJson = inverseObj.toString(),
                createdAtMs = now
            )
            store.saveTransaction(updated)
            store.saveChange(ch)
            EditTransactionResult.Updated(updated, ch, ruleSaved = savedRule != null)
        }

        if (savedRuleLogMeta != null) {
            store.addLog(
                "USER_RULE",
                "已更新商户分类规则：账单(${txId.take(8)}) 作用域=${savedRuleLogMeta!!.first} -> 分类=${savedRuleLogMeta!!.second}"
            )
        }
        when (outcome) {
            is EditTransactionResult.Updated -> {
                val tx = outcome.transaction
                store.addLog(
                    "USER_EDIT",
                    "已更新账单(${tx.id.take(8)})：方向=${tx.direction.name} / 分类=${tx.category} / 状态=${tx.status.name} / v${tx.revision}"
                )
                notifyChanged()
            }
            is EditTransactionResult.RuleOnlySaved -> {
                notifyChanged()
            }
            else -> Unit
        }
        outcome
    }

    /**
     * Parses and idempotently reconciles an official WeChat (.xlsx/.csv/.zip) or Alipay (.csv/.zip)
     * statement into the local ledger.
     * - Obeys strict lock hierarchy replayLock -> finalizeLock -> bufferLock.
     * - Strong platform order IDs (canonical scr_<hash>) provide symmetric cross-channel idempotency
     *   in BOTH ingestion orders (Screen -> Bill and Bill -> Screen).
     * - NEVER silently auto-merges on fuzzy amount/time/channel similarity when the existing
     *   transaction lacks a matching strong order ID: instead preserves the bill row as an independent
     *   NEEDS_REVIEW transaction linked to the candidate so the user can either merge-backfill or
     *   confirm both as distinct transactions (preventing silent loss of consecutive same-amount spends).
     */
    fun importOfficialBillBytes(
        bytes: ByteArray,
        password: CharArray? = null,
        fileNameHint: String = "",
        zoneId: java.time.ZoneId = java.time.ZoneId.systemDefault()
    ): BillImportReport {
        val doc = OfficialBillImporter.parseBytes(
            bytes = bytes,
            password = password,
            fileNameHint = fileNameHint,
            zoneId = zoneId,
            profile = profile
        )
        return importOfficialBillDocument(doc)
    }

    fun importOfficialBillDocument(doc: ParsedBillDocument): BillImportReport {
        var inserted = 0
        var backfilled = 0
        var skippedDuplicate = 0
        var internalCount = 0
        var needsReview = 0

        synchronized(replayLock) {
            flushExpired(forceAll = true)
            synchronized(finalizeLock) {
                val isRestoringNow = synchronized(bufferLock) { restoring }
                if (isRestoringNow) {
                    throw BillImportException("正在恢复备份，请稍后再导入官方账单")
                }
                val userRules = store.listUserRules()
                val orderedRows = doc.rows.sortedBy { it.occurredAtMs }

                for (row in orderedRows) {
                    // 1. Strict strong-ID & row-fingerprint idempotency
                    //    (symmetric with ScreenBillParser canonical scr_ / scr_ref_ event hashes)
                    if (store.hasActiveSourceExternalId(row.externalId) ||
                        store.hasActiveSourceFingerprint(row.shortFingerprint)
                    ) {
                        skippedDuplicate++
                        continue
                    }

                    // For refund rows, resolve exact strong-ID parent expense link (supporting both identical orderNo
                    // and Alipay "<origOrderNo>_<refundSeq>" convention) before falling back to heuristic lookup.
                    val explicitRefundRelatedTxId: String? = if (row.direction == TxDirection.REFUND && !row.orderNo.isNullOrBlank()) {
                        val baseOrder = row.orderNo.substringBefore('_')
                        val parentExtId = ScreenBillParser.hashOrderId(row.platform.appPackage, baseOrder)
                        store.findActiveTransactionsByExternalId(parentExtId)
                            .firstOrNull { it.direction == TxDirection.EXPENSE }?.id
                    } else {
                        null
                    }

                    // 2. Weak similarity check (NO silent auto-merge without matching strong order ID!):
                    //    If existing active transaction(s) match by amount/time/channel/merchant without a
                    //    matching platform order ID, keep this official bill row as a SEPARATE independent
                    //    NEEDS_REVIEW transaction so consecutive same-amount spends are NEVER swallowed,
                    //    while offering 1-tap merge-backfill or confirm-independent in the detail sheet.
                    val weakCandidates = if (row.direction != TxDirection.INTERNAL_TRANSFER) {
                        findOfficialBillWeakCandidatesLocked(row)
                    } else {
                        emptyList()
                    }

                    val reviewReason: String?
                    val suspectedDupTargetId: String?
                    when {
                        weakCandidates.size == 1 -> {
                            val cand = weakCandidates.single()
                            suspectedDupTargetId = cand.id
                            reviewReason = "官方账单导入：3分钟内存在 1 笔同额同渠道既有记录（${cand.merchant}），因既有记录缺少平台单号未自动合并；可一键合并回填或确认为独立记录。"
                        }
                        weakCandidates.size > 1 -> {
                            suspectedDupTargetId = null
                            reviewReason = "官方账单导入：3分钟内存在 ${weakCandidates.size} 笔同额同渠道既有记录，因缺少平台单号未自动合并；请核对是否为独立记录。"
                        }
                        else -> {
                            suspectedDupTargetId = null
                            reviewReason = row.needsReviewReason
                        }
                    }

                    val insertedTx = insertNewOfficialBillTransactionLocked(
                        row = row,
                        userRules = userRules,
                        reviewReason = reviewReason,
                        explicitRelatedTxId = explicitRefundRelatedTxId ?: suspectedDupTargetId
                    )
                    inserted++
                    if (insertedTx.direction == TxDirection.INTERNAL_TRANSFER) {
                        internalCount++
                    }
                    if (insertedTx.status == TxStatus.NEEDS_REVIEW) {
                        needsReview++
                    }
                }
            }
        }

        val report = BillImportReport(
            platformName = doc.platform.appName,
            totalRowsParsed = doc.rows.size,
            insertedCount = inserted,
            backfilledCount = backfilled,
            skippedDuplicateCount = skippedDuplicate,
            skippedNonCompletedCount = doc.skippedNonCompletedCount,
            internalTransferCount = internalCount,
            needsReviewCount = needsReview,
            skippedMalformedCount = doc.skippedMalformedCount,
            skippedUnsupportedCurrencyCount = doc.skippedUnsupportedCurrencyCount
        )
        store.addLog(
            "BILL_IMPORT",
            "${report.platformName}官方账单对账完成：新增 ${report.insertedCount}、待核对 ${report.needsReviewCount}、重复跳过 ${report.skippedDuplicateCount}、内部互转 ${report.internalTransferCount}、跳过非成交 ${report.skippedNonCompletedCount}、格式异常 ${report.skippedMalformedCount}"
        )
        if (inserted > 0 || backfilled > 0) {
            notifyChanged()
        }
        return report
    }

    /**
     * Explicit user-confirmed merge of a pending official-bill transaction into an existing
     * notification-captured transaction (e.g. upgrading "未知商户" with the official bill's real
     * merchant/item/category while moving the official bill's TransactionSource link onto targetTx
     * so future re-imports remain 100% idempotent). Fully guarded by revisions and undoable.
     */
    fun mergeOfficialBillIntoTransaction(
        billTxId: String,
        targetTxId: String,
        expectedBillRevision: Int? = null,
        expectedTargetRevision: Int? = null
    ): Pair<Transaction, TransactionChange>? = synchronized(finalizeLock) {
        if (billTxId == targetTxId) return@synchronized null
        val userRules = store.listUserRules()
        val res = store.runInTransaction {
            val billTx = store.getTransaction(billTxId) ?: return@runInTransaction null
            val targetTx = store.getTransaction(targetTxId) ?: return@runInTransaction null
            if (billTx.status == TxStatus.REVERTED ||
                (targetTx.status != TxStatus.RECORDED && targetTx.status != TxStatus.NEEDS_REVIEW)
            ) {
                return@runInTransaction null
            }
            if (billTx.amountMinor != targetTx.amountMinor || billTx.currency != targetTx.currency) {
                return@runInTransaction null
            }
            val isRefundIncomePair = (billTx.direction == TxDirection.REFUND && targetTx.direction == TxDirection.INCOME) ||
                (billTx.direction == TxDirection.INCOME && targetTx.direction == TxDirection.REFUND)
            val isRefundUpgrade = billTx.direction == TxDirection.REFUND && targetTx.direction == TxDirection.INCOME
            val compatibleDir = billTx.direction == targetTx.direction ||
                (billTx.direction == TxDirection.INCOME && targetTx.direction == TxDirection.REIMBURSEMENT_OFFSET) ||
                (billTx.direction == TxDirection.REIMBURSEMENT_OFFSET && targetTx.direction == TxDirection.INCOME) ||
                isRefundIncomePair
            if (!compatibleDir) return@runInTransaction null
            if (expectedBillRevision != null && billTx.revision != expectedBillRevision) {
                return@runInTransaction null
            }
            if (expectedTargetRevision != null && targetTx.revision != expectedTargetRevision) {
                return@runInTransaction null
            }

            val billPaired = store.listSourcesForTransaction(billTx.id)
            val targetPaired = store.listSourcesForTransaction(targetTx.id)
            val billSources = billPaired.map { it.first }
            val isOfficialBillMerge = billSources.any { it.sourceType == OfficialBillImporter.SOURCE_TYPE_OFFICIAL_BILL }
            val isLinkedCrossChannelReviewMerge = billTx.status == TxStatus.NEEDS_REVIEW && billTx.relatedTxId == targetTx.id
            if (!isOfficialBillMerge && !isLinkedCrossChannelReviewMerge) {
                return@runInTransaction null
            }

            val now = nowProvider()
            val targetGeneric = isAcquirerOrBankGenericMerchant(targetTx.merchant)
            val billConcrete = !isAcquirerOrBankGenericMerchant(billTx.merchant)
            val shouldUpgradeMerchant = (targetGeneric && billConcrete) ||
                (isGenericMerchantName(targetTx.merchant) && !isGenericMerchantName(billTx.merchant))
            val finalMerchant = if (shouldUpgradeMerchant) billTx.merchant else targetTx.merchant

            val finalSummary = if ((targetTx.itemSummary.startsWith("未知商户") || targetTx.itemSummary == "${targetTx.merchant} 交易") &&
                billTx.itemSummary.length >= 2 && !billTx.itemSummary.startsWith("未知商户")
            ) {
                billTx.itemSummary
            } else {
                targetTx.itemSummary
            }

            val finalDirection = if (isRefundIncomePair) TxDirection.REFUND else targetTx.direction
            val genericCategories = setOf("日用", "副业/其他收入", "人情转账")
            val userRule = AiClient.matchUserMerchantRule(userRules, finalMerchant, finalDirection)
            val finalCategory = when {
                userRule != null -> userRule.category
                isRefundUpgrade -> billTx.category.ifBlank { "退款" }
                targetTx.category in genericCategories && billTx.category !in genericCategories -> billTx.category
                shouldUpgradeMerchant && targetTx.category in genericCategories -> {
                    AiClient.inferCategory("$finalSummary $finalMerchant", finalMerchant, finalDirection)
                }
                else -> targetTx.category
            }

            val finalPaymentMethod = if (targetTx.paymentMethod in setOf("微信", "支付宝", "默认钱包", "") &&
                billTx.paymentMethod.isNotBlank()
            ) {
                billTx.paymentMethod
            } else {
                targetTx.paymentMethod
            }

            val updatedChannels = (targetTx.sourceChannels + billTx.sourceChannels).distinct()
            val suffix = when {
                isRefundIncomePair -> " [用户确认合并退款入账核验]"
                shouldUpgradeMerchant -> " [用户确认合并官方账单回填]"
                else -> " [用户确认合并官方账单核验]"
            }
            val finalRelatedTxId = if (finalDirection == TxDirection.REFUND && targetTx.relatedTxId.isNullOrBlank()) {
                store.findRecentExpenseForRefund(
                    amountMinor = targetTx.amountMinor,
                    currency = targetTx.currency,
                    merchant = finalMerchant,
                    sinceMs = targetTx.occurredAtMs - 30L * 86400_000L
                )?.id ?: targetTx.relatedTxId
            } else {
                targetTx.relatedTxId
            }
            val updatedTarget = targetTx.copy(
                direction = finalDirection,
                merchant = finalMerchant,
                itemSummary = finalSummary,
                category = finalCategory,
                paymentMethod = finalPaymentMethod,
                sourceChannels = updatedChannels,
                mergedNotifications = targetTx.mergedNotifications + billTx.mergedNotifications,
                status = if (targetTx.status == TxStatus.NEEDS_REVIEW) TxStatus.RECORDED else targetTx.status,
                relatedTxId = finalRelatedTxId,
                updatedAtMs = now,
                revision = targetTx.revision + 1,
                aiReasoning = targetTx.aiReasoning + suffix
            )
            val revertedBill = billTx.copy(
                status = TxStatus.REVERTED,
                updatedAtMs = now,
                revision = billTx.revision + 1
            )

            val movedLinks = billPaired.map { (src, oldLink) ->
                TransactionSourceLink(
                    transactionId = updatedTarget.id,
                    sourceId = src.id,
                    linkRole = SourceLinkRole.CORROBORATING_CHANNEL,
                    candidateId = oldLink.candidateId
                )
            }
            val priorLinks = targetPaired.map { it.second } + billPaired.map { it.second }
            val change = TransactionChange(
                opType = ChangeOpType.MERGE,
                affectedTxIds = listOf(targetTx.id, billTx.id),
                beforeRevisions = mapOf(targetTx.id to targetTx.revision, billTx.id to billTx.revision),
                afterRevisions = mapOf(targetTx.id to updatedTarget.revision, billTx.id to revertedBill.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().apply {
                        put(BackupCodec.txToJson(targetTx))
                        put(BackupCodec.txToJson(billTx))
                    })
                    put("restoreLinksTxIds", JSONArray().apply {
                        put(targetTx.id)
                        put(billTx.id)
                    })
                    put("restoreLinks", JSONArray().apply {
                        for (l in priorLinks) {
                            put(JSONObject().apply {
                                put("transactionId", l.transactionId)
                                put("sourceId", l.sourceId)
                                put("linkRole", l.linkRole.name)
                                put("candidateId", l.candidateId ?: JSONObject.NULL)
                            })
                        }
                    })
                }.toString(),
                createdAtMs = now
            )

            // Detach from billTx before saving REVERTED status, and attach to updatedTarget atomically
            store.deleteLinksForTransaction(billTx.id)
            store.saveTransactionBundle(
                transactions = listOf(updatedTarget, revertedBill),
                sources = emptyList(),
                links = movedLinks,
                change = change
            )
            updatedTarget to change
        }

        if (res != null) {
            store.addLog(
                "BILL_MERGE",
                "已手动合并官方账单(${billTxId.take(8)})至账单(${targetTxId.take(8)}) -> 状态=${res.first.status.name} / v${res.first.revision}"
            )
            notifyChanged()
        }
        res
    }

    sealed class DetailMergeAction {
        abstract val target: Transaction
        data class EqualMerge(override val target: Transaction) : DetailMergeAction()
        data class SplitFundingLink(override val target: Transaction) : DetailMergeAction()
    }

    /**
     * Unified read-only resolver used by transaction detail UI to determine whether a NEEDS_REVIEW
     * transaction has a valid explicit merge action (equal-amount corroboration OR composite split-funding link).
     */
    fun findDetailMergeAction(txId: String): DetailMergeAction? {
        val tx = store.getTransaction(txId) ?: return null
        if (tx.status != TxStatus.NEEDS_REVIEW || tx.relatedTxId.isNullOrBlank()) return null
        val target = store.getTransaction(tx.relatedTxId) ?: return null
        if (target.id == tx.id || (target.status != TxStatus.RECORDED && target.status != TxStatus.NEEDS_REVIEW)) return null
        if (tx.currency != target.currency) return null

        val compatibleDir = tx.direction == target.direction ||
            (tx.direction == TxDirection.INCOME && target.direction == TxDirection.REIMBURSEMENT_OFFSET) ||
            (tx.direction == TxDirection.REIMBURSEMENT_OFFSET && target.direction == TxDirection.INCOME) ||
            (tx.direction == TxDirection.REFUND && target.direction == TxDirection.INCOME) ||
            (tx.direction == TxDirection.INCOME && target.direction == TxDirection.REFUND)

        if (tx.amountMinor == target.amountMinor && compatibleDir) {
            return DetailMergeAction.EqualMerge(target)
        }
        if (tx.direction == TxDirection.EXPENSE &&
            target.direction == TxDirection.EXPENSE &&
            tx.amountMinor > 0L &&
            tx.amountMinor < target.amountMinor &&
            findUnlinkedSplitPartCandidateId(target.id, tx.amountMinor, tx.currency) != null
        ) {
            return DetailMergeAction.SplitFundingLink(target)
        }
        return null
    }

    private fun findUnlinkedSplitPartCandidateId(
        compositeTxId: String,
        partAmountMinor: Long,
        currency: String
    ): String? {
        val paired = store.listSourcesForTransaction(compositeTxId)
        val linkedSplitCandIds = paired
            .filter { it.second.linkRole == SourceLinkRole.SPLIT_FUNDING }
            .mapNotNull { it.second.candidateId }
            .toSet()
        for ((src, _) in paired) {
            val match = src.amountCandidates.firstOrNull { cand ->
                cand.role == AmountRole.SPLIT_PART &&
                    cand.currency == currency &&
                    cand.amountMinor == partAmountMinor &&
                    cand.candidateId !in linkedSplitCandIds
            }
            if (match != null) return match.candidateId
        }
        return null
    }

    /**
     * Explicit user confirmation to link a NEEDS_REVIEW split-funding debit (e.g., 15.00 bank card)
     * onto its parent composite payment (e.g., 25.00 = 10.00 balance + 15.00 bank card).
     * Keeps equal-amount merge checks untouched, atomically reverts the duplicate split row so monthly
     * totals count 25.00 once, preserves both sources, and writes a full undoable TransactionChange.
     */
    fun linkSplitFundingCandidate(
        splitTxId: String,
        compositeTxId: String,
        expectedSplitRevision: Int? = null,
        expectedCompositeRevision: Int? = null
    ): Pair<Transaction, TransactionChange>? = synchronized(finalizeLock) {
        if (splitTxId == compositeTxId) return@synchronized null
        val res = store.runInTransaction {
            val splitTx = store.getTransaction(splitTxId) ?: return@runInTransaction null
            val targetTx = store.getTransaction(compositeTxId) ?: return@runInTransaction null
            if (splitTx.status != TxStatus.NEEDS_REVIEW || splitTx.relatedTxId != targetTx.id) {
                return@runInTransaction null
            }
            if (targetTx.status != TxStatus.RECORDED && targetTx.status != TxStatus.NEEDS_REVIEW) return@runInTransaction null
            if (splitTx.direction != TxDirection.EXPENSE || targetTx.direction != TxDirection.EXPENSE) {
                return@runInTransaction null
            }
            if (splitTx.currency != targetTx.currency || splitTx.amountMinor <= 0L || splitTx.amountMinor >= targetTx.amountMinor) {
                return@runInTransaction null
            }
            if (expectedSplitRevision != null && splitTx.revision != expectedSplitRevision) {
                return@runInTransaction null
            }
            if (expectedCompositeRevision != null && targetTx.revision != expectedCompositeRevision) {
                return@runInTransaction null
            }

            val partCandidateId = findUnlinkedSplitPartCandidateId(targetTx.id, splitTx.amountMinor, splitTx.currency)
                ?: return@runInTransaction null

            val splitPaired = store.listSourcesForTransaction(splitTx.id)
            val targetPaired = store.listSourcesForTransaction(targetTx.id)
            val now = nowProvider()

            val updatedChannels = (targetTx.sourceChannels + splitTx.sourceChannels).distinct()
            val updatedTarget = targetTx.copy(
                sourceChannels = updatedChannels,
                mergedNotifications = targetTx.mergedNotifications + splitTx.mergedNotifications,
                updatedAtMs = now,
                revision = targetTx.revision + 1,
                aiReasoning = "${targetTx.aiReasoning} [用户确认关联组合支付分摊来源]"
            )
            val revertedSplit = splitTx.copy(
                status = TxStatus.REVERTED,
                updatedAtMs = now,
                revision = splitTx.revision + 1
            )
            val movedLinks = splitPaired.map { (src, _) ->
                TransactionSourceLink(
                    transactionId = updatedTarget.id,
                    sourceId = src.id,
                    linkRole = SourceLinkRole.SPLIT_FUNDING,
                    candidateId = partCandidateId
                )
            }
            val priorLinks = targetPaired.map { it.second } + splitPaired.map { it.second }
            val change = TransactionChange(
                opType = ChangeOpType.MERGE,
                affectedTxIds = listOf(targetTx.id, splitTx.id),
                beforeRevisions = mapOf(targetTx.id to targetTx.revision, splitTx.id to splitTx.revision),
                afterRevisions = mapOf(targetTx.id to updatedTarget.revision, splitTx.id to revertedSplit.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().apply {
                        put(BackupCodec.txToJson(targetTx))
                        put(BackupCodec.txToJson(splitTx))
                    })
                    put("restoreLinksTxIds", JSONArray().apply {
                        put(targetTx.id)
                        put(splitTx.id)
                    })
                    put("restoreLinks", JSONArray().apply {
                        for (l in priorLinks) {
                            put(JSONObject().apply {
                                put("transactionId", l.transactionId)
                                put("sourceId", l.sourceId)
                                put("linkRole", l.linkRole.name)
                                put("candidateId", l.candidateId ?: JSONObject.NULL)
                            })
                        }
                    })
                }.toString(),
                createdAtMs = now
            )

            store.deleteLinksForTransaction(splitTx.id)
            store.saveTransactionBundle(
                transactions = listOf(updatedTarget, revertedSplit),
                sources = emptyList(),
                links = movedLinks,
                change = change
            )
            updatedTarget to change
        }

        if (res != null) {
            store.addLog("SPLIT_LINK", "用户已将待核对分摊记录手动关联至组合支付主单(${compositeTxId.take(8)})")
            notifyChanged()
        }
        res
    }

    private fun isBillChannelCompatible(
        row: ParsedBillRow,
        tx: Transaction,
        existingSources: List<Pair<TransactionSource, TransactionSourceLink>>
    ): Boolean {
        val otherPkg = if (row.platform == OfficialBillPlatform.WECHAT) {
            ScreenBillParser.PKG_ALIPAY
        } else {
            ScreenBillParser.PKG_WECHAT
        }
        if (existingSources.any { it.first.appPackage == otherPkg }) return false
        val acquirerMatches = matchesPlatformAcquirer(row.platform.appPackage, "${tx.sanitizedText} ${tx.paymentMethod}")
        return row.platform.appName in tx.sourceChannels ||
            tx.paymentMethod.contains(row.platform.appName) ||
            existingSources.any { it.first.appPackage == row.platform.appPackage } ||
            acquirerMatches
    }

    private fun findOfficialBillWeakCandidatesLocked(row: ParsedBillRow): List<Transaction> {
        val rawCandidates = store.findBackfillCandidates(
            amountMinor = row.amountMinor,
            currency = row.currency,
            sinceMs = row.occurredAtMs - BILL_RECONCILE_WINDOW_MS,
            untilMs = row.occurredAtMs + BILL_RECONCILE_WINDOW_MS
        )
        val rowHasConcreteMerchant = !AiClient.isGenericMerchant(row.merchant)
        return rawCandidates.filter { tx ->
            val dirMatches = when (row.direction) {
                TxDirection.EXPENSE -> tx.direction == TxDirection.EXPENSE
                TxDirection.INCOME -> tx.direction == TxDirection.INCOME || tx.direction == TxDirection.REIMBURSEMENT_OFFSET
                TxDirection.REIMBURSEMENT_OFFSET -> tx.direction == TxDirection.REIMBURSEMENT_OFFSET || tx.direction == TxDirection.INCOME
                TxDirection.REFUND -> tx.direction == TxDirection.REFUND
                else -> false
            }
            if (!dirMatches) return@filter false

            val existingSources = store.listSourcesForTransaction(tx.id)
            if (existingSources.any { it.first.sourceType == OfficialBillImporter.SOURCE_TYPE_OFFICIAL_BILL }) {
                return@filter false
            }
            if (!isBillChannelCompatible(row, tx, existingSources)) return@filter false

            // Reject if existing tx already carries a DIFFERENT strong platform order ID
            val conflictingOrder = existingSources.any { (src, _) ->
                !src.externalId.isNullOrBlank() &&
                    src.externalId != row.externalId &&
                    src.externalId != row.screenCompatibleExternalId
            }
            if (conflictingOrder) return@filter false

            val existingGeneric = AiClient.isGenericMerchant(tx.merchant)
            val merchantCompatible = existingGeneric ||
                !rowHasConcreteMerchant ||
                tx.merchant.contains(row.merchant) ||
                row.merchant.contains(tx.merchant)
            merchantCompatible
        }
    }

    private fun insertNewOfficialBillTransactionLocked(
        row: ParsedBillRow,
        userRules: List<UserMerchantRule>,
        reviewReason: String?,
        explicitRelatedTxId: String? = null
    ): Transaction {
        val now = nowProvider()
        val sanitizedMerchant = PrivacySanitizer.sanitize(row.merchant, profile).first.trim().ifBlank { row.merchant }
        val sanitizedItem = PrivacySanitizer.sanitize(row.itemSummary, profile).first.trim().ifBlank { row.itemSummary }

        val userRule = AiClient.matchUserMerchantRule(userRules, sanitizedMerchant, row.direction)
        val officialCat = AiClient.mapOfficialAlipayCategory(row.officialCategory, row.direction)
        val finalCategory = when {
            userRule != null -> userRule.category
            officialCat != null -> officialCat
            else -> AiClient.inferCategory("${row.tradeType} $sanitizedItem $sanitizedMerchant", sanitizedMerchant, row.direction)
        }

        val status = when {
            reviewReason != null -> TxStatus.NEEDS_REVIEW
            row.direction == TxDirection.INTERNAL_TRANSFER || row.direction == TxDirection.IGNORED -> TxStatus.IGNORED
            else -> TxStatus.RECORDED
        }
        val ignoreReason = if (status == TxStatus.IGNORED) {
            "${row.platform.appName}官方账单判定为内部流转/不计收支（${row.tradeType.ifBlank { row.officialCategory.ifBlank { "中性交易" } }}）。"
        } else {
            ""
        }
        val reasoning = reviewReason ?: when (row.direction) {
            TxDirection.INTERNAL_TRANSFER -> ignoreReason
            TxDirection.REFUND -> "${row.platform.appName}官方账单导入：商户退款冲抵支出。"
            TxDirection.REIMBURSEMENT_OFFSET -> "${row.platform.appName}官方账单导入：群收款/AA分摊返还冲抵。"
            TxDirection.INCOME -> "${row.platform.appName}官方账单导入：真实资金收入。"
            else -> "${row.platform.appName}官方账单导入：补齐离线消费记录。"
        }

        val relatedTxId = explicitRelatedTxId ?: if (row.direction == TxDirection.REFUND) {
            store.findRecentExpenseForRefund(
                amountMinor = row.amountMinor,
                currency = row.currency,
                merchant = sanitizedMerchant,
                sinceMs = row.occurredAtMs - 30L * 86400_000L
            )?.id
        } else {
            null
        }

        val (deepLink, deepLinkLabel) = DEEP_LINKS[row.platform.appPackage]
            ?: ("walletwatcher://detail" to "查看${row.platform.appName}原账单")

        val txId = UUID.randomUUID().toString()
        val tx = Transaction(
            id = txId,
            occurredAtMs = row.occurredAtMs,
            observedAtMs = now,
            updatedAtMs = now,
            revision = 1,
            direction = row.direction,
            amountMinor = row.amountMinor,
            currency = row.currency,
            scale = row.scale,
            merchant = sanitizedMerchant,
            itemSummary = sanitizedItem,
            category = finalCategory,
            paymentMethod = row.paymentMethod,
            sourceChannels = listOf("${row.platform.appName}官方账单"),
            mergedNotifications = 1,
            status = status,
            ignoreReason = ignoreReason,
            deepLink = deepLink,
            deepLinkLabel = deepLinkLabel,
            sanitizedText = row.sanitizedSummaryLine,
            aiModeUsed = OfficialBillImporter.SOURCE_TYPE_OFFICIAL_BILL,
            aiReasoning = reasoning,
            relatedTxId = relatedTxId
        )

        val billSource = buildBillTransactionSource(row, sanitizedMerchant, now)
        val link = TransactionSourceLink(
            transactionId = tx.id,
            sourceId = billSource.id,
            linkRole = SourceLinkRole.PRIMARY_PAYMENT,
            candidateId = "c1"
        )

        store.saveTransactionBundle(
            transactions = listOf(tx),
            sources = listOf(billSource),
            links = listOf(link),
            change = null
        )
        return tx
    }

    private fun buildBillTransactionSource(
        row: ParsedBillRow,
        sanitizedMerchant: String,
        nowMs: Long
    ): TransactionSource {
        val role = when (row.direction) {
            TxDirection.EXPENSE -> AmountRole.PAID
            else -> AmountRole.PRINCIPAL
        }
        return TransactionSource(
            id = UUID.randomUUID().toString(),
            sourceType = OfficialBillImporter.SOURCE_TYPE_OFFICIAL_BILL,
            appPackage = row.platform.appPackage,
            appName = "${row.platform.appName}官方账单",
            externalId = row.externalId,
            observedAtMs = nowMs,
            sourceEventTimeMs = row.occurredAtMs,
            amountCandidates = listOf(
                AmountCandidate(
                    candidateId = "c1",
                    amountMinor = row.amountMinor,
                    currency = row.currency,
                    scale = row.scale,
                    role = role
                )
            ),
            matcherVersion = "v3-bill-import-1",
            shortFingerprint = row.shortFingerprint,
            cardTail = CARD_TAIL_REGEX.find(row.paymentMethod)?.groupValues?.getOrNull(1),
            merchantHint = if (sanitizedMerchant == "未知商户") "" else sanitizedMerchant,
            channelLabel = row.paymentMethod
        )
    }

    fun markAsReimbursementOffset(
        txId: String,
        relatedExpenseId: String? = null,
        expectedRevision: Int? = null
    ): TransactionChange? = synchronized(finalizeLock) {
        val change = store.runInTransaction {
            val old = store.getTransaction(txId) ?: return@runInTransaction null
            if (expectedRevision != null && old.revision != expectedRevision) return@runInTransaction null
            val now = nowProvider()
            val updated = old.copy(
                direction = TxDirection.REIMBURSEMENT_OFFSET,
                status = TxStatus.RECORDED,
                category = "AA/报销冲抵",
                relatedTxId = relatedExpenseId ?: old.relatedTxId,
                updatedAtMs = now,
                revision = old.revision + 1
            )
            val ch = TransactionChange(
                opType = ChangeOpType.MARK_OFFSET,
                affectedTxIds = listOf(old.id),
                beforeRevisions = mapOf(old.id to old.revision),
                afterRevisions = mapOf(old.id to updated.revision),
                inversePayloadJson = JSONObject().apply {
                    put("transactions", JSONArray().put(BackupCodec.txToJson(old)))
                }.toString(),
                createdAtMs = now
            )
            store.saveTransaction(updated)
            store.saveChange(ch)
            ch
        }
        if (change != null) notifyChanged()
        change
    }

    /**
     * Splits a wrongly merged transaction back into independent transactions per linked source.
     * Refuses to fabricate splits for legacy rows marked legacyMissingSources = true.
     */
    fun splitMergedTransaction(txId: String, expectedRevision: Int? = null): Pair<List<Transaction>, TransactionChange>? =
        synchronized(finalizeLock) {
            val out = store.runInTransaction {
                val old = store.getTransaction(txId) ?: return@runInTransaction null
                if (expectedRevision != null && old.revision != expectedRevision) return@runInTransaction null
                if (old.legacyMissingSources) return@runInTransaction null
                val paired = store.listSourcesForTransaction(txId)
                if (paired.size < 2) return@runInTransaction null

                val now = nowProvider()
                val oldLinks = paired.map { it.second }
                val currentSourceIds = paired.map { it.first.id }.toSet()

                // Prefer exact merge-boundary restoration when an auto-merge (or boundary-recorded MERGE)
                // saved both complete pre-merge transaction snapshots and their exact source-link topologies.
                // Strictly verifies MERGE.afterRevisions == old.revision so post-merge edits/status changes are
                // NEVER silently overwritten, and NEVER falls back to legacy per-source split on revision conflict!
                when (val boundaryLookup = findMatchingMergeBoundaryRestore(
                    tx = old,
                    currentLinks = oldLinks
                )) {
                    is MergeBoundaryLookup.PostMergeModified -> {
                        store.addLog(
                            "SPLIT_BLOCKED",
                            "合并账单(${old.id.take(8)})在合并后存在编辑或状态变更(v${old.revision})，为防止覆盖后编辑或拆散原合法组，已阻止直接拆分"
                        )
                        return@runInTransaction null
                    }
                    is MergeBoundaryLookup.ExactMatch -> {
                        val existingIncoming = store.getTransaction(boundaryLookup.prevIncoming.id)
                        val incomingLinksNow = store.listSourcesForTransaction(boundaryLookup.prevIncoming.id)
                        val incomingValid = when (boundaryLookup.expectedIncomingStatus) {
                            "ABSENT" -> existingIncoming == null && incomingLinksNow.isEmpty()
                            "REVERTED" -> existingIncoming != null &&
                                existingIncoming.status == TxStatus.REVERTED &&
                                (boundaryLookup.expectedIncomingRev == null || existingIncoming.revision == boundaryLookup.expectedIncomingRev) &&
                                incomingLinksNow.isEmpty()
                            else -> false
                        }
                        if (!incomingValid) {
                            store.addLog(
                                "SPLIT_BLOCKED",
                                "合并账单(${old.id.take(8)})拆出目标状态或链接已被修改，已阻止直接拆分"
                            )
                            return@runInTransaction null
                        }
                        val restoredPrimary = boundaryLookup.prevPrimary.copy(
                            sanitizedText = boundaryLookup.prevPrimary.sanitizedText.ifBlank { old.sanitizedText },
                            updatedAtMs = now,
                            revision = old.revision + 1
                        )
                        val restoredIncoming = boundaryLookup.prevIncoming.copy(
                            sanitizedText = boundaryLookup.prevIncoming.sanitizedText.ifBlank { existingIncoming?.sanitizedText.orEmpty() },
                            updatedAtMs = now,
                            revision = (existingIncoming?.revision ?: 0) + 1
                        )
                        val affectedIds = listOf(old.id, restoredIncoming.id)
                        val beforeRevs = buildMap {
                            put(old.id, old.revision)
                            if (existingIncoming != null) put(restoredIncoming.id, existingIncoming.revision)
                        }
                        val afterRevs = mapOf(
                            restoredPrimary.id to restoredPrimary.revision,
                            restoredIncoming.id to restoredIncoming.revision
                        )
                        val inverse = JSONObject().apply {
                            put("causalOp", "SPLIT_BOUNDARY")
                            put("splitFromMergeOpId", boundaryLookup.boundaryOpId)
                            put("primaryTxId", old.id)
                            put("incomingTxId", restoredIncoming.id)
                            if (!boundaryLookup.parentBoundaryOpId.isNullOrBlank()) {
                                // Parent boundary authorizes ONLY primaryTxId at restoredPrimary.revision
                                // (NEVER inherited by the split-out child restoredIncoming.id).
                                put("authorizedParentBoundaryOpId", boundaryLookup.parentBoundaryOpId)
                                put("authorizedPrimaryRev", restoredPrimary.revision)
                            }
                            put("transactions", JSONArray().apply {
                                put(BackupCodec.txToJson(old))
                                if (existingIncoming != null) put(BackupCodec.txToJson(existingIncoming))
                            })
                            if (existingIncoming == null) {
                                put("removeTxIds", JSONArray().put(restoredIncoming.id))
                            }
                            put("restoreLinksTxIds", JSONArray().apply {
                                put(old.id)
                                put(restoredIncoming.id)
                            })
                            put("restoreLinks", JSONArray().apply {
                                for (l in oldLinks) {
                                    put(JSONObject().apply {
                                        put("transactionId", l.transactionId)
                                        put("sourceId", l.sourceId)
                                        put("linkRole", l.linkRole.name)
                                        put("candidateId", l.candidateId ?: JSONObject.NULL)
                                    })
                                }
                            })
                        }
                        val ch = TransactionChange(
                            opType = ChangeOpType.SPLIT,
                            affectedTxIds = affectedIds,
                            beforeRevisions = beforeRevs,
                            afterRevisions = afterRevs,
                            inversePayloadJson = inverse.toString(),
                            createdAtMs = now
                        )
                        store.deleteLinksForTransaction(old.id)
                        store.deleteLinksForTransaction(restoredIncoming.id)
                        store.saveTransaction(restoredPrimary)
                        store.saveTransaction(restoredIncoming)
                        store.saveLinks(boundaryLookup.restoredLinks)
                        store.saveChange(ch)
                        return@runInTransaction listOf(restoredPrimary, restoredIncoming) to ch
                    }
                    MergeBoundaryLookup.NoBoundaryMerge -> Unit
                }

                val primaryPair = paired.first()
                val primaryCand = primaryPair.second.candidateId?.let { cid ->
                    primaryPair.first.amountCandidates.firstOrNull { it.candidateId == cid }
                } ?: primaryPair.first.amountCandidates.firstOrNull { AmountCandidateExtractor.isRoleBookableAsPrimary(it.role) }

                val updatedPrimary = old.copy(
                    amountMinor = primaryCand?.amountMinor ?: old.amountMinor,
                    currency = primaryCand?.currency ?: old.currency,
                    scale = primaryCand?.scale ?: old.scale,
                    sourceChannels = listOf(primaryPair.first.appName),
                    mergedNotifications = 1,
                    updatedAtMs = now,
                    revision = old.revision + 1,
                    aiReasoning = "[用户已拆分误合并来源] ${old.aiReasoning}"
                )

                val spawnedTxs = mutableListOf<Transaction>()
                val newLinks = mutableListOf(
                    TransactionSourceLink(
                        transactionId = updatedPrimary.id,
                        sourceId = primaryPair.first.id,
                        linkRole = SourceLinkRole.PRIMARY_PAYMENT,
                        candidateId = primaryCand?.candidateId ?: primaryPair.second.candidateId
                    )
                )

                for ((src, link) in paired.drop(1)) {
                    val cand = link.candidateId?.let { cid ->
                        src.amountCandidates.firstOrNull { it.candidateId == cid }
                    } ?: src.amountCandidates.firstOrNull { AmountCandidateExtractor.isRoleBookableAsPrimary(it.role) }
                    val newId = UUID.randomUUID().toString()
                    val splitTx = Transaction(
                        id = newId,
                        occurredAtMs = src.sourceEventTimeMs ?: src.observedAtMs,
                        observedAtMs = src.observedAtMs,
                        updatedAtMs = now,
                        revision = 1,
                        direction = old.direction,
                        amountMinor = cand?.amountMinor ?: old.amountMinor,
                        currency = cand?.currency ?: old.currency,
                        scale = cand?.scale ?: old.scale,
                        merchant = src.merchantHint.ifBlank { old.merchant },
                        itemSummary = "${src.merchantHint.ifBlank { old.merchant }}（拆分自合并账单）",
                        category = old.category,
                        paymentMethod = src.channelLabel.ifBlank { src.appName },
                        sourceChannels = listOf(src.appName),
                        mergedNotifications = 1,
                        status = TxStatus.NEEDS_REVIEW,
                        aiModeUsed = "user_split",
                        aiReasoning = "从原合并账单(${old.id.take(8)})拆出的独立来源"
                    )
                    spawnedTxs.add(splitTx)
                    newLinks.add(
                        TransactionSourceLink(
                            transactionId = newId,
                            sourceId = src.id,
                            linkRole = SourceLinkRole.PRIMARY_PAYMENT,
                            candidateId = cand?.candidateId ?: link.candidateId
                        )
                    )
                }

                val affectedIds = listOf(old.id) + spawnedTxs.map { it.id }
                val beforeRevs = mapOf(old.id to old.revision)
                val afterRevs = buildMap {
                    put(updatedPrimary.id, updatedPrimary.revision)
                    for (t in spawnedTxs) put(t.id, t.revision)
                }
                val inverse = JSONObject().apply {
                    put("transactions", JSONArray().put(BackupCodec.txToJson(old)))
                    put("removeTxIds", JSONArray(spawnedTxs.map { it.id }))
                    put("restoreLinks", JSONArray().apply {
                        for (l in oldLinks) {
                            put(JSONObject().apply {
                                put("transactionId", l.transactionId)
                                put("sourceId", l.sourceId)
                                put("linkRole", l.linkRole.name)
                                put("candidateId", l.candidateId ?: JSONObject.NULL)
                            })
                        }
                    })
                }
                val ch = TransactionChange(
                    opType = ChangeOpType.SPLIT,
                    affectedTxIds = affectedIds,
                    beforeRevisions = beforeRevs,
                    afterRevisions = afterRevs,
                    inversePayloadJson = inverse.toString(),
                    createdAtMs = now
                )

                store.deleteLinksForTransaction(old.id)
                store.saveTransaction(updatedPrimary)
                for (t in spawnedTxs) store.saveTransaction(t)
                store.saveLinks(newLinks)
                store.saveChange(ch)

                (listOf(updatedPrimary) + spawnedTxs) to ch
            }
            if (out != null) notifyChanged()
            out
        }

    private fun parseLinksArray(arr: JSONArray?): List<TransactionSourceLink>? {
        if (arr == null) return null
        val out = ArrayList<TransactionSourceLink>(arr.length())
        for (i in 0 until arr.length()) {
            val lo = arr.optJSONObject(i) ?: return null
            val role = runCatching { SourceLinkRole.valueOf(lo.getString("linkRole")) }.getOrNull() ?: return null
            out.add(
                TransactionSourceLink(
                    transactionId = lo.getString("transactionId"),
                    sourceId = lo.getString("sourceId"),
                    linkRole = role,
                    candidateId = if (lo.isNull("candidateId")) null else lo.optString("candidateId").ifBlank { null }
                )
            )
        }
        return out
    }

    private fun linkMultiset(links: List<TransactionSourceLink>): Map<TransactionSourceLink, Int> {
        val m = HashMap<TransactionSourceLink, Int>()
        for (l in links) {
            m[l] = (m[l] ?: 0) + 1
        }
        return m
    }

    /**
     * Verifies business projection equality ignoring revision / updatedAtMs / sanitizedText
     * (matching BackupCodec.txToJson projection semantics).
     */
    private fun matchesBusinessProjection(actual: Transaction, expected: Transaction): Boolean {
        return actual.id == expected.id &&
            actual.direction == expected.direction &&
            actual.amountMinor == expected.amountMinor &&
            actual.currency == expected.currency &&
            actual.scale == expected.scale &&
            actual.settlementAmountMinor == expected.settlementAmountMinor &&
            actual.settlementCurrency == expected.settlementCurrency &&
            actual.settlementScale == expected.settlementScale &&
            actual.settlementIsEstimated == expected.settlementIsEstimated &&
            actual.merchant == expected.merchant &&
            actual.itemSummary == expected.itemSummary &&
            actual.category == expected.category &&
            actual.paymentMethod == expected.paymentMethod &&
            actual.sourceChannels == expected.sourceChannels &&
            actual.mergedNotifications == expected.mergedNotifications &&
            actual.status == expected.status &&
            actual.ignoreReason == expected.ignoreReason &&
            actual.relatedTxId == expected.relatedTxId &&
            actual.rescuedByUser == expected.rescuedByUser
    }

    /**
     * Resolves the UNIQUE active causal merge-boundary authorization for (primaryTxId, currentRevision)
     * strictly from causal pointers (independent of physical change-list ordering!).
     * Detects missing/multi-head/cycle/dangling pointers and distinguishes "never had a protected boundary"
     * from "had a protected boundary but currently non-reversible" (blocking legacy per-source fallback).
     */
    private fun resolveCausalBoundaryForPrimary(
        primaryTxId: String,
        currentRevision: Int,
        allChanges: List<TransactionChange>
    ): Pair<Boolean, List<CausalBoundaryAuth>> {
        val byOpId = allChanges.associateBy { it.opId }
        val mergeByOpId = HashMap<String, Pair<TransactionChange, JSONObject>>()
        var hasAnyProtectedBoundary = false

        for (ch in allChanges) {
            if (ch.opType != ChangeOpType.MERGE) continue
            val inv = runCatching { JSONObject(ch.inversePayloadJson) }.getOrNull() ?: continue
            if (!inv.optBoolean("mergeBoundary", false)) continue
            val pId = inv.optString("primaryTxId", "").ifBlank {
                ch.afterRevisions.keys.singleOrNull() ?: ch.affectedTxIds.firstOrNull().orEmpty()
            }
            if (pId == primaryTxId) {
                hasAnyProtectedBoundary = true
                mergeByOpId[ch.opId] = ch to inv
            }
        }
        if (!hasAnyProtectedBoundary) {
            return false to emptyList()
        }

        // Cycle check on parentBoundaryOpId pointers
        for ((opId, pair) in mergeByOpId) {
            val visited = HashSet<String>()
            var curId: String? = opId
            while (curId != null) {
                if (!visited.add(curId)) {
                    // Cycle detected -> fail closed as modified
                    return true to emptyList()
                }
                val curInv = mergeByOpId[curId]?.second ?: break
                val parentId = curInv.optString("parentBoundaryOpId", "").ifBlank { null }
                if (parentId != null && parentId !in mergeByOpId) {
                    // Dangling parent pointer on this chain
                    if (curId == opId) return true to emptyList()
                    break
                }
                curId = parentId
            }
        }

        val activeAuths = mutableListOf<CausalBoundaryAuth>()

        // 1. Direct MERGE authorization: MERGE itself produced (primaryTxId, currentRevision)
        for ((opId, pair) in mergeByOpId) {
            val (ch, inv) = pair
            if (ch.afterRevisions[primaryTxId] != currentRevision) continue
            val incomingId = inv.optString("incomingTxId", "").ifBlank {
                ch.affectedTxIds.firstOrNull { it != primaryTxId }.orEmpty()
            }
            if (incomingId.isBlank()) continue
            val parentId = inv.optString("parentBoundaryOpId", "").ifBlank { null }
            val expStatus = inv.optString("expectedIncomingStatus", "ABSENT").ifBlank { "ABSENT" }
            val expRev = if (inv.has("expectedIncomingRev") && !inv.isNull("expectedIncomingRev")) inv.optInt("expectedIncomingRev") else null
            activeAuths.add(
                CausalBoundaryAuth(
                    boundaryOpId = opId,
                    parentBoundaryOpId = parentId,
                    primaryTxId = primaryTxId,
                    incomingTxId = incomingId,
                    authorizedPrimaryRev = currentRevision,
                    expectedIncomingStatus = expStatus,
                    expectedIncomingRev = expRev,
                    mergeChange = ch,
                    mergeInverse = inv
                )
            )
        }

        // 2. SPLIT_BOUNDARY authorization: a SPLIT restored primaryTxId to currentRevision and explicitly
        //    authorized parentBoundaryOpId ONLY for primaryTxId (never for split-out child).
        for (ch in allChanges) {
            if (ch.opType != ChangeOpType.SPLIT) continue
            if (ch.afterRevisions[primaryTxId] != currentRevision) continue
            val inv = runCatching { JSONObject(ch.inversePayloadJson) }.getOrNull() ?: continue
            if (inv.optString("causalOp", "") != "SPLIT_BOUNDARY") continue
            if (inv.optString("primaryTxId", "") != primaryTxId) continue
            if (inv.optInt("authorizedPrimaryRev", -1) != currentRevision) continue
            val parentOpId = inv.optString("authorizedParentBoundaryOpId", "").ifBlank { null } ?: continue
            val (parentMerge, parentInv) = mergeByOpId[parentOpId] ?: return true to emptyList()
            val incomingId = parentInv.optString("incomingTxId", "").ifBlank {
                parentMerge.affectedTxIds.firstOrNull { it != primaryTxId }.orEmpty()
            }
            if (incomingId.isBlank()) continue
            val grandParentId = parentInv.optString("parentBoundaryOpId", "").ifBlank { null }
            val expStatus = parentInv.optString("expectedIncomingStatus", "ABSENT").ifBlank { "ABSENT" }
            val expRev = if (parentInv.has("expectedIncomingRev") && !parentInv.isNull("expectedIncomingRev")) parentInv.optInt("expectedIncomingRev") else null
            activeAuths.add(
                CausalBoundaryAuth(
                    boundaryOpId = parentOpId,
                    parentBoundaryOpId = grandParentId,
                    primaryTxId = primaryTxId,
                    incomingTxId = incomingId,
                    authorizedPrimaryRev = currentRevision,
                    expectedIncomingStatus = expStatus,
                    expectedIncomingRev = expRev,
                    mergeChange = parentMerge,
                    mergeInverse = parentInv
                )
            )
        }

        // 3. UNDO_SPLIT_REAUTH authorization: undoing a SPLIT transitioned primaryTxId to currentRevision
        //    and child to REVERTED@expectedIncomingRev, re-authorizing the original MERGE opId.
        for (ch in allChanges) {
            if (ch.opType != ChangeOpType.UNDO) continue
            if (ch.afterRevisions[primaryTxId] != currentRevision) continue
            val inv = runCatching { JSONObject(ch.inversePayloadJson) }.getOrNull() ?: continue
            if (inv.optString("causalOp", "") != "UNDO_SPLIT_REAUTH") continue
            if (inv.optString("primaryTxId", "") != primaryTxId) continue
            if (inv.optInt("authorizedPrimaryRev", -1) != currentRevision) continue
            val reauthMergeOpId = inv.optString("reauthorizedMergeOpId", "").ifBlank { null } ?: continue
            val (targetMerge, targetInv) = mergeByOpId[reauthMergeOpId] ?: return true to emptyList()
            val incomingId = inv.optString("incomingTxId", "").ifBlank {
                targetInv.optString("incomingTxId", "")
            }
            if (incomingId.isBlank()) continue
            val parentId = targetInv.optString("parentBoundaryOpId", "").ifBlank { null }
            val expStatus = inv.optString("expectedIncomingStatus", "REVERTED")
            val expRev = if (inv.has("expectedIncomingRev") && !inv.isNull("expectedIncomingRev")) inv.optInt("expectedIncomingRev") else null
            activeAuths.add(
                CausalBoundaryAuth(
                    boundaryOpId = reauthMergeOpId,
                    parentBoundaryOpId = parentId,
                    primaryTxId = primaryTxId,
                    incomingTxId = incomingId,
                    authorizedPrimaryRev = currentRevision,
                    expectedIncomingStatus = expStatus,
                    expectedIncomingRev = expRev,
                    mergeChange = targetMerge,
                    mergeInverse = targetInv
                )
            )
        }

        // Ensure referenced parent opId (if any) exists in byOpId
        val validAuths = activeAuths.filter { auth ->
            auth.parentBoundaryOpId == null || auth.parentBoundaryOpId in mergeByOpId && auth.parentBoundaryOpId in byOpId
        }
        return true to validAuths
    }

    private fun findMatchingMergeBoundaryRestore(
        tx: Transaction,
        currentLinks: List<TransactionSourceLink>
    ): MergeBoundaryLookup {
        val allChanges = store.listChanges(Int.MAX_VALUE)
        val (hasProtectedBoundary, activeAuths) = resolveCausalBoundaryForPrimary(tx.id, tx.revision, allChanges)
        if (!hasProtectedBoundary) {
            return MergeBoundaryLookup.NoBoundaryMerge
        }
        // Must have a UNIQUE unambiguous authorization for (tx.id, tx.revision)
        if (activeAuths.size != 1) {
            return MergeBoundaryLookup.PostMergeModified
        }
        val auth = activeAuths.single()
        val inv = auth.mergeInverse
        val txArr = inv.optJSONArray("transactions") ?: return MergeBoundaryLookup.PostMergeModified
        val restoreLinks = parseLinksArray(inv.optJSONArray("restoreLinks")) ?: return MergeBoundaryLookup.PostMergeModified
        if (txArr.length() != 2 || restoreLinks.size < 2) return MergeBoundaryLookup.PostMergeModified

        val txs = runCatching {
            listOf(
                BackupCodec.txFromJson(txArr.getJSONObject(0)),
                BackupCodec.txFromJson(txArr.getJSONObject(1))
            )
        }.getOrNull() ?: return MergeBoundaryLookup.PostMergeModified
        val prevPrimary = txs.firstOrNull { it.id == tx.id } ?: return MergeBoundaryLookup.PostMergeModified
        val prevIncoming = txs.firstOrNull { it.id != tx.id } ?: return MergeBoundaryLookup.PostMergeModified

        val primaryLinksCount = restoreLinks.count { it.transactionId == prevPrimary.id }
        val incomingLinksCount = restoreLinks.count { it.transactionId == prevIncoming.id }
        if (primaryLinksCount < 1 || incomingLinksCount < 1) return MergeBoundaryLookup.PostMergeModified

        // Verify ALL sources referenced by restoreLinks still exist in the store
        val allExistingSourceIds = store.listAllSources().map { it.id }.toSet()
        val boundarySourceIds = restoreLinks.map { it.sourceId }.toSet()
        if (!allExistingSourceIds.containsAll(boundarySourceIds)) {
            return MergeBoundaryLookup.PostMergeModified
        }

        // Dispatch strictly by boundarySchema:
        // - schema=2 (or any record carrying boundarySchema): MUST contain valid postMergeTx + non-empty postMergeLinks;
        //   missing or corrupted fields IMMEDIATELY fail closed with PostMergeModified (never fall back to beta.15!).
        // - genuine legacy beta.15 (no boundarySchema/postMergeTx/postMergeLinks): require exact single-layer source set match.
        if (inv.has("boundarySchema")) {
            val schema = inv.optInt("boundarySchema", -1)
            if (schema != 2) return MergeBoundaryLookup.PostMergeModified
            val postMergeTxObj = inv.optJSONObject("postMergeTx") ?: return MergeBoundaryLookup.PostMergeModified
            val postMergeLinks = parseLinksArray(inv.optJSONArray("postMergeLinks"))
                ?.takeIf { it.isNotEmpty() }
                ?: return MergeBoundaryLookup.PostMergeModified
            val expectedPostTx = runCatching { BackupCodec.txFromJson(postMergeTxObj) }.getOrNull()
                ?: return MergeBoundaryLookup.PostMergeModified
            if (!matchesBusinessProjection(tx, expectedPostTx)) {
                return MergeBoundaryLookup.PostMergeModified
            }
            if (linkMultiset(currentLinks) != linkMultiset(postMergeLinks)) {
                return MergeBoundaryLookup.PostMergeModified
            }
        } else {
            if (inv.has("postMergeTx") || inv.has("postMergeLinks")) {
                return MergeBoundaryLookup.PostMergeModified
            }
            val currentSourceIds = currentLinks.map { it.sourceId }.toSet()
            if (currentSourceIds != boundarySourceIds) {
                return MergeBoundaryLookup.PostMergeModified
            }
        }

        return MergeBoundaryLookup.ExactMatch(
            boundaryOpId = auth.boundaryOpId,
            parentBoundaryOpId = auth.parentBoundaryOpId,
            prevPrimary = prevPrimary,
            prevIncoming = prevIncoming,
            restoredLinks = restoreLinks,
            expectedIncomingStatus = auth.expectedIncomingStatus,
            expectedIncomingRev = auth.expectedIncomingRev
        )
    }

    /**
     * Validates ALL write targets for undoing [change] inside the active transaction BEFORE any mutation:
     * - Every entry in afterRevisions exists at exact expectedRev.
     * - Every implicit restore target in inversePayloadJson.transactions (e.g. auto-MERGE's incomingTxId
     *   omitted from afterRevisions) satisfies its expected ABSENT/REVERTED state and zero-links check.
     * - Every sourceId referenced in restoreLinks still exists.
     */
    private fun canUndoChangeLocked(change: TransactionChange): Boolean {
        if (change.opType == ChangeOpType.UNDO) return false
        if (change.afterRevisions.isEmpty()) return false
        for ((txId, expectedRev) in change.afterRevisions) {
            val cur = store.getTransaction(txId) ?: return false
            if (cur.revision != expectedRev) return false
        }
        val inv = runCatching { JSONObject(change.inversePayloadJson) }.getOrNull() ?: return false
        val removeArr = inv.optJSONArray("removeTxIds")
        if (removeArr != null) {
            for (i in 0 until removeArr.length()) {
                val rid = removeArr.getString(i)
                val spawned = store.getTransaction(rid) ?: return false
                val expRev = change.afterRevisions[rid] ?: return false
                if (spawned.revision != expRev) return false
            }
        }
        val txArr = inv.optJSONArray("transactions")
        if (txArr != null) {
            val expIncomingStatus = inv.optString("expectedIncomingStatus", "ABSENT").ifBlank { "ABSENT" }
            val expIncomingRev = if (inv.has("expectedIncomingRev") && !inv.isNull("expectedIncomingRev")) inv.optInt("expectedIncomingRev") else null
            for (i in 0 until txArr.length()) {
                val prev = runCatching { BackupCodec.txFromJson(txArr.getJSONObject(i)) }.getOrNull() ?: return false
                if (prev.id !in change.afterRevisions) {
                    // Target row is NOT covered by afterRevisions (e.g. auto-MERGE incoming standalone row):
                    // verify it has NOT been occupied, advanced, or linked by another transaction!
                    val existing = store.getTransaction(prev.id)
                    val existingLinks = store.listSourcesForTransaction(prev.id)
                    val okTarget = when (expIncomingStatus) {
                        "ABSENT" -> existing == null && existingLinks.isEmpty()
                        "REVERTED" -> existing != null &&
                            existing.status == TxStatus.REVERTED &&
                            (expIncomingRev == null || existing.revision == expIncomingRev) &&
                            existingLinks.isEmpty()
                        else -> false
                    }
                    if (!okTarget) return false
                }
            }
        }
        val linkArr = inv.optJSONArray("restoreLinks")
        if (linkArr != null) {
            val links = parseLinksArray(linkArr) ?: return false
            if (links.isNotEmpty()) {
                val allSourceIds = store.listAllSources().map { it.id }.toSet()
                if (links.any { it.sourceId !in allSourceIds }) return false
            }
        }
        return true
    }

    /**
     * Finds the UNIQUE causal non-UNDO TransactionChange that produced [txId]'s exact current revision
     * and passes full precondition validation (completely independent of physical change-list ordering,
     * so shuffled backup arrays yield identical results).
     */
    fun findLatestUndoableChangeForTransaction(txId: String): TransactionChange? {
        val currentTx = store.getTransaction(txId) ?: return null
        val currentRev = currentTx.revision
        val changes = store.listChanges(Int.MAX_VALUE)
        val writers = changes.filter { ch ->
            ch.afterRevisions[txId] == currentRev
        }
        if (writers.size != 1) return null
        val latestWriter = writers.single()
        if (latestWriter.opType == ChangeOpType.UNDO) return null
        return if (canUndoChangeLocked(latestWriter)) latestWriter else null
    }

    /**
     * Transactionally undoes a prior operation ONLY if every affected & implicit target satisfies
     * exact revision, absence/tombstone, zero-link, and source-existence preconditions.
     * When undoing a causal SPLIT_BOUNDARY, issues an UNDO_SPLIT_REAUTH record carrying the child's
     * newly incremented REVERTED tombstone revision so the original MERGE can be split again cleanly.
     */
    fun undoChange(opId: String): Boolean = synchronized(finalizeLock) {
        val ok = store.runInTransaction {
            val change = store.getChange(opId) ?: return@runInTransaction false
            if (!canUndoChangeLocked(change)) return@runInTransaction false

            val inv = JSONObject(change.inversePayloadJson)
            val now = nowProvider()
            val afterUndoRevs = LinkedHashMap<String, Int>()

            // Mark any spawned transactions as REVERTED instead of hard deleting to preserve audit chain
            val removeArr = inv.optJSONArray("removeTxIds")
            if (removeArr != null) {
                for (i in 0 until removeArr.length()) {
                    val rid = removeArr.getString(i)
                    val spawned = store.getTransaction(rid) ?: continue
                    store.deleteLinksForTransaction(rid)
                    val reverted = spawned.copy(
                        status = TxStatus.REVERTED,
                        updatedAtMs = now,
                        revision = spawned.revision + 1
                    )
                    store.saveTransaction(reverted)
                    afterUndoRevs[rid] = reverted.revision
                }
            }

            // Restore prior transaction states with incremented revision (preserving local sanitizedText omitted from backup codec)
            val txArr = inv.optJSONArray("transactions")
            if (txArr != null) {
                for (i in 0 until txArr.length()) {
                    val prev = BackupCodec.txFromJson(txArr.getJSONObject(i))
                    val cur = store.getTransaction(prev.id)
                    val nextRev = (cur?.revision ?: prev.revision) + 1
                    val restored = prev.copy(
                        sanitizedText = prev.sanitizedText.ifBlank { cur?.sanitizedText.orEmpty() },
                        updatedAtMs = now,
                        revision = nextRev
                    )
                    store.saveTransaction(restored)
                    afterUndoRevs[restored.id] = nextRev
                }
            }

            // Restore links if present (explicitly handles empty link sets too!)
            val linkArr = inv.optJSONArray("restoreLinks")
            if (linkArr != null) {
                val groupedByTx = mutableMapOf<String, MutableList<TransactionSourceLink>>()
                val txIdsToReset = LinkedHashSet<String>()
                val clearIdsArr = inv.optJSONArray("restoreLinksTxIds")
                if (clearIdsArr != null) {
                    for (i in 0 until clearIdsArr.length()) {
                        txIdsToReset.add(clearIdsArr.getString(i))
                    }
                } else {
                    txIdsToReset.addAll(change.affectedTxIds)
                }
                for (i in 0 until linkArr.length()) {
                    val lo = linkArr.getJSONObject(i)
                    val link = TransactionSourceLink(
                        transactionId = lo.getString("transactionId"),
                        sourceId = lo.getString("sourceId"),
                        linkRole = SourceLinkRole.valueOf(lo.getString("linkRole")),
                        candidateId = if (lo.isNull("candidateId")) null else lo.optString("candidateId").ifBlank { null }
                    )
                    txIdsToReset.add(link.transactionId)
                    groupedByTx.getOrPut(link.transactionId) { mutableListOf() }.add(link)
                }
                for (tid in txIdsToReset) {
                    store.deleteLinksForTransaction(tid)
                    val toSave = groupedByTx[tid].orEmpty()
                    if (toSave.isNotEmpty()) store.saveLinks(toSave)
                }
            }

            // Roll back any UserMerchantRule created/overwritten during this EDIT operation
            // ONLY if the rule is still at the exact ruleVersion written by this edit (never clobber
            // a newer UserMerchantRule explicitly saved by a later edit on another transaction!).
            val ruleUndo = inv.optJSONObject("ruleUndo")
            if (ruleUndo != null) {
                val expectedId = ruleUndo.optString("expectedRuleId", ruleUndo.optString("deleteRuleId", ""))
                val expectedVersion = ruleUndo.optInt("expectedRuleVersion", -1)
                val normMerchant = ruleUndo.optString("normalizedMerchant", "")
                val scope = ruleUndo.optString("sourceScope", "")
                if (expectedId.isNotBlank()) {
                    val allRules = store.listUserRules()
                    val currentById = allRules.firstOrNull { it.id == expectedId }
                    val sameScopeRules = if (normMerchant.isNotBlank() && scope.isNotBlank()) {
                        allRules.filter {
                            it.normalizedMerchant == normMerchant && it.sourceScope.equals(scope, ignoreCase = true)
                        }
                    } else {
                        listOfNotNull(currentById)
                    }
                    val versionUnchanged = currentById != null &&
                        (expectedVersion <= 0 || currentById.ruleVersion == expectedVersion) &&
                        sameScopeRules.size == 1 &&
                        sameScopeRules.single().id == expectedId
                    if (versionUnchanged) {
                        store.deleteUserRule(expectedId)
                        val restoreRules = ruleUndo.optJSONArray("restoreRules")
                        if (restoreRules != null) {
                            for (i in 0 until restoreRules.length()) {
                                val ro = restoreRules.getJSONObject(i)
                                store.saveUserRule(
                                    UserMerchantRule(
                                        id = ro.getString("id"),
                                        sourceScope = ro.optString("sourceScope", "*"),
                                        normalizedMerchant = ro.getString("normalizedMerchant"),
                                        category = ro.getString("category"),
                                        ruleVersion = ro.optInt("ruleVersion", 1),
                                        createdAtMs = ro.optLong("createdAtMs", 0L)
                                    )
                                )
                            }
                        }
                    }
                }
            }

            val undoInverseObj = JSONObject().put("undoneOpId", opId)
            if (change.opType == ChangeOpType.SPLIT && inv.optString("causalOp", "") == "SPLIT_BOUNDARY") {
                val mergeOpId = inv.optString("splitFromMergeOpId", "").ifBlank { null }
                val pId = inv.optString("primaryTxId", "").ifBlank { null }
                val incId = inv.optString("incomingTxId", "").ifBlank { null }
                val restoredPrimaryRev = pId?.let { afterUndoRevs[it] }
                val revertedChildRev = incId?.let { afterUndoRevs[it] }
                if (mergeOpId != null && pId != null && incId != null && restoredPrimaryRev != null && revertedChildRev != null) {
                    undoInverseObj.put("causalOp", "UNDO_SPLIT_REAUTH")
                    undoInverseObj.put("reauthorizedMergeOpId", mergeOpId)
                    undoInverseObj.put("primaryTxId", pId)
                    undoInverseObj.put("authorizedPrimaryRev", restoredPrimaryRev)
                    undoInverseObj.put("incomingTxId", incId)
                    undoInverseObj.put("expectedIncomingStatus", "REVERTED")
                    undoInverseObj.put("expectedIncomingRev", revertedChildRev)
                }
            }

            store.saveChange(
                TransactionChange(
                    opType = ChangeOpType.UNDO,
                    affectedTxIds = change.affectedTxIds,
                    beforeRevisions = change.afterRevisions,
                    afterRevisions = afterUndoRevs,
                    inversePayloadJson = undoInverseObj.toString(),
                    createdAtMs = now
                )
            )
            true
        }
        if (ok) notifyChanged()
        ok
    }

    fun getSummary(nowMs: Long = nowProvider()): LedgerSummary {
        val all = store.listTransactions(limit = Int.MAX_VALUE).filter { it.status != TxStatus.REVERTED }
        val active = all.filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        val ignored = all.filter { it.status == TxStatus.IGNORED }
        val needsReviewTotal = all.count { it.status == TxStatus.NEEDS_REVIEW }

        val zone = java.time.ZoneId.systemDefault()
        val month = java.time.YearMonth.from(java.time.Instant.ofEpochMilli(nowMs).atZone(zone))
        val monthlyAll = all.filter {
            java.time.YearMonth.from(java.time.Instant.ofEpochMilli(it.occurredAtMs).atZone(zone)) == month
        }

        val byCurrency = LinkedHashMap<String, CurrencyTotals>()
        val currencies = (all.map { it.currency to it.scale } + ("CNY" to 2)).distinctBy { it.first }
        for ((curr, scale) in currencies) {
            val mCurr = monthlyAll.filter { it.currency == curr }
            val mActive = mCurr.filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
            val grossMinor = mActive.filter { it.direction == TxDirection.EXPENSE }.sumOf { it.amountMinor }
            val suspectDupMinor = computeVerifiedSuspectDuplicateExpenseMinor(mActive, scale)
            val refundMinor = mActive.filter { it.direction == TxDirection.REFUND }.sumOf { it.amountMinor }
            val offsetMinor = mActive.filter { it.direction == TxDirection.REIMBURSEMENT_OFFSET }.sumOf { it.amountMinor }
            val netPersonalMinor = grossMinor - refundMinor - offsetMinor
            val estimatedDedupedNetMinor = (netPersonalMinor - suspectDupMinor).coerceAtLeast(0L)
            val incomeMinor = mActive.filter { it.direction == TxDirection.INCOME }.sumOf { it.amountMinor }
            val cashInflowMinor = incomeMinor + refundMinor + offsetMinor
            val netBalMinor = incomeMinor - netPersonalMinor
            val allCurr = all.filter { it.currency == curr }
            val currIgnored = allCurr.filter { it.status == TxStatus.IGNORED }
            byCurrency[curr] = CurrencyTotals(
                currency = curr,
                scale = scale,
                grossExpenseMinor = grossMinor,
                totalRefundMinor = refundMinor,
                totalOffsetMinor = offsetMinor,
                netPersonalExpenseMinor = netPersonalMinor,
                totalIncomeMinor = incomeMinor,
                actualCashInflowMinor = cashInflowMinor,
                netBalanceMinor = netBalMinor,
                recordedCount = allCurr.count { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW },
                needsReviewCount = allCurr.count { it.status == TxStatus.NEEDS_REVIEW },
                ignoredCount = currIgnored.size,
                internalTransferCount = currIgnored.count { it.direction == TxDirection.INTERNAL_TRANSFER },
                otherIgnoredCount = currIgnored.count { it.direction != TxDirection.INTERNAL_TRANSFER },
                suspectDuplicateExpenseMinor = suspectDupMinor,
                estimatedDedupedNetMinor = estimatedDedupedNetMinor
            )
        }

        val cny = byCurrency["CNY"]!!
        val internalTotal = ignored.count { it.direction == TxDirection.INTERNAL_TRANSFER }
        val otherIgnoredTotal = ignored.count { it.direction != TxDirection.INTERNAL_TRANSFER }
        val nonBufferedQueue = synchronized(bufferLock) {
            store.listOfflineQueue().filter { it.queueId !in buffers }
        }
        return LedgerSummary(
            grossExpense = MoneyMath.minorToDouble(cny.grossExpenseMinor, 2),
            totalRefund = MoneyMath.minorToDouble(cny.totalRefundMinor, 2),
            totalOffset = MoneyMath.minorToDouble(cny.totalOffsetMinor, 2),
            netExpense = MoneyMath.minorToDouble(cny.netPersonalExpenseMinor, 2),
            totalIncome = MoneyMath.minorToDouble(cny.totalIncomeMinor, 2),
            netBalance = MoneyMath.minorToDouble(cny.netBalanceMinor, 2),
            recordedCount = active.size,
            needsReviewCount = needsReviewTotal,
            ignoredCount = ignored.size,
            internalTransferCount = internalTotal,
            otherIgnoredCount = otherIgnoredTotal,
            offlineQueueCount = nonBufferedQueue.size,
            pausedQueueCount = nonBufferedQueue.count { it.pausedByAuth },
            suspectDuplicateExpense = MoneyMath.minorToDouble(cny.suspectDuplicateExpenseMinor, 2),
            estimatedDedupedNetExpense = MoneyMath.minorToDouble(cny.estimatedDedupedNetMinor, 2),
            dbSizeBytes = store.getDbSizeBytes(),
            byCurrency = byCurrency
        )
    }

    fun exportSanitizedDebugSamples(limit: Int = 40): String {
        return store.listTransactions(limit).joinToString("\n", prefix = "脱敏交易诊断（仅类型、状态、币种及合并数）\n") {
            DiagnosticLogBuffer.formatSanitizedTxLine(
                direction = it.direction,
                status = it.status,
                currency = it.currency,
                mergedNotifications = it.mergedNotifications
            )
        }
    }

    private fun processGroup(group: BufferedGroup): List<Transaction>? {
        val payload = buildMergedPayload(group)
        if (payload.redactionNotes.isNotEmpty()) {
            store.addLog("SANITIZE", "隐私脱敏：${payload.redactionNotes.joinToString("、")}", payload.sanitizedText)
        }
        val activeAutoGateAuthId = cloudAiStore?.currentAutoGateAuthId()
        if (activeAutoGateAuthId != null) {
            // Persist first with the exact non-reusable authorization UUID so network I/O NEVER runs under
            // replayLock, and offline/timeout events survive process death without cross-restart auth collisions.
            val errCode = if (isNetworkAvailable()) "" else "OFFLINE"
            store.enqueueOffline(
                OfflineQueueItem(
                    queueId = group.groupId,
                    enqueuedAtMs = nowProvider(),
                    payload = payload,
                    autoGateAuthId = activeAutoGateAuthId,
                    lastErrorCode = errCode
                )
            )
            if (errCode == "OFFLINE") {
                store.addLog(
                    "OFFLINE_QUEUE",
                    "当前无网络，已将【${payload.sourceChannels.joinToString("+")} ${MoneyMath.formatUnsignedMinor(payload.amountMinor ?: 0L, payload.currency, payload.scale)}】暂存待 AI 审核队列"
                )
            }
            return null
        }
        if (aiConfig.isRealApiEnabled && !isNetworkAvailable()) {
            store.enqueueOffline(OfflineQueueItem(group.groupId, nowProvider(), payload))
            store.addLog(
                "OFFLINE_QUEUE",
                "当前无网络，已将【${payload.sourceChannels.joinToString("+")} ${MoneyMath.formatUnsignedMinor(payload.amountMinor ?: 0L, payload.currency, payload.scale)}】暂存本地队列"
            )
            return null
        }
        return try {
            finalizePayload(payload)
        } catch (e: java.io.IOException) {
            store.enqueueOffline(OfflineQueueItem(group.groupId, nowProvider(), payload))
            store.addLog(
                "OFFLINE_QUEUE",
                "API 请求网络异常（${e.javaClass.simpleName}），已将 ${MoneyMath.formatUnsignedMinor(payload.amountMinor ?: 0L, payload.currency, payload.scale)} 暂存断网队列等待重发"
            )
            null
        }
    }

    private fun finalizePayload(payload: MergedPayload): List<Transaction> {
        val ai = runLocalParse(payload)
        return synchronized(finalizeLock) {
            commitParsedTransactions(payload, ai)
        }
    }

    private fun commitParsedTransactions(
        payload: MergedPayload,
        ai: AiParseResult,
        aiGateDecision: GatekeeperDecision? = null,
        localNeedsReviewBeforeGate: Boolean = ai.needsReview
    ): List<Transaction> {
        val now = nowProvider()
        val sources = payload.sources.ifEmpty {
            listOf(
                TransactionSource(
                    id = "${payload.groupId}:src",
                    sourceType = "notification",
                    appPackage = "unknown",
                    appName = payload.sourceChannels.firstOrNull() ?: "未知来源",
                    observedAtMs = payload.observedAtMs,
                    sourceEventTimeMs = payload.createdAtMs,
                    amountCandidates = payload.candidates,
                    merchantHint = ai.merchant,
                    channelLabel = payload.paymentMethod
                )
            )
        }

        // Split-funding late bank alert link: ONLY auto-link as SPLIT_FUNDING when both sides share a
        // non-blank strong transaction/order ID (externalId). Without a shared strong ID, NEVER swallow:
        // keep as an independent transaction and only hint NEEDS_REVIEW if merchants do not conflict.
        var splitReviewCandidate: Transaction? = null
        if (ai.direction == TxDirection.EXPENSE && ai.amountMinor > 0L && payload.splitParts.isEmpty() && sources.size == 1) {
            val matchedComposite = store.findRecentSplitFundedCandidate(
                partAmountMinor = ai.amountMinor,
                currency = ai.currency,
                sinceMs = payload.createdAtMs - 120_000L,
                untilMs = payload.createdAtMs + 120_000L
            )
            if (matchedComposite != null) {
                val (existingTx, compositeSrc) = matchedComposite
                val bankSrc = sources.single()
                val existingSources = store.listSourcesForTransaction(existingTx.id).map { it.first }
                val hasSharedStrongId = !bankSrc.externalId.isNullOrBlank() &&
                    existingSources.any { !it.externalId.isNullOrBlank() && it.externalId == bankSrc.externalId }
                if (hasSharedStrongId) {
                    val partCand = compositeSrc.amountCandidates.firstOrNull {
                        it.role == AmountRole.SPLIT_PART && it.currency == ai.currency && it.amountMinor == ai.amountMinor
                    }
                    val updatedChannels = (existingTx.sourceChannels + bankSrc.appName).distinct()
                    val updatedTx = existingTx.copy(
                        sourceChannels = updatedChannels,
                        mergedNotifications = existingTx.mergedNotifications + 1,
                        updatedAtMs = now,
                        revision = existingTx.revision + 1,
                        aiReasoning = "${existingTx.aiReasoning} [已关联组合支付银行分摊来源:${bankSrc.appName}]"
                    )
                    val newLink = TransactionSourceLink(
                        transactionId = updatedTx.id,
                        sourceId = bankSrc.id,
                        linkRole = SourceLinkRole.SPLIT_FUNDING,
                        candidateId = partCand?.candidateId
                    )
                    val existingLinks = store.listSourcesForTransaction(existingTx.id).map { it.second }
                    val change = TransactionChange(
                        opType = ChangeOpType.MERGE,
                        affectedTxIds = listOf(existingTx.id),
                        beforeRevisions = mapOf(existingTx.id to existingTx.revision),
                        afterRevisions = mapOf(existingTx.id to updatedTx.revision),
                        inversePayloadJson = JSONObject().apply {
                            put("transactions", JSONArray().put(BackupCodec.txToJson(existingTx)))
                            put("restoreLinks", JSONArray().apply {
                                for (l in existingLinks) {
                                    put(JSONObject().apply {
                                        put("transactionId", l.transactionId)
                                        put("sourceId", l.sourceId)
                                        put("linkRole", l.linkRole.name)
                                        put("candidateId", l.candidateId ?: JSONObject.NULL)
                                    })
                                }
                            })
                        }.toString(),
                        createdAtMs = now
                    )
                    store.saveTransactionBundle(
                        transactions = listOf(updatedTx),
                        sources = listOf(bankSrc),
                        links = listOf(newLink),
                        change = change
                    )
                    store.addLog("SPLIT_LINK", "银行分摊扣款 ${MoneyMath.formatUnsignedMinor(ai.amountMinor, ai.currency, ai.scale)} 已关联到组合支付主单(${updatedTx.id.take(8)})，未重复记账")
                    return listOf(updatedTx)
                } else {
                    val incomingConcrete = !isAcquirerOrBankGenericMerchant(ai.merchant)
                    val existingConcrete = !isAcquirerOrBankGenericMerchant(existingTx.merchant)
                    val merchantConflict = incomingConcrete && existingConcrete &&
                        !ai.merchant.contains(existingTx.merchant) && !existingTx.merchant.contains(ai.merchant)
                    val strongIdConflict = !bankSrc.externalId.isNullOrBlank() &&
                        existingSources.any { !it.externalId.isNullOrBlank() && it.externalId != bankSrc.externalId }
                    if (!merchantConflict && !strongIdConflict) {
                        splitReviewCandidate = existingTx
                    }
                }
            }
        }

        var direction = ai.direction
        val matchedUserRule = AiClient.matchUserMerchantRule(store.listUserRules(), ai.merchant, direction)
        var category = matchedUserRule?.category ?: ai.category
        var status = when {
            payload.ambiguityReason != null -> TxStatus.NEEDS_REVIEW
            direction == TxDirection.INTERNAL_TRANSFER || direction == TxDirection.IGNORED -> TxStatus.IGNORED
            ai.needsReview -> TxStatus.NEEDS_REVIEW
            else -> TxStatus.RECORDED
        }
        var ignoreReason = if (status == TxStatus.IGNORED) ai.reasoning else ""
        var reasoning = ai.reasoning
        var relatedTxId: String? = null
        var mirrorChangeToSave: TransactionChange? = null
        var mirrorUpdatedTx: Transaction? = null

        if (status == TxStatus.RECORDED && splitReviewCandidate != null) {
            status = TxStatus.NEEDS_REVIEW
            relatedTxId = splitReviewCandidate.id
            reasoning = "$reasoning [2分钟内存在同额组合支付分摊项，缺乏共同强单号已保留独立账单并标记待核对]"
            store.addLog("CROSS_CHANNEL_REVIEW", "2分钟内存在同额组合支付分摊候选，已保留独立账单待核对")
        }

        // High-confidence cross-channel auto-merge (opt-in via autoMergeHighConfidenceProvider):
        // Strictly limited to ordinary EXPENSE <-> EXPENSE (NEVER auto-merges INCOME or REFUND or changes direction),
        // requires UNIQUE active same-amount EXPENSE across the entire 5-minute window, enforces ALL local redlines
        // (same-card balance conflict, distinct banks even with same tail, distinct concrete merchants, strong ID
        // conflict, same channel dedup, WeChat<->Alipay block), and requires POSITIVE local channel binding
        // (same canonical bank + same card tail, OR explicit wallet<->bank gateway/account/concrete-merchant match).
        // AI confidence can NEVER bypass missing local positive evidence (only extends timing up to 5 min).
        // Preserves ALL original TransactionSource records + writes an undoable MERGE TransactionChange
        // so the user can always split back into independent transactions in 1 tap.
        val canAttemptAutoMerge = autoMergeHighConfidenceProvider() &&
            payload.ambiguityReason == null &&
            !localNeedsReviewBeforeGate &&
            splitReviewCandidate == null &&
            direction == TxDirection.EXPENSE &&
            ai.amountMinor > 0L &&
            payload.splitParts.isEmpty() &&
            (status == TxStatus.RECORDED ||
                (status == TxStatus.NEEDS_REVIEW && aiGateDecision?.action == GatekeeperAction.SUGGEST_MERGE))

        if (canAttemptAutoMerge) {
            val autoMerged = tryAutoMergeHighConfidenceCrossChannel(
                payload = payload,
                ai = ai,
                resolvedCategory = category,
                sources = sources,
                aiGateDecision = aiGateDecision,
                now = now
            )
            if (autoMerged != null) {
                return listOf(autoMerged)
            }
        }

        // Cross-channel 5-minute review hint (NEVER silently swallows an independent transaction):
        // Keeps the new transaction as an independent ledger row and flags NEEDS_REVIEW + relatedTxId
        // so the user can explicitly confirm merge or keep both independent.
        // Also covers ambiguous screen captures (NEEDS_REVIEW + ambiguityReason) so they can link to a
        // candidate for review WITHOUT silently mutating the target transaction or clearing review reasons.
        if ((status == TxStatus.RECORDED || (status == TxStatus.NEEDS_REVIEW && payload.ambiguityReason != null && relatedTxId == null)) &&
            (direction == TxDirection.EXPENSE || direction == TxDirection.INCOME || direction == TxDirection.REFUND) &&
            ai.amountMinor > 0L &&
            payload.splitParts.isEmpty()
        ) {
            val reviewCand = findCrossChannelReviewCandidate(
                payload = payload,
                ai = ai,
                sources = sources
            )
            if (reviewCand != null) {
                status = TxStatus.NEEDS_REVIEW
                relatedTxId = reviewCand.id
                reasoning = "$reasoning [5分钟内存在同额跨渠道记录，已保留独立账单并标记待核对，可在详情页一键合并或保留为独立记录]"
                store.addLog("CROSS_CHANNEL_REVIEW", "5分钟内存在同额跨渠道候选，已保留独立账单待核对")
            } else {
                val repostCand = findSameChannelShortWindowRepostCandidate(
                    payload = payload,
                    ai = ai,
                    sources = sources
                )
                if (repostCand != null) {
                    status = TxStatus.NEEDS_REVIEW
                    relatedTxId = repostCand.id
                    reasoning = "$reasoning [短窗内存在同渠道同额疑似重推，已保留独立账单供核对]"
                    store.addLog("SAME_CHANNEL_REPOST_REVIEW", "短窗内存在同渠道同额疑似重推，已保留独立账单待核对")
                    if (sources.any { it.sourceType == "sms" }) {
                        val shapeMeta = synchronized(bufferLock) {
                            val matching = recentSmsShapeCache.filter {
                                it.amountMinor == ai.amountMinor &&
                                    it.currency == ai.currency &&
                                    abs(now - it.observedAtMs) <= SAME_CHANNEL_REPOST_WINDOW_MS
                            }
                            if (matching.size >= 2) {
                                val prev = matching[matching.size - 2]
                                val curr = matching.last()
                                val keyShape = when {
                                    prev.notificationId == curr.notificationId -> "SAME_KEY"
                                    prev.fromSummary != curr.fromSummary -> "SUMMARY_LEAF"
                                    else -> "DISTINCT_KEY"
                                }
                                Triple(
                                    keyShape,
                                    computeWhenShape(prev.notifWhenMs, curr.notifWhenMs),
                                    computeGroupShape(prev.notifGroupKeyHash, curr.notifGroupKeyHash)
                                )
                            } else {
                                Triple("DISTINCT_KEY", "WHEN_MISSING", "GROUP_NONE")
                            }
                        }
                        emitSmsRepostShapeDiagIfAllowed(shapeMeta.first, shapeMeta.second, shapeMeta.third, now)
                    }
                }
            }
        }
        val aiGateSuggestedTargetTxId = aiGateDecision?.takeIf {
            it.action == GatekeeperAction.SUGGEST_MERGE
        }?.suggestedTargetTxId
        if (relatedTxId == null && !aiGateSuggestedTargetTxId.isNullOrBlank()) {
            val gateTarget = store.getTransaction(aiGateSuggestedTargetTxId)
            if (gateTarget != null &&
                gateTarget.currency == ai.currency &&
                gateTarget.amountMinor == ai.amountMinor &&
                gateTarget.direction == direction
            ) {
                relatedTxId = gateTarget.id
                if (status == TxStatus.RECORDED) {
                    status = TxStatus.NEEDS_REVIEW
                }
            }
        }

        // Strict mirror transfer netting: requires explicit transfer semantics, distinct own card tails,
        // no counterparty tail/third-party payee conflict (A->other + other->B MUST NOT net), AND UNIQUE candidate!
        if (status == TxStatus.RECORDED &&
            (direction == TxDirection.EXPENSE || direction == TxDirection.INCOME) &&
            ai.amountMinor > 0L
        ) {
            val opposite = if (direction == TxDirection.EXPENSE) TxDirection.INCOME else TxDirection.EXPENSE
            val rawCandidates = store.findRecentMirrorCandidates(
                amountMinor = ai.amountMinor,
                currency = ai.currency,
                oppositeDirection = opposite,
                sinceMs = payload.createdAtMs - mirrorWindowMs,
                untilMs = payload.createdAtMs + mirrorWindowMs
            )
            val currentDecisionText = payload.decisionTextForHints.ifBlank { payload.sanitizedText }
            val currentTails = extractSelfAndCounterpartyTails(ai.paymentMethod, currentDecisionText)
            val currentTail = extractOwnCardTail(ai.paymentMethod, currentDecisionText)
            val currentCounterpartyTail = currentTails.second
            val currentHasTransferWord = TRANSFER_SEMANTIC_WORDS.any { currentDecisionText.contains(it) }
            val currentHasThirdPartyCounterparty = hasNonSelfConcreteTransferCounterparty(ai.merchant, profile)
            val qualified = if (currentTail != null && currentHasTransferWord && !currentHasThirdPartyCounterparty) {
                rawCandidates.filter { cand ->
                    val candTails = extractSelfAndCounterpartyTails(cand.paymentMethod, cand.sanitizedText)
                    val candTail = extractOwnCardTail(cand.paymentMethod, cand.sanitizedText)
                    val candCounterpartyTail = candTails.second
                    val counterpartyCompatible =
                        (currentCounterpartyTail == null || currentCounterpartyTail == candTail) &&
                            (candCounterpartyTail == null || candCounterpartyTail == currentTail)
                    val candHasThirdParty = hasNonSelfConcreteTransferCounterparty(cand.merchant, profile)
                    !cand.rescuedByUser &&
                        abs(payload.createdAtMs - cand.occurredAtMs) <= mirrorWindowMs &&
                        TRANSFER_SEMANTIC_WORDS.any { cand.sanitizedText.contains(it) } &&
                        candTail != null && candTail != currentTail &&
                        counterpartyCompatible &&
                        !candHasThirdParty
                }
            } else {
                emptyList()
            }

            if (qualified.size == 1) {
                val mirror = qualified.single()
                val mirrorNote = "镜像对冲命中：3分钟内不同本人账户出现唯一等额一出一进（${MoneyMath.formatUnsignedMinor(ai.amountMinor, ai.currency, ai.scale)}），自动归为内部流转。"
                val updatedMirror = mirror.copy(
                    direction = TxDirection.INTERNAL_TRANSFER,
                    category = "内部流转",
                    status = TxStatus.IGNORED,
                    ignoreReason = mirrorNote,
                    relatedTxId = payload.groupId,
                    updatedAtMs = now,
                    revision = mirror.revision + 1
                )
                mirrorUpdatedTx = updatedMirror
                direction = TxDirection.INTERNAL_TRANSFER
                category = "内部流转"
                status = TxStatus.IGNORED
                ignoreReason = mirrorNote
                reasoning = mirrorNote
                relatedTxId = mirror.id
                mirrorChangeToSave = TransactionChange(
                    opType = ChangeOpType.MARK_INTERNAL,
                    affectedTxIds = listOf(mirror.id, payload.groupId),
                    beforeRevisions = mapOf(mirror.id to mirror.revision, payload.groupId to 1),
                    afterRevisions = mapOf(mirror.id to updatedMirror.revision, payload.groupId to 1),
                    inversePayloadJson = JSONObject().apply {
                        put("transactions", JSONArray().apply {
                            put(BackupCodec.txToJson(mirror))
                            put(
                                BackupCodec.txToJson(
                                    Transaction(
                                        id = payload.groupId,
                                        occurredAtMs = payload.createdAtMs,
                                        observedAtMs = payload.observedAtMs,
                                        updatedAtMs = now,
                                        revision = 1,
                                        direction = ai.direction,
                                        amountMinor = ai.amountMinor,
                                        currency = ai.currency,
                                        scale = ai.scale,
                                        merchant = ai.merchant,
                                        itemSummary = ai.itemSummary,
                                        category = ai.category,
                                        paymentMethod = ai.paymentMethod,
                                        sourceChannels = payload.sourceChannels,
                                        mergedNotifications = payload.mergedNotifications,
                                        status = TxStatus.RECORDED,
                                        deepLink = payload.deepLink,
                                        deepLinkLabel = payload.deepLinkLabel,
                                        sanitizedText = payload.sanitizedText,
                                        aiModeUsed = ai.aiModeUsed,
                                        aiReasoning = ai.reasoning
                                    )
                                )
                            )
                        })
                    }.toString(),
                    createdAtMs = now
                )
                store.addLog(
                    "MIRROR_NETTING",
                    "镜像对冲生效！将【${mirror.paymentMethod}】与【${ai.paymentMethod}】两笔 ${MoneyMath.formatUnsignedMinor(ai.amountMinor, ai.currency, ai.scale)} 移出主账本"
                )
            } else if (qualified.size > 1) {
                // Ambiguous multiple candidates: do NOT auto-ignore; flag for review!
                status = TxStatus.NEEDS_REVIEW
                reasoning = "疑似本人互转（时间窗内存在 ${qualified.size} 个等额候选），未自动忽略，请人工核对。"
            }
        }

        // Refund matching (both normal order and refund-before-expense out-of-order back-linking).
        // When status == NEEDS_REVIEW (e.g. awaiting explicit merge with an earlier bank INCOME),
        // preserve relatedTxId pointing to the review candidate; expense linkage is restored on merge.
        var backLinkedRefund: Transaction? = null
        if (direction == TxDirection.REFUND && status == TxStatus.RECORDED && ai.amountMinor > 0L) {
            val matched = store.findRecentExpenseForRefund(
                amountMinor = ai.amountMinor,
                currency = ai.currency,
                merchant = ai.merchant,
                sinceMs = payload.createdAtMs - 30L * 86400_000L
            )
            if (matched != null) relatedTxId = matched.id
        } else if (direction == TxDirection.EXPENSE && status == TxStatus.RECORDED && ai.amountMinor > 0L) {
            // Check if an unlinked refund arrived BEFORE the original expense notification
            val recentUnlinkedRefund = store.listTransactions(limit = 40).firstOrNull { tx ->
                tx.status == TxStatus.RECORDED &&
                    tx.direction == TxDirection.REFUND &&
                    tx.relatedTxId == null &&
                    tx.currency == ai.currency &&
                    tx.amountMinor <= ai.amountMinor &&
                    abs(payload.createdAtMs - tx.occurredAtMs) <= 30L * 86400_000L &&
                    ai.merchant != "未知商户" && tx.merchant != "未知商户" &&
                    (ai.merchant.contains(tx.merchant) || tx.merchant.contains(ai.merchant))
            }
            if (recentUnlinkedRefund != null) {
                backLinkedRefund = recentUnlinkedRefund.copy(
                    relatedTxId = payload.groupId,
                    updatedAtMs = now,
                    revision = recentUnlinkedRefund.revision + 1
                )
            }
        }

        // Settlement fields (for foreign currency estimated or confirmed RMB conversion)
        val settlementCand = payload.settlementCandidate
        val settlementAmtMinor: Long?
        val settlementCurr: String?
        val settlementScale: Int
        val settlementEst: Boolean
        if (settlementCand != null && settlementCand.currency != ai.currency) {
            settlementAmtMinor = settlementCand.amountMinor
            settlementCurr = settlementCand.currency
            settlementScale = settlementCand.scale
            settlementEst = settlementCand.isEstimated
        } else {
            settlementAmtMinor = null
            settlementCurr = null
            settlementScale = 2
            settlementEst = false
        }

        val primaryTx = Transaction(
            id = payload.groupId,
            occurredAtMs = payload.createdAtMs,
            observedAtMs = payload.observedAtMs,
            updatedAtMs = now,
            revision = 1,
            direction = direction,
            amountMinor = ai.amountMinor,
            currency = ai.currency,
            scale = ai.scale,
            settlementAmountMinor = settlementAmtMinor,
            settlementCurrency = settlementCurr,
            settlementScale = settlementScale,
            settlementIsEstimated = settlementEst,
            merchant = ai.merchant,
            itemSummary = ai.itemSummary,
            category = category,
            paymentMethod = ai.paymentMethod,
            sourceChannels = payload.sourceChannels,
            mergedNotifications = payload.mergedNotifications,
            status = status,
            ignoreReason = ignoreReason,
            deepLink = payload.deepLink,
            deepLinkLabel = payload.deepLinkLabel,
            sanitizedText = payload.sanitizedText,
            aiModeUsed = ai.aiModeUsed,
            aiReasoning = reasoning,
            relatedTxId = relatedTxId
        )

        val txsToCommit = mutableListOf(primaryTx)
        val linksToCommit = mutableListOf<TransactionSourceLink>()

        sources.forEachIndexed { idx, src ->
            val role = when {
                idx == 0 -> SourceLinkRole.PRIMARY_PAYMENT
                payload.splitParts.any { sp -> src.amountCandidates.any { it.amountMinor == sp.amountMinor } } -> SourceLinkRole.SPLIT_FUNDING
                else -> SourceLinkRole.CORROBORATING_CHANNEL
            }
            val candId = if (idx == 0) ai.selectedCandidateId else src.amountCandidates.firstOrNull { AmountCandidateExtractor.isRoleBookableAsPrimary(it.role) }?.candidateId
            linksToCommit.add(
                TransactionSourceLink(
                    transactionId = primaryTx.id,
                    sourceId = src.id,
                    linkRole = role,
                    candidateId = candId
                )
            )
        }

        // Separate FEE transaction sharing the exact same source_id (e.g. withdrawal principal + fee, or installment purchase + fee)
        val feeCand = payload.feeCandidateId?.let { fid -> payload.candidates.firstOrNull { it.candidateId == fid } }
        if (feeCand != null && feeCand.amountMinor > 0L && !payload.isZeroAuth && payload.ambiguityReason == null) {
            val feeTx = Transaction(
                id = "${payload.groupId}:fee",
                occurredAtMs = payload.createdAtMs,
                observedAtMs = payload.observedAtMs,
                updatedAtMs = now,
                revision = 1,
                direction = TxDirection.EXPENSE,
                amountMinor = feeCand.amountMinor,
                currency = feeCand.currency,
                scale = feeCand.scale,
                merchant = ai.merchant,
                itemSummary = "${ai.merchant} 手续费/服务费",
                category = "手续费",
                paymentMethod = ai.paymentMethod,
                sourceChannels = payload.sourceChannels,
                mergedNotifications = 1,
                status = TxStatus.RECORDED,
                deepLink = payload.deepLink,
                deepLinkLabel = payload.deepLinkLabel,
                sanitizedText = payload.sanitizedText,
                aiModeUsed = ai.aiModeUsed,
                aiReasoning = "与主交易(${primaryTx.direction.name})共享同一来源，手续费独立计为外部支出。",
                relatedTxId = primaryTx.id
            )
            txsToCommit.add(feeTx)
            linksToCommit.add(
                TransactionSourceLink(
                    transactionId = feeTx.id,
                    sourceId = sources.first().id,
                    linkRole = SourceLinkRole.FEE,
                    candidateId = feeCand.candidateId
                )
            )
        }

        val dbTxs = buildList {
            addAll(txsToCommit)
            if (mirrorUpdatedTx != null) add(mirrorUpdatedTx)
            if (backLinkedRefund != null) add(backLinkedRefund)
        }

        store.saveTransactionBundle(
            transactions = dbTxs,
            sources = sources,
            links = linksToCommit,
            change = mirrorChangeToSave
        )
        for (t in txsToCommit) {
            store.addLog(
                "AI_DECISION",
                "归档完成：[${t.direction}] ${MoneyMath.formatUnsignedMinor(t.amountMinor, t.currency, t.scale)} ${t.merchant} (${t.category}) -> ${t.status}",
                payload.sanitizedText
            )
        }
        return txsToCommit
    }

    private fun buildMergedPayload(group: BufferedGroup): MergedPayload {
        val sorted = group.clues.sortedByDescending { it.priority }
        val primary = sorted.first()

        // Decouple funding account from payee/credit-institution names:
        // Bank cards (explicit cardTail or bank app/SMS) MUST NEVER be overwritten by payee terms like 抖音月付/花呗.
        // Only scan allowed decision clauses (never excluded promo/loan-quote clauses) when deriving payment method.
        val bankClue = sorted.firstOrNull { (it.raw.appName.contains("银行") || extractBankNameFromText("", it.decisionText) != null) && it.cardTail != null }
            ?: sorted.firstOrNull { it.cardTail != null }
            ?: sorted.firstOrNull { it.raw.appName.contains("银行") }

        var paymentMethod = ""
        if (bankClue != null && bankClue.cardTail != null) {
            val bankName = if (bankClue.raw.appName.contains("银行")) {
                bankClue.raw.appName
            } else {
                extractBankNameFromText("", bankClue.decisionText) ?: bankClue.raw.appName
            }
            val isCreditCard = bankClue.decisionText.contains("信用卡")
            paymentMethod = if (isCreditCard) "$bankName(尾号${bankClue.cardTail})" else "$bankName(${bankClue.cardTail})"
        }
        if (paymentMethod.isBlank()) {
            for (c in sorted) {
                val t = c.decisionText
                when {
                    t.contains("花呗") -> { paymentMethod = "花呗"; break }
                    t.contains("美团月付") -> { paymentMethod = "美团月付"; break }
                    t.contains("抖音月付") -> { paymentMethod = "抖音月付"; break }
                    t.contains("信用卡") -> {
                        paymentMethod = if (c.cardTail != null) "${c.raw.appName}(尾号${c.cardTail})" else "信用卡"
                        break
                    }
                }
            }
        }
        if (paymentMethod.isBlank()) {
            paymentMethod = when {
                bankClue != null -> if (bankClue.cardTail != null) "${bankClue.raw.appName}(${bankClue.cardTail})" else bankClue.raw.appName
                primary.decisionText.contains("零钱") -> "微信零钱"
                primary.decisionText.contains("余额") && !primary.decisionText.contains("可用余额") -> "支付宝余额"
                else -> primary.raw.appName
            }
        }

        val mergedRaw = sorted.joinToString("\n") { c ->
            val merchant = notificationMerchant(c.raw, c.decisionText)
            val hint = if (merchant == "未知商户") "" else " 商户：$merchant，"
            "[${c.raw.appName}/${c.raw.sourceType}] ${c.raw.title}: ${c.raw.content}$hint"
        }
        val mergedDecisionRaw = sorted.joinToString("\n") { c ->
            val merchant = notificationMerchant(c.raw, c.decisionText)
            val hint = if (merchant == "未知商户") "" else " 商户：$merchant，"
            "[${c.raw.appName}/${c.raw.sourceType}] ${c.decisionText}$hint"
        }
        val (sanitized, redactionNotes) = PrivacySanitizer.sanitize(mergedRaw, profile)
        val (sanitizedDecision, _) = PrivacySanitizer.sanitize(mergedDecisionRaw, profile)
        val preReason = sorted.firstNotNullOfOrNull { it.preInternalReason }
        val (deepLink, deepLinkLabel) = DEEP_LINKS[primary.raw.appPackage]
            ?: ("walletwatcher://detail" to "查看${primary.raw.appName}原账单")

        // Prefer the clue that holds explicit splitParts or feeCandidate or highest priority
        val richClue = sorted.firstOrNull { it.splitPartIds.isNotEmpty() || it.feeCandidateId != null || it.ambiguityReason != null }
            ?: primary
        val candMap = richClue.candidates.associateBy { it.candidateId }
        val splitCands = richClue.splitPartIds.mapNotNull { candMap[it] }
        val settlementCand = richClue.settlementCandidateId?.let { candMap[it] }

        val merchantOverride = sorted.firstNotNullOfOrNull { c ->
            c.raw.merchantOverride
                ?.trim()
                ?.takeIf { it.length >= 2 && it != "未知商户" }
                ?.let { PrivacySanitizer.sanitize(it, profile).first.trim() }
                ?.takeIf { it.length >= 2 && it != "未知商户" }
        }

        val localItemHint = sorted.firstNotNullOfOrNull { c ->
            c.raw.localItemHint
                ?.trim()
                ?.takeIf { it.length >= 2 }
                ?.let { PrivacySanitizer.sanitize(it, profile).first.trim() }
                ?.takeIf { it.length >= 2 }
        }

        return MergedPayload(
            groupId = group.groupId,
            createdAtMs = group.createdAtMs,
            observedAtMs = sorted.minOf { it.sourceRecord.observedAtMs },
            amountMinor = richClue.amountMinor ?: group.amountMinor,
            currency = richClue.currency,
            scale = richClue.scale,
            candidates = richClue.candidates,
            primaryCandidateId = richClue.primaryCandidateId,
            feeCandidateId = richClue.feeCandidateId,
            splitParts = splitCands,
            settlementCandidate = settlementCand,
            ambiguityReason = sorted.firstNotNullOfOrNull { it.ambiguityReason },
            roughDirection = group.roughDirection,
            paymentMethod = paymentMethod,
            sourceChannels = sorted.map { it.raw.appName }.distinct(),
            mergedNotifications = sorted.size,
            sanitizedText = sanitized,
            redactionNotes = redactionNotes,
            preInternalReason = preReason,
            isZeroAuth = sorted.any { it.isZeroAuth },
            deepLink = deepLink,
            deepLinkLabel = deepLinkLabel,
            sources = sorted.map { it.sourceRecord },
            merchantHintOverride = merchantOverride,
            localItemHint = localItemHint,
            decisionTextForHints = sanitizedDecision
        )
    }

    private fun stripBrandNoise(text: String): String {
        return text
            .replace("支付宝", "")
            .replace("微信支付分", "")
            .replace("支付密码", "")
            .replace("支付安全", "")
            .replace("支付保护", "")
            .replace("支付设置", "")
            .replace("支付协议", "")
            .replace(BARE_WECHAT_PAY_BRAND_REGEX, "")
    }

    private fun isZeroAuthText(text: String): Boolean {
        if (ZERO_AUTH_KEYWORDS.none { text.contains(it) }) return false
        val actionText = stripBrandNoise(text)
        return ZERO_AUTH_ACTUAL_CHARGE_KEYWORDS.none { actionText.contains(it) } &&
            !ACTUAL_CHARGE_SUCCESS_REGEX.containsMatchIn(actionText)
    }

    private fun hasRealCompletedVoucher(clauseActionText: String): Boolean {
        if (REAL_VOUCHER_OVERRIDE_KEYWORDS.any { clauseActionText.contains(it) }) {
            return true
        }
        return PAID_AMOUNT_OVERRIDE_REGEX.containsMatchIn(clauseActionText) ||
            ACCOUNT_CREDIT_VOUCHER_REGEX.containsMatchIn(clauseActionText)
    }

    private fun isFinanceRelated(
        text: String,
        appPackage: String = "",
        preExtracted: CandidateExtractionResult? = null
    ): Boolean {
        if (FAILED_TX_KEYWORDS.any { text.contains(it) }) {
            return false
        }
        if (HARD_NOISE_KEYWORDS.any { text.contains(it) }) {
            return false
        }
        // Traceable 0-yuan pay-later authorizations enter the IGNORED path even when paired
        // with an upcoming-charge clause (e.g. "已使用先用后付，0元下单，明日将自动扣款19.90元").
        if (isZeroAuthText(text)) {
            return true
        }

        val extraction = preExtracted ?: AmountCandidateExtractor.extract(text)
        val excludedClauses = extraction.excludedPromoOrPendingClauses
        val allowedClauses = extraction.allowedDecisionClauses
        if (excludedClauses.isNotEmpty()) {
            // A title like "到账成功" MUST NEVER override an excluded loan-promo / approval-pending body
            // when no bookable primary amount survives in the allowed clauses.
            if (extraction.primaryCandidate == null) {
                return false
            }
            val allowedActionClauses = allowedClauses.map { stripBrandNoise(it) }
            val hasCompletedInAllowed = allowedActionClauses.any { clause ->
                COMPLETED_CLAUSE_VOUCHER_KEYWORDS.any { clause.contains(it) } ||
                    PAID_AMOUNT_OVERRIDE_REGEX.containsMatchIn(clause) ||
                    ACCOUNT_CREDIT_VOUCHER_REGEX.containsMatchIn(clause)
            }
            val hasDigitInAllowed = allowedClauses.any { DIGIT_REGEX.containsMatchIn(it) }
            if (!hasCompletedInAllowed || !hasDigitInAllowed) {
                return false
            }
        }

        val allowedText = allowedClauses.joinToString(" ")
        val hasContextualNoise = CONTEXTUAL_NOISE_KEYWORDS.any { allowedText.contains(it) } ||
            RATE_QUOTE_SUFFIX_REGEX.containsMatchIn(allowedText) ||
            FULL_REDUCTION_PROMO_REGEX.containsMatchIn(allowedText) ||
            STACK_RED_PACKET_PROMO_REGEX.containsMatchIn(allowedText) ||
            CONSUMER_PROMO_THRESHOLD_REGEX.containsMatchIn(allowedText)
        if (hasContextualNoise) {
            val isRealVoucher = allowedClauses
                .map { stripBrandNoise(it) }
                .any { hasRealCompletedVoucher(it) }
            if (!isRealVoucher) return false
        }

        val allowedActionText = allowedClauses.joinToString(" ") { stripBrandNoise(it) }

        // Non-financial consumer apps (Meituan, Taobao, PDD, JD, Douyin, Didi) are NOT bank/wallet income
        // accounts: strictly require completed-tense payment/debit/refund/repayment actions bound to amounts
        // so generic marketing verbs like "消费满100元享会员权益" or "支持7天无理由退款" never slip through.
        if (appPackage in NON_FINANCIAL_CONSUMER_PACKAGES) {
            val hasCompletedConsumerAction = CONSUMER_PLATFORM_COMPLETED_ACTIONS.any {
                allowedActionText.contains(it, ignoreCase = true)
            } || CONSUMER_PAID_AMOUNT_REGEX.containsMatchIn(allowedActionText)
            return hasCompletedConsumerAction && allowedClauses.any { DIGIT_REGEX.containsMatchIn(it) }
        }

        val hasTransactionAction = TRANSACTION_ACTION_KEYWORDS.any { allowedActionText.contains(it, ignoreCase = true) } ||
            PAID_AMOUNT_ACTION_REGEX.containsMatchIn(allowedActionText) ||
            RECEIVED_AMOUNT_ACTION_REGEX.containsMatchIn(allowedActionText)
        if (hasTransactionAction) {
            return allowedClauses.any { DIGIT_REGEX.containsMatchIn(it) }
        }
        return false
    }

    private fun extractClue(
        notif: RawNotification,
        preExtracted: CandidateExtractionResult? = null
    ): ParsedClue {
        val text = "${notif.title} ${notif.content}"
        val extraction = preExtracted ?: AmountCandidateExtractor.extract(text)
        val primaryCand = extraction.primaryCandidate
        val isZeroAuth = isZeroAuthText(text)

        val decisionText = if (!isZeroAuth && extraction.allowedDecisionClauses.isNotEmpty()) {
            extraction.allowedDecisionClauses.joinToString("，")
        } else {
            text
        }
        val cardTail = extractCardTail(notif, decisionText)

        val textNoPayer = stripBrandNoise(
            decisionText.replace("付款方", "").replace("付款人", "").replace("向你付款", "").replace("向您付款", "")
        )
        val actionText = stripBrandNoise(decisionText)
        val explicitOffset = listOf("AA返还", "AA收款", "朋友返还", "分摊返还", "报销", "差旅报销", "垫付返还").any { decisionText.contains(it, ignoreCase = true) }
        val explicitIncome = listOf("向你付款", "向您付款", "收款到账", "收款成功", "已存入", "代发工资", "工资入账", "代发薪资", "薪资入账", "证券转银行").any { decisionText.contains(it) }
        val hasStrongOutVerb = listOf("付款", "支出", "消费", "扣款", "已扣", "已付", "支取", "划扣", "代扣", "实付", "支付成功", "已支付", "成功支付", "银行转证券", "提现", "分期购机", "垫付").any { textNoPayer.contains(it) } ||
            PAID_AMOUNT_ACTION_REGEX.containsMatchIn(textNoPayer)
        val hasIncomeVerb = listOf("收款", "收入", "入账", "到账", "工资", "代发", "转入", "分红", "股息").any { actionText.contains(it) } ||
            RECEIVED_AMOUNT_ACTION_REGEX.containsMatchIn(actionText)
        val hasGeneralOutVerb = listOf("支出", "付款", "消费", "扣款", "已扣", "已付", "支取", "划扣", "代扣", "实付", "支付成功", "已支付", "成功支付", "支付了", "转出", "转账", "提现", "还款", "银行转证券", "分期购机", "垫付", "自动续费").any { textNoPayer.contains(it) } ||
            PAID_AMOUNT_ACTION_REGEX.containsMatchIn(textNoPayer)
        val roughDir = when {
            isZeroAuth -> "ZERO_AUTH"
            explicitOffset -> "OFFSET"
            listOf("退款", "已退回", "原路退回", "退货").any { decisionText.contains(it) } -> "REFUND"
            explicitIncome -> "IN"
            hasIncomeVerb -> if (hasStrongOutVerb) "OUT" else "IN"
            hasGeneralOutVerb -> "OUT"
            Regex("""(?:[¥￥]|RMB|CNY|[：:\s])\s*-\s*\d""").containsMatchIn(decisionText) -> "OUT"
            Regex("""(?:[¥￥]|RMB|CNY|[：:\s])\s*\+\s*\d""").containsMatchIn(decisionText) -> "IN"
            else -> "UNKNOWN"
        }

        var preInternal: String? = null
        val isFeeOnlyOrDividend = listOf("分红", "股息").any { decisionText.contains(it) }
        if (!isFeeOnlyOrDividend) {
            for ((label, kws) in INTERNAL_KEYWORDS) {
                if (kws.any { decisionText.contains(it) }) {
                    // Do not treat utility/phone/membership recharge as wallet internal recharge
                    if (label == "钱包充值/提现" && listOf("话费充值", "水费充值", "电费充值", "燃气充值", "油卡充值", "会员充值", "游戏充值").any { decisionText.contains(it) }) {
                        continue
                    }
                    preInternal = "命中第一道过滤网【$label】，不计入日常收支。"
                    break
                }
            }
        }
        if (preInternal == null && !isFeeOnlyOrDividend && profile.brokers.any { decisionText.contains(it) }) {
            val isMembershipOrPurchase = listOf("会员", "续费", "课程", "套餐", "商城", "软件").any { decisionText.contains(it) }
            val hasTransferContext = listOf("转账", "存管", "转出", "转入", "划转", "证券", "保证金", "银证").any { decisionText.contains(it) }
            if (!isMembershipOrPurchase && hasTransferContext) {
                preInternal = "交易对手匹配本地券商列表（银证资金划转），属于内部流转。"
            }
        }
        val names = listOf(profile.realName) + profile.aliases
        if (preInternal == null && names.filter { it.isNotBlank() }.any { name ->
                listOf("向", "给", "收款方：", "收款人：").any { decisionText.contains(it + name) }
            }) {
            preInternal = "收款方匹配本人档案"
        }

        val priority = when {
            notif.appPackage == "com.tencent.mm" && notif.sourceType == "accessibility_page" -> 100
            notif.appPackage == "com.eg.android.AlipayGphone" && notif.sourceType == "accessibility_page" -> 100
            notif.appPackage == "com.tencent.mm" -> 90
            notif.appPackage == "com.eg.android.AlipayGphone" -> 90
            notif.appPackage == "com.unionpay" -> 70
            notif.sourceType == "sms" -> 40
            notif.appName.contains("银行") || notif.appPackage.lowercase().contains("bank") -> 60
            else -> 55
        }

        val merchantHint = notificationMerchant(notif, decisionText)
        val parsedBodyMinuteMs = parseBankBodyEventMinuteMs(decisionText, notif.timestampMs)
        val fp = notif.dedupFingerprintOverride?.takeIf { it.isNotBlank() }
            ?: shortFingerprint(notif.appPackage, notif.sourceType, primaryCand?.amountMinor, primaryCand?.currency ?: "CNY", merchantHint, notif.timestampMs / 60_000L)
        val singleSourceBank = if (notif.sourceType == "sms") {
            extractCanonicalBankName("", decisionText, emptyList())
        } else {
            null
        }
        val effectiveChannelPrefix = singleSourceBank ?: notif.appName
        val sourceRecord = TransactionSource(
            id = UUID.randomUUID().toString(),
            sourceType = notif.sourceType,
            appPackage = notif.appPackage,
            appName = notif.appName,
            externalId = notif.externalId,
            observedAtMs = nowProvider(),
            sourceEventTimeMs = parsedBodyMinuteMs ?: notif.timestampMs,
            amountCandidates = extraction.candidates,
            matcherVersion = "v3-local-1",
            shortFingerprint = fp,
            cardTail = cardTail,
            merchantHint = if (merchantHint == "未知商户") "" else merchantHint,
            channelLabel = if (cardTail != null) "$effectiveChannelPrefix($cardTail)" else effectiveChannelPrefix
        )

        return ParsedClue(
            raw = notif,
            amountMinor = primaryCand?.amountMinor,
            currency = primaryCand?.currency ?: "CNY",
            scale = primaryCand?.scale ?: 2,
            candidates = extraction.candidates,
            primaryCandidateId = primaryCand?.candidateId,
            feeCandidateId = extraction.feeCandidate?.candidateId,
            splitPartIds = extraction.splitParts.map { it.candidateId },
            settlementCandidateId = extraction.settlementCandidate?.candidateId,
            ambiguityReason = extraction.ambiguityReason ?: notif.ambiguityOverride,
            roughDirection = roughDir,
            priority = priority,
            cardTail = cardTail,
            isZeroAuth = isZeroAuth,
            preInternalReason = preInternal,
            sourceRecord = sourceRecord,
            decisionText = decisionText
        )
    }

    private fun shortFingerprint(
        pkg: String,
        sourceType: String,
        amountMinor: Long?,
        currency: String,
        merchant: String,
        minuteBucket: Long
    ): String {
        val raw = "$pkg|$sourceType|${amountMinor ?: -1}|$currency|$merchant|$minuteBucket"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun notificationMerchant(raw: RawNotification, decisionText: String? = null): String {
        val override = raw.merchantOverride?.trim()
        if (!override.isNullOrBlank() && override != "未知商户") return override
        val effectiveText = decisionText?.takeIf { it.isNotBlank() } ?: raw.content
        val merchant = AiClient.extractMerchant(effectiveText)
        if (merchant != "未知商户") return merchant
        if (decisionText != null) return "未知商户"
        val title = raw.title.trim()
        return if (title.endsWith("咖啡") || title.endsWith("便利店") || title.endsWith("超市")) title
        else AiClient.extractMerchant(title)
    }

    private fun findMatchingBuffer(clue: ParsedClue, nowMs: Long): BufferedGroup? {
        if (clue.ambiguityReason != null) return null
        val amountMinor = clue.amountMinor ?: return null
        for (group in buffers.values) {
            if (abs(nowMs - group.createdAtMs) > dedupWindowMs) continue
            val gAmt = group.amountMinor ?: continue
            if (group.currency != clue.currency) continue

            val sameDir = group.roughDirection == clue.roughDirection ||
                group.roughDirection == "UNKNOWN" || clue.roughDirection == "UNKNOWN" ||
                (group.roughDirection == "REFUND" && clue.roughDirection == "IN") ||
                (group.roughDirection == "IN" && clue.roughDirection == "REFUND")
            if (!sameDir) continue

            // Check composite split-part match inside buffer ONLY when both sides share a non-blank strong externalId
            val isSplitPartMatch = gAmt > amountMinor && clue.raw.appPackage !in group.clues.map { it.raw.appPackage } &&
                group.clues.any { prior ->
                    hasTrustedBufferCorrelation(prior, clue) &&
                        prior.splitPartIds.any { sid ->
                            prior.candidates.any { it.candidateId == sid && it.amountMinor == amountMinor && it.currency == clue.currency }
                        }
                }
            if (isSplitPartMatch) {
                return group
            }

            if (gAmt == amountMinor) {
                if (!clue.raw.externalId.isNullOrBlank() &&
                    group.clues.any { !it.raw.externalId.isNullOrBlank() && it.raw.externalId != clue.raw.externalId }
                ) {
                    continue
                }
                if (clue.raw.appPackage == ScreenBillParser.PKG_WECHAT &&
                    group.clues.any { it.raw.appPackage == ScreenBillParser.PKG_ALIPAY }
                ) {
                    continue
                }
                if (clue.raw.appPackage == ScreenBillParser.PKG_ALIPAY &&
                    group.clues.any { it.raw.appPackage == ScreenBillParser.PKG_WECHAT }
                ) {
                    continue
                }
                if (group.clues.any { it.cardTail != null && clue.cardTail != null && it.cardTail != clue.cardTail }) continue
                val merchant = notificationMerchant(clue.raw)
                if (group.clues.any { prior ->
                    val other = notificationMerchant(prior.raw)
                    !isGenericMerchantName(merchant) && !isGenericMerchantName(other) &&
                        !merchant.contains(other) && !other.contains(merchant)
                }) continue
                val existingApps = group.clues.map { it.raw.appPackage }.toSet()
                val existingSources = group.clues.map { it.raw.appPackage to it.raw.sourceType }.toSet()
                // Exact same notificationId slot update ALWAYS merges; for non-SMS app notifications ONLY
                // (e.g. WeChat child + FLAG_GROUP_SUMMARY shell emitted ~80ms apart), allow a single
                // 1-to-1 leaf<->summary pair within 3s matching exact content and non-conflicting groupKeyHash
                // (strictly disabled for SMS so SMS never silently swallows genuine duplicate messages).
                val isSameAppNearDuplicate = group.clues.any { prior ->
                    prior.raw.appPackage == clue.raw.appPackage &&
                        prior.raw.notificationId == clue.raw.notificationId
                } || (clue.raw.sourceType != "sms" &&
                    group.clues.none { it.raw.appPackage == clue.raw.appPackage && it.raw.fromSummary == clue.raw.fromSummary && it.raw.content == clue.raw.content } &&
                    group.clues.any { prior ->
                        prior.raw.appPackage == clue.raw.appPackage &&
                            prior.raw.sourceType == clue.raw.sourceType &&
                            prior.raw.fromSummary != clue.raw.fromSummary &&
                            abs(prior.raw.timestampMs - clue.raw.timestampMs) <= 3_000L &&
                            prior.raw.content == clue.raw.content &&
                            (prior.raw.notifGroupKeyHash.isBlank() ||
                                clue.raw.notifGroupKeyHash.isBlank() ||
                                prior.raw.notifGroupKeyHash == clue.raw.notifGroupKeyHash)
                    })
                val isSameAppDiffSource = clue.raw.appPackage in existingApps &&
                    (clue.raw.appPackage to clue.raw.sourceType) !in existingSources
                val isCrossAppWithTrustedCorrelation = clue.raw.appPackage !in existingApps &&
                    group.clues.any { prior -> hasTrustedBufferCorrelation(prior, clue) }
                if (isCrossAppWithTrustedCorrelation || isSameAppDiffSource || isSameAppNearDuplicate) {
                    return group
                }
            }
        }
        return null
    }

    private enum class ChannelRole {
        PAYMENT_APP,
        BANK_APP,
        SMS,
        OTHER
    }

    private fun classifyChannelRole(appPackage: String, appName: String, sourceType: String): ChannelRole {
        val pkg = appPackage.lowercase(java.util.Locale.US)
        val name = appName.trim()
        if (sourceType == "sms" || name.contains("短信") || pkg.contains("mms") || pkg.contains("messaging") || pkg == "sms") {
            return ChannelRole.SMS
        }
        if (appPackage == ScreenBillParser.PKG_WECHAT ||
            appPackage == ScreenBillParser.PKG_ALIPAY ||
            appPackage == "com.unionpay" ||
            name.contains("微信") || name.contains("支付宝") || name.contains("云闪付")
        ) {
            return ChannelRole.PAYMENT_APP
        }
        if (name.contains("银行") || name.contains("建行") || name.contains("工行") || name.contains("农行") ||
            name.contains("招行") || name.contains("中行") || name.contains("交行") || name.contains("邮储") ||
            pkg.contains("ccb") || pkg.contains("icbc") || pkg.contains("cmb") || pkg.contains("abchina") ||
            pkg.contains("chinamworld") || pkg.contains("boc") || pkg.contains("bank")
        ) {
            return ChannelRole.BANK_APP
        }
        return ChannelRole.OTHER
    }

    private fun isCrossChannelCompatible(
        aPkg: String,
        aSourceType: String,
        aRole: ChannelRole,
        bPkg: String,
        bSourceType: String,
        bRole: ChannelRole
    ): Boolean {
        // Never merge WeChat with Alipay
        if ((aPkg == ScreenBillParser.PKG_WECHAT && bPkg == ScreenBillParser.PKG_ALIPAY) ||
            (aPkg == ScreenBillParser.PKG_ALIPAY && bPkg == ScreenBillParser.PKG_WECHAT)
        ) {
            return false
        }
        // Same payment app: allow Accessibility screen capture <-> Notification corroboration
        if (aPkg == bPkg && aRole == ChannelRole.PAYMENT_APP && aSourceType != bSourceType) {
            return true
        }
        // Distinct channel roles across Payment App, Bank App, and Bank SMS
        val isFinancialTriple = setOf(ChannelRole.PAYMENT_APP, ChannelRole.BANK_APP, ChannelRole.SMS)
        if (aRole != bRole && aRole in isFinancialTriple && bRole in isFinancialTriple) {
            return true
        }
        return false
    }

    private fun isAcquirerOrBankGenericMerchant(merchant: String): Boolean {
        val m = merchant.trim().trimStart('-', '+')
        if (isGenericMerchantName(m)) return true
        val acquirerHints = listOf(
            "网络科技", "支付科技", "支付服务", "清算", "收单", "银联商务", "拉卡拉", "收钱吧",
            "通联", "财付通", "好付", "快捷支付", "网上银行", "银行卡", "支出", "消费"
        )
        return acquirerHints.any { m.contains(it) }
    }

    private fun isMoreSpecificPaymentMethod(existing: String, incoming: String): Boolean {
        val inc = incoming.trim()
        if (inc.isBlank() || inc == "未知" || inc == "其他" || inc == "短信") return false
        val ext = existing.trim()
        val incHasTail = extractOwnCardTail(inc) != null
        val extHasTail = extractOwnCardTail(ext) != null
        if (incHasTail && !extHasTail) return true
        if (ext.isBlank() || ext == "未知" || ext == "其他" || ext == "支付宝" || ext == "微信" || ext == "花呗") {
            return inc != "花呗"
        }
        return false
    }

    /**
     * Requires a shared non-blank strong transaction/order ID (externalId) before auto-merging
     * two different apps inside the short dedup buffer.
     * Shared card tails or payment-gateway names (e.g. 支付宝/财付通) are NOT unique per transaction
     * and therefore NEVER trigger silent buffer merging; they only participate in post-commit
     * NEEDS_REVIEW candidate matching for explicit user confirmation.
     */
    private fun hasTrustedBufferCorrelation(a: ParsedClue, b: ParsedClue): Boolean {
        return !a.raw.externalId.isNullOrBlank() && a.raw.externalId == b.raw.externalId
    }

    private fun findQualifiedCrossChannelCandidates(
        payload: MergedPayload,
        ai: AiParseResult,
        sources: List<TransactionSource>
    ): List<Transaction> {
        val recent = store.findBackfillCandidates(
            amountMinor = ai.amountMinor,
            currency = ai.currency,
            sinceMs = payload.createdAtMs - CROSS_CHANNEL_DEDUP_WINDOW_MS,
            untilMs = payload.createdAtMs + CROSS_CHANNEL_DEDUP_WINDOW_MS
        )
        if (recent.isEmpty()) return emptyList()

        val incomingExternalIds = sources.mapNotNull { it.externalId?.takeIf(String::isNotBlank) }.toSet()
        val incomingTail = extractAnyCardTail(ai.paymentMethod, payload.sanitizedText, sources)
        val incomingBank = extractCanonicalBankName(ai.paymentMethod, payload.sanitizedText, sources)
        val incomingBalanceMinor = sources.flatMap { it.amountCandidates }
            .firstOrNull { it.role == AmountRole.BALANCE }?.amountMinor
        val incomingEventTimeMs = sources.firstNotNullOfOrNull { it.sourceEventTimeMs } ?: payload.createdAtMs
        val incomingRoles = sources.map { Triple(it.appPackage, it.sourceType, classifyChannelRole(it.appPackage, it.appName, it.sourceType)) }
        val incomingMerchantConcrete = !isAcquirerOrBankGenericMerchant(ai.merchant)

        return recent.filter { cand ->
            val sameDir = cand.direction == ai.direction ||
                (cand.direction == TxDirection.REFUND && ai.direction == TxDirection.INCOME) ||
                (cand.direction == TxDirection.INCOME && ai.direction == TxDirection.REFUND)
            if (!sameDir) return@filter false

            val existingSources = store.listSourcesForTransaction(cand.id).map { it.first }
            val candEventTimeMs = existingSources.firstNotNullOfOrNull { it.sourceEventTimeMs } ?: cand.occurredAtMs
            val arrivalDelta = abs(payload.createdAtMs - cand.occurredAtMs)
            val bodyMinuteDelta = abs(incomingEventTimeMs - candEventTimeMs)
            if (arrivalDelta > CROSS_CHANNEL_DEDUP_WINDOW_MS && bodyMinuteDelta > 60_000L) return@filter false

            // Two explicitly distinct concrete merchants (neither is generic/acquirer) are independent purchases!
            val candMerchantConcrete = !isAcquirerOrBankGenericMerchant(cand.merchant)
            if (incomingMerchantConcrete && candMerchantConcrete &&
                !ai.merchant.contains(cand.merchant) && !cand.merchant.contains(ai.merchant)
            ) {
                return@filter false
            }

            val existingExternalIds = existingSources.mapNotNull { it.externalId?.takeIf(String::isNotBlank) }.toSet()
            if (incomingExternalIds.isNotEmpty() && existingExternalIds.isNotEmpty() &&
                incomingExternalIds.intersect(existingExternalIds).isEmpty()
            ) {
                return@filter false
            }

            val candTail = extractAnyCardTail(cand.paymentMethod, cand.sanitizedText, existingSources)
            val candBank = extractCanonicalBankName(cand.paymentMethod, cand.sanitizedText, existingSources)
            if (incomingBank != null && candBank != null && incomingBank != candBank) {
                return@filter false
            }
            if (incomingTail != null && candTail != null && incomingTail != candTail) {
                return@filter false
            }

            // Same-card balance conflict guard (strict != 0L): two rapid identical-amount charges yield different balances.
            if (incomingTail != null && candTail == incomingTail && incomingBalanceMinor != null) {
                val candBalanceMinor = existingSources.flatMap { it.amountCandidates }
                    .firstOrNull { it.role == AmountRole.BALANCE }?.amountMinor
                if (candBalanceMinor != null && incomingBalanceMinor != candBalanceMinor) {
                    return@filter false
                }
            }

            // Reject if existing tx already has a source from the exact same (appPackage, sourceType) channel
            val existingAppSourceKeys = existingSources.map { it.appPackage to it.sourceType }.toSet()
            if (sources.any { (it.appPackage to it.sourceType) in existingAppSourceKeys }) {
                return@filter false
            }

            // Reject WeChat <-> Alipay conflict
            val hasWeChatAlipayConflict = existingSources.any { es ->
                sources.any { inc ->
                    (es.appPackage == ScreenBillParser.PKG_WECHAT && inc.appPackage == ScreenBillParser.PKG_ALIPAY) ||
                        (es.appPackage == ScreenBillParser.PKG_ALIPAY && inc.appPackage == ScreenBillParser.PKG_WECHAT)
                }
            }
            if (hasWeChatAlipayConflict) return@filter false

            val existingRoles = if (existingSources.isNotEmpty()) {
                existingSources.map { Triple(it.appPackage, it.sourceType, classifyChannelRole(it.appPackage, it.appName, it.sourceType)) }
            } else {
                cand.sourceChannels.map { ch -> Triple("", "notification", classifyChannelRole("", ch, "notification")) }
            }

            existingRoles.any { (ePkg, eType, eRole) ->
                incomingRoles.any { (iPkg, iType, iRole) ->
                    isCrossChannelCompatible(ePkg, eType, eRole, iPkg, iType, iRole)
                }
            }
        }
    }

    private fun findCrossChannelReviewCandidate(
        payload: MergedPayload,
        ai: AiParseResult,
        sources: List<TransactionSource>
    ): Transaction? {
        val qualified = findQualifiedCrossChannelCandidates(payload, ai, sources)
        // Return closest candidate to hint user review; never auto-swallow!
        return qualified.minByOrNull { abs(it.occurredAtMs - payload.createdAtMs) }
    }

    /**
     * Dedicated same-channel short-window (60s) repost review candidate lookup, strictly separated from
     * cross-channel matching. Never silently swallows: preserves the incoming transaction as an independent
     * NEEDS_REVIEW row pointing to the closest matching same-channel transaction when there is no strong-ID
     * or balance conflict (same card with changed balance means two distinct real transactions!).
     */
    private fun findSameChannelShortWindowRepostCandidate(
        payload: MergedPayload,
        ai: AiParseResult,
        sources: List<TransactionSource>
    ): Transaction? {
        val primarySrc = sources.firstOrNull() ?: return null
        if (primarySrc.sourceType != "sms" && primarySrc.sourceType != "notification") return null
        val recent = store.findBackfillCandidates(
            amountMinor = ai.amountMinor,
            currency = ai.currency,
            sinceMs = payload.createdAtMs - SAME_CHANNEL_REPOST_WINDOW_MS,
            untilMs = payload.createdAtMs + SAME_CHANNEL_REPOST_WINDOW_MS
        )
        if (recent.isEmpty()) return null

        val incomingExternalIds = sources.mapNotNull { it.externalId?.takeIf(String::isNotBlank) }.toSet()
        val incomingBalanceMinor = sources.flatMap { it.amountCandidates }
            .firstOrNull { it.role == AmountRole.BALANCE }?.amountMinor
        val incomingTail = extractAnyCardTail(ai.paymentMethod, payload.decisionTextForHints.ifBlank { payload.sanitizedText }, sources)
        val incomingBank = extractCanonicalBankName(ai.paymentMethod, payload.decisionTextForHints.ifBlank { payload.sanitizedText }, sources)
        val incomingNormText = normalizeSmsRepushText(payload.sanitizedText)
        val incomingEventTimeMs = primarySrc.sourceEventTimeMs ?: payload.createdAtMs
        val incomingMerchantConcrete = !isAcquirerOrBankGenericMerchant(ai.merchant)

        val candidates = recent.filter { cand ->
            if (cand.direction != ai.direction) return@filter false
            if (cand.status != TxStatus.RECORDED && cand.status != TxStatus.NEEDS_REVIEW) return@filter false
            if (abs(payload.createdAtMs - cand.occurredAtMs) > SAME_CHANNEL_REPOST_WINDOW_MS) return@filter false

            val existingSources = store.listSourcesForTransaction(cand.id).map { it.first }
            val matchingSrc = existingSources.firstOrNull {
                it.appPackage == primarySrc.appPackage && it.sourceType == primarySrc.sourceType
            } ?: return@filter false

            val existingExternalIds = existingSources.mapNotNull { it.externalId?.takeIf(String::isNotBlank) }.toSet()
            if (incomingExternalIds.isNotEmpty() && existingExternalIds.isNotEmpty() &&
                incomingExternalIds.intersect(existingExternalIds).isEmpty()
            ) {
                return@filter false
            }

            val candTail = extractAnyCardTail(cand.paymentMethod, cand.sanitizedText, existingSources)
            if (incomingTail != null && candTail != null && incomingTail != candTail) {
                return@filter false
            }

            // Strict balance conflict check (!= 0L): two real consecutive same-amount SMS messages have different balances.
            if (incomingBalanceMinor != null) {
                val candBalanceMinor = existingSources.flatMap { it.amountCandidates }
                    .firstOrNull { it.role == AmountRole.BALANCE }?.amountMinor
                if (candBalanceMinor != null && candBalanceMinor != incomingBalanceMinor) {
                    return@filter false
                }
            }

            val candMerchantConcrete = !isAcquirerOrBankGenericMerchant(cand.merchant)
            if (incomingMerchantConcrete && candMerchantConcrete &&
                !ai.merchant.contains(cand.merchant) && !cand.merchant.contains(ai.merchant)
            ) {
                return@filter false
            }

            // Require positive repost similarity: exact normalized sanitized text match, OR (for SMS only)
            // same bank + same card tail + same body minute with no balance conflict.
            val candNormText = normalizeSmsRepushText(cand.sanitizedText)
            val exactTextMatch = incomingNormText.isNotBlank() && incomingNormText == candNormText
            val candBank = extractCanonicalBankName(cand.paymentMethod, cand.sanitizedText, existingSources)
            val candEventTimeMs = matchingSrc.sourceEventTimeMs ?: cand.occurredAtMs
            val sameSmsBankMinuteRepost = primarySrc.sourceType == "sms" &&
                incomingBank != null && candBank == incomingBank &&
                incomingTail != null && candTail == incomingTail &&
                abs(incomingEventTimeMs - candEventTimeMs) < 60_000L
            exactTextMatch || sameSmsBankMinuteRepost
        }
        return candidates.minByOrNull { abs(it.occurredAtMs - payload.createdAtMs) }
    }

    private fun tryAutoMergeHighConfidenceCrossChannel(
        payload: MergedPayload,
        ai: AiParseResult,
        resolvedCategory: String,
        sources: List<TransactionSource>,
        aiGateDecision: GatekeeperDecision?,
        now: Long
    ): Transaction? {
        // Strictly restrict weak-evidence auto-merge to ordinary EXPENSE <-> EXPENSE (never INCOME/REFUND)
        if (ai.direction != TxDirection.EXPENSE) return null

        // Global uniqueness check across ALL active same-amount EXPENSE rows in the 5-minute window
        // (never declare uniqueness only after filtering out conflicting/same-channel rows!)
        val allActiveExpensesInWindow = store.findBackfillCandidates(
            amountMinor = ai.amountMinor,
            currency = ai.currency,
            sinceMs = payload.createdAtMs - CROSS_CHANNEL_DEDUP_WINDOW_MS,
            untilMs = payload.createdAtMs + CROSS_CHANNEL_DEDUP_WINDOW_MS
        ).filter {
            (it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW) &&
                it.direction == TxDirection.EXPENSE
        }
        if (allActiveExpensesInWindow.size != 1) return null

        val qualified = findQualifiedCrossChannelCandidates(payload, ai, sources)
            .filter { it.direction == TxDirection.EXPENSE }
        if (qualified.size != 1) return null
        val target = qualified.single()
        if (target.id != allActiveExpensesInWindow.single().id) return null
        if (target.status != TxStatus.RECORDED && target.status != TxStatus.NEEDS_REVIEW) return null

        // Do NOT auto-merge into a target whose own bill identity/validity is unresolved
        // (e.g. ambiguous amounts, AI noise suspect, same-channel repost review, or untyped NEEDS_REVIEW);
        // keep as independent candidate for explicit user review instead.
        if (target.status == TxStatus.NEEDS_REVIEW && hasUnresolvedOwnTargetReview(target)) {
            return null
        }

        // Proxy / family-card / unknown-FX redline: never give 5A positive auto-merge evidence
        val incomingDecisionText = payload.decisionTextForHints.ifBlank { payload.sanitizedText }
        if (hasProxyOrFamilyCardCue(incomingDecisionText) || hasProxyOrFamilyCardCue(target.sanitizedText)) {
            return null
        }
        if (target.settlementIsEstimated || (payload.settlementCandidate?.isEstimated == true)) {
            return null
        }

        val existingPaired = store.listSourcesForTransaction(target.id)
        val existingSources = existingPaired.map { it.first }
        // Never allow legacy zero-source rows to auto-pass 5A weak-evidence merge
        if (existingSources.isEmpty() || target.legacyMissingSources) return null

        val incomingTail = extractAnyCardTail(ai.paymentMethod, incomingDecisionText, sources)
        val candTail = extractAnyCardTail(target.paymentMethod, target.sanitizedText, existingSources)
        val incomingBank = extractCanonicalBankName(ai.paymentMethod, incomingDecisionText, sources)
        val candBank = extractCanonicalBankName(target.paymentMethod, target.sanitizedText, existingSources)
        val incomingEventTimeMs = sources.firstNotNullOfOrNull { it.sourceEventTimeMs } ?: payload.createdAtMs
        val candEventTimeMs = existingSources.firstNotNullOfOrNull { it.sourceEventTimeMs } ?: target.occurredAtMs
        val arrivalDelta = abs(payload.createdAtMs - target.occurredAtMs)

        val incomingMerchantConcrete = !isAcquirerOrBankGenericMerchant(ai.merchant)
        val candMerchantConcrete = !isAcquirerOrBankGenericMerchant(target.merchant)
        val atLeastOneGeneric = !incomingMerchantConcrete || !candMerchantConcrete

        val incomingRoleSet = sources.map { classifyChannelRole(it.appPackage, it.appName, it.sourceType) }.toSet()
        val existingRoleSet = existingSources.map { classifyChannelRole(it.appPackage, it.appName, it.sourceType) }.toSet()
        val incomingIsWallet = ChannelRole.PAYMENT_APP in incomingRoleSet
        val existingIsWallet = ChannelRole.PAYMENT_APP in existingRoleSet
        val incomingIsBank = ChannelRole.BANK_APP in incomingRoleSet || ChannelRole.SMS in incomingRoleSet
        val existingIsBank = ChannelRole.BANK_APP in existingRoleSet || ChannelRole.SMS in existingRoleSet

        // Hard duplicate bank-role veto BEFORE BOTH positive-evidence branches (pairedBankEvidence & walletBankPositive):
        // Prevents a second SMS (even from a different SMS package) or a second BANK_APP notification from
        // auto-merging into a mixed [Wallet + Bank] transaction via walletBankPositive!
        val hasDuplicateBankRole =
            (ChannelRole.SMS in incomingRoleSet && ChannelRole.SMS in existingRoleSet) ||
            (ChannelRole.BANK_APP in incomingRoleSet && ChannelRole.BANK_APP in existingRoleSet)
        if (hasDuplicateBankRole) return null

        // Positive local evidence #1 (5A single-source BANK_APP <-> SMS):
        // Allows target to already contain PAYMENT_APP (e.g. [Alipay + SMS] <- CCB App), while strictly requiring:
        // - incoming is pure single-source bank (not wallet);
        // - no duplicate bank role already present on target (SMS<->SMS or BANK_APP<->BANK_APP rejected);
        // - ONE single confirmed bank source on target independently provides matching (canonicalBank, cardTail,
        //   sourceEventTimeMs) without borrowing fields across group sources;
        // - strict exact balance equality when both balances exist (!= 0L rejects).
        val incomingSingleBankList = extractSingleBankSourceEvidences(sources, ai.paymentMethod, incomingDecisionText)
        val targetSingleBankList = extractSingleBankSourceEvidences(
            sources = existingSources,
            singleSourcePaymentMethodFallback = if (existingSources.size == 1) target.paymentMethod else "",
            singleSourceTextFallback = if (existingSources.size == 1) target.sanitizedText else ""
        )
        val pairedBankEvidence: Pair<SingleBankSourceEvidence, SingleBankSourceEvidence>? =
            if (!incomingIsWallet && incomingSingleBankList.size == 1 && target.status == TxStatus.RECORDED) {
                val incBankEv = incomingSingleBankList.single()
                val sameRoleAlreadyOnTarget = existingSources.any {
                    classifyChannelRole(it.appPackage, it.appName, it.sourceType) == incBankEv.role
                }
                val complementaryRole = if (incBankEv.role == ChannelRole.SMS) ChannelRole.BANK_APP else ChannelRole.SMS
                val targetComplementary = targetSingleBankList.filter { it.role == complementaryRole }
                if (!sameRoleAlreadyOnTarget && targetComplementary.size == 1) {
                    val tgtBankEv = targetComplementary.single()
                    val bankAndTailMatch = incBankEv.canonicalBank == tgtBankEv.canonicalBank &&
                        incBankEv.cardTail == tgtBankEv.cardTail
                    val balanceConflict = incBankEv.balanceMinor != null &&
                        tgtBankEv.balanceMinor != null &&
                        incBankEv.balanceMinor != tgtBankEv.balanceMinor
                    if (bankAndTailMatch && !balanceConflict) incBankEv to tgtBankEv else null
                } else {
                    null
                }
            } else {
                null
            }
        val sameBankAndCardPositive = pairedBankEvidence != null
        val bodyMinuteDelta = if (pairedBankEvidence != null) {
            abs(pairedBankEvidence.first.eventTimeMs - pairedBankEvidence.second.eventTimeMs)
        } else {
            abs(incomingEventTimeMs - candEventTimeMs)
        }

        // Positive local evidence #2: Wallet <-> Bank MUST prove gateway/account/concrete-merchant binding
        // (never treats missing bank merchant or model score alone as positive evidence!)
        val walletBankPositive = when {
            incomingIsWallet && existingIsBank -> hasPositiveWalletBankBinding(
                walletSources = sources,
                walletPaymentMethod = ai.paymentMethod,
                walletText = incomingDecisionText,
                walletMerchant = ai.merchant,
                walletBank = incomingBank,
                walletTail = incomingTail,
                bankText = target.sanitizedText,
                bankMerchant = target.merchant,
                bankName = candBank,
                bankTail = candTail
            )
            existingIsWallet && incomingIsBank -> hasPositiveWalletBankBinding(
                walletSources = existingSources,
                walletPaymentMethod = target.paymentMethod,
                walletText = target.sanitizedText,
                walletMerchant = target.merchant,
                walletBank = candBank,
                walletTail = candTail,
                bankText = incomingDecisionText,
                bankMerchant = ai.merchant,
                bankName = incomingBank,
                bankTail = incomingTail
            )
            else -> false
        }

        // Neither same-bank-same-card nor wallet-bank positive local binding holds -> NEVER auto-merge
        if (!sameBankAndCardPositive && !walletBankPositive) return null

        val strongSameCardEvidence = sameBankAndCardPositive &&
            atLeastOneGeneric &&
            (bodyMinuteDelta <= 60_000L || arrivalDelta <= 120_000L)
        val strongWalletBankEvidence = walletBankPositive && arrivalDelta <= 90_000L
        // AI gatekeeper can ONLY corroborate an already-established positive local binding (extending window up to 5min)
        val aiCorroboratedEvidence = (sameBankAndCardPositive || walletBankPositive) &&
            aiGateDecision != null &&
            aiGateDecision.action == GatekeeperAction.SUGGEST_MERGE &&
            aiGateDecision.confidence >= 0.85 &&
            aiGateDecision.suggestedTargetTxId == target.id

        if (!strongSameCardEvidence && !strongWalletBankEvidence && !aiCorroboratedEvidence) {
            return null
        }

        val finalDirection = TxDirection.EXPENSE
        val shouldUpgradeMerchant = !candMerchantConcrete && incomingMerchantConcrete
        val finalMerchant = if (shouldUpgradeMerchant) ai.merchant else target.merchant
        val finalSummary = if (shouldUpgradeMerchant) {
            ai.itemSummary.ifBlank { "${finalMerchant} 交易" }
        } else {
            target.itemSummary
        }
        val genericCategories = setOf("日用", "其他", "其他支出", "未分类")
        val finalCategory = when {
            target.category in genericCategories && resolvedCategory !in genericCategories -> resolvedCategory
            shouldUpgradeMerchant && target.category in genericCategories ->
                AiClient.inferCategory("$finalSummary $finalMerchant", finalMerchant, finalDirection)
            else -> target.category
        }
        val targetPaymentHasTail = Regex("""\d{4}""").containsMatchIn(target.paymentMethod)
        val incomingPaymentHasTail = Regex("""\d{4}""").containsMatchIn(ai.paymentMethod)
        val finalPaymentMethod = when {
            targetPaymentHasTail -> target.paymentMethod
            incomingPaymentHasTail -> ai.paymentMethod
            target.paymentMethod in setOf("微信", "支付宝", "默认钱包", "") && ai.paymentMethod.isNotBlank() -> ai.paymentMethod
            else -> target.paymentMethod
        }
        val updatedChannels = (target.sourceChannels + payload.sourceChannels).distinct()
        val evidenceLabel = when {
            strongSameCardEvidence -> "同银行同卡号紧耦合"
            strongWalletBankEvidence -> "钱包+银行通道匹配"
            else -> "通道匹配+AI审单确认"
        }
        val incomingChText = payload.sourceChannels.joinToString("+").ifBlank { "跨渠道" }
        // NEVER silently clear target's existing NEEDS_REVIEW status during auto-merge!
        val finalStatus = target.status
        val updatedTarget = target.copy(
            direction = finalDirection,
            merchant = finalMerchant,
            itemSummary = finalSummary,
            category = finalCategory,
            paymentMethod = finalPaymentMethod,
            sourceChannels = updatedChannels,
            mergedNotifications = target.mergedNotifications + payload.mergedNotifications,
            status = finalStatus,
            relatedTxId = target.relatedTxId,
            updatedAtMs = now,
            revision = target.revision + 1,
            aiReasoning = "${target.aiReasoning} [自动合并跨渠道来源:$incomingChText($evidenceLabel)，保留双来源可一键拆回]"
        )

        // Check if target already has a unique active causal parent boundary at (target.id, target.revision)
        // so chained auto-merges (e.g. M1 -> M2) can be cleanly split back layer-by-layer (S2 -> S1).
        val priorChanges = store.listChanges(Int.MAX_VALUE)
        val (_, activeParentAuths) = resolveCausalBoundaryForPrimary(target.id, target.revision, priorChanges)
        val parentBoundaryOpId = if (activeParentAuths.size == 1) {
            val parentLookup = findMatchingMergeBoundaryRestore(target, existingPaired.map { it.second })
            if (parentLookup is MergeBoundaryLookup.ExactMatch) parentLookup.boundaryOpId else null
        } else {
            null
        }

        val incomingStandaloneTx = Transaction(
            id = payload.groupId,
            occurredAtMs = payload.createdAtMs,
            observedAtMs = payload.observedAtMs,
            updatedAtMs = now,
            revision = 1,
            direction = TxDirection.EXPENSE,
            amountMinor = ai.amountMinor,
            currency = ai.currency,
            scale = ai.scale,
            merchant = ai.merchant,
            itemSummary = ai.itemSummary,
            category = resolvedCategory,
            paymentMethod = ai.paymentMethod,
            sourceChannels = payload.sourceChannels,
            mergedNotifications = payload.mergedNotifications,
            status = TxStatus.RECORDED,
            deepLink = payload.deepLink,
            deepLinkLabel = payload.deepLinkLabel,
            sanitizedText = payload.sanitizedText,
            aiModeUsed = ai.aiModeUsed,
            aiReasoning = ai.reasoning
        )
        val incomingStandaloneLinks = sources.mapIndexed { idx, src ->
            val role = if (idx == 0) SourceLinkRole.PRIMARY_PAYMENT else SourceLinkRole.CORROBORATING_CHANNEL
            val candId = if (idx == 0) {
                ai.selectedCandidateId ?: src.amountCandidates.firstOrNull { AmountCandidateExtractor.isRoleBookableAsPrimary(it.role) }?.candidateId
            } else {
                src.amountCandidates.firstOrNull { AmountCandidateExtractor.isRoleBookableAsPrimary(it.role) }?.candidateId
            }
            TransactionSourceLink(
                transactionId = incomingStandaloneTx.id,
                sourceId = src.id,
                linkRole = role,
                candidateId = candId
            )
        }

        val newLinks = sources.map { src ->
            val candId = src.amountCandidates.firstOrNull { AmountCandidateExtractor.isRoleBookableAsPrimary(it.role) }?.candidateId
            TransactionSourceLink(
                transactionId = updatedTarget.id,
                sourceId = src.id,
                linkRole = SourceLinkRole.CORROBORATING_CHANNEL,
                candidateId = candId
            )
        }
        val priorLinks = existingPaired.map { it.second }
        val allBoundaryRestoreLinks = priorLinks + incomingStandaloneLinks
        val postMergeLinks = priorLinks + newLinks
        val change = TransactionChange(
            opType = ChangeOpType.MERGE,
            affectedTxIds = listOf(target.id, incomingStandaloneTx.id),
            beforeRevisions = mapOf(target.id to target.revision),
            afterRevisions = mapOf(target.id to updatedTarget.revision),
            inversePayloadJson = JSONObject().apply {
                put("mergeBoundary", true)
                put("boundarySchema", 2)
                put("primaryTxId", target.id)
                put("incomingTxId", incomingStandaloneTx.id)
                put("expectedIncomingStatus", "ABSENT")
                if (!parentBoundaryOpId.isNullOrBlank()) {
                    put("parentBoundaryOpId", parentBoundaryOpId)
                }
                put("postMergeTx", BackupCodec.txToJson(updatedTarget))
                put("postMergeLinks", JSONArray().apply {
                    for (l in postMergeLinks) {
                        put(JSONObject().apply {
                            put("transactionId", l.transactionId)
                            put("sourceId", l.sourceId)
                            put("linkRole", l.linkRole.name)
                            put("candidateId", l.candidateId ?: JSONObject.NULL)
                        })
                    }
                })
                put("transactions", JSONArray().apply {
                    put(BackupCodec.txToJson(target))
                    put(BackupCodec.txToJson(incomingStandaloneTx))
                })
                put("restoreLinksTxIds", JSONArray().apply {
                    put(target.id)
                    put(incomingStandaloneTx.id)
                })
                put("restoreLinks", JSONArray().apply {
                    for (l in allBoundaryRestoreLinks) {
                        put(JSONObject().apply {
                            put("transactionId", l.transactionId)
                            put("sourceId", l.sourceId)
                            put("linkRole", l.linkRole.name)
                            put("candidateId", l.candidateId ?: JSONObject.NULL)
                        })
                    }
                })
            }.toString(),
            createdAtMs = now
        )

        store.saveTransactionBundle(
            transactions = listOf(updatedTarget),
            sources = sources,
            links = newLinks,
            change = change
        )
        store.addLog(
            "AUTO_MERGE",
            "自动合并跨渠道重复来源($incomingChText / $evidenceLabel)至账单(${updatedTarget.id.take(8)} ${updatedTarget.merchant})，已保留原始证据可一键拆回"
        )
        return updatedTarget
    }

    private fun hasUnresolvedOwnTargetReview(target: Transaction): Boolean {
        if (target.status != TxStatus.NEEDS_REVIEW) return false
        if (target.relatedTxId.isNullOrBlank()) return true
        val r = target.aiReasoning
        return listOf("模糊", "歧义", "多个", "非动账", "疑似重推", "差额").any { r.contains(it) }
    }

    private fun hasProxyOrFamilyCardCue(text: String): Boolean {
        return listOf("亲属卡", "代付", "好友代付", "帮付", "他人代付").any { text.contains(it) }
    }

    /**
     * Extracts per-source bank evidence strictly from each individual BANK_APP or SMS source
     * (never borrowing canonical bank name, card tail, or timestamp across different sources in a group).
     */
    private fun extractSingleBankSourceEvidences(
        sources: List<TransactionSource>,
        singleSourcePaymentMethodFallback: String,
        singleSourceTextFallback: String
    ): List<SingleBankSourceEvidence> {
        val out = mutableListOf<SingleBankSourceEvidence>()
        val allowTextFallback = sources.size == 1
        for (src in sources) {
            val role = classifyChannelRole(src.appPackage, src.appName, src.sourceType)
            if (role != ChannelRole.BANK_APP && role != ChannelRole.SMS) continue
            val bank = extractCanonicalBankName(
                paymentMethod = if (allowTextFallback) singleSourcePaymentMethodFallback else src.channelLabel,
                fallbackText = if (allowTextFallback) singleSourceTextFallback else "",
                sources = listOf(src)
            ) ?: continue
            val tail = (src.cardTail?.takeIf { it.length == 4 }
                ?: if (allowTextFallback) extractSelfAndCounterpartyTails(singleSourcePaymentMethodFallback, singleSourceTextFallback).first else null)
                ?: continue
            val eventTime = src.sourceEventTimeMs ?: src.observedAtMs
            val bal = src.amountCandidates.firstOrNull { it.role == AmountRole.BALANCE }?.amountMinor
            out.add(
                SingleBankSourceEvidence(
                    source = src,
                    role = role,
                    canonicalBank = bank,
                    cardTail = tail,
                    eventTimeMs = eventTime,
                    balanceMinor = bal
                )
            )
        }
        return out
    }

    private fun hasPositiveWalletBankBinding(
        walletSources: List<TransactionSource>,
        walletPaymentMethod: String,
        walletText: String,
        walletMerchant: String,
        walletBank: String?,
        walletTail: String?,
        bankText: String,
        bankMerchant: String,
        bankName: String?,
        bankTail: String?
    ): Boolean {
        // Explicit non-bank wallet funding source (including standalone 零钱 / 余额 after stripping bank balance terms)
        // NEVER matches a bank card debit.
        val walletFundingCombined = "$walletPaymentMethod $walletText"
        val strippedBankBalanceTerms = walletFundingCombined
            .replace("可用余额", "")
            .replace("活期余额", "")
            .replace("账户余额", "")
            .replace("卡内余额", "")
            .replace("卡余额", "")
            .replace("余额为", "")
        val nonBankFundingCues = listOf(
            "零钱", "余额", "花呗", "白条", "抖音月付", "美团月付", "亲属卡", "信用购"
        )
        if (nonBankFundingCues.any { strippedBankBalanceTerms.contains(it) }) return false

        // Strictly require explicit funding account (BOTH canonical bank AND 4-digit card tail present and identical)
        // — never allow missing bank/tail or merchant similarity alone to pass as positive evidence!
        val explicitAccountMatch = walletBank != null &&
            bankName != null &&
            walletBank == bankName &&
            walletTail != null &&
            bankTail != null &&
            walletTail == bankTail
        if (!explicitAccountMatch) return false

        // Also require explicit matching gateway cue on the bank side for the exact wallet app
        val isWeChat = walletSources.any { it.appPackage == ScreenBillParser.PKG_WECHAT || it.appName.contains("微信") } ||
            walletPaymentMethod.contains("微信")
        val isAlipay = walletSources.any { it.appPackage == ScreenBillParser.PKG_ALIPAY || it.appName.contains("支付宝") } ||
            walletPaymentMethod.contains("支付宝")
        val bankCombined = "$bankMerchant $bankText"
        return when {
            isWeChat -> listOf("财付通", "微信支付", "微信", "Tenpay", "tenpay").any { bankCombined.contains(it) }
            isAlipay -> listOf("支付宝", "Alipay", "alipay").any { bankCombined.contains(it) }
            else -> false
        }
    }

    private fun extractCanonicalBankName(
        paymentMethod: String,
        fallbackText: String,
        sources: List<TransactionSource>
    ): String? {
        val combined = buildString {
            append(paymentMethod).append(' ')
            append(fallbackText).append(' ')
            for (s in sources) {
                append(s.appName).append(' ')
                append(s.channelLabel).append(' ')
                append(s.appPackage).append(' ')
            }
        }
        val explicitMatch = extractBankNameFromText(combined, "")
        if (explicitMatch != null) {
            return explicitMatch.removePrefix("中国")
        }
        return when {
            combined.contains("95533") || combined.contains("chinamworld") || combined.contains("建行") -> "建设银行"
            combined.contains("95588") || combined.contains("icbc") || combined.contains("工行") -> "工商银行"
            combined.contains("95599") || combined.contains("abchina") || combined.contains("农行") -> "农业银行"
            combined.contains("95566") || combined.contains("boc") || combined.contains("中行") -> "中国银行"
            combined.contains("95559") || combined.contains("bankcomm") || combined.contains("交行") -> "交通银行"
            combined.contains("95555") || combined.contains("cmb") || combined.contains("招行") -> "招商银行"
            combined.contains("95580") || combined.contains("psbc") || combined.contains("邮储") -> "邮储银行"
            combined.contains("95511") || combined.contains("pingan") -> "平安银行"
            combined.contains("95558") || combined.contains("ecitic") -> "中信银行"
            combined.contains("95595") || combined.contains("cebbank") -> "光大银行"
            combined.contains("95568") || combined.contains("cmbc") -> "民生银行"
            combined.contains("95561") || combined.contains("cib") -> "兴业银行"
            combined.contains("95528") || combined.contains("spdb") -> "浦发银行"
            combined.contains("95508") || combined.contains("cgb") -> "广发银行"
            combined.contains("95577") || combined.contains("hxb") -> "华夏银行"
            else -> null
        }
    }

    /**
     * Computes suspect-duplicate expense deduction strictly from verifiable duplicate-suspect edges
     * within the SAME month, SAME currency, and SAME scale.
     * - Rejects non-duplicate relatedTxId uses (refund parent, split funding, internal transfer, untyped legacy links).
     * - Never deducts across transitive chains (A->B->C) or cycles (A<->B) because A≈B and B≈C does NOT imply A≈C.
     * - Only strictly 1-to-1 unambiguous duplicate edges pointing to an active RECORDED anchor are deducted.
     */
    private fun computeVerifiedSuspectDuplicateExpenseMinor(
        monthlyActiveCurrencyTxs: List<Transaction>,
        expectedScale: Int
    ): Long {
        val expenseById = monthlyActiveCurrencyTxs
            .filter { it.direction == TxDirection.EXPENSE && it.scale == expectedScale }
            .associateBy { it.id }
        if (expenseById.size < 2) return 0L

        val verifiedEdges = mutableListOf<Pair<Transaction, Transaction>>()
        for (tx in expenseById.values) {
            if (tx.status != TxStatus.NEEDS_REVIEW) continue
            val targetId = tx.relatedTxId?.takeIf { it.isNotBlank() } ?: continue
            if (targetId == tx.id) continue
            if (!isExplicitSuspectDuplicateReview(tx)) continue
            val target = expenseById[targetId] ?: continue
            if (target.amountMinor != tx.amountMinor) continue
            if (target.currency != tx.currency || target.scale != tx.scale) continue
            verifiedEdges.add(tx to target)
        }
        if (verifiedEdges.isEmpty()) return 0L

        val outCount = HashMap<String, Int>()
        val inCount = HashMap<String, Int>()
        for ((from, to) in verifiedEdges) {
            outCount[from.id] = (outCount[from.id] ?: 0) + 1
            inCount[to.id] = (inCount[to.id] ?: 0) + 1
        }

        // Strict non-transitive, cycle-free, unambiguous 1-to-1 duplicate pairs:
        // source has no incoming edges (not a chain midpoint / cycle), target is RECORDED with no outgoing
        // edges and exactly 1 incoming suspect edge (so 3 same-amount expenses never over-deduct).
        var deducted = 0L
        for ((from, to) in verifiedEdges) {
            val fromIn = inCount[from.id] ?: 0
            val toOut = outCount[to.id] ?: 0
            val toIn = inCount[to.id] ?: 0
            if (fromIn == 0 && to.status == TxStatus.RECORDED && toOut == 0 && toIn == 1) {
                deducted += from.amountMinor
            }
        }
        return deducted
    }

    private fun isExplicitSuspectDuplicateReview(tx: Transaction): Boolean {
        val reason = tx.aiReasoning
        if (reason.isBlank()) return false
        return SUSPECT_DUPLICATE_REASON_MARKERS.any { reason.contains(it) }
    }

    private fun hasNonSelfConcreteTransferCounterparty(merchant: String, profile: UserProfile): Boolean {
        val trimmed = merchant.trim()
        if (trimmed.length < 2) return false
        if (isAcquirerOrBankGenericMerchant(trimmed)) return false
        if (trimmed in setOf("转账", "跨行转账", "汇款", "银行转账", "本人内部账户", "本人账户")) return false
        if (trimmed.contains("[本人姓名]") || trimmed.contains("[本人昵称]")) return false
        val ownNames = (listOf(profile.realName) + profile.aliases).map { it.trim() }.filter { it.isNotBlank() }
        if (ownNames.any { trimmed == it || trimmed.contains(it) }) return false
        return true
    }

    private fun extractAnyCardTail(
        paymentMethod: String,
        fallbackText: String,
        sources: List<TransactionSource>
    ): String? {
        extractOwnCardTail(paymentMethod, fallbackText)?.let { return it }
        sources.firstNotNullOfOrNull { it.cardTail?.takeIf { t -> t.length == 4 } }?.let { return it }
        return extractSelfAndCounterpartyTails(paymentMethod, fallbackText).first
    }

    private fun extractOwnCardTail(paymentMethod: String, fallbackText: String = ""): String? {
        val ownSet = profile.ownCardTails.map { it.trim() }.filter { it.length == 4 && it.all(Char::isDigit) }.toSet()
        if (ownSet.isEmpty()) return null

        // 1. Syntax-role-aware self account tail (completely independent of ownCardTails list order)
        val (selfTail, _) = extractSelfAndCounterpartyTails(paymentMethod, fallbackText)
        if (selfTail != null && selfTail in ownSet) {
            return selfTail
        }

        // 2. Fallback only when no syntactic self-tail was found: collect own tails NOT in counterparty slots
        //    and accept ONLY if uniquely matched (never picking arbitrarily by ownCardTails order).
        val combined = "$paymentMethod $fallbackText"
        val counterpartyRanges = COUNTERPARTY_TAIL_REGEX.findAll(combined).map { it.range }.toList()
        val matchedOwn = LinkedHashSet<String>()
        for (tail in ownSet) {
            val regex = Regex("""(?<!\d)${Regex.escape(tail)}(?!\d)""")
            for (m in regex.findAll(combined)) {
                val insideCounterparty = counterpartyRanges.any { m.range.first >= it.first && m.range.last <= it.last }
                if (!insideCounterparty) {
                    matchedOwn.add(tail)
                }
            }
        }
        return if (matchedOwn.size == 1) matchedOwn.first() else null
    }

    companion object {
        private const val BILL_RECONCILE_WINDOW_MS = 180_000L
        private const val CROSS_CHANNEL_DEDUP_WINDOW_MS = 300_000L
        private const val SMS_EXACT_DEDUP_WINDOW_MS = 60_000L
        private const val SAME_CHANNEL_REPOST_WINDOW_MS = 60_000L
        private const val MAX_SMS_EXACT_DEDUP_ENTRIES = 256
        private const val MAX_RECENT_SMS_SHAPE_META = 64
        private const val MAX_SMS_SHAPE_DIAG_PER_PROCESS = 32
        private const val SMS_SHAPE_DIAG_RATE_LIMIT_MS = 5_000L

        private val BANK_NAME_REGEX = Regex("""(中国建设银行|建设银行|中国工商银行|工商银行|中国农业银行|农业银行|中国银行|交通银行|招商银行|邮储银行|邮政储蓄银行|平安银行|中信银行|光大银行|民生银行|兴业银行|浦发银行|广发银行|华夏银行|北京银行|上海银行|宁波银行|江苏银行)""")
        private val BANK_BODY_TIME_CN_REGEX = Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日\s*(\d{1,2})[:：时](\d{1,2})分?""")
        private val BANK_BODY_TIME_DASH_REGEX = Regex("""(?:(\d{4})-)?(\d{2})-(\d{2})\s+(\d{2}):(\d{2})""")

        internal fun extractBankNameFromText(title: String, content: String): String? {
            return BANK_NAME_REGEX.find("$title $content")?.groupValues?.getOrNull(1)
        }

        /**
         * Extracts minute-precision bank transaction timestamp from notification/SMS body with
         * year-rollover handling in local timezone. Used ONLY for candidate matching (never fabricates strong IDs).
         */
        internal fun parseBankBodyEventMinuteMs(
            text: String,
            referenceObservedMs: Long,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault()
        ): Long? {
            val m = BANK_BODY_TIME_CN_REGEX.find(text) ?: BANK_BODY_TIME_DASH_REGEX.find(text) ?: return null
            val refZdt = java.time.Instant.ofEpochMilli(referenceObservedMs).atZone(zone)
            val explicitYear = m.groupValues[1].toIntOrNull()
            val month = m.groupValues[2].toIntOrNull() ?: return null
            val day = m.groupValues[3].toIntOrNull() ?: return null
            val hour = m.groupValues[4].toIntOrNull() ?: return null
            val minute = m.groupValues[5].toIntOrNull() ?: return null
            if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null

            val candidateYears = if (explicitYear != null) {
                listOf(explicitYear)
            } else {
                listOf(refZdt.year, refZdt.year - 1, refZdt.year + 1)
            }
            var bestMs: Long? = null
            var bestDiff = Long.MAX_VALUE
            for (y in candidateYears) {
                val ms = runCatching {
                    java.time.LocalDateTime.of(y, month, day, hour, minute)
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                }.getOrNull() ?: continue
                val diff = abs(ms - referenceObservedMs)
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestMs = ms
                }
            }
            // Reject stale/future timestamps more than 24h away from observed time
            return if (bestMs != null && bestDiff <= 86_400_000L) bestMs else null
        }

        // Consumer/e-commerce/food/ride platforms are strictly separated from financial settlement channels
        // (WeChat, Alipay, UnionPay, DCEP, Banks, SMS): they must never generate cash INCOME from promo pushes.
        val NON_FINANCIAL_CONSUMER_PACKAGES: Set<String> = setOf(
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "com.taobao.taobao",
            "com.xunmeng.pinduoduo",
            "com.jingdong.app.mall",
            "com.ss.android.ugc.aweme",
            "com.sdu.didi.psnger"
        )

        private val CONSUMER_PLATFORM_COMPLETED_ACTIONS = listOf(
            "支付成功", "已支付", "成功支付", "支付了",
            "付款成功", "已付款", "成功付款",
            "已扣款", "扣款成功", "已扣", "实际扣款", "自动续费扣款", "已自动扣款", "本次扣款", "本次已扣",
            "已消费", "消费成功",
            "退款成功", "已退款", "已退回", "原路退回", "退回原账户", "退货退款成功", "退货成功",
            "还款成功", "已还款"
        )
        private val CONSUMER_PAID_AMOUNT_REGEX = Regex(
            """(?:实付|已付|已支付|支付了|付款了|已消费|已扣款|已扣|实际扣款|本次扣款|已退款|已退回|原路退回)\s*(?:人民币|CNY|RMB|[¥￥$€£])?\s*\d""",
            RegexOption.IGNORE_CASE
        )
        private val CONSUMER_PROMO_THRESHOLD_REGEX = Regex("""(?:消费|付款|下单|购物|实付)\s*满\s*\d+(?:\.\d{1,2})?\s*元?""")

        private val DIGIT_REGEX = Regex("""\d""")
        private val CARD_TAIL_REGEX = Regex("""(?:(?:尾号|卡号)为?|\*{2,4})\s*(?:\d{8,15})?(\d{4})(?!\d)""")
        private val BANK_ACCOUNT_TAIL_REGEX = Regex("""(?:您|贵)?(?:的)?(?:储蓄|借记|信用|活期|银行)?账户(?:尾号|为)?\s*(?:\*{2,4})?(\d{4})(?!\d)""")
        private val SELF_SUBJECT_TAIL_REGEX = Regex("""(?:您|贵)(?:的)?(?:储蓄|借记|信用|活期|银行)?(?:账户|卡)?(?:尾号|卡号)?为?\s*(?:\*{2,4})?(\d{4})(?!\d)""")
        private val COUNTERPARTY_TAIL_REGEX = Regex("""(?:向|给|对方|收款方|收款人|转至|转入至|转到|汇至|汇入|来自对方)[^，。;；\n]{0,12}?(?:(?:尾号|卡号|账户)为?|\*{2,4})\s*(?:\d{8,15})?(\d{4})(?!\d)""")
        private val TRUSTED_PAYMENT_METHOD_FIELD_REGEX = Regex("""(?:付款方式|支付方式)[：:]\s*([^，。;；\n]+)""")
        private val PAREN_FOUR_DIGIT_REGEX = Regex("""[（(](?:尾号)?(\d{4})[)）]""")
        private val EXPIRY_YEAR_PAREN_REGEX = Regex("""(?:有效期|有效|到期|期限)\s*[（(]?\s*\d{4}|[（(]\s*\d{4}\s*(?:年|年有效|到期)""")
        private val BANK_SMS_HEADER_REGEX = Regex("""【[^】]{0,12}银行】""")
        private val SUSPECT_DUPLICATE_REASON_MARKERS = listOf(
            "5分钟内存在同额跨渠道记录",
            "短窗内存在同渠道同额疑似重推",
            GatekeeperReasonCode.SAME_PURCHASE_CROSS_CHANNEL.localSummary,
            "屏幕抓屏与既有账单同额待核对"
        )

        internal fun extractSelfAndCounterpartyTails(paymentMethod: String, text: String): Pair<String?, String?> {
            val counterpartyMatches = COUNTERPARTY_TAIL_REGEX.findAll(text).toList()
            val counterpartyTail = counterpartyMatches.firstOrNull()?.groupValues?.getOrNull(1)
            val counterpartyRanges = counterpartyMatches.map { it.range }

            // 1. Explicit paymentMethod card tail (e.g., "建设银行(0060)" / "招商银行(尾号0060)")
            val pmTail = extractTrustedParenthesizedCardTailFromMethod(paymentMethod)
                ?: CARD_TAIL_REGEX.find(paymentMethod)?.groupValues?.getOrNull(1)
            if (pmTail != null) {
                return pmTail to counterpartyTail
            }

            // 2. Explicit self-subject tail in text (e.g. "您账户0060向尾号9988转账" / "对方尾号9988转入您账户0060")
            SELF_SUBJECT_TAIL_REGEX.find(text)?.let { m ->
                val insideCounterparty = counterpartyRanges.any { m.range.first >= it.first && m.range.last <= it.last }
                if (!insideCounterparty) {
                    return m.groupValues[1] to counterpartyTail
                }
            }

            // 3. Bank account tail outside counterparty spans
            for (m in BANK_ACCOUNT_TAIL_REGEX.findAll(text)) {
                val insideCounterparty = counterpartyRanges.any { m.range.first >= it.first && m.range.last <= it.last }
                if (!insideCounterparty) {
                    return m.groupValues[1] to counterpartyTail
                }
            }

            // 4. General card tail outside counterparty spans
            for (m in CARD_TAIL_REGEX.findAll(text)) {
                val insideCounterparty = counterpartyRanges.any { m.range.first >= it.first && m.range.last <= it.last }
                if (!insideCounterparty) {
                    return m.groupValues[1] to counterpartyTail
                }
            }
            return null to counterpartyTail
        }

        internal fun extractTrustedParenthesizedCardTailFromMethod(paymentMethodField: String): String? {
            val trimmed = paymentMethodField.trim()
            if (trimmed.isEmpty()) return null
            // Reject mixed card + wallet/balance funding
            val hasMixedSep = trimmed.contains("+") || trimmed.contains("＋") || trimmed.contains("组合")
            val hasWalletMix = listOf("余额", "零钱", "花呗", "余额宝", "零钱通").any { trimmed.contains(it) }
            if (hasMixedSep && hasWalletMix) return null
            val hasBankContext = extractBankNameFromText("", trimmed) != null ||
                listOf("建行", "工行", "农行", "中行", "交行", "招行", "邮储", "储蓄卡", "借记卡", "信用卡").any { trimmed.contains(it) }
            if (!hasBankContext) return null
            if (EXPIRY_YEAR_PAREN_REGEX.containsMatchIn(trimmed)) return null
            val matches = PAREN_FOUR_DIGIT_REGEX.findAll(trimmed)
                .map { it.groupValues[1] }
                .distinct()
                .toList()
            return if (matches.size == 1) matches.first() else null
        }

        private fun extractCardTail(notif: RawNotification, text: String): String? {
            // 1. Trusted accessibility payment-success page parsed "付款方式/支付方式" field
            if (notif.sourceType == ScreenBillParser.SOURCE_TYPE_ACCESSIBILITY) {
                val pmField = TRUSTED_PAYMENT_METHOD_FIELD_REGEX.find(text)?.groupValues?.getOrNull(1)
                if (!pmField.isNullOrBlank()) {
                    extractTrustedParenthesizedCardTailFromMethod(pmField)?.let { return it }
                }
            }

            // 2. Syntax-role-aware self account tail (prioritizes self subject over counterparty tail)
            val hasExplicitBankContext = notif.appName.contains("银行") ||
                notif.title.contains("银行") ||
                BANK_SMS_HEADER_REGEX.containsMatchIn(text) ||
                extractBankNameFromText("", text) != null
            val (selfTail, _) = extractSelfAndCounterpartyTails("", text)
            if (selfTail != null) {
                // If matched via BANK_ACCOUNT_TAIL_REGEX without CARD_TAIL_REGEX, require bank context
                val hasCardMarker = CARD_TAIL_REGEX.containsMatchIn(text) || SELF_SUBJECT_TAIL_REGEX.containsMatchIn(text)
                if (hasCardMarker || hasExplicitBankContext) {
                    return selfTail
                }
            }
            return null
        }
        private val TRANSFER_SEMANTIC_WORDS = listOf("转入", "转出", "转账", "汇款", "跨行")
        private val BARE_WECHAT_PAY_BRAND_REGEX = Regex("""微信支付(?!凭证|成功)""")
        private val PAID_AMOUNT_ACTION_REGEX = Regex("""支付\s*(?:[¥￥$€£]|RMB|CNY|USD|EUR|GBP|HKD|JPY|人民币|\d)""", RegexOption.IGNORE_CASE)
        private val RECEIVED_AMOUNT_ACTION_REGEX = Regex("""(?:已)?收到\s*(?:转账|收款|付款|退款|红包|一笔|来自|[\d¥￥])""")
        private val ACTUAL_CHARGE_SUCCESS_REGEX = Regex("""扣款[\d.,¥￥元\s]*成功""")
        private val PAID_AMOUNT_OVERRIDE_REGEX = Regex("""实付\s*(?:人民币|CNY|RMB|[¥￥$€£])?\s*\d""", RegexOption.IGNORE_CASE)
        private val ACCOUNT_CREDIT_VOUCHER_REGEX = Regex("""(?:已入账|入账|已存入|存入)\s*(?:人民币|CNY|RMB|[¥￥$€£])?\s*\d""", RegexOption.IGNORE_CASE)
        private val RATE_QUOTE_SUFFIX_REGEX = Regex("""元(?:/(?:月|天|日|周|小时|年)|起(?=$|[\s，。,;；)）!！?？/]))""")
        private val FULL_REDUCTION_PROMO_REGEX = Regex("""满\s*\d+(?:\.\d{1,2})?\s*元?\s*减\s*\d+(?:\.\d{1,2})?\s*元?""")
        private val STACK_RED_PACKET_PROMO_REGEX = Regex("""(?:叠加|送你|送您|可领|领)\s*\d+(?:\.\d{1,2})?\s*元?\s*(?:外卖|美团|消费|抵扣|满减|无门槛|膨胀|通用)?红包""")

        private val FAILED_TX_KEYWORDS = listOf(
            "交易失败", "付款失败", "支付失败", "扣款失败", "转账失败", "还款失败", "退款失败",
            "余额不足", "交易关闭", "订单已取消", "支付已取消", "操作已撤销", "未扣款成功"
        )

        internal fun isConsumerPlatformPromoRedPacketSms(notif: RawNotification, combined: String): Boolean {
            if (notif.sourceType != "sms") return false
            if (!combined.contains("红包")) return false
            val nonPendingClauses = AmountCandidateExtractor.splitClauses(combined)
                .filterNot { AmountCandidateExtractor.isPendingOrUpcomingClause(it) }
            val headerWindow = "${notif.title} ${combined.take(28)}"
            val senderIsConsumerBrand = SMS_CONSUMER_PROMO_BRANDS.any { brand ->
                headerWindow.contains("【$brand") || headerWindow.contains("[$brand") || notif.title.contains(brand)
            }

            // Never intercept when a non-pending clause carries a genuine bank/salary credit voucher with an amount
            // (not a promo red-packet itself claiming "红包已入账/已存入"):
            // - Strong payroll/bank-transfer cues pass directly;
            // - Generic credit verbs ("已入账"/"已存入") MUST be bound to bank/account context in the same clause
            //   and must not have a promo red-packet as the credited subject or a consumer-brand SMS header.
            val hasBankCreditVoucherClause = !senderIsConsumerBrand && nonPendingClauses.any { clause ->
                if (!DIGIT_REGEX.containsMatchIn(clause)) return@any false
                if (PROMO_RED_PACKET_CREDIT_SUBJECT_REGEX.containsMatchIn(clause)) return@any false
                if (STRONG_BANK_CREDIT_SMS_CUES.any { clause.contains(it) }) return@any true
                val hasGenericCreditVerb = GENERIC_CREDIT_SMS_VERBS.any { clause.contains(it) }
                val hasBankAccountContext = CARD_TAIL_REGEX.containsMatchIn(clause) ||
                    BANK_ACCOUNT_CONTEXT_CUES.any { clause.contains(it) }
                hasGenericCreditVerb && hasBankAccountContext
            }
            if (hasBankCreditVoucherClause) return false

            if (senderIsConsumerBrand) return true

            val hasConsumerBrand = SMS_CONSUMER_PROMO_BRANDS.any { combined.contains(it) }
            val hasPromoRedPacketCue = PROMO_RED_PACKET_CREDIT_SUBJECT_REGEX.containsMatchIn(combined) ||
                listOf(
                    "领红包", "领取红包", "红包已到账", "红包到账", "红包待领", "红包已发",
                    "现金红包", "无门槛红包", "外卖红包", "立减红包", "专享红包", "购物红包",
                    "快去下单", "今日有效"
                ).any { combined.contains(it) }
            return hasConsumerBrand && hasPromoRedPacketCue && !CARD_TAIL_REGEX.containsMatchIn(combined)
        }

        private val STRONG_BANK_CREDIT_SMS_CUES = listOf(
            "代发工资", "工资入账", "实发工资", "代发薪资", "薪资入账", "发薪入账",
            "转账入账", "汇款入账", "银证转账"
        )

        private val GENERIC_CREDIT_SMS_VERBS = listOf(
            "已入账", "入账成功", "入账人民币", "存入人民币", "已存入", "入账", "存入"
        )

        private val BANK_ACCOUNT_CONTEXT_CUES = listOf(
            "储蓄卡", "借记卡", "信用卡", "银行", "账户", "活期", "尾号", "网银"
        )

        private val PROMO_RED_PACKET_CREDIT_SUBJECT_REGEX = Regex(
            """(?:专享|购物|现金|外卖|美团|淘宝|天猫|京东|拼多多|抖音|平台|无门槛|膨胀|通用|抵扣|消费|满减|立减|新人|超级)?红包\s*(?:已|成功)?(?:入账|存入|到账)"""
        )

        private val SMS_CONSUMER_PROMO_BRANDS = listOf(
            "淘宝", "天猫", "美团", "拼多多", "京东", "抖音", "饿了么", "携程", "滴滴", "唯品会", "高德"
        )

        // Unconditionally non-transactional domains (never appear in completed payment/salary vouchers)
        private val HARD_NOISE_KEYWORDS = listOf(
            "验证码", "动态密码", "校验码", "短信验证", "安全验证", "解压密码", "账单密码",
            "岗位信息", "职位信息", "推荐岗位", "新职位",
            "发来一份", "给你发来", "向你推荐", "为你推荐", "在线直聊",
            "优惠消息", "限时优惠", "下单立享", "戳>>",
            "提额", "授信额度", "最高可借", "最高可贷", "可借额度", "日利率", "年化利率", "额度已生效", "邀您开通",
            "开启免密", "开通免密", "免密额度", "以内免密",
            "本周账单", "本月账单", "账单报告", "账单总结", "年度账单", "消费报告", "收支报告", "周报", "月报",
            "取件码",
            "蚂蚁森林", "蚂蚁庄园", "芭芭农场", "浇水", "喂小鸡", "集福"
        )

        // Contextual noise / salary-ad / promo / reminder cues
        // (overridable ONLY when an explicit completed transaction voucher exists in a non-pending clause)
        private val CONTEXTUAL_NOISE_KEYWORDS = listOf(
            "招聘", "求职", "面试", "简历", "投递", "招工", "兼职", "急招", "热招",
            "薪资", "月薪", "日薪", "年薪", "底薪", "起薪", "向您发来", "发来新消息",
            "已签收", "已发货", "派送中", "快递已",
            "优惠券", "代金券", "神券", "消费券", "立减券", "立减金", "满减", "领券",
            "现金券", "满减券", "折扣券", "抵用券", "外卖券", "团购券",
            "外卖红包", "美团红包", "平台红包", "无门槛红包", "膨胀红包", "通用红包", "购物红包",
            "抵扣红包", "消费红包", "满减红包", "团购红包", "打车红包", "店铺红包", "专属红包",
            "专享红包", "现金红包", "立减红包", "红包待领", "红包已发", "淘礼金", "膨胀金",
            "新人红包", "翻倍红包", "天天领红包", "叠加红包", "红包已到账", "红包到账",
            "津贴", "补贴金", "体验金", "福利金", "淘金币", "美团币",
            "快去下单", "立即下单", "点外卖", "即将过期", "今日到期", "限时有效", "已发放至", "已放入",
            "申领指南", "补贴申领", "达标可领", "预提取", "活动规则", "待领取", "可领取", "免费领",
            "红包雨", "抽奖", "立省", "降价", "预售", "秒杀", "点击领取", "立即领取", "去使用", "助力",
            "账单已出", "本期应还", "应还金额", "最低还款", "还款提醒", "待还款", "最后还款日"
        )

        // Explicit completed-tense vouchers that distinguish a completed clause from an accompanying upcoming reminder
        private val COMPLETED_CLAUSE_VOUCHER_KEYWORDS = listOf(
            "微信支付凭证", "付款成功", "支付成功", "已支付", "成功支付", "已付款", "已付",
            "扣款成功", "已扣款", "已扣", "实际扣款", "已自动扣款", "本次扣款", "本次已扣",
            "已消费", "消费成功", "已支取", "已划扣", "已代扣",
            "已还款", "还款成功",
            "已入账", "入账成功", "已存入", "存入人民币", "到账人民币",
            "代发工资", "工资入账", "代发薪资", "薪资入账", "发薪入账",
            "收款成功", "收款到账", "已收款", "退款成功", "已退款", "已退回", "原路退回"
        )

        private val REAL_VOUCHER_OVERRIDE_KEYWORDS = listOf(
            "微信支付凭证", "付款成功", "支付成功", "已支付", "成功支付", "已付款",
            "扣款成功", "已扣款", "实际扣款", "自动续费扣款", "免密扣款", "已自动扣款", "本次扣款", "本次已扣",
            "已还款", "还款成功",
            "代发工资", "工资入账", "代发薪资", "薪资入账", "发薪入账", "到账人民币",
            "已入账", "入账成功", "已存入", "存入人民币", "转账入账", "汇款入账", "收款到账", "收款成功",
            "退款成功", "分期购机", "另收手续费"
        )

        private val ZERO_AUTH_ACTUAL_CHARGE_KEYWORDS = listOf(
            "实际扣款", "已扣款", "已扣", "本次已扣", "本次扣款", "扣款成功", "已完成扣款",
            "微信支付凭证", "付款成功", "支付成功", "已支付", "成功支付"
        )

        // Strict completed-transaction action whitelist (checked AFTER stripping brand names like "支付宝" / "微信支付";
        // bare currency tokens like "元"/"¥"/"RMB" are intentionally excluded).
        private val TRANSACTION_ACTION_KEYWORDS = listOf(
            "微信支付凭证", "支付成功", "已支付", "成功支付", "支付了",
            "付款", "收款", "扣款", "已扣", "支取", "划扣", "代扣", "实付", "已付", "消费",
            "转账", "转出", "转入", "汇款", "跨行",
            "支出", "收入", "入账", "到账", "已存入", "存入",
            "退款", "已退回", "原路退回", "退回原账户", "退货成功",
            "还款", "提现", "零钱充值", "余额充值",
            "话费充值", "水费充值", "电费充值", "燃气充值", "油卡充值", "会员充值", "游戏充值",
            "银证", "第三方存管", "资金存管", "余额宝转", "零钱通转", "基金申购", "基金赎回", "理财申购", "理财赎回",
            "自动续费", "代发工资", "工资入账", "实发工资", "代发", "分红", "股息",
            "AA返还", "AA收款", "朋友返还", "分摊返还", "报销", "垫付", "分期购机", "分期消费",
            "动账", "余额变动", "手续费"
        )

        private val ZERO_AUTH_KEYWORDS = listOf(
            "0元下单", "0.00元下单", "已开通先用后付", "已使用先用后付",
            "先享后付已授权", "确认收货后自动扣款", "0元先享", "免密签约成功"
        )

        private val INTERNAL_KEYWORDS = listOf(
            "银证转账" to listOf("银证转账", "银行转证券", "证券转银行", "第三方存管", "资金存管"),
            "信用账单还款" to listOf("信用卡还款", "花呗还款", "白条还款", "月付还款", "自动还款", "账单还款", "分期还款"),
            "钱包充值/提现" to listOf("零钱提现", "余额提现", "提现至", "提现到", "零钱充值", "余额充值", "提现"),
            "理财/基金内部划转" to listOf("余额宝转入", "余额宝转出", "零钱通转入", "零钱通转出", "朝朝宝", "理财申购", "理财赎回", "货币基金申购", "基金赎回")
        )

        private val DEEP_LINKS = mapOf(
            "com.eg.android.AlipayGphone" to ("alipays://platformapi/startapp?appId=20000003" to "打开支付宝账单"),
            "com.tencent.mm" to ("walletwatcher://launch/com.tencent.mm" to "打开微信查账单"),
            "com.unionpay" to ("upwallet://" to "打开云闪付"),
            "com.sankuai.meituan" to ("imeituan://www.meituan.com/order/list" to "打开美团订单"),
            "com.taobao.taobao" to ("taobao://m.taobao.com/awp/base/orderlist.htm" to "打开淘宝订单"),
            "com.xunmeng.pinduoduo" to ("pinduoduo://com.xunmeng.pinduoduo/orders.html" to "打开拼多多订单")
        )

        const val SOURCE_TYPE_OCR_SCREENSHOT = "ocr_screenshot"
        private const val OCR_WEAK_MATCH_WINDOW_MS = 10L * 60L * 1000L
    }

    enum class OcrCommitMode {
        CREATE_NEW,
        MERGE_INTO_EXISTING
    }

    data class OcrWeakCandidate(
        val txId: String,
        val revision: Int,
        val status: TxStatus,
        val direction: TxDirection,
        val amountMinor: Long,
        val currency: String,
        val scale: Int,
        val merchant: String,
        val occurredAtMs: Long,
        val hasStrongId: Boolean
    )

    data class OcrConflictCheck(
        val strongIdExactMatchTxId: String? = null,
        val strongIdConflictTxId: String? = null,
        val strongIdIgnoredTxId: String? = null,
        val weakCandidates: List<OcrWeakCandidate> = emptyList()
    ) {
        val weakCandidateTxIds: List<String>
            get() = weakCandidates.map { it.txId }
    }

    sealed class OcrCommitResult {
        data class CommittedNew(val transaction: Transaction) : OcrCommitResult()
        data class MergedExisting(val transaction: Transaction) : OcrCommitResult()
        data class AlreadyExists(val existingTxId: String) : OcrCommitResult()
        data class StrongIdConflict(val conflictingTxId: String) : OcrCommitResult()
        data class StrongIdIgnoredConflict(val ignoredTxId: String) : OcrCommitResult()
        object TargetNotFound : OcrCommitResult()
        object MergeTargetMismatch : OcrCommitResult()
        object DeferredRestore : OcrCommitResult()
    }

    /**
     * Read-only pre-check before showing the OCR confirmation drawer.
     * Detects exact strong-ID duplicates, strong-ID conflicts (different amount/direction/currency),
     * active IGNORED strong-ID matches, and weak same-amount/near-time candidates for explicit user merge choice.
     */
    fun inspectOcrCandidate(
        candidate: com.walletwatcher.app.ocr.OcrBillCandidate,
        nowMs: Long = nowProvider()
    ): OcrConflictCheck {
        val extId = candidate.trustedOrderExternalId
        val rcptKey = candidate.receiptDedupKey
        val allNonReverted = store.listTransactions(limit = Int.MAX_VALUE)
            .filter { it.status != TxStatus.REVERTED }

        if (!extId.isNullOrBlank()) {
            for (tx in allNonReverted) {
                val sources = store.listSourcesForTransaction(tx.id)
                if (sources.any { it.first.externalId == extId }) {
                    if (tx.status == TxStatus.IGNORED) {
                        return OcrConflictCheck(strongIdIgnoredTxId = tx.id)
                    }
                    val sameEvent = tx.direction == candidate.direction &&
                        tx.amountMinor == candidate.amountMinor &&
                        tx.currency.equals(candidate.currency, ignoreCase = true)
                    return if (sameEvent) {
                        OcrConflictCheck(strongIdExactMatchTxId = tx.id)
                    } else {
                        OcrConflictCheck(strongIdConflictTxId = tx.id)
                    }
                }
            }
        }
        if (!rcptKey.isNullOrBlank()) {
            for (tx in allNonReverted) {
                val sources = store.listSourcesForTransaction(tx.id)
                if (sources.any { it.first.shortFingerprint == rcptKey }) {
                    if (tx.status == TxStatus.IGNORED) {
                        return OcrConflictCheck(strongIdIgnoredTxId = tx.id)
                    }
                    return OcrConflictCheck(strongIdExactMatchTxId = tx.id)
                }
            }
        }

        val refTime = candidate.eventTimeMs ?: nowMs
        val weakMatches = allNonReverted.asSequence()
            .filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
            .filter { tx ->
                tx.direction == candidate.direction &&
                    tx.amountMinor == candidate.amountMinor &&
                    tx.currency.equals(candidate.currency, ignoreCase = true) &&
                    kotlin.math.abs(tx.occurredAtMs - refTime) <= OCR_WEAK_MATCH_WINDOW_MS
            }
            .mapNotNull { tx ->
                val srcs = store.listSourcesForTransaction(tx.id)
                val existingStrongIds = srcs.mapNotNull { it.first.externalId?.takeIf { id -> id.isNotBlank() } }
                if (!extId.isNullOrBlank() && existingStrongIds.any { it != extId }) {
                    return@mapNotNull null
                }
                OcrWeakCandidate(
                    txId = tx.id,
                    revision = tx.revision,
                    status = tx.status,
                    direction = tx.direction,
                    amountMinor = tx.amountMinor,
                    currency = tx.currency,
                    scale = tx.scale,
                    merchant = tx.merchant,
                    occurredAtMs = tx.occurredAtMs,
                    hasStrongId = existingStrongIds.isNotEmpty()
                )
            }
            .sortedBy { kotlin.math.abs(it.occurredAtMs - refTime) }
            .toList()

        return OcrConflictCheck(weakCandidates = weakMatches)
    }

    /**
     * Dedicated purely-local commit entry for user-confirmed manual OCR candidates.
     * - Strictly preserves lock ordering replayLock -> finalizeLock -> bufferLock.
     * - NEVER enqueues into pendingAiQueue (100% offline even if cloud AI mode is configured).
     * - Writes sourceType = "ocr_screenshot" with schema-3 compatibility and zero raw OCR text/PII.
     * - If user edits amount or direction away from OCR candidate, downgrades strong ID so inconsistent
     *   strong evidence (e.g., refund hash tied to original amount) is never persisted.
     * - Verifies active strong IDs across RECORDED, NEEDS_REVIEW, and IGNORED transactions.
     * - On MERGE, atomically re-verifies target revision, status (never IGNORED/REVERTED), direction,
     *   amount, currency, and strong-ID compatibility inside the same transaction.
     */
    fun commitOcrCandidate(
        candidate: com.walletwatcher.app.ocr.OcrBillCandidate,
        editedMerchant: String,
        editedCategory: String,
        editedAmountMinor: Long,
        editedDirection: TxDirection,
        editedSummary: String,
        mode: OcrCommitMode = OcrCommitMode.CREATE_NEW,
        mergeTargetTxId: String? = null,
        expectedMergeTargetRevision: Int? = null,
        nowMs: Long = nowProvider()
    ): OcrCommitResult {
        require(editedAmountMinor > 0L) { "OCR commit amount must be positive" }
        val result: OcrCommitResult = synchronized(replayLock) {
            synchronized(finalizeLock) {
                val isRestoring = synchronized(bufferLock) { restoring }
                if (isRestoring) return@synchronized OcrCommitResult.DeferredRestore

                val profile = store.loadProfile()
                val safeMerchant = PrivacySanitizer.sanitize(editedMerchant.ifBlank { candidate.merchant }, profile)
                    .first.trim().ifBlank { "待确认商户" }.take(40)
                val safeSummary = PrivacySanitizer.sanitize(editedSummary.ifBlank { "$safeMerchant 截图记账" }, profile)
                    .first.trim().ifBlank { "$safeMerchant 截图记账" }.take(64)
                val finalCategory = editedCategory.ifBlank {
                    AiClient.inferCategory("$safeSummary $safeMerchant", safeMerchant, editedDirection)
                }
                val strongEvidenceModified = editedDirection != candidate.direction ||
                    editedAmountMinor != candidate.amountMinor
                val rawExtId = candidate.trustedOrderExternalId
                val rawRcptKey = candidate.receiptDedupKey
                val persistedExtId = if (strongEvidenceModified) null else rawExtId
                val persistedRcptKey = if (strongEvidenceModified) null else rawRcptKey
                val occurredAt = candidate.eventTimeMs ?: nowMs

                store.runInTransaction {
                    // Atomic strong-ID & receipt-key verification across RECORDED, NEEDS_REVIEW, and IGNORED
                    // Always check the original strong ID first so editing amount/direction cannot bypass an
                    // existing strong-ID conflict in the ledger.
                    val nonRevertedTxs = store.listTransactions(limit = Int.MAX_VALUE)
                        .filter { it.status != TxStatus.REVERTED }
                    if (!rawExtId.isNullOrBlank()) {
                        for (tx in nonRevertedTxs) {
                            val srcs = store.listSourcesForTransaction(tx.id)
                            if (srcs.any { it.first.externalId == rawExtId }) {
                                if (tx.status == TxStatus.IGNORED) {
                                    return@runInTransaction OcrCommitResult.StrongIdIgnoredConflict(tx.id)
                                }
                                val same = tx.direction == editedDirection &&
                                    tx.amountMinor == editedAmountMinor &&
                                    tx.currency.equals(candidate.currency, ignoreCase = true)
                                return@runInTransaction if (same) {
                                    OcrCommitResult.AlreadyExists(tx.id)
                                } else {
                                    OcrCommitResult.StrongIdConflict(tx.id)
                                }
                            }
                        }
                    }
                    if (!rawRcptKey.isNullOrBlank()) {
                        for (tx in nonRevertedTxs) {
                            val srcs = store.listSourcesForTransaction(tx.id)
                            if (srcs.any { it.first.shortFingerprint == rawRcptKey }) {
                                if (tx.status == TxStatus.IGNORED) {
                                    return@runInTransaction OcrCommitResult.StrongIdIgnoredConflict(tx.id)
                                }
                                val same = tx.direction == editedDirection &&
                                    tx.amountMinor == editedAmountMinor &&
                                    tx.currency.equals(candidate.currency, ignoreCase = true)
                                return@runInTransaction if (same) {
                                    OcrCommitResult.AlreadyExists(tx.id)
                                } else {
                                    OcrCommitResult.StrongIdConflict(tx.id)
                                }
                            }
                        }
                    }

                    val amountCand = AmountCandidate(
                        candidateId = "ocr_amt_0",
                        amountMinor = editedAmountMinor,
                        currency = candidate.currency,
                        scale = candidate.scale,
                        role = AmountRole.PAID
                    )
                    val ocrSource = TransactionSource(
                        sourceType = SOURCE_TYPE_OCR_SCREENSHOT,
                        appPackage = candidate.appPackage,
                        appName = candidate.appName,
                        externalId = persistedExtId,
                        observedAtMs = nowMs,
                        sourceEventTimeMs = candidate.eventTimeMs,
                        amountCandidates = listOf(amountCand),
                        matcherVersion = "v4-ocr-local-1",
                        shortFingerprint = persistedRcptKey.orEmpty(),
                        merchantHint = safeMerchant,
                        channelLabel = candidate.appName
                    )

                    if (mode == OcrCommitMode.MERGE_INTO_EXISTING) {
                        val targetId = mergeTargetTxId ?: return@runInTransaction OcrCommitResult.TargetNotFound
                        val existing = store.getTransaction(targetId)
                            ?: return@runInTransaction OcrCommitResult.TargetNotFound
                        if (existing.status != TxStatus.RECORDED && existing.status != TxStatus.NEEDS_REVIEW) {
                            return@runInTransaction OcrCommitResult.MergeTargetMismatch
                        }
                        if (expectedMergeTargetRevision == null || existing.revision != expectedMergeTargetRevision) {
                            return@runInTransaction OcrCommitResult.MergeTargetMismatch
                        }
                        if (existing.direction != editedDirection ||
                            existing.amountMinor != editedAmountMinor ||
                            !existing.currency.equals(candidate.currency, ignoreCase = true)
                        ) {
                            return@runInTransaction OcrCommitResult.MergeTargetMismatch
                        }
                        val existingPairs = store.listSourcesForTransaction(existing.id)
                        // Check ORIGINAL OCR strong ID (rawExtId) separately from persistedExtId so editing
                        // amount/direction can NEVER bypass a conflict against a target owning a different strong ID.
                        val conflictCheckExtId = rawExtId ?: persistedExtId
                        if (!conflictCheckExtId.isNullOrBlank() &&
                            existingPairs.any { !it.first.externalId.isNullOrBlank() && it.first.externalId != conflictCheckExtId }
                        ) {
                            return@runInTransaction OcrCommitResult.StrongIdConflict(existing.id)
                        }
                        val existingLinks = existingPairs.map { it.second }
                        val newTx = existing.copy(
                            merchant = if (existing.merchant == "未知商户" || existing.merchant == "待确认商户") safeMerchant else existing.merchant,
                            category = finalCategory,
                            itemSummary = if (existing.itemSummary.startsWith("未知商户")) safeSummary else existing.itemSummary,
                            sourceChannels = (existing.sourceChannels + "${candidate.appName}截图").distinct(),
                            mergedNotifications = existing.mergedNotifications + 1,
                            status = TxStatus.RECORDED,
                            updatedAtMs = nowMs,
                            revision = existing.revision + 1,
                            aiReasoning = existing.aiReasoning + " [已手动合并离线OCR截图]"
                        )
                        val link = TransactionSourceLink(
                            transactionId = newTx.id,
                            sourceId = ocrSource.id,
                            linkRole = SourceLinkRole.CORROBORATING_CHANNEL,
                            candidateId = amountCand.candidateId
                        )
                        val change = TransactionChange(
                            opType = ChangeOpType.MERGE,
                            affectedTxIds = listOf(existing.id),
                            beforeRevisions = mapOf(existing.id to existing.revision),
                            afterRevisions = mapOf(existing.id to newTx.revision),
                            inversePayloadJson = JSONObject().apply {
                                put("transactions", JSONArray().put(BackupCodec.txToJson(existing)))
                                put("restoreLinksTxIds", JSONArray().put(existing.id))
                                put("restoreLinks", JSONArray().apply {
                                    for (l in existingLinks) {
                                        put(JSONObject().apply {
                                            put("transactionId", l.transactionId)
                                            put("sourceId", l.sourceId)
                                            put("linkRole", l.linkRole.name)
                                            put("candidateId", l.candidateId ?: JSONObject.NULL)
                                        })
                                    }
                                })
                            }.toString(),
                            createdAtMs = nowMs
                        )
                        store.saveTransactionBundle(
                            transactions = listOf(newTx),
                            sources = listOf(ocrSource),
                            links = listOf(link),
                            change = change
                        )
                        store.addLog("OCR_MERGE", "已手动合并离线OCR截图至既有账单")
                        return@runInTransaction OcrCommitResult.MergedExisting(newTx)
                    }

                    // Create new transaction locally (zero raw OCR text in sanitizedText or logs)
                    val txId = UUID.randomUUID().toString()
                    val structuredEvidence = "[离线OCR截图] 渠道=${candidate.appName} 方向=${editedDirection.name} 金额=${MoneyMath.formatUnsignedMinor(editedAmountMinor, candidate.currency, candidate.scale)} 商户=$safeMerchant"
                    val deepLinkPair = DEEP_LINKS[candidate.appPackage]
                    val reasoning = if (strongEvidenceModified &&
                        (!candidate.trustedOrderExternalId.isNullOrBlank() || !candidate.receiptDedupKey.isNullOrBlank())
                    ) {
                        "离线OCR截图识别并经用户修改金额/方向后确认入账（已降级原强单号，纯本地零联网）"
                    } else {
                        "离线OCR截图识别并经用户确认入账（纯本地零联网）"
                    }
                    val newTx = Transaction(
                        id = txId,
                        occurredAtMs = occurredAt,
                        observedAtMs = nowMs,
                        updatedAtMs = nowMs,
                        revision = 1,
                        direction = editedDirection,
                        amountMinor = editedAmountMinor,
                        currency = candidate.currency,
                        scale = candidate.scale,
                        merchant = safeMerchant,
                        itemSummary = safeSummary,
                        category = finalCategory,
                        paymentMethod = candidate.paymentMethod.ifBlank { candidate.appName },
                        sourceChannels = listOf("${candidate.appName}截图"),
                        mergedNotifications = 1,
                        status = TxStatus.RECORDED,
                        deepLink = deepLinkPair?.first.orEmpty(),
                        deepLinkLabel = deepLinkPair?.second.orEmpty(),
                        sanitizedText = structuredEvidence,
                        aiModeUsed = AiConfig.MODE_LOCAL,
                        aiReasoning = reasoning
                    )
                    val link = TransactionSourceLink(
                        transactionId = newTx.id,
                        sourceId = ocrSource.id,
                        linkRole = SourceLinkRole.PRIMARY_PAYMENT,
                        candidateId = amountCand.candidateId
                    )
                    val change = TransactionChange(
                        opType = ChangeOpType.CREATE,
                        affectedTxIds = listOf(newTx.id),
                        beforeRevisions = emptyMap(),
                        afterRevisions = mapOf(newTx.id to newTx.revision),
                        inversePayloadJson = JSONObject().apply {
                            put("removeTxIds", JSONArray().put(newTx.id))
                        }.toString(),
                        createdAtMs = nowMs
                    )
                    store.saveTransactionBundle(
                        transactions = listOf(newTx),
                        sources = listOf(ocrSource),
                        links = listOf(link),
                        change = change
                    )
                    store.addLog("OCR_COMMIT", "离线OCR截图确认入账成功")
                    OcrCommitResult.CommittedNew(newTx)
                }
            }
        }
        if (result is OcrCommitResult.CommittedNew || result is OcrCommitResult.MergedExisting) {
            notifyChanged()
        }
        return result
    }
}

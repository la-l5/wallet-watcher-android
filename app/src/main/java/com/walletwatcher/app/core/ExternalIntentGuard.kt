package com.walletwatcher.app.core

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.walletwatcher.app.ocr.OcrBudgetConfig
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

enum class ExternalPayloadKind {
    IMAGE,
    BILL_ARCHIVE_OR_TABLE,
    UNSUPPORTED
}

data class ExternalIntakeBatch(
    val kind: ExternalPayloadKind,
    val uris: List<Uri>,
    val truncatedCount: Int,
    val rejectedCount: Int
)

/**
 * Unified security boundary for external ACTION_VIEW / ACTION_SEND / ACTION_SEND_MULTIPLE intents.
 * - Merges data, EXTRA_STREAM, and ClipData, deduplicates URIs, and enforces hard count caps.
 * - Accepts ONLY external `content://` URIs; rejects own FileProvider authority and `file://` / `http(s)://`.
 * - Sniffs real file magic bytes and enforces bounded streaming read (never trusts MIME/extension/size).
 */
object ExternalIntentGuard {

    const val MAX_BILL_FILE_BYTES: Long = 24L * 1024L * 1024L
    const val DEFAULT_STREAM_READ_TIMEOUT_MS: Long = 8_000L

    private val streamWatchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ww-uri-watchdog").apply { isDaemon = true }
    }

    private val providerIoExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        0,
        4,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue()
    ) { r ->
        Thread(r, "ww-uri-opener").apply { isDaemon = true }
    }

    fun extractSafeBatch(
        intent: Intent?,
        ownPackageName: String,
        maxImages: Int = OcrBudgetConfig.MAX_BATCH_IMAGES
    ): ExternalIntakeBatch? {
        if (intent == null) return null
        val action = intent.action ?: return null
        if (action != Intent.ACTION_VIEW &&
            action != Intent.ACTION_SEND &&
            action != Intent.ACTION_SEND_MULTIPLE
        ) {
            return null
        }

        val rawUris = LinkedHashSet<Uri>()
        intent.data?.let { rawUris.add(it) }
        // ACTION_SEND carries EXTRA_STREAM; ACTION_VIEW additionally checks EXTRA_STREAM as a fallback
        // for targeted deliveries where callers attach the URI in EXTRA_STREAM alongside/instead of data.
        if (action == Intent.ACTION_SEND || action == Intent.ACTION_VIEW) {
            getParcelableExtraCompat(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { rawUris.add(it) }
        } else if (action == Intent.ACTION_SEND_MULTIPLE) {
            getParcelableArrayListExtraCompat(intent, Intent.EXTRA_STREAM, Uri::class.java)?.forEach {
                rawUris.add(it)
            }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { rawUris.add(it) }
            }
        }
        if (rawUris.isEmpty()) return null

        val ownAuthority = "$ownPackageName.fileprovider"
        val validUris = ArrayList<Uri>(rawUris.size)
        var rejected = 0
        for (uri in rawUris) {
            if (isSafeExternalContentUri(uri, ownAuthority)) {
                validUris.add(uri)
            } else {
                rejected++
            }
        }
        if (validUris.isEmpty()) {
            return ExternalIntakeBatch(
                kind = ExternalPayloadKind.UNSUPPORTED,
                uris = emptyList(),
                truncatedCount = 0,
                rejectedCount = rejected
            )
        }

        val mime = intent.type.orEmpty().lowercase()
        val isImageHint = mime.startsWith("image/")
        val kind = when {
            isImageHint -> ExternalPayloadKind.IMAGE
            action == Intent.ACTION_SEND_MULTIPLE -> ExternalPayloadKind.IMAGE
            else -> ExternalPayloadKind.BILL_ARCHIVE_OR_TABLE
        }

        val cap = if (kind == ExternalPayloadKind.IMAGE) maxImages else 1
        val truncated = (validUris.size - cap).coerceAtLeast(0)
        return ExternalIntakeBatch(
            kind = kind,
            uris = validUris.take(cap),
            truncatedCount = truncated,
            rejectedCount = rejected
        )
    }

    fun isSafeExternalContentUri(uri: Uri, ownFileProviderAuthority: String): Boolean {
        return isSafeExternalContentAuthority(
            scheme = uri.scheme,
            authority = uri.authority,
            host = uri.host,
            ownFileProviderAuthority = ownFileProviderAuthority
        )
    }

    /**
     * Pure-JVM verifiable authority guard for external `content://` URIs:
     * - Strictly requires `content` scheme and non-blank authority/host.
     * - Explicitly rejects any authority carrying user-info (`userId@authority`, Android multi-user syntax)
     *   so `content://0@own.fileprovider/...` can never bypass own-provider blocking.
     * - Normalizes and compares both authority and host case-insensitively against ownFileProviderAuthority.
     */
    internal fun isSafeExternalContentAuthority(
        scheme: String?,
        authority: String?,
        host: String?,
        ownFileProviderAuthority: String
    ): Boolean {
        if (!"content".equals(scheme?.trim(), ignoreCase = true)) return false
        val rawAuthority = authority?.trim().orEmpty()
        if (rawAuthority.isBlank()) return false
        if (rawAuthority.contains('@')) return false
        val normalizedOwn = ownFileProviderAuthority.trim()
        if (normalizedOwn.isNotBlank() && rawAuthority.equals(normalizedOwn, ignoreCase = true)) return false
        val normalizedHost = host?.trim()?.substringAfterLast('@').orEmpty()
        if (normalizedHost.isNotBlank() && normalizedOwn.isNotBlank() &&
            normalizedHost.equals(normalizedOwn, ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    /**
     * Runs an external ContentProvider metadata query off-thread under a strict wall-clock deadline
     * so a stalled provider can never hang intake or pin single-batch occupancy flags.
     */
    fun <T> queryProviderWithTimeout(
        timeoutMs: Long = 2_000L,
        fallback: T,
        block: () -> T
    ): T {
        val future = try {
            providerIoExecutor.submit<T> { block() }
        } catch (_: Exception) {
            return fallback
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            future.cancel(true)
            fallback
        }
    }

    /**
     * Reads external content URI with strict byte cap, hard total deadline covering BOTH
     * openInputStream() and stream reading, and cooperative cancellation.
     * Never trusts OpenableColumns.SIZE and closes hanging streams on timeout or cancellation.
     */
    fun readBoundedExternalBytes(
        resolver: ContentResolver,
        uri: Uri,
        maxBytes: Long = MAX_BILL_FILE_BYTES,
        timeoutMs: Long = DEFAULT_STREAM_READ_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false }
    ): ByteArray {
        return readBoundedFromOpener(
            opener = { resolver.openInputStream(uri) },
            maxBytes = maxBytes,
            timeoutMs = timeoutMs,
            isCancelled = isCancelled
        )
    }

    /**
     * Atomic single-owner handoff between the opener worker thread and the caller.
     * Guarantees every opened InputStream is closed EXACTLY ONCE across all interleavings
     * of publish(), claim(), and abandon() (including timeout/cancel racing with Future publication).
     */
    internal class StreamHandoff {
        private val lock = Any()
        private var state: Int = 0 // 0=PENDING, 1=PUBLISHED, 2=CLAIMED, 3=ABANDONED
        private var publishedStream: InputStream? = null

        fun publish(stream: InputStream): Boolean {
            val closeNow = synchronized(lock) {
                if (state == 0) {
                    state = 1
                    publishedStream = stream
                    false
                } else {
                    true
                }
            }
            if (closeNow) {
                runCatching { stream.close() }
                return false
            }
            return true
        }

        fun claim(): InputStream? = synchronized(lock) {
            if (state == 1) {
                state = 2
                val s = publishedStream
                publishedStream = null
                s
            } else {
                null
            }
        }

        fun abandon() {
            val toClose = synchronized(lock) {
                when (state) {
                    0 -> {
                        state = 3
                        null
                    }
                    1 -> {
                        state = 3
                        val s = publishedStream
                        publishedStream = null
                        s
                    }
                    else -> null
                }
            }
            if (toClose != null) {
                runCatching { toClose.close() }
            }
        }
    }

    /**
     * Pure-JVM bounded opener + stream reader with a single shared deadline across BOTH
     * opening the stream and reading it to completion, backed by atomic StreamHandoff ownership.
     */
    internal fun readBoundedFromOpener(
        opener: () -> InputStream?,
        maxBytes: Long = MAX_BILL_FILE_BYTES,
        timeoutMs: Long = DEFAULT_STREAM_READ_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false },
        onBeforePublishForTest: (() -> Unit)? = null
    ): ByteArray {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("External stream open cancelled")
        }
        val deadlineNs = if (timeoutMs > 0L) System.nanoTime() + timeoutMs * 1_000_000L else Long.MAX_VALUE
        val handoff = StreamHandoff()
        val openFuture = try {
            providerIoExecutor.submit<Boolean> {
                val s = opener() ?: return@submit false
                onBeforePublishForTest?.invoke()
                handoff.publish(s)
            }
        } catch (e: Exception) {
            throw BillImportException("外部文件读取繁忙，请稍后重试", e)
        }

        val stream = try {
            while (true) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    handoff.abandon()
                    openFuture.cancel(true)
                    throw CancellationException("External stream open cancelled")
                }
                val remMs = if (timeoutMs > 0L) ((deadlineNs - System.nanoTime()) / 1_000_000L) else 100L
                if (timeoutMs > 0L && remMs <= 0L) {
                    handoff.abandon()
                    openFuture.cancel(true)
                    throw BillImportException("打开外部文件超时，请重试")
                }
                val waitMs = if (timeoutMs > 0L) minOf(remMs, 50L).coerceAtLeast(1L) else 50L
                try {
                    val published = openFuture.get(waitMs, TimeUnit.MILLISECONDS)
                    if (!published) {
                        handoff.abandon()
                        throw BillImportException("无法读取外部文件流，请确认已授予临时读取权限")
                    }
                    break
                } catch (_: TimeoutException) {
                    // Continue polling until deadline or cancellation
                } catch (e: java.util.concurrent.ExecutionException) {
                    handoff.abandon()
                    val cause = e.cause
                    if (cause is SecurityException) throw cause
                    if (cause is BillImportException) throw cause
                    if (cause is CancellationException) throw cause
                    throw BillImportException("无法打开外部文件流，请确认已授予临时读取权限", cause)
                } catch (ie: InterruptedException) {
                    handoff.abandon()
                    openFuture.cancel(true)
                    Thread.currentThread().interrupt()
                    throw CancellationException("External stream open interrupted")
                }
            }
            handoff.claim() ?: throw BillImportException("无法读取外部文件流，请确认已授予临时读取权限")
        } catch (t: Throwable) {
            handoff.abandon()
            openFuture.cancel(true)
            throw t
        }

        val remainingReadMs = if (timeoutMs > 0L) {
            val rem = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (rem <= 0L) {
                runCatching { stream.close() }
                throw BillImportException("读取外部文件超时，请重试")
            }
            rem
        } else {
            0L
        }
        return readBoundedStream(
            input = stream,
            maxBytes = maxBytes,
            timeoutMs = remainingReadMs,
            isCancelled = isCancelled
        )
    }

    /**
     * Pure-JVM stream reader with strict byte budget, hard deadline watchdog that closes a stalled
     * InputStream to unblock slow providers, and cooperative cancellation.
     * Re-verifies timeout & cancellation after EOF so a watchdog-closed stream that returns -1
     * NEVER leaks truncated partial bytes as a valid payload.
     */
    internal fun readBoundedStream(
        input: InputStream,
        maxBytes: Long = MAX_BILL_FILE_BYTES,
        timeoutMs: Long = DEFAULT_STREAM_READ_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false }
    ): ByteArray {
        val timedOut = AtomicBoolean(false)
        val cancelledByWatchdog = AtomicBoolean(false)
        val watchdogFuture = if (timeoutMs > 0L) {
            streamWatchdog.schedule({
                timedOut.set(true)
                runCatching { input.close() }
            }, timeoutMs, TimeUnit.MILLISECONDS)
        } else {
            null
        }
        val cancelPollFuture = streamWatchdog.scheduleWithFixedDelay({
            if (isCancelled()) {
                cancelledByWatchdog.set(true)
                runCatching { input.close() }
            }
        }, 50L, 50L, TimeUnit.MILLISECONDS)

        return try {
            input.use { stream ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                val deadlineNs = if (timeoutMs > 0L) System.nanoTime() + timeoutMs * 1_000_000L else Long.MAX_VALUE
                while (true) {
                    if (isCancelled() || cancelledByWatchdog.get() || Thread.currentThread().isInterrupted) {
                        throw CancellationException("External stream read cancelled")
                    }
                    if (timedOut.get() || System.nanoTime() > deadlineNs) {
                        throw BillImportException("读取外部文件超时，请重试")
                    }
                    val n = try {
                        stream.read(buf)
                    } catch (io: IOException) {
                        if (cancelledByWatchdog.get() || isCancelled()) {
                            throw CancellationException("External stream read cancelled")
                        }
                        if (timedOut.get() || System.nanoTime() > deadlineNs) {
                            throw BillImportException("读取外部文件超时，请重试")
                        }
                        throw io
                    }
                    if (n <= 0) break
                    total += n.toLong()
                    if (total > maxBytes) {
                        throw BillImportException("文件超过安全大小上限（${maxBytes / (1024 * 1024)} MB）")
                    }
                    out.write(buf, 0, n)
                }
                // Re-verify timeout and cancellation after EOF (-1) so watchdog-closed streams
                // returning -1 NEVER hand back truncated partial bytes as a complete file.
                if (isCancelled() || cancelledByWatchdog.get() || Thread.currentThread().isInterrupted) {
                    throw CancellationException("External stream read cancelled")
                }
                if (timedOut.get() || System.nanoTime() > deadlineNs) {
                    throw BillImportException("读取外部文件超时，请重试")
                }
                if (total == 0L) throw BillImportException("外部文件内容为空")
                out.toByteArray()
            }
        } finally {
            watchdogFuture?.cancel(false)
            cancelPollFuture.cancel(false)
        }
    }

    fun detectBillFormatLabel(bytes: ByteArray): String {
        return if (bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        ) {
            "ZIP / XLSX 官方账单"
        } else {
            "CSV 官方账单"
        }
    }

    /**
     * Sniffs actual file content magic bytes to classify image vs bill (.zip/.xlsx/.csv)
     * regardless of spoofed MIME type or file extension.
     */
    fun sniffPayloadKind(bytes: ByteArray): ExternalPayloadKind {
        if (bytes.isEmpty()) return ExternalPayloadKind.UNSUPPORTED
        if (com.walletwatcher.app.ocr.OcrBitmapLoader.hasSupportedStaticImageMagic(bytes)) {
            return ExternalPayloadKind.IMAGE
        }
        // ZIP / XLSX magic: PK\x03\x04
        if (bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        ) {
            return ExternalPayloadKind.BILL_ARCHIVE_OR_TABLE
        }
        // Reject obvious binary executables/PDF/GIF/MP4
        if (bytes.size >= 4 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte()
        ) {
            return ExternalPayloadKind.UNSUPPORTED
        }
        // Check if leading sample looks like plain-text CSV (UTF-8 or GB18030 without NUL bytes)
        val probeLen = minOf(bytes.size, 4096)
        var nulCount = 0
        var commaOrNewline = 0
        for (i in 0 until probeLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) nulCount++
            if (b == ','.code || b == '\n'.code || b == '\r'.code) commaOrNewline++
        }
        return if (nulCount == 0 && commaOrNewline >= 2) {
            ExternalPayloadKind.BILL_ARCHIVE_OR_TABLE
        } else {
            ExternalPayloadKind.UNSUPPORTED
        }
    }

    @Suppress("DEPRECATION")
    private fun <T : android.os.Parcelable> getParcelableExtraCompat(intent: Intent, name: String, clazz: Class<T>): T? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(name, clazz)
        } else {
            intent.getParcelableExtra(name)
        }
    }

    @Suppress("DEPRECATION")
    private fun <T : android.os.Parcelable> getParcelableArrayListExtraCompat(intent: Intent, name: String, clazz: Class<T>): ArrayList<T>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(name, clazz)
        } else {
            intent.getParcelableArrayListExtra(name)
        }
    }
}

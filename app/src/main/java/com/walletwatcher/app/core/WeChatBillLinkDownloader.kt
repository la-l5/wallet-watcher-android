package com.walletwatcher.app.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/**
 * Validated, canonicalized WeChat official bill download link.
 * - Constructed exclusively via [WeChatBillLinkDownloader.parseAndValidateSharedText] or [WeChatBillLinkDownloader.validateBillLink].
 * - [toString] is intentionally redacted so tokens can never leak into logs or exception messages.
 */
class ValidatedWeChatBillLink internal constructor(
    internal val canonicalUrl: String
) {
    override fun toString(): String = "ValidatedWeChatBillLink(https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile)"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ValidatedWeChatBillLink) return false
        return canonicalUrl == other.canonicalUrl
    }

    override fun hashCode(): Int = canonicalUrl.hashCode()
}

enum class WeChatLinkRejectReason(val diagCode: String) {
    EMPTY("URL_EMPTY"),
    TOO_LONG("URL_TOO_LONG"),
    HAS_WHITESPACE_OR_CTRL("URL_WHITESPACE"),
    MALFORMED_URI("URL_MALFORMED"),
    BAD_SCHEME("URL_BAD_SCHEME"),
    HAS_USERINFO("URL_USERINFO"),
    HAS_PORT("URL_EXPLICIT_PORT"),
    BAD_HOST("URL_BAD_HOST"),
    HAS_FRAGMENT("URL_FRAGMENT"),
    BAD_PATH("URL_BAD_PATH"),
    NO_QUERY("URL_NO_QUERY"),
    MULTI_QUERY_PARAM("URL_MULTI_PARAM"),
    BAD_QUERY_KEY("URL_BAD_QUERY_KEY"),
    BAD_TOKEN_LENGTH("URL_TOKEN_LEN"),
    BAD_TOKEN_CHAR("URL_TOKEN_CHAR")
}

sealed class WeChatLinkParseResult {
    data class Valid(val link: ValidatedWeChatBillLink) : WeChatLinkParseResult()
    data class Rejected(val reason: WeChatLinkRejectReason) : WeChatLinkParseResult()
}

enum class WeChatLinkErrorCode(val diagCode: String, val userMessage: String) {
    INVALID_URL(
        "INVALID_URL",
        "该链接不是有效的微信官方账单下载链接，已拦截。"
    ),
    REDIRECT_BLOCKED(
        "REDIRECT_BLOCKED",
        "微信服务端要求在微信内触发下载，已停止直连。请返回微信重新点击账单，并在首次弹出时直接选择浏览器下载 .xlsx；下载完成后点击该文件选「钱包监测」打开，或点下方「从文件导入」。"
    ),
    HTTP_ERROR(
        "HTTP_ERROR",
        "微信账单链接可能已过期或需在微信内打开。请返回微信重新点击账单，并在首次弹出时直接选择浏览器下载 .xlsx；下载完成后点击该文件选「钱包监测」打开，或点下方「从文件导入」。"
    ),
    HTML_OR_JSON_REJECTED(
        "HTML_OR_JSON_REJECTED",
        "微信返回的是网页提示而非账单文件（此链接通常仅支持在微信内首次触发浏览器下载）。请返回微信重新点击账单，并在首次弹出时直接选择浏览器下载 .xlsx；下载完成后点击该文件选「钱包监测」打开，或点下方「从文件导入」。"
    ),
    ENCRYPTED_ARCHIVE(
        "ENCRYPTED_ARCHIVE",
        "下载到的是加密压缩包，直连模式不支持自动解密。请用浏览器下载保存后，在主界面点「导入账单」并输入微信提供的解压密码。"
    ),
    SIZE_EXCEEDED(
        "SIZE_EXCEEDED",
        "下载文件超过安全上限（16 MB），已中止读取。"
    ),
    TIMEOUT(
        "TIMEOUT",
        "直连下载超时，请稍后重试或改用浏览器下载后点「导入账单」。"
    ),
    CANCELLED(
        "CANCELLED",
        "已取消下载。"
    ),
    NETWORK_ERROR(
        "NETWORK_ERROR",
        "直连下载失败（网络不可用或连接中断），请改用浏览器下载后点「导入账单」。"
    ),
    PARSE_FAILED(
        "PARSE_FAILED",
        "下载到的内容不是有效的微信官方账单文件，请改用浏览器下载 .xlsx 后点「导入账单」。"
    )
}

sealed class WeChatLinkDownloadResult {
    data class Success(val document: ParsedBillDocument) : WeChatLinkDownloadResult()
    data class Failure(
        val errorCode: WeChatLinkErrorCode,
        val httpStatus: Int? = null
    ) : WeChatLinkDownloadResult()
}

internal interface WeChatBillHttpResponse : Closeable {
    val statusCode: Int
    val contentLength: Long
    val bodyStream: InputStream
}

internal interface WeChatBillHttpCall : Closeable {
    fun execute(): WeChatBillHttpResponse
    fun abort()
}

internal fun interface WeChatBillHttpTransport {
    fun newCall(
        canonicalUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): WeChatBillHttpCall
}

/**
 * Strictly opt-in, manual-only downloader for WeChat official bill links shared via ACTION_SEND + text/plain.
 * - Zero network requests ever occur before explicit user confirmation.
 * - Reconstructs the request URL strictly from constants and validated query key/token:
 *   `https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?<validatedKey>=<validatedToken>`
 * - Disables all automatic redirects, uses standard platform TLS verification, sends zero cookies/credentials,
 *   enforces hard 16 MiB bounded streaming read and wall-clock deadline with active connection abort,
 *   uses API-26-safe empty streams for non-200 responses, and verifies WeChat official bill headers.
 * - Never exposes raw URL, query token, Location header, or response body in logs or diagnostics.
 */
object WeChatBillLinkDownloader {

    private const val ALLOWED_SCHEME = "https"
    private const val ALLOWED_HOST = "tenpay.wechatpay.cn"
    private const val ALLOWED_PATH = "/userroll/userbilldownload/downloadfile"
    private val ALLOWED_QUERY_KEY_REGEX = Regex("^encrypted[A-Za-z0-9_]{0,22}$")
    private const val MAX_TOKEN_LENGTH = 512

    const val MAX_DOWNLOAD_BYTES: Long = 16L * 1024L * 1024L
    const val CONNECT_TIMEOUT_MS: Int = 5_000
    const val READ_TIMEOUT_MS: Int = 10_000
    const val TOTAL_TIMEOUT_MS: Long = 30_000L

    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ww-wechat-bill-watchdog").apply { isDaemon = true }
    }

    fun parseAndValidateSharedText(rawText: String?): ValidatedWeChatBillLink? {
        return (parseAndValidateSharedTextResult(rawText) as? WeChatLinkParseResult.Valid)?.link
    }

    fun parseAndValidateSharedTextResult(rawText: String?): WeChatLinkParseResult {
        if (rawText.isNullOrBlank()) return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.EMPTY)
        val trimmed = rawText.trim()
        if (trimmed.length > 1024) return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.TOO_LONG)
        for (ch in trimmed) {
            if (ch.code <= 0x20 || ch.code == 0x7F) {
                return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_WHITESPACE_OR_CTRL)
            }
        }
        return validateBillLinkResult(trimmed)
    }

    fun looksLikeWebUrlText(rawText: String?): Boolean {
        val trimmed = rawText?.trim().orEmpty()
        return trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
    }

    fun validateBillLink(rawUrl: String?): ValidatedWeChatBillLink? {
        return (validateBillLinkResult(rawUrl) as? WeChatLinkParseResult.Valid)?.link
    }

    fun validateBillLinkResult(rawUrl: String?): WeChatLinkParseResult {
        if (rawUrl.isNullOrBlank()) return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.EMPTY)
        val s = rawUrl.trim()
        if (s.length > 1024) return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.TOO_LONG)
        for (ch in s) {
            if (ch == '#') return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_FRAGMENT)
            if (ch.code <= 0x20 || ch.code >= 0x7F || ch == '\\') {
                return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_WHITESPACE_OR_CTRL)
            }
        }
        val uri = try {
            URI(s)
        } catch (_: Exception) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.MALFORMED_URI)
        }
        if (!ALLOWED_SCHEME.equals(uri.scheme, ignoreCase = true)) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_SCHEME)
        }
        if (uri.rawUserInfo != null) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_USERINFO)
        }
        if (uri.port != -1) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_PORT)
        }
        if (uri.rawAuthority != ALLOWED_HOST || uri.host != ALLOWED_HOST) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_HOST)
        }
        if (uri.rawFragment != null) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_FRAGMENT)
        }
        if (uri.rawPath != ALLOWED_PATH) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_PATH)
        }

        val rawQuery = uri.rawQuery ?: return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.NO_QUERY)
        if (rawQuery.isEmpty()) return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.NO_QUERY)
        if (rawQuery.contains('&') || rawQuery.contains(';')) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.MULTI_QUERY_PARAM)
        }
        val eqIdx = rawQuery.indexOf('=')
        if (eqIdx <= 0) return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_QUERY_KEY)
        val key = rawQuery.substring(0, eqIdx)
        if (!ALLOWED_QUERY_KEY_REGEX.matches(key)) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_QUERY_KEY)
        }
        val rawToken = rawQuery.substring(eqIdx + 1)
        if (rawToken.isEmpty() || rawToken.length > MAX_TOKEN_LENGTH) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_TOKEN_LENGTH)
        }
        if (!isValidRawQueryToken(rawToken)) {
            return WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_TOKEN_CHAR)
        }

        val canonical = "$ALLOWED_SCHEME://$ALLOWED_HOST$ALLOWED_PATH?$key=$rawToken"
        return WeChatLinkParseResult.Valid(ValidatedWeChatBillLink(canonical))
    }

    private fun isValidRawQueryToken(token: String): Boolean {
        var i = 0
        while (i < token.length) {
            val ch = token[i]
            if (ch == '%') {
                if (i + 2 >= token.length) return false
                if (!isHexDigit(token[i + 1]) || !isHexDigit(token[i + 2])) return false
                i += 3
                continue
            }
            val allowed = (ch in 'A'..'Z') ||
                (ch in 'a'..'z') ||
                (ch in '0'..'9') ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~' || ch == '+' || ch == '=' || ch == '/'
            if (!allowed) return false
            i++
        }
        return true
    }

    private fun isHexDigit(ch: Char): Boolean {
        return (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
    }

    fun downloadAndParse(
        link: ValidatedWeChatBillLink,
        profile: UserProfile = UserProfile(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): WeChatLinkDownloadResult {
        return downloadAndParseInternal(
            link = link,
            transport = defaultTransport,
            profile = profile,
            zoneId = zoneId,
            maxBytes = MAX_DOWNLOAD_BYTES,
            totalTimeoutMs = TOTAL_TIMEOUT_MS,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
            isCancelled = isCancelled,
            onAbortHandle = onAbortHandle
        )
    }

    internal fun downloadAndParseInternal(
        link: ValidatedWeChatBillLink,
        transport: WeChatBillHttpTransport,
        profile: UserProfile = UserProfile(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
        totalTimeoutMs: Long = TOTAL_TIMEOUT_MS,
        nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L },
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): WeChatLinkDownloadResult {
        if (isCancelled()) return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
        val verified = validateBillLink(link.canonicalUrl)
            ?: return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.INVALID_URL)

        val startMs = nowMonoMs()
        val timedOut = AtomicBoolean(false)
        val abortedByCaller = AtomicBoolean(false)
        val call = try {
            transport.newCall(verified.canonicalUrl, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
        } catch (_: Exception) {
            return if (isCancelled()) {
                WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
            } else {
                WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.NETWORK_ERROR)
            }
        }

        val abortFn: () -> Unit = {
            abortedByCaller.set(true)
            runCatching { call.abort() }
        }
        onAbortHandle?.invoke(abortFn)

        val timeoutFuture = if (totalTimeoutMs > 0L) {
            watchdogExecutor.schedule(
                {
                    timedOut.set(true)
                    runCatching { call.abort() }
                },
                totalTimeoutMs,
                TimeUnit.MILLISECONDS
            )
        } else {
            null
        }

        val payloadBytes: ByteArray = try {
            if (isCancelled() || abortedByCaller.get()) {
                return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
            }
            call.execute().use { resp ->
                if (isCancelled() || abortedByCaller.get()) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
                }
                if (timedOut.get() || nowMonoMs() - startMs > totalTimeoutMs) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.TIMEOUT)
                }
                val code = resp.statusCode
                if (code in 300..399) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.REDIRECT_BLOCKED, httpStatus = code)
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.HTTP_ERROR, httpStatus = code)
                }
                if (resp.contentLength > maxBytes) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.SIZE_EXCEEDED, httpStatus = code)
                }
                val baos = ByteArrayOutputStream(minOf(maxBytes, 64L * 1024L).toInt())
                val buf = ByteArray(8192)
                var totalRead = 0L
                val stream = resp.bodyStream
                while (true) {
                    if (isCancelled() || abortedByCaller.get()) {
                        return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
                    }
                    if (timedOut.get() || nowMonoMs() - startMs > totalTimeoutMs) {
                        return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.TIMEOUT)
                    }
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    totalRead += n
                    if (totalRead > maxBytes) {
                        return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.SIZE_EXCEEDED, httpStatus = code)
                    }
                    baos.write(buf, 0, n)
                }
                // Re-check cancellation and deadline AFTER final EOF read before accepting payload
                if (isCancelled() || abortedByCaller.get()) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
                }
                if (timedOut.get() || nowMonoMs() - startMs > totalTimeoutMs) {
                    return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.TIMEOUT)
                }
                baos.toByteArray()
            }
        } catch (_: SocketTimeoutException) {
            return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.TIMEOUT)
        } catch (_: Exception) {
            return when {
                isCancelled() || abortedByCaller.get() -> WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.CANCELLED)
                timedOut.get() || nowMonoMs() - startMs > totalTimeoutMs -> WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.TIMEOUT)
                else -> WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.NETWORK_ERROR)
            }
        } finally {
            timeoutFuture?.cancel(false)
            runCatching { call.abort() }
            runCatching { call.close() }
        }

        if (payloadBytes.isEmpty()) {
            return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.PARSE_FAILED)
        }
        if (looksLikeHtmlOrJsonPayload(payloadBytes)) {
            return WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.HTML_OR_JSON_REJECTED)
        }

        return try {
            val doc = OfficialBillImporter.parseBytes(
                bytes = payloadBytes,
                password = null,
                fileNameHint = "wechat_bill_download",
                zoneId = zoneId,
                profile = profile
            )
            if (doc.platform != OfficialBillPlatform.WECHAT) {
                WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.PARSE_FAILED)
            } else {
                WeChatLinkDownloadResult.Success(doc)
            }
        } catch (_: BillPasswordRequiredException) {
            WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.ENCRYPTED_ARCHIVE)
        } catch (_: Exception) {
            WeChatLinkDownloadResult.Failure(WeChatLinkErrorCode.PARSE_FAILED)
        }
    }

    internal fun looksLikeHtmlOrJsonPayload(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        var offset = 0
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            offset = 3
        }
        while (offset < bytes.size && offset < 256) {
            val b = bytes[offset].toInt() and 0xFF
            if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) {
                offset++
            } else {
                break
            }
        }
        if (offset >= bytes.size) return false
        val first = (bytes[offset].toInt() and 0xFF).toChar()
        if (first == '{' || first == '[') return true
        if (first == '<') {
            val sampleLen = minOf(bytes.size - offset, 64)
            val prefix = String(bytes, offset, sampleLen, Charsets.US_ASCII).lowercase()
            if (prefix.startsWith("<!doctype") ||
                prefix.startsWith("<html") ||
                prefix.startsWith("<head") ||
                prefix.startsWith("<body") ||
                prefix.startsWith("<script") ||
                prefix.startsWith("<!--")
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Production-seam HttpURLConnection transport (also testable with custom connectionFactory).
     * - Guarantees disconnect on every error, abort, or close path.
     * - Never calls InputStream.nullInputStream() (API 33+); non-200 responses do not read errorStream
     *   and return an API-26-safe empty ByteArrayInputStream.
     */
    internal fun createUrlConnectionTransport(
        connectionFactory: (String) -> HttpURLConnection = { canonicalUrl ->
            URL(canonicalUrl).openConnection() as HttpsURLConnection
        }
    ): WeChatBillHttpTransport = WeChatBillHttpTransport { canonicalUrl, connectTimeoutMs, readTimeoutMs ->
        val connRef = AtomicReference<HttpURLConnection?>(null)
        val streamRef = AtomicReference<InputStream?>(null)
        val closed = AtomicBoolean(false)

        fun disconnectAll() {
            // ALWAYS disconnect the underlying HttpURLConnection FIRST so any blocked read/close
            // is immediately unblocked and close() can never deadlock waiting for disconnect().
            runCatching { connRef.getAndSet(null)?.disconnect() }
            runCatching { streamRef.getAndSet(null)?.close() }
        }

        object : WeChatBillHttpCall {
            override fun execute(): WeChatBillHttpResponse {
                if (closed.get()) throw IllegalStateException("call_aborted")
                val conn = connectionFactory(canonicalUrl)
                connRef.set(conn)
                try {
                    if (closed.get()) {
                        disconnectAll()
                        throw IllegalStateException("call_aborted")
                    }
                    conn.requestMethod = "GET"
                    conn.instanceFollowRedirects = false
                    conn.useCaches = false
                    conn.connectTimeout = connectTimeoutMs
                    conn.readTimeout = readTimeoutMs
                    conn.setRequestProperty(
                        "Accept",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet, application/zip, text/csv, application/octet-stream"
                    )
                    conn.connect()
                    val status = conn.responseCode
                    val contentLen = conn.contentLengthLong
                    // Non-200 responses (including bodyless 3xx/4xx) never open errorStream and use API-26-safe empty stream
                    val stream: InputStream = if (status == HttpURLConnection.HTTP_OK) {
                        conn.inputStream.also { streamRef.set(it) }
                    } else {
                        ByteArrayInputStream(ByteArray(0))
                    }
                    return object : WeChatBillHttpResponse {
                        override val statusCode: Int = status
                        override val contentLength: Long = contentLen
                        override val bodyStream: InputStream = stream
                        override fun close() {
                            closed.set(true)
                            disconnectAll()
                        }
                    }
                } catch (t: Throwable) {
                    closed.set(true)
                    disconnectAll()
                    throw t
                }
            }

            override fun abort() {
                closed.set(true)
                disconnectAll()
            }

            override fun close() {
                closed.set(true)
                disconnectAll()
            }
        }
    }

    private val defaultTransport: WeChatBillHttpTransport = createUrlConnectionTransport()
}

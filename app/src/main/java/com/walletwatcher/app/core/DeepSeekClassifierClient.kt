package com.walletwatcher.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

enum class DeepSeekErrorCode(val diagCode: String, val userMessage: String) {
    DISABLED("AI_DISABLED", "DeepSeek 智能分类未开启，请先在「设置/备份」中开启并配置 API Key。"),
    MISSING_KEY("AI_MISSING_KEY", "未配置 DeepSeek API Key，请先在「设置/备份」中填写。"),
    INVALID_MODEL("AI_INVALID_MODEL", "模型名称格式不合法，请检查「设置/备份」中的模型名（如 deepseek-chat）。"),
    GENERIC_MERCHANT("AI_GENERIC_MERCHANT", "当前商户名为「未知商户」或过短，请先保存具体商户名后再使用智能分类。"),
    UNSAFE_MERCHANT_INPUT("AI_UNSAFE_INPUT", "该商户名包含金额、号码、联系人或自由备注信息，已拦截以防隐私外发。请改为简短纯商户标签保存后再试。"),
    UNSUPPORTED_DIRECTION("AI_UNSUPPORTED_DIR", "仅支持对支出或收入账单进行智能分类。"),
    REDIRECT_BLOCKED("REDIRECT_BLOCKED", "DeepSeek 接口返回了非预期跳转，已安全拦截。"),
    HTTP_ERROR("HTTP_ERROR", "DeepSeek 接口返回异常状态（请检查 API Key 或余额是否有效）。"),
    RESPONSE_TOO_LARGE("SIZE_EXCEEDED", "DeepSeek 响应超出安全大小上限，已中止读取。"),
    TIMEOUT("TIMEOUT", "连接或等待 DeepSeek 响应超时，已中止。"),
    CANCELLED("CANCELLED", "已取消本次智能分类。"),
    NETWORK_ERROR("NETWORK_ERROR", "网络不可用或连接 DeepSeek 失败，本地记账不受影响。"),
    INVALID_OUTPUT("PARSE_FAILED", "DeepSeek 返回的分类不在本地允许列表中，已忽略。")
}

sealed class DeepSeekMerchantPrepareResult {
    data class Ready(val cleanMerchantLabel: String) : DeepSeekMerchantPrepareResult()
    data class Rejected(val errorCode: DeepSeekErrorCode) : DeepSeekMerchantPrepareResult()
}

sealed class DeepSeekClassifyResult {
    data class Success(val suggestedCategory: String) : DeepSeekClassifyResult()
    data class Failure(val errorCode: DeepSeekErrorCode, val httpStatus: Int? = null) : DeepSeekClassifyResult()
}

internal interface DeepSeekHttpResponse : Closeable {
    val statusCode: Int
    val bodyStream: InputStream
}

internal interface DeepSeekHttpCall : Closeable {
    fun execute(): DeepSeekHttpResponse
    fun abort()
}

/**
 * Per-request ownership coordinator for single-flight DeepSeek classification calls.
 * - Each [RequestToken] owns BOTH its coroutine [kotlinx.coroutines.Job] and its HTTP abort handle.
 * - Separates synchronous, non-blocking state transitions (mark cancelled + detach token's job/abort)
 *   from potentially blocking network abort I/O (`disconnect()` / `close()`), so UI threads never block
 *   and delayed cancellation/IO aborts for request A can NEVER touch a newer request B.
 */
internal class AiClassifyRequestCoordinator {
    data class DetachedCancel(
        val job: kotlinx.coroutines.Job?,
        val abortFn: (() -> Unit)?
    )

    class RequestToken internal constructor(val id: Long) {
        internal val cancelled = AtomicBoolean(false)
        internal val jobRef = AtomicReference<kotlinx.coroutines.Job?>(null)
        internal val abortRef = AtomicReference<(() -> Unit)?>(null)

        fun isCancelled(): Boolean = cancelled.get()

        internal fun markCancelledAndDetach(): DetachedCancel {
            cancelled.set(true)
            val job = jobRef.getAndSet(null)
            val abort = abortRef.getAndSet(null)
            return DetachedCancel(job, abort)
        }
    }

    private val seq = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeToken = AtomicReference<RequestToken?>(null)

    /**
     * Synchronously registers a new active token and detaches any previous token's job & abort handle
     * WITHOUT invoking blocking I/O on the caller thread.
     */
    fun startNewRequest(): Pair<RequestToken, DetachedCancel?> {
        val next = RequestToken(seq.incrementAndGet())
        val prev = activeToken.getAndSet(next)
        val prevCancel = prev?.markCancelledAndDetach()
        return next to prevCancel
    }

    fun registerJob(token: RequestToken, job: kotlinx.coroutines.Job) {
        if (token.isCancelled() || activeToken.get() !== token) {
            job.cancel()
            return
        }
        token.jobRef.set(job)
        if (token.isCancelled() || activeToken.get() !== token) {
            token.jobRef.getAndSet(null)?.cancel()
        }
    }

    /** Called on IO worker thread when the underlying HTTP call is created. */
    fun registerAbort(token: RequestToken, abortFn: () -> Unit) {
        if (token.isCancelled() || activeToken.get() !== token) {
            runCatching { abortFn() }
            return
        }
        token.abortRef.set(abortFn)
        if (token.isCancelled() || activeToken.get() !== token) {
            token.abortRef.getAndSet(null)?.let { fn -> runCatching { fn() } }
        }
    }

    /** Synchronously marks [token] cancelled and detaches its job & abort handle. */
    fun detachTokenForCancel(token: RequestToken): DetachedCancel {
        val detached = token.markCancelledAndDetach()
        activeToken.compareAndSet(token, null)
        return detached
    }

    /** Synchronously detaches the currently active token (if any) without blocking. */
    fun detachActiveForCancel(): DetachedCancel? {
        val current = activeToken.getAndSet(null)
        return current?.markCancelledAndDetach()
    }

    fun finishToken(token: RequestToken) {
        token.jobRef.set(null)
        token.abortRef.set(null)
        activeToken.compareAndSet(token, null)
    }
}

internal fun interface DeepSeekHttpTransport {
    fun newCall(
        endpointUrl: String,
        apiKey: String,
        requestBodyJson: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): DeepSeekHttpCall
}

/**
 * Strictly opt-in, manual-only, single-transaction DeepSeek category classifier.
 * - Fixed official HTTPS endpoint: `https://api.deepseek.com/chat/completions` (no arbitrary URLs, no redirects).
 * - Strict outbound boundary: rejects free-form notes, amounts, phone/card fragments, contact labels,
 *   multi-phrase text, and generic placeholders BEFORE any network call; callers must preview the exact
 *   outbound merchant label and obtain explicit user confirmation prior to calling [classifyConfirmedSingle].
 * - Enforces total wall-clock deadline ([TOTAL_TIMEOUT_MS]) via watchdog + active [DeepSeekHttpCall.abort]
 *   (disconnect BEFORE stream close), bounded response read (<= 32 KiB), and closed-set output validation.
 */
object DeepSeekClassifierClient {

    const val ENDPOINT_ID = "deepseek_official"
    const val OFFICIAL_ENDPOINT_URL = "https://api.deepseek.com/chat/completions"
    const val DEFAULT_MODEL = "deepseek-chat"
    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 10_000
    const val TOTAL_TIMEOUT_MS = 15_000L
    const val MAX_RESPONSE_BYTES = 32 * 1024
    private const val MAX_MERCHANT_LABEL_LEN = 24

    private val MODEL_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val CTRL_CHAR_REGEX = Regex("""[\p{Cntrl}\r\n\t]""")
    private val AMOUNT_HINT_REGEX = Regex("""([¥￥$]|\d+\.\d+|\d+\s*(?:元|块|rmb|cny|usd|hkd)|(?:rmb|cny|usd|hkd)\s*\d+)""", RegexOption.IGNORE_CASE)
    private val CONTIGUOUS_DIGITS_4_REGEX = Regex("""\d{4,}""")
    private val FRAGMENTED_NUMBER_REGEX = Regex("""(?:\d[\s\-_/]*){7,}""")
    private val FREEFORM_OR_PII_KEYWORDS = listOf(
        "联系人", "姓名", "手机", "电话", "备注", "摘要", "事由", "说明",
        "余额", "尾号", "卡号", "密码", "订单", "流水", "金额", "实付",
        "付款", "收款", "转账", "红包", "商品", "验证码", "身份证", "本人"
    )

    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ww-deepseek-watchdog").apply { isDaemon = true }
    }

    fun isValidModelName(raw: String): Boolean = MODEL_NAME_REGEX.matches(raw.trim())

    /**
     * Validates and prepares a strict, short, pure merchant label for user preview before any network call.
     * Rejects amounts, phone/card numbers (including spaced/hyphenated fragments), free-form notes,
     * contact labels, multi-segment sentences, or overly long text.
     */
    fun prepareMerchantLabelForCloud(
        savedMerchant: String,
        profile: UserProfile
    ): DeepSeekMerchantPrepareResult {
        val trimmed = savedMerchant.trim()
        if (trimmed.length < 2 || AiClient.isGenericMerchant(trimmed)) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.GENERIC_MERCHANT)
        }
        if (CTRL_CHAR_REGEX.containsMatchIn(trimmed)) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
        }
        // Reject if input contains user's own real name or alias
        val realName = profile.realName.trim()
        if (realName.isNotEmpty() && trimmed.contains(realName)) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
        }
        for (alias in profile.aliases) {
            val a = alias.trim()
            if (a.isNotEmpty() && trimmed.contains(a)) {
                return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
            }
        }
        // Reject amounts, contiguous >=4 digits, fragmented phone/card digits (>=7), or sensitive/free-form cues
        if (AMOUNT_HINT_REGEX.containsMatchIn(trimmed) ||
            CONTIGUOUS_DIGITS_4_REGEX.containsMatchIn(trimmed) ||
            FRAGMENTED_NUMBER_REGEX.containsMatchIn(trimmed)
        ) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
        }
        if (FREEFORM_OR_PII_KEYWORDS.any { trimmed.contains(it, ignoreCase = true) }) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
        }
        // Reject multi-token free-form sentences (allow at most 1 space inside a short merchant label)
        val spaceCount = trimmed.count { it == ' ' }
        if (spaceCount > 1 || trimmed.length > MAX_MERCHANT_LABEL_LEN) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
        }
        // Reject punctuation commonly indicating key:value notes
        if (trimmed.any { it == ':' || it == '：' || it == ';' || it == '；' || it == ',' || it == '，' }) {
            return DeepSeekMerchantPrepareResult.Rejected(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT)
        }
        return DeepSeekMerchantPrepareResult.Ready(trimmed)
    }

    fun allowedCategoriesForDirection(direction: TxDirection): List<String> = when (direction) {
        TxDirection.EXPENSE -> AiClient.expenseQuickCategories()
        TxDirection.INCOME -> AiClient.incomeQuickCategories()
        else -> emptyList()
    }

    internal fun buildMinimalRequestJson(
        model: String,
        validatedMerchantLabel: String,
        direction: TxDirection
    ): String {
        val allowed = allowedCategoriesForDirection(direction)
        val dirLabel = if (direction == TxDirection.EXPENSE) "EXPENSE" else "INCOME"
        val sysPrompt = "你是个人记账分类助手。仅根据商户标签与交易方向，从给定候选分类列表中选出最合适的一项，只输出严格JSON：{\"category\":\"候选之一\"}。"
        val userPayload = JSONObject().apply {
            put("merchant", validatedMerchantLabel)
            put("direction", dirLabel)
            put("allowed_categories", JSONArray(allowed))
        }.toString()

        return JSONObject().apply {
            put("model", model)
            put("temperature", 0.0)
            put("max_tokens", 64)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", userPayload))
            })
        }.toString()
    }

    fun classifyConfirmedSingle(
        store: SecureCloudAiStore,
        expectedGeneration: Long,
        confirmedMerchantLabel: String,
        direction: TxDirection,
        profile: UserProfile,
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): DeepSeekClassifyResult = classifyConfirmedSingleInternal(
        store = store,
        expectedGeneration = expectedGeneration,
        confirmedMerchantLabel = confirmedMerchantLabel,
        direction = direction,
        profile = profile,
        transport = defaultTransport,
        isCancelled = isCancelled,
        onAbortHandle = onAbortHandle
    )

    internal fun classifyConfirmedSingleInternal(
        store: SecureCloudAiStore,
        expectedGeneration: Long,
        confirmedMerchantLabel: String,
        direction: TxDirection,
        profile: UserProfile,
        transport: DeepSeekHttpTransport,
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): DeepSeekClassifyResult {
        if (isCancelled() || store.currentGeneration() != expectedGeneration) {
            return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED)
        }
        val settings = store.loadSettings()
        if (!settings.enabled) {
            return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.DISABLED)
        }
        val apiKey = store.loadApiKeyForEndpoint(ENDPOINT_ID)
            ?: return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.MISSING_KEY)
        return classifySingleInternal(
            apiKey = apiKey,
            model = settings.model,
            merchant = confirmedMerchantLabel,
            direction = direction,
            profile = profile,
            transport = transport,
            totalTimeoutMs = TOTAL_TIMEOUT_MS,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
            isCancelled = { isCancelled() || store.currentGeneration() != expectedGeneration },
            onAbortHandle = onAbortHandle
        )
    }

    internal fun classifySingleInternal(
        apiKey: String,
        model: String,
        merchant: String,
        direction: TxDirection,
        profile: UserProfile,
        transport: DeepSeekHttpTransport,
        totalTimeoutMs: Long = TOTAL_TIMEOUT_MS,
        nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L },
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): DeepSeekClassifyResult {
        if (isCancelled()) return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED)
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.MISSING_KEY)
        }
        val cleanModel = model.trim()
        if (!isValidModelName(cleanModel)) {
            return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.INVALID_MODEL)
        }
        val allowed = allowedCategoriesForDirection(direction)
        if (allowed.isEmpty()) {
            return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.UNSUPPORTED_DIRECTION)
        }
        val prep = prepareMerchantLabelForCloud(merchant, profile)
        if (prep is DeepSeekMerchantPrepareResult.Rejected) {
            return DeepSeekClassifyResult.Failure(prep.errorCode)
        }
        val cleanMerchant = (prep as DeepSeekMerchantPrepareResult.Ready).cleanMerchantLabel
        val requestJson = buildMinimalRequestJson(cleanModel, cleanMerchant, direction)

        val startMs = nowMonoMs()
        val timedOut = AtomicBoolean(false)
        val abortedByCaller = AtomicBoolean(false)
        val call = try {
            transport.newCall(
                endpointUrl = OFFICIAL_ENDPOINT_URL,
                apiKey = cleanKey,
                requestBodyJson = requestJson,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS
            )
        } catch (_: Exception) {
            return if (isCancelled()) {
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED)
            } else {
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.NETWORK_ERROR)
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

        return try {
            if (isCancelled() || abortedByCaller.get()) {
                call.abort()
                return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED)
            }
            val response = try {
                call.execute()
            } catch (_: SocketTimeoutException) {
                return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.TIMEOUT)
            } catch (_: Exception) {
                return when {
                    abortedByCaller.get() || isCancelled() -> DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED)
                    timedOut.get() -> DeepSeekClassifyResult.Failure(DeepSeekErrorCode.TIMEOUT)
                    else -> DeepSeekClassifyResult.Failure(DeepSeekErrorCode.NETWORK_ERROR)
                }
            }

            response.use { resp ->
                val code = resp.statusCode
                if (code in 300..399) {
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.REDIRECT_BLOCKED, code)
                }
                if (code !in 200..299) {
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.HTTP_ERROR, code)
                }
                val rawBody = try {
                    readBoundedUtf8WithDeadline(
                        stream = resp.bodyStream,
                        maxBytes = MAX_RESPONSE_BYTES,
                        startMs = startMs,
                        totalTimeoutMs = totalTimeoutMs,
                        nowMonoMs = nowMonoMs,
                        isCancelled = { isCancelled() || abortedByCaller.get() },
                        isTimedOut = { timedOut.get() }
                    )
                } catch (_: ResponseTooLargeException) {
                    call.abort()
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.RESPONSE_TOO_LARGE, code)
                } catch (_: RequestCancelledException) {
                    call.abort()
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED, code)
                } catch (_: RequestTimedOutException) {
                    call.abort()
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.TIMEOUT, code)
                } catch (_: SocketTimeoutException) {
                    call.abort()
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.TIMEOUT, code)
                } catch (_: Exception) {
                    return when {
                        abortedByCaller.get() || isCancelled() -> DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED, code)
                        timedOut.get() -> DeepSeekClassifyResult.Failure(DeepSeekErrorCode.TIMEOUT, code)
                        else -> DeepSeekClassifyResult.Failure(DeepSeekErrorCode.NETWORK_ERROR, code)
                    }
                }

                if (isCancelled() || abortedByCaller.get()) {
                    return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED, code)
                }
                val category = parseClosedSetCategory(rawBody, allowed)
                    ?: return DeepSeekClassifyResult.Failure(DeepSeekErrorCode.INVALID_OUTPUT, code)
                DeepSeekClassifyResult.Success(category)
            }
        } finally {
            timeoutFuture?.cancel(false)
            runCatching { call.close() }
        }
    }

    internal fun parseClosedSetCategory(rawResponseJson: String, allowedCategories: List<String>): String? {
        return runCatching {
            val root = JSONObject(rawResponseJson)
            var content = root
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
            if (content.startsWith("```")) {
                content = content.replace(Regex("""^```(?:json)?\s*"""), "")
                    .replace(Regex("""\s*```$"""), "")
                    .trim()
            }
            val obj = JSONObject(content)
            val cat = obj.optString("category", "").trim()
            if (cat in allowedCategories && cat in AiClient.ALLOWED_CATEGORIES) cat else null
        }.getOrNull()
    }

    internal class ResponseTooLargeException : Exception("Response exceeded size limit")
    internal class RequestCancelledException : Exception("Request cancelled")
    internal class RequestTimedOutException : Exception("Request timed out")

    internal fun readBoundedUtf8WithDeadline(
        stream: InputStream,
        maxBytes: Int,
        startMs: Long,
        totalTimeoutMs: Long,
        nowMonoMs: () -> Long,
        isCancelled: () -> Boolean,
        isTimedOut: () -> Boolean
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            if (isCancelled()) throw RequestCancelledException()
            if (isTimedOut() || (totalTimeoutMs > 0L && nowMonoMs() - startMs > totalTimeoutMs)) {
                throw RequestTimedOutException()
            }
            val n = stream.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) {
                throw ResponseTooLargeException()
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private val defaultTransport = DeepSeekHttpTransport { endpointUrl, apiKey, requestBodyJson, connectTimeoutMs, readTimeoutMs ->
        val url = URL(endpointUrl)
        require(url.protocol == "https" && url.host == "api.deepseek.com") { "Invalid official DeepSeek endpoint" }
        val connRef = AtomicReference<HttpsURLConnection?>()
        val streamRef = AtomicReference<InputStream?>()
        val aborted = AtomicBoolean(false)

        object : DeepSeekHttpCall {
            override fun execute(): DeepSeekHttpResponse {
                val conn = (url.openConnection() as HttpsURLConnection).apply {
                    instanceFollowRedirects = false
                    useCaches = false
                    requestMethod = "POST"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
                connRef.set(conn)
                if (aborted.get()) {
                    runCatching { conn.disconnect() }
                    throw RequestCancelledException()
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(requestBodyJson) }
                val code = conn.responseCode
                val stream = if (code in 200..299) {
                    runCatching { conn.inputStream }.getOrNull() ?: ByteArrayInputStream(ByteArray(0))
                } else {
                    ByteArrayInputStream(ByteArray(0))
                }
                streamRef.set(stream)
                return object : DeepSeekHttpResponse {
                    override val statusCode: Int = code
                    override val bodyStream: InputStream = stream
                    override fun close() {
                        // Disconnect BEFORE closing stream so blocked reads unwind promptly
                        runCatching { connRef.getAndSet(null)?.disconnect() }
                        runCatching { streamRef.getAndSet(null)?.close() }
                    }
                }
            }

            override fun abort() {
                aborted.set(true)
                runCatching { connRef.getAndSet(null)?.disconnect() }
                runCatching { streamRef.getAndSet(null)?.close() }
            }

            override fun close() {
                runCatching { connRef.getAndSet(null)?.disconnect() }
                runCatching { streamRef.getAndSet(null)?.close() }
            }
        }
    }
}

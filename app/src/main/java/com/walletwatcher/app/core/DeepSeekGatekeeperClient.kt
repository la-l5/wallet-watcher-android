package com.walletwatcher.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class GatekeeperAction {
    KEEP_NEW,
    SUGGEST_MERGE,
    SUGGEST_NOISE
}

enum class GatekeeperReasonCode(val localSummary: String) {
    SAME_PURCHASE_CROSS_CHANNEL("AI审单建议：与同额跨渠道记录高度相似，已标待核对供一键合并"),
    CREDIT_REPAYMENT_DETECTED("AI审单建议：识别为授信/月付类扣款，已按当前还款设置处理"),
    MERCHANT_CATEGORY_CONFIDENT("AI审单建议：已辅助校准分类"),
    NOISE_CANDIDATE("AI审单建议：疑似非动账提醒，本地复核保留"),
    UNCERTAIN_KEEP_REVIEW("AI审单建议：存在不确定性，建议人工核对")
}

data class GatekeeperCandidateProjection(
    val alias: String,
    val realTxId: String,
    val deltaSec: Long,
    val channelRole: String,
    val merchantLabel: String,
    val gatewayHint: String
)

data class GatekeeperOutboundProjection(
    val channelRole: String,
    val merchantLabel: String,
    val gatewayHint: String,
    val repaymentHint: String,
    val directionHint: String,
    val candidates: List<GatekeeperCandidateProjection>
)

sealed class GatekeeperProjectionResult {
    data class Ready(val projection: GatekeeperOutboundProjection) : GatekeeperProjectionResult()
    data class NotProjectable(val reason: String) : GatekeeperProjectionResult()
}

data class GatekeeperDecision(
    val action: GatekeeperAction,
    val suggestedTargetTxId: String?,
    val suggestedCategory: String?,
    val suggestedMerchant: String?,
    val reasonCode: GatekeeperReasonCode,
    val confidence: Double
)

sealed class GatekeeperResult {
    data class Success(val decision: GatekeeperDecision) : GatekeeperResult()
    data class RetryableFailure(val errorCode: String, val retryAfterMs: Long? = null) : GatekeeperResult()
    data class AuthPausedFailure(val errorCode: String) : GatekeeperResult()
    data class LocalFallback(val errorCode: String) : GatekeeperResult()
}

internal interface GatekeeperHttpResponse : AutoCloseable {
    val statusCode: Int
    val retryAfterHeader: String?
    val bodyStream: InputStream
}

internal interface GatekeeperHttpCall : AutoCloseable {
    @Throws(IOException::class)
    fun execute(): GatekeeperHttpResponse
    fun abort()
}

internal fun interface GatekeeperHttpTransport {
    fun newCall(
        endpointUrl: String,
        apiKey: String,
        requestBodyJson: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): GatekeeperHttpCall
}

/**
 * Strictly typed, whitelist-only pre-ledger AI gatekeeper client against DeepSeek official HTTPS endpoint.
 * Security & privacy invariants:
 * - NEVER sends raw or regex-cleaned free-form notification/SMS text, balances, full card numbers,
 *   real names, phone numbers, or real transaction UUIDs.
 * - Sends ONLY typed closed-set hints + whitelist-validated short merchant labels + per-request aliases
 *   (`cand_1..cand_3`) and relative time offsets (`deltaSec`).
 * - Model outputs are strictly closed-set; model CANNOT alter amounts, directions, refunds, or internal
 *   status, and CANNOT override strong-ID merge redlines. Displayed reasons come strictly from local
 *   [GatekeeperReasonCode.localSummary].
 */
object DeepSeekGatekeeperClient {

    const val MAX_CANDIDATES = 3
    const val MAX_RETRY_AFTER_MS = 300_000L
    const val CONNECT_TIMEOUT_MS = DeepSeekClassifierClient.CONNECT_TIMEOUT_MS
    const val READ_TIMEOUT_MS = DeepSeekClassifierClient.READ_TIMEOUT_MS
    const val TOTAL_TIMEOUT_MS = DeepSeekClassifierClient.TOTAL_TIMEOUT_MS
    const val MAX_RESPONSE_BYTES = DeepSeekClassifierClient.MAX_RESPONSE_BYTES

    private val watchdogExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ww-deepseek-gatekeeper-watchdog").apply { isDaemon = true }
    }

    internal fun detectGatewayHint(text: String): String = when {
        text.contains("支付宝") -> "ALIPAY"
        text.contains("财付通") || text.contains("微信支付") -> "WECHAT"
        text.contains("云闪付") || text.contains("银联") -> "UNIONPAY"
        text.contains("抖音支付") -> "DOUYIN_PAY"
        else -> "NONE"
    }

    internal fun projectMerchantLabel(rawMerchant: String, profile: UserProfile): String {
        val res = DeepSeekClassifierClient.prepareMerchantLabelForCloud(rawMerchant, profile)
        return if (res is DeepSeekMerchantPrepareResult.Ready) res.cleanMerchantLabel else "UNKNOWN"
    }

    /**
     * Projects a local transaction candidate + up to 3 recent same-amount/same-direction candidates
     * into a strictly typed whitelist-only outbound summary. Returns [GatekeeperProjectionResult.NotProjectable]
     * if no safe whitelist signal is available (caller must fall back to local engine with 0 network calls).
     */
    fun buildOutboundProjection(
        channelRole: String,
        localMerchant: String,
        sanitizedTextForHints: String,
        direction: TxDirection,
        profile: UserProfile,
        candidateInputs: List<Pair<Transaction, Long>>
    ): GatekeeperProjectionResult {
        val dirHint = when (direction) {
            TxDirection.EXPENSE -> "EXPENSE"
            TxDirection.INCOME -> "INCOME"
            TxDirection.REFUND -> "REFUND"
            else -> return GatekeeperProjectionResult.NotProjectable("UNSUPPORTED_DIRECTION")
        }
        val safeRole = when (channelRole) {
            "PAYMENT_APP", "BANK_APP", "SMS", "OTHER" -> channelRole
            else -> "OTHER"
        }
        val safeMerchant = projectMerchantLabel(localMerchant, profile)
        val gatewayHint = detectGatewayHint(sanitizedTextForHints)
        val repaymentHint = if (AiClient.isLikelyCreditRepaymentText(sanitizedTextForHints)) {
            "LIKELY_CREDIT_REPAYMENT"
        } else {
            "NONE"
        }
        val projectedCandidates = candidateInputs.take(MAX_CANDIDATES).mapIndexed { idx, (tx, deltaSec) ->
            val candRole = when {
                tx.sourceChannels.any { it.contains("短信") } -> "SMS"
                tx.sourceChannels.any { it.contains("银行") || it.contains("建行") || it.contains("工行") || it.contains("招行") } -> "BANK_APP"
                tx.sourceChannels.any { it.contains("微信") || it.contains("支付宝") || it.contains("云闪付") } -> "PAYMENT_APP"
                else -> "OTHER"
            }
            GatekeeperCandidateProjection(
                alias = "cand_${idx + 1}",
                realTxId = tx.id,
                deltaSec = deltaSec.coerceIn(-3600L, 3600L),
                channelRole = candRole,
                merchantLabel = projectMerchantLabel(tx.merchant, profile),
                gatewayHint = detectGatewayHint(tx.sanitizedText)
            )
        }

        if (safeMerchant == "UNKNOWN" &&
            gatewayHint == "NONE" &&
            repaymentHint == "NONE" &&
            projectedCandidates.isEmpty()
        ) {
            return GatekeeperProjectionResult.NotProjectable("NO_WHITELIST_SIGNAL")
        }

        return GatekeeperProjectionResult.Ready(
            GatekeeperOutboundProjection(
                channelRole = safeRole,
                merchantLabel = safeMerchant,
                gatewayHint = gatewayHint,
                repaymentHint = repaymentHint,
                directionHint = dirHint,
                candidates = projectedCandidates
            )
        )
    }

    internal fun buildRequestBodyJson(
        model: String,
        projection: GatekeeperOutboundProjection,
        direction: TxDirection
    ): String {
        val allowedCats = DeepSeekClassifierClient.allowedCategoriesForDirection(direction)
        val candAliases = projection.candidates.map { it.alias }
        val sysPrompt = buildString {
            append("You are a strict bookkeeping gatekeeper. Return ONLY a JSON object with keys: ")
            append("action, candidateAlias, suggestedCategory, suggestedMerchant, reasonCode, confidence. ")
            append("action must be one of [KEEP_NEW, SUGGEST_MERGE, SUGGEST_NOISE]. ")
            append("candidateAlias must be null or one of [${candAliases.joinToString(", ")}]. ")
            append("suggestedCategory must be null or one of [${allowedCats.joinToString(", ")}]. ")
            append("suggestedMerchant must be null or a short clean brand name (<=20 chars). ")
            append("reasonCode must be one of [${GatekeeperReasonCode.entries.joinToString(", ") { it.name }}]. ")
            append("confidence must be a number in [0.0, 1.0]. ")
            append("IMPORTANT: merchantLabel='UNKNOWN' only means the merchant was redacted or omitted locally and is NEVER evidence of noise; ")
            append("do NOT return SUGGEST_NOISE or lower confidence merely because merchantLabel is UNKNOWN.")
        }
        val userObj = JSONObject().apply {
            put("channelRole", projection.channelRole)
            put("merchantLabel", projection.merchantLabel)
            put("gatewayHint", projection.gatewayHint)
            put("repaymentHint", projection.repaymentHint)
            put("direction", projection.directionHint)
            put("candidates", JSONArray().apply {
                for (c in projection.candidates) {
                    put(JSONObject().apply {
                        put("alias", c.alias)
                        put("deltaSec", c.deltaSec)
                        put("channelRole", c.channelRole)
                        put("merchantLabel", c.merchantLabel)
                        put("gatewayHint", c.gatewayHint)
                    })
                }
            })
        }
        return JSONObject().apply {
            put("model", model)
            put("temperature", 0.0)
            put("max_tokens", 128)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", userObj.toString()))
            })
        }.toString()
    }

    fun evaluateForQueue(
        store: SecureCloudAiStore,
        expectedAutoGateAuthId: String,
        projection: GatekeeperOutboundProjection,
        direction: TxDirection,
        profile: UserProfile,
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): GatekeeperResult = evaluateInternal(
        store = store,
        expectedAutoGateAuthId = expectedAutoGateAuthId,
        projection = projection,
        direction = direction,
        profile = profile,
        transport = defaultTransport,
        totalTimeoutMs = TOTAL_TIMEOUT_MS,
        nowMonoMs = { System.nanoTime() / 1_000_000L },
        isCancelled = isCancelled,
        onAbortHandle = onAbortHandle
    )

    internal fun evaluateInternal(
        store: SecureCloudAiStore,
        expectedAutoGateAuthId: String,
        projection: GatekeeperOutboundProjection,
        direction: TxDirection,
        profile: UserProfile,
        transport: GatekeeperHttpTransport,
        totalTimeoutMs: Long = TOTAL_TIMEOUT_MS,
        nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L },
        isCancelled: () -> Boolean = { false },
        onAbortHandle: ((() -> Unit) -> Unit)? = null
    ): GatekeeperResult {
        if (isCancelled() || store.currentAutoGateAuthId() != expectedAutoGateAuthId) {
            return GatekeeperResult.LocalFallback("AUTH_OR_GEN_MISMATCH")
        }
        val settings = store.loadSettings()
        if (!settings.enabled || !settings.autoGateEnabled) {
            return GatekeeperResult.LocalFallback("AUTO_GATE_DISABLED")
        }
        if (!DeepSeekClassifierClient.isValidModelName(settings.model)) {
            return GatekeeperResult.LocalFallback("INVALID_MODEL")
        }
        val apiKey = store.loadApiKeyForEndpoint(DeepSeekClassifierClient.ENDPOINT_ID)
            ?: return GatekeeperResult.AuthPausedFailure("MISSING_KEY")
        if (isCancelled() || store.currentAutoGateAuthId() != expectedAutoGateAuthId) {
            return GatekeeperResult.LocalFallback("AUTH_OR_GEN_MISMATCH")
        }

        val reqBody = buildRequestBodyJson(settings.model, projection, direction)
        val deadlineMonoMs = nowMonoMs() + totalTimeoutMs.coerceAtLeast(50L)
        val timedOut = AtomicBoolean(false)
        val cancelledFlag = AtomicBoolean(false)
        val callRef = AtomicReference<GatekeeperHttpCall?>(null)

        fun remainingBudgetMs(): Long = (deadlineMonoMs - nowMonoMs()).coerceAtLeast(0L)
        fun isAuthStale(): Boolean = store.currentAutoGateAuthId() != expectedAutoGateAuthId

        val abortAction: () -> Unit = {
            cancelledFlag.set(true)
            runCatching { callRef.get()?.abort() }
        }
        onAbortHandle?.invoke(abortAction)

        if (isCancelled() || cancelledFlag.get() || isAuthStale()) {
            return GatekeeperResult.LocalFallback("CANCELLED")
        }

        val watchdogTask = watchdogExecutor.schedule({
            timedOut.set(true)
            runCatching { callRef.get()?.abort() }
        }, totalTimeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)

        val call = try {
            transport.newCall(
                endpointUrl = DeepSeekClassifierClient.OFFICIAL_ENDPOINT_URL,
                apiKey = apiKey,
                requestBodyJson = reqBody,
                connectTimeoutMs = CONNECT_TIMEOUT_MS.coerceAtMost(totalTimeoutMs.toInt().coerceAtLeast(50)),
                readTimeoutMs = READ_TIMEOUT_MS.coerceAtMost(totalTimeoutMs.toInt().coerceAtLeast(50))
            )
        } catch (_: Exception) {
            watchdogTask.cancel(false)
            return GatekeeperResult.RetryableFailure("NETWORK_ERROR")
        }
        callRef.set(call)

        if (isCancelled() || cancelledFlag.get() || isAuthStale()) {
            watchdogTask.cancel(false)
            runCatching { call.abort() }
            runCatching { call.close() }
            return GatekeeperResult.LocalFallback("CANCELLED")
        }

        return try {
            call.use { activeCall ->
                activeCall.execute().use { resp ->
                    if (timedOut.get() || remainingBudgetMs() <= 0L) {
                        return GatekeeperResult.RetryableFailure("TIMEOUT")
                    }
                    if (isCancelled() || cancelledFlag.get() || isAuthStale()) {
                        return GatekeeperResult.LocalFallback("CANCELLED")
                    }
                    val code = resp.statusCode
                    when {
                        code in 300..399 -> return GatekeeperResult.LocalFallback("REDIRECT_BLOCKED")
                        code == 401 || code == 403 -> return GatekeeperResult.AuthPausedFailure("HTTP_$code")
                        code == 429 -> return GatekeeperResult.RetryableFailure("RATE_LIMITED", parseRetryAfterMs(resp.retryAfterHeader))
                        code in 500..599 -> return GatekeeperResult.RetryableFailure("HTTP_$code", parseRetryAfterMs(resp.retryAfterHeader))
                        code !in 200..299 -> return GatekeeperResult.LocalFallback("HTTP_$code")
                    }

                    val body = readBoundedWithDeadline(
                        input = resp.bodyStream,
                        maxBytes = MAX_RESPONSE_BYTES,
                        remainingMs = { remainingBudgetMs() },
                        isAborted = { timedOut.get() || cancelledFlag.get() || isCancelled() || isAuthStale() }
                    )
                    if (timedOut.get()) return GatekeeperResult.RetryableFailure("TIMEOUT")
                    if (cancelledFlag.get() || isCancelled() || isAuthStale()) return GatekeeperResult.LocalFallback("CANCELLED")
                    if (body == null) return GatekeeperResult.LocalFallback("RESPONSE_TOO_LARGE")

                    val parsed = parseDecisionResponse(body, projection, direction, profile)
                        ?: return GatekeeperResult.LocalFallback("INVALID_RESPONSE")
                    GatekeeperResult.Success(parsed)
                }
            }
        } catch (_: IOException) {
            when {
                timedOut.get() -> GatekeeperResult.RetryableFailure("TIMEOUT")
                cancelledFlag.get() || isCancelled() || isAuthStale() -> GatekeeperResult.LocalFallback("CANCELLED")
                else -> GatekeeperResult.RetryableFailure("NETWORK_ERROR")
            }
        } catch (_: Exception) {
            GatekeeperResult.LocalFallback("INVALID_RESPONSE")
        } finally {
            watchdogTask.cancel(false)
            callRef.set(null)
        }
    }

    internal fun parseRetryAfterMs(header: String?): Long? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sec = raw.toLongOrNull()?.coerceIn(1L, MAX_RETRY_AFTER_MS / 1000L) ?: return null
        return sec * 1000L
    }

    internal fun parseDecisionResponse(
        responseBody: String,
        projection: GatekeeperOutboundProjection,
        direction: TxDirection,
        profile: UserProfile
    ): GatekeeperDecision? {
        return runCatching {
            val root = JSONObject(responseBody)
            val choices = root.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val content = choices.getJSONObject(0)
                .optJSONObject("message")
                ?.optString("content", "")
                ?.trim()
                .orEmpty()
            if (content.isBlank()) return null

            val cleanJson = content
                .removePrefix("```json").removePrefix("```")
                .removeSuffix("```").trim()
            val obj = JSONObject(cleanJson)

            val rawAction = obj.optString("action", "KEEP_NEW").trim().uppercase()
            val action = runCatching { GatekeeperAction.valueOf(rawAction) }.getOrNull() ?: return null

            val rawAlias = if (obj.isNull("candidateAlias")) null else obj.optString("candidateAlias", "").trim().ifBlank { null }
            val aliasMap = projection.candidates.associateBy { it.alias }
            val resolvedTargetTxId = rawAlias?.let { aliasMap[it]?.realTxId }
            val effectiveAction = if (action == GatekeeperAction.SUGGEST_MERGE && resolvedTargetTxId == null) {
                GatekeeperAction.KEEP_NEW
            } else {
                action
            }

            val allowedCats = DeepSeekClassifierClient.allowedCategoriesForDirection(direction)
            val rawCat = if (obj.isNull("suggestedCategory")) null else obj.optString("suggestedCategory", "").trim().ifBlank { null }
            val safeCat = rawCat?.takeIf { it in allowedCats }

            val rawMerchant = if (obj.isNull("suggestedMerchant")) null else obj.optString("suggestedMerchant", "").trim().ifBlank { null }
            val safeMerchant = rawMerchant?.let {
                val prep = DeepSeekClassifierClient.prepareMerchantLabelForCloud(it, profile)
                if (prep is DeepSeekMerchantPrepareResult.Ready) prep.cleanMerchantLabel else null
            }

            val rawReason = obj.optString("reasonCode", GatekeeperReasonCode.UNCERTAIN_KEEP_REVIEW.name).trim().uppercase()
            val reasonCode = runCatching { GatekeeperReasonCode.valueOf(rawReason) }
                .getOrDefault(GatekeeperReasonCode.UNCERTAIN_KEEP_REVIEW)

            val conf = obj.optDouble("confidence", 0.5).let { if (it.isNaN() || it.isInfinite()) 0.5 else it.coerceIn(0.0, 1.0) }

            GatekeeperDecision(
                action = effectiveAction,
                suggestedTargetTxId = if (effectiveAction == GatekeeperAction.SUGGEST_MERGE) resolvedTargetTxId else null,
                suggestedCategory = safeCat,
                suggestedMerchant = safeMerchant,
                reasonCode = reasonCode,
                confidence = conf
            )
        }.getOrNull()
    }

    private fun readBoundedWithDeadline(
        input: InputStream,
        maxBytes: Int,
        remainingMs: () -> Long,
        isAborted: () -> Boolean
    ): String? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            if (isAborted() || remainingMs() <= 0L) throw IOException("Aborted or timed out")
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            baos.write(buf, 0, n)
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private val defaultTransport = GatekeeperHttpTransport { endpointUrl, apiKey, requestBodyJson, connectTimeoutMs, readTimeoutMs ->
        val conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "identity")
        }
        val activeStreamRef = AtomicReference<InputStream?>(null)
        object : GatekeeperHttpCall {
            override fun execute(): GatekeeperHttpResponse {
                conn.outputStream.use { it.write(requestBodyJson.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val retryAfter = conn.getHeaderField("Retry-After")
                val stream = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?: ByteArrayInputStream(ByteArray(0))
                activeStreamRef.set(stream)
                return object : GatekeeperHttpResponse {
                    override val statusCode: Int = code
                    override val retryAfterHeader: String? = retryAfter
                    override val bodyStream: InputStream = stream
                    override fun close() {
                        runCatching { stream.close() }
                    }
                }
            }

            override fun abort() {
                runCatching { conn.disconnect() }
                runCatching { activeStreamRef.getAndSet(null)?.close() }
            }

            override fun close() {
                runCatching { conn.disconnect() }
                runCatching { activeStreamRef.getAndSet(null)?.close() }
            }
        }
    }
}

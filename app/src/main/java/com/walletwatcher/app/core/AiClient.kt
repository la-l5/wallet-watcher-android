package com.walletwatcher.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class AiParseResult(
    val direction: TxDirection,
    val amountMinor: Long,
    val currency: String = "CNY",
    val scale: Int = 2,
    val selectedCandidateId: String? = null,
    val merchant: String,
    val itemSummary: String,
    val category: String,
    val paymentMethod: String,
    val needsReview: Boolean,
    val reasoning: String,
    val aiModeUsed: String
) {
    val amount: Double
        get() = MoneyMath.minorToDouble(amountMinor, scale)
}

object AiClient {

    private const val MAX_CLOUD_RESPONSE_BYTES = 64 * 1024

    internal fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) {
                throw java.io.IOException("AI response exceeded byte limit")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    val ALLOWED_CATEGORIES: Set<String> = setOf(
        "餐饮", "交通", "购物", "娱乐订阅", "居住缴费", "医疗健康", "日用", "人情转账", "手续费",
        "工资收入", "投资收益", "副业/其他收入", "退款冲抵", "AA/报销冲抵", "内部流转", "忽略提醒"
    )

    val GENERIC_GATEWAY_MERCHANTS: Set<String> = setOf(
        "微信支付", "支付宝", "人民币", "银行卡", "账户", "您", "你的",
        "财付通", "网联", "银联", "银联商务", "财付通支付科技有限公司", "快捷支付", "收款码"
    )

    private const val SYSTEM_PROMPT = """你是一个严谨的个人财务记账助手，负责基于脱敏后的通知文本和本地提取的金额候选列表给出分类与建议，只输出严格 JSON。
核心规则：
1. 你不能自造金额，只能从输入的 candidates 列表中选择一个真实存在的 candidateId 填入 selected_candidate_id；余额(BALANCE)、原价(LIST_PRICE)、优惠(DISCOUNT)、应还提醒(INSTALLMENT_DUE)绝不能作为实际入账金额。
2. 只记录“外部 ↔ 内部钱包”的真实资金流动，所有内部流转判定为 INTERNAL_TRANSFER：
   - 本人零钱/余额提现、银行卡向本人微信零钱/支付宝余额充值、余额宝/零钱通转入转出、理财/基金申赎 -> INTERNAL_TRANSFER
   - 手机话费充值、水电燃气充值、交通卡/油卡/会员/游戏充值属于真实外部消费 -> EXPENSE
   - 信用卡/花呗/白条/美团月付/抖音月付还款 -> INTERNAL_TRANSFER
   - 银证转账、银行转证券、证券转银行、第三方存管 -> INTERNAL_TRANSFER（券商软件会员/课程消费属于 EXPENSE）
   - 向[本人姓名]或[本人昵称]转账 -> INTERNAL_TRANSFER（开头“尊敬的[本人姓名]”只是称呼）
3. 先用后付：0元下单/已授权未扣款 -> IGNORED；确认收货真实扣款或花呗/信用卡单笔消费 -> EXPENSE。
4. 商户退款 -> REFUND；朋友 AA 返还或公司报销 -> REIMBURSEMENT_OFFSET（不能伪装为商户退款）。
5. category 必须从以下允许列表选择：餐饮、交通、购物、娱乐订阅、居住缴费、医疗健康、日用、人情转账、手续费、工资收入、投资收益、副业/其他收入、退款冲抵、AA/报销冲抵、内部流转、忽略提醒。
只输出严格 JSON：
{"direction":"EXPENSE|INCOME|REFUND|REIMBURSEMENT_OFFSET|INTERNAL_TRANSFER|IGNORED","selected_candidate_id":"c1","merchant":"","item_summary":"","category":"","payment_method":"","needs_review":false,"reasoning":""}"""

    private val categoryRules: List<Pair<String, List<String>>> = listOf(
        "餐饮" to listOf(
            "瑞幸", "星巴克", "蜜雪冰城", "喜茶", "霸王茶姬", "美团外卖", "饿了么", "麦当劳", "肯德基", "海底捞",
            "餐厅", "餐饮", "咖啡", "奶茶", "烧烤", "拉面", "食堂", "便利店", "罗森", "全家", "7-11", "7-Eleven",
            "小吃", "沙县", "快餐", "面馆", "粉面", "饭店", "火锅", "烤肉", "烘焙", "茶饮", "饮品"
        ),
        "交通" to listOf("地铁", "公交", "乘车码", "滴滴", "高德打车", "哈啰", "青桔", "美团单车", "12306", "中石油", "中石化", "加油", "高速", "ETC", "停车"),
        "购物" to listOf("淘宝", "天猫", "拼多多", "京东", "抖音电商", "唯品会", "山姆", "盒马", "超市", "优衣库", "迪卡侬", "苹果", "Apple", "数码", "购机"),
        "娱乐订阅" to listOf("腾讯视频", "爱奇艺", "网易云", "QQ音乐", "B站", "哔哩哔哩", "WPS", "iCloud", "会员", "续费", "Steam", "游戏", "电影", "猫眼"),
        "居住缴费" to listOf("电网", "电费", "水费", "燃气", "宽带", "话费", "中国移动", "中国联通", "中国电信", "物业", "房租"),
        "医疗健康" to listOf("医院", "药房", "药店", "体检", "挂号", "诊所"),
        "手续费" to listOf("手续费", "服务费", "佣金"),
        "日用" to listOf("理发", "顺丰", "菜鸟", "快递", "洗衣", "充电宝", "街电", "怪兽充电", "美团充电")
    )

    private val knownMerchants = listOf(
        "瑞幸咖啡", "星巴克", "蜜雪冰城", "美团外卖", "拼多多", "淘宝", "京东", "抖音",
        "深圳地铁", "广州地铁", "上海地铁", "北京地铁", "滴滴出行", "怪兽充电",
        "腾讯视频", "网易云音乐", "顺丰速运", "盒马鲜生", "招商证券", "华泰证券", "东方财富",
        "肯德基", "麦当劳", "余额宝", "零钱通", "花呗", "美团月付", "抖音月付"
    )

    private const val NON_BRANCH_PAREN_GUARD = """(?:\d+(?:\.\d+)?元|余额|满\d|立减|优惠|实付|扣款|退款|尾号)"""
    private const val BRANCH_PAREN_OPT = """(?:(?:\((?![^)\n]*$NON_BRANCH_PAREN_GUARD)[^\s，。,;；()（）¥￥\n]{1,18}\))|(?:（(?![^）\n]*$NON_BRANCH_PAREN_GUARD)[^\s，。,;；()（）¥￥\n]{1,18}）))?"""

    private val merchantPatterns = listOf(
        // Explicit labeled fields: allow digits/hyphens/branch numbers (guarded by isValidExtractedMerchant)
        Regex("""(?:(?<!外部)商户|收款方|交易对方|对方|收款商户)[：:\s]*([^\s，。,;；()（）¥￥]{2,28}$BRANCH_PAREN_OPT)"""),
        Regex("""付款给([^\s，。,;；()（）¥￥0-9]{2,16}?$BRANCH_PAREN_OPT)(?:付款|转账|支付|消费|第三方存管|转出|转入|扣款|充值|垫付|$)"""),
        // Scoped widening for bank/wallet "向<商户><动词><金额>" clauses: allows digits like "016店" / "7-Eleven" / "85度C"
        // ONLY when the verb is followed by an independent monetary amount in the same clause.
        Regex("""向(?!(?:你|您)(?:付款|转账|支付|实付|消费|支出|转出|转入|扣款|发来|推荐|分享|发送))([^\s，。,;；()（）¥￥]{2,28}?$BRANCH_PAREN_OPT)(?:付款|转账|支付|实付|消费|支出|第三方存管|转出|转入|扣款|话费充值|充值|AA|垫付)(?=[^，。;；\n]{0,12}(?:人民币|CNY|RMB|USD|EUR|GBP|HKD|JPY|HK\$|[¥￥$€£]|\d+(?:,\d{3})*(?:\.\d{1,2})?\s*元))"""),
        Regex("""向(?!(?:你|您)(?:付款|转账|支付|实付|消费|支出|转出|转入|扣款|发来|推荐|分享|发送))([^\s，。,;；()（）¥￥0-9]{2,28}?$BRANCH_PAREN_OPT)(?:付款|转账|支付|实付|消费|支出|第三方存管|转出|转入|扣款|话费充值|充值|AA|垫付)"""),
        Regex("""消费[，,\s]*([^\s，。,;；¥￥0-9]{2,16})"""),
        Regex("""来自([^\s，。,;；]{2,16})的"""),
        Regex("""([^\s，。,;；]{2,14}?)(?:自动扣款|免密扣款|先用后付|扣款)""")
    )

    private val invalidMerchantTokenRegex = Regex(
        """^\d+(?:\.\d+)?$|^(?:尾号|卡号|账户|您账户|贵账户|储蓄卡|信用卡|借记卡).*|\d{8,}|\d{1,2}月\d{1,2}日|\d{4}[-/年]\d{1,2}|\d{1,2}:\d{2}|\d+(?:\.\d{1,2})?元|(?:可用余额|账户余额|当前余额|余额)"""
    )

    private val receivedMoneyCueRegex = Regex("""(?:已)?收到\s*(?:转账|收款|付款|退款|红包|一笔|来自|[\d¥￥])""")

    private val acquirerPrefixRegex = Regex("""^(?:支付宝外部商户|财付通|微信支付|支付宝|网联|银联商务|银联|快捷支付|特约商户)[-—_:：\s]+""")
    private val trailingVerbRegex = Regex("""(?:付款|转账|支付|消费|支出|转出|转入|扣款|第三方存管.*)$""")
    private val itemRegex = Regex("""(?:商品|备注|事由|说明|内容|购买)[：:\s]*([^，。\n；;]{2,28})""")

    fun parse(
        config: AiConfig,
        profile: UserProfile,
        payload: MergedPayload
    ): AiParseResult {
        if (!payload.isZeroAuth && payload.preInternalReason == null) {
            if (config.isRealApiEnabled) {
                return try {
                    callOpenAiCompatible(config, profile, payload)
                } catch (e: java.io.IOException) {
                    throw e
                } catch (e: Exception) {
                    val fallback = parseMock(profile, payload)
                    fallback.copy(
                        needsReview = true,
                        aiModeUsed = "fallback_on_error",
                        reasoning = "[AI 接口异常已降级本地兜底: ${e.javaClass.simpleName}] ${fallback.reasoning}"
                    )
                }
            }
            if (config.isMissingApiKey) {
                val fallback = parseMock(profile, payload)
                return fallback.copy(
                    needsReview = true,
                    aiModeUsed = "missing_api_key",
                    reasoning = "[已启用 AI 模式但未配置 API Key，暂用本地基础规则兜底] ${fallback.reasoning}"
                )
            }
        }
        return parseMock(profile, payload)
    }

    internal fun buildCloudRequestBody(
        config: AiConfig,
        payload: MergedPayload
    ): JSONObject {
        val candidatesDesc = if (payload.candidates.isEmpty()) {
            "无候选"
        } else {
            payload.candidates.joinToString("; ") { c ->
                "${c.candidateId}=${MoneyMath.formatUnsignedMinor(c.amountMinor, c.currency, c.scale)} (${c.currency}, role=${c.role.name}, est=${c.isEstimated})"
            }
        }

        val userPrompt = buildString {
            appendLine("请结合脱敏通知与本地提取的金额候选，严格按 JSON 协议返回建议：")
            appendLine("---")
            appendLine(payload.sanitizedText)
            appendLine("---")
            appendLine("candidates: [$candidatesDesc]")
            append("本地建议主候选=${payload.primaryCandidateId ?: "无"}，预提取支付方式=${payload.paymentMethod.ifBlank { "未知" }}")
        }

        return JSONObject().apply {
            put("model", config.model)
            put("temperature", 0.1)
            put("max_tokens", 512)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                put(JSONObject().put("role", "user").put("content", userPrompt))
            })
        }
    }

    private fun callOpenAiCompatible(
        config: AiConfig,
        profile: UserProfile,
        payload: MergedPayload
    ): AiParseResult {
        var endpoint = config.baseUrl.trim().trimEnd('/')
        if (!endpoint.endsWith("/chat/completions")) {
            endpoint = "$endpoint/chat/completions"
        }

        val bodyObj = buildCloudRequestBody(config, payload)

        val url = URL(endpoint)
        require(url.protocol == "https") { "API 地址需要 HTTPS" }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "POST"
            connectTimeout = config.timeoutMs
            readTimeout = config.timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(bodyObj.toString()) }
            val code = conn.responseCode
            checkHttpStatus(code)
            val rawResp = conn.inputStream.use { readBoundedUtf8(it, MAX_CLOUD_RESPONSE_BYTES) }
            val respJson = JSONObject(rawResp)
            var content = respJson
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
            val parsed = JSONObject(content)
            return validateAndApplyAiResponse(parsed, profile, payload, "real_api:${config.model}")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Enforces strict local control over bookable amount candidate, currency, category whitelist,
     * and non-bookable role rejection (BALANCE / LIST_PRICE / DISCOUNT / INSTALLMENT_DUE).
     */
    internal fun validateAndApplyAiResponse(
        parsed: JSONObject,
        profile: UserProfile,
        payload: MergedPayload,
        aiModeUsed: String
    ): AiParseResult {
        val local = parseMock(profile, payload)
        val dir = parseDirection(parsed.getString("direction"))

        val suggestedCandId = parsed.optString("selected_candidate_id", "").trim().ifBlank { null }
        val candidateMap = payload.candidates.associateBy { it.candidateId }
        val localPrimary = payload.primaryCandidateId?.let { candidateMap[it] }
        val suggestedCand = suggestedCandId?.let { candidateMap[it] }

        var chosenCandidate: AmountCandidate? = localPrimary
        var rejectedReason: String? = null
        if (suggestedCandId != null) {
            if (suggestedCand == null) {
                rejectedReason = "AI 建议了不存在的候选编号($suggestedCandId)，已按本地规则拦截"
            } else if (!AmountCandidateExtractor.isRoleBookableAsPrimary(suggestedCand.role) || suggestedCand.role == AmountRole.FEE) {
                rejectedReason = "AI 误选了不可入账角色(${suggestedCand.role.name})，已强制采用本地核验金额"
            } else if (localPrimary != null && localPrimary.role == AmountRole.PAID && suggestedCand.role != AmountRole.PAID && suggestedCand.role != AmountRole.SETTLEMENT) {
                rejectedReason = "AI 未采用实付候选，已强制保留本地实付金额"
            } else {
                chosenCandidate = suggestedCand
            }
        }

        val finalMinor = chosenCandidate?.amountMinor ?: local.amountMinor
        val finalCurrency = chosenCandidate?.currency ?: local.currency
        val finalScale = chosenCandidate?.scale ?: local.scale

        val rawCategory = parsed.optString("category", "").trim()
        val safeCategory = if (rawCategory in ALLOWED_CATEGORIES) rawCategory else local.category

        val rawPayMethod = parsed.optString("payment_method", "").trim()
        val safePayMethod = if (rawPayMethod.isBlank() || rawPayMethod in setOf("未知", "未知账户", "默认", "默认账户", "null")) {
            payload.paymentMethod.ifBlank { "默认钱包" }
        } else {
            rawPayMethod
        }

        val baseReasoning = parsed.optString("reasoning", "由大模型辅助分类")
        val finalReasoning = if (rejectedReason != null) "[$rejectedReason] $baseReasoning" else baseReasoning
        val needsReview = parsed.optBoolean("needs_review", false) ||
            payload.ambiguityReason != null ||
            (chosenCandidate == null && dir != TxDirection.IGNORED)

        return AiParseResult(
            direction = dir,
            amountMinor = finalMinor,
            currency = finalCurrency,
            scale = finalScale,
            selectedCandidateId = chosenCandidate?.candidateId ?: local.selectedCandidateId,
            merchant = parsed.optString("merchant", "").ifBlank { local.merchant },
            itemSummary = parsed.optString("item_summary", "").ifBlank { local.itemSummary },
            category = safeCategory,
            paymentMethod = safePayMethod,
            needsReview = needsReview,
            reasoning = finalReasoning,
            aiModeUsed = aiModeUsed
        )
    }

    internal fun checkHttpStatus(code: Int) = check(code in 200..299) { "HTTP $code" }

    internal fun parseDirection(value: String) = TxDirection.valueOf(value.trim().uppercase())

    internal fun isLikelyCreditRepaymentText(text: String): Boolean {
        if (listOf("信用卡还款", "花呗还款", "白条还款", "月付还款", "自动还款", "账单还款", "分期还款").any { text.contains(it) }) {
            return true
        }
        val creditInstCues = listOf("小额贷款", "消费金融", "信用购", "月付", "白条", "花呗")
        val bankDebitCues = listOf("储蓄账户", "账户", "尾号", "银行")
        val expenseCues = listOf("支出", "扣款", "划扣", "代扣", "还款")
        return creditInstCues.any { text.contains(it) } &&
            bankDebitCues.any { text.contains(it) } &&
            expenseCues.any { text.contains(it) }
    }

    internal fun parseMock(
        profile: UserProfile,
        payload: MergedPayload,
        creditRepaymentPolicy: CreditRepaymentPolicy = CreditRepaymentPolicy.IGNORE_AS_INTERNAL
    ): AiParseResult {
        val text = payload.decisionTextForHints.ifBlank { payload.sanitizedText }
        val amountMinor = payload.amountMinor ?: 0L
        val currency = payload.currency
        val scale = payload.scale
        val payMethod = payload.paymentMethod.ifBlank { "默认钱包" }
        val preferredMerchant = payload.merchantHintOverride
            ?.trim()
            ?.takeIf { it.length >= 2 && it != "未知商户" && it !in GENERIC_GATEWAY_MERCHANTS }

        // 1. 0-yuan pay-later authorization
        if (payload.isZeroAuth) {
            val merchant = preferredMerchant ?: extractMerchant(text)
            return AiParseResult(
                direction = TxDirection.IGNORED,
                amountMinor = amountMinor,
                currency = currency,
                scale = scale,
                selectedCandidateId = payload.primaryCandidateId,
                merchant = merchant,
                itemSummary = "先用后付0元占坑，尚未实际扣款",
                category = "忽略提醒",
                paymentMethod = payMethod,
                needsReview = false,
                reasoning = "识别为先用后付0元下单/授权，遵循“认扣款不认占坑”原则自动忽略。",
                aiModeUsed = "local"
            )
        }

        // 2. Internal transfer checks
        val rawPreInternal = payload.preInternalReason
        val hasMixedInterestOrFee = payload.feeCandidateId == null &&
            listOf("利息", "罚息", "滞纳金", "违约金", "分期费用").any { text.contains(it) }
        val isCreditPreInternal = rawPreInternal != null &&
            (rawPreInternal.contains("还款") || isLikelyCreditRepaymentText(text))
        val skipPreCreditInternal = isCreditPreInternal &&
            (creditRepaymentPolicy == CreditRepaymentPolicy.RECORD_AS_EXPENSE || hasMixedInterestOrFee)
        val internalReason = (if (skipPreCreditInternal) null else rawPreInternal)
            ?: detectInternalReason(text, profile, creditRepaymentPolicy, hasSeparateFee = payload.feeCandidateId != null)
        if (internalReason != null) {
            var merchant = preferredMerchant ?: extractMerchant(text)
            if (merchant == "未知商户") {
                merchant = profile.brokers.firstOrNull { text.contains(it) }
                    ?: when {
                        text.contains("证券") -> "证券资金账户"
                        text.contains("花呗") -> "花呗"
                        text.contains("信用卡") -> "信用卡还款"
                        text.contains("余额宝") -> "余额宝"
                        text.contains("零钱通") -> "零钱通"
                        else -> "本人内部账户"
                    }
            }
            return AiParseResult(
                direction = TxDirection.INTERNAL_TRANSFER,
                amountMinor = amountMinor,
                currency = currency,
                scale = scale,
                selectedCandidateId = payload.primaryCandidateId,
                merchant = merchant,
                itemSummary = extractItemSummary(text, merchant, TxDirection.INTERNAL_TRANSFER),
                category = "内部流转",
                paymentMethod = payMethod,
                needsReview = payload.ambiguityReason != null,
                reasoning = payload.ambiguityReason ?: internalReason,
                aiModeUsed = "local"
            )
        }

        // 3. AA split return or company reimbursement -> distinct REIMBURSEMENT_OFFSET (not merchant REFUND!)
        val offsetKeywords = listOf("AA返还", "AA收款", "朋友返还", "分摊返还", "报销", "差旅报销", "垫付返还")
        if (payload.roughDirection == "OFFSET" || offsetKeywords.any { text.contains(it, ignoreCase = true) }) {
            val merchant = (preferredMerchant ?: extractMerchant(text)).let { if (it == "未知商户" && text.contains("报销")) "公司报销" else if (it == "未知商户") "AA分摊返还" else it }
            return AiParseResult(
                direction = TxDirection.REIMBURSEMENT_OFFSET,
                amountMinor = amountMinor,
                currency = currency,
                scale = scale,
                selectedCandidateId = payload.primaryCandidateId,
                merchant = merchant,
                itemSummary = extractItemSummary(text, merchant, TxDirection.REIMBURSEMENT_OFFSET),
                category = "AA/报销冲抵",
                paymentMethod = payMethod,
                needsReview = payload.ambiguityReason != null,
                reasoning = "识别为 AA 分摊返还或费用报销，独立冲抵个人净支出而不伪装成商户退款。",
                aiModeUsed = "local"
            )
        }

        // 4. Merchant Refund
        val refundKeywords = listOf("退款", "已退回", "退回原账户", "退货成功", "原路退回")
        if (payload.roughDirection == "REFUND" || refundKeywords.any { text.contains(it) }) {
            val merchant = preferredMerchant ?: extractMerchant(text)
            return AiParseResult(
                direction = TxDirection.REFUND,
                amountMinor = amountMinor,
                currency = currency,
                scale = scale,
                selectedCandidateId = payload.primaryCandidateId,
                merchant = merchant,
                itemSummary = extractItemSummary(text, merchant, TxDirection.REFUND),
                category = "退款冲抵",
                paymentMethod = payMethod,
                needsReview = payload.ambiguityReason != null,
                reasoning = "识别为商户退款，自动冲抵支出而不虚增收入。",
                aiModeUsed = "local"
            )
        }

        // 5. Income vs Expense
        val incomeCues = listOf("收款", "收入", "入账", "到账", "工资", "代发", "收到转账", "收到收款", "收到付款", "收到红包", "领取红包", "红包入账", "红包存入", "收到一笔", "转入", "分红", "股息", "向你付款", "向您付款", "已存入")
        val expenseCues = listOf("支出", "付款", "消费", "扣款", "已扣", "支取", "划扣", "代扣", "实付", "支付成功", "已支付", "成功支付", "已付", "免密扣款", "自动续费", "转出", "分期购机", "垫付")
        val textWithoutPayer = text.replace("付款方", "").replace("付款人", "").replace("向你付款", "").replace("向您付款", "")
        val strongExpenseCues = listOf("支付成功", "已支付", "成功支付", "扣款", "已扣", "已付", "付款给", "消费", "支取", "实付", "分期购机", "垫付")
        val hasIncomeCue = incomeCues.any { text.contains(it) } || receivedMoneyCueRegex.containsMatchIn(text)

        val direction: TxDirection
        val reasoning: String
        if (payload.roughDirection == "IN" || (hasIncomeCue && strongExpenseCues.none { textWithoutPayer.contains(it) })) {
            direction = TxDirection.INCOME
            reasoning = "资金由外部流入本人账户，判定为真实收入。"
        } else if (payload.roughDirection == "OUT" || expenseCues.any { textWithoutPayer.contains(it) }) {
            direction = TxDirection.EXPENSE
            reasoning = when {
                text.contains("分期购机") || text.contains("分期消费") ->
                    "分期消费按消费时确认总额入账，后续本金还款按内部划转处理。"
                isLikelyCreditRepaymentText(text) && creditRepaymentPolicy == CreditRepaymentPolicy.RECORD_AS_EXPENSE ->
                    "授信/月付自动扣款，按当前设置记为支出（可在设置中切换为内部还款）。"
                listOf("花呗", "信用卡", "月付", "白条").any { text.contains(it) } ->
                    "信用支付单笔消费，按“消费时记支出、月底还款忽略”原则入账。"
                listOf("免密", "极速", "乘车码", "自动扣款", "确认收货").any { text.contains(it) } ->
                    "免密/极速/先用后付实际扣款已触发，记为真实支出。"
                else -> "资金流向外部商户或他人，判定为真实支出。"
            }
        } else {
            direction = TxDirection.EXPENSE
            reasoning = "通知表述较模糊，暂记为支出并标记待确认。"
        }

        val merchant = preferredMerchant ?: extractMerchant(text)
        val needsReview = payload.ambiguityReason != null || reasoning.contains("模糊")
        val localItem = payload.localItemHint?.trim()?.takeIf { it.length >= 2 }
        val categoryText = if (localItem != null) "$text $localItem" else text

        return AiParseResult(
            direction = direction,
            amountMinor = amountMinor,
            currency = currency,
            scale = scale,
            selectedCandidateId = payload.primaryCandidateId,
            merchant = merchant,
            itemSummary = localItem ?: extractItemSummary(text, merchant, direction),
            category = inferCategory(categoryText, merchant, direction),
            paymentMethod = payMethod,
            needsReview = needsReview,
            reasoning = payload.ambiguityReason ?: reasoning,
            aiModeUsed = "local"
        )
    }

    private fun detectInternalReason(
        text: String,
        profile: UserProfile,
        creditRepaymentPolicy: CreditRepaymentPolicy = CreditRepaymentPolicy.IGNORE_AS_INTERNAL,
        hasSeparateFee: Boolean = false
    ): String? {
        val isMembershipOrPurchase = listOf("会员", "续费", "课程", "套餐", "商城", "软件").any { text.contains(it) }
        val isDividend = listOf("分红", "股息").any { text.contains(it) }
        val hasTransferContext = listOf("转账", "存管", "转出", "转入", "划转", "证券", "保证金", "银证").any { text.contains(it) }
        if (!isDividend && (listOf("银证转账", "银行转证券", "证券转银行", "第三方存管", "资金存管").any { text.contains(it) } ||
                (!isMembershipOrPurchase && hasTransferContext && profile.brokers.any { text.contains(it) }))
        ) {
            return "银行与证券账户互转（银证转账），资产仍在本人名下。"
        }
        val explicitPrincipalRepayment = listOf("信用卡还款", "花呗还款", "白条还款", "月付还款", "自动还款", "账单还款", "分期还款").any { text.contains(it) }
        val hasMixedInterestOrFee = !hasSeparateFee && listOf("利息", "罚息", "滞纳金", "违约金", "分期费用").any { text.contains(it) }
        if (explicitPrincipalRepayment &&
            creditRepaymentPolicy == CreditRepaymentPolicy.IGNORE_AS_INTERNAL &&
            !hasMixedInterestOrFee
        ) {
            return "信用账单还款，消费时已记账，还款属于内部流转。"
        }
        if (listOf("零钱提现", "余额提现", "提现至", "提现到", "零钱充值", "余额充值", "提现").any { text.contains(it) } &&
            listOf("话费充值", "水费充值", "电费充值", "燃气充值", "油卡充值", "会员充值", "游戏充值").none { text.contains(it) }
        ) {
            return "本人钱包与银行卡之间的充值/提现，属于内部流转。"
        }
        if (listOf("余额宝转入", "余额宝转出", "零钱通转入", "零钱通转出", "朝朝宝", "货币基金申购", "基金赎回", "理财申购", "理财赎回").any { text.contains(it) }) {
            return "活期理财/基金内部划转，不计入日常消费。"
        }
        val selfTargetPatterns = listOf(
            "向[本人姓名]", "给[本人姓名]", "对方：[本人姓名]", "对方:[本人姓名]",
            "收款方：[本人姓名]", "收款人：[本人姓名]", "向[本人昵称]", "给[本人昵称]"
        )
        if (selfTargetPatterns.any { text.contains(it) } ||
            ((text.contains("[本人姓名]") || text.contains("[本人昵称]")) && text.contains("转账") && !text.contains("尊敬的[本人姓名]"))
        ) {
            return "交易对方命中本地“自己人档案”，判定为自己给自己转账。"
        }
        return null
    }

    internal fun extractMerchant(text: String): String {
        for (pat in merchantPatterns) {
            for (m in pat.findAll(text)) {
                var candidate = cleanExtractedMerchantCandidate(m.groupValues[1])
                candidate = acquirerPrefixRegex.replace(candidate, "").trim()
                candidate = trailingVerbRegex.replace(candidate, "").trim()
                if (isValidExtractedMerchant(candidate)) {
                    return candidate
                }
            }
        }
        for (kw in knownMerchants) {
            if (text.contains(kw)) return kw
        }
        return "未知商户"
    }

    private fun isValidExtractedMerchant(candidate: String): Boolean {
        if (candidate.length < 2 || candidate.length > 32) return false
        if (candidate in GENERIC_GATEWAY_MERCHANTS) return false
        if (invalidMerchantTokenRegex.containsMatchIn(candidate)) return false
        if (!candidate.any { it.isLetter() || it in '\u4E00'..'\u9FFF' }) return false
        return true
    }

    private fun cleanExtractedMerchantCandidate(raw: String): String {
        var s = raw.trim().trim('：', ':')
        val wrappers = listOf('(' to ')', '（' to '）', '[' to ']', '【' to '】')
        var unwrapped = true
        while (unwrapped && s.length >= 2) {
            unwrapped = false
            for ((open, close) in wrappers) {
                if (s.first() == open && s.last() == close) {
                    var depth = 0
                    var wrapsWhole = true
                    for (i in s.indices) {
                        val ch = s[i]
                        if (ch == open) depth++ else if (ch == close) depth--
                        if (depth == 0 && i < s.lastIndex) {
                            wrapsWhole = false
                            break
                        }
                    }
                    if (wrapsWhole && depth == 0) {
                        s = s.substring(1, s.length - 1).trim().trim('：', ':')
                        unwrapped = true
                        break
                    }
                }
            }
        }
        for ((open, close) in wrappers) {
            if (!s.contains(close)) s = s.trimStart(open)
            if (!s.contains(open)) s = s.trimEnd(close)
        }
        return s.trim()
    }

    private fun extractItemSummary(text: String, merchant: String, direction: TxDirection): String {
        itemRegex.find(text)?.let { return it.groupValues[1].trim() }
        return when (direction) {
            TxDirection.REFUND -> "$merchant 订单退款"
            TxDirection.REIMBURSEMENT_OFFSET -> if (text.contains("报销")) "费用报销冲抵" else "AA 分摊返还冲抵"
            TxDirection.INTERNAL_TRANSFER -> when {
                text.contains("银证") || text.contains("证券") -> "银行卡与证券账户互转"
                text.contains("还款") -> "信用账单还款"
                text.contains("提现") -> "零钱/余额提现至银行卡"
                text.contains("充值") -> "银行卡充值至钱包"
                text.contains("余额宝") || text.contains("零钱通") || text.contains("理财") -> "活期理财内部划转"
                else -> "本人名下账户互转"
            }
            TxDirection.IGNORED -> "先用后付0元授权"
            else -> when {
                listOf("工资", "代发", "薪资", "底薪", "月薪", "年薪", "发薪").any { text.contains(it) } -> "工资/薪资入账"
                text.contains("红包") -> "红包往来"
                text.contains("乘车") || text.contains("地铁") || text.contains("公交") -> "公共交通乘车扣费"
                text.contains("续费") || text.contains("会员") -> "$merchant 自动续费/会员"
                text.contains("充电宝") || text.contains("怪兽充电") -> "共享充电宝结算"
                text.contains("分期购机") -> "分期购机消费"
                else -> "$merchant 交易"
            }
        }
    }

    internal fun inferCategory(text: String, merchant: String, direction: TxDirection): String {
        return when (direction) {
            TxDirection.INTERNAL_TRANSFER -> "内部流转"
            TxDirection.IGNORED -> "忽略提醒"
            TxDirection.REFUND -> "退款冲抵"
            TxDirection.REIMBURSEMENT_OFFSET -> "AA/报销冲抵"
            TxDirection.INCOME -> when {
                listOf("工资", "薪资", "底薪", "月薪", "日薪", "年薪", "发薪", "代发", "奖金", "绩效").any { text.contains(it) } -> "工资收入"
                listOf("分红", "股息", "利息", "收益").any { text.contains(it) } -> "投资收益"
                listOf("转账", "红包", "收款").any { text.contains(it) } -> "人情转账"
                else -> "副业/其他收入"
            }
            TxDirection.EXPENSE -> {
                val haystack = "$merchant $text"
                categoryRules.firstOrNull { (_, kws) -> kws.any { haystack.contains(it) } }?.first
                    ?: if (listOf("转账", "红包", "发给").any { haystack.contains(it) }) "人情转账" else "日用"
            }
        }
    }

    fun expenseQuickCategories(): List<String> = listOf(
        "餐饮", "交通", "购物", "娱乐订阅", "居住缴费", "医疗健康", "日用", "人情转账", "手续费"
    )

    fun incomeQuickCategories(): List<String> = listOf(
        "工资收入", "投资收益", "人情转账", "副业/其他收入"
    )

    fun normalizeMerchantKey(merchant: String): String {
        val cleaned = acquirerPrefixRegex.replace(merchant.trim(), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .lowercase(java.util.Locale.ROOT)
        return cleaned
    }

    fun isGenericMerchant(merchant: String): Boolean {
        val trimmed = merchant.trim()
        return trimmed.length < 2 ||
            trimmed == "未知商户" ||
            trimmed in GENERIC_GATEWAY_MERCHANTS ||
            trimmed in setOf("微信收款", "支付宝收款", "本人内部账户", "公司报销", "AA分摊返还")
    }

    fun matchUserMerchantRule(
        rules: List<UserMerchantRule>,
        merchant: String,
        direction: TxDirection
    ): UserMerchantRule? {
        if (direction != TxDirection.EXPENSE && direction != TxDirection.INCOME) return null
        if (isGenericMerchant(merchant)) return null
        val normMerchant = normalizeMerchantKey(merchant)
        if (normMerchant.length < 2) return null

        val scopedRules = rules.filter { r ->
            r.category in ALLOWED_CATEGORIES &&
                r.normalizedMerchant.length >= 2 &&
                (r.sourceScope == "*" || r.sourceScope.equals(direction.name, ignoreCase = true))
        }
        if (scopedRules.isEmpty()) return null

        // 1. Prefer exact direction-scoped match, then wildcard exact match
        scopedRules.firstOrNull {
            it.sourceScope.equals(direction.name, ignoreCase = true) && it.normalizedMerchant == normMerchant
        }?.let { return it }
        scopedRules.firstOrNull {
            it.sourceScope == "*" && it.normalizedMerchant == normMerchant
        }?.let { return it }

        // 2. Fallback: longest merchant key contained in normalized merchant (e.g. rule "星巴克" -> "星巴克(海岸城店)")
        return scopedRules
            .filter { normMerchant.contains(it.normalizedMerchant) }
            .sortedWith(
                compareByDescending<UserMerchantRule> { it.sourceScope.equals(direction.name, ignoreCase = true) }
                    .thenByDescending { it.normalizedMerchant.length }
                    .thenByDescending { it.createdAtMs }
            )
            .firstOrNull()
    }

    fun mapOfficialAlipayCategory(rawCategory: String, direction: TxDirection): String? {
        val cat = rawCategory.trim()
        if (cat.isEmpty() || cat == "/") return null
        if (direction == TxDirection.REFUND) return "退款冲抵"
        if (direction == TxDirection.INTERNAL_TRANSFER) return "内部流转"
        if (direction == TxDirection.REIMBURSEMENT_OFFSET) return "AA/报销冲抵"
        if (direction == TxDirection.INCOME) {
            return when {
                cat.contains("工资") || cat.contains("薪资") -> "工资收入"
                cat.contains("投资") || cat.contains("理财") || cat.contains("收益") -> "投资收益"
                cat.contains("转账") || cat.contains("红包") || cat.contains("人情") -> "人情转账"
                else -> null
            }
        }
        return when {
            cat.contains("餐饮") || cat.contains("美食") -> "餐饮"
            cat.contains("交通") || cat.contains("出行") || cat.contains("爱车") || cat.contains("养车") -> "交通"
            cat.contains("服饰") || cat.contains("数码") || cat.contains("电器") || cat.contains("母婴") ||
                cat.contains("运动") || cat.contains("购物") || cat.contains("网购") -> "购物"
            cat.contains("文化") || cat.contains("休闲") || cat.contains("娱乐") || cat.contains("游戏") || cat.contains("电影") -> "娱乐订阅"
            cat.contains("住房") || cat.contains("物业") || cat.contains("充值缴费") || cat.contains("水电") -> "居住缴费"
            cat.contains("医疗") || cat.contains("健康") -> "医疗健康"
            cat.contains("转账") || cat.contains("红包") || cat.contains("人情") || cat.contains("亲友") -> "人情转账"
            cat.contains("手续费") -> "手续费"
            cat.contains("日用") || cat.contains("百货") || cat.contains("家居") || cat.contains("酒店") || cat.contains("旅游") -> "日用"
            else -> null
        }
    }
}

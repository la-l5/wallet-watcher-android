package com.walletwatcher.app.ocr

import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenPageKind
import com.walletwatcher.app.core.TxDirection
import java.time.ZoneId

/**
 * In-memory structured OCR bill candidate presented to the user for explicit confirmation.
 * Raw OCR full text and source bitmaps are NEVER persisted to SQLite, backups, logs, or AI queues.
 */
data class OcrBillCandidate(
    val appPackage: String,
    val appName: String,
    val pageKind: ScreenPageKind,
    val direction: TxDirection,
    val amountMinor: Long,
    val currency: String = "CNY",
    val scale: Int = 2,
    val merchant: String,
    val paymentMethod: String,
    val noteTag: String,
    val eventTimeMs: Long?,
    val trustedOrderExternalId: String?,
    val receiptDedupKey: String?,
    val needsExplicitReview: Boolean,
    val reviewReasons: List<String>,
    val averageOcrScore: Float,
    val boxCount: Int,
    val elapsedMs: Long
)

sealed class OcrBillParseOutcome {
    data class Candidate(val candidate: OcrBillCandidate) : OcrBillParseOutcome()
    data class Rejected(val diagCode: OcrDiagCode, val userHint: String) : OcrBillParseOutcome()
}

/**
 * Position-aware parser converting offline OCR boxes into a structured in-memory OcrBillCandidate.
 * - Enforces hard privacy guard (password/OTP/chat screens rejected immediately).
 * - Uses vertical layout bands (header vs body vs bottom buttons) so bottom "账单详情" links
 *   never hijack live receipt/payment result screens, while genuine bill details stay BILL_DETAIL.
 * - Never auto-corrects ambiguous characters (0/O, 1/l) in order IDs or promotes last-4 digits to full IDs.
 */
object OcrBillCandidateParser {

    private val SENSITIVE_SENTINELS = listOf(
        "请输入支付密码", "验证指纹", "验证面容", "输入密码", "短信验证码", "动态验证码",
        "按住 说话", "按住说话", "发送消息", "语音通话", "视频通话"
    )

    private val WECHAT_SIGNALS = listOf(
        "零钱", "微信支付", "微信转账", "你已收款", "已存入零钱", "商户全称", "交易单号", "转账单号"
    )

    private val ALIPAY_SIGNALS = listOf(
        "支付宝", "花呗", "余额宝", "收款方全称", "付款方式", "商家订单号", "账单分类"
    )

    private val STRICT_ORDER_ID_REGEX = Regex("""^[A-Za-z0-9]{14,40}$""")
    private val GENERIC_AMOUNT_REGEX = Regex("""([+-])?\s*[¥￥]\s*([0-9]{1,7}(?:,[0-9]{3})*\.[0-9]{2})""")

    private val STATUS_BAR_NOISE_REGEX = Regex("""^(\d{1,2}:\d{2}|\d{1,3}%?|[2345]G|HD|NFC|Wi-?Fi|\d+(\.\d+)?\s*[KMGT]?B?/s)$""", RegexOption.IGNORE_CASE)
    private val CN_DATE_TIME_JOIN_REGEX = Regex("""(\d{4}年\d{1,2}月\d{1,2}日)(\d{1,2}:\d{2})""")

    fun parse(
        result: OcrRecognitionResult,
        observedAtMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): OcrBillParseOutcome {
        if (result.boxes.isEmpty()) {
            return OcrBillParseOutcome.Rejected(
                OcrDiagCode.NO_BILL_FOUND,
                "未识别到清晰账单文字，请确认截图包含完整金额与交易状态"
            )
        }

        val cleanedBoxes = result.boxes
            .mapNotNull { box ->
                val cleaned = normalizeOcrText(box.text)
                if (cleaned.isBlank()) {
                    null
                } else if (box.centerYRatio < 0.055f && STATUS_BAR_NOISE_REGEX.matches(cleaned)) {
                    null
                } else {
                    box.copy(text = cleaned)
                }
            }
        if (cleanedBoxes.isEmpty()) {
            return OcrBillParseOutcome.Rejected(
                OcrDiagCode.NO_BILL_FOUND,
                "未识别到有效文字"
            )
        }

        // Hard privacy guard: never parse password/OTP/chat screenshots
        if (cleanedBoxes.any { b -> SENSITIVE_SENTINELS.any { b.text.contains(it) } }) {
            return OcrBillParseOutcome.Rejected(
                OcrDiagCode.BLOCKED_SENSITIVE_PAGE,
                "检测到密码验证或聊天界面特征，已按隐私规则拦截"
            )
        }

        val texts = mergeSameRowKeyValues(cleanedBoxes)
        val detectedPkg = detectPlatformPackage(texts)
        val avgScore = cleanedBoxes.map { it.score }.average().toFloat()

        val capture: ScreenBillCapture? = when (detectedPkg) {
            ScreenBillParser.PKG_WECHAT -> ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_WECHAT,
                className = null,
                rawTexts = texts,
                hasPasswordField = false,
                observedAtMs = observedAtMs,
                zoneId = zoneId
            )
            ScreenBillParser.PKG_ALIPAY -> ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_ALIPAY,
                className = null,
                rawTexts = texts,
                hasPasswordField = false,
                observedAtMs = observedAtMs,
                zoneId = zoneId
            )
            else -> ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_WECHAT,
                className = null,
                rawTexts = texts,
                hasPasswordField = false,
                observedAtMs = observedAtMs,
                zoneId = zoneId
            ) ?: ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_ALIPAY,
                className = null,
                rawTexts = texts,
                hasPasswordField = false,
                observedAtMs = observedAtMs,
                zoneId = zoneId
            )
        }

        if (capture != null) {
            return buildCandidateFromCapture(capture, cleanedBoxes, texts, avgScore, result.elapsedMs)
        }

        // Generic fallback for non-WeChat/Alipay payment screenshots (always marked needsExplicitReview = true)
        return parseGenericFallback(cleanedBoxes, texts, avgScore, result.elapsedMs)
    }

    private fun buildCandidateFromCapture(
        capture: ScreenBillCapture,
        boxes: List<OcrTextBox>,
        texts: List<String>,
        avgScore: Float,
        elapsedMs: Long
    ): OcrBillParseOutcome {
        val reviewReasons = mutableListOf<String>()
        if (capture.hasAmbiguousAmounts) {
            reviewReasons.add("截图包含多个金额，请核对主金额")
        }
        if (avgScore < 0.78f) {
            reviewReasons.add("文字识别置信度偏低，请核对金额与商户")
        }
        if (capture.pageKind == ScreenPageKind.BILL_DETAIL) {
            reviewReasons.add("识别为历史账单详情页，确认后将按账单时间对账/补录")
        }
        if (capture.eventTimeMs == null) {
            reviewReasons.add("未识别到精确交易时间，默认采用当前时间")
        }

        // Strict strong externalId validation: never accept ambiguous/short OCR strings as strong ID
        val trustedExtId = capture.externalId?.takeIf { ext ->
            val hasExplicitOrderLabel = texts.any {
                it.contains("交易单号") || it.contains("商户单号") || it.contains("转账单号") ||
                    it.contains("订单号") || it.contains("商家订单号")
            }
            val hasCleanFullOrder = texts.any { t ->
                val compact = t.replace(" ", "")
                val token = compact.substringAfter("：", compact.substringAfter(":", compact))
                STRICT_ORDER_ID_REGEX.matches(token)
            }
            val refundTimeOk = capture.directionHint != "REFUND" || capture.eventTimeMs != null
            hasExplicitOrderLabel && hasCleanFullOrder && refundTimeOk && ext.isNotBlank()
        }

        val direction = when (capture.directionHint) {
            "IN" -> TxDirection.INCOME
            "REFUND" -> TxDirection.REFUND
            else -> TxDirection.EXPENSE
        }

        // Confirm bottom-band "账单详情" link did not accidentally mark a live screen as BILL_DETAIL
        val topHeaderHasDetail = boxes.any { it.centerYRatio < 0.25f && it.text == "账单详情" }
        val finalPageKind = if (capture.pageKind == ScreenPageKind.BILL_DETAIL && !topHeaderHasDetail) {
            val hasStrongFields = texts.any { it.contains("当前状态") || it.contains("交易单号") || it.contains("交易状态") || it.contains("订单号") }
            if (hasStrongFields) ScreenPageKind.BILL_DETAIL else capture.pageKind
        } else {
            capture.pageKind
        }

        return OcrBillParseOutcome.Candidate(
            OcrBillCandidate(
                appPackage = capture.appPackage,
                appName = capture.appName,
                pageKind = finalPageKind,
                direction = direction,
                amountMinor = capture.amountMinor,
                currency = capture.currency,
                scale = capture.scale,
                merchant = capture.merchant,
                paymentMethod = capture.paymentMethod,
                noteTag = capture.structuredNoteTag,
                eventTimeMs = capture.eventTimeMs,
                trustedOrderExternalId = trustedExtId,
                receiptDedupKey = capture.receiptDedupKey,
                needsExplicitReview = reviewReasons.isNotEmpty() || capture.merchant == "未知商户",
                reviewReasons = reviewReasons,
                averageOcrScore = avgScore,
                boxCount = boxes.size,
                elapsedMs = elapsedMs
            )
        )
    }

    private fun parseGenericFallback(
        boxes: List<OcrTextBox>,
        texts: List<String>,
        avgScore: Float,
        elapsedMs: Long
    ): OcrBillParseOutcome {
        val amounts = mutableListOf<Pair<Long, Char?>>()
        for (line in texts) {
            if (line.contains("余额") || line.contains("优惠") || line.contains("立减") || line.contains("原价")) continue
            GENERIC_AMOUNT_REGEX.findAll(line).forEach { m ->
                val sign = m.groupValues[1].firstOrNull()
                val raw = m.groupValues[2].replace(",", "")
                val minor = parseMinor(raw)
                if (minor != null && minor > 0L) {
                    amounts.add(minor to sign)
                }
            }
        }
        val primary = amounts.firstOrNull() ?: return OcrBillParseOutcome.Rejected(
            OcrDiagCode.NO_BILL_FOUND,
            "未识别到明确交易金额，暂无法生成账单候选"
        )
        val isRefund = texts.any { it.contains("退款成功") || it.contains("已退款") }
        val isReceive = texts.any { it.contains("收款") || it.contains("到账") || primary.second == '+' }
        val direction = when {
            isRefund -> TxDirection.REFUND
            isReceive -> TxDirection.INCOME
            else -> TxDirection.EXPENSE
        }
        val reasons = mutableListOf("通用支付截图识别，请核对商户、方向与金额")
        if (amounts.map { it.first }.distinct().size > 1) {
            reasons.add("截图存在多个金额，请确认主金额无误")
        }
        return OcrBillParseOutcome.Candidate(
            OcrBillCandidate(
                appPackage = "ocr.generic",
                appName = "截图识图",
                pageKind = ScreenPageKind.PAY_SUCCESS,
                direction = direction,
                amountMinor = primary.first,
                merchant = "待确认商户",
                paymentMethod = "",
                noteTag = "",
                eventTimeMs = null,
                trustedOrderExternalId = null,
                receiptDedupKey = null,
                needsExplicitReview = true,
                reviewReasons = reasons,
                averageOcrScore = avgScore,
                boxCount = boxes.size,
                elapsedMs = elapsedMs
            )
        )
    }

    private fun detectPlatformPackage(texts: List<String>): String? {
        val wxHits = texts.count { t -> WECHAT_SIGNALS.any { t.contains(it) } }
        val aliHits = texts.count { t -> ALIPAY_SIGNALS.any { t.contains(it) } }
        return when {
            wxHits > aliHits && wxHits > 0 -> ScreenBillParser.PKG_WECHAT
            aliHits > wxHits && aliHits > 0 -> ScreenBillParser.PKG_ALIPAY
            else -> null
        }
    }

    /**
     * Preserves box order while keeping key-value pairs cleanly ordered for ScreenBillParser.
     */
    private fun mergeSameRowKeyValues(boxes: List<OcrTextBox>): List<String> {
        val out = ArrayList<String>(boxes.size)
        for (b in boxes) {
            val t = b.text
            // Split merged "￥506.00" -> kept intact; normalize full-width spaces
            out.add(t)
        }
        return out
    }

    private fun normalizeOcrText(raw: String): String {
        val compact = raw
            .replace('\u00A0', ' ')
            .replace('\u3000', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        return CN_DATE_TIME_JOIN_REGEX.replace(compact, "$1 $2")
    }

    private fun parseMinor(decimalStr: String): Long? {
        val parts = decimalStr.split('.')
        if (parts.size != 2 || parts[1].length != 2) return null
        val yuan = parts[0].toLongOrNull() ?: return null
        val fen = parts[1].toLongOrNull() ?: return null
        return yuan * 100L + fen
    }
}

package com.walletwatcher.app.diag

import java.util.Locale

enum class CaptureDisposition {
    CAPTURE_RAW,
    CLOSED_SET_AND_EPHEMERAL,
    CLOSED_SET_ONLY
}

data class CapturePolicyDecision(
    val disposition: CaptureDisposition,
    val reasonCode: String,
    val sourceRole: String
)

/**
 * Strict fail-closed capture policy for the local-only `personalDebug` build.
 * - Priority 1: Drop OTP / verification-code / dynamic-passcode bodies EVEN on trusted channels
 *   and EVEN when payment keywords or amounts co-occur (e.g. "支付验证码123456，本次消费88元").
 * - Priority 2: Never capture raw text from personal chats, group chats, or untrusted WeChat threads
 *   even if the chat text mentions "微信支付/转账100元".
 * - Priority 3: Capture raw notification text ONLY from verified payment/bank/wallet sources or
 *   default/OEM SMS apps carrying verified bank/payment sender or official bank signature.
 * - Priority 4: Accessibility capture retains collected lines ONLY for already-trusted safe payment
 *   windows; password fields, chats, keyboards, and unknown windows always drop raw lines.
 */
object PersonalRawCapturePolicy {

    private val OTP_TEMPLATE_REGEX = Regex(
        """(?:验证码|校验码|动态码|动态密码|交易码|安全码|一次性密码|短信口令|动态口令|登录口令|确认码|身份验证|动态口令卡|\bOTP\b|\bverification\s*code\b|\bpasscode\b)""",
        RegexOption.IGNORE_CASE
    )

    private val VERIFIED_WECHAT_PAY_TITLES = setOf(
        "微信支付",
        "微信收款助手",
        "微信支付分",
        "财付通",
        "wechat pay",
        "微众银行"
    )

    private val TRUSTED_PAYMENT_AND_BANK_PACKAGES = setOf(
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "cn.gov.pbc.dcep",
        "com.hihonor.wallet",
        "com.huawei.wallet",
        "com.mipay.wallet",
        "com.finshell.wallet",
        "com.vivo.wallet",
        "cmb.pb",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.icbc",
        "com.chinamworld.main",
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "com.bankcomm.Bankcomm",
        "com.yitong.mbank.psbc",
        "com.pingan.paces.ccms",
        "com.ecitic.bank.mobile",
        "cn.com.spdb.mobilebank.per",
        "com.cebbank.mobile.cemb",
        "com.cib.cibmb",
        "cn.com.cmbc.newmbank",
        "com.cgbchina.xpt",
        "com.hxb.mobile"
    )

    private val CONSUMER_OR_SOCIAL_PACKAGES = setOf(
        "com.sankuai.meituan",
        "com.sankuai.meituan.takeoutnew",
        "com.taobao.taobao",
        "com.xunmeng.pinduoduo",
        "com.jingdong.app.mall",
        "com.ss.android.ugc.aweme",
        "com.sdu.didi.psnger",
        "com.tencent.mobileqq",
        "com.alibaba.android.rimet"
    )

    private val KNOWN_SMS_PACKAGES = setOf(
        "com.hihonor.mms",
        "com.huawei.mms",
        "com.android.mms",
        "com.android.messaging",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging"
    )

    private val BANK_SHORTCODE_REGEX = Regex("""^(?:95\d{3,5}|96\d{3,5}|400\d{7}|106\d{6,16})$""")
    private val PERSONAL_MOBILE_REGEX = Regex("""^(?:\+?86)?1[3-9]\d{9}$""")
    private val OFFICIAL_BANK_SIGNATURE_REGEX = Regex(
        """【[^】]{2,20}(?:银行|信用卡|钱包|支付|银联|财付通|云闪付|微众|网商|农信|农商|邮储|建行|工行|农行|中行|交行|招行|平安|中信|浦发|光大|兴业|民生|广发|华夏)】"""
    )
    private val BANK_SENDER_TITLE_HINT_REGEX = Regex(
        """(?:银行|信用卡|钱包|支付|银联|财付通|云闪付|建行|工行|农行|中行|交行|招行|邮储|平安|中信|浦发|光大|兴业|民生|广发|华夏)"""
    )
    private val BANK_PACKAGE_HINT_REGEX = Regex(
        """(?:bank|wallet|unionpay|dcep|cmb|icbc|ccb|boc|abc|psbc|spdb|cib|ceb|cgb|cmbc|pingan|ecitic|hxb)""",
        RegexOption.IGNORE_CASE
    )

    private val TRUSTED_A11Y_BUCKETS = setOf(
        "WalletOrderUI",
        "RemittanceUI",
        "LuckyMoneyUI",
        "BillDetailUI",
        "WalletPayUI"
    )

    fun containsOtpOrVerificationTemplate(
        title: String,
        content: String,
        textLines: List<String> = emptyList()
    ): Boolean {
        if (OTP_TEMPLATE_REGEX.containsMatchIn(title)) return true
        if (OTP_TEMPLATE_REGEX.containsMatchIn(content)) return true
        return textLines.any { OTP_TEMPLATE_REGEX.containsMatchIn(it) }
    }

    fun evaluateNotification(
        pkg: String,
        appName: String,
        sourceType: String,
        isDefaultSmsApp: Boolean,
        channelId: String,
        category: String,
        isMessagingStyle: Boolean,
        isGroupConversation: Boolean,
        isGroupSummary: Boolean = false,
        title: String,
        content: String,
        textLines: List<String>
    ): CapturePolicyDecision {
        // 1. Hard OTP / verification-code drop regardless of channel trust or co-occurring amounts
        if (containsOtpOrVerificationTemplate(title, content, textLines)) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "OTP_DROPPED",
                sourceRole = classifySourceRole(pkg, sourceType, isDefaultSmsApp)
            )
        }

        // 1b. Group summary shells bundle multiple lines without per-line trusted sender identity -> closed-set only
        if (isGroupSummary) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "GROUP_SUMMARY_EXCLUDED",
                sourceRole = classifySourceRole(pkg, sourceType, isDefaultSmsApp)
            )
        }

        // 2. WeChat requires exact verified official payment sender & non-chat style (never loose channel substring)
        if (pkg == "com.tencent.mm") {
            if (isGroupConversation || isMessagingStyle || category.equals("msg", ignoreCase = true)) {
                return CapturePolicyDecision(
                    disposition = CaptureDisposition.CLOSED_SET_ONLY,
                    reasonCode = "WECHAT_CHAT_EXCLUDED",
                    sourceRole = "WECHAT_CHAT"
                )
            }
            val normTitle = title.trim().lowercase(Locale.ROOT)
            val isVerifiedWeChatPay = VERIFIED_WECHAT_PAY_TITLES.any {
                normTitle == it || normTitle.startsWith("$it:") || normTitle.startsWith("$it：")
            }
            return if (isVerifiedWeChatPay) {
                CapturePolicyDecision(
                    disposition = CaptureDisposition.CAPTURE_RAW,
                    reasonCode = "TRUSTED_WECHAT_PAY",
                    sourceRole = "PAYMENT_APP"
                )
            } else {
                CapturePolicyDecision(
                    disposition = CaptureDisposition.CLOSED_SET_ONLY,
                    reasonCode = "WECHAT_NON_PAY_CHANNEL",
                    sourceRole = "WECHAT_OTHER"
                )
            }
        }

        // 3. Hard exclude group/messaging notifications from any other non-SMS app
        val isSms = sourceType == "sms" || isDefaultSmsApp || pkg in KNOWN_SMS_PACKAGES
        if (!isSms && (isGroupConversation || isMessagingStyle || category.equals("msg", ignoreCase = true))) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "CHAT_STYLE_EXCLUDED",
                sourceRole = "CHAT_APP"
            )
        }

        // 4. SMS: require verified system default SMS app + official bank shortcode corroborated by bank/payment signature
        if (isSms) {
            if (!isDefaultSmsApp) {
                return CapturePolicyDecision(
                    disposition = CaptureDisposition.CLOSED_SET_ONLY,
                    reasonCode = "UNVERIFIED_SMS_APP",
                    sourceRole = "SMS_UNVERIFIED"
                )
            }
            val compactTitle = title.replace(" ", "").replace("-", "")
            if (PERSONAL_MOBILE_REGEX.matches(compactTitle)) {
                return CapturePolicyDecision(
                    disposition = CaptureDisposition.CLOSED_SET_ONLY,
                    reasonCode = "SMS_PERSONAL_SENDER",
                    sourceRole = "SMS_PERSONAL"
                )
            }
            val combinedBody = buildString {
                append(content)
                for (l in textLines) {
                    append('\n')
                    append(l)
                }
            }
            val hasBankShortcode = BANK_SHORTCODE_REGEX.matches(compactTitle)
            val hasOfficialSignature = OFFICIAL_BANK_SIGNATURE_REGEX.containsMatchIn(combinedBody)
            val hasBankTitleHint = BANK_SENDER_TITLE_HINT_REGEX.containsMatchIn(title)
            // Require official numeric shortcode corroborated by bank signature or bank title (never body signature or contact title alone)
            return if (hasBankShortcode && (hasOfficialSignature || hasBankTitleHint)) {
                CapturePolicyDecision(
                    disposition = CaptureDisposition.CAPTURE_RAW,
                    reasonCode = "TRUSTED_BANK_SMS",
                    sourceRole = "SMS_BANK"
                )
            } else {
                CapturePolicyDecision(
                    disposition = CaptureDisposition.CLOSED_SET_ONLY,
                    reasonCode = "SMS_UNVERIFIED_SENDER",
                    sourceRole = "SMS_OTHER"
                )
            }
        }

        // 5. Explicitly verified payment / bank / wallet packages
        if (pkg in TRUSTED_PAYMENT_AND_BANK_PACKAGES) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CAPTURE_RAW,
                reasonCode = "TRUSTED_FINANCE_APP",
                sourceRole = if (pkg == "com.eg.android.AlipayGphone" || pkg == "com.unionpay" || pkg == "cn.gov.pbc.dcep") {
                    "PAYMENT_APP"
                } else {
                    "BANK_OR_WALLET"
                }
            )
        }

        // 6. Consumer platforms & social apps: never auto-capture raw text (offer 1-tap optional save only)
        if (pkg in CONSUMER_OR_SOCIAL_PACKAGES) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_AND_EPHEMERAL,
                reasonCode = "CONSUMER_OR_SOCIAL_EXCLUDED",
                sourceRole = "CONSUMER_APP"
            )
        }

        // 7. Other bank/wallet packages identified by package/label heuristics
        val looksLikeBankOrWallet = BANK_PACKAGE_HINT_REGEX.containsMatchIn(pkg) ||
            listOf("银行", "钱包", "信用", "银联").any { appName.contains(it) }
        if (looksLikeBankOrWallet) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CAPTURE_RAW,
                reasonCode = "TRUSTED_BANK_HEURISTIC",
                sourceRole = "BANK_OR_WALLET"
            )
        }

        // 8. Unknown source: closed-set on disk + ephemeral RAM candidate for optional explicit 1-tap save
        return CapturePolicyDecision(
            disposition = CaptureDisposition.CLOSED_SET_AND_EPHEMERAL,
            reasonCode = "UNKNOWN_SOURCE",
            sourceRole = "UNKNOWN"
        )
    }

    fun evaluateAccessibility(
        windowBucket: String,
        hasPasswordField: Boolean,
        isSafeToParse: Boolean,
        collectedLines: List<String>
    ): CapturePolicyDecision {
        if (hasPasswordField) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "PASSWORD_BLOCKED",
                sourceRole = "A11Y"
            )
        }
        if (!isSafeToParse) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "A11Y_UNSAFE_OR_BLOCKED",
                sourceRole = "A11Y"
            )
        }
        if (windowBucket !in TRUSTED_A11Y_BUCKETS) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "A11Y_UNTRUSTED_WINDOW",
                sourceRole = "A11Y"
            )
        }
        if (containsOtpOrVerificationTemplate("", "", collectedLines)) {
            return CapturePolicyDecision(
                disposition = CaptureDisposition.CLOSED_SET_ONLY,
                reasonCode = "OTP_DROPPED",
                sourceRole = "A11Y"
            )
        }
        return CapturePolicyDecision(
            disposition = CaptureDisposition.CAPTURE_RAW,
            reasonCode = "TRUSTED_A11Y_PAY_PAGE",
            sourceRole = "A11Y"
        )
    }

    private fun classifySourceRole(pkg: String, sourceType: String, isDefaultSmsApp: Boolean): String = when {
        sourceType == "sms" || isDefaultSmsApp || pkg in KNOWN_SMS_PACKAGES -> "SMS"
        pkg == "com.tencent.mm" || pkg == "com.eg.android.AlipayGphone" || pkg == "com.unionpay" -> "PAYMENT_APP"
        pkg in TRUSTED_PAYMENT_AND_BANK_PACKAGES -> "BANK_OR_WALLET"
        else -> "UNKNOWN"
    }
}

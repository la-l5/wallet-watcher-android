package com.walletwatcher.app

import com.walletwatcher.app.core.AccessibleNode
import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.WeChatBillHttpCall
import com.walletwatcher.app.core.WeChatBillHttpResponse
import com.walletwatcher.app.core.WeChatBillHttpTransport
import com.walletwatcher.app.core.WeChatBillLinkDownloader
import com.walletwatcher.app.core.WeChatLinkErrorCode
import com.walletwatcher.app.core.WeChatLinkDownloadResult
import com.walletwatcher.app.core.WeChatLinkParseResult
import com.walletwatcher.app.core.WeChatLinkRejectReason
import com.walletwatcher.app.service.MismatchRebindSlot
import com.walletwatcher.app.service.TrailingScanToken
import com.walletwatcher.app.service.WalletAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM regression tests for v0.2.0-beta.12 (100% synthetic data):
 * 1. WeChat bill link query key rule (`^encrypted[A-Za-z0-9_]{0,22}$`), boundary & negative checks,
 *    encoded token verbatim preservation, 3xx single-hop rejection, and zero key/token leak in toString & diagnostics.
 * 2. WalletAccessibilityService fail-closed invariants on NO_CLASS_EVIDENCE (0 text/description/child reads
 *    and 0 captures across unknown chat/self-drawn keypad/-1/cross-pkg/multi-window/stale/OtherUI/BlockedUI),
 *    closed-set zero-text rebind rejection diagnostics, and trusted same-window same-session rebind success.
 */
class Beta12RegressionTest {

    private class CountingAccessibleNode(
        override val packageName: String?,
        override val windowId: Int,
        override val isPassword: Boolean = false,
        private val rawText: String? = null,
        private val rawDesc: String? = null,
        private val children: List<CountingAccessibleNode> = emptyList()
    ) : AccessibleNode {
        var textReadCount: Int = 0
            private set
        var descReadCount: Int = 0
            private set
        var childAccessCount: Int = 0
            private set

        override val text: String?
            get() {
                textReadCount++
                return rawText
            }

        override val contentDescription: String?
            get() {
                descReadCount++
                return rawDesc
            }

        override val childCount: Int
            get() {
                childAccessCount++
                return children.size
            }

        override fun getChild(index: Int): AccessibleNode? {
            childAccessCount++
            return children.getOrNull(index)
        }

        override fun recycleSafely() = Unit

        fun totalSensitiveReads(): Int {
            return textReadCount + descReadCount + childAccessCount + children.sumOf { it.totalSensitiveReads() }
        }
    }

    @Test
    fun weChatLinkQueryKeyAllowsStrictEncryptedVariantsAndRejectsAbuse() {
        val base = "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile"
        val syntheticToken = "SYNTH_TOKEN_987654321%2Babc%2Fdef%3D"

        // 1. Legacy key & new encrypted* variants (including exact 31-char max key)
        val maxLen31Key = "encrypted" + "a".repeat(22)
        assertEquals(31, maxLen31Key.length)
        val acceptedKeys = listOf(
            "encrypted",
            "encrypted_data",
            "encrypted_msg",
            "encrypted1",
            "encrypted_V2_abc",
            maxLen31Key
        )
        for (key in acceptedKeys) {
            val res = WeChatBillLinkDownloader.parseAndValidateSharedTextResult("$base?$key=$syntheticToken")
            assertTrue("Expected Valid for key=$key, got $res", res is WeChatLinkParseResult.Valid)
            val link = (res as WeChatLinkParseResult.Valid).link
            assertEquals("$base?$key=$syntheticToken", link.canonicalUrl)
            // Redacted toString must never expose query key or token
            val str = link.toString()
            assertFalse("toString must not leak key $key", str.contains(key))
            assertFalse("toString must not leak token", str.contains("SYNTH_TOKEN_987654321"))
        }

        // 2. Boundary (32 chars), case sensitivity, percent-encoded / hyphenated / empty / missing '=' keys
        val len32Key = "encrypted" + "a".repeat(23)
        assertEquals(32, len32Key.length)
        val badKeyUrls = listOf(
            "$base?$len32Key=$syntheticToken",
            "$base?Encrypted=$syntheticToken",
            "$base?ENCRYPTED_DATA=$syntheticToken",
            "$base?xencrypted=$syntheticToken",
            "$base?encrypted%5f1=$syntheticToken",
            "$base?encrypted-1=$syntheticToken",
            "$base?=$syntheticToken",
            "$base?encrypted"
        )
        for (url in badKeyUrls) {
            val res = WeChatBillLinkDownloader.parseAndValidateSharedTextResult(url)
            assertEquals("Expected BAD_QUERY_KEY for $url", WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_QUERY_KEY), res)
        }

        // 3. Non-ASCII key rejected before URI parsing
        val nonAsciiRes = WeChatBillLinkDownloader.parseAndValidateSharedTextResult("$base?encrypted中文=$syntheticToken")
        assertEquals(WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_WHITESPACE_OR_CTRL), nonAsciiRes)

        // 4. Multi-param and other targets still rejected
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.MULTI_QUERY_PARAM),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("$base?encrypted_data=$syntheticToken&extra=1")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.MULTI_QUERY_PARAM),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("$base?encrypted_data=$syntheticToken;extra=1")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_HOST),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("https://evil.example.com/userroll/userbilldownload/downloadfile?encrypted_data=$syntheticToken")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_PATH),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("https://tenpay.wechatpay.cn/other/path?encrypted_data=$syntheticToken")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.BAD_SCHEME),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("http://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted_data=$syntheticToken")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_PORT),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("https://tenpay.wechatpay.cn:443/userroll/userbilldownload/downloadfile?encrypted_data=$syntheticToken")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_USERINFO),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("https://user@tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted_data=$syntheticToken")
        )
        assertEquals(
            WeChatLinkParseResult.Rejected(WeChatLinkRejectReason.HAS_FRAGMENT),
            WeChatBillLinkDownloader.parseAndValidateSharedTextResult("$base?encrypted_data=$syntheticToken#frag")
        )

        // 5. Encoded token is transmitted verbatim and 3xx redirect stops at first hop
        val validNewKeyLink = (WeChatBillLinkDownloader.parseAndValidateSharedTextResult(
            "$base?encrypted_msg=$syntheticToken"
        ) as WeChatLinkParseResult.Valid).link

        val observedUrls = mutableListOf<String>()
        val callCount = AtomicInteger(0)
        val redirectTransport = WeChatBillHttpTransport { canonicalUrl, _, _ ->
            callCount.incrementAndGet()
            observedUrls.add(canonicalUrl)
            object : WeChatBillHttpCall {
                override fun execute(): WeChatBillHttpResponse = object : WeChatBillHttpResponse {
                    override val statusCode: Int = 302
                    override val contentLength: Long = 0L
                    override val bodyStream: InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun close() = Unit
                }
                override fun abort() = Unit
                override fun close() = Unit
            }
        }
        val dlResult = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = validNewKeyLink,
            transport = redirectTransport
        )
        assertTrue("3xx must fail with REDIRECT_BLOCKED", dlResult is WeChatLinkDownloadResult.Failure)
        val failure = dlResult as WeChatLinkDownloadResult.Failure
        assertEquals(WeChatLinkErrorCode.REDIRECT_BLOCKED, failure.errorCode)
        assertEquals("3xx must stop after single first hop", 1, callCount.get())
        assertEquals(
            "Encoded key & token must be transmitted verbatim without re-encoding or decoding",
            "$base?encrypted_msg=$syntheticToken",
            observedUrls.single()
        )

        // 6. Diagnostic bundle never leaks raw query key or token
        val diag = DiagnosticLogBuffer(nowProvider = { 1_700_000_000_000L })
        diag.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE_IGNORED",
            fields = mapOf(
                "intentAction" to "android.intent.action.SEND",
                "mime" to "text/plain",
                "scheme" to "https",
                "stage" to "unsupported_uri",
                "errorCode" to WeChatLinkRejectReason.BAD_QUERY_KEY.diagCode,
                "rawKeyLeak" to "encrypted_secretkey_99",
                "rawTokenLeak" to syntheticToken
            )
        )
        val bundle = diag.formatDiagnosticBundle(sampleEnv(), "", emptyList())
        assertTrue(bundle.contains("errorCode=URL_BAD_QUERY_KEY"))
        assertFalse(bundle.contains("encrypted_secretkey_99"))
        assertFalse(bundle.contains("SYNTH_TOKEN_987654321"))
    }

    @Test
    fun accessibilityRebindFailsClosedWithZeroTextReadsAndEmitsClosedSetDiagnostics() {
        val service = WalletAccessibilityService()
        val bindGen = service.markBoundLifecycle()
        val captures = mutableListOf<ScreenBillCapture>()
        val onCapture: (ScreenBillCapture, Long) -> Unit = { cap, _ -> captures.add(cap) }

        fun makePaymentLikeTree(pkg: String?, winId: Int): CountingAccessibleNode {
            return CountingAccessibleNode(
                packageName = pkg,
                windowId = winId,
                isPassword = false,
                children = listOf(
                    CountingAccessibleNode(pkg, winId, rawText = "支付成功"),
                    CountingAccessibleNode(pkg, winId, rawText = "¥18.50"),
                    CountingAccessibleNode(pkg, winId, rawText = "合成咖啡馆")
                )
            )
        }

        // 0a. Freshly bound service with EMPTY class cache (activeWindowSignature == null)
        // + valid observed WeChat root windowId 20 (event windowId 10, WINDOW_CONTENT):
        // must report NO_CLASS_EVIDENCE with winIdState=MISMATCH and evidenceState=NONE (never NO_ACTIVE_WINDOW).
        val freshService = WalletAccessibilityService()
        val freshBindGen = freshService.markBoundLifecycle()
        val freshToken = TrailingScanToken(
            pkg = ScreenBillParser.PKG_WECHAT,
            expectedWindowId = 10,
            expectedSessionId = 0L,
            eventSeq = 1L,
            expectedBindGen = freshBindGen,
            allowMismatchRebind = true,
            sourceEventKind = "WINDOW_CONTENT"
        )
        val freshDecision = freshService.tryScheduleWeChatMismatchRebindDetailed(freshToken, 20, 500L)
        assertNull(freshDecision.slot)
        assertEquals("rebind_rejected", freshDecision.stage)
        assertEquals("NO_CLASS_EVIDENCE", freshDecision.reasonCode)
        assertEquals("WINDOW_CONTENT", freshDecision.diagContext.eventKind)
        assertEquals("MISMATCH", freshDecision.diagContext.winIdState)
        assertEquals("NONE", freshDecision.diagContext.evidenceState)
        assertEquals("NONE", freshService.inspectRebindDiagContext(freshToken, 20).evidenceState)
        val freshRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 20)
        val freshExec = freshService.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 20, 0L, freshBindGen, 620L),
            freshRoot,
            600L,
            onCapture
        )
        assertFalse(freshExec.accepted)
        assertEquals("rebind_rejected", freshExec.stage)
        assertEquals(0, freshRoot.totalSensitiveReads())

        // 0b. Previously trusted window 20 in sessionA, then switched to window 30 (sessionB);
        // stale token from sessionA querying window 20 must report STALE_SESSION for BOTH reasonCode and evidenceState.
        val sessionA = freshService.recordWindowState(
            ScreenBillParser.PKG_WECHAT,
            20,
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI"
        )
        val staleSessionAToken = freshToken.copy(expectedWindowId = 10, expectedSessionId = sessionA)
        val sessionB = freshService.recordWindowState(
            ScreenBillParser.PKG_WECHAT,
            30,
            "com.tencent.mm.ui.GenericUnknownScreen"
        )
        assertTrue(sessionB != sessionA)
        val staleTrustedDecision = freshService.tryScheduleWeChatMismatchRebindDetailed(staleSessionAToken, 20, 700L)
        assertNull(staleTrustedDecision.slot)
        assertEquals("rebind_rejected", staleTrustedDecision.stage)
        assertEquals("STALE_SESSION", staleTrustedDecision.reasonCode)
        assertEquals("STALE_SESSION", staleTrustedDecision.diagContext.evidenceState)
        assertEquals("STALE_SESSION", freshService.inspectRebindDiagContext(staleSessionAToken, 20).evidenceState)
        val staleTrustedRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 20)
        val staleTrustedExec = freshService.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 20, sessionA, freshBindGen, 820L),
            staleTrustedRoot,
            800L,
            onCapture
        )
        assertFalse(staleTrustedExec.accepted)
        assertEquals("stale_session", staleTrustedExec.stage)
        assertEquals(0, staleTrustedRoot.totalSensitiveReads())

        // Session 1: trusted WeChat page recorded ONLY on windowId = 10
        val session1 = service.recordWindowState(
            ScreenBillParser.PKG_WECHAT,
            10,
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI"
        )
        val baseToken = TrailingScanToken(
            pkg = ScreenBillParser.PKG_WECHAT,
            expectedWindowId = 10,
            expectedSessionId = session1,
            eventSeq = 1L,
            expectedBindGen = bindGen,
            allowMismatchRebind = true,
            sourceEventKind = "WINDOW_CONTENT"
        )

        // 1. Unknown same-package chat page (no input/password flag, no class evidence for windowId 20)
        val unknownChatRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 20)
        val schedUnknownChat = service.tryScheduleWeChatMismatchRebindWithReason(baseToken, 20, 1_000L)
        assertNull(schedUnknownChat.first)
        assertEquals("NO_CLASS_EVIDENCE", schedUnknownChat.third)
        val diagUnknownChat = service.inspectRebindDiagContext(baseToken, 20)
        assertEquals("WINDOW_CONTENT", diagUnknownChat.eventKind)
        assertEquals("MISMATCH", diagUnknownChat.winIdState)
        assertEquals("NONE", diagUnknownChat.evidenceState)
        val execUnknownChat = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 20, session1, bindGen, 1_120L),
            unknownChatRoot,
            2_000L,
            onCapture
        )
        assertFalse(execUnknownChat.accepted)
        assertEquals("rebind_rejected", execUnknownChat.stage)
        assertEquals("Unknown chat page without class evidence must do 0 sensitive reads", 0, unknownChatRoot.totalSensitiveReads())

        // 2. Self-drawn custom keypad page (no isPassword flag, no EditText, no class evidence for windowId 21)
        val customKeypadRoot = CountingAccessibleNode(
            packageName = ScreenBillParser.PKG_WECHAT,
            windowId = 21,
            isPassword = false,
            children = listOf(
                CountingAccessibleNode(ScreenBillParser.PKG_WECHAT, 21, rawText = "请输入支付密码"),
                CountingAccessibleNode(ScreenBillParser.PKG_WECHAT, 21, rawDesc = "数字键1")
            )
        )
        val execKeypad = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 21, session1, bindGen, 1_120L),
            customKeypadRoot,
            2_000L,
            onCapture
        )
        assertFalse(execKeypad.accepted)
        assertEquals("rebind_rejected", execKeypad.stage)
        assertEquals("Self-drawn keypad without class evidence must do 0 sensitive reads", 0, customKeypadRoot.totalSensitiveReads())

        // 3. Unknown windowId = -1
        val minusOneRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, -1)
        val schedMinusOne = service.tryScheduleWeChatMismatchRebindWithReason(baseToken, -1, 1_000L)
        assertNull(schedMinusOne.first)
        assertEquals("NO_CLASS_EVIDENCE", schedMinusOne.third)
        val diagMinusOne = service.inspectRebindDiagContext(baseToken, -1)
        assertEquals("UNKNOWN_ID", diagMinusOne.winIdState)
        val execMinusOne = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, -1, session1, bindGen, 1_120L),
            minusOneRoot,
            2_000L,
            onCapture
        )
        assertFalse(execMinusOne.accepted)
        assertEquals(0, minusOneRoot.totalSensitiveReads())

        // 4. Cross-package active root (even when slot targets trusted windowId 10)
        val crossPkgRoot = makePaymentLikeTree(ScreenBillParser.PKG_ALIPAY, 10)
        val execCrossPkg = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 10, session1, bindGen, 1_120L),
            crossPkgRoot,
            2_000L,
            onCapture
        )
        assertFalse(execCrossPkg.accepted)
        assertEquals("left_target_app", execCrossPkg.stage)
        assertEquals(0, crossPkgRoot.totalSensitiveReads())

        // 5. Multi-window mismatch at execution time (slot expects 10, active root is windowId 30)
        val switchedWinRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 30)
        val execSwitched = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 10, session1, bindGen, 1_120L),
            switchedWinRoot,
            2_000L,
            onCapture
        )
        assertFalse(execSwitched.accepted)
        assertEquals("rebind_active_changed", execSwitched.stage)
        assertEquals(0, switchedWinRoot.totalSensitiveReads())

        // 6. Stale session
        val staleRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 10)
        val execStale = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 10, session1 + 1L, bindGen, 1_120L),
            staleRoot,
            2_000L,
            onCapture
        )
        assertFalse(execStale.accepted)
        assertEquals("stale_session", execStale.stage)
        assertEquals(0, staleRoot.totalSensitiveReads())

        // 7. OtherUI (recorded untrusted non-blocked class com.tencent.mm.ui.GenericUnknownScreen on windowId 40)
        val sessionOther = service.recordWindowState(ScreenBillParser.PKG_WECHAT, 40, "com.tencent.mm.ui.GenericUnknownScreen")
        val otherToken = baseToken.copy(expectedSessionId = sessionOther)
        val schedOther = service.tryScheduleWeChatMismatchRebindWithReason(otherToken, 40, 1_000L)
        assertNull(schedOther.first)
        assertEquals("UNTRUSTED_CLASS", schedOther.third)
        val diagOther = service.inspectRebindDiagContext(otherToken, 40)
        assertEquals("OTHER_UI", diagOther.evidenceState)
        val otherRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 40)
        val execOther = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 40, sessionOther, bindGen, 1_120L),
            otherRoot,
            2_000L,
            onCapture
        )
        assertFalse(execOther.accepted)
        assertEquals("rebind_rejected", execOther.stage)
        assertEquals(0, otherRoot.totalSensitiveReads())

        // 8. BlockedUI (recorded password page on windowId 50)
        val sessionBlocked = service.recordWindowState(
            ScreenBillParser.PKG_WECHAT,
            50,
            "com.tencent.mm.plugin.wallet.pwd.ui.WalletPasswordSettingUI"
        )
        val blockedToken = baseToken.copy(expectedSessionId = sessionBlocked)
        val schedBlocked = service.tryScheduleWeChatMismatchRebindWithReason(blockedToken, 50, 1_000L)
        assertNull(schedBlocked.first)
        assertEquals("BLOCKED_UI", schedBlocked.third)
        val diagBlocked = service.inspectRebindDiagContext(blockedToken, 50)
        assertEquals("BLOCKED_UI", diagBlocked.evidenceState)
        val blockedRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 50)
        val execBlocked = service.executeWeChatRebind(
            MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 50, sessionBlocked, bindGen, 1_120L),
            blockedRoot,
            2_000L,
            onCapture
        )
        assertFalse(execBlocked.accepted)
        assertEquals("blocked_window_class", execBlocked.stage)
        assertEquals(0, blockedRoot.totalSensitiveReads())

        assertTrue("None of the rejected scenarios may submit a capture", captures.isEmpty())

        // 9. Positive path: trusted same-window same-session one-shot rebind succeeds
        val sessionTrusted = service.recordWindowState(
            ScreenBillParser.PKG_WECHAT,
            60,
            "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI"
        )
        val trustedToken = baseToken.copy(expectedWindowId = 10, expectedSessionId = sessionTrusted)
        val schedTrusted = service.tryScheduleWeChatMismatchRebindWithReason(trustedToken, 60, 2_000L)
        assertNotNull("Trusted same-session window must schedule rebind slot", schedTrusted.first)
        assertEquals("rebind_pending", schedTrusted.second)
        val trustedRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 60)
        val execTrusted = service.executeWeChatRebind(schedTrusted.first!!, trustedRoot, 2_200L, onCapture)
        assertTrue("Trusted same-window same-session rebind must succeed", execTrusted.accepted)
        assertEquals(1, captures.size)

        // Switching window or invalidating session after scheduling rejects cleanly
        val sessionAfterSwitch = service.recordWindowState(ScreenBillParser.PKG_WECHAT, 61, "com.tencent.mm.ui.LauncherUI")
        assertTrue(sessionAfterSwitch != sessionTrusted)
        val postSwitchRoot = makePaymentLikeTree(ScreenBillParser.PKG_WECHAT, 60)
        val execPostSwitch = service.executeWeChatRebind(schedTrusted.first!!, postSwitchRoot, 2_500L, onCapture)
        assertFalse(execPostSwitch.accepted)
        assertEquals("stale_session", execPostSwitch.stage)
        assertEquals(0, postSwitchRoot.totalSensitiveReads())

        // 10. DiagnosticLogBuffer projects new closed-set fields without leaking raw IDs/classes/titles
        val diagBuf = DiagnosticLogBuffer(nowProvider = { 1_700_000_000_000L })
        diagBuf.record(
            category = "A11Y",
            action = "SCAN",
            fields = mapOf(
                "pkgBucket" to "WECHAT",
                "stage" to "rebind_rejected",
                "windowBucket" to "None",
                "errorCode" to "NO_CLASS_EVIDENCE",
                "eventKind" to diagUnknownChat.eventKind,
                "winIdState" to diagUnknownChat.winIdState,
                "evidenceState" to diagUnknownChat.evidenceState,
                "rawWindowId" to 20,
                "rawClass" to "com.tencent.mm.ui.chatting.ChattingUI",
                "rawTitle" to "敏感聊天标题"
            )
        )
        val exported = diagBuf.formatDiagnosticBundle(sampleEnv(), "", emptyList())
        assertTrue(exported.contains("eventKind=WINDOW_CONTENT"))
        assertTrue(exported.contains("winIdState=MISMATCH"))
        assertTrue(exported.contains("evidenceState=NONE"))
        assertFalse(exported.contains("ChattingUI"))
        assertFalse(exported.contains("敏感聊天标题"))
        assertFalse(exported.contains("rawWindowId"))
    }

    private fun sampleEnv() = DiagnosticEnvSnapshot(
        versionName = "0.2.0-beta.12",
        versionCode = 13,
        androidSdk = 34,
        manufacturer = "HONOR",
        model = "SDY-AN00",
        listenerConnected = true,
        accessibilityConnected = true,
        ignoringBatteryOpt = true,
        aiMode = "local",
        totalActiveTx = 10,
        needsReviewTx = 1,
        ignoredTx = 0,
        lastExitReason = "无历史退出记录"
    )
}

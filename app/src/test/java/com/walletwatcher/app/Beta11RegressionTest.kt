package com.walletwatcher.app

import com.walletwatcher.app.core.AiClient
import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.UserProfile
import com.walletwatcher.app.core.WeChatBillLinkDownloader
import com.walletwatcher.app.core.WeChatLinkParseResult
import com.walletwatcher.app.core.WeChatLinkRejectReason
import com.walletwatcher.app.service.TrailingScanToken
import com.walletwatcher.app.service.WalletAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-JVM regression tests for v0.2.0-beta.11 (100% synthetic data):
 * 1. Exact SMS repost dedup (fixed 60s window, bounded <= 256, same key + postTime drift, concurrency).
 * 2. Bank SMS merchant extraction (`向...支出`, `支付宝外部商户-` stripping, `账户0060` card tail) &
 *    cross-channel Bank App + Bank SMS review/merge/undo flow.
 * 3. Closed-set WeChat bill URL reject reason codes with zero token/CRLF leakage.
 * 4. DiagnosticLogBuffer noise/critical split so alternating A11Y noise never evicts INTENT/PERM events.
 */
class Beta11RegressionTest {

    @Test
    fun smsExactRepostDedupHandlesPostTimeDriftWindowBoundsAndConcurrency() {
        val clock = AtomicLong(1_700_000_000_000L)
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            isNetworkAvailable = { false },
            dedupWindowMs = 10_000L,
            nowProvider = { clock.get() },
            forceLocalOnly = true
        )

        val baseSms = RawNotification(
            appPackage = "com.hihonor.mms",
            appName = "短信",
            title = "建设银行",
            content = "【建设银行】您账户0060于12月3日20:16向支付宝-甲乙丙网络科技有限公司支出3元,可用余额385.98元。",
            timestampMs = clock.get(),
            sourceType = "sms",
            notificationId = "0|com.hihonor.mms|42|null|10001"
        )

        // 1. First arrival
        engine.ingestNotification(baseSms)
        // 2. Repost +9s later with same notificationId, drifted postTime, and CRLF whitespace
        clock.addAndGet(9_000L)
        engine.ingestNotification(
            baseSms.copy(
                content = "  ${baseSms.content}\r\n ",
                timestampMs = clock.get()
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        assertEquals("Same-key SMS repost within 60s must produce only 1 tx", 1, store.listTransactions(20).size)

        // 3. Another repost +20s after first acceptance (already committed in DB) must still be dropped
        clock.addAndGet(11_000L)
        engine.ingestNotification(baseSms.copy(timestampMs = clock.get()))
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        assertEquals("Same-key SMS repost after commit within 60s must still be dropped", 1, store.listTransactions(20).size)

        // 4. Same key but changed content (different balance/time) must be accepted
        clock.addAndGet(5_000L)
        engine.ingestNotification(
            baseSms.copy(
                content = "【建设银行】您账户0060于12月3日20:17向支付宝-甲乙丙网络科技有限公司支出3元,可用余额382.98元。",
                timestampMs = clock.get()
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        assertEquals("Changed SMS content on same key must be accepted", 2, store.listTransactions(20).size)

        // 5. Different notificationId with identical text must NOT be silently swallowed
        clock.addAndGet(2_000L)
        engine.ingestNotification(
            baseSms.copy(
                notificationId = "0|com.hihonor.mms|99|null|10001",
                timestampMs = clock.get()
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        assertEquals("Different notificationId with identical text must not be silently swallowed", 3, store.listTransactions(20).size)

        // 6. After fixed 60s window expires (non-renewing from first acceptance), same key is accepted again
        clock.addAndGet(40_000L) // total elapsed since first acceptance > 60s
        engine.ingestNotification(baseSms.copy(timestampMs = clock.get()))
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        assertEquals("After fixed 60s window expires, same-key SMS is accepted again", 4, store.listTransactions(20).size)

        // 7. Concurrent identical reposts on a fresh key must produce exactly 1 tx
        clock.addAndGet(10_000L)
        val concurrentSms = baseSms.copy(
            notificationId = "0|com.hihonor.mms|777|null|10001",
            timestampMs = clock.get()
        )
        val pool = Executors.newFixedThreadPool(4)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(4)
        try {
            repeat(4) {
                pool.execute {
                    try {
                        startLatch.await(3, TimeUnit.SECONDS)
                        engine.ingestNotification(concurrentSms)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        assertEquals("Concurrent same-key SMS reposts must produce exactly 1 new tx", 5, store.listTransactions(20).size)
    }

    @Test
    fun bankSmsMerchantExtractionCardTailAndCrossChannelMergeUndo() {
        val m1 = AiClient.extractMerchant("【建设银行】您账户0060于12月3日20:16向支付宝-甲乙丙网络科技有限公司支出3元,可用余额385.98元。")
        assertEquals("甲乙丙网络科技有限公司", m1)

        val m2 = AiClient.extractMerchant("【建设银行】您账户0060于12月3日17:32向支付宝外部商户-丁戊己网络科技有限公司支出65.45元,可用余额388.98元。")
        assertEquals("丁戊己网络科技有限公司", m2)

        val mSelf = AiClient.extractMerchant("【测试银行】向您支出3元")
        assertEquals("未知商户", mSelf)

        // Legacy hyphenated merchant templates MUST keep working without truncating at '-'
        assertEquals("合成咖啡馆", AiClient.extractMerchant("商户：支付宝-合成咖啡馆"))
        assertEquals("合成咖啡馆-南区店", AiClient.extractMerchant("交易对方：合成咖啡馆-南区店"))

        val clock = AtomicLong(1_700_000_100_000L)
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            isNetworkAvailable = { false },
            dedupWindowMs = 10_000L,
            nowProvider = { clock.get() },
            forceLocalOnly = true
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("0060")))

        // Third-party promo SMS containing "淘宝账户1234" MUST NOT be treated as a bank card tail or booked as INCOME
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "福利中心",
                content = "【福利中心】您淘宝账户1234的专享红包已入账7.00元，今日有效",
                timestampMs = clock.get(),
                sourceType = "sms",
                notificationId = "promo-account-sms-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 15_000L)
        assertEquals("Promo SMS with e-commerce account number must be rejected (0 tx)", 0, store.listTransactions(10).size)
        clock.addAndGet(20_000L)

        // Bank App push arrives first (no merchant name, card tail 0060)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "建设银行",
                title = "动账提醒",
                content = "您尾号0060的储蓄账户12月3日20时16分支出人民币3.00元。点击查看>>",
                timestampMs = clock.get(),
                sourceType = "notification",
                notificationId = "ccb-push-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 15_000L)

        // Bank SMS arrives 5s later with merchant name and "账户0060"
        clock.addAndGet(5_000L)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "建设银行",
                content = "【建设银行】您账户0060于12月3日20:16向支付宝-甲乙丙网络科技有限公司支出3元,可用余额385.98元。",
                timestampMs = clock.get(),
                sourceType = "sms",
                notificationId = "ccb-sms-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 15_000L)

        val txs = store.listTransactions(10)
        assertEquals("Cross-channel without shared strong ID keeps 2 rows for explicit review", 2, txs.size)
        val smsTx = txs.first { it.merchant == "甲乙丙网络科技有限公司" }
        val appTx = txs.first { it.id != smsTx.id }
        assertEquals(300L, smsTx.amountMinor)
        assertEquals(TxDirection.EXPENSE, smsTx.direction)
        assertEquals(TxStatus.NEEDS_REVIEW, smsTx.status)
        assertEquals(appTx.id, smsTx.relatedTxId)

        // Explicit user merge consolidates into 1 tx and backfills merchant; undo restores 2 txs
        val mergeRes = engine.mergeOfficialBillIntoTransaction(billTxId = smsTx.id, targetTxId = appTx.id)
        assertNotNull(mergeRes)
        val (mergedTx, mergeChange) = mergeRes!!
        assertEquals("甲乙丙网络科技有限公司", mergedTx.merchant)
        assertEquals(1, store.listTransactions(10).count { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW })

        assertTrue(engine.undoChange(mergeChange.opId))
        assertEquals(2, store.listTransactions(10).count { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW })
    }

    @Test
    fun weChatBillLinkRejectReasonCodesAreClosedSetAndLeakZeroSecrets() {
        fun assertRejected(raw: String?, expected: WeChatLinkRejectReason) {
            val res = WeChatBillLinkDownloader.parseAndValidateSharedTextResult(raw)
            assertTrue("Expected Rejected($expected) for input, got $res", res is WeChatLinkParseResult.Rejected)
            assertEquals(expected, (res as WeChatLinkParseResult.Rejected).reason)
        }

        assertRejected("", WeChatLinkRejectReason.EMPTY)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=" + "a".repeat(1025), WeChatLinkRejectReason.TOO_LONG)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc\r\nEXTRA", WeChatLinkRejectReason.HAS_WHITESPACE_OR_CTRL)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc 微信账单", WeChatLinkRejectReason.HAS_WHITESPACE_OR_CTRL)
        assertRejected("http://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc", WeChatLinkRejectReason.BAD_SCHEME)
        assertRejected("https://user@tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc", WeChatLinkRejectReason.HAS_USERINFO)
        assertRejected("https://tenpay.wechatpay.cn:8443/userroll/userbilldownload/downloadfile?encrypted=abc", WeChatLinkRejectReason.HAS_PORT)
        assertRejected("https://evil.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc", WeChatLinkRejectReason.BAD_HOST)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc#frag", WeChatLinkRejectReason.HAS_FRAGMENT)
        assertRejected("https://tenpay.wechatpay.cn/other/path?encrypted=abc", WeChatLinkRejectReason.BAD_PATH)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile", WeChatLinkRejectReason.NO_QUERY)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc&foo=bar", WeChatLinkRejectReason.MULTI_QUERY_PARAM)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?token=abc", WeChatLinkRejectReason.BAD_QUERY_KEY)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=" + "a".repeat(513), WeChatLinkRejectReason.BAD_TOKEN_LENGTH)
        assertRejected("https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=abc\$def", WeChatLinkRejectReason.BAD_TOKEN_CHAR)

        // Verify diagnostic projection emits only closed-set constant and never leaks token sentinel
        val buf = DiagnosticLogBuffer(capacity = 50)
        val sentinel = "SECRET_TOKEN_XYZ_999"
        val res = WeChatBillLinkDownloader.parseAndValidateSharedTextResult(
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$sentinel&extra=1"
        ) as WeChatLinkParseResult.Rejected
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE_IGNORED",
            fields = mapOf(
                "intentAction" to "android.intent.action.SEND",
                "mime" to "text/plain",
                "scheme" to "HTTP",
                "stage" to "unsupported_uri",
                "errorCode" to res.reason.diagCode
            )
        )
        val bundle = buf.formatDiagnosticBundle(sampleEnv(), "", emptyList())
        assertTrue(bundle.contains("errorCode=URL_MULTI_PARAM"))
        assertFalse(bundle.contains(sentinel))
        assertFalse(bundle.contains("tenpay.wechatpay.cn"))
    }

    @Test
    fun diagnosticBufferSeparatesHighFrequencyA11yNoiseFromCriticalEvents() {
        var now = 1_700_000_000_000L
        val buf = DiagnosticLogBuffer(capacity = 32, nowProvider = { now })

        // Record critical INTENT & PERM events first
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE_IGNORED",
            fields = mapOf("intentAction" to "android.intent.action.SEND", "errorCode" to "URL_MULTI_PARAM")
        )
        now += 1000L
        buf.record(category = "PERM", action = "OPEN_SETTINGS", fields = mapOf("pkgBucket" to "WECHAT"))
        now += 1000L
        buf.record(
            category = "A11Y",
            action = "SCAN",
            fields = mapOf("pkgBucket" to "WECHAT", "stage" to "rebind_rejected", "errorCode" to "NO_CLASS_EVIDENCE")
        )

        // Flood with 250 alternating noisy A11Y scans (far exceeding capacity=32)
        repeat(125) {
            now += 100L
            buf.record(
                category = "A11Y",
                action = "SCAN",
                fields = mapOf("pkgBucket" to "WECHAT", "stage" to "empty_texts", "windowBucket" to "OtherUI", "visitedNodes" to 3, "textCount" to 0)
            )
            now += 100L
            buf.record(
                category = "A11Y",
                action = "SCAN",
                fields = mapOf("pkgBucket" to "WECHAT", "stage" to "window_id_mismatch", "windowBucket" to "None", "visitedNodes" to 0, "textCount" to 0)
            )
        }

        // Inject malicious sentinel in errorCode -> must project to OTHER_ERR
        buf.record(
            category = "A11Y",
            action = "SCAN",
            fields = mapOf("pkgBucket" to "WECHAT", "stage" to "rebind_rejected", "errorCode" to "SECRET_CLASS_LEAK\r\nEVIL")
        )

        val bundle = buf.formatDiagnosticBundle(sampleEnv(), "", emptyList())
        assertTrue("Critical INTENT event must survive noise flood", bundle.contains("errorCode=URL_MULTI_PARAM"))
        assertTrue("Critical PERM event must survive noise flood", bundle.contains("[PERM] OPEN_SETTINGS"))
        assertTrue("rebind_rejected with NO_CLASS_EVIDENCE must survive noise flood", bundle.contains("errorCode=NO_CLASS_EVIDENCE"))
        assertTrue("Aggregated noise counts must be present", bundle.contains("a11yNoiseCounts:"))
        assertTrue(bundle.contains("WECHAT/empty_texts/OtherUI=125"))
        assertTrue(bundle.contains("WECHAT/window_id_mismatch/None=125"))
        assertTrue(bundle.contains("errorCode=OTHER_ERR"))
        assertFalse(bundle.contains("SECRET_CLASS_LEAK"))

        // Clear must reset both critical and noise state
        buf.clear()
        val cleared = buf.formatDiagnosticBundle(sampleEnv(), "", emptyList())
        assertTrue(cleared.contains("(暂无结构化事件)"))
        assertFalse(cleared.contains("a11yNoiseCounts:"))

        // 1 INTENT/URL_BAD_HOST + 2 repeated PERM events + 31 alternating A11Y rebind_rejected diagnostics:
        // exported bundle MUST retain INTENT and both repeated PERM events verbatim (never evicted by >30 A11Y events)
        val buf2 = DiagnosticLogBuffer(capacity = 64, nowProvider = { now })
        now += 1000L
        buf2.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE_IGNORED",
            fields = mapOf("intentAction" to "android.intent.action.SEND", "errorCode" to "URL_BAD_HOST")
        )
        now += 1000L
        buf2.record(category = "PERM", action = "OPEN_SETTINGS", fields = mapOf("pkgBucket" to "WECHAT"))
        now += 1000L
        buf2.record(category = "PERM", action = "OPEN_SETTINGS", fields = mapOf("pkgBucket" to "WECHAT"))
        repeat(31) { idx ->
            now += 1000L
            buf2.record(
                category = "A11Y",
                action = "SCAN",
                fields = mapOf(
                    "pkgBucket" to "WECHAT",
                    "stage" to "rebind_rejected",
                    "errorCode" to if (idx % 2 == 0) "NO_CLASS_EVIDENCE" else "UNTRUSTED_CLASS"
                )
            )
        }
        val exported2 = buf2.formatDiagnosticBundle(sampleEnv(), "", emptyList())
        assertTrue("INTENT/URL_BAD_HOST must survive 31 trailing A11Y rebind diagnostics", exported2.contains("errorCode=URL_BAD_HOST"))
        val permLines = exported2.lineSequence().count { it.contains("[PERM] OPEN_SETTINGS pkgBucket=WECHAT") }
        assertEquals("Repeated critical events must be exported verbatim without folding", 2, permLines)

        // Verify rebind reject reason codes (no shared mutable state, explicit stale/no-evidence/untrusted/blocked)
        val service = WalletAccessibilityService()
        val bindGen = service.markBoundLifecycle()
        val sessionId = service.recordWindowState(ScreenBillParser.PKG_WECHAT, 21, "com.tencent.mm.ui.GenericUnknownScreen")
        val token = TrailingScanToken(ScreenBillParser.PKG_WECHAT, 10, sessionId, 1L, bindGen, allowMismatchRebind = true)

        val rNoEvidence = service.tryScheduleWeChatMismatchRebindWithReason(token, observedActiveWindowId = 99, nowMonoMs = 100L)
        assertEquals("rebind_rejected", rNoEvidence.second)
        assertEquals("NO_CLASS_EVIDENCE", rNoEvidence.third)

        val rUntrusted = service.tryScheduleWeChatMismatchRebindWithReason(token, observedActiveWindowId = 21, nowMonoMs = 100L)
        assertEquals("rebind_rejected", rUntrusted.second)
        assertEquals("UNTRUSTED_CLASS", rUntrusted.third)

        val staleToken = token.copy(expectedSessionId = sessionId + 999L)
        val rStale = service.tryScheduleWeChatMismatchRebindWithReason(staleToken, observedActiveWindowId = 21, nowMonoMs = 100L)
        assertEquals("rebind_rejected", rStale.second)
        assertEquals("STALE_SESSION", rStale.third)

        val blockedSession = service.recordWindowState(ScreenBillParser.PKG_WECHAT, 22, "com.tencent.mm.plugin.wallet.pwd.ui.WalletPasswordSettingUI")
        val blockedToken = token.copy(expectedSessionId = blockedSession)
        val rBlocked = service.tryScheduleWeChatMismatchRebindWithReason(blockedToken, observedActiveWindowId = 22, nowMonoMs = 100L)
        assertEquals("blocked_window_class", rBlocked.second)
        assertEquals("BLOCKED_UI", rBlocked.third)
    }

    private fun sampleEnv() = DiagnosticEnvSnapshot(
        versionName = "0.2.0-beta.11",
        versionCode = 12,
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

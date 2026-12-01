package com.walletwatcher.app

import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.SourceLinkRole
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Beta7RegressionTest {

    @Test
    fun alipayCheckoutPageWithUnselectedHuabeiIsIgnored() {
        val checkoutTexts = listOf(
            "确认付款",
            "合成商户甲",
            "¥65.45",
            "选择付款方式",
            "花呗",
            "可用额度 ¥12000.00",
            "建设银行储蓄卡(1234)"
        )
        val parsed = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_ALIPAY,
            className = "com.alipay.android.msp.ui.views.MspContainerActivity",
            rawTexts = checkoutTexts,
            hasPasswordField = false,
            observedAtMs = 1_700_000_000_000L
        )
        assertNull("Unfinished Alipay checkout page must not be captured", parsed)
    }

    @Test
    fun alipayPaySuccessDoesNotMisattributeHuabeiPromoAsPaymentMethod() {
        val successTexts = listOf(
            "支付成功",
            "合成商户甲",
            "¥65.45",
            "花呗立减5元",
            "推荐开通花呗分期免息",
            "完成"
        )
        val parsed = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_ALIPAY,
            className = "com.alipay.android.msp.ui.views.MspContainerActivity",
            rawTexts = successTexts,
            hasPasswordField = false,
            observedAtMs = 1_700_000_006_000L
        )
        assertNotNull(parsed)
        assertEquals(6545L, parsed!!.amountMinor)
        assertFalse(
            "Promo text containing 花呗 must not be picked as paymentMethod without explicit label",
            parsed.paymentMethod.contains("花呗")
        )
    }

    @Test
    fun synthetic49sCrossChannelFlagsNeedsReviewAndAllowsExplicitUserMerge() = runBlocking {
        var clock = 1_700_000_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            isNetworkAvailable = { false },
            nowProvider = { clock },
            dedupWindowMs = 10_000L,
            mirrorWindowMs = 180_000L
        )

        // +0s: Unfinished checkout screen rejected by ScreenBillParser
        val checkoutCapture = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_ALIPAY,
            className = "com.alipay.android.msp.ui.views.MspContainerActivity",
            rawTexts = listOf("确认付款", "合成商户甲", "¥65.45", "花呗", "切换付款方式"),
            observedAtMs = clock
        )
        assertNull(checkoutCapture)

        // +13s: Alipay payment notification commits independently
        clock += 13_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成商户甲，实付65.45元",
                timestampMs = clock,
                sourceType = "notification",
                notificationId = "syn-alipay-1",
                merchantOverride = "合成商户甲"
            )
        )
        clock += 12_000L
        engine.flushExpired(forceAll = true)

        // +36s: Bank App notification with acquirer name -> kept independent & flagged NEEDS_REVIEW with relatedTxId
        clock = 1_700_000_036_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234的储蓄卡账户向合成收单网络科技有限公司支出人民币65.45元",
                timestampMs = clock,
                sourceType = "notification",
                notificationId = "syn-bank-app-1"
            )
        )
        clock += 11_000L
        engine.flushExpired(forceAll = true)

        // +49s: Bank SMS notification -> kept independent & flagged NEEDS_REVIEW with relatedTxId
        clock = 1_700_000_049_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "短信",
                title = "95533",
                content = "您尾号1234的储蓄卡向合成收单网络科技有限公司支出人民币65.45元，活期余额1000.00元。[建设银行]",
                timestampMs = clock,
                sourceType = "sms",
                notificationId = "syn-bank-sms-1"
            )
        )
        clock += 12_000L
        engine.flushExpired(forceAll = true)

        val active = store.listTransactions()
            .filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
            .sortedBy { it.occurredAtMs }
        assertEquals("Without shared strong orderId, must NEVER silently swallow; keep 3 rows with review links", 3, active.size)
        val primary = active[0]
        val bankAppTx = active[1]
        val bankSmsTx = active[2]
        assertEquals(TxStatus.RECORDED, primary.status)
        assertEquals("合成商户甲", primary.merchant)
        assertEquals(TxStatus.NEEDS_REVIEW, bankAppTx.status)
        assertEquals(primary.id, bankAppTx.relatedTxId)
        assertEquals(TxStatus.NEEDS_REVIEW, bankSmsTx.status)
        assertNotNull(bankSmsTx.relatedTxId)

        // User explicitly confirms merge of bankAppTx into primary -> safely merges and keeps primary merchant
        val merged = engine.mergeOfficialBillIntoTransaction(
            billTxId = bankAppTx.id,
            targetTxId = primary.id,
            expectedBillRevision = bankAppTx.revision,
            expectedTargetRevision = primary.revision
        )
        assertNotNull("User explicit merge of NEEDS_REVIEW cross-channel candidate must succeed", merged)
        assertEquals("合成商户甲", merged!!.first.merchant)
        val remaining = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, remaining.size)
    }

    @Test
    fun differentMerchantsSameCardSameAmountMustKeepTwoRowsBothInBufferAndPostCommit() = runBlocking {
        // Case A: Both arrive within 10s buffer window
        var clockA = 1_700_000_100_000L
        val storeA = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineA = LedgerEngine(storeA, isNetworkAvailable = { false }, nowProvider = { clockA }, dedupWindowMs = 10_000L)
        engineA.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成咖啡店，建设银行尾号1234，实付65.45元",
                timestampMs = clockA,
                notificationId = "diff-buf-1",
                merchantOverride = "合成咖啡店"
            )
        )
        clockA += 4_000L
        engineA.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234的储蓄卡在合成便利店消费人民币65.45元",
                timestampMs = clockA,
                notificationId = "diff-buf-2",
                merchantOverride = "合成便利店"
            )
        )
        clockA += 15_000L
        engineA.flushExpired(forceAll = true)
        val activeA = storeA.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("In-buffer different merchants same card same amount must keep 2 transactions", 2, activeA.size)

        // Case B: First already committed, second arrives 40s later within 2-minute window
        var clockB = 1_700_000_200_000L
        val storeB = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineB = LedgerEngine(storeB, isNetworkAvailable = { false }, nowProvider = { clockB }, dedupWindowMs = 10_000L)
        engineB.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成咖啡店，建设银行尾号1234，实付65.45元",
                timestampMs = clockB,
                notificationId = "diff-post-1",
                merchantOverride = "合成咖啡店"
            )
        )
        clockB += 15_000L
        engineB.flushExpired(forceAll = true)

        clockB += 25_000L
        engineB.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234的储蓄卡在合成便利店消费人民币65.45元",
                timestampMs = clockB,
                notificationId = "diff-post-2",
                merchantOverride = "合成便利店"
            )
        )
        clockB += 15_000L
        engineB.flushExpired(forceAll = true)
        val activeB = storeB.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Post-commit different merchants same card same amount must keep 2 transactions", 2, activeB.size)
        assertTrue("Distinct concrete merchants should remain RECORDED without false review link", activeB.all { it.status == TxStatus.RECORDED })
    }

    @Test
    fun consecutiveSameMerchantSameAmountSingleChannelEachNeverSwallowsBothInBufferAndPostCommit() = runBlocking {
        // Case A: Both arrive within 10s buffer window without shared strong ID or gateway link
        var clockA = 1_700_000_300_000L
        val storeA = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineA = LedgerEngine(storeA, isNetworkAvailable = { false }, nowProvider = { clockA }, dedupWindowMs = 10_000L)
        engineA.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成面馆，实付32.00元",
                timestampMs = clockA,
                notificationId = "same-buf-1",
                merchantOverride = "合成面馆"
            )
        )
        clockA += 4_000L
        engineA.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡向合成面馆消费32.00元",
                timestampMs = clockA,
                notificationId = "same-buf-2",
                merchantOverride = "合成面馆"
            )
        )
        clockA += 15_000L
        engineA.flushExpired(forceAll = true)
        val activeA = storeA.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("In-buffer consecutive same-merchant spends across uncorrelated channels must NOT swallow", 2, activeA.size)

        // Case B: First already committed, second arrives 35s later within 2-minute window
        var clockB = 1_700_000_400_000L
        val storeB = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineB = LedgerEngine(storeB, isNetworkAvailable = { false }, nowProvider = { clockB }, dedupWindowMs = 10_000L)
        engineB.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成面馆，实付32.00元",
                timestampMs = clockB,
                notificationId = "same-post-1",
                merchantOverride = "合成面馆"
            )
        )
        clockB += 15_000L
        engineB.flushExpired(forceAll = true)

        clockB += 20_000L
        engineB.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡向合成面馆消费32.00元",
                timestampMs = clockB,
                notificationId = "same-post-2",
                merchantOverride = "合成面馆"
            )
        )
        clockB += 15_000L
        engineB.flushExpired(forceAll = true)
        val activeB = storeB.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Post-commit consecutive same-merchant spends must NOT swallow; keep 2 rows", 2, activeB.size)
        assertEquals(1, activeB.count { it.status == TxStatus.NEEDS_REVIEW && it.relatedTxId != null })
    }

    @Test
    fun wechatAndAlipaySameAmountWithinTwoMinutesMustNotMergeOrLink() = runBlocking {
        var clock = 1_700_000_500_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "你已成功向合成便利店付款12.00元",
                timestampMs = clock,
                notificationId = "ali-1",
                merchantOverride = "合成便利店"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "微信支付凭证：向合成便利店付款12.00元",
                timestampMs = clock,
                notificationId = "wx-1",
                merchantOverride = "合成便利店"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val activeTxs = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("WeChat and Alipay must NEVER merge with each other", 2, activeTxs.size)
        assertTrue(activeTxs.all { it.relatedTxId == null })
    }

    @Test
    fun diagnosticBundleNeverLeaksRescuedMerchantAmountNameOrSentinelMime() = runBlocking {
        var clock = 1_700_000_600_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 1. Ingest a real transaction with privacy sentinels, ignore it, then RESCUE it (writes USER_RESCUE log with merchant & amount!)
        val sentinelMerchant = "哨兵商户Alpha"
        val sentinelPerson = "哨兵联系人张三"
        val sentinelShortCode = "SC9981"
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "向${sentinelMerchant}(${sentinelPerson})付款65.45元",
                timestampMs = clock,
                notificationId = "sentinel-tx-1",
                merchantOverride = sentinelMerchant
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)
        val tx = store.listTransactions().single()
        engine.markAsIgnored(tx.id, expectedRevision = tx.revision)
        val ignoredTx = store.getTransaction(tx.id)!!
        engine.rescueIgnored(ignoredTx.id, newDirection = TxDirection.EXPENSE, expectedRevision = ignoredTx.revision)

        // Verify legacy AuditLogEntry actually recorded USER_RESCUE with raw merchant/amount
        val auditLogs = store.listLogs(limit = 40)
        assertTrue("Precondition: USER_RESCUE audit log must exist", auditLogs.any { it.stage == "USER_RESCUE" })

        // 2. Record external intent with privacy sentinels embedded inside raw MIME parameter & arbitrary fields
        val buf = DiagnosticLogBuffer(capacity = 3, nowProvider = { clock += 1000L; clock })
        for (i in 1..5) {
            buf.record(
                category = "INTENT",
                action = "EXTERNAL_INTAKE",
                fields = mapOf(
                    "intentAction" to "android.intent.action.VIEW",
                    "mime" to "text/csv; name=${sentinelPerson}_${sentinelMerchant}_${sentinelShortCode}",
                    "sniffKind" to "BILL_ARCHIVE_OR_TABLE",
                    "uriCount" to i,
                    "merchant" to sentinelMerchant,
                    "outcome" to "自由文本_${sentinelShortCode}_6222021234567890123"
                )
            )
        }
        assertEquals(3, buf.snapshotEvents().size)

        val env = DiagnosticEnvSnapshot(
            versionName = "0.2.0-beta.7",
            versionCode = 8,
            androidSdk = 35,
            manufacturer = "TestOEM",
            model = "TestDevice",
            listenerConnected = true,
            accessibilityConnected = false,
            ignoringBatteryOpt = true,
            aiMode = "local",
            totalActiveTx = 1,
            needsReviewTx = 0,
            ignoredTx = 0,
            lastExitReason = "无历史退出记录"
        )
        val bundle = buf.formatDiagnosticBundle(
            env = env,
            txSamples = engine.exportSanitizedDebugSamples(limit = 40),
            auditLogs = auditLogs
        )

        // Strict zero-leakage assertions
        assertFalse("Rescued merchant must NEVER appear in diagnostic bundle", bundle.contains(sentinelMerchant))
        assertFalse("Sentinel person name must NEVER appear in diagnostic bundle", bundle.contains(sentinelPerson))
        assertFalse("Sentinel short code must NEVER appear in diagnostic bundle", bundle.contains(sentinelShortCode))
        assertFalse("Transaction amount 65.45 must NEVER appear in diagnostic bundle", bundle.contains("65.45"))
        assertFalse("Card number must NEVER appear in diagnostic bundle", bundle.contains("6222021234567890123"))

        // Positive structural assertions
        assertTrue(bundle.contains("0.2.0-beta.7(8)"))
        assertTrue(bundle.contains("mime=CSV"))
        assertTrue(bundle.contains("outcome=OTHER_OUTCOME"))
        assertTrue(bundle.contains("USER_RESCUE"))
    }

    @Test
    fun inBufferSharedCardTailWithoutStrongIdMustKeepTwoRowsAndFlagReview() = runBlocking {
        var clock = 1_700_000_700_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // Both sides carry the same card tail 1234, same merchant, same amount, 4s apart, distinct notificationIds, NO shared externalId
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成面馆，建设银行尾号1234，实付32.00元",
                timestampMs = clock,
                notificationId = "tail-buf-1",
                merchantOverride = "合成面馆"
            )
        )
        clock += 4_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234的储蓄卡向合成面馆消费32.00元",
                timestampMs = clock,
                notificationId = "tail-buf-2",
                merchantOverride = "合成面馆"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Shared card tail alone inside 10s buffer must NEVER auto-merge; keep 2 rows", 2, active.size)
        assertEquals(1, active.count { it.status == TxStatus.NEEDS_REVIEW && it.relatedTxId != null })
    }

    @Test
    fun inBufferPaymentGatewayHintWithoutStrongIdMustKeepTwoRowsAndFlagReview() = runBlocking {
        var clock = 1_700_000_800_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // Bank alert explicitly mentions gateway name (支付宝 / 财付通), same merchant, same amount, 4s apart, NO shared externalId
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成面馆，实付32.00元",
                timestampMs = clock,
                notificationId = "gw-buf-1",
                merchantOverride = "合成面馆"
            )
        )
        clock += 4_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡消费32.00元，商户：支付宝-合成面馆",
                timestampMs = clock,
                notificationId = "gw-buf-2",
                merchantOverride = "合成面馆"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Gateway name hint alone inside 10s buffer must NEVER auto-merge; keep 2 rows", 2, active.size)
        assertEquals(1, active.count { it.status == TxStatus.NEEDS_REVIEW && it.relatedTxId != null })
    }

    @Test
    fun diagnosticMimeClassificationPreservesCsvAndImageWithoutDoubleClassification() {
        var clock = 1_700_000_900_000L
        val buf = DiagnosticLogBuffer(capacity = 10, nowProvider = { clock += 1000L; clock })

        // Raw intent MIME strings (single classification in DiagnosticLogBuffer)
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE",
            fields = mapOf("intentAction" to "android.intent.action.VIEW", "mime" to "text/csv", "sniffKind" to "BILL_ARCHIVE_OR_TABLE")
        )
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE",
            fields = mapOf("intentAction" to "android.intent.action.SEND", "mime" to "image/png", "sniffKind" to "IMAGE")
        )
        // Idempotency guard: already-classified tokens must also stay CSV / IMAGE, never OTHER_MIME
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE",
            fields = mapOf("intentAction" to "android.intent.action.VIEW", "mime" to DiagnosticLogBuffer.classifyMimeCategory("text/csv"))
        )
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE",
            fields = mapOf("intentAction" to "android.intent.action.SEND", "mime" to DiagnosticLogBuffer.classifyMimeCategory("image/png"))
        )

        val events = buf.snapshotEvents()
        assertEquals(4, events.size)
        assertEquals("CSV", events[0].fields["mime"])
        assertEquals("IMAGE", events[1].fields["mime"])
        assertEquals("CSV", events[2].fields["mime"])
        assertEquals("IMAGE", events[3].fields["mime"])
    }

    @Test
    fun inBufferSplitPartDifferentMerchantMustKeepTwoRows() = runBlocking {
        var clock = 1_700_001_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 25.00 composite payment (10.00 balance + 15.00 bank card) stays in buffer
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "向合成超市付款，微信余额 10 元＋银行卡 15 元，订单实付 25 元",
                timestampMs = clock,
                notificationId = "split-buf-main-1",
                merchantOverride = "合成超市"
            )
        )
        // 4s later, independent 15.00 spend at another merchant arrives while composite is still in buffer
        clock += 4_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡在合成书店消费人民币15.00元",
                timestampMs = clock,
                notificationId = "split-buf-indep-2",
                merchantOverride = "合成书店"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("In-buffer 15.00 independent spend at another merchant must NOT merge into 25.00 composite", 2, active.size)
        assertEquals(4000L, active.sumOf { it.amountMinor })
    }

    @Test
    fun postCommitSplitPartDifferentMerchantMustKeepTwoRows() = runBlocking {
        var clock = 1_700_001_100_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 25.00 composite payment commits first
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "向合成超市付款，微信余额 10 元＋银行卡 15 元，订单实付 25 元",
                timestampMs = clock,
                notificationId = "split-post-main-1",
                merchantOverride = "合成超市"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // 15s later (within 2-minute window), independent 15.00 spend at another merchant arrives
        clock += 15_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡在合成书店消费人民币15.00元",
                timestampMs = clock,
                notificationId = "split-post-indep-2",
                merchantOverride = "合成书店"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Post-commit 15.00 independent spend at another merchant must NOT attach to 25.00 composite", 2, active.size)
        assertEquals(4000L, active.sumOf { it.amountMinor })
        assertTrue("Distinct concrete merchants should remain RECORDED", active.all { it.status == TxStatus.RECORDED })
    }

    @Test
    fun splitPartWithSharedStrongIdStillLinksBothInBufferAndPostCommit() = runBlocking {
        // Case A: In-buffer linking with shared strong externalId
        var clockA = 1_700_001_200_000L
        val storeA = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineA = LedgerEngine(storeA, isNetworkAvailable = { false }, nowProvider = { clockA }, dedupWindowMs = 10_000L)
        engineA.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "向合成超市付款，微信余额 10 元＋银行卡 15 元，订单实付 25 元",
                timestampMs = clockA,
                notificationId = "split-ok-buf-1",
                externalId = "ord-split-shared-a",
                merchantOverride = "合成超市"
            )
        )
        clockA += 3_000L
        engineA.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡消费人民币15.00元，商户：财付通-合成超市",
                timestampMs = clockA,
                notificationId = "split-ok-buf-2",
                externalId = "ord-split-shared-a"
            )
        )
        clockA += 15_000L
        engineA.flushExpired(forceAll = true)
        val activeA = storeA.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("In-buffer split part with shared strong ID must link into 1 transaction", 1, activeA.size)
        assertEquals(2500L, activeA.single().amountMinor)
        assertEquals(2, storeA.listSourcesForTransaction(activeA.single().id).size)

        // Case B: Post-commit linking with shared strong externalId
        var clockB = 1_700_001_300_000L
        val storeB = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineB = LedgerEngine(storeB, isNetworkAvailable = { false }, nowProvider = { clockB }, dedupWindowMs = 10_000L)
        engineB.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "向合成超市付款，微信余额 10 元＋银行卡 15 元，订单实付 25 元",
                timestampMs = clockB,
                notificationId = "split-ok-post-1",
                externalId = "ord-split-shared-b",
                merchantOverride = "合成超市"
            )
        )
        clockB += 15_000L
        engineB.flushExpired(forceAll = true)

        clockB += 15_000L
        engineB.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡消费人民币15.00元，商户：财付通-合成超市",
                timestampMs = clockB,
                notificationId = "split-ok-post-2",
                externalId = "ord-split-shared-b"
            )
        )
        clockB += 15_000L
        engineB.flushExpired(forceAll = true)
        val activeB = storeB.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Post-commit split part with shared strong ID must link into 1 transaction", 1, activeB.size)
        assertEquals(2500L, activeB.single().amountMinor)
        assertEquals(2, storeB.listSourcesForTransaction(activeB.single().id).size)
    }

    @Test
    fun detailHydrationResolvesNotificationEqualMergeCandidateAndMergesWithUndo() = runBlocking {
        var clock = 1_700_001_400_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 1. Payment app notification commits
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成商户甲，实付65.45元",
                timestampMs = clock,
                notificationId = "detail-eq-1",
                merchantOverride = "合成商户甲"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // 2. Bank alert arrives 25s later (acquirer name, no shared strong ID) -> NEEDS_REVIEW with relatedTxId
        clock += 25_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡向合成收单网络科技有限公司支出人民币65.45元",
                timestampMs = clock,
                notificationId = "detail-eq-2"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val activeBefore = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeBefore.size)
        val primary = activeBefore.first { it.status == TxStatus.RECORDED }
        val bankTx = activeBefore.first { it.status == TxStatus.NEEDS_REVIEW }

        // 3. Simulate opening transaction detail directly from list -> findDetailMergeAction MUST resolve EqualMerge
        val action = engine.findDetailMergeAction(bankTx.id)
        assertTrue("Notification NEEDS_REVIEW candidate must resolve EqualMerge on detail open", action is LedgerEngine.DetailMergeAction.EqualMerge)
        assertEquals(primary.id, action!!.target.id)

        // 4. User confirms merge -> monthly expense drops to 65.45, 2 sources preserved, undo restores both
        val merged = engine.mergeOfficialBillIntoTransaction(
            billTxId = bankTx.id,
            targetTxId = action.target.id,
            expectedBillRevision = bankTx.revision,
            expectedTargetRevision = action.target.revision
        )
        assertNotNull(merged)
        assertEquals(6545L, engine.getSummary(clock).byCurrency["CNY"]!!.netPersonalExpenseMinor)
        assertEquals(2, store.listSourcesForTransaction(primary.id).size)

        assertTrue("Merge must be undoable", engine.undoChange(merged!!.second.opId))
        assertEquals(13090L, engine.getSummary(clock).byCurrency["CNY"]!!.netPersonalExpenseMinor)
    }

    @Test
    fun detailHydrationResolvesSplitFundingCandidateLinks25AndSupportsUndo() = runBlocking {
        var clock = 1_700_001_500_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 1. 25.00 composite payment (10.00 balance + 15.00 bank card) without strong ID commits first
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "向合成超市付款，微信余额 10 元＋银行卡 15 元，订单实付 25 元",
                timestampMs = clock,
                notificationId = "detail-split-1",
                merchantOverride = "合成超市"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // 2. 15.00 bank card debit for same merchant arrives 15s later without strong ID -> kept independent as NEEDS_REVIEW
        clock += 15_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡消费人民币15.00元，商户：财付通-合成超市",
                timestampMs = clock,
                notificationId = "detail-split-2"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val activeBefore = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeBefore.size)
        assertEquals(4000L, engine.getSummary(clock).byCurrency["CNY"]!!.netPersonalExpenseMinor)
        val compositeTx = activeBefore.first { it.amountMinor == 2500L }
        val splitTx = activeBefore.first { it.amountMinor == 1500L }
        assertEquals(TxStatus.NEEDS_REVIEW, splitTx.status)
        assertEquals(compositeTx.id, splitTx.relatedTxId)

        // 3. Equal-amount merge MUST still reject 15.00 into 25.00
        assertNull(
            "Equal-amount merge guard must stay intact and reject 15.00 into 25.00",
            engine.mergeOfficialBillIntoTransaction(splitTx.id, compositeTx.id, splitTx.revision, compositeTx.revision)
        )

        // 4. Opening detail resolves SplitFundingLink; explicit user link reduces monthly total to 25.00 with 2 sources
        val action = engine.findDetailMergeAction(splitTx.id)
        assertTrue("15.00 split candidate must resolve SplitFundingLink on detail open", action is LedgerEngine.DetailMergeAction.SplitFundingLink)
        assertEquals(compositeTx.id, action!!.target.id)

        val linked = engine.linkSplitFundingCandidate(
            splitTxId = splitTx.id,
            compositeTxId = action.target.id,
            expectedSplitRevision = splitTx.revision,
            expectedCompositeRevision = action.target.revision
        )
        assertNotNull(linked)
        val activeAfter = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(1, activeAfter.size)
        assertEquals(2500L, engine.getSummary(clock).byCurrency["CNY"]!!.netPersonalExpenseMinor)
        val linksAfter = store.listSourcesForTransaction(compositeTx.id)
        assertEquals(2, linksAfter.size)
        assertTrue(linksAfter.any { it.second.linkRole == SourceLinkRole.SPLIT_FUNDING })

        // 5. Undo restores both independent transactions (25.00 + 15.00 = 40.00) and their original source links
        assertTrue("Explicit split link must be undoable", engine.undoChange(linked!!.second.opId))
        val activeUndone = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeUndone.size)
        assertEquals(4000L, engine.getSummary(clock).byCurrency["CNY"]!!.netPersonalExpenseMinor)
        assertEquals(1, store.listSourcesForTransaction(compositeTx.id).size)
        assertEquals(1, store.listSourcesForTransaction(splitTx.id).size)
    }

    @Test
    fun refundThenBankIncomeWithoutStrongIdMergesToSingleRefundAndSupportsUndo() = runBlocking {
        var clock = 1_700_001_600_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 1. WeChat refund 38.00 arrives first without externalId (matching real WalletNotificationListenerService)
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "退款通知",
                content = "合成外卖退款38.00元已退回招商银行尾号1234",
                timestampMs = clock,
                notificationId = "ref-order1-wx"
            )
        )
        // 2. Bank card credit 38.00 arrives 1s later without externalId
        clock += 1_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                title = "动账提醒",
                content = "您尾号1234储蓄卡入账人民币38.00元，对方：财付通-合成外卖",
                timestampMs = clock,
                notificationId = "ref-order1-bank"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val activeBefore = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Without shared strong ID, both notifications must be kept before user confirmation", 2, activeBefore.size)
        val refundTx = activeBefore.first { it.direction == TxDirection.REFUND }
        val bankIncomeTx = activeBefore.first { it.direction == TxDirection.INCOME }
        assertEquals(TxStatus.NEEDS_REVIEW, bankIncomeTx.status)
        assertEquals(refundTx.id, bankIncomeTx.relatedTxId)
        assertEquals(3800L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)

        // 3. Detail hydration resolves EqualMerge for REFUND <-> INCOME
        val action = engine.findDetailMergeAction(bankIncomeTx.id)
        assertTrue("Bank income NEEDS_REVIEW candidate must resolve EqualMerge against refund", action is LedgerEngine.DetailMergeAction.EqualMerge)
        assertEquals(refundTx.id, action!!.target.id)

        // 4. User confirms merge -> single REFUND, 2 sources, zero inflated income
        val merged = engine.mergeOfficialBillIntoTransaction(
            billTxId = bankIncomeTx.id,
            targetTxId = action.target.id,
            expectedBillRevision = bankIncomeTx.revision,
            expectedTargetRevision = action.target.revision
        )
        assertNotNull(merged)
        val activeAfter = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(1, activeAfter.size)
        assertEquals(TxDirection.REFUND, activeAfter.single().direction)
        assertEquals(2, store.listSourcesForTransaction(activeAfter.single().id).size)
        assertEquals(0L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)

        // 5. Undo restores both records and original source links
        assertTrue("Refund-income merge must be undoable", engine.undoChange(merged!!.second.opId))
        val activeUndone = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeUndone.size)
        assertEquals(3800L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)
        assertEquals(1, store.listSourcesForTransaction(refundTx.id).size)
        assertEquals(1, store.listSourcesForTransaction(bankIncomeTx.id).size)
    }

    @Test
    fun bankIncomeThenRefundWithoutStrongIdUpgradesToSingleRefundAndSupportsUndo() = runBlocking {
        var clock = 1_700_001_700_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 1. Bank card credit 38.00 arrives first without externalId and commits as INCOME
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                title = "动账提醒",
                content = "您尾号1234储蓄卡入账人民币38.00元，对方：财付通-合成外卖",
                timestampMs = clock,
                notificationId = "ref-order2-bank"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // 2. WeChat refund 38.00 arrives 20s later without externalId -> linked as NEEDS_REVIEW against bank INCOME
        clock += 20_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "退款通知",
                content = "合成外卖退款38.00元已退回招商银行尾号1234",
                timestampMs = clock,
                notificationId = "ref-order2-wx"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val activeBefore = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeBefore.size)
        val bankIncomeTx = activeBefore.first { it.direction == TxDirection.INCOME }
        val refundTx = activeBefore.first { it.direction == TxDirection.REFUND }
        assertEquals(TxStatus.NEEDS_REVIEW, refundTx.status)
        assertEquals(bankIncomeTx.id, refundTx.relatedTxId)
        assertEquals(3800L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)

        // 3. Detail hydration resolves EqualMerge for REFUND -> INCOME
        val action = engine.findDetailMergeAction(refundTx.id)
        assertTrue("WeChat refund NEEDS_REVIEW candidate must resolve EqualMerge against earlier bank income", action is LedgerEngine.DetailMergeAction.EqualMerge)
        assertEquals(bankIncomeTx.id, action!!.target.id)

        // 4. User confirms merge -> upgrades surviving record to REFUND, 2 sources, zero inflated income
        val merged = engine.mergeOfficialBillIntoTransaction(
            billTxId = refundTx.id,
            targetTxId = action.target.id,
            expectedBillRevision = refundTx.revision,
            expectedTargetRevision = action.target.revision
        )
        assertNotNull(merged)
        val activeAfter = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(1, activeAfter.size)
        assertEquals(TxDirection.REFUND, activeAfter.single().direction)
        assertEquals(2, store.listSourcesForTransaction(activeAfter.single().id).size)
        assertEquals(0L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)

        // 5. Undo restores original bank INCOME + WeChat REFUND (NEEDS_REVIEW) and 1 source each
        assertTrue("Upgraded refund-income merge must be undoable", engine.undoChange(merged!!.second.opId))
        val activeUndone = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeUndone.size)
        assertEquals(TxDirection.INCOME, store.getTransaction(bankIncomeTx.id)!!.direction)
        assertEquals(TxDirection.REFUND, store.getTransaction(refundTx.id)!!.direction)
        assertEquals(3800L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)
        assertEquals(1, store.listSourcesForTransaction(bankIncomeTx.id).size)
        assertEquals(1, store.listSourcesForTransaction(refundTx.id).size)
    }

    @Test
    fun expenseThenBankIncomeThenRefundWithoutStrongIdPreservesReviewLinkMergesAndRestoresExpenseLink() = runBlocking {
        var clock = 1_700_001_800_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // 1. Original 38.00 expense is already recorded
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "向合成外卖付款38.00元",
                timestampMs = clock,
                notificationId = "ref-order3-exp"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // 2. Later, bank card credit 38.00 arrives first without strong ID and commits as INCOME
        clock += 600_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                title = "动账提醒",
                content = "您尾号1234储蓄卡入账人民币38.00元，对方：财付通-合成外卖",
                timestampMs = clock,
                notificationId = "ref-order3-bank"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // 3. 20s later, WeChat refund 38.00 arrives without strong ID -> must keep relatedTxId pointing to bank INCOME (not overwritten by expense)
        clock += 20_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "退款通知",
                content = "合成外卖退款38.00元已退回招商银行尾号1234",
                timestampMs = clock,
                notificationId = "ref-order3-wx"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val activeBefore = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(3, activeBefore.size)
        val expenseTx = activeBefore.first { it.direction == TxDirection.EXPENSE }
        val bankIncomeTx = activeBefore.first { it.direction == TxDirection.INCOME }
        val refundTx = activeBefore.first { it.direction == TxDirection.REFUND }
        assertEquals(TxStatus.NEEDS_REVIEW, refundTx.status)
        assertEquals("Pending review refund must point to bank INCOME candidate, not original expense", bankIncomeTx.id, refundTx.relatedTxId)
        assertEquals(3800L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)

        // 4. Detail hydration resolves EqualMerge(bankIncomeTx)
        val action = engine.findDetailMergeAction(refundTx.id)
        assertTrue("Pending refund must resolve EqualMerge against bank INCOME even when original expense exists", action is LedgerEngine.DetailMergeAction.EqualMerge)
        assertEquals(bankIncomeTx.id, action!!.target.id)

        // 5. User confirms merge -> single REFUND with 2 sources, restored relatedTxId -> original expense, zero inflated income
        val merged = engine.mergeOfficialBillIntoTransaction(
            billTxId = refundTx.id,
            targetTxId = action.target.id,
            expectedBillRevision = refundTx.revision,
            expectedTargetRevision = action.target.revision
        )
        assertNotNull(merged)
        val activeAfter = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(2, activeAfter.size)
        val survivingRefunds = activeAfter.filter { it.direction == TxDirection.REFUND }
        assertEquals(1, survivingRefunds.size)
        val survivingRefund = survivingRefunds.single()
        assertEquals("Merged refund must restore link to original expense", expenseTx.id, survivingRefund.relatedTxId)
        assertEquals(2, store.listSourcesForTransaction(survivingRefund.id).size)
        val summaryAfter = engine.getSummary(clock).byCurrency["CNY"]!!
        assertEquals(0L, summaryAfter.totalIncomeMinor)
        assertEquals(0L, summaryAfter.netPersonalExpenseMinor)

        // 6. Undo restores all 3 records, directions, candidate link, and 1 source each
        assertTrue("Merged refund-income must be undoable", engine.undoChange(merged!!.second.opId))
        val activeUndone = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(3, activeUndone.size)
        assertEquals(TxDirection.INCOME, store.getTransaction(bankIncomeTx.id)!!.direction)
        assertEquals(TxDirection.REFUND, store.getTransaction(refundTx.id)!!.direction)
        assertEquals(bankIncomeTx.id, store.getTransaction(refundTx.id)!!.relatedTxId)
        assertEquals(3800L, engine.getSummary(clock).byCurrency["CNY"]!!.totalIncomeMinor)
        assertEquals(1, store.listSourcesForTransaction(expenseTx.id).size)
        assertEquals(1, store.listSourcesForTransaction(bankIncomeTx.id).size)
        assertEquals(1, store.listSourcesForTransaction(refundTx.id).size)
    }
}

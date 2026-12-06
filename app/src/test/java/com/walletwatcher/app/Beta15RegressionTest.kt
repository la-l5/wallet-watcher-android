package com.walletwatcher.app

import com.walletwatcher.app.core.DeepSeekClassifierClient
import com.walletwatcher.app.core.GatekeeperAction
import com.walletwatcher.app.core.GatekeeperDecision
import com.walletwatcher.app.core.GatekeeperReasonCode
import com.walletwatcher.app.core.GatekeeperResult
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenPageKind
import com.walletwatcher.app.core.SecureCloudAiStore
import com.walletwatcher.app.core.SecureKeyCipher
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Beta.15 regressions (100% synthetic data):
 * - Opt-in high-confidence cross-channel auto-merge (same-card tight coupling, wallet+bank, high-confidence AI)
 * - In-place merchant/category/paymentMethod upgrade when generic/unknown arrives first
 * - Full source preservation + 1-tap splitMergedTransaction back into 2 independent records
 * - Strict local safety redlines: same-card balance conflict, distinct concrete merchants, ambiguous multi-candidates
 * - Explicit toggle off preserves conservative NEEDS_REVIEW behavior
 */
class Beta15RegressionTest {

    private class FakeCipher : SecureKeyCipher {
        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(12) { (it + 7).toByte() }
            val tag = ByteArray(16) { (it + 3).toByte() }
            val body = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor 0x3C).toByte() }
            return iv + body + tag
        }

        override fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray {
            val body = ciphertextWithIv.copyOfRange(12, ciphertextWithIv.size - 16)
            return ByteArray(body.size) { i -> (body[i].toInt() xor 0x3C).toByte() }
        }
    }

    private fun newTempCloudStore(): SecureCloudAiStore {
        val dir = File(System.getProperty("java.io.tmpdir"), "ww_b15_${UUID.randomUUID()}")
        dir.mkdirs()
        return SecureCloudAiStore(dir, FakeCipher())
    }

    @Test
    fun sameCardBankSmsAndDelayedBankAppAutoMergeAndCanSplitBack() {
        var now = 1_765_022_121_000L // synthetic timestamp
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. Bank SMS arrives with concrete synthetic merchant
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-sms-1",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日19时55分向合成商城-示例网络科技支出人民币3.00元，活期余额200.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. Bank App arrives 70s later with unknown merchant, same card tail 8841
        now += 68_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-app-1",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日19时55分支出人民币3.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Same-card SMS + delayed App must auto-merge into 1 record", 1, active.size)
        val merged = active.single()
        assertEquals(TxStatus.RECORDED, merged.status)
        assertTrue("Concrete merchant must be preserved", merged.merchant.contains("合成商城"))
        assertTrue("Bank card tail must be preserved", merged.paymentMethod.contains("8841"))
        assertEquals(2, merged.mergedNotifications)

        val linkedSources = store.listSourcesForTransaction(merged.id)
        assertEquals("Both original sources must be preserved", 2, linkedSources.size)

        // 3. 1-tap split back into 2 independent transactions
        val splitRes = engine.splitMergedTransaction(merged.id, merged.revision)
        assertNotNull("Auto-merged record must support 1-tap split back", splitRes)
        val afterSplit = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Splitting must restore 2 independent transactions", 2, afterSplit.size)
    }

    @Test
    fun unknownBankAppFirstThenConcreteBankSmsUpgradesMerchantInPlace() {
        var now = 1_765_014_509_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. Unknown merchant bank App alert arrives first
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-app-first",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日17时48分支出人民币18.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. Concrete merchant bank SMS arrives 25s later
        now += 23_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-sms-second",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日17时48分向合成咖啡馆消费支出人民币18.00元，活期余额182.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(1, active.size)
        val tx = active.single()
        assertEquals(TxStatus.RECORDED, tx.status)
        assertTrue("Unknown merchant must be upgraded to concrete merchant", tx.merchant.contains("合成咖啡馆"))
        assertEquals("餐饮", tx.category)
        assertEquals(2, store.listSourcesForTransaction(tx.id).size)

        // Split back along exact merge boundary MUST restore original pre-upgrade metadata on primary!
        val splitRes = engine.splitMergedTransaction(tx.id, tx.revision)
        assertNotNull("Boundary split must succeed", splitRes)
        val restoredPrimary = store.getTransaction(tx.id)!!
        val restoredIncoming = splitRes!!.first.first { it.id != tx.id }
        assertEquals("Primary merchant must restore to pre-upgrade 未知商户", "未知商户", restoredPrimary.merchant)
        assertEquals("Primary category must restore to pre-upgrade 日用", "日用", restoredPrimary.category)
        assertEquals(listOf("中国建设银行"), restoredPrimary.sourceChannels)
        assertEquals(1, store.listSourcesForTransaction(restoredPrimary.id).size)
        assertTrue("Split-back incoming tx must retain concrete merchant", restoredIncoming.merchant.contains("合成咖啡馆"))
        assertEquals("Split-back incoming tx must retain inferred category", "餐饮", restoredIncoming.category)
        assertEquals(listOf("银行短信"), restoredIncoming.sourceChannels)
        assertEquals(1, store.listSourcesForTransaction(restoredIncoming.id).size)
    }

    @Test
    fun walletAndBankSmsWithExplicitFundingAccountAndGatewayAutoMerge() {
        var now = 1_765_018_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. WeChat payment with explicit bank + 4-digit card tail funding
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.tencent.mm",
                appName = "微信",
                sourceType = "notification",
                notificationId = "b15-wx-1",
                title = "微信支付",
                content = "使用建设银行储蓄卡(8841)已支付¥12.50",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. Bank SMS arrives 15s later with matching bank, card tail 8841, AND matching 财付通 gateway
        now += 13_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-sms-wx",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日18时46分向财付通-合成奶茶铺消费支出人民币12.50元，活期余额169.50元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(1, active.size)
        val tx = active.single()
        assertEquals(TxStatus.RECORDED, tx.status)
        assertTrue("Merchant must upgrade from unknown", tx.merchant.contains("合成奶茶铺"))
        assertTrue("Payment method must preserve bank card tail", tx.paymentMethod.contains("8841"))
    }

    @Test
    fun sameCardBalanceConflictBlocksAutoMergeEvenWithHighConfidenceAi() {
        var now = 1_765_020_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val cloudStore = newTempCloudStore()
        cloudStore.saveSettings(
            enabled = true,
            model = DeepSeekClassifierClient.DEFAULT_MODEL,
            newApiKey = "sk-synthetic-b15-test-key",
            autoGateEnabled = true,
            autoMergeHighConfidence = true
        )
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            cloudAiStore = cloudStore,
            autoMergeHighConfidenceProvider = { true },
            gatekeeperEvaluator = { _, _, proj, _, _, _, _ ->
                val targetId = proj.candidates.firstOrNull()?.realTxId
                GatekeeperResult.Success(
                    GatekeeperDecision(
                        action = if (targetId != null) GatekeeperAction.SUGGEST_MERGE else GatekeeperAction.KEEP_NEW,
                        suggestedTargetTxId = targetId,
                        suggestedCategory = null,
                        suggestedMerchant = null,
                        reasonCode = GatekeeperReasonCode.SAME_PURCHASE_CROSS_CHANNEL,
                        confidence = 0.98
                    )
                )
            }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. First charge: balance 100.00
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-bal-1",
                title = "95533",
                content = "您尾号8841的储蓄卡12月6日19时20分支出人民币5.00元，活期余额100.00元。[建设银行]",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        // 2. Second rapid identical charge on same card: balance 95.00 (different balance!)
        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-bal-2",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日19时20分支出人民币5.00元，活期余额95.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Same-card balance conflict MUST block auto-merge even with AI confidence 0.98", 2, active.size)
    }

    @Test
    fun distinctConcreteMerchantsNeverAutoMerge() {
        var now = 1_765_025_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        engine.ingestNotification(
            RawNotification(
                appPackage = "com.eg.android.AlipayGphone",
                appName = "支付宝",
                sourceType = "notification",
                notificationId = "b15-m1",
                title = "支付成功",
                content = "向合成咖啡店付款¥6.00",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        now += 15_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-m2",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日20时43分向合成书店消费支出人民币6.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Distinct concrete merchants MUST stay 2 independent records", 2, active.size)
    }

    @Test
    fun highConfidenceAiAutoMergesDelayedCrossChannelRecord() {
        var now = 1_765_030_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val cloudStore = newTempCloudStore()
        cloudStore.saveSettings(
            enabled = true,
            model = DeepSeekClassifierClient.DEFAULT_MODEL,
            newApiKey = "sk-synthetic-b15-ai-key",
            autoGateEnabled = true,
            autoMergeHighConfidence = true
        )
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            cloudAiStore = cloudStore,
            autoMergeHighConfidenceProvider = { true },
            gatekeeperEvaluator = { _, _, proj, _, _, _, _ ->
                val targetId = proj.candidates.firstOrNull()?.realTxId
                GatekeeperResult.Success(
                    GatekeeperDecision(
                        action = if (targetId != null) GatekeeperAction.SUGGEST_MERGE else GatekeeperAction.KEEP_NEW,
                        suggestedTargetTxId = targetId,
                        suggestedCategory = "购物",
                        suggestedMerchant = null,
                        reasonCode = GatekeeperReasonCode.SAME_PURCHASE_CROSS_CHANNEL,
                        confidence = 0.92
                    )
                )
            }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. WeChat notification with explicit funding account (bank + 4-digit card tail)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.tencent.mm",
                appName = "微信",
                sourceType = "notification",
                notificationId = "b15-ai-1",
                title = "微信支付",
                content = "使用建设银行储蓄卡(8841)已支付¥29.90",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        // 2. Bank SMS arrives 180s later (beyond local 90s wallet+bank window, but within 5min + AI 0.92 confirmation)
        now += 178_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-ai-2",
                title = "95533",
                content = "【建设银行】您账户8841向财付通-合成百货消费支出人民币29.90元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("High-confidence AI confirmation must auto-merge delayed cross-channel pair", 1, active.size)
        val merged = active.single()
        assertEquals(TxStatus.RECORDED, merged.status)
        assertTrue(merged.merchant.contains("合成百货"))
        assertEquals(2, store.listSourcesForTransaction(merged.id).size)
    }

    @Test
    fun disablingAutoMergePreservesConservativeNeedsReview() {
        var now = 1_765_035_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { false }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-off-1",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日22时00分向合成便利店支出人民币3.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        now += 30_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-off-2",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日22时00分支出人民币3.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("When auto-merge is OFF, both rows must stay independent", 2, active.size)
        assertEquals(1, active.count { it.status == TxStatus.NEEDS_REVIEW })
    }

    @Test
    fun independentBankIncomeAndWalletRefundNeverAutoMerge() {
        var now = 1_765_040_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. Independent bank income (unknown merchant)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-inc-1",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日22时10分收入人民币50.00元，活期余额300.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. Wallet refund of same amount 45s later -> MUST NOT swallow independent INCOME or change its direction
        now += 43_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.tencent.mm",
                appName = "微信",
                sourceType = "notification",
                notificationId = "b15-ref-1",
                title = "微信支付",
                content = "商户合成服饰已向您退款¥50.00",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("INCOME and REFUND without strong ID MUST stay 2 independent rows", 2, active.size)
        assertEquals("Original bank INCOME direction must remain intact", 1, active.count { it.direction == TxDirection.INCOME })
        assertEquals("Wallet REFUND must remain independent", 1, active.count { it.direction == TxDirection.REFUND })
    }

    @Test
    fun independentWalletAndBankDebitWithoutGatewayOrAccountMatchNeverAutoMergeEvenWithHighAi() {
        var now = 1_765_045_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val cloudStore = newTempCloudStore()
        cloudStore.saveSettings(
            enabled = true,
            model = DeepSeekClassifierClient.DEFAULT_MODEL,
            newApiKey = "sk-synthetic-b15-nogateway-key",
            autoGateEnabled = true,
            autoMergeHighConfidence = true
        )
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            cloudAiStore = cloudStore,
            autoMergeHighConfidenceProvider = { true },
            gatekeeperEvaluator = { _, _, proj, _, _, _, _ ->
                val targetId = proj.candidates.firstOrNull()?.realTxId
                GatekeeperResult.Success(
                    GatekeeperDecision(
                        action = if (targetId != null) GatekeeperAction.SUGGEST_MERGE else GatekeeperAction.KEEP_NEW,
                        suggestedTargetTxId = targetId,
                        suggestedCategory = null,
                        suggestedMerchant = null,
                        reasonCode = GatekeeperReasonCode.SAME_PURCHASE_CROSS_CHANNEL,
                        confidence = 0.96
                    )
                )
            }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. Independent WeChat payment (no card/bank info)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.tencent.mm",
                appName = "微信",
                sourceType = "notification",
                notificationId = "b15-ind-wx",
                title = "微信支付",
                content = "已支付¥15.00",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        // 2. Independent bank card POS debit 40s later (no merchant, no 财付通/微信 gateway cue)
        now += 38_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-ind-bank",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日22时20分支出人民币15.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(
            "Independent wallet + bank debit without positive gateway/account match MUST NOT auto-merge even with AI 0.96",
            2,
            active.size
        )
    }

    @Test
    fun crossBankSameCardTailNeverAutoMerge() {
        var now = 1_765_050_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. CCB card 8841 SMS
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-cb-1",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日22时30分向合成超市支出人民币9.90元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. CMB card 8841 App alert in same minute (DIFFERENT bank, SAME 4-digit tail!)
        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                sourceType = "notification",
                notificationId = "b15-cb-2",
                title = "动账提醒",
                content = "您尾号8841的招商银行一卡通12月6日22时30分支出人民币9.90元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Different banks sharing the same 4-digit card tail MUST stay 2 independent rows", 2, active.size)
    }

    @Test
    fun multipleActiveSameAmountExpensesInWindowBlockAutoMerge() {
        var now = 1_765_055_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. First rapid charge on CCB 8841 (balance 200.00)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-dup-1",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日22时40分向合成自动售货机支出人民币3.00元，活期余额200.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. Second rapid identical charge on CCB 8841 (balance 197.00 -> distinct expense!)
        now += 20_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-dup-2",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日22时40分向合成自动售货机支出人民币3.00元，活期余额197.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 3. Delayed bank App notification (no balance): 2 active same-amount expenses exist in window -> MUST NOT auto-merge!
        now += 15_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-dup-app",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日22时40分支出人民币3.00元。",
                timestampMs = now
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Ambiguous 2 active same-amount expenses in window MUST block auto-merge", 3, active.size)
    }

    @Test
    fun walletMissingCardOrSameMerchantOnlyOrStandaloneLingqianNeverAutoMerge() {
        var now = 1_765_060_000_000L

        // Case A: Wallet missing funding card + same concrete merchant on bank SMS (NO card match!) -> MUST NOT merge
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(
                store = store,
                dedupWindowMs = 1_000L,
                nowProvider = { now },
                forceLocalOnly = true,
                autoMergeHighConfidenceProvider = { true }
            )
            engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.tencent.mm",
                    appName = "微信",
                    sourceType = "notification",
                    notificationId = "b15-nocard-wx",
                    title = "微信支付",
                    content = "向合成咖啡店付款¥22.00",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            now += 15_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "银行短信",
                    sourceType = "sms",
                    notificationId = "b15-nocard-sms",
                    title = "95533",
                    content = "【建设银行】您账户8841于12月6日22时50分向合成咖啡店支出人民币22.00元。",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
            assertEquals("Wallet missing funding card with same merchant MUST NOT auto-merge", 2, active.size)
        }

        // Case B: Same bank mentioned on wallet side WITHOUT 4-digit card tail -> MUST NOT merge
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(
                store = store,
                dedupWindowMs = 1_000L,
                nowProvider = { now },
                forceLocalOnly = true,
                autoMergeHighConfidenceProvider = { true }
            )
            engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.tencent.mm",
                    appName = "微信",
                    sourceType = "notification",
                    notificationId = "b15-notail-wx",
                    title = "微信支付",
                    content = "使用建设银行储蓄卡已支付¥16.00",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            now += 10_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "银行短信",
                    sourceType = "sms",
                    notificationId = "b15-notail-sms",
                    title = "95533",
                    content = "【建设银行】您账户8841于12月6日22时52分向财付通-合成快餐支出人民币16.00元。",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
            assertEquals("Missing 4-digit card tail on wallet side MUST NOT auto-merge", 2, active.size)
        }

        // Case C: Standalone 零钱 / 余额 funding on wallet side -> MUST NOT merge even with matching bank gateway text
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(
                store = store,
                dedupWindowMs = 1_000L,
                nowProvider = { now },
                forceLocalOnly = true,
                autoMergeHighConfidenceProvider = { true }
            )
            engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.tencent.mm",
                    appName = "微信",
                    sourceType = "notification",
                    notificationId = "b15-lq-wx",
                    title = "微信支付",
                    content = "使用零钱支付¥14.00（备选建设银行8841）",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            now += 10_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "银行短信",
                    sourceType = "sms",
                    notificationId = "b15-lq-sms",
                    title = "95533",
                    content = "【建设银行】您账户8841于12月6日22时55分向财付通-合成烘焙支出人民币14.00元。",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
            assertEquals("Standalone 零钱 funding MUST block auto-merge with bank debit", 2, active.size)
        }
    }

    @Test
    fun boundarySplitRestoresMetadataAndPreservesPriorLegitimateMultiSourceGroup() {
        var now = 1_765_065_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 10_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. Pre-existing legitimate 2-source group merged in buffer by shared strong order ID (2 sources under 1 tx)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.tencent.mm",
                appName = "微信",
                sourceType = "notification",
                notificationId = "b15-grp-1",
                title = "微信支付",
                content = "使用建设银行储蓄卡(8841)已支付¥33.00",
                timestampMs = now,
                externalId = "SYN-ORDER-20261206001"
            )
        )
        now += 1_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-grp-2",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日23时00分支出人民币33.00元。",
                timestampMs = now,
                externalId = "SYN-ORDER-20261206001"
            )
        )
        now += 15_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val beforeAutoMerge = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Shared strong ID buffer must produce 1 legitimate multi-source tx", 1, beforeAutoMerge.size)
        val primaryBefore = beforeAutoMerge.single()
        val priorSourceIds = store.listSourcesForTransaction(primaryBefore.id).map { it.first.id }.toSet()
        assertEquals("Pre-existing group must have 2 legitimate sources", 2, priorSourceIds.size)
        assertEquals("未知商户", primaryBefore.merchant)
        assertEquals("日用", primaryBefore.category)

        // 2. Delayed bank SMS arrives 40s later with concrete merchant + category -> auto-merges into existing 2-source tx (now 3 sources)
        now += 40_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-grp-3",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日23时00分向财付通-合成咖啡屋支出人民币33.00元。",
                timestampMs = now
            )
        )
        now += 15_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val afterAutoMerge = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(1, afterAutoMerge.size)
        val mergedTx = afterAutoMerge.single()
        assertTrue("Auto-merge must upgrade merchant", mergedTx.merchant.contains("合成咖啡屋"))
        assertEquals("餐饮", mergedTx.category)
        val mergedSourceIds = store.listSourcesForTransaction(mergedTx.id).map { it.first.id }.toSet()
        assertEquals("Merged tx must hold all 3 sources", 3, mergedSourceIds.size)
        val incomingSourceId = (mergedSourceIds - priorSourceIds).single()

        // 3. 1-tap boundary split MUST restore exact pre-merge 2-tx boundary & exact source topologies (NOT shatter into 3 rows!)
        val splitRes = engine.splitMergedTransaction(mergedTx.id, mergedTx.revision)
        assertNotNull(splitRes)
        val activeAfterSplit = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Boundary split must restore exactly 2 transactions, preserving original 2-source group", 2, activeAfterSplit.size)

        val restoredPrimary = store.getTransaction(primaryBefore.id)!!
        val restoredIncoming = activeAfterSplit.first { it.id != primaryBefore.id }

        // Assert exact metadata restoration on primary
        assertEquals("Primary merchant must restore to 未知商户", primaryBefore.merchant, restoredPrimary.merchant)
        assertEquals("Primary category must restore to 日用", primaryBefore.category, restoredPrimary.category)
        assertEquals("Primary paymentMethod must restore", primaryBefore.paymentMethod, restoredPrimary.paymentMethod)
        assertEquals("Primary mergedNotifications must restore to 2", primaryBefore.mergedNotifications, restoredPrimary.mergedNotifications)
        assertEquals(
            "Original legitimate 2-source group topology MUST stay intact",
            priorSourceIds,
            store.listSourcesForTransaction(restoredPrimary.id).map { it.first.id }.toSet()
        )

        // Assert exact metadata & topology on restored incoming tx
        assertTrue("Restored incoming tx must keep concrete merchant", restoredIncoming.merchant.contains("合成咖啡屋"))
        assertEquals("Restored incoming tx must keep category 餐饮", "餐饮", restoredIncoming.category)
        assertTrue("Restored incoming tx must keep card tail", restoredIncoming.paymentMethod.contains("8841"))
        assertEquals(
            "Restored incoming tx must have exact 1 incoming source",
            setOf(incomingSourceId),
            store.listSourcesForTransaction(restoredIncoming.id).map { it.first.id }.toSet()
        )
    }

    @Test
    fun postMergeEditOrIgnoreBlocksBoundarySplitWithoutSilentLossOrFallbackShatter() {
        var now = 1_765_070_000_000L

        // Case 1: Auto-merge into pre-existing 2-source group -> user edits merchant & category -> split MUST be blocked
        // (NO silent overwrite of post-merge edits, NO fallback to legacy per-source shatter!)
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(
                store = store,
                dedupWindowMs = 10_000L,
                nowProvider = { now },
                forceLocalOnly = true,
                autoMergeHighConfidenceProvider = { true }
            )
            engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.tencent.mm",
                    appName = "微信",
                    sourceType = "notification",
                    notificationId = "b15-pe-1",
                    title = "微信支付",
                    content = "使用建设银行储蓄卡(8841)已支付¥42.00",
                    timestampMs = now,
                    externalId = "SYN-ORDER-20261206002"
                )
            )
            now += 1_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.chinamworld.main",
                    appName = "中国建设银行",
                    sourceType = "notification",
                    notificationId = "b15-pe-2",
                    title = "动账通知",
                    content = "您尾号8841的储蓄卡12月6日23时10分支出人民币42.00元。",
                    timestampMs = now,
                    externalId = "SYN-ORDER-20261206002"
                )
            )
            now += 15_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            now += 30_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "银行短信",
                    sourceType = "sms",
                    notificationId = "b15-pe-3",
                    title = "95533",
                    content = "【建设银行】您账户8841于12月6日23时10分向财付通-合成餐厅支出人民币42.00元。",
                    timestampMs = now
                )
            )
            now += 15_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            val merged = store.listTransactions().single { it.status == TxStatus.RECORDED }
            val mergedSourceIds = store.listSourcesForTransaction(merged.id).map { it.first.id }.toSet()
            assertEquals(3, mergedSourceIds.size)

            // User explicitly edits merchant and category AFTER auto-merge
            val editRes = engine.editTransaction(
                txId = merged.id,
                expectedRevision = merged.revision,
                newMerchant = "用户手动备注商户",
                newCategory = "娱乐订阅"
            )
            assertTrue(editRes is com.walletwatcher.app.core.EditTransactionResult.Updated)
            val edited = store.getTransaction(merged.id)!!
            assertEquals("用户手动备注商户", edited.merchant)
            assertEquals("娱乐订阅", edited.category)

            // Attempting split on post-merge edited revision MUST be rejected (not silently overwrite, not shatter!)
            val splitAttempt = engine.splitMergedTransaction(edited.id, edited.revision)
            assertNull("Split after post-merge edit MUST be blocked to protect user edits", splitAttempt)

            val afterBlocked = store.getTransaction(edited.id)!!
            assertEquals("Post-merge merchant edit must remain intact", "用户手动备注商户", afterBlocked.merchant)
            assertEquals("Post-merge category edit must remain intact", "娱乐订阅", afterBlocked.category)
            assertEquals("Transaction count must remain 1 (no fallback per-source shatter)", 1, store.listTransactions().size)
            assertEquals(
                "Source topology must remain intact",
                mergedSourceIds,
                store.listSourcesForTransaction(afterBlocked.id).map { it.first.id }.toSet()
            )
        }

        // Case 2: Auto-merge -> user marks as ignored/internal -> split MUST be blocked & IGNORED status intact
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(
                store = store,
                dedupWindowMs = 1_000L,
                nowProvider = { now },
                forceLocalOnly = true,
                autoMergeHighConfidenceProvider = { true }
            )
            engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.chinamworld.main",
                    appName = "中国建设银行",
                    sourceType = "notification",
                    notificationId = "b15-pi-1",
                    title = "动账通知",
                    content = "您尾号8841的储蓄卡12月6日23时20分支出人民币19.00元。",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            now += 20_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "银行短信",
                    sourceType = "sms",
                    notificationId = "b15-pi-2",
                    title = "95533",
                    content = "【建设银行】您账户8841于12月6日23时20分向合成书局支出人民币19.00元。",
                    timestampMs = now
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            val merged = store.listTransactions().single { it.status == TxStatus.RECORDED }
            assertNotNull(engine.markAsInternal(merged.id, expectedRevision = merged.revision))
            val ignored = store.getTransaction(merged.id)!!
            assertEquals(TxStatus.IGNORED, ignored.status)
            assertEquals(TxDirection.INTERNAL_TRANSFER, ignored.direction)

            val splitAttempt = engine.splitMergedTransaction(ignored.id, ignored.revision)
            assertNull("Split after post-merge ignore/internal change MUST be blocked", splitAttempt)

            val afterBlocked = store.getTransaction(ignored.id)!!
            assertEquals("IGNORED status must remain intact", TxStatus.IGNORED, afterBlocked.status)
            assertEquals("INTERNAL_TRANSFER direction must remain intact", TxDirection.INTERNAL_TRANSFER, afterBlocked.direction)
            assertEquals(1, store.listTransactions().size)
            assertEquals(2, store.listSourcesForTransaction(afterBlocked.id).size)
        }
    }

    @Test
    fun postMergeBackfillCorroboratingSourceBlocksSplitAndPreservesFullTopology() {
        var now = 1_765_075_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 10_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("8841")))

        // 1. Pre-existing legitimate 2-source group via shared strong order ID
        val txStartMs = now
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                sourceType = "notification",
                notificationId = "b15-bf-1",
                title = "微信支付",
                content = "使用建设银行储蓄卡(8841)已支付¥55.00",
                timestampMs = now,
                externalId = "SYN-ORDER-20261206009"
            )
        )
        now += 1_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                notificationId = "b15-bf-2",
                title = "动账通知",
                content = "您尾号8841的储蓄卡12月6日23时30分支出人民币55.00元。",
                timestampMs = now,
                externalId = "SYN-ORDER-20261206009"
            )
        )
        now += 15_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 2. Auto-merge 3rd source (bank SMS with matching bank/tail + 财付通 gateway) -> 3 sources
        now += 25_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "银行短信",
                sourceType = "sms",
                notificationId = "b15-bf-3",
                title = "95533",
                content = "【建设银行】您账户8841于12月6日23时30分向财付通-合成烘焙坊支出人民币55.00元。",
                timestampMs = now
            )
        )
        now += 15_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val afterAutoMerge = store.listTransactions().single { it.status == TxStatus.RECORDED }
        assertEquals(3, store.listSourcesForTransaction(afterAutoMerge.id).size)

        // 3. Subsequent legitimate screen BILL_DETAIL backfill attaches a 4th CORROBORATING_CHANNEL source
        now += 20_000L
        engine.ingestScreenCapture(
            ScreenBillCapture(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                pageKind = ScreenPageKind.BILL_DETAIL,
                directionHint = "OUT",
                amountMinor = 5500L,
                currency = "CNY",
                scale = 2,
                merchant = "合成烘焙坊(旗舰店)",
                paymentMethod = "建设银行储蓄卡(8841)",
                actionVerb = "支付成功",
                eventTimeMs = txStartMs,
                observedAtMs = now,
                externalId = null,
                screenFingerprint = "syn-fp-b15-bf-4"
            )
        )

        val afterBackfill = store.getTransaction(afterAutoMerge.id)!!
        val allFourSourceIds = store.listSourcesForTransaction(afterBackfill.id).map { it.first.id }.toSet()
        assertEquals("Backfill must attach 4th corroborating source onto existing tx", 4, allFourSourceIds.size)
        assertEquals(1, store.listTransactions().size)

        // 4. Attempting split now (old 3-source merge boundary is a proper subset of 4 current sources)
        // MUST be blocked — NEVER fall back to per-source split (which would shatter the 2-source group and turn backfill into a 4th expense)!
        val splitAttempt = engine.splitMergedTransaction(afterBackfill.id, afterBackfill.revision)
        assertNull("Split MUST be blocked when active merge boundary is a proper subset of current sources", splitAttempt)

        val finalTxs = store.listTransactions()
        assertEquals("Transaction count must stay 1", 1, finalTxs.size)
        val finalTx = finalTxs.single()
        assertEquals("Amount must remain unchanged (55.00)", 5500L, finalTx.amountMinor)
        assertEquals(TxDirection.EXPENSE, finalTx.direction)
        assertEquals(
            "All 4 source links must remain intact under the single transaction",
            allFourSourceIds,
            store.listSourcesForTransaction(finalTx.id).map { it.first.id }.toSet()
        )
    }
}

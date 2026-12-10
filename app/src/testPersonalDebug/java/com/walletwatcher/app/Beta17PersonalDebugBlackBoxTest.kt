package com.walletwatcher.app

import com.walletwatcher.app.core.*
import com.walletwatcher.app.diag.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Synthetic unit tests for the local-only `personalDebug` raw diagnostic black-box.
 * Verifies every Codex privacy/isolation/barrier/TTL/policy guardrail without touching real user data.
 */
class Beta17PersonalDebugBlackBoxTest {

    private class FakeAesCipher : SecureKeyCipher {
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

    private fun newTempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "ww_pdiag_${UUID.randomUUID()}")
        dir.mkdirs()
        return dir
    }

    @Test
    fun policyDropsPrivateChatsPaymentOtpsAndPasswordPagesWhileCapturingTrustedPaymentSources() {
        // 1. Private WeChat chat mentioning "微信支付" & amount -> ZERO raw body
        val wechatChat = PersonalRawCapturePolicy.evaluateNotification(
            pkg = "com.tencent.mm",
            appName = "微信",
            sourceType = "notification",
            isDefaultSmsApp = false,
            channelId = "message_channel",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            title = "好友甲",
            content = "刚刚我用微信支付给你转账100.00元",
            textLines = emptyList()
        )
        assertEquals(CaptureDisposition.CLOSED_SET_ONLY, wechatChat.disposition)
        assertEquals("WECHAT_NON_PAY_CHANNEL", wechatChat.reasonCode)

        // 2. Payment OTP containing BOTH payment keywords AND amount on trusted bank SMS -> ZERO raw body
        val otpWithAmount = PersonalRawCapturePolicy.evaluateNotification(
            pkg = "com.hihonor.mms",
            appName = "信息",
            sourceType = "sms",
            isDefaultSmsApp = true,
            channelId = "sms",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            title = "95555",
            content = "【招商银行】支付验证码123456，本次消费88.00元，切勿泄露",
            textLines = emptyList()
        )
        assertEquals(CaptureDisposition.CLOSED_SET_ONLY, otpWithAmount.disposition)
        assertEquals("OTP_DROPPED", otpWithAmount.reasonCode)

        // 3. Personal mobile SMS mentioning money -> ZERO raw body
        val personalSms = PersonalRawCapturePolicy.evaluateNotification(
            pkg = "com.hihonor.mms",
            appName = "信息",
            sourceType = "sms",
            isDefaultSmsApp = true,
            channelId = "sms",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            title = "13800138000",
            content = "刚转你50元买午饭",
            textLines = emptyList()
        )
        assertEquals(CaptureDisposition.CLOSED_SET_ONLY, personalSms.disposition)
        assertEquals("SMS_PERSONAL_SENDER", personalSms.reasonCode)

        // 4. Verified WeChat Pay -> CAPTURE_RAW
        val wechatPay = PersonalRawCapturePolicy.evaluateNotification(
            pkg = "com.tencent.mm",
            appName = "微信",
            sourceType = "notification",
            isDefaultSmsApp = false,
            channelId = "pay_notice",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            title = "微信支付",
            content = "微信支付凭证：向合成便利店付款12.34元",
            textLines = emptyList()
        )
        assertEquals(CaptureDisposition.CAPTURE_RAW, wechatPay.disposition)

        // 5. Verified Honor Wallet unseen wording -> CAPTURE_RAW even before parser rejects it
        val honorWallet = PersonalRawCapturePolicy.evaluateNotification(
            pkg = "com.hihonor.wallet",
            appName = "荣耀钱包",
            sourceType = "notification",
            isDefaultSmsApp = false,
            channelId = "wallet_msg",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            title = "荣耀钱包",
            content = "您有一笔新模板提醒66.66元待确认",
            textLines = emptyList()
        )
        assertEquals(CaptureDisposition.CAPTURE_RAW, honorWallet.disposition)

        // 6. Verified bank SMS -> CAPTURE_RAW
        val bankSms = PersonalRawCapturePolicy.evaluateNotification(
            pkg = "com.hihonor.mms",
            appName = "信息",
            sourceType = "sms",
            isDefaultSmsApp = true,
            channelId = "sms",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            title = "95533",
            content = "【建设银行】您尾号1234储蓄卡消费人民币45.00元",
            textLines = emptyList()
        )
        assertEquals(CaptureDisposition.CAPTURE_RAW, bankSms.disposition)

        // 7. Accessibility password page & untrusted window -> CLOSED_SET_ONLY
        val pwdPage = PersonalRawCapturePolicy.evaluateAccessibility(
            windowBucket = "WalletPayUI",
            hasPasswordField = true,
            isSafeToParse = false,
            collectedLines = emptyList()
        )
        assertEquals(CaptureDisposition.CLOSED_SET_ONLY, pwdPage.disposition)
        assertEquals("PASSWORD_BLOCKED", pwdPage.reasonCode)

        val chatWindow = PersonalRawCapturePolicy.evaluateAccessibility(
            windowBucket = "BlockedUI",
            hasPasswordField = false,
            isSafeToParse = true,
            collectedLines = listOf("聊天气泡")
        )
        assertEquals(CaptureDisposition.CLOSED_SET_ONLY, chatWindow.disposition)

        val trustedPayPage = PersonalRawCapturePolicy.evaluateAccessibility(
            windowBucket = "WalletOrderUI",
            hasPasswordField = false,
            isSafeToParse = true,
            collectedLines = listOf("支付成功", "¥19.90", "合成商户")
        )
        assertEquals(CaptureDisposition.CAPTURE_RAW, trustedPayPage.disposition)
    }

    @Test
    fun encryptedStoreSurvivesRestartProtectsSecretsAndClearBarrierPreventsResurrection() {
        val dir = newTempDir()
        val cipher = FakeAesCipher()
        var clock = 1_765_000_000_000L

        val store1 = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock }
        )
        val controller1 = PersonalRawDiagnosticController(store1)
        assertTrue(controller1.isPersonalBuild)
        assertTrue(controller1.isSamplingActive())

        // Feed private chat, OTP with amount, password page, and trusted payment notification
        controller1.onNotificationCandidate(
            pkg = "com.tencent.mm",
            appName = "微信",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "chat",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "k1",
            title = "好友甲",
            content = "私聊秘密_微信支付转账100元",
            textLines = emptyList(),
            timestampMs = clock,
            decision = "SUBMITTED"
        )
        controller1.onNotificationCandidate(
            pkg = "com.hihonor.mms",
            appName = "信息",
            sourceType = "sms",
            isDefaultSmsApp = true,
            isKnownFinancePackage = true,
            channelId = "sms",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "k2",
            title = "95555",
            content = "支付验证码998877，本次消费88.00元",
            textLines = emptyList(),
            timestampMs = clock + 1_000L,
            decision = "SUBMITTED"
        )
        controller1.onAccessibilityOutcome(
            pkg = ScreenBillParser.PKG_ALIPAY,
            windowBucket = "WalletPayUI",
            stage = "password_field",
            hasPasswordField = true,
            isSafeToParse = false,
            collectedLines = listOf("不应出现的密码页文本"),
            timestampMs = clock + 2_000L
        )
        controller1.onNotificationCandidate(
            pkg = "com.eg.android.AlipayGphone",
            appName = "支付宝",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "pay",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "k3",
            title = "支付宝支付成功",
            content = "合成可信交易_实付28.80元_新文案测试",
            textLines = emptyList(),
            timestampMs = clock + 3_000L,
            decision = "SUBMITTED"
        )
        assertTrue(store1.flushPending())

        // Verify disk file is encrypted (no plaintext substring on raw disk bytes)
        val encFile = File(dir, "records.enc")
        assertTrue(encFile.isFile)
        val rawDiskText = String(encFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse(rawDiskText.contains("合成可信交易"))
        assertFalse(rawDiskText.contains("私聊秘密"))
        assertFalse(rawDiskText.contains("998877"))

        // Simulate process restart: reload store2 from same dir
        store1.shutdown()
        val store2 = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock + 10_000L }
        )
        val exported = store2.exportAllAsText()
        assertTrue(exported.contains("合成可信交易_实付28.80元_新文案测试"))
        assertFalse(exported.contains("私聊秘密"))
        assertFalse(exported.contains("998877"))
        assertFalse(exported.contains("不应出现的密码页文本"))

        // Clear with epoch barrier & waterline
        val clearTs = clock + 20_000L
        assertTrue(store2.clearAll(clearTs))
        assertFalse(encFile.exists())
        assertEquals(0, store2.listRecordsSnapshot().size)

        // Restart store3 and feed pre-clear OS exit reason + post-clear OS exit reason
        store2.shutdown()
        val store3 = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clearTs + 5_000L }
        )
        assertEquals(0, store3.listRecordsSnapshot().size)
        store3.recordExitReasons(
            listOf(
                ExitReasonSample(timestampMs = clearTs - 5_000L, reasonCode = "LOW_MEMORY"),
                ExitReasonSample(timestampMs = clearTs + 1_000L, reasonCode = "USER_REQUESTED")
            )
        )
        assertTrue(store3.flushPending())
        val afterExits = store3.listRecordsSnapshot()
        assertEquals(1, afterExits.size)
        assertEquals("USER_REQUESTED", afterExits.single().reasonCode)
        store3.shutdown()
    }

    @Test
    fun unknownSourceStaysEphemeralUntilSingleExplicitSaveAndPrunesExpiredRecords() {
        val dir = newTempDir()
        val cipher = FakeAesCipher()
        var clock = 1_765_000_000_000L

        val store = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock },
            maxAgeMs = 7L * 24L * 3600L * 1000L,
            maxRecords = 5
        )
        val controller = PersonalRawDiagnosticController(store)

        // Unknown / consumer app does NOT persist raw body automatically
        controller.onNotificationCandidate(
            pkg = "com.sankuai.meituan",
            appName = "美团",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "order",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "u1",
            title = "美团订单",
            content = "美团外卖实付33.00元_未知样本",
            textLines = emptyList(),
            timestampMs = clock,
            decision = "SUBMITTED"
        )
        assertTrue(store.flushPending())
        assertFalse(store.exportAllAsText().contains("美团外卖实付33.00元_未知样本"))

        val unknowns = store.listEphemeralUnknowns()
        assertEquals(1, unknowns.size)
        assertTrue(store.saveSingleUnknownCandidate(unknowns.single().id))
        assertTrue(store.exportAllAsText().contains("美团外卖实付33.00元_未知样本"))

        // Advance past 7-day TTL -> old records are pruned cleanly on read
        clock += 8L * 24L * 3600L * 1000L
        assertEquals(0, store.listRecordsSnapshot().size)

        // Pause persists across restart
        assertTrue(store.setPaused(true))
        assertFalse(store.isSamplingActive())
        store.shutdown()
        val reopened = PersonalRawDiagnosticStore(storageDir = dir, cipher = cipher, nowProvider = { clock })
        assertFalse(reopened.isSamplingActive())
        reopened.shutdown()
    }

    @Test
    fun ledgerEngineIntegrationNeverLeaksWeChatChatTitledWeChatPayAndClearsAtomically() {
        val dir = newTempDir()
        val diagStore = PersonalRawDiagnosticStore(storageDir = dir, cipher = FakeAesCipher())
        val controller = PersonalRawDiagnosticController(diagStore)
        val ledgerStore = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = ledgerStore,
            forceLocalOnly = true,
            personalDiag = controller
        )

        val now = System.currentTimeMillis()
        // Blocker 1 regression: WeChat chat whose contact title happens to be "微信支付" with MessagingStyle / category=msg
        // passes through BOTH listener candidate check AND LedgerEngine; NEITHER stage may persist raw chat text.
        controller.onNotificationCandidate(
            pkg = "com.tencent.mm",
            appName = "微信",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "pay_spoof",
            category = "msg",
            isMessagingStyle = true,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "chat_spoof",
            title = "微信支付",
            content = "合成私聊秘密_转账10.00元",
            textLines = emptyList(),
            timestampMs = now,
            decision = "SUBMITTED_TO_COORDINATOR"
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.tencent.mm",
                appName = "微信",
                title = "微信支付",
                content = "合成私聊秘密_转账10.00元",
                timestampMs = now,
                notificationId = "chat-spoof-1"
            )
        )
        assertTrue(diagStore.flushPending())
        val afterSpoof = diagStore.exportAllAsText()
        assertFalse("Private chat titled 微信支付 must NEVER leak at listener or engine stage", afterSpoof.contains("合成私聊秘密"))

        // Trusted Honor Wallet notification rejected by parser: listener captures raw text, engine records closed-set decision
        controller.onNotificationCandidate(
            pkg = "com.hihonor.wallet",
            appName = "荣耀钱包",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "wallet_msg",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "hw1",
            title = "荣耀钱包",
            content = "您的新业务状态已更新，请查看详情",
            textLines = emptyList(),
            timestampMs = now + 1_000L,
            decision = "SUBMITTED_TO_COORDINATOR"
        )
        val ack = engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.wallet",
                appName = "荣耀钱包",
                title = "荣耀钱包",
                content = "您的新业务状态已更新，请查看详情",
                timestampMs = now + 1_000L,
                notificationId = "n-reject-1"
            )
        )
        assertEquals(IngestAck.FILTERED, ack)
        assertTrue(diagStore.flushPending())
        val exported = diagStore.exportAllAsText()
        assertTrue(exported.contains("REJECT_NOT_FINANCE"))
        assertTrue(exported.contains("您的新业务状态已更新，请查看详情"))

        // Single-owner clearAllDataWithDiagResult purges personalDebug store via epoch barrier
        assertTrue(engine.clearAllDataWithDiagResult())
        assertEquals(0, diagStore.listRecordsSnapshot().size)
        assertFalse(File(dir, "records.enc").exists())
        diagStore.shutdown()
    }

    @Test
    fun storeHandlesOutOfOrderExpirationActualEncryptedByteCapAndManualSaveClearRace() {
        val dir = newTempDir()
        val cipher = FakeAesCipher()
        var clock = 1_765_000_000_000L
        val smallCapBytes = 2048

        val store = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock },
            maxAgeMs = 7L * 24L * 3600L * 1000L,
            maxRecords = 50,
            maxBytes = smallCapBytes
        )

        // 1. Out-of-order late expired event appended AFTER a fresh event must be pruned on read AND converge disk
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = clock,
                kind = "NOTIF_RAW",
                sourceRole = "PAYMENT_APP",
                pkg = "com.eg.android.AlipayGphone",
                decision = "SUBMITTED",
                reasonCode = "TRUSTED_FINANCE_APP",
                hasRawBody = true,
                title = "支付宝",
                content = "新鲜记录_保留"
            )
        )
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = clock - 10L * 24L * 3600L * 1000L, // expired >7d ago, arrived late at tail
                kind = "NOTIF_RAW",
                sourceRole = "PAYMENT_APP",
                pkg = "com.eg.android.AlipayGphone",
                decision = "SUBMITTED",
                reasonCode = "TRUSTED_FINANCE_APP",
                hasRawBody = true,
                title = "支付宝",
                content = "迟到过期记录_应裁剪"
            )
        )
        assertTrue(store.flushPending())
        val afterRead = store.listRecordsSnapshot()
        assertEquals(1, afterRead.size)
        assertEquals("新鲜记录_保留", afterRead.single().content)
        assertTrue(store.flushPending())

        // 2. Heavy JSON-escaped strings must still respect exact encrypted byte ceiling on disk
        val escapedPayload = "\"\\n\\t".repeat(120)
        repeat(8) { idx ->
            store.enqueueRecord(
                PersonalDiagRecord(
                    timestampMs = clock + idx * 1_000L,
                    kind = "NOTIF_RAW",
                    sourceRole = "PAYMENT_APP",
                    pkg = "com.eg.android.AlipayGphone",
                    decision = "SUBMITTED",
                    reasonCode = "TRUSTED_FINANCE_APP",
                    hasRawBody = true,
                    title = "escaped_$idx",
                    content = escapedPayload
                )
            )
        }
        assertTrue(store.flushPending())
        val encFile = File(dir, "records.enc")
        assertTrue(encFile.isFile)
        assertTrue("Encrypted file (${encFile.length()}B) exceeded cap ($smallCapBytes B)", encFile.length() <= smallCapBytes)

        // 3. Blocker 3 race: pick unknown candidate -> clearAll() completes -> resume save -> MUST NOT resurrect
        store.offerEphemeralUnknown(
            EphemeralUnknownCandidate(
                timestampMs = clock + 10_000L,
                pkg = "com.sankuai.meituan",
                appName = "美团",
                sourceRole = "CONSUMER_APP",
                title = "美团",
                content = "竞态旧样本_不得复活",
                lines = emptyList(),
                decision = "SUBMITTED"
            )
        )
        val candId = store.listEphemeralUnknowns().single().id
        val saved = store.saveSingleUnknownCandidate(candId) {
            // Interleave clearAll() right after candidate was picked and before writer task is submitted
            assertTrue(store.clearAll(clock + 20_000L))
        }
        assertFalse("Pre-clear manual save must be rejected after interleaved clearAll()", saved)
        assertEquals(0, store.listRecordsSnapshot().size)
        assertFalse(encFile.exists())

        // Pre-waterline offerEphemeralUnknown must also be dropped
        store.offerEphemeralUnknown(
            EphemeralUnknownCandidate(
                timestampMs = clock + 5_000L, // < clearWaterlineMs
                pkg = "com.sankuai.meituan",
                appName = "美团",
                sourceRole = "CONSUMER_APP",
                title = "美团",
                content = "旧水位候选",
                lines = emptyList(),
                decision = "SUBMITTED"
            )
        )
        assertEquals(0, store.listEphemeralUnknowns().size)
        store.shutdown()
    }

    @Test
    fun groupSummaryDropsRawBodyWhileNormalWeChatPayCapturesRaw() {
        val dir = newTempDir()
        val store = PersonalRawDiagnosticStore(storageDir = dir, cipher = FakeAesCipher())
        val controller = PersonalRawDiagnosticController(store)
        val now = System.currentTimeMillis()

        // Negative: WeChat FLAG_GROUP_SUMMARY=true, InboxStyle (isMessagingStyle=false), category="", title="微信支付"
        controller.onNotificationCandidate(
            pkg = "com.tencent.mm",
            appName = "微信",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "msg_summary",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = true,
            notifKeyHash = "sum1",
            title = "微信支付",
            content = "",
            textLines = listOf("合成私聊_摘要泄露 转账10元"),
            timestampMs = now,
            decision = "SUBMITTED"
        )
        // Positive: normal non-summary WeChat Pay notification
        controller.onNotificationCandidate(
            pkg = "com.tencent.mm",
            appName = "微信",
            sourceType = "notification",
            isDefaultSmsApp = false,
            isKnownFinancePackage = true,
            channelId = "pay_notice",
            category = "",
            isMessagingStyle = false,
            isGroupConversation = false,
            isGroupSummary = false,
            notifKeyHash = "pay1",
            title = "微信支付",
            content = "微信支付凭证：向合成咖啡付款15.00元",
            textLines = emptyList(),
            timestampMs = now + 1_000L,
            decision = "SUBMITTED"
        )
        assertTrue(store.flushPending())
        val exported = store.exportAllAsText()
        assertFalse("Group summary must NEVER persist raw textLines", exported.contains("合成私聊_摘要泄露"))
        assertTrue(exported.contains("GROUP_SUMMARY_EXCLUDED"))
        assertTrue(exported.contains("微信支付凭证：向合成咖啡付款15.00元"))
        store.shutdown()
    }

    @Test
    fun readConvergenceCannotOverwriteQueuedFreshRecordAfterExpiration() {
        val dir = newTempDir()
        val cipher = FakeAesCipher()
        var clock = 1_765_000_000_000L

        val store = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock },
            maxAgeMs = 7L * 24L * 3600L * 1000L
        )
        // 1. Persist X
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = clock,
                kind = "NOTIF_RAW",
                sourceRole = "PAYMENT_APP",
                pkg = "com.eg.android.AlipayGphone",
                decision = "SUBMITTED",
                reasonCode = "TRUSTED_FINANCE_APP",
                hasRawBody = true,
                title = "支付宝",
                content = "旧记录_X"
            )
        )
        assertTrue(store.flushPending())

        // 2. Advance clock so X is expired, then block writer with a deterministic latch
        clock += 8L * 24L * 3600L * 1000L
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        store.submitWriterBlockForTest(onEntered = { entered.countDown() }, releaseLatch = release)
        assertTrue(entered.await(3L, java.util.concurrent.TimeUnit.SECONDS))

        // 3. Enqueue fresh Y (queued behind latch), then call listRecordsSnapshot() which prunes X and queues convergence
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = clock,
                kind = "NOTIF_RAW",
                sourceRole = "PAYMENT_APP",
                pkg = "com.eg.android.AlipayGphone",
                decision = "SUBMITTED",
                reasonCode = "TRUSTED_FINANCE_APP",
                hasRawBody = true,
                title = "支付宝",
                content = "新鲜记录_Y"
            )
        )
        assertEquals(0, store.listRecordsSnapshot().size)

        // 4. Release latch, flush writer, and reload fresh store from disk -> Y must survive intact!
        release.countDown()
        assertTrue(store.flushPending())
        store.shutdown()

        val reloaded = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock + 1_000L },
            maxAgeMs = 7L * 24L * 3600L * 1000L
        )
        val finalRecords = reloaded.listRecordsSnapshot()
        assertEquals(1, finalRecords.size)
        assertEquals("新鲜记录_Y", finalRecords.single().content)
        reloaded.shutdown()
    }

    @Test
    fun clearAllPublishesEpochAtomicallyAndPreservesPostClearRecordAcrossRestart() {
        val dir = newTempDir()
        val cipher = FakeAesCipher()
        var clock = 1_765_000_000_000L

        val store = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock }
        )
        // 1. Persist pre-clear X
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = clock,
                kind = "NOTIF_RAW",
                sourceRole = "PAYMENT_APP",
                pkg = "com.eg.android.AlipayGphone",
                decision = "SUBMITTED",
                reasonCode = "TRUSTED_FINANCE_APP",
                hasRawBody = true,
                title = "支付宝",
                content = "旧代记录_X"
            )
        )
        assertTrue(store.flushPending())

        // 2. Block writer so clear barrier is queued behind latch, then enqueue post-clear Y
        //    immediately after clearAll releases stateLock.
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        store.submitWriterBlockForTest(onEntered = { entered.countDown() }, releaseLatch = release)
        assertTrue(entered.await(3L, java.util.concurrent.TimeUnit.SECONDS))

        val clearTs = clock + 10_000L
        val cleared = store.clearAll(nowMs = clearTs) {
            // Post-clear Y arrives right after clearAll published new epoch & waterline
            store.enqueueRecord(
                PersonalDiagRecord(
                    timestampMs = clearTs + 1_000L,
                    kind = "NOTIF_RAW",
                    sourceRole = "PAYMENT_APP",
                    pkg = "com.eg.android.AlipayGphone",
                    decision = "SUBMITTED",
                    reasonCode = "TRUSTED_FINANCE_APP",
                    hasRawBody = true,
                    title = "支付宝",
                    content = "新代记录_Y"
                )
            )
            release.countDown()
        }
        assertTrue(cleared)
        assertTrue(store.flushPending())
        store.shutdown()

        // 3. Reload from disk: pre-clear X must be 0, post-clear Y must survive exactly once!
        val reloaded = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clearTs + 5_000L }
        )
        val finalRecords = reloaded.listRecordsSnapshot()
        assertEquals(1, finalRecords.size)
        assertEquals("新代记录_Y", finalRecords.single().content)
        reloaded.shutdown()
    }

    @Test
    fun fullQueueClearAndConcurrentFlushNeverDropsClearBarrierOrNewRecords() {
        val dir = newTempDir()
        val cipher = FakeAesCipher()
        val clock = 1_765_000_000_000L

        val store = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clock }
        )
        // 1. Persist pre-clear X
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = clock,
                kind = "NOTIF_RAW",
                sourceRole = "PAYMENT_APP",
                pkg = "com.eg.android.AlipayGphone",
                decision = "SUBMITTED",
                reasonCode = "TRUSTED_FINANCE_APP",
                hasRawBody = true,
                title = "支付宝",
                content = "旧代记录_X_满载不得残留"
            )
        )
        assertTrue(store.flushPending())

        // 2. Block writer, call clearAll, fill data queue past 256 cap, and invoke concurrent flushPending
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        store.submitWriterBlockForTest(onEntered = { entered.countDown() }, releaseLatch = release)
        assertTrue(entered.await(3L, java.util.concurrent.TimeUnit.SECONDS))

        val clearTs = clock + 10_000L
        val cleared = store.clearAll(nowMs = clearTs) {
            // Saturate bounded data queue (>256) with post-clear records
            repeat(280) { idx ->
                store.enqueueRecord(
                    PersonalDiagRecord(
                        timestampMs = clearTs + 1_000L + idx,
                        kind = "NOTIF_RAW",
                        sourceRole = "PAYMENT_APP",
                        pkg = "com.eg.android.AlipayGphone",
                        decision = "SUBMITTED",
                        reasonCode = "TRUSTED_FINANCE_APP",
                        hasRawBody = true,
                        title = "支付宝",
                        content = "满载新代_$idx"
                    )
                )
            }
            // Concurrent flush times out cleanly without clearing the executor queue
            assertFalse(store.flushPending(50L))
            release.countDown()
        }
        assertTrue("clearAll barrier must succeed even under saturated data queue + concurrent flush", cleared)
        assertTrue(store.flushPending(5_000L))
        store.shutdown()

        // 3. Reload from disk: pre-clear X must be 0, post-clear records must survive!
        val reloaded = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = cipher,
            nowProvider = { clearTs + 20_000L }
        )
        val finalRecords = reloaded.listRecordsSnapshot()
        assertTrue("Post-clear records must survive on disk", finalRecords.isNotEmpty())
        assertTrue("Pre-clear X must never survive", finalRecords.none { it.content.contains("旧代记录_X") })
        assertTrue(finalRecords.any { it.content == "满载新代_0" })
        reloaded.shutdown()
    }
}

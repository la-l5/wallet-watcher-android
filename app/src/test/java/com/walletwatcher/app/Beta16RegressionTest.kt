package com.walletwatcher.app

import com.walletwatcher.app.core.AiClient
import com.walletwatcher.app.core.AmountCandidateExtractor
import com.walletwatcher.app.core.BackupCodec
import com.walletwatcher.app.core.DeepSeekGatekeeperClient
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.GatekeeperAction
import com.walletwatcher.app.core.GatekeeperDecision
import com.walletwatcher.app.core.GatekeeperHttpCall
import com.walletwatcher.app.core.GatekeeperHttpResponse
import com.walletwatcher.app.core.GatekeeperHttpTransport
import com.walletwatcher.app.core.GatekeeperProjectionResult
import com.walletwatcher.app.core.GatekeeperReasonCode
import com.walletwatcher.app.core.GatekeeperResult
import com.walletwatcher.app.core.IngestAck
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.NotificationDeliveryCoordinator
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.RestoreGateState
import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenIngestOutcome
import com.walletwatcher.app.core.ScreenPageKind
import com.walletwatcher.app.core.SecureCloudAiStore
import com.walletwatcher.app.core.SecureKeyCipher
import com.walletwatcher.app.core.Transaction
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.UserProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Random
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Beta.16 comprehensive regression suite (100% synthetic data):
 * 1. Span-accurate thousands/clause splitting & loan-promo exclusion (without adding AmountRole values)
 * 2. Scoped numeric merchant parsing, UI button boilerplate exclusion & trusted parenthesized card tails
 * 3. Syntax-role-aware card tails (order-independent), strict mirror transfer & non-transitive dedup estimation
 * 4. DeepSeek gatekeeper fake-transport guardrails (SUGGEST_NOISE ignored, KEEP_NEW low-conf no review bump)
 * 5. Durable IngestAck, restore-gate Latch concurrency, summary multiset [X]->[X,X], and closed-set smsRepostShape
 * 6. Ambiguous screen 4-path guard, target NEEDS_REVIEW preservation, 5A 3-channel merge & causal boundary chains
 */
class Beta16RegressionTest {

    private class FakeCipher : SecureKeyCipher {
        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(12) { (it + 11).toByte() }
            val tag = ByteArray(16) { (it + 5).toByte() }
            val body = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor 0x5A).toByte() }
            return iv + body + tag
        }

        override fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray {
            val body = ciphertextWithIv.copyOfRange(12, ciphertextWithIv.size - 16)
            return ByteArray(body.size) { i -> (body[i].toInt() xor 0x5A).toByte() }
        }
    }

    private fun newTempCloudStore(): SecureCloudAiStore {
        val dir = File(System.getProperty("java.io.tmpdir"), "ww_b16_${UUID.randomUUID()}")
        dir.mkdirs()
        return SecureCloudAiStore(dir, FakeCipher())
    }

    // -------------------------------------------------------------------------
    // 1. Span-accurate clause/thousands extraction & loan-promo isolation
    // -------------------------------------------------------------------------

    @Test
    fun loanPromoQuoteIsBlockedWithZeroBookingsAndMixedRepaymentBooksOnlyRealAmount() {
        var now = 1_765_100_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)

        // Synthetic wallet loan promo (same line & newline-separated title) -> 0 booked
        val ack1 = engine.ingestNotification(
            RawNotification(
                appPackage = "com.synth.wallet",
                appName = "合成钱包",
                title = "到账成功",
                content = "您账户于今日15:00到账了1笔约63,700元备用金（具体以审核为准），点击>>",
                timestampMs = now,
                notificationId = "loan-ad-1"
            )
        )
        assertEquals(IngestAck.FILTERED, ack1)

        val ack2 = engine.ingestNotification(
            RawNotification(
                appPackage = "com.synth.wallet",
                appName = "合成钱包",
                title = "到账成功\n",
                content = "您账户于今日15:00到账了1笔约63,700元备用金（具体以审核为准），点击>>",
                timestampMs = now + 500L,
                notificationId = "loan-ad-2"
            )
        )
        assertEquals(IngestAck.FILTERED, ack2)

        // Mixed real repayment + promo credit limit -> books ONLY 50.00 and strips promo from decision hints
        val ack3 = engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "短信",
                sourceType = "sms",
                title = "95533",
                content = "【建设银行】您账户7742已还款50元，支付宝信用额度约63,700元（具体以审核为准），点击>>",
                timestampMs = now + 1_000L,
                notificationId = "mixed-repay-1"
            )
        )
        assertEquals(IngestAck.DURABLE, ack3)
        // Inspect queued payload before flush: excluded promo MUST NOT inject Alipay gateway into decisionTextForHints
        val queuedItem = store.listOfflineQueue().single()
        assertFalse(
            "Excluded promo clause MUST NOT leak gateway signal into decisionTextForHints",
            queuedItem.payload.decisionTextForHints.contains("支付宝")
        )
        assertFalse(
            "Excluded promo clause MUST NOT leak 63,700 into decisionTextForHints",
            queuedItem.payload.decisionTextForHints.contains("63,700")
        )
        assertEquals("NONE", DeepSeekGatekeeperClient.detectGatewayHint(queuedItem.payload.decisionTextForHints))

        now += 5_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        val txs = store.listTransactions()
        assertEquals("Only the real 50.00 repayment must be stored", 1, txs.size)
        assertEquals(5000L, txs.single().amountMinor)
    }

    @Test
    fun thousandsGroupingForeignFxAndZeroAuthPreserved() {
        // Multi-group valid thousands vs malformed groupings
        val validMulti = AmountCandidateExtractor.extract("实际支付1,234,567.89元")
        assertEquals(123_456_789L, validMulti.primaryCandidate?.amountMinor)

        val malformed1 = AmountCandidateExtractor.extract("优惠参考¥12,34")
        assertTrue("Malformed grouping 12,34 must not split into 34", malformed1.candidates.isEmpty())

        val malformed2 = AmountCandidateExtractor.extract("优惠参考¥1,2345")
        assertTrue("Malformed grouping 1,2345 must not split", malformed2.candidates.isEmpty())

        // Foreign currency debit + estimated RMB conversion -> 1 tx, USD primary + est CNY settlement
        var now = 1_765_101_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "短信",
                sourceType = "sms",
                title = "95555",
                content = "【招商银行】您尾号7742信用卡消费USD 10.00（约合人民币72.30元）。",
                timestampMs = now,
                notificationId = "fx-1"
            )
        )
        // Zero-yuan pay-later authorization remains preserved
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "已使用先用后付，0元下单，明日将自动扣款19.90元",
                timestampMs = now + 500L,
                notificationId = "zero-1"
            )
        )
        now += 5_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val recorded = store.listTransactions().filter { it.status == TxStatus.RECORDED }
        assertEquals(1, recorded.size)
        val fxTx = recorded.single()
        assertEquals("USD", fxTx.currency)
        assertEquals(1000L, fxTx.amountMinor)
        assertEquals(7230L, fxTx.settlementAmountMinor)
        assertTrue(fxTx.settlementIsEstimated)

        val ignored = store.listTransactions().filter { it.status == TxStatus.IGNORED }
        assertEquals("Zero-auth branch must still record as IGNORED", 1, ignored.size)
    }

    // -------------------------------------------------------------------------
    // 2. Scoped numeric merchants, UI boilerplate & trusted parenthesized tails
    // -------------------------------------------------------------------------

    @Test
    fun scopedNumericMerchantExtractionAndNegativeGuards() {
        assertEquals(
            "合成小吃016店",
            AiClient.extractMerchant("【建设银行】您账户7742于12月8日10:15向支付宝-合成小吃016店支出12.97元,可用余额316.02元。")
        )
        assertEquals("7-Eleven", AiClient.extractMerchant("向7-Eleven消费15.00元"))
        assertEquals("85度C", AiClient.extractMerchant("商户：85度C，实付18.00元"))
        assertEquals("餐饮", AiClient.inferCategory("向合成小吃016店支出12.97元", "合成小吃016店", TxDirection.EXPENSE))

        // Negative guards: card tails, long IDs, pure digits, dates must NEVER become merchants
        assertEquals("未知商户", AiClient.extractMerchant("您账户7742向尾号9988转账500.00元"))
        assertEquals("未知商户", AiClient.extractMerchant("向123456789012支出10.00元"))
        assertEquals("未知商户", AiClient.extractMerchant("向2026年12月8日支出10.00元"))
    }

    @Test
    fun screenParserBlocksNavigationButtonsAndExtractsTrustedParenthesizedTail() {
        val capture = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_ALIPAY,
            className = "com.alipay.android.msp.ui.views.MspContainerActivity",
            rawTexts = listOf(
                "支付成功",
                "¥12.97",
                "回首页",
                "付款方式",
                "建设银行储蓄卡(7742)"
            ),
            observedAtMs = 1_765_102_000_000L
        )
        assertNotNull(capture)
        assertEquals("未知商户", capture!!.merchant)
        assertEquals("建设银行储蓄卡(7742)", capture.paymentMethod)

        // Trusted parenthesized tail extraction + negative cases
        assertEquals("7742", LedgerEngine.extractTrustedParenthesizedCardTailFromMethod("建设银行储蓄卡(7742)"))
        assertEquals("2026", LedgerEngine.extractTrustedParenthesizedCardTailFromMethod("建设银行储蓄卡(2026)"))
        assertNull(LedgerEngine.extractTrustedParenthesizedCardTailFromMethod("建设银行储蓄卡(2026年有效)"))
        assertNull(LedgerEngine.extractTrustedParenthesizedCardTailFromMethod("建设银行储蓄卡(7742)+余额宝"))
        assertNull(LedgerEngine.extractTrustedParenthesizedCardTailFromMethod("非银行渠道(7742)"))
    }

    // -------------------------------------------------------------------------
    // 3. Syntax-role card tails, mirror transfer & non-transitive dedup summary
    // -------------------------------------------------------------------------

    @Test
    fun syntaxRoleCardTailIsInvariantToOwnCardOrderAndMirrorRejectsThirdPartyTransfers() {
        val t1 = LedgerEngine.extractSelfAndCounterpartyTails("", "您账户7742向尾号9988转账500.00元")
        assertEquals("7742", t1.first)
        assertEquals("9988", t1.second)

        val t2 = LedgerEngine.extractSelfAndCounterpartyTails("", "对方尾号9988转入您账户7742 500.00元")
        assertEquals("7742", t2.first)
        assertEquals("9988", t2.second)

        // Order-independence + negative mirror transfer (A->other + other->B MUST NOT net)
        for (ownOrder in listOf(listOf("9988", "7742", "3351"), listOf("3351", "7742", "9988"))) {
            var now = 1_765_103_000_000L
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
            engine.updateProfile(UserProfile(ownCardTails = ownOrder))

            // Transfer A(7742) -> external 8811
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "短信",
                    sourceType = "sms",
                    title = "95533",
                    content = "【建设银行】您账户7742向尾号8811转账500.00元。",
                    timestampMs = now,
                    notificationId = "m-out-${ownOrder.first()}"
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            // Transfer external 6622 -> B(3351)
            now += 10_000L
            engine.ingestNotification(
                RawNotification(
                    appPackage = "com.android.mms",
                    appName = "短信",
                    sourceType = "sms",
                    title = "95555",
                    content = "【招商银行】对方尾号6622转入您账户3351 500.00元。",
                    timestampMs = now,
                    notificationId = "m-in-${ownOrder.first()}"
                )
            )
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)

            val recorded = store.listTransactions().filter { it.status == TxStatus.RECORDED }
            assertEquals("A->other and other->B MUST NOT falsely mirror-net", 2, recorded.size)
            assertTrue(recorded.any { it.paymentMethod.contains("7742") })
            assertTrue(recorded.any { it.paymentMethod.contains("3351") })
        }
    }

    @Test
    fun dedupEstimationRejectsTransitiveChainsCyclesAndLegacyUntypedRelatedTxIds() {
        val now = 1_765_104_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, nowProvider = { now }, forceLocalOnly = true)

        fun tx(
            id: String,
            status: TxStatus,
            related: String?,
            reasoning: String,
            occurredAtMs: Long = now,
            amountMinor: Long = 1297L
        ) = Transaction(
            id = id,
            occurredAtMs = occurredAtMs,
            direction = TxDirection.EXPENSE,
            amountMinor = amountMinor,
            currency = "CNY",
            scale = 2,
            merchant = "合成商户",
            itemSummary = "消费",
            category = "餐饮",
            paymentMethod = "建设银行(7742)",
            sourceChannels = listOf("短信"),
            mergedNotifications = 1,
            status = status,
            relatedTxId = related,
            aiReasoning = reasoning
        )

        // 1. Valid 1-to-1 explicit duplicate -> deducts 1297
        store.saveTransaction(tx("a1", TxStatus.RECORDED, null, "正常"))
        store.saveTransaction(tx("a2", TxStatus.NEEDS_REVIEW, "a1", "[短窗内存在同渠道同额疑似重推，已保留独立账单供核对]"))
        assertEquals(1297L, engine.getSummary(now).byCurrency["CNY"]!!.suspectDuplicateExpenseMinor)

        // 2. Transitive chain c3 -> c2 -> c1 -> ambiguous, 0 deduction
        store.clearLedgerAndLogs()
        store.saveTransaction(tx("c1", TxStatus.RECORDED, null, "正常"))
        store.saveTransaction(tx("c2", TxStatus.NEEDS_REVIEW, "c1", "[5分钟内存在同额跨渠道记录]"))
        store.saveTransaction(tx("c3", TxStatus.NEEDS_REVIEW, "c2", "[5分钟内存在同额跨渠道记录]"))
        assertEquals(0L, engine.getSummary(now).byCurrency["CNY"]!!.suspectDuplicateExpenseMinor)

        // 3. Cycle k1 <-> k2 -> 0 deduction
        store.clearLedgerAndLogs()
        store.saveTransaction(tx("k1", TxStatus.NEEDS_REVIEW, "k2", "[5分钟内存在同额跨渠道记录]"))
        store.saveTransaction(tx("k2", TxStatus.NEEDS_REVIEW, "k1", "[5分钟内存在同额跨渠道记录]"))
        assertEquals(0L, engine.getSummary(now).byCurrency["CNY"]!!.suspectDuplicateExpenseMinor)

        // 4. Legacy untyped relatedTxId -> 0 deduction
        store.clearLedgerAndLogs()
        store.saveTransaction(tx("u1", TxStatus.RECORDED, null, "正常"))
        store.saveTransaction(tx("u2", TxStatus.NEEDS_REVIEW, "u1", "旧库未知原因待核对"))
        assertEquals(0L, engine.getSummary(now).byCurrency["CNY"]!!.suspectDuplicateExpenseMinor)

        // 5. Cross-month target -> 0 deduction
        store.clearLedgerAndLogs()
        store.saveTransaction(tx("m1", TxStatus.RECORDED, null, "正常", occurredAtMs = now - 40L * 86_400_000L))
        store.saveTransaction(tx("m2", TxStatus.NEEDS_REVIEW, "m1", "[5分钟内存在同额跨渠道记录]", occurredAtMs = now))
        assertEquals(0L, engine.getSummary(now).byCurrency["CNY"]!!.suspectDuplicateExpenseMinor)
    }

    // -------------------------------------------------------------------------
    // 4. DeepSeek gatekeeper fake-transport guardrails
    // -------------------------------------------------------------------------

    @Test
    fun gatekeeperGuardrailIgnoresUnsubstantiatedNoiseAndLowConfKeepNewWithoutNewFields() {
        val cloudStore = newTempCloudStore()
        cloudStore.saveSettings(
            enabled = true,
            model = "deepseek-chat",
            newApiKey = "sk-synthetic-b16-key",
            autoGateEnabled = true
        )
        val authId = cloudStore.currentAutoGateAuthId()!!

        // UNKNOWN merchant + no gateway/repayment/candidates -> NotProjectable (0 network calls)
        val notProj = DeepSeekGatekeeperClient.buildOutboundProjection(
            channelRole = "SMS",
            localMerchant = "未知商户",
            sanitizedTextForHints = "【建设银行】您账户7742支出12.97元",
            direction = TxDirection.EXPENSE,
            profile = UserProfile(),
            candidateInputs = emptyList()
        )
        assertTrue(notProj is GatekeeperProjectionResult.NotProjectable)

        // Fake HTTP transport capturing outbound JSON schema and returning SUGGEST_NOISE or low-conf KEEP_NEW
        val capturedRequestBody = AtomicReference<String>("")
        val responseJsonRef = AtomicReference<String>("")
        val fakeTransport = GatekeeperHttpTransport { _, _, reqBody, _, _ ->
            capturedRequestBody.set(reqBody)
            object : GatekeeperHttpCall {
                override fun execute(): GatekeeperHttpResponse = object : GatekeeperHttpResponse {
                    override val statusCode: Int = 200
                    override val retryAfterHeader: String? = null
                    override val bodyStream: InputStream = ByteArrayInputStream(
                        JSONObject().put(
                            "choices",
                            org.json.JSONArray().put(
                                JSONObject().put(
                                    "message",
                                    JSONObject().put("content", responseJsonRef.get())
                                )
                            )
                        ).toString().toByteArray(Charsets.UTF_8)
                    )
                    override fun close() = Unit
                }
                override fun abort() = Unit
                override fun close() = Unit
            }
        }

        val evaluator: (
            SecureCloudAiStore, String, com.walletwatcher.app.core.GatekeeperOutboundProjection,
            TxDirection, UserProfile, () -> Boolean, ((() -> Unit) -> Unit)?
        ) -> GatekeeperResult = { s, expectedAuth, proj, dir, prof, isCancelled, onAbort ->
            DeepSeekGatekeeperClient.evaluateInternal(
                store = s,
                expectedAutoGateAuthId = expectedAuth,
                projection = proj,
                direction = dir,
                profile = prof,
                transport = fakeTransport,
                totalTimeoutMs = 5_000L,
                nowMonoMs = { System.nanoTime() / 1_000_000L },
                isCancelled = isCancelled,
                onAbortHandle = onAbort
            )
        }

        var now = 1_765_105_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            cloudAiStore = cloudStore,
            gatekeeperEvaluator = evaluator
        )

        // Case A: Cloud returns SUGGEST_NOISE + NOISE_CANDIDATE for a settled local bank SMS -> IGNORED!
        responseJsonRef.set(
            """{"action":"SUGGEST_NOISE","candidateAlias":null,"suggestedCategory":"忽略提醒","suggestedMerchant":"按钮噪声","reasonCode":"NOISE_CANDIDATE","confidence":0.92}"""
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "短信",
                sourceType = "sms",
                title = "95533",
                content = "【建设银行】您账户7742向支付宝-合成小吃016店支出12.97元，可用余额316.02元。",
                timestampMs = now,
                notificationId = "gk-noise-1"
            )
        )
        now += 3_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        val txA = store.listTransactions().single()
        assertEquals("Unsubstantiated SUGGEST_NOISE must NOT elevate reliable local voucher", TxStatus.RECORDED, txA.status)
        assertEquals("餐饮", txA.category)
        assertFalse("Contradictory NOISE_CANDIDATE summary must be ignored", txA.aiReasoning.contains("疑似非动账"))

        // Verify zero new outbound user payload fields
        val reqObj = JSONObject(capturedRequestBody.get())
        val userJson = JSONObject(reqObj.getJSONArray("messages").getJSONObject(1).getString("content"))
        val keys = userJson.keys().asSequence().toSet()
        assertEquals(setOf("channelRole", "merchantLabel", "gatewayHint", "repaymentHint", "direction", "candidates"), keys)

        // Case B: Cloud returns KEEP_NEW with confidence=0.55 -> reliable local voucher stays RECORDED!
        responseJsonRef.set(
            """{"action":"KEEP_NEW","candidateAlias":null,"suggestedCategory":null,"suggestedMerchant":null,"reasonCode":"UNCERTAIN_KEEP_REVIEW","confidence":0.55}"""
        )
        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "短信",
                sourceType = "sms",
                title = "95533",
                content = "【建设银行】您账户7742向支付宝-合成面馆008店支出21.00元，可用余额295.02元。",
                timestampMs = now,
                notificationId = "gk-lowconf-2"
            )
        )
        now += 3_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        engine.replayOfflineQueue()

        val txB = store.listTransactions().first { it.amountMinor == 2100L }
        assertEquals("KEEP_NEW with confidence < 0.70 must NOT promote reliable voucher to NEEDS_REVIEW", TxStatus.RECORDED, txB.status)
        assertNotNull(authId)
    }

    // -------------------------------------------------------------------------
    // 5. Durable IngestAck, Restore-Gate Concurrency, Summary Multiset & smsRepostShape
    // -------------------------------------------------------------------------

    @Test
    fun failedStoreWriteReturnsFailedWithoutPoisoningCacheAndDeferOnRestoreFalsePropagates() {
        var now = 1_765_106_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, dedupWindowMs = 10_000L, nowProvider = { now }, forceLocalOnly = true)

        val sms = RawNotification(
            appPackage = "com.android.mms",
            appName = "短信",
            sourceType = "sms",
            title = "95533",
            content = "【建设银行】您账户7742向支付宝-合成商店支出18.00元，可用余额100.00元。",
            timestampMs = now,
            notificationId = "fail-retry-1",
            observationReceiptId = "rcpt-fail-retry-1"
        )
        store.failNextEnqueueOffline = true
        val ackFail = engine.ingestNotification(sms, deferOnRestore = false)
        assertEquals(IngestAck.FAILED, ackFail)
        assertEquals("Failed persistence must not publish into RAM buffer", 0, engine.activeBufferCount())

        // Subsequent retry with same notificationId MUST succeed (dedup cache was NOT poisoned!)
        val ackOk = engine.ingestNotification(sms, deferOnRestore = false)
        assertEquals(IngestAck.DURABLE, ackOk)
        assertEquals(1, engine.activeBufferCount())

        // Duplicate delivery with same observationReceiptId even after flushing to ledger -> idempotent DURABLE, no double count
        now += 15_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals(1, store.listTransactions().size)
        val ackIdempotent = engine.ingestNotification(sms, deferOnRestore = false)
        assertEquals(IngestAck.DURABLE, ackIdempotent)
        assertEquals(0, engine.activeBufferCount())
        assertEquals(1, store.listTransactions().size)

        // deferOnRestore=false during restore barrier returns DEFERRED without pushing into engine's deferred queue
        val insideBarrierAck = AtomicReference<IngestAck>()
        engine.withRestoreBarrier {
            insideBarrierAck.set(
                engine.ingestNotification(
                    sms.copy(notificationId = "during-restore-1", observationReceiptId = "rcpt-during-1"),
                    deferOnRestore = false
                )
            )
        }
        assertEquals(IngestAck.DEFERRED, insideBarrierAck.get())
        assertEquals("Engine must not auto-replay deferOnRestore=false events", 0, engine.activeBufferCount())
    }

    @Test
    fun notificationCoordinatorLatchConcurrencyRestoreReopenUnbindClearAndSummaryMultiset() {
        var now = 1_765_107_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val diag = DiagnosticLogBuffer(capacity = 100, nowProvider = { now })
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            diagnosticLogs = diag
        )
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            val coord = NotificationDeliveryCoordinator(
                ingestFn = { raw, defer, expectedClearEpoch ->
                    engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = expectedClearEpoch)
                },
                gateStateProvider = { engine.currentRestoreGateState() },
                addGateListener = { l -> engine.addRestoreGateListener(l) },
                removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                nowProvider = { now },
                retryDelaysMs = listOf(40L, 80L, 160L),
                executor = exec
            )
            coord.onListenerConnected()

            // A. Summary multiset [X] -> [X, X] produces 2 independent transactions (zero /0 collision!)
            val lineX = "【建设银行】您账户7742向支付宝-合成茶饮支出12.00元。"
            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "0|com.hihonor.mms|1|null|100",
                    title = "建设银行",
                    content = "[1条]",
                    timestampMs = now,
                    sourceType = "sms",
                    isGroupSummary = true,
                    textLines = listOf(lineX)
                )
            )
            // Wait for first line to become durable
            val deadline1 = System.currentTimeMillis() + 3_000L
            while (engine.activeBufferCount() < 1 && System.currentTimeMillis() < deadline1) Thread.sleep(15L)
            assertEquals(1, engine.activeBufferCount())
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)
            assertEquals(1, store.listTransactions().size)

            // Now [X, X] arrives -> 2nd identical real SMS MUST be emitted & booked (not swallowed!)
            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "0|com.hihonor.mms|1|null|100",
                    title = "建设银行",
                    content = "[2条]",
                    timestampMs = now + 100L,
                    sourceType = "sms",
                    isGroupSummary = true,
                    textLines = listOf(lineX, lineX)
                )
            )
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (engine.activeBufferCount() < 1 && System.currentTimeMillis() < deadline2) Thread.sleep(15L)
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)
            assertEquals("Summary [X]->[X,X] must produce 2 independent transactions", 2, store.listTransactions().size)

            // B. Restore barrier failure still reopens gate and retries listener-owned DEFERRED delivery
            val restoreStarted = CountDownLatch(1)
            val allowRestoreExit = CountDownLatch(1)
            val restoreThread = Thread {
                runCatching {
                    engine.withRestoreBarrier {
                        restoreStarted.countDown()
                        allowRestoreExit.await(3, TimeUnit.SECONDS)
                        throw IllegalStateException("simulated restore failure")
                    }
                }
            }
            restoreThread.start()
            assertTrue(restoreStarted.await(3, TimeUnit.SECONDS))

            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "0|com.hihonor.mms|99|null|100",
                    title = "建设银行",
                    content = "【建设银行】您账户7742向支付宝-合成书店支出25.00元，可用余额88.00元。",
                    timestampMs = now + 500L,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )
            val deferDeadline = System.currentTimeMillis() + 3_000L
            while (coord.pendingDeferredCount() < 1 && System.currentTimeMillis() < deferDeadline) Thread.sleep(15L)
            assertEquals(1, coord.pendingDeferredCount())

            // Release failed restore -> gate reopens -> coordinator retries and persists even though ledgerEpoch incremented!
            allowRestoreExit.countDown()
            restoreThread.join(3_000L)
            val retryDeadline = System.currentTimeMillis() + 3_000L
            while (engine.activeBufferCount() < 1 && System.currentTimeMillis() < retryDeadline) Thread.sleep(15L)
            assertEquals("Deferred notification must be retried and persisted after failed restore reopens gate", 1, engine.activeBufferCount())
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)
            assertTrue(store.listTransactions().any { it.amountMinor == 2500L })

            // C. Unbind cancels pending DEFERRED retries cleanly
            val restoreStarted2 = CountDownLatch(1)
            val allowRestoreExit2 = CountDownLatch(1)
            val restoreThread2 = Thread {
                engine.withRestoreBarrier {
                    restoreStarted2.countDown()
                    allowRestoreExit2.await(3, TimeUnit.SECONDS)
                }
            }
            restoreThread2.start()
            assertTrue(restoreStarted2.await(3, TimeUnit.SECONDS))

            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "0|com.hihonor.mms|100|null|100",
                    title = "建设银行",
                    content = "【建设银行】您账户7742向支付宝-合成文具支出33.00元，可用余额55.00元。",
                    timestampMs = now + 500L,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )
            val deferDeadline2 = System.currentTimeMillis() + 3_000L
            while (coord.pendingDeferredCount() < 1 && System.currentTimeMillis() < deferDeadline2) Thread.sleep(15L)
            coord.onListenerDisconnected()
            assertEquals("Unbind must clear deferred retries", 0, coord.pendingDeferredCount())
            allowRestoreExit2.countDown()
            restoreThread2.join(3_000L)
            Thread.sleep(120L)
            assertEquals("Disconnected generation must not deliver stale deferred notifications", 0, engine.activeBufferCount())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun partialBatchRetryAndGateOpenBeforeSubscribeAndClearAllDataInvalidation() {
        val gateRef = AtomicReference(RestoreGateState(open = true, gateSeq = 2L, clearEpoch = 1L))
        val gateListeners = java.util.concurrent.CopyOnWriteArrayList<(RestoreGateState) -> Unit>()
        val deliveredCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val yAttempt = AtomicInteger(0)
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            val coord = NotificationDeliveryCoordinator(
                ingestFn = { raw, _, _ ->
                    deliveredCounts.computeIfAbsent(raw.content) { AtomicInteger(0) }.incrementAndGet()
                    if (raw.content.contains("Y")) {
                        if (yAttempt.getAndIncrement() == 0) {
                            // Gate opens right AFTER returning DEFERRED and BEFORE addGateListener completes!
                            val opened = RestoreGateState(open = true, gateSeq = 3L, clearEpoch = 1L)
                            gateRef.set(opened)
                            IngestAck.DEFERRED
                        } else {
                            IngestAck.DURABLE
                        }
                    } else {
                        IngestAck.DURABLE
                    }
                },
                gateStateProvider = { gateRef.get() },
                addGateListener = { l ->
                    gateListeners.add(l)
                    gateRef.get()
                },
                removeGateListener = { l -> gateListeners.remove(l) },
                retryDelaysMs = listOf(50L, 100L),
                executor = exec
            )
            coord.onListenerConnected()

            // Batch [X, Y]: X is DURABLE, Y returns DEFERRED while gate opens before subscribe -> Y retried, X NEVER re-sent!
            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "sum-key-partial",
                    title = "银行短信",
                    content = "[2条]",
                    timestampMs = 1_765_108_000_000L,
                    sourceType = "sms",
                    isGroupSummary = true,
                    textLines = listOf("消息X 10元", "消息Y 20元")
                )
            )
            val deadline = System.currentTimeMillis() + 3_000L
            while ((deliveredCounts["消息Y 20元"]?.get() ?: 0) < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(15L)
            }
            assertEquals("Already durable X must NOT be resent during partial batch retry", 1, deliveredCounts["消息X 10元"]?.get())
            assertEquals("Deferred Y must be retried immediately via replayable gate state", 2, deliveredCounts["消息Y 20元"]?.get())

            // ClearAllData invalidates pre-clear DEFERRED backlog
            gateRef.set(RestoreGateState(open = false, gateSeq = 4L, clearEpoch = 1L))
            val zAttempts = AtomicInteger(0)
            val coordClear = NotificationDeliveryCoordinator(
                ingestFn = { _, _, _ ->
                    zAttempts.incrementAndGet()
                    IngestAck.DEFERRED
                },
                gateStateProvider = { gateRef.get() },
                addGateListener = { l -> gateListeners.add(l); gateRef.get() },
                removeGateListener = { l -> gateListeners.remove(l) },
                retryDelaysMs = listOf(50L, 100L),
                executor = exec
            )
            coordClear.onListenerConnected()
            coordClear.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "clear-key-1",
                    title = "短信",
                    content = "消息Z 30元",
                    timestampMs = 1_765_108_010_000L,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )
            val d2 = System.currentTimeMillis() + 2_000L
            while (coordClear.pendingDeferredCount() < 1 && System.currentTimeMillis() < d2) Thread.sleep(15L)
            // Simulate clearAllData bumping clearEpoch
            val clearedState = RestoreGateState(open = true, gateSeq = 5L, clearEpoch = 2L)
            gateRef.set(clearedState)
            gateListeners.forEach { it(clearedState) }
            Thread.sleep(120L)
            assertEquals("clearAllData must invalidate pre-clear deferred retry", 0, coordClear.pendingDeferredCount())
            assertEquals("Pre-clear item must not be retried after clearEpoch bump", 0, zAttempts.get())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun distinctKeySmsRepostEntersNeedsReviewWithClosedSetDiagWhileChangedBalanceBooksTwoRecorded() {
        var now = 1_765_109_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val diag = DiagnosticLogBuffer(capacity = 50, nowProvider = { now })
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            diagnosticLogs = diag
        )

        val smsText = "【建设银行】您账户7742于12月8日17:15向支付宝-合成小吃016店支出12.97元,可用余额316.02元。"
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = smsText,
                timestampMs = now,
                notificationId = "sms-k1",
                notifWhenMs = now,
                notifGroupKeyHash = "g111"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        // 5 seconds later, same SMS reposted with DISTINCT notificationId -> 2nd row NEEDS_REVIEW + closed-set telemetry
        now += 3_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = smsText,
                timestampMs = now,
                notificationId = "sms-k2",
                notifWhenMs = now - 5_000L,
                notifGroupKeyHash = "g111"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val txs = store.listTransactions()
        assertEquals("Distinct-key SMS repost must not silently swallow", 2, txs.size)
        assertEquals(1, txs.count { it.status == TxStatus.RECORDED })
        val suspect = txs.single { it.status == TxStatus.NEEDS_REVIEW }
        assertNotNull(suspect.relatedTxId)
        assertTrue(suspect.aiReasoning.contains("短窗内存在同渠道同额疑似重推"))

        val shapeEvent = diag.snapshotEvents().firstOrNull { it.category == "NOTIFY" && it.action == "SMS_REPOST_SHAPE" }
        assertNotNull("Closed-set SMS_REPOST_SHAPE telemetry must be recorded", shapeEvent)
        assertEquals("DISTINCT_KEY", shapeEvent!!.fields["keyShape"])
        assertEquals("WHEN_EQ", shapeEvent.fields["whenShape"])
        assertEquals("GROUP_EQ", shapeEvent.fields["groupShape"])

        // Real second purchase with CHANGED balance (303.05 vs 316.02) -> RECORDED (NOT flagged as repost!)
        now += 5_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = "【建设银行】您账户7742于12月8日17:15向支付宝-合成小吃016店支出12.97元,可用余额303.05元。",
                timestampMs = now,
                notificationId = "sms-k3"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        val afterRealSecond = store.listTransactions()
        assertEquals(3, afterRealSecond.size)
        assertEquals("Changed-balance real second purchase must be RECORDED", 2, afterRealSecond.count { it.status == TxStatus.RECORDED })
    }

    // -------------------------------------------------------------------------
    // 6. Ambiguous Screen 4-Path, 5A 3-Channel Merge & Causal Boundary Chains
    // -------------------------------------------------------------------------

    @Test
    fun ambiguousScreen4PathsNeverMutateExistingTxAndNeverClearTargetNeedsReview() {
        var now = 1_765_110_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )

        // Seed an existing NEEDS_REVIEW transaction with unknown review reason (relatedTxId == null)
        val seeded = Transaction(
            id = "target-nr-1",
            occurredAtMs = now,
            direction = TxDirection.EXPENSE,
            amountMinor = 1297L,
            currency = "CNY",
            scale = 2,
            merchant = "未知商户",
            itemSummary = "消费",
            category = "日用",
            paymentMethod = "建设银行(7742)",
            sourceChannels = listOf("支付宝"),
            mergedNotifications = 1,
            status = TxStatus.NEEDS_REVIEW,
            aiReasoning = "历史未知待核对原因"
        )
        store.saveTransaction(seeded)

        // 1. Ambiguous BILL_DETAIL MUST skip without modifying target or creating any new tx
        val billRes = engine.ingestScreenCapture(
            ScreenBillCapture(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                pageKind = ScreenPageKind.BILL_DETAIL,
                directionHint = "OUT",
                amountMinor = 1297L,
                currency = "CNY",
                scale = 2,
                merchant = "合成小吃016店",
                paymentMethod = "建设银行储蓄卡(7742)",
                actionVerb = "支付成功",
                eventTimeMs = now,
                observedAtMs = now + 1_000L,
                externalId = null,
                screenFingerprint = "amb-bill-1",
                hasAmbiguousAmounts = true
            )
        )
        assertEquals(ScreenIngestOutcome.SKIPPED_AMBIGUOUS, billRes)
        assertEquals(1, store.listTransactions().size)
        assertEquals(1, store.getTransaction("target-nr-1")!!.revision)
        assertEquals(TxStatus.NEEDS_REVIEW, store.getTransaction("target-nr-1")!!.status)

        // 2. Ambiguous PAY_SUCCESS MUST NOT mutate target; creates independent NEEDS_REVIEW row
        val payRes = engine.ingestScreenCapture(
            ScreenBillCapture(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                pageKind = ScreenPageKind.PAY_SUCCESS,
                directionHint = "OUT",
                amountMinor = 1297L,
                currency = "CNY",
                scale = 2,
                merchant = "合成小吃016店",
                paymentMethod = "建设银行储蓄卡(7742)",
                actionVerb = "支付成功",
                eventTimeMs = now + 2_000L,
                observedAtMs = now + 2_000L,
                externalId = null,
                screenFingerprint = "amb-pay-1",
                hasAmbiguousAmounts = true
            )
        )
        assertEquals(ScreenIngestOutcome.ENQUEUED_NEW, payRes)
        now += 5_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals("Target revision must remain untouched", 1, store.getTransaction("target-nr-1")!!.revision)
        assertEquals("Target NEEDS_REVIEW must NEVER be cleared", TxStatus.NEEDS_REVIEW, store.getTransaction("target-nr-1")!!.status)
        assertEquals(2, store.listTransactions().size)
    }

    @Test
    fun gapA5AThreeChannelAutoMergeAndChainedSplitUndoReSplitAndShuffledBackupEquivalence() {
        var now = 1_765_112_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("7742")))

        // 1. Alipay screen capture arrives first (17:15:29) with button "回首页" filtered -> merchant=未知商户, tail=7742
        val t0 = now
        engine.ingestScreenCapture(
            ScreenBillCapture(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                pageKind = ScreenPageKind.PAY_SUCCESS,
                directionHint = "OUT",
                amountMinor = 1297L,
                currency = "CNY",
                scale = 2,
                merchant = "未知商户",
                paymentMethod = "建设银行储蓄卡(7742)",
                actionVerb = "支付成功",
                eventTimeMs = t0,
                observedAtMs = t0,
                externalId = null,
                screenFingerprint = "gapA-screen-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals(1, store.listTransactions().size)

        // 2. M1: CCB Bank SMS arrives 18s later -> merges into Alipay screen tx!
        now += 16_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = "【建设银行】您账户7742于12月8日17:15向支付宝-合成小吃016店支出12.97元,可用余额316.02元。",
                timestampMs = now,
                notificationId = "gapA-sms-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals("M1 must auto-merge Alipay + CCB SMS into 1 tx", 1, store.listTransactions().size)
        val afterM1 = store.listTransactions().single()
        assertEquals("合成小吃016店", afterM1.merchant)
        assertEquals("餐饮", afterM1.category)
        assertEquals(2, store.listSourcesForTransaction(afterM1.id).size)

        // 3. M2 (5A!): CCB Bank App notification arrives 13s later -> merges into [Alipay + SMS] via single-source SMS<->BANK_APP!
        now += 11_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                title = "动账通知",
                content = "您尾号7742的储蓄卡12月8日17:15支出人民币12.97元。",
                timestampMs = now,
                notificationId = "gapA-app-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals("M2 (5A) must auto-merge CCB App into [Alipay + SMS]", 1, store.listTransactions().size)
        val afterM2 = store.listTransactions().single()
        assertEquals(3, store.listSourcesForTransaction(afterM2.id).size)

        // 4. Shuffled-backup equivalence check BEFORE splitting: shuffle changes array randomly and restore!
        val snapshot = store.exportLogicalSnapshot(now)
        val shuffledChanges = snapshot.changes.shuffled(Random(42L))
        val shuffledStore = LedgerEngineCoreTest.InMemoryLedgerStore()
        shuffledStore.restoreFromSnapshot(snapshot.copy(changes = shuffledChanges))
        val shuffledEngine = LedgerEngine(
            store = shuffledStore,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )

        // Execute full sequence M1 -> M2 -> S2 -> U(S2) -> S2' -> S1 on the SHUFFLED backup!
        val s2Res = shuffledEngine.splitMergedTransaction(afterM2.id, afterM2.revision)
        assertNotNull("S2 must split 3rd source cleanly", s2Res)
        val (s2Txs, s2Change) = s2Res!!
        val primaryAfterS2 = s2Txs.first { it.id == afterM2.id }
        val childC = s2Txs.first { it.id != afterM2.id }
        assertEquals(2, shuffledStore.listSourcesForTransaction(primaryAfterS2.id).size)
        assertEquals(1, shuffledStore.listSourcesForTransaction(childC.id).size)

        // Verify findLatestUndoableChangeForTransaction finds S2 even on shuffled history
        assertEquals(s2Change.opId, shuffledEngine.findLatestUndoableChangeForTransaction(primaryAfterS2.id)?.opId)

        // U(S2): undo split S2 -> child C becomes REVERTED, primary returns to M2 state with re-authorization!
        assertTrue("U(S2) must succeed", shuffledEngine.undoChange(s2Change.opId))
        val primaryAfterUndoS2 = shuffledStore.getTransaction(afterM2.id)!!
        val childCAfterUndo = shuffledStore.getTransaction(childC.id)!!
        assertEquals(TxStatus.REVERTED, childCAfterUndo.status)
        assertEquals(3, shuffledStore.listSourcesForTransaction(primaryAfterUndoS2.id).size)

        // S2': split M2 AGAIN after U(S2) -> succeeds using child C's updated REVERTED tombstone rev!
        val s2AgainRes = shuffledEngine.splitMergedTransaction(primaryAfterUndoS2.id, primaryAfterUndoS2.revision)
        assertNotNull("S2' after U(S2) must succeed", s2AgainRes)
        val primaryAfterS2Again = s2AgainRes!!.first.first { it.id == afterM2.id }
        assertEquals(2, shuffledStore.listSourcesForTransaction(primaryAfterS2Again.id).size)

        // S1: chained second split -> splits M1 back into original Alipay + SMS!
        val s1Res = shuffledEngine.splitMergedTransaction(primaryAfterS2Again.id, primaryAfterS2Again.revision)
        assertNotNull("S1 chained split must succeed", s1Res)
        val activeFinal = shuffledStore.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Chained S2 -> S1 must restore all 3 independent transactions", 3, activeFinal.size)
        assertTrue(activeFinal.all { shuffledStore.listSourcesForTransaction(it.id).size == 1 })
    }

    @Test
    fun causalChainBlocksEditBetweenMergesAndBlocksUndoSplitAfterChildEdit() {
        var now = 1_765_113_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("7742")))

        // 1. Alipay + M1(SMS)
        engine.ingestScreenCapture(
            ScreenBillCapture(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                pageKind = ScreenPageKind.PAY_SUCCESS,
                directionHint = "OUT",
                amountMinor = 1500L,
                currency = "CNY",
                scale = 2,
                merchant = "未知商户",
                paymentMethod = "建设银行储蓄卡(7742)",
                actionVerb = "支付成功",
                eventTimeMs = now,
                observedAtMs = now,
                externalId = null,
                screenFingerprint = "edit-mid-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = "【建设银行】您账户7742于12月8日18:00向支付宝-合成面馆支出15.00元,可用余额500.00元。",
                timestampMs = now,
                notificationId = "edit-mid-sms"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        val afterM1 = store.listTransactions().single()

        // 2. EDIT between M1 and M2!
        engine.editTransaction(
            txId = afterM1.id,
            expectedRevision = afterM1.revision,
            newMerchant = "合成面馆(编辑版)",
            newCategory = "餐饮",
            newItemSummary = "牛肉面",
            newDirection = TxDirection.EXPENSE,
            confirmReviewed = true,
            saveMerchantRule = false
        )

        // 3. M2(CCB App) merges onto edited tx
        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                title = "动账通知",
                content = "您尾号7742的储蓄卡12月8日18:00支出人民币15.00元。",
                timestampMs = now,
                notificationId = "edit-mid-app"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        val afterM2 = store.listTransactions().single()
        assertEquals(3, store.listSourcesForTransaction(afterM2.id).size)

        // 4. S2 succeeds, leaving edited primary + split child C
        val s2 = engine.splitMergedTransaction(afterM2.id, afterM2.revision)
        assertNotNull("S2 must succeed", s2)
        val primaryAfterS2 = s2!!.first.first { it.id == afterM2.id }
        val childC = s2.first.first { it.id != afterM2.id }
        val s2Change = s2.second

        // 5. S1 MUST be blocked because EDIT intervened between M1 and M2 (and MUST NOT fall back to per-source split!)
        assertNull("M1 -> EDIT -> M2 -> S2 -> S1 must block at S1", engine.splitMergedTransaction(primaryAfterS2.id, primaryAfterS2.revision))
        assertEquals(2, store.listSourcesForTransaction(primaryAfterS2.id).size)

        // 6. Edit child C, then U(S2) MUST fail with 0 writes to DB!
        engine.editTransaction(
            txId = childC.id,
            expectedRevision = childC.revision,
            newMerchant = "修改子单商户",
            newCategory = "购物",
            newItemSummary = "子单编辑",
            newDirection = TxDirection.EXPENSE,
            confirmReviewed = true,
            saveMerchantRule = false
        )
        val revPrimaryBeforeUndo = store.getTransaction(primaryAfterS2.id)!!.revision
        val revChildBeforeUndo = store.getTransaction(childC.id)!!.revision
        val changesBeforeUndo = store.listChanges(Int.MAX_VALUE).size

        assertFalse("U(S2) after editing child C MUST fail", engine.undoChange(s2Change.opId))
        assertEquals(revPrimaryBeforeUndo, store.getTransaction(primaryAfterS2.id)!!.revision)
        assertEquals(revChildBeforeUndo, store.getTransaction(childC.id)!!.revision)
        assertEquals("Failed undo must perform ZERO writes", changesBeforeUndo, store.listChanges(Int.MAX_VALUE).size)
    }

    @Test
    fun fiveARejectsProxyFamilyCardAndBalanceConflict() {
        var now = 1_765_114_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("7742")))

        // Family card cue -> MUST NOT 5A auto-merge
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = "【建设银行】您账户7742亲属卡于12月8日19:00支出人民币28.00元，可用余额400.00元。",
                timestampMs = now,
                notificationId = "fam-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                title = "动账通知",
                content = "您尾号7742的储蓄卡12月8日19:00支出人民币28.00元，可用余额400.00元。",
                timestampMs = now,
                notificationId = "fam-2"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals("Family card cue must block 5A auto-merge", 2, store.listTransactions().size)

        // Exact 1-fen balance conflict (!= 0L) -> MUST NOT auto-merge
        store.clearLedgerAndLogs()
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = "【建设银行】您账户7742于12月8日19:10支出人民币28.00元，可用余额400.01元。",
                timestampMs = now,
                notificationId = "bal-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                title = "动账通知",
                content = "您尾号7742的储蓄卡12月8日19:10支出人民币28.00元，可用余额400.00元。",
                timestampMs = now,
                notificationId = "bal-2"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals("1-fen balance mismatch (!= 0L) must reject auto-merge", 2, store.listTransactions().size)
    }

    @Test
    fun coordinatorSingleShotSmsSurvivesTransientFailureLongRestoreAndRemoveBeforeOpen() {
        var now = 1_765_115_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true
        )
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            val seenReceipts = java.util.concurrent.CopyOnWriteArrayList<String>()
            val failCount = AtomicInteger(2)
            val coord = NotificationDeliveryCoordinator(
                ingestFn = { raw, defer, expectedClearEpoch ->
                    raw.observationReceiptId?.let { seenReceipts.add(it) }
                    if (failCount.getAndDecrement() > 0) {
                        IngestAck.FAILED
                    } else {
                        engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = expectedClearEpoch)
                    }
                },
                gateStateProvider = { engine.currentRestoreGateState() },
                addGateListener = { l -> engine.addRestoreGateListener(l) },
                removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                nowProvider = { now },
                retryDelaysMs = listOf(15L, 25L),
                executor = exec
            )
            coord.onListenerConnected()

            // 1. Single-shot SMS hitting transient FAILED twice MUST retry with SAME receiptId and book 1 tx
            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "single-fail-sms",
                    title = "建设银行",
                    content = "【建设银行】您账户7742向支付宝-合成书局支出19.00元，可用余额300.00元。",
                    timestampMs = now,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )
            val d1 = System.currentTimeMillis() + 3_000L
            while (engine.activeBufferCount() < 1 && System.currentTimeMillis() < d1) Thread.sleep(15L)
            assertEquals("Transient FAILED single-shot SMS must eventually reach buffer", 1, engine.activeBufferCount())
            assertEquals("Exact same observationReceiptId must be reused across FAILED retries", 1, seenReceipts.toSet().size)
            assertTrue("Must have retried at least 3 times total", seenReceipts.size >= 3)
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)
            assertEquals(1, store.listTransactions().size)

            // 2. Long restore outlasting ALL backoff slots + REMOVE arriving BEFORE restore gate opens:
            //    observed single-shot SMS MUST survive both and book once restore finishes!
            val restoreEntered = CountDownLatch(1)
            val releaseRestore = CountDownLatch(1)
            val restoreThread = Thread {
                engine.withRestoreBarrier {
                    restoreEntered.countDown()
                    releaseRestore.await(3, TimeUnit.SECONDS)
                }
            }
            restoreThread.start()
            assertTrue(restoreEntered.await(3, TimeUnit.SECONDS))

            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "long-restore-remove-sms",
                    title = "建设银行",
                    content = "【建设银行】您账户7742向支付宝-合成咖啡支出23.00元，可用余额277.00元。",
                    timestampMs = now + 100L,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )
            // Swipe/REMOVE notification BEFORE restore completes, AND hold restore longer than all retryDelaysMs (15+25=40ms)
            coord.submitRemoved("0", "com.hihonor.mms", "long-restore-remove-sms")
            Thread.sleep(160L)
            assertEquals("Pending observed SMS must NOT be dropped during long restore or on REMOVE", 1, coord.pendingDeferredCount())

            releaseRestore.countDown()
            restoreThread.join(3_000L)

            val d2 = System.currentTimeMillis() + 3_000L
            while (engine.activeBufferCount() < 1 && System.currentTimeMillis() < d2) Thread.sleep(15L)
            assertEquals("Observed SMS must be delivered once long restore opens even after REMOVE", 1, engine.activeBufferCount())
            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)
            assertEquals(2, store.listTransactions().size)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun coordinatorSummaryMultisetShrinkReappearAndRetryHandoffNoDuplicate() {
        val gateRef = AtomicReference(RestoreGateState(open = true, gateSeq = 1L, clearEpoch = 1L))
        val gateListeners = java.util.concurrent.CopyOnWriteArrayList<(RestoreGateState) -> Unit>()
        val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            // A. [X, Y] -> [Y] -> [X, Y] MUST dispatch the newly arrived X (never permanently swallow!)
            val coord = NotificationDeliveryCoordinator(
                ingestFn = { raw, _, _ ->
                    delivered.add(raw.content)
                    IngestAck.DURABLE
                },
                gateStateProvider = { gateRef.get() },
                addGateListener = { l -> gateListeners.add(l); gateRef.get() },
                removeGateListener = { l -> gateListeners.remove(l) },
                retryDelaysMs = listOf(20L, 40L),
                executor = exec
            )
            coord.onListenerConnected()
            val lineX = "【建设银行】您账户7742支出11.00元。"
            val lineY = "【建设银行】您账户7742支出22.00元。"

            fun postSummary(lines: List<String>) {
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "sum-shrink-reappear",
                        title = "建设银行",
                        content = "[${lines.size}条]",
                        timestampMs = 1_765_116_000_000L,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = lines
                    )
                )
            }

            postSummary(listOf(lineX, lineY))
            val d1 = System.currentTimeMillis() + 2_000L
            while (delivered.size < 2 && System.currentTimeMillis() < d1) Thread.sleep(10L)
            assertEquals(2, delivered.size)

            // X dismissed from summary -> [Y]
            postSummary(listOf(lineY))
            Thread.sleep(60L)
            assertEquals("Shrinking [X,Y]->[Y] must not emit extra items", 2, delivered.size)

            // New identical X arrives -> [X, Y]
            postSummary(listOf(lineX, lineY))
            val d2 = System.currentTimeMillis() + 2_000L
            while (delivered.size < 3 && System.currentTimeMillis() < d2) Thread.sleep(10L)
            assertEquals("Re-appearing X in [X,Y]->[Y]->[X,Y] MUST be emitted as a 3rd observation", 3, delivered.size)
            assertEquals(2, delivered.count { it == lineX })

            // B. Retry handoff window: while Y is in-flight during retry, reposting [X, Y] must NOT duplicate Y!
            val yRetryEntered = CountDownLatch(1)
            val allowYRetryFinish = CountDownLatch(1)
            val yCallCount = AtomicInteger(0)
            val coordHandoff = NotificationDeliveryCoordinator(
                ingestFn = { raw, _, _ ->
                    if (raw.content == lineY) {
                        val c = yCallCount.incrementAndGet()
                        if (c == 1) {
                            IngestAck.FAILED
                        } else {
                            yRetryEntered.countDown()
                            allowYRetryFinish.await(3, TimeUnit.SECONDS)
                            IngestAck.DURABLE
                        }
                    } else {
                        IngestAck.DURABLE
                    }
                },
                gateStateProvider = { gateRef.get() },
                addGateListener = { l -> gateListeners.add(l); gateRef.get() },
                removeGateListener = { l -> gateListeners.remove(l) },
                retryDelaysMs = listOf(15L, 30L),
                executor = exec
            )
            coordHandoff.onListenerConnected()
            val evXY = NotificationDeliveryCoordinator.PostedNotificationEvent(
                profileKey = "0",
                appPackage = "com.hihonor.mms",
                appName = "短信",
                notifKey = "sum-handoff",
                title = "建设银行",
                content = "[2条]",
                timestampMs = 1_765_116_010_000L,
                sourceType = "sms",
                isGroupSummary = true,
                textLines = listOf(lineX, lineY)
            )
            coordHandoff.submitPosted(evXY)
            assertTrue("Y retry should enter in-flight state", yRetryEntered.await(3, TimeUnit.SECONDS))
            // Repost identical [X, Y] RIGHT WHILE Y is mid-retry (already dequeued from waitingRetryIds!)
            coordHandoff.submitPosted(evXY)
            allowYRetryFinish.countDown()
            Thread.sleep(120L)
            assertEquals("Reposting [X, Y] during retry handoff must NOT duplicate Y", 2, yCallCount.get())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun coordinatorClearAllDataInterleavedBetweenPreCheckAndEngineCommitRejectsStaleEpoch() {
        var now = 1_765_117_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true
        )
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            val enteredIngestWrapper = CountDownLatch(1)
            val allowEngineCall = CountDownLatch(1)
            val observedAcks = java.util.concurrent.CopyOnWriteArrayList<IngestAck>()
            val coord = NotificationDeliveryCoordinator(
                ingestFn = { raw, defer, expectedClearEpoch ->
                    // Freeze right AFTER coordinator pre-check and BEFORE engine synchronized commit!
                    enteredIngestWrapper.countDown()
                    allowEngineCall.await(3, TimeUnit.SECONDS)
                    val ack = engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = expectedClearEpoch)
                    observedAcks.add(ack)
                    ack
                },
                gateStateProvider = { engine.currentRestoreGateState() },
                addGateListener = { l -> engine.addRestoreGateListener(l) },
                removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                nowProvider = { now },
                retryDelaysMs = listOf(20L, 40L),
                executor = exec
            )
            coord.onListenerConnected()

            // Submit 2 notifications on same stream: #1 pauses between pre-check and engine commit,
            // #2 sits queued behind #1 with pre-clear observedClearEpoch.
            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "clear-race-key",
                    title = "建设银行",
                    content = "【建设银行】您账户7742向支付宝-合成店A支出31.00元，可用余额200.00元。",
                    timestampMs = now,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )
            assertTrue(enteredIngestWrapper.await(3, TimeUnit.SECONDS))
            coord.submitPosted(
                NotificationDeliveryCoordinator.PostedNotificationEvent(
                    profileKey = "0",
                    appPackage = "com.hihonor.mms",
                    appName = "短信",
                    notifKey = "clear-race-key",
                    title = "建设银行",
                    content = "【建设银行】您账户7742向支付宝-合成店B支出32.00元，可用余额168.00元。",
                    timestampMs = now + 50L,
                    sourceType = "sms",
                    isGroupSummary = false,
                    textLines = emptyList()
                )
            )

            // User triggers clearAllData() RIGHT between pre-check and engine commit!
            engine.clearAllData()
            allowEngineCall.countDown()
            Thread.sleep(150L)

            now += 2_000L
            engine.flushExpired(forceAll = true, nowMs = now)
            assertTrue("In-flight pre-clear call must receive STALE_EPOCH", observedAcks.contains(IngestAck.STALE_EPOCH))
            assertEquals("Neither in-flight nor queued pre-clear POST may enter wiped ledger", 0, store.listTransactions().size)
            assertEquals(0, store.listOfflineQueue().size)
            assertEquals(0, coord.pendingDeferredCount())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun mixedWalletPlusSmsGroupRejectsSecondSmsFromDifferentPackageViaWalletBranch() {
        var now = 1_765_118_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("7742")))

        // 1. Alipay screen capture + Bank SMS A (com.hihonor.mms) auto-merge into 1 mixed tx [Alipay + SMS A]
        engine.ingestScreenCapture(
            ScreenBillCapture(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                pageKind = ScreenPageKind.PAY_SUCCESS,
                directionHint = "OUT",
                amountMinor = 1500L,
                currency = "CNY",
                scale = 2,
                merchant = "合成早餐店",
                paymentMethod = "建设银行储蓄卡(7742)",
                actionVerb = "支付成功",
                eventTimeMs = now,
                observedAtMs = now,
                externalId = null,
                screenFingerprint = "mix-alipay-1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "95533",
                content = "【建设银行】您账户7742于12月8日08:00向支付宝-合成早餐店支出15.00元。",
                timestampMs = now,
                notificationId = "mix-sms-pkg1"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        assertEquals("Alipay + SMS A should form 1 merged transaction", 1, store.listTransactions().size)

        // 2. Within 90s, a second SMS arrives from a DIFFERENT SMS package (com.android.mms)
        //    with same card/bank/amount/gateway and no balance field -> MUST NOT bypass via walletBankPositive!
        now += 20_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.android.mms",
                appName = "信息",
                sourceType = "sms",
                title = "95533",
                content = "【建设银行】您账户7742于12月8日08:01向支付宝-合成早餐店支出15.00元。",
                timestampMs = now,
                notificationId = "mix-sms-pkg2"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals(
            "Second SMS from another package must NOT auto-merge into existing [Alipay + SMS] group",
            2,
            active.size
        )
    }

    @Test
    fun corruptedSchema2BoundaryMissingOrMutatedFieldsRefusesSplitWithoutLegacyFallback() {
        var now = 1_765_119_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("7742")))

        // Produce a clean schema=2 auto-merge boundary
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                sourceType = "sms",
                title = "建设银行",
                content = "【建设银行】您账户7742于12月8日14:00向支付宝-合成面包店支出18.00元，可用余额500.00元。",
                timestampMs = now,
                notificationId = "corrupt-s2-sms"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        now += 10_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                sourceType = "notification",
                title = "动账通知",
                content = "您尾号7742的储蓄卡12月8日14:00支出人民币18.00元，可用余额500.00元。",
                timestampMs = now,
                notificationId = "corrupt-s2-app"
            )
        )
        now += 2_000L
        engine.flushExpired(forceAll = true, nowMs = now)
        val mergedTx = store.listTransactions().single()
        val baseSnapshot = store.exportLogicalSnapshot(now)

        fun restoreMutatedAndAttemptSplit(mutateMergeInverse: (org.json.JSONObject) -> Unit): Boolean {
            val mutatedChanges = baseSnapshot.changes.map { c ->
                if (c.opType == com.walletwatcher.app.core.ChangeOpType.MERGE) {
                    val inv = org.json.JSONObject(c.inversePayloadJson)
                    mutateMergeInverse(inv)
                    c.copy(inversePayloadJson = inv.toString())
                } else {
                    c
                }
            }
            val s2 = LedgerEngineCoreTest.InMemoryLedgerStore()
            s2.restoreFromSnapshot(baseSnapshot.copy(changes = mutatedChanges))
            val e2 = LedgerEngine(store = s2, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
            return e2.splitMergedTransaction(mergedTx.id, mergedTx.revision) != null
        }

        // Control: unmutated schema=2 splits cleanly
        assertTrue("Unmutated schema=2 boundary should split", restoreMutatedAndAttemptSplit { })

        // Case 1: missing postMergeTx in schema=2 -> MUST refuse (NO fallback to beta.15!)
        assertFalse(
            "Schema=2 missing postMergeTx MUST refuse split",
            restoreMutatedAndAttemptSplit { inv -> inv.remove("postMergeTx") }
        )
        // Case 2: missing postMergeLinks in schema=2 -> MUST refuse
        assertFalse(
            "Schema=2 missing postMergeLinks MUST refuse split",
            restoreMutatedAndAttemptSplit { inv -> inv.remove("postMergeLinks") }
        )
        // Case 3: corrupted single field (merchant in postMergeTx) -> MUST refuse
        assertFalse(
            "Schema=2 mutated postMergeTx.merchant MUST refuse split",
            restoreMutatedAndAttemptSplit { inv -> inv.getJSONObject("postMergeTx").put("merchant", "被篡改商户") }
        )
        // Case 4: corrupted single field (linkRole in postMergeLinks) -> MUST refuse
        assertFalse(
            "Schema=2 mutated postMergeLinks.linkRole MUST refuse split",
            restoreMutatedAndAttemptSplit { inv -> inv.getJSONArray("postMergeLinks").getJSONObject(0).put("linkRole", "FEE") }
        )
    }

    @Test
    fun coordinatorBackpressurePreservesSummaryBatchAtMaxOneCrossStreamOverflowWithoutRepostAndPurgesOnClear() {
        var now = 1_765_120_000_000L
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            // 1. maxPendingDeliveries=1 on HEALTHY open gate with single summary POST [X, Y] (NO repost):
            //    X frees slot -> ResumeSummary cursor immediately delivers Y -> BOTH booked!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    retryDelaysMs = listOf(15L, 30L),
                    maxPendingDeliveries = 1,
                    executor = exec
                )
                coord.onListenerConnected()
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "bp-sum-max1",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf(
                            "【建设银行】您账户7742向支付宝-合成店X支出11.00元，可用余额300.00元。",
                            "【建设银行】您账户7742向支付宝-合成店Y支出12.00元，可用余额288.00元。"
                        )
                    )
                )
                val d = System.currentTimeMillis() + 3_000L
                while ((engine.activeBufferCount() < 2 || coord.pendingDeferredCount() > 0 || coord.backpressuredActionCount() > 0) && System.currentTimeMillis() < d) {
                    Thread.sleep(15L)
                }
                now += 2_000L
                engine.flushExpired(forceAll = true, nowMs = now)
                assertEquals("max=1 healthy single summary [X,Y] must book BOTH without repost", 2, store.listTransactions().size)
                assertEquals(0, coord.pendingDeferredCount())
                assertEquals(0, coord.backpressuredActionCount())
            }

            // 2 & 3. Cross-stream capacity saturation under restore AND transient FAILED (max=2, 5 single-shot
            //        notifications across 5 distinct streams, ZERO new POSTs) -> ALL 5 delivered once capacity frees!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val failRemaining = AtomicInteger(2) // First 2 deliveries after restore also hit FAILED!
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep ->
                        if (failRemaining.getAndDecrement() > 0) {
                            IngestAck.FAILED
                        } else {
                            engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep)
                        }
                    },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    retryDelaysMs = listOf(15L, 25L),
                    maxPendingDeliveries = 2,
                    executor = exec
                )
                coord.onListenerConnected()

                val restoreEntered = CountDownLatch(1)
                val releaseRestore = CountDownLatch(1)
                val t = Thread {
                    engine.withRestoreBarrier {
                        restoreEntered.countDown()
                        releaseRestore.await(3, TimeUnit.SECONDS)
                    }
                }
                t.start()
                assertTrue(restoreEntered.await(3, TimeUnit.SECONDS))

                // Post 5 distinct single-shot notifications across 5 streams while gate is closed & maxPending=2
                for (k in 1..5) {
                    coord.submitPosted(
                        NotificationDeliveryCoordinator.PostedNotificationEvent(
                            profileKey = "0",
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            notifKey = "bp-stream-$k",
                            title = "建设银行",
                            content = "【建设银行】您账户7742向支付宝-合成跨流店${k}支出${10 + k}.00元，可用余额${500 - k * 20}.00元。",
                            timestampMs = now + k * 100L,
                            sourceType = "sms",
                            isGroupSummary = false,
                            textLines = emptyList()
                        )
                    )
                }
                val dPause = System.currentTimeMillis() + 2_000L
                while ((coord.pendingDeferredCount() < 2 || coord.backpressuredActionCount() < 3) && System.currentTimeMillis() < dPause) {
                    Thread.sleep(15L)
                }
                assertEquals("Active pending must stay capped at maxPendingDeliveries=2", 2, coord.pendingDeferredCount())
                assertEquals("Overflow 3 streams must wait in backpressure queue without dropping", 3, coord.backpressuredActionCount())

                // Release restore -> first 2 also experience transient FAILED -> still ALL 5 MUST drain with ZERO new POST!
                releaseRestore.countDown()
                t.join(3_000L)

                val dDrain = System.currentTimeMillis() + 4_000L
                while ((engine.activeBufferCount() < 5 || coord.pendingDeferredCount() > 0 || coord.backpressuredActionCount() > 0) && System.currentTimeMillis() < dDrain) {
                    Thread.sleep(20L)
                }
                now += 3_000L
                engine.flushExpired(forceAll = true, nowMs = now)
                assertEquals("All 5 cross-stream single-shot events must book without any new POST", 5, store.listTransactions().size)
                assertEquals(0, coord.pendingDeferredCount())
                assertEquals(0, coord.backpressuredActionCount())
            }

            // 4. clearAllData() WHILE capacity-paused Post & ResumeSummary backlog exist -> ZERO resurrection!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val forceFail = java.util.concurrent.atomic.AtomicBoolean(true)
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep ->
                        if (forceFail.get()) {
                            IngestAck.FAILED
                        } else {
                            engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep)
                        }
                    },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    retryDelaysMs = listOf(80L, 120L),
                    maxPendingDeliveries = 1,
                    executor = exec
                )
                coord.onListenerConnected()

                // Stream 1 takes the 1 activePending slot (retrying FAILED) + leaves ResumeSummary([Y]) paused in queue;
                // Stream 2 leaves full Post paused in capacityWaiters.
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "bp-clear-sum",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf(
                            "【建设银行】您账户7742向支付宝-清前店1支出15.00元，可用余额200.00元。",
                            "【建设银行】您账户7742向支付宝-清前店2支出16.00元，可用余额184.00元。"
                        )
                    )
                )
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "bp-clear-other",
                        title = "建设银行",
                        content = "【建设银行】您账户7742向支付宝-清前店3支出17.00元，可用余额167.00元。",
                        timestampMs = now + 50L,
                        sourceType = "sms",
                        isGroupSummary = false,
                        textLines = emptyList()
                    )
                )
                val dWait = System.currentTimeMillis() + 2_000L
                while ((coord.pendingDeferredCount() < 1 || coord.backpressuredActionCount() < 2) && System.currentTimeMillis() < dWait) {
                    Thread.sleep(15L)
                }
                assertEquals(1, coord.pendingDeferredCount())
                assertEquals(2, coord.backpressuredActionCount())

                // Trigger clearAllData() RIGHT WHILE both ResumeSummary and Stream 2 Post are capacity-paused,
                // then allow writes to succeed and verify ZERO pre-clear items resurrect!
                engine.clearAllData()
                forceFail.set(false)
                Thread.sleep(220L)
                now += 2_000L
                engine.flushExpired(forceAll = true, nowMs = now)
                assertEquals("Cleared ledger must have ZERO resurrected transactions", 0, store.listTransactions().size)
                assertEquals(0, coord.pendingDeferredCount())
                assertEquals(0, coord.backpressuredActionCount())
            }
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun coordinatorBoundedRamBacklogEnforcesCapPersistsVisibleGapAcrossRestoreRetryAndPurgesOnClear() {
        var now = 1_765_121_000_000L
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            // 1. maxQueuedBacklog=1 with paused executor & 3 distinct ordinary POSTs:
            //    RAM backlog NEVER exceeds 1; 1st POST books, 2nd & 3rd emit visible persistent NOTIFY_GAP (total=2).
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val diag = com.walletwatcher.app.core.DiagnosticLogBuffer(capacity = 32)
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val totalGapReported = AtomicInteger(0)
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        if (ack == IngestAck.DURABLE) {
                            totalGapReported.addAndGet(count)
                            diag.record("NOTIFY", "OVERFLOW_GAP", mapOf("droppedCount" to count))
                        }
                        ack
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                val blockerEntered = CountDownLatch(1)
                val releaseBlocker = CountDownLatch(1)
                exec.execute {
                    blockerEntered.countDown()
                    releaseBlocker.await(3, TimeUnit.SECONDS)
                }
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS))

                for (k in 1..3) {
                    coord.submitPosted(
                        NotificationDeliveryCoordinator.PostedNotificationEvent(
                            profileKey = "0",
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            notifKey = "ram-cap-post-$k",
                            title = "建设银行",
                            content = "【建设银行】您账户7742向支付宝-队列店${k}支出${20 + k}.00元，可用余额${600 - k * 25}.00元。",
                            timestampMs = now + k * 100L,
                            sourceType = "sms",
                            isGroupSummary = false,
                            textLines = emptyList()
                        )
                    )
                }
                assertEquals("RAM queued units must NEVER exceed maxQueuedBacklog=1", 1, coord.queuedBacklogUnitsForTest())
                assertEquals("2nd & 3rd POST must be accounted in pending gap", 2, coord.pendingGapCountForTest())

                // Flooding REMOVE on unknown streams must remain a zero-allocation no-op.
                for (r in 1..50) {
                    coord.submitRemoved("0", "com.hihonor.mms", "unknown-rm-$r")
                }
                assertEquals(1, coord.queuedBacklogUnitsForTest())

                releaseBlocker.countDown()
                val d = System.currentTimeMillis() + 3_000L
                while ((engine.activeBufferCount() < 1 || totalGapReported.get() < 2 || coord.pendingGapCountForTest() > 0) && System.currentTimeMillis() < d) {
                    Thread.sleep(15L)
                }
                now += 2_000L
                engine.flushExpired(forceAll = true, nowMs = now)
                assertEquals("1st POST must book cleanly", 1, store.listTransactions().size)
                assertEquals("Total reported gap count must equal exact 2 dropped POSTs", 2, totalGapReported.get())
                assertTrue(
                    "Persistent audit log must contain visible NOTIFY_GAP entry",
                    store.listLogs().any { it.stage == "NOTIFY_GAP" && it.message.contains("BACKLOG_SATURATED") }
                )
                assertTrue(
                    "DiagnosticLogBuffer must record structured NOTIFY/OVERFLOW_GAP",
                    diag.snapshotEvents().any { it.category == "NOTIFY" && it.action == "OVERFLOW_GAP" }
                )
            }

            // 2. Oversized 3-line summary [X, Y, Z] with maxQueuedBacklog=1:
            //    NEVER overshoots RAM cap; immediately records visible NOTIFY_GAP for all 3 lines.
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val gapCount = AtomicInteger(0)
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        if (ack == IngestAck.DURABLE) {
                            gapCount.addAndGet(count)
                        }
                        ack
                    },
                    executor = exec
                )
                coord.onListenerConnected()
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "oversized-sum",
                        title = "建设银行",
                        content = "[3条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf(
                            "【建设银行】您账户7742向支付宝-大摘要店1支出11.00元。",
                            "【建设银行】您账户7742向支付宝-大摘要店2支出12.00元。",
                            "【建设银行】您账户7742向支付宝-大摘要店3支出13.00元。"
                        )
                    )
                )
                assertEquals("Oversized summary must NOT overshoot maxQueuedBacklog=1", 0, coord.queuedBacklogUnitsForTest())
                val d = System.currentTimeMillis() + 3_000L
                while (gapCount.get() < 3 && System.currentTimeMillis() < d) {
                    Thread.sleep(15L)
                }
                assertEquals("All 3 lines of rejected oversized summary must be reported", 3, gapCount.get())
                assertTrue(store.listLogs().any { it.stage == "NOTIFY_GAP" && it.message.contains("3 条") })
            }

            // 3. Overflow DURING restore barrier + transient store failure on 1st gap write:
            //    Gap alert waits until restore opens, retries after transient failure, and persists visibly!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val gapAttempts = AtomicInteger(0)
                val gapPersisted = AtomicInteger(0)
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 25L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        if (gapAttempts.incrementAndGet() == 1) {
                            IngestAck.FAILED
                        } else {
                            val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                            if (ack == IngestAck.DURABLE) {
                                gapPersisted.addAndGet(count)
                            }
                            ack
                        }
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                val restoreEntered = CountDownLatch(1)
                val releaseRestore = CountDownLatch(1)
                val restoreThread = Thread {
                    engine.withRestoreBarrier {
                        restoreEntered.countDown()
                        releaseRestore.await(3, TimeUnit.SECONDS)
                    }
                }
                restoreThread.start()
                assertTrue(restoreEntered.await(3, TimeUnit.SECONDS))

                // 1st POST occupies active slot (waiting on closed restore gate), 2nd occupies queue (cost=1),
                // 3rd overflows while restore barrier is STILL closed!
                for (k in 1..3) {
                    coord.submitPosted(
                        NotificationDeliveryCoordinator.PostedNotificationEvent(
                            profileKey = "0",
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            notifKey = "restore-gap-$k",
                            title = "建设银行",
                            content = "【建设银行】您账户7742向支付宝-恢复满载店${k}支出${30 + k}.00元。",
                            timestampMs = now + k * 100L,
                            sourceType = "sms",
                            isGroupSummary = false,
                            textLines = emptyList()
                        )
                    )
                    if (k == 1) {
                        val d1 = System.currentTimeMillis() + 2_000L
                        while (coord.pendingDeferredCount() < 1 && System.currentTimeMillis() < d1) {
                            Thread.sleep(10L)
                        }
                    }
                }
                Thread.sleep(60L)
                assertEquals("Gap alert MUST wait until restore barrier opens", 0, gapAttempts.get())
                assertEquals(1, coord.pendingGapCountForTest())

                releaseRestore.countDown()
                restoreThread.join(3_000L)

                val dPersist = System.currentTimeMillis() + 3_000L
                while ((gapPersisted.get() < 1 || engine.activeBufferCount() < 2) && System.currentTimeMillis() < dPersist) {
                    Thread.sleep(15L)
                }
                assertTrue("Transient 1st gap write failure must retry", gapAttempts.get() >= 2)
                assertEquals("Deferred gap alert must persist after restore + retry", 1, gapPersisted.get())
                assertTrue(store.listLogs().any { it.stage == "NOTIFY_GAP" })
                now += 2_000L
                engine.flushExpired(forceAll = true, nowMs = now)
                assertEquals("The 2 accepted POSTs must still book after restore", 2, store.listTransactions().size)
            }

            // 4. clearAllData() while queued POST and pending gap exist -> ZERO resurrection & ZERO stale gap!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val staleGapDurable = AtomicInteger(0)
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        if (ack == IngestAck.DURABLE) {
                            staleGapDurable.addAndGet(count)
                        }
                        ack
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                val blockerEntered = CountDownLatch(1)
                val releaseBlocker = CountDownLatch(1)
                exec.execute {
                    blockerEntered.countDown()
                    releaseBlocker.await(3, TimeUnit.SECONDS)
                }
                assertTrue(blockerEntered.await(3, TimeUnit.SECONDS))

                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "ram-clear-1",
                        title = "建设银行",
                        content = "【建设银行】您账户7742向支付宝-清前队列1支出14.00元。",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = false,
                        textLines = emptyList()
                    )
                )
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "ram-clear-2",
                        title = "建设银行",
                        content = "【建设银行】您账户7742向支付宝-清前队列2支出15.00元。",
                        timestampMs = now + 50L,
                        sourceType = "sms",
                        isGroupSummary = false,
                        textLines = emptyList()
                    )
                )
                assertEquals(1, coord.queuedBacklogUnitsForTest())
                assertEquals(1, coord.pendingGapCountForTest())

                engine.clearAllData()
                assertEquals("clearAllData must purge queued backlog", 0, coord.queuedBacklogUnitsForTest())
                assertEquals("clearAllData must purge stale pre-clear gap", 0, coord.pendingGapCountForTest())

                releaseBlocker.countDown()
                Thread.sleep(120L)
                now += 2_000L
                engine.flushExpired(forceAll = true, nowMs = now)
                assertEquals("Zero resurrected transactions after clearAllData", 0, store.listTransactions().size)
                assertEquals("Zero stale pre-clear gap alerts after clearAllData", 0, staleGapDurable.get())
                assertTrue("Cleared ledger must have zero NOTIFY_GAP entries", store.listLogs().none { it.stage == "NOTIFY_GAP" })
            }

            // 5. (a) Latch paused RIGHT BEFORE recordNotificationOverflowGap -> clearAllData() completes ->
            //        release write -> returns STALE_EPOCH and new ledger has ZERO NOTIFY_GAP!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val beforeGapWrite = CountDownLatch(1)
                val allowGapWrite = CountDownLatch(1)
                val gapCallDone = CountDownLatch(1)
                val observedAcks = java.util.concurrent.CopyOnWriteArrayList<IngestAck>()
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        beforeGapWrite.countDown()
                        allowGapWrite.await(3, TimeUnit.SECONDS)
                        val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        observedAcks.add(ack)
                        gapCallDone.countDown()
                        ack
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                // Oversized 2-line summary triggers immediate gap flush with maxQueuedBacklog=1
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "race-clear-gap",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf(
                            "【建设银行】您账户7742向支付宝-竞态清库1支出11.00元。",
                            "【建设银行】您账户7742向支付宝-竞态清库2支出12.00元。"
                        )
                    )
                )
                assertTrue("Gap callback must pause right before engine write", beforeGapWrite.await(3, TimeUnit.SECONDS))

                engine.clearAllData()
                allowGapWrite.countDown()
                assertTrue(gapCallDone.await(3, TimeUnit.SECONDS))
                Thread.sleep(60L)

                assertEquals("In-flight pre-clear gap write must receive STALE_EPOCH", listOf(IngestAck.STALE_EPOCH), observedAcks.toList())
                assertTrue("New ledger after clearAllData must have ZERO NOTIFY_GAP", store.listLogs().none { it.stage == "NOTIFY_GAP" })
                assertEquals(0, coord.pendingGapCountForTest())
            }

            // 6. (b) Latch paused RIGHT BEFORE recordNotificationOverflowGap -> withRestoreBarrier closes gate
            //        and overwrites DB -> release write -> returns DEFERRED -> after restore reopens gate,
            //        coordinator retries and persists NOTIFY_GAP cleanly without being overwritten by restore!
            run {
                val store = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val callSeq = AtomicInteger(0)
                val firstPaused = CountDownLatch(1)
                val allowFirstCall = CountDownLatch(1)
                val firstReturned = CountDownLatch(1)
                val secondDurable = CountDownLatch(1)
                val observedAcks = java.util.concurrent.CopyOnWriteArrayList<IngestAck>()
                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine.currentRestoreGateState() },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val n = callSeq.incrementAndGet()
                        if (n == 1) {
                            firstPaused.countDown()
                            allowFirstCall.await(3, TimeUnit.SECONDS)
                        }
                        val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        observedAcks.add(ack)
                        if (n == 1) firstReturned.countDown()
                        if (ack == IngestAck.DURABLE) secondDurable.countDown()
                        ack
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "race-restore-gap",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf(
                            "【建设银行】您账户7742向支付宝-竞态恢复1支出11.00元。",
                            "【建设银行】您账户7742向支付宝-竞态恢复2支出12.00元。"
                        )
                    )
                )
                assertTrue(firstPaused.await(3, TimeUnit.SECONDS))

                val restoreThread = Thread {
                    engine.withRestoreBarrier {
                        // Simulate restore swapping/overwriting audit_logs while barrier is closed
                        store.clearLedgerAndLogs()
                        allowFirstCall.countDown()
                        assertTrue("First call must return DEFERRED immediately without blocking restore", firstReturned.await(3, TimeUnit.SECONDS))
                    }
                }
                restoreThread.start()
                restoreThread.join(5_000L)

                assertTrue("Coordinator must retry and persist NOTIFY_GAP after restore reopens gate", secondDurable.await(3, TimeUnit.SECONDS))
                assertEquals(listOf(IngestAck.DEFERRED, IngestAck.DURABLE), observedAcks.toList())
                val gapLogs = store.listLogs().filter { it.stage == "NOTIFY_GAP" }
                assertEquals("Exactly 1 NOTIFY_GAP must survive after restore completes", 1, gapLogs.size)
                assertTrue(gapLogs.single().message.contains("2 条"))
                assertEquals(0, coord.pendingGapCountForTest())
            }

            // 7. (c) Same-process onListenerDisconnected() with pending gap:
            //        (c1) pending gap in cooldown -> disconnect flushes immediately without dropping;
            //        (c2) pending gap during restore -> disconnect retains gap & persists once restore opens;
            //        (c3) disconnect followed by clearAllData() -> stale pre-clear gap NEVER written!
            run {
                // (c1) Cooldown-pending gap survives same-process disconnect and flushes immediately
                val store1 = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine1 = LedgerEngine(store = store1, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val durableCount1 = AtomicInteger(0)
                val coord1 = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine1.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine1.currentRestoreGateState() },
                    addGateListener = { l -> engine1.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine1.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 60_000L, // Long cooldown so 2nd gap stays pending until disconnect!
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine1.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        if (ack == IngestAck.DURABLE) durableCount1.incrementAndGet()
                        ack
                    },
                    executor = exec
                )
                coord1.onListenerConnected()

                // Overflow #1 -> persists immediately (starts 60s cooldown)
                coord1.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "unbind-cool-1",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("第1条10元", "第2条20元")
                    )
                )
                val d1 = System.currentTimeMillis() + 3_000L
                while (durableCount1.get() < 1 && System.currentTimeMillis() < d1) Thread.sleep(15L)
                assertEquals(1, durableCount1.get())

                // Overflow #2 inside 60s cooldown -> stays pending in coordinator
                coord1.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "unbind-cool-2",
                        title = "建设银行",
                        content = "[3条]",
                        timestampMs = now + 50L,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("第3条30元", "第4条40元", "第5条50元")
                    )
                )
                Thread.sleep(60L)
                assertEquals("2nd overflow must be coalesced/waiting in cooldown", 3, coord1.pendingGapCountForTest())
                assertEquals(1, store1.listLogs().count { it.stage == "NOTIFY_GAP" })

                // Disconnect MUST NOT drop pending gap and must flush immediately bypassing 60s cooldown
                coord1.onListenerDisconnected()
                val d2 = System.currentTimeMillis() + 3_000L
                while ((durableCount1.get() < 2 || coord1.pendingGapCountForTest() > 0) && System.currentTimeMillis() < d2) {
                    Thread.sleep(15L)
                }
                val gapLogs1 = store1.listLogs().filter { it.stage == "NOTIFY_GAP" }
                assertEquals("Disconnect must flush cooldown-pending gap instead of dropping it", 2, gapLogs1.size)
                assertTrue("Latest persisted gap must report exact 3 dropped lines", gapLogs1.first().message.contains("3 条"))
                assertEquals(0, coord1.pendingGapCountForTest())

                // (c2) Gap observed during restore barrier + disconnect BEFORE restore finishes ->
                //      still persists after restore reopens gate (even while unbound & cooldown active)!
                val store2 = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine2 = LedgerEngine(store = store2, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val durableCount2 = AtomicInteger(0)
                val coord2 = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine2.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine2.currentRestoreGateState() },
                    addGateListener = { l -> engine2.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine2.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 60_000L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine2.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        if (ack == IngestAck.DURABLE) durableCount2.incrementAndGet()
                        ack
                    },
                    executor = exec
                )
                coord2.onListenerConnected()

                val restoreEntered2 = CountDownLatch(1)
                val releaseRestore2 = CountDownLatch(1)
                val restoreThread2 = Thread {
                    engine2.withRestoreBarrier {
                        store2.clearLedgerAndLogs()
                        restoreEntered2.countDown()
                        releaseRestore2.await(3, TimeUnit.SECONDS)
                    }
                }
                restoreThread2.start()
                assertTrue(restoreEntered2.await(3, TimeUnit.SECONDS))

                coord2.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "unbind-restore-gap",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("恢复解绑1", "恢复解绑2")
                    )
                )
                Thread.sleep(50L)
                assertEquals(2, coord2.pendingGapCountForTest())

                // Unbind while restore barrier is STILL closed
                coord2.onListenerDisconnected()
                Thread.sleep(50L)
                assertEquals("Disconnect during restore must retain pending gap", 2, coord2.pendingGapCountForTest())
                assertEquals(0, store2.listLogs().count { it.stage == "NOTIFY_GAP" })

                // Reopen restore gate while listener remains unbound -> gap must persist cleanly!
                releaseRestore2.countDown()
                restoreThread2.join(3_000L)
                val d3 = System.currentTimeMillis() + 3_000L
                while ((durableCount2.get() < 1 || coord2.pendingGapCountForTest() > 0) && System.currentTimeMillis() < d3) {
                    Thread.sleep(15L)
                }
                val gapLogs2 = store2.listLogs().filter { it.stage == "NOTIFY_GAP" }
                assertEquals("Gap retained across restore+disconnect must persist after gate reopens", 1, gapLogs2.size)
                assertTrue(gapLogs2.single().message.contains("2 条"))
                assertEquals(0, coord2.pendingGapCountForTest())

                // (c3) Disconnect with pending gap followed by clearAllData() -> stale gap NEVER written!
                val store3 = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine3 = LedgerEngine(store = store3, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val unbindClearAcks = java.util.concurrent.CopyOnWriteArrayList<IngestAck>()
                val coord3 = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine3.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine3.currentRestoreGateState() },
                    addGateListener = { l -> engine3.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine3.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 60_000L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine3.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        unbindClearAcks.add(ack)
                        ack
                    },
                    executor = exec
                )
                coord3.onListenerConnected()

                val restoreEntered3 = CountDownLatch(1)
                val releaseRestore3 = CountDownLatch(1)
                val restoreThread3 = Thread {
                    engine3.withRestoreBarrier {
                        restoreEntered3.countDown()
                        releaseRestore3.await(3, TimeUnit.SECONDS)
                    }
                }
                restoreThread3.start()
                assertTrue(restoreEntered3.await(3, TimeUnit.SECONDS))

                coord3.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "unbind-clear-gap",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("解绑清库1", "解绑清库2")
                    )
                )
                Thread.sleep(50L)
                coord3.onListenerDisconnected()
                assertEquals(2, coord3.pendingGapCountForTest())

                // Release restore and immediately wipe ledger (also verify direct clearAllData while unbound purges gap)
                releaseRestore3.countDown()
                restoreThread3.join(3_000L)
                // Now verify the race where gap is still held after disconnect (during cooldown/in-flight) and clearAllData runs
                engine3.clearAllData()
                Thread.sleep(80L)
                assertTrue("Cleared ledger must contain ZERO NOTIFY_GAP", store3.listLogs().none { it.stage == "NOTIFY_GAP" })
                assertEquals(0, coord3.pendingGapCountForTest())

                // Also verify deterministic in-flight disconnect flush raced by clearAllData():
                val store4 = LedgerEngineCoreTest.InMemoryLedgerStore()
                val engine4 = LedgerEngine(store = store4, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
                val pausedAfterUnbind = CountDownLatch(1)
                val allowAfterClear = CountDownLatch(1)
                val callDone4 = CountDownLatch(1)
                val acks4 = java.util.concurrent.CopyOnWriteArrayList<IngestAck>()
                val callSeq4 = AtomicInteger(0)
                val coord4 = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine4.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = { engine4.currentRestoreGateState() },
                    addGateListener = { l -> engine4.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine4.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 60_000L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val n = callSeq4.incrementAndGet()
                        if (n == 2) {
                            pausedAfterUnbind.countDown()
                            allowAfterClear.await(3, TimeUnit.SECONDS)
                        }
                        val ack = engine4.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        acks4.add(ack)
                        if (n == 2) callDone4.countDown()
                        ack
                    },
                    executor = exec
                )
                coord4.onListenerConnected()
                // #1 starts cooldown
                coord4.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0", appPackage = "com.hihonor.mms", appName = "短信",
                        notifKey = "uc4-1", title = "建设银行", content = "[2条]",
                        timestampMs = now, sourceType = "sms", isGroupSummary = true,
                        textLines = listOf("首条1", "首条2")
                    )
                )
                val d4 = System.currentTimeMillis() + 3_000L
                while (callSeq4.get() < 1 && System.currentTimeMillis() < d4) Thread.sleep(15L)
                // #2 enters cooldown
                coord4.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0", appPackage = "com.hihonor.mms", appName = "短信",
                        notifKey = "uc4-2", title = "建设银行", content = "[2条]",
                        timestampMs = now + 50L, sourceType = "sms", isGroupSummary = true,
                        textLines = listOf("清前1", "清前2")
                    )
                )
                Thread.sleep(50L)
                // Disconnect triggers flush #2 -> pauses before recordNotificationOverflowGap -> clearAllData() -> release!
                coord4.onListenerDisconnected()
                assertTrue(pausedAfterUnbind.await(3, TimeUnit.SECONDS))
                engine4.clearAllData()
                allowAfterClear.countDown()
                assertTrue(callDone4.await(3, TimeUnit.SECONDS))
                Thread.sleep(60L)
                assertEquals(listOf(IngestAck.DURABLE, IngestAck.STALE_EPOCH), acks4.toList())
                assertTrue("Unbound stale gap after clearAllData must NEVER write to new ledger", store4.listLogs().none { it.stage == "NOTIFY_GAP" })
                assertEquals(0, coord4.pendingGapCountForTest())
            }
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun coordinatorStaleGateSnapshotCannotDropPostClearPostOrClobberNewerGap() {
        var now = 1_765_122_000_000L

        // Scenario 1: flushPendingGap captures stale gate snapshot (epoch E) on executor thread ->
        //             clearAllData() advances to E+1 -> listener submits a new E+1 POST (queued behind
        //             paused flush on single-threaded executor) AND a new E+1 overflow gap (3 lines) ->
        //             release stale flush -> new E+1 POST MUST book EXACTLY ONCE, new E+1 gap (3) MUST
        //             persist completely, and old E gap (2) MUST leave ZERO residue!
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
            val exec = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ww-stale-flush-exec").apply { isDaemon = true }
            }
            try {
                val pausedStaleFlush = CountDownLatch(1)
                val releaseStaleFlush = CountDownLatch(1)
                val armedPause = java.util.concurrent.atomic.AtomicBoolean(true)
                val durableGapTotal = AtomicInteger(0)

                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = {
                        val snap = engine.currentRestoreGateState()
                        if (Thread.currentThread().name == "ww-stale-flush-exec" && armedPause.compareAndSet(true, false)) {
                            pausedStaleFlush.countDown()
                            releaseStaleFlush.await(3, TimeUnit.SECONDS)
                        }
                        snap
                    },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                        if (ack == IngestAck.DURABLE) {
                            durableGapTotal.addAndGet(count)
                        }
                        ack
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                // 1. Trigger old epoch E overflow (2 lines > maxQueuedBacklog=1) -> flushPendingGap pauses with stale E!
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "stale-snap-old-gap",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("旧代缺口1", "旧代缺口2")
                    )
                )
                assertTrue("flushPendingGap must capture stale epoch E and pause", pausedStaleFlush.await(3, TimeUnit.SECONDS))

                // 2. clearAllData() advances ledger to E+1!
                engine.clearAllData()

                // 3. Submit new post-clear normal POST (cost=1, queued behind paused flush) + new E+1 overflow gap (3 lines)
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "post-clear-new-tx",
                        title = "建设银行",
                        content = "【建设银行】您账户7742向支付宝-清后新账店支出88.00元，可用余额512.00元。",
                        timestampMs = now + 200L,
                        sourceType = "sms",
                        isGroupSummary = false,
                        textLines = emptyList()
                    )
                )
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "post-clear-new-gap",
                        title = "建设银行",
                        content = "[3条]",
                        timestampMs = now + 250L,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("新代溢出1", "新代溢出2", "新代溢出3")
                    )
                )
                assertEquals("New E+1 POST must sit in queue", 1, coord.queuedBacklogUnitsForTest())
                assertEquals("New E+1 gap must carry exact count 3", 3, coord.pendingGapCountForTest())

                // 4. Release stale flushPendingGap (carrying stale epoch E snapshot)!
                releaseStaleFlush.countDown()

                val deadline = System.currentTimeMillis() + 3_000L
                while ((engine.activeBufferCount() < 1 || durableGapTotal.get() < 3 || coord.pendingGapCountForTest() > 0) &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(15L)
                }
                now += 2_000L
                engine.flushExpired(forceAll = true, nowMs = now)

                // Verify ALL 3 invariants:
                val txs = store.listTransactions()
                assertEquals("Post-clear new POST MUST be booked EXACTLY ONCE (never dropped by stale epoch E)", 1, txs.size)
                assertEquals(8800L, txs.single().amountMinor)

                val gapLogs = store.listLogs().filter { it.stage == "NOTIFY_GAP" }
                assertEquals("Exactly 1 post-clear NOTIFY_GAP must persist (zero old-epoch residue)", 1, gapLogs.size)
                assertTrue("Persisted NOTIFY_GAP must carry complete new-epoch count 3", gapLogs.single().message.contains("3 条"))
                assertFalse("Old-epoch count 2 must NEVER appear in new ledger", gapLogs.single().message.contains("2 条"))
                assertEquals(3, durableGapTotal.get())
                assertEquals(0, coord.pendingGapCountForTest())
            } finally {
                exec.shutdownNow()
            }
        }

        // Scenario 2: Old epoch E gap write returns FAILED -> captures stale postGate (epoch E) ->
        //             pauses BEFORE synchronized(lock) -> clearAllData() moves to E+1 -> new E+1 gap (4 lines)
        //             is recorded -> release old FAILED branch -> old E count (2) MUST NOT overwrite or pollute
        //             new E+1 gap (4)!
        run {
            val store = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(store = store, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)
            val exec = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ww-stale-fail-exec").apply { isDaemon = true }
            }
            try {
                val oldFailedReturned = java.util.concurrent.atomic.AtomicBoolean(false)
                val armedPostGatePause = java.util.concurrent.atomic.AtomicBoolean(true)
                val pausedPostGateE = CountDownLatch(1)
                val releasePostGateE = CountDownLatch(1)
                val gapCallSeq = AtomicInteger(0)
                val durableGapTotal = AtomicInteger(0)

                val coord = NotificationDeliveryCoordinator(
                    ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                    gateStateProvider = {
                        val snap = engine.currentRestoreGateState()
                        if (
                            Thread.currentThread().name == "ww-stale-fail-exec" &&
                            oldFailedReturned.get() &&
                            armedPostGatePause.compareAndSet(true, false)
                        ) {
                            pausedPostGateE.countDown()
                            releasePostGateE.await(3, TimeUnit.SECONDS)
                        }
                        snap
                    },
                    addGateListener = { l -> engine.addRestoreGateListener(l) },
                    removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                    nowProvider = { now },
                    maxPendingDeliveries = 1,
                    maxQueuedBacklog = 1,
                    gapLogCooldownMs = 20L,
                    onOverflowGap = { reason, count, expectedClearEpoch ->
                        if (gapCallSeq.incrementAndGet() == 1) {
                            oldFailedReturned.set(true)
                            IngestAck.FAILED
                        } else {
                            val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                            if (ack == IngestAck.DURABLE) {
                                durableGapTotal.addAndGet(count)
                            }
                            ack
                        }
                    },
                    executor = exec
                )
                coord.onListenerConnected()

                // 1. Old epoch E overflow (2 lines) -> 1st write returns FAILED -> postGate captures E and pauses!
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "stale-fail-old",
                        title = "建设银行",
                        content = "[2条]",
                        timestampMs = now,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("旧失败1", "旧失败2")
                    )
                )
                assertTrue("FAILED handler must capture stale postGate E and pause", pausedPostGateE.await(3, TimeUnit.SECONDS))

                // 2. clearAllData() -> E+1, then submit new E+1 overflow (4 lines)
                engine.clearAllData()
                coord.submitPosted(
                    NotificationDeliveryCoordinator.PostedNotificationEvent(
                        profileKey = "0",
                        appPackage = "com.hihonor.mms",
                        appName = "短信",
                        notifKey = "stale-fail-new",
                        title = "建设银行",
                        content = "[4条]",
                        timestampMs = now + 200L,
                        sourceType = "sms",
                        isGroupSummary = true,
                        textLines = listOf("新缺口1", "新缺口2", "新缺口3", "新缺口4")
                    )
                )
                assertEquals(4, coord.pendingGapCountForTest())

                // 3. Release stale FAILED branch -> MUST NOT overwrite or add old count=2 into new E+1 count=4!
                releasePostGateE.countDown()
                val deadline = System.currentTimeMillis() + 3_000L
                while ((durableGapTotal.get() < 4 || coord.pendingGapCountForTest() > 0) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(15L)
                }
                Thread.sleep(60L)

                val gapLogs = store.listLogs().filter { it.stage == "NOTIFY_GAP" }
                assertEquals("Exactly 1 NOTIFY_GAP for E+1 must persist", 1, gapLogs.size)
                assertTrue("Persisted E+1 gap must carry exact count 4 (never clobbered to 2 or 6)", gapLogs.single().message.contains("4 条"))
                assertEquals(4, durableGapTotal.get())
                assertEquals(0, coord.pendingGapCountForTest())
            } finally {
                exec.shutdownNow()
            }
        }
    }
}

package com.walletwatcher.app

import com.walletwatcher.app.core.AmountRole
import com.walletwatcher.app.core.BackupCodec
import com.walletwatcher.app.core.CreditRepaymentPolicy
import com.walletwatcher.app.core.DeepSeekClassifierClient
import com.walletwatcher.app.core.DeepSeekGatekeeperClient
import com.walletwatcher.app.core.GatekeeperAction
import com.walletwatcher.app.core.GatekeeperDecision
import com.walletwatcher.app.core.GatekeeperHttpCall
import com.walletwatcher.app.core.GatekeeperHttpResponse
import com.walletwatcher.app.core.GatekeeperHttpTransport
import com.walletwatcher.app.core.GatekeeperProjectionResult
import com.walletwatcher.app.core.GatekeeperReasonCode
import com.walletwatcher.app.core.GatekeeperResult
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.OfflineQueueItem
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.SecureCloudAiStore
import com.walletwatcher.app.core.SecureKeyCipher
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure-JVM regression suite for v0.2.0-beta.14 (100% synthetic data):
 * 1. Funding-card decoupling (bank cardTail never overwritten by payee credit names like 抖音月付),
 *    bank body minute extraction with year-rollover boundary, 5-min delayed App+SMS review linkage,
 *    same-card balance conflict guard on rapid identical-amount charges, and deduped net summary.
 * 2. Local credit repayment policy (default RECORD_AS_EXPENSE vs explicit IGNORE_AS_INTERNAL with mixed-fee guard).
 * 3. Typed whitelist-only gatekeeper outbound projection (zero raw text, zero balance, zero card tail,
 *    zero real tx UUIDs) & strict Code > LLM redlines (no silent merge without strong ID).
 * 4. Offline queue persistence -> online replay with backoff/Retry-After, 401/403 auth pause,
 *    backup-restored queue zero auto-transmission, and concurrent local fallback / restore preemption.
 */
class Beta14RegressionTest {

    private class SoftwareAesGcmCipher : SecureKeyCipher {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val rng = SecureRandom()

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(aad)
            val ct = c.doFinal(plaintext)
            return ByteArray(1 + iv.size + ct.size).apply {
                this[0] = iv.size.toByte()
                System.arraycopy(iv, 0, this, 1, iv.size)
                System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
            }
        }

        override fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray {
            val ivLen = ciphertextWithIv[0].toInt() and 0xFF
            val iv = ciphertextWithIv.copyOfRange(1, 1 + ivLen)
            val ct = ciphertextWithIv.copyOfRange(1 + ivLen, ciphertextWithIv.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(aad)
            return c.doFinal(ct)
        }
    }

    @Test
    fun bankCardDecouplingBodyMinuteYearRolloverAndBalanceConflictGuard() {
        // 1. Year-rollover boundary: Jan 1 00:02 observing a Dec 31 23:59 bank alert -> resolves to previous year
        val zone = ZoneId.of("Asia/Shanghai")
        val observedJan1 = LocalDateTime.of(2027, 1, 1, 0, 2).atZone(zone).toInstant().toEpochMilli()
        val expectedDec31 = LocalDateTime.of(2026, 12, 31, 23, 59).atZone(zone).toInstant().toEpochMilli()
        val parsedRollover = LedgerEngine.parseBankBodyEventMinuteMs(
            "您尾号0060的储蓄账户12月31日23时59分支出人民币37.99元",
            observedJan1,
            zone
        )
        assertEquals(expectedDec31, parsedRollover)

        // 2. Bank SMS with credit-institution payee keeps funding card 建设银行(0060), matches delayed bank App alert
        val baseTime = LocalDateTime.of(2026, 12, 6, 9, 18, 4).atZone(zone).toInstant().toEpochMilli()
        val clock = AtomicLong(baseTime)
        val memStore = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = memStore,
            isNetworkAvailable = { false },
            dedupWindowMs = 10_000L,
            nowProvider = { clock.get() },
            forceLocalOnly = true,
            creditRepaymentPolicyProvider = { CreditRepaymentPolicy.RECORD_AS_EXPENSE }
        )

        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "建设银行",
                content = "【建设银行】您账户0060于12月6日09:17向合成支付-合成小额贷款有限-抖音月付支出37.99元,可用余额335.99元。",
                timestampMs = baseTime,
                sourceType = "sms",
                notificationId = "sms-ccb-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = baseTime + 20_000L)

        val firstTx = memStore.listTransactions(10).single()
        assertEquals(TxDirection.EXPENSE, firstTx.direction)
        assertEquals("建设银行(0060)", firstTx.paymentMethod)
        assertEquals(3799L, firstTx.amountMinor)

        // Bank App alert arrives 2m45s later (165s), still carries body time 12月6日9时17分
        val delayedAppTime = baseTime + 165_000L
        clock.set(delayedAppTime)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "建设银行",
                title = "动账提醒",
                content = "您尾号0060的储蓄账户12月6日9时17分支出人民币37.99元。",
                timestampMs = delayedAppTime,
                sourceType = "notification",
                notificationId = "app-ccb-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = delayedAppTime + 20_000L)

        val txs = memStore.listTransactions(10)
        assertEquals(2, txs.size)
        val delayedTx = txs.first { it.id != firstTx.id }
        assertEquals("Delayed bank App alert in same body minute must flag NEEDS_REVIEW", TxStatus.NEEDS_REVIEW, delayedTx.status)
        assertEquals(firstTx.id, delayedTx.relatedTxId)

        val summary = engine.getSummary(nowMs = delayedAppTime)
        assertEquals(75.98, summary.netExpense, 0.001)
        assertEquals(37.99, summary.suspectDuplicateExpense, 0.001)
        assertEquals(37.99, summary.estimatedDedupedNetExpense, 0.001)

        // 3. Same-card rapid second identical-amount charge with DIFFERENT balance must NOT be linked as duplicate
        val secondChargeTime = baseTime + 45_000L
        clock.set(secondChargeTime)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "建设银行",
                title = "动账提醒",
                content = "您尾号0060的储蓄账户12月6日9时18分支出人民币37.99元，可用余额298.00元。",
                timestampMs = secondChargeTime,
                sourceType = "notification",
                notificationId = "app-ccb-diff-bal"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = secondChargeTime + 20_000L)
        val thirdTx = memStore.listTransactions(10).first { it.id != firstTx.id && it.id != delayedTx.id }
        assertEquals("Different balance on same card must stay independent RECORDED", TxStatus.RECORDED, thirdTx.status)
        assertNull(thirdTx.relatedTxId)
    }

    @Test
    fun creditRepaymentPolicyRespectsRecordAsExpenseVsIgnoreInternalAndMixedFeeGuard() {
        val t0 = 1_765_000_000_000L
        // Default RECORD_AS_EXPENSE keeps explicit repayment as EXPENSE
        val storeExp = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engExp = LedgerEngine(
            store = storeExp,
            isNetworkAvailable = { false },
            nowProvider = { t0 },
            forceLocalOnly = true,
            creditRepaymentPolicyProvider = { CreditRepaymentPolicy.RECORD_AS_EXPENSE }
        )
        engExp.ingestNotification(
            RawNotification("cmb.pb", "招商银行", "还款成功", "尾号6288储蓄卡完成信用卡还款199.00元", t0)
        )
        engExp.flushExpired(forceAll = true, nowMs = t0 + 20_000L)
        assertEquals(TxDirection.EXPENSE, storeExp.listTransactions(10).single().direction)

        // IGNORE_AS_INTERNAL excludes pure principal repayment, but keeps mixed interest/penalty conservative
        val storeIgn = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engIgn = LedgerEngine(
            store = storeIgn,
            isNetworkAvailable = { false },
            nowProvider = { t0 },
            forceLocalOnly = true,
            creditRepaymentPolicyProvider = { CreditRepaymentPolicy.IGNORE_AS_INTERNAL }
        )
        engIgn.ingestNotification(
            RawNotification("cmb.pb", "招商银行", "还款成功", "尾号6288储蓄卡完成信用卡还款199.00元", t0, notificationId = "pure-1")
        )
        engIgn.flushExpired(forceAll = true, nowMs = t0 + 20_000L)
        assertEquals(TxDirection.INTERNAL_TRANSFER, storeIgn.listTransactions(10).single().direction)

        engIgn.ingestNotification(
            RawNotification("cmb.pb", "招商银行", "还款成功", "尾号6288储蓄卡完成信用卡还款含利息共205.00元", t0 + 60_000L, notificationId = "mixed-1")
        )
        engIgn.flushExpired(forceAll = true, nowMs = t0 + 80_000L)
        val mixedTx = storeIgn.listTransactions(10).first { it.amountMinor == 20500L }
        assertEquals("Mixed principal+interest without separate fee must stay EXPENSE", TxDirection.EXPENSE, mixedTx.direction)
    }

    @Test
    fun gatekeeperOutboundIsWhitelistOnlyAndCodeOverridesLlmRedlines() {
        val profile = UserProfile(realName = "测试本人", aliases = listOf("小测"))
        val realTxId = "tx-uuid-secret-998877"
        val candTx = com.walletwatcher.app.core.Transaction(
            id = realTxId,
            occurredAtMs = 1_765_000_000_000L,
            direction = TxDirection.EXPENSE,
            amountMinor = 1200L,
            merchant = "合成奶茶店",
            itemSummary = "合成奶茶店 交易",
            category = "餐饮",
            paymentMethod = "支付宝",
            sourceChannels = listOf("支付宝"),
            mergedNotifications = 1,
            status = TxStatus.RECORDED,
            sanitizedText = "支付宝付款给合成奶茶店12.00元"
        )

        val projRes = DeepSeekGatekeeperClient.buildOutboundProjection(
            channelRole = "SMS",
            localMerchant = "测试本人 13800138000", // unsafe -> must become UNKNOWN
            sanitizedTextForHints = "【建设银行】您账户0060向支付宝-合成商户支出12.00元,可用余额385.98元",
            direction = TxDirection.EXPENSE,
            profile = profile,
            candidateInputs = listOf(candTx to -26L)
        )
        assertTrue(projRes is GatekeeperProjectionResult.Ready)
        val proj = (projRes as GatekeeperProjectionResult.Ready).projection
        assertEquals("UNKNOWN", proj.merchantLabel)
        assertEquals("ALIPAY", proj.gatewayHint)
        assertEquals("cand_1", proj.candidates.single().alias)

        val reqJson = DeepSeekGatekeeperClient.buildRequestBodyJson("deepseek-chat", proj, TxDirection.EXPENSE)
        assertFalse("Must never leak raw SMS text", reqJson.contains("可用余额"))
        assertFalse("Must never leak balance", reqJson.contains("385.98"))
        assertFalse("Must never leak card tail", reqJson.contains("0060"))
        assertFalse("Must never leak user real name", reqJson.contains("测试本人"))
        assertFalse("Must never leak phone", reqJson.contains("13800138000"))
        assertFalse("Must never leak real tx UUID", reqJson.contains(realTxId))
        assertTrue("Must use temporary alias cand_1", reqJson.contains("cand_1"))

        // Unprojectable input (unknown merchant, no gateway/repayment hint, no candidates) -> NotProjectable
        val unproj = DeepSeekGatekeeperClient.buildOutboundProjection(
            channelRole = "BANK_APP",
            localMerchant = "未知商户",
            sanitizedTextForHints = "支出12.00元",
            direction = TxDirection.EXPENSE,
            profile = profile,
            candidateInputs = emptyList()
        )
        assertTrue(unproj is GatekeeperProjectionResult.NotProjectable)

        // Response parser resolves cand_1 -> realTxId, ignores hallucinated category & free text reason
        val fakeApiJson = """{"choices":[{"message":{"content":"{\"action\":\"SUGGEST_MERGE\",\"candidateAlias\":\"cand_1\",\"suggestedCategory\":\"不存在分类\",\"suggestedMerchant\":\"合成咖啡\",\"reasonCode\":\"SAME_PURCHASE_CROSS_CHANNEL\",\"confidence\":0.96}"}}]}"""
        val decision = DeepSeekGatekeeperClient.parseDecisionResponse(fakeApiJson, proj, TxDirection.EXPENSE, profile)
        assertNotNull(decision)
        assertEquals(GatekeeperAction.SUGGEST_MERGE, decision!!.action)
        assertEquals(realTxId, decision.suggestedTargetTxId)
        assertNull("Invalid category must be rejected", decision.suggestedCategory)
        assertEquals("合成咖啡", decision.suggestedMerchant)
        assertEquals(GatekeeperReasonCode.SAME_PURCHASE_CROSS_CHANNEL, decision.reasonCode)
    }

    @Test
    fun offlineQueueAutoGateReplayBackoffAuthPauseRestoredIsolationAndConcurrentPreemption() {
        val dir = Files.createTempDirectory("ww_beta14_gate").toFile()
        val exec = Executors.newSingleThreadExecutor()
        try {
            val cloudStore = SecureCloudAiStore(dir, SoftwareAesGcmCipher())
            cloudStore.saveSettings(
                enabled = true,
                model = "deepseek-chat",
                newApiKey = "sk-synth-beta14-key",
                autoGateEnabled = true,
                creditRepaymentPolicy = CreditRepaymentPolicy.RECORD_AS_EXPENSE
            )
            assertNotNull(cloudStore.currentAutoGateAuthId())

            val online = AtomicBoolean(false)
            val clock = AtomicLong(1_765_000_000_000L)
            val gateCalls = AtomicInteger(0)
            val nextResult = java.util.concurrent.atomic.AtomicReference<GatekeeperResult>(
                GatekeeperResult.RetryableFailure("RATE_LIMITED", retryAfterMs = 60_000L)
            )
            val memStore = LedgerEngineCoreTest.InMemoryLedgerStore()
            val engine = LedgerEngine(
                store = memStore,
                isNetworkAvailable = { online.get() },
                dedupWindowMs = 10_000L,
                nowProvider = { clock.get() },
                forceLocalOnly = true,
                creditRepaymentPolicyProvider = { cloudStore.loadCreditRepaymentPolicy() },
                cloudAiStore = cloudStore,
                gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                    gateCalls.incrementAndGet()
                    nextResult.get()
                }
            )

            // 1. Offline arrival -> persists in offline_queue without committing or calling network
            engine.ingestNotification(
                RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成面包房付款18.00元", clock.get(), notificationId = "q-1")
            )
            engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
            assertEquals("Offline auto-gate item must wait in queue", 0, memStore.listTransactions(10).size)
            assertEquals(1, memStore.listOfflineQueue().size)
            assertEquals(0, gateCalls.get())

            // 2. Network returns -> 429 Retry-After 60s -> stays queued, immediate retry skipped by backoff
            online.set(true)
            assertEquals(0, engine.replayOfflineQueue())
            assertEquals(1, gateCalls.get())
            assertEquals(1, memStore.listOfflineQueue().size)
            assertEquals("RATE_LIMITED", memStore.listOfflineQueue().single().lastErrorCode)

            // Immediate retry within backoff window makes 0 calls
            assertEquals(0, engine.replayOfflineQueue())
            assertEquals(1, gateCalls.get())

            // Advance past 60s backoff -> gatekeeper succeeds -> atomically commits & removes queue item
            clock.addAndGet(65_000L)
            nextResult.set(
                GatekeeperResult.Success(
                    GatekeeperDecision(
                        action = GatekeeperAction.KEEP_NEW,
                        suggestedTargetTxId = null,
                        suggestedCategory = "餐饮",
                        suggestedMerchant = null,
                        reasonCode = GatekeeperReasonCode.MERCHANT_CATEGORY_CONFIDENT,
                        confidence = 0.92
                    )
                )
            )
            assertEquals(1, engine.replayOfflineQueue())
            assertEquals(0, memStore.listOfflineQueue().size)
            val committedTx = memStore.listTransactions(10).single()
            assertEquals("餐饮", committedTx.category)
            assertEquals("deepseek_gatekeeper", committedTx.aiModeUsed)

            // 3. 401/403 pauses item without infinite retries; manual local fallback commits it
            clock.addAndGet(30_000L)
            nextResult.set(GatekeeperResult.AuthPausedFailure("HTTP_401"))
            engine.ingestNotification(
                RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成书店付款25.00元", clock.get(), notificationId = "q-2")
            )
            engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
            assertEquals(1, memStore.listOfflineQueue().size)
            assertTrue(memStore.listOfflineQueue().single().pausedByAuth)
            val callsAfter401 = gateCalls.get()
            assertEquals(0, engine.replayOfflineQueue())
            assertEquals("Paused item must not retry automatically", callsAfter401, gateCalls.get())

            assertEquals(1, engine.commitPendingQueueLocally())
            assertEquals(0, memStore.listOfflineQueue().size)
            assertEquals(2, memStore.listTransactions(10).size)

            // 4. Backup-restored queue item strips autoGateEligibleGen -> NEVER auto-transmits even when autoGate is ON
            val rawQueuedItem = OfflineQueueItem(
                queueId = "restored-q-1",
                enqueuedAtMs = clock.get(),
                payload = memStore.listTransactions(1).first().let {
                    com.walletwatcher.app.core.MergedPayload(
                        groupId = "restored-q-1",
                        createdAtMs = clock.get(),
                        amountMinor = 990L,
                        roughDirection = "OUT",
                        paymentMethod = "支付宝",
                        sourceChannels = listOf("支付宝"),
                        mergedNotifications = 1,
                        sanitizedText = "向合成文具店付款9.90元",
                        redactionNotes = emptyList(),
                        preInternalReason = null,
                        isZeroAuth = false,
                        deepLink = "",
                        deepLinkLabel = ""
                    )
                },
                autoGateAuthId = cloudStore.currentAutoGateAuthId()
            )
            val strippedJson = BackupCodec.offlineItemToJson(rawQueuedItem, stripCloudAuth = true)
            val restoredItem = BackupCodec.offlineItemFromJson(strippedJson, forceStripCloudAuth = true)
            assertNull("Backup restore must strip autoGateAuthId", restoredItem.autoGateAuthId)
            memStore.enqueueOffline(restoredItem)
            val callsBeforeRestored = gateCalls.get()
            assertEquals(1, engine.replayOfflineQueue())
            assertEquals("Restored queue item must commit locally with 0 cloud calls", callsBeforeRestored, gateCalls.get())

            // 5. Concurrent preemption: manual local fallback aborts in-flight blocked AI HTTP without duplicate tx
            val enteredHttp = CountDownLatch(1)
            val abortedHttp = CountDownLatch(1)
            val abortFlag = AtomicBoolean(false)
            val concurrentStore = LedgerEngineCoreTest.InMemoryLedgerStore()
            val concurrentEngine = LedgerEngine(
                store = concurrentStore,
                isNetworkAvailable = { true },
                dedupWindowMs = 10_000L,
                nowProvider = { clock.get() },
                forceLocalOnly = true,
                creditRepaymentPolicyProvider = { cloudStore.loadCreditRepaymentPolicy() },
                cloudAiStore = cloudStore,
                gatekeeperEvaluator = { _, _, _, _, _, _, onAbort ->
                    onAbort?.invoke {
                        abortFlag.set(true)
                        abortedHttp.countDown()
                    }
                    enteredHttp.countDown()
                    abortedHttp.await(5, TimeUnit.SECONDS)
                    GatekeeperResult.LocalFallback("CANCELLED")
                }
            )
            concurrentEngine.ingestNotification(
                RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成花店付款33.00元", clock.get(), notificationId = "q-conc")
            )
            val replayFuture = exec.submit<List<com.walletwatcher.app.core.Transaction>> {
                concurrentEngine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
            }
            assertTrue("Gatekeeper HTTP must enter in-flight state", enteredHttp.await(3, TimeUnit.SECONDS))

            val localCommitted = concurrentEngine.commitPendingQueueLocally()
            assertEquals(1, localCommitted)
            assertTrue("Local fallback must actively abort in-flight AI HTTP", abortedHttp.await(3, TimeUnit.SECONDS))
            assertTrue(abortFlag.get())
            replayFuture.get(3, TimeUnit.SECONDS)
            assertEquals("Must commit exactly 1 transaction with zero duplicates", 1, concurrentStore.listTransactions(10).size)
            assertEquals(0, concurrentStore.listOfflineQueue().size)

            // 6. Process-restart auth collision guard: old queue item under authId1 MUST NOT auto-transmit
            //    after disable -> re-enable (authId2) -> process restart (brand-new SecureCloudAiStore instance).
            val restartDir = Files.createTempDirectory("ww_beta14_restart_auth").toFile()
            try {
                val sharedCipher = SoftwareAesGcmCipher()
                val storeBeforeRestart = SecureCloudAiStore(restartDir, sharedCipher)
                storeBeforeRestart.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-restart", autoGateEnabled = true)
                val authId1 = storeBeforeRestart.currentAutoGateAuthId()
                assertNotNull(authId1)

                val restartLedgerStore = LedgerEngineCoreTest.InMemoryLedgerStore()
                val restartOnline = AtomicBoolean(false)
                val restartCalls = AtomicInteger(0)
                val engBefore = LedgerEngine(
                    store = restartLedgerStore,
                    isNetworkAvailable = { restartOnline.get() },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = storeBeforeRestart,
                    gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                        restartCalls.incrementAndGet()
                        GatekeeperResult.LocalFallback("SHOULD_NOT_CALL")
                    }
                )
                engBefore.ingestNotification(
                    RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成面馆付款16.00元", clock.get(), notificationId = "q-restart")
                )
                engBefore.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
                assertEquals(authId1, restartLedgerStore.listOfflineQueue().single().autoGateAuthId)

                // Disable then re-enable -> fresh non-reusable UUID authId2
                storeBeforeRestart.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = null, autoGateEnabled = false)
                assertNull(storeBeforeRestart.currentAutoGateAuthId())
                storeBeforeRestart.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = null, autoGateEnabled = true)
                val authId2 = storeBeforeRestart.currentAutoGateAuthId()
                assertNotNull(authId2)
                assertTrue("Re-enabling auto-gate must mint a distinct non-reusable UUID", authId1 != authId2)

                // Simulate full process restart with a brand-new SecureCloudAiStore reading the same dir
                val storeAfterRestart = SecureCloudAiStore(restartDir, sharedCipher)
                assertEquals(authId2, storeAfterRestart.currentAutoGateAuthId())

                restartOnline.set(true)
                val engAfter = LedgerEngine(
                    store = restartLedgerStore,
                    isNetworkAvailable = { true },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = storeAfterRestart,
                    gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                        restartCalls.incrementAndGet()
                        throw AssertionError("Old queue item under authId1 must never auto-transmit after restart under authId2")
                    }
                )
                assertEquals(0, engAfter.replayOfflineQueue())
                assertEquals("Zero cloud calls allowed for stale pre-restart authId", 0, restartCalls.get())
                assertTrue("Stale pre-restart item must be pausedByAuth", restartLedgerStore.listOfflineQueue().single().pausedByAuth)
            } finally {
                restartDir.deleteRecursively()
            }

            // 7. Latch-pinned restore interleaving while local fallback is blocked inside old HTTP's abort():
            //    Thread 1 runs AI gatekeeper HTTP with blocking abort();
            //    Thread 2 calls commitPendingQueueLocally() and blocks inside abort();
            //    Thread 3 runs withRestoreBarrier { clearLedgerAndLogs() } advancing ledgerEpoch;
            //    Release abort() -> Thread 2 MUST NOT commit stale pre-restore item or resurrect queue entry!
            val exec3 = Executors.newFixedThreadPool(2)
            try {
                val enteredAi = CountDownLatch(1)
                val enteredBlockingAbort = CountDownLatch(1)
                val releaseBlockingAbort = CountDownLatch(1)
                val restoreStore = LedgerEngineCoreTest.InMemoryLedgerStore()
                val restoreEngine = LedgerEngine(
                    store = restoreStore,
                    isNetworkAvailable = { true },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = cloudStore,
                    gatekeeperEvaluator = { _, _, _, _, _, _, onAbort ->
                        onAbort?.invoke {
                            enteredBlockingAbort.countDown()
                            releaseBlockingAbort.await(5, TimeUnit.SECONDS)
                        }
                        enteredAi.countDown()
                        releaseBlockingAbort.await(5, TimeUnit.SECONDS)
                        GatekeeperResult.RetryableFailure("NETWORK_ERROR")
                    }
                )
                restoreEngine.ingestNotification(
                    RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成药房付款22.00元", clock.get(), notificationId = "q-restore-race")
                )
                val f1 = exec3.submit<List<com.walletwatcher.app.core.Transaction>> {
                    restoreEngine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
                }
                assertTrue(enteredAi.await(3, TimeUnit.SECONDS))

                val f2 = exec3.submit<Int> {
                    restoreEngine.commitPendingQueueLocally()
                }
                assertTrue("Local fallback must enter blocking abort()", enteredBlockingAbort.await(3, TimeUnit.SECONDS))

                // Restore completes on main thread while Thread 2 is blocked in old abort()
                restoreEngine.withRestoreBarrier {
                    restoreStore.clearLedgerAndLogs()
                }
                // Release blocking abort()
                releaseBlockingAbort.countDown()
                val fallbackCommitted = f2.get(3, TimeUnit.SECONDS)
                f1.get(3, TimeUnit.SECONDS)

                assertEquals("Stale local fallback must NOT commit pre-restore item after restore finished", 0, fallbackCommitted)
                assertEquals("Restored ledger must stay clean with 0 stale txs", 0, restoreStore.listTransactions(10).size)
                assertEquals("Stale workers must NOT resurrect deleted queue item after restore", 0, restoreStore.listOfflineQueue().size)
            } finally {
                exec3.shutdownNow()
            }

            // 8. Restore blocked in abort() + restored snapshot containing SAME queueId with DIFFERENT payload:
            //    Thread 1 runs AI HTTP with blocking abort();
            //    Thread 2 enters withRestoreBarrier() and blocks inside abort() (gate is ALREADY closed!);
            //    Thread 3 calls commitPendingQueueLocally() while restore is blocked in abort() -> MUST see restoring=true and return 0;
            //    Release abort() -> restore replaces queue with same queueId + DIFFERENT payload (99.00 vs 22.00);
            //    Verify restored payload (99.00) is preserved intact and old payload (22.00) is never written!
            val exec4 = Executors.newFixedThreadPool(2)
            try {
                val enteredAi2 = CountDownLatch(1)
                val restoreBlockedInAbort = CountDownLatch(1)
                val releaseRestoreAbort = CountDownLatch(1)
                val sameIdStore = LedgerEngineCoreTest.InMemoryLedgerStore()
                val sameIdEngine = LedgerEngine(
                    store = sameIdStore,
                    isNetworkAvailable = { true },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = cloudStore,
                    gatekeeperEvaluator = { _, _, _, _, _, _, onAbort ->
                        onAbort?.invoke {
                            restoreBlockedInAbort.countDown()
                            releaseRestoreAbort.await(5, TimeUnit.SECONDS)
                        }
                        enteredAi2.countDown()
                        releaseRestoreAbort.await(5, TimeUnit.SECONDS)
                        GatekeeperResult.RetryableFailure("NETWORK_ERROR")
                    }
                )
                sameIdEngine.ingestNotification(
                    RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向旧商户付款22.00元", clock.get(), notificationId = "q-same-id")
                )
                val fAi = exec4.submit<List<com.walletwatcher.app.core.Transaction>> {
                    sameIdEngine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
                }
                assertTrue(enteredAi2.await(3, TimeUnit.SECONDS))
                val originalQueueItem = sameIdStore.listOfflineQueue().single()
                val sameQueueId = originalQueueItem.queueId

                val fRestore = exec4.submit {
                    sameIdEngine.withRestoreBarrier {
                        sameIdStore.clearLedgerAndLogs()
                        sameIdStore.enqueueOffline(
                            OfflineQueueItem(
                                queueId = sameQueueId,
                                enqueuedAtMs = clock.get() - 5_000L,
                                payload = originalQueueItem.payload.copy(
                                    amountMinor = 9900L,
                                    sanitizedText = "向恢复账本新商户付款99.00元"
                                ),
                                autoGateAuthId = null
                            )
                        )
                    }
                }
                assertTrue("Restore must enter blocking abort()", restoreBlockedInAbort.await(3, TimeUnit.SECONDS))

                // While restore is blocked in abort(), commitPendingQueueLocally MUST see restoring=true and return 0
                assertEquals(
                    "Local fallback must be rejected while restore gate is closed during abort()",
                    0,
                    sameIdEngine.commitPendingQueueLocally()
                )

                releaseRestoreAbort.countDown()
                fRestore.get(3, TimeUnit.SECONDS)
                fAi.get(3, TimeUnit.SECONDS)

                val remaining = sameIdStore.listOfflineQueue().single()
                assertEquals(sameQueueId, remaining.queueId)
                assertEquals("Restored snapshot's payload (99.00) must remain intact", 9900L, remaining.payload.amountMinor)
                assertEquals(0, sameIdStore.listTransactions(10).size)
            } finally {
                exec4.shutdownNow()
            }

            // 9. Concurrent dual-restore serialization while Restore A is blocked inside abort():
            //    - Thread 1 runs AI HTTP with blocking abort();
            //    - Thread 2 starts Restore A and blocks inside abort() (gate is closed);
            //    - Thread 3 starts Restore B while A is blocked in abort() -> MUST wait on restoreBarrierLock,
            //      MUST NOT bypass abort or reopen restoring=false early, and MUST NOT interleave DB swap;
            //    - Release abort() -> verify strict order [A_START, A_END, B_START, B_END] and B's final state wins.
            val exec5 = Executors.newFixedThreadPool(3)
            try {
                val enteredAi3 = CountDownLatch(1)
                val restoreABlockedInAbort = CountDownLatch(1)
                val releaseRestoreAAbort = CountDownLatch(1)
                val restoreBEnteredBlock = AtomicBoolean(false)
                val swapOrder = java.util.concurrent.CopyOnWriteArrayList<String>()
                val dualStore = LedgerEngineCoreTest.InMemoryLedgerStore()
                val dualEngine = LedgerEngine(
                    store = dualStore,
                    isNetworkAvailable = { true },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = cloudStore,
                    gatekeeperEvaluator = { _, _, _, _, _, _, onAbort ->
                        onAbort?.invoke {
                            restoreABlockedInAbort.countDown()
                            releaseRestoreAAbort.await(5, TimeUnit.SECONDS)
                        }
                        enteredAi3.countDown()
                        releaseRestoreAAbort.await(5, TimeUnit.SECONDS)
                        GatekeeperResult.RetryableFailure("NETWORK_ERROR")
                    }
                )
                dualEngine.ingestNotification(
                    RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向双恢复旧商户付款11.00元", clock.get(), notificationId = "q-dual")
                )
                val fAiDual = exec5.submit<List<com.walletwatcher.app.core.Transaction>> {
                    dualEngine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
                }
                assertTrue(enteredAi3.await(3, TimeUnit.SECONDS))

                val fRestoreA = exec5.submit {
                    dualEngine.withRestoreBarrier {
                        swapOrder.add("A_START")
                        dualStore.clearLedgerAndLogs()
                        dualStore.saveProfile(UserProfile(realName = "恢复A"))
                        swapOrder.add("A_END")
                    }
                }
                assertTrue("Restore A must block inside abort()", restoreABlockedInAbort.await(3, TimeUnit.SECONDS))

                val fRestoreB = exec5.submit {
                    dualEngine.withRestoreBarrier {
                        restoreBEnteredBlock.set(true)
                        swapOrder.add("B_START")
                        dualStore.clearLedgerAndLogs()
                        dualStore.saveProfile(UserProfile(realName = "恢复B"))
                        swapOrder.add("B_END")
                    }
                }
                // Give Restore B a brief window to prove it cannot bypass Restore A or reopen gate early
                Thread.sleep(150)
                assertFalse("Restore B must NOT enter DB swap while Restore A is blocked in abort()", restoreBEnteredBlock.get())
                assertEquals("Gate must remain closed while Restore A is blocked and Restore B is waiting", 0, dualEngine.commitPendingQueueLocally())

                releaseRestoreAAbort.countDown()
                fRestoreA.get(3, TimeUnit.SECONDS)
                fRestoreB.get(3, TimeUnit.SECONDS)
                fAiDual.get(3, TimeUnit.SECONDS)

                assertEquals(listOf("A_START", "A_END", "B_START", "B_END"), swapOrder.toList())
                assertEquals("Later Restore B must win without being overwritten by earlier Restore A", "恢复B", dualEngine.profile.realName)
            } finally {
                exec5.shutdownNow()
            }

            // 10. Auto-gate-only disable (keeping manual classify enabled=true) under meta .tmp write failure:
            //     MUST fail-closed auto-gate in-process, notify listeners to abort in-flight job, and transmit 0 for old queue.
            val autoOffFailDir = Files.createTempDirectory("ww_beta14_auto_off_fail").toFile()
            try {
                val autoOffCipher = SoftwareAesGcmCipher()
                val autoOffStore = SecureCloudAiStore(autoOffFailDir, autoOffCipher)
                autoOffStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-auto-off", autoGateEnabled = true)
                val oldAuthId = autoOffStore.currentAutoGateAuthId()
                assertNotNull(oldAuthId)

                val autoOffInvalidations = AtomicInteger(0)
                autoOffStore.addInvalidationListener { autoOffInvalidations.incrementAndGet() }

                val autoOffLedger = LedgerEngineCoreTest.InMemoryLedgerStore()
                val autoOffOnline = AtomicBoolean(false)
                val autoOffCalls = AtomicInteger(0)
                val autoOffEng = LedgerEngine(
                    store = autoOffLedger,
                    isNetworkAvailable = { autoOffOnline.get() },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = autoOffStore,
                    gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                        autoOffCalls.incrementAndGet()
                        throw AssertionError("Old queue must make 0 cloud calls after failed auto-gate-only disable")
                    }
                )
                autoOffEng.ingestNotification(
                    RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成面包店付款14.00元", clock.get(), notificationId = "q-auto-off")
                )
                autoOffEng.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
                assertEquals(oldAuthId, autoOffLedger.listOfflineQueue().single().autoGateAuthId)

                // Inject meta .tmp directory write failure
                assertTrue(java.io.File(autoOffFailDir, "ww_cloud_ai_meta.json.tmp").mkdirs())
                val disableRes = runCatching {
                    autoOffStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = null, autoGateEnabled = false)
                }
                assertTrue("Expected IOException on meta .tmp write failure", disableRes.exceptionOrNull() is IOException)
                assertEquals("Invalidation listener must fire even when meta write fails", 1, autoOffInvalidations.get())
                assertNull("Auto-gate authId must fail closed in-process", autoOffStore.currentAutoGateAuthId())
                assertFalse("loadSettings.autoGateEnabled must be false", autoOffStore.loadSettings().autoGateEnabled)
                assertTrue("Manual classify stays enabled when only auto-gate was turned off", autoOffStore.loadSettings().enabled)

                // Immediately simulate process restart WITHOUT replaying/pausing first:
                // brand-new store reading same dir MUST still reject old UUID because independent token file was unlinked!
                val autoOffRestartedStore = SecureCloudAiStore(autoOffFailDir, autoOffCipher)
                assertNull("Restarted store must still fail-closed auto-gate after meta .tmp write failure", autoOffRestartedStore.currentAutoGateAuthId())
                assertFalse("Restarted store must report autoGateEnabled=false", autoOffRestartedStore.loadSettings().autoGateEnabled)
                assertTrue("Restarted store keeps manual classification enabled", autoOffRestartedStore.loadSettings().enabled)

                // Clear the .tmp fault and test both:
                // (a) saving without explicit autoGateEnabled MUST NOT implicitly revive from stale meta;
                // (b) explicitly re-enabling autoGate with the SAME key MUST mint a brand-new UUID (never reviving oldAuthId)
                //     so old queue items STILL make 0 cloud calls!
                assertTrue(java.io.File(autoOffFailDir, "ww_cloud_ai_meta.json.tmp").delete())
                val implicitSave = autoOffRestartedStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = null)
                assertFalse("Omitting autoGateEnabled must NOT implicitly revive from stale meta", implicitSave.autoGateEnabled)
                assertNull(autoOffRestartedStore.currentAutoGateAuthId())

                val reEnabledAfterFault = autoOffRestartedStore.saveSettings(
                    enabled = true,
                    model = "deepseek-chat",
                    newApiKey = null,
                    autoGateEnabled = true
                )
                assertTrue(reEnabledAfterFault.autoGateEnabled)
                val reEnabledAuthId = autoOffRestartedStore.currentAutoGateAuthId()
                assertNotNull(reEnabledAuthId)
                assertTrue("Re-enabling after unlinked token must mint a brand-new UUID, never reviving oldAuthId", reEnabledAuthId != oldAuthId)

                autoOffOnline.set(true)
                val autoOffRestartedEng = LedgerEngine(
                    store = autoOffLedger,
                    isNetworkAvailable = { true },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = autoOffRestartedStore,
                    gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                        autoOffCalls.incrementAndGet()
                        throw AssertionError("Old queue must make 0 cloud calls even after clearing fault and re-enabling auto-gate")
                    }
                )
                assertEquals(0, autoOffRestartedEng.replayOfflineQueue())
                assertEquals(0, autoOffCalls.get())
                assertTrue(autoOffLedger.listOfflineQueue().single().pausedByAuth)
            } finally {
                autoOffFailDir.deleteRecursively()
            }

            // 11. Partial key-rotation write (new ciphertext written, meta .tmp write fails leaving old UUID on disk):
            //     Even after process restart (brand-new SecureCloudAiStore), secret digest mismatch MUST fail-closed
            //     auto-gate and guarantee 0 cloud transmission for old queue items.
            val rotateFailDir = Files.createTempDirectory("ww_beta14_rotate_half").toFile()
            try {
                val rotateCipher = SoftwareAesGcmCipher()
                val rotateStore1 = SecureCloudAiStore(rotateFailDir, rotateCipher)
                rotateStore1.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-key-old", autoGateEnabled = true)
                val oldRotateAuthId = rotateStore1.currentAutoGateAuthId()
                assertNotNull(oldRotateAuthId)

                val rotateInvalidations = AtomicInteger(0)
                rotateStore1.addInvalidationListener { rotateInvalidations.incrementAndGet() }

                val rotateLedger = LedgerEngineCoreTest.InMemoryLedgerStore()
                val rotateOnline = AtomicBoolean(false)
                val rotateCalls = AtomicInteger(0)
                val rotateEng1 = LedgerEngine(
                    store = rotateLedger,
                    isNetworkAvailable = { rotateOnline.get() },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = rotateStore1,
                    gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                        rotateCalls.incrementAndGet()
                        throw AssertionError("Old queue must never transmit after partial key rotation")
                    }
                )
                rotateEng1.ingestNotification(
                    RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向合成茶馆付款28.00元", clock.get(), notificationId = "q-rot")
                )
                rotateEng1.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
                assertEquals(oldRotateAuthId, rotateLedger.listOfflineQueue().single().autoGateAuthId)

                // Inject meta .tmp directory failure AFTER secret file can still be written (partial key rotation)
                assertTrue(java.io.File(rotateFailDir, "ww_cloud_ai_meta.json.tmp").mkdirs())
                val rotRes = runCatching {
                    rotateStore1.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-key-new", autoGateEnabled = true)
                }
                assertTrue("Expected IOException during partial key rotation", rotRes.exceptionOrNull() is IOException)
                assertEquals(1, rotateInvalidations.get())
                assertNull("In-process auto-gate must fail closed immediately", rotateStore1.currentAutoGateAuthId())

                // Simulate full process restart with brand-new SecureCloudAiStore reading mismatched ciphertext + old meta
                val rotateStoreRestarted = SecureCloudAiStore(rotateFailDir, rotateCipher)
                assertNull("Restarted store must reject old UUID bound to old secret digest", rotateStoreRestarted.currentAutoGateAuthId())
                assertFalse("Restarted store must report autoGateEnabled=false on digest mismatch", rotateStoreRestarted.loadSettings().autoGateEnabled)

                rotateOnline.set(true)
                val rotateEngRestarted = LedgerEngine(
                    store = rotateLedger,
                    isNetworkAvailable = { true },
                    dedupWindowMs = 10_000L,
                    nowProvider = { clock.get() },
                    forceLocalOnly = true,
                    cloudAiStore = rotateStoreRestarted,
                    gatekeeperEvaluator = { _, _, _, _, _, _, _ ->
                        rotateCalls.incrementAndGet()
                        throw AssertionError("Restarted engine must make 0 cloud calls on mismatched key/UUID")
                    }
                )
                assertEquals(0, rotateEngRestarted.replayOfflineQueue())
                assertEquals("Zero cloud calls allowed after partial key rotation + restart", 0, rotateCalls.get())
                assertTrue(rotateLedger.listOfflineQueue().single().pausedByAuth)
            } finally {
                rotateFailDir.deleteRecursively()
            }
        } finally {
            exec.shutdownNow()
            dir.deleteRecursively()
        }
    }
}

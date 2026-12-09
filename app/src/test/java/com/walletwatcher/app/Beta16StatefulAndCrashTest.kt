package com.walletwatcher.app

import com.walletwatcher.app.core.AccessibilitySnapshotCollector
import com.walletwatcher.app.core.AccessibleNode
import com.walletwatcher.app.core.IngestAck
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenPageKind
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Tier-1 adversarial verification suite (100% synthetic data):
 * 1. Ground-Truth-Isolated Reference-Ledger Stateful Generator + Minimal Counterexample Shrinker
 *    (zero reuse of production parser logic in the oracle!).
 * 2. Fake-Node Accessibility Password 0-Read & Untrusted-Window verification.
 * 3. Crash-reopen persistence & receipt-idempotency simulation across engine restarts.
 */
class Beta16StatefulAndCrashTest {

    private sealed class SyntheticScenarioOp {
        data class RealBankExpense(
            val id: String,
            val amountMinor: Long,
            val merchant: String,
            val balanceAfterMinor: Long,
            val hasBankAppDuplicate: Boolean
        ) : SyntheticScenarioOp()

        data class RealThreeChannelExpense(
            val id: String,
            val amountMinor: Long,
            val merchant: String,
            val balanceAfterMinor: Long
        ) : SyntheticScenarioOp()

        data class LoanPromoNoise(val id: String, val promoAmountYuan: Int) : SyntheticScenarioOp()

        data class ConsecutiveSameAmountTwoPurchases(
            val id: String,
            val amountMinor: Long,
            val bal1: Long,
            val bal2: Long
        ) : SyntheticScenarioOp()
    }

    private data class OracleCheckResult(
        val ok: Boolean,
        val reason: String = ""
    )

    private fun runAndCheckAgainstReferenceOracle(ops: List<SyntheticScenarioOp>): OracleCheckResult {
        var now = 1_765_200_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            dedupWindowMs = 1_000L,
            nowProvider = { now },
            forceLocalOnly = true,
            autoMergeHighConfidenceProvider = { true }
        )
        engine.updateProfile(UserProfile(ownCardTails = listOf("7742")))

        // Ground-truth oracle tracks ONLY independently generated real purchases (NEVER calls production parser!)
        var expectedRealExpenseCount = 0
        var expectedRealExpenseTotalMinor = 0L

        for (op in ops) {
            // Advance clock cleanly beyond 5-min window between distinct scenarios so unrelated ops stay isolated
            now += 400_000L
            when (op) {
                is SyntheticScenarioOp.LoanPromoNoise -> {
                    val ack = engine.ingestNotification(
                        RawNotification(
                            appPackage = "com.synth.wallet",
                            appName = "合成钱包",
                            title = "到账成功",
                            content = "您账户于今日15:00到账了1笔约${op.promoAmountYuan},000元备用金（具体以审核为准），点击>>",
                            timestampMs = now,
                            notificationId = "promo-${op.id}"
                        )
                    )
                    if (ack != IngestAck.FILTERED) {
                        return OracleCheckResult(false, "Loan promo ${op.id} was not FILTERED (got $ack)")
                    }
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)
                }

                is SyntheticScenarioOp.RealBankExpense -> {
                    expectedRealExpenseCount += 1
                    expectedRealExpenseTotalMinor += op.amountMinor
                    val yuanStr = "%.2f".format(op.amountMinor / 100.0)
                    val balStr = "%.2f".format(op.balanceAfterMinor / 100.0)
                    engine.ingestNotification(
                        RawNotification(
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            sourceType = "sms",
                            title = "建设银行",
                            content = "【建设银行】您账户7742于12月8日12:00向支付宝-${op.merchant}支出${yuanStr}元,可用余额${balStr}元。",
                            timestampMs = now,
                            notificationId = "sms-${op.id}"
                        )
                    )
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)
                    if (op.hasBankAppDuplicate) {
                        now += 15_000L
                        engine.ingestNotification(
                            RawNotification(
                                appPackage = "com.chinamworld.main",
                                appName = "中国建设银行",
                                sourceType = "notification",
                                title = "动账通知",
                                content = "您尾号7742的储蓄卡12月8日12:00支出人民币${yuanStr}元。",
                                timestampMs = now,
                                notificationId = "app-${op.id}"
                            )
                        )
                        now += 2_000L
                        engine.flushExpired(forceAll = true, nowMs = now)
                    }
                }

                is SyntheticScenarioOp.RealThreeChannelExpense -> {
                    expectedRealExpenseCount += 1
                    expectedRealExpenseTotalMinor += op.amountMinor
                    val yuanStr = "%.2f".format(op.amountMinor / 100.0)
                    val balStr = "%.2f".format(op.balanceAfterMinor / 100.0)
                    engine.ingestScreenCapture(
                        ScreenBillCapture(
                            appPackage = ScreenBillParser.PKG_ALIPAY,
                            appName = "支付宝",
                            pageKind = ScreenPageKind.PAY_SUCCESS,
                            directionHint = "OUT",
                            amountMinor = op.amountMinor,
                            currency = "CNY",
                            scale = 2,
                            merchant = "未知商户",
                            paymentMethod = "建设银行储蓄卡(7742)",
                            actionVerb = "支付成功",
                            eventTimeMs = now,
                            observedAtMs = now,
                            externalId = null,
                            screenFingerprint = "scr-${op.id}"
                        )
                    )
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)

                    now += 12_000L
                    engine.ingestNotification(
                        RawNotification(
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            sourceType = "sms",
                            title = "建设银行",
                            content = "【建设银行】您账户7742于12月8日12:00向支付宝-${op.merchant}支出${yuanStr}元,可用余额${balStr}元。",
                            timestampMs = now,
                            notificationId = "tri-sms-${op.id}"
                        )
                    )
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)

                    now += 12_000L
                    engine.ingestNotification(
                        RawNotification(
                            appPackage = "com.chinamworld.main",
                            appName = "中国建设银行",
                            sourceType = "notification",
                            title = "动账通知",
                            content = "您尾号7742的储蓄卡12月8日12:00支出人民币${yuanStr}元。",
                            timestampMs = now,
                            notificationId = "tri-app-${op.id}"
                        )
                    )
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)
                }

                is SyntheticScenarioOp.ConsecutiveSameAmountTwoPurchases -> {
                    expectedRealExpenseCount += 2
                    expectedRealExpenseTotalMinor += op.amountMinor * 2L
                    val yuanStr = "%.2f".format(op.amountMinor / 100.0)
                    engine.ingestNotification(
                        RawNotification(
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            sourceType = "sms",
                            title = "建设银行",
                            content = "【建设银行】您账户7742于12月8日12:00向支付宝-合成便利店01支出${yuanStr}元,可用余额${"%.2f".format(op.bal1 / 100.0)}元。",
                            timestampMs = now,
                            notificationId = "dup1-${op.id}"
                        )
                    )
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)

                    now += 15_000L
                    engine.ingestNotification(
                        RawNotification(
                            appPackage = "com.hihonor.mms",
                            appName = "短信",
                            sourceType = "sms",
                            title = "建设银行",
                            content = "【建设银行】您账户7742于12月8日12:00向支付宝-合成便利店01支出${yuanStr}元,可用余额${"%.2f".format(op.bal2 / 100.0)}元。",
                            timestampMs = now,
                            notificationId = "dup2-${op.id}"
                        )
                    )
                    now += 2_000L
                    engine.flushExpired(forceAll = true, nowMs = now)
                }
            }
        }

        val activeExpenses = store.listTransactions(Int.MAX_VALUE)
            .filter { (it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW) && it.direction == TxDirection.EXPENSE }
        if (activeExpenses.size != expectedRealExpenseCount) {
            return OracleCheckResult(
                false,
                "Expense count mismatch: expected=$expectedRealExpenseCount actual=${activeExpenses.size}"
            )
        }
        val actualTotal = activeExpenses.sumOf { it.amountMinor }
        if (actualTotal != expectedRealExpenseTotalMinor) {
            return OracleCheckResult(
                false,
                "Expense total mismatch: expected=$expectedRealExpenseTotalMinor actual=$actualTotal"
            )
        }
        // Verify FK/source integrity for every active transaction
        for (tx in activeExpenses) {
            val links = store.listSourcesForTransaction(tx.id)
            if (links.isEmpty()) {
                return OracleCheckResult(false, "Transaction ${tx.id} has zero linked sources")
            }
        }
        return OracleCheckResult(true)
    }

    private fun shrinkCounterexample(initial: List<SyntheticScenarioOp>): List<SyntheticScenarioOp> {
        var current = initial
        var improved = true
        while (improved && current.size > 1) {
            improved = false
            for (i in current.indices) {
                val candidate = current.filterIndexed { idx, _ -> idx != i }
                if (!runAndCheckAgainstReferenceOracle(candidate).ok) {
                    current = candidate
                    improved = true
                    break
                }
            }
        }
        return current
    }

    @Test
    fun statefulReferenceOracleGeneratorWithShrinkerHoldsAcrossSeeds() {
        val merchants = listOf("合成小吃016店", "7-Eleven", "合成茶饮002店", "合成书局", "合成面馆")
        for (seed in 1L..25L) {
            val rng = Random(seed * 131L + 7L)
            var runningBalance = 500_000L
            val ops = mutableListOf<SyntheticScenarioOp>()
            for (step in 0 until 12) {
                val amt = (rng.nextInt(50) + 5) * 100L + rng.nextInt(99)
                when (rng.nextInt(4)) {
                    0 -> {
                        runningBalance -= amt
                        ops.add(
                            SyntheticScenarioOp.RealBankExpense(
                                id = "${seed}_$step",
                                amountMinor = amt,
                                merchant = merchants[rng.nextInt(merchants.size)],
                                balanceAfterMinor = runningBalance,
                                hasBankAppDuplicate = rng.nextBoolean()
                            )
                        )
                    }
                    1 -> {
                        runningBalance -= amt
                        ops.add(
                            SyntheticScenarioOp.RealThreeChannelExpense(
                                id = "${seed}_$step",
                                amountMinor = amt,
                                merchant = merchants[rng.nextInt(merchants.size)],
                                balanceAfterMinor = runningBalance
                            )
                        )
                    }
                    2 -> {
                        ops.add(SyntheticScenarioOp.LoanPromoNoise("${seed}_$step", 20 + rng.nextInt(80)))
                    }
                    else -> {
                        val b1 = runningBalance - amt
                        val b2 = b1 - amt
                        runningBalance = b2
                        ops.add(SyntheticScenarioOp.ConsecutiveSameAmountTwoPurchases("${seed}_$step", amt, b1, b2))
                    }
                }
            }
            val result = runAndCheckAgainstReferenceOracle(ops)
            if (!result.ok) {
                val shrunk = shrinkCounterexample(ops)
                throw AssertionError("Oracle failed on seed=$seed: ${result.reason} | minimal counterexample=$shrunk")
            }
        }
    }

    private class TrackedFakeNode(
        override val packageName: String? = ScreenBillParser.PKG_ALIPAY,
        override val windowId: Int = 77,
        override val isPassword: Boolean = false,
        private val rawText: String? = null,
        override val contentDescription: String? = null,
        private val children: List<TrackedFakeNode> = emptyList()
    ) : AccessibleNode {
        var textReads: Int = 0
        var childReads: Int = 0

        override val text: String?
            get() {
                textReads++
                return rawText
            }

        override val childCount: Int get() = children.size
        override fun getChild(index: Int): AccessibleNode {
            childReads++
            return children[index]
        }
    }

    @Test
    fun accessibilityCollectorEnforcesZeroReadOnPasswordAndSubsequentNodes() {
        val secretPwdNode = TrackedFakeNode(isPassword = true, rawText = "SECRET_PIN_9999")
        val trailingSecretSibling = TrackedFakeNode(rawText = "SHOULD_NEVER_BE_READ")
        val root = TrackedFakeNode(
            children = listOf(
                TrackedFakeNode(rawText = "支付成功"),
                secretPwdNode,
                trailingSecretSibling
            )
        )

        val snap = AccessibilitySnapshotCollector.collect(
            eventPackage = ScreenBillParser.PKG_ALIPAY,
            eventWindowId = 77,
            root = root,
            windowClassForRoot = "MspContainerActivity"
        )
        assertFalse("Snapshot containing password node MUST be unsafe", snap.isSafeToParse)
        assertEquals("password_field", snap.rejectedReason)
        assertTrue("Collected texts MUST be wiped on password abort", snap.texts.isEmpty())
        assertEquals("Password node text MUST have 0 reads", 0, secretPwdNode.textReads)
        assertEquals("Nodes after password field MUST have 0 reads", 0, trailingSecretSibling.textReads)
    }

    @Test
    fun simulatedInMemoryStoreRestartRecoversQueuedAndDeduplicatesByReceipt() {
        var now = 1_765_210_000_000L
        // Pure-JVM in-memory store restart simulation (distinct from real OS SIGKILL crash tested on AVD)
        val durableStore = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engineBeforeCrash = LedgerEngine(
            store = durableStore,
            dedupWindowMs = 10_000L,
            nowProvider = { now },
            forceLocalOnly = true
        )

        val sms = RawNotification(
            appPackage = "com.hihonor.mms",
            appName = "短信",
            sourceType = "sms",
            title = "建设银行",
            content = "【建设银行】您账户7742于12月8日20:00向支付宝-合成超市支出42.50元,可用余额157.50元。",
            timestampMs = now,
            notificationId = "crash-sms-1",
            observationReceiptId = "rcpt-crash-001"
        )
        assertEquals(IngestAck.DURABLE, engineBeforeCrash.ingestNotification(sms, deferOnRestore = false))
        assertEquals("Queue item must already be durable before flush/crash", 1, durableStore.listOfflineQueue().size)

        // Simulate abrupt process death (RAM buffers lost) and cold restart with a fresh LedgerEngine
        now += 15_000L
        val engineAfterRestart = LedgerEngine(
            store = durableStore,
            dedupWindowMs = 10_000L,
            nowProvider = { now },
            forceLocalOnly = true
        )
        val replayed = engineAfterRestart.replayOfflineQueue()
        assertEquals("Cold restart must replay persisted queue item", 1, replayed)
        assertEquals(1, durableStore.listTransactions().size)
        assertEquals(4250L, durableStore.listTransactions().single().amountMinor)

        // If the listener retries the same observationReceiptId after restart, it MUST be recognized as durable with 0 duplicate
        val ackRetry = engineAfterRestart.ingestNotification(sms, deferOnRestore = false)
        assertEquals(IngestAck.DURABLE, ackRetry)
        engineAfterRestart.flushExpired(forceAll = true, nowMs = now + 20_000L)
        assertEquals("Receipt idempotency across restart must prevent duplicate booking", 1, durableStore.listTransactions().size)
    }
}

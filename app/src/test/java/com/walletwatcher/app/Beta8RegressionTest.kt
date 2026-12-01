package com.walletwatcher.app

import com.walletwatcher.app.core.AiClient
import com.walletwatcher.app.core.AiConfig
import com.walletwatcher.app.core.AuditLogEntry
import com.walletwatcher.app.core.BackupCodec
import com.walletwatcher.app.core.BackupException
import com.walletwatcher.app.core.BackupManager
import com.walletwatcher.app.core.ChangeOpType
import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.EditTransactionResult
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.MergedPayload
import com.walletwatcher.app.core.OfficialBillImporter
import com.walletwatcher.app.core.OfflineQueueItem
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenIngestOutcome
import com.walletwatcher.app.core.ScreenPageKind
import com.walletwatcher.app.core.Transaction
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

class Beta8RegressionTest {

    // -------------------------------------------------------------------------
    // P0-1: Cross-app screen merge & backfill strong-ID redline
    // -------------------------------------------------------------------------

    @Test
    fun crossAppScreenCaptureWithoutSharedIdNeverMergesIntoBankBuffer() {
        var clock = 1_700_002_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // Bank notification sits in buffer (no externalId)
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账提醒",
                content = "您尾号1234储蓄卡向财付通-合成商户甲消费人民币48.50元",
                timestampMs = clock,
                notificationId = "bank-buf-1"
            )
        )

        // 1. WeChat BILL_DETAIL with single-sided externalId -> MUST NOT merge into bank buffer, skips cleanly
        val billDetail = ScreenBillCapture(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.BILL_DETAIL,
            directionHint = "OUT",
            amountMinor = 4850L,
            merchant = "合成商户甲",
            paymentMethod = "零钱",
            eventTimeMs = clock + 1_000L,
            observedAtMs = clock + 2_000L,
            externalId = "scr_wx_only_id_001",
            screenFingerprint = "fp-wx-detail-1"
        )
        assertEquals(ScreenIngestOutcome.SKIPPED_NO_MATCH, engine.ingestScreenCapture(billDetail))

        // 2. WeChat live PAY_SUCCESS with empty externalId -> MUST NOT merge into bank buffer; enqueues independently
        val livePay = ScreenBillCapture(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.PAY_SUCCESS,
            directionHint = "OUT",
            amountMinor = 4850L,
            merchant = "合成商户甲",
            paymentMethod = "储蓄卡(1234)",
            eventTimeMs = clock + 2_000L,
            observedAtMs = clock + 2_500L,
            externalId = null,
            screenFingerprint = "fp-wx-pay-1"
        )
        assertEquals(ScreenIngestOutcome.ENQUEUED_NEW, engine.ingestScreenCapture(livePay))

        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val active = store.listTransactions().filter { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW }
        assertEquals("Cross-app screen capture without shared strong ID must remain independent", 2, active.size)
        assertEquals(1, active.count { it.status == TxStatus.NEEDS_REVIEW })
    }

    @Test
    fun crossAppScreenCaptureWithConflictingOrSingleIdNeverBackfillsCommittedBankTx() {
        var clock = 1_700_002_100_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // Committed bank tx with generic merchant & acquirer text "财付通"
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                title = "动账通知",
                content = "您尾号4321储蓄卡消费人民币33.00元，商户：财付通",
                timestampMs = clock,
                notificationId = "bank-commit-1",
                externalId = "bank_strong_001"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)
        assertEquals(1, store.listTransactions().size)

        // Conflicting ID from WeChat BILL_DETAIL -> must NOT backfill
        val conflictDetail = ScreenBillCapture(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.BILL_DETAIL,
            directionHint = "OUT",
            amountMinor = 3300L,
            merchant = "合成商户乙",
            eventTimeMs = clock - 14_000L,
            observedAtMs = clock + 5_000L,
            externalId = "wx_strong_999",
            screenFingerprint = "fp-wx-conflict-1"
        )
        assertEquals(ScreenIngestOutcome.SKIPPED_NO_MATCH, engine.ingestScreenCapture(conflictDetail))

        // Empty ID from WeChat BILL_DETAIL -> must NOT backfill
        val emptyIdDetail = conflictDetail.copy(externalId = null)
        assertEquals(ScreenIngestOutcome.SKIPPED_NO_MATCH, engine.ingestScreenCapture(emptyIdDetail))

        // Bank tx remains untouched with 1 source
        val bankTx = store.listTransactions().single()
        assertEquals(1, store.listSourcesForTransaction(bankTx.id).size)
    }

    @Test
    fun samePackageScreenBackfillAndSharedStrongIdIdempotencyStillWork() {
        var clock = 1_700_002_200_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // Same-package WeChat notification (generic merchant, no externalId)
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "微信支付凭证：付款29.90元",
                timestampMs = clock,
                notificationId = "wx-notif-1"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        // Same-package WeChat BILL_DETAIL backfills merchant cleanly
        val wxDetail = ScreenBillCapture(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.BILL_DETAIL,
            directionHint = "OUT",
            amountMinor = 2990L,
            merchant = "合成商户丙",
            eventTimeMs = clock - 14_000L,
            observedAtMs = clock + 5_000L,
            externalId = "scr_wx_samepkg_001",
            screenFingerprint = "fp-wx-samepkg-1"
        )
        assertEquals(ScreenIngestOutcome.BACKFILLED_COMMITTED, engine.ingestScreenCapture(wxDetail))
        // Re-opening the same BILL_DETAIL hits idempotency branch
        assertEquals(ScreenIngestOutcome.ALREADY_EXISTS, engine.ingestScreenCapture(wxDetail))

        val tx = store.listTransactions().single()
        assertEquals("合成商户丙", tx.merchant)
        assertEquals(2, store.listSourcesForTransaction(tx.id).size)

        // Cross-app notification with shared strong ID already committed -> screen capture hits existing idempotency
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                title = "动账提醒",
                content = "您尾号1234储蓄卡消费人民币18.00元",
                timestampMs = clock + 10_000L,
                notificationId = "cmb-shared-1",
                externalId = "shared_strong_id_777"
            )
        )
        clock += 25_000L
        engine.flushExpired(forceAll = true)
        val crossShared = ScreenBillCapture(
            appPackage = ScreenBillParser.PKG_ALIPAY,
            appName = "支付宝",
            pageKind = ScreenPageKind.PAY_SUCCESS,
            directionHint = "OUT",
            amountMinor = 1800L,
            merchant = "合成商户丁",
            eventTimeMs = clock - 14_000L,
            observedAtMs = clock + 1_000L,
            externalId = "shared_strong_id_777",
            screenFingerprint = "fp-ali-shared-1"
        )
        assertEquals(ScreenIngestOutcome.ALREADY_EXISTS, engine.ingestScreenCapture(crossShared))
    }

    // -------------------------------------------------------------------------
    // P0-2: Saving merchant/summary must NOT silently clear NEEDS_REVIEW
    // -------------------------------------------------------------------------

    @Test
    fun editingMerchantOrSummaryWithoutConfirmKeepsNeedsReviewAndMergeAction() {
        var clock = 1_700_002_300_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝支付成功",
                content = "支付宝支付成功，商户：合成商户甲，实付65.45元",
                timestampMs = clock,
                notificationId = "p02-1",
                merchantOverride = "合成商户甲"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        clock += 20_000L
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "中国建设银行",
                title = "动账通知",
                content = "您尾号1234储蓄卡向合成收单网络科技有限公司支出人民币65.45元",
                timestampMs = clock,
                notificationId = "p02-2"
            )
        )
        clock += 15_000L
        engine.flushExpired(forceAll = true)

        val reviewTx = store.listTransactions().first { it.status == TxStatus.NEEDS_REVIEW }
        assertTrue(engine.findDetailMergeAction(reviewTx.id) is LedgerEngine.DetailMergeAction.EqualMerge)

        // 1. Original-value save with confirmReviewed=false -> NoChange, still NEEDS_REVIEW
        val noOp = engine.editTransaction(
            txId = reviewTx.id,
            expectedRevision = reviewTx.revision,
            newMerchant = reviewTx.merchant,
            newItemSummary = reviewTx.itemSummary,
            confirmReviewed = false
        )
        assertEquals(EditTransactionResult.NoChange, noOp)
        assertEquals(TxStatus.NEEDS_REVIEW, store.getTransaction(reviewTx.id)!!.status)

        // 2. Modified merchant & summary with confirmReviewed=false -> Updated, still NEEDS_REVIEW & mergeable
        val edited = engine.editTransaction(
            txId = reviewTx.id,
            expectedRevision = reviewTx.revision,
            newMerchant = "合成商户甲修订",
            newItemSummary = "修订摘要",
            confirmReviewed = false
        ) as EditTransactionResult.Updated
        assertEquals(TxStatus.NEEDS_REVIEW, edited.transaction.status)
        assertEquals("合成商户甲修订", edited.transaction.merchant)
        val mergeAfterEdit = engine.findDetailMergeAction(reviewTx.id)
        assertTrue(mergeAfterEdit is LedgerEngine.DetailMergeAction.EqualMerge)

        // 3. Explicit confirmReviewed=true -> RECORDED, merge hidden; undo restores NEEDS_REVIEW
        val confirmed = engine.editTransaction(
            txId = reviewTx.id,
            expectedRevision = edited.transaction.revision,
            confirmReviewed = true
        ) as EditTransactionResult.Updated
        assertEquals(TxStatus.RECORDED, confirmed.transaction.status)
        assertNull(engine.findDetailMergeAction(reviewTx.id))
        assertTrue(engine.undoChange(confirmed.change.opId))

        val restored = store.getTransaction(reviewTx.id)!!
        assertEquals(TxStatus.NEEDS_REVIEW, restored.status)
        val mergeAgain = engine.findDetailMergeAction(restored.id) as LedgerEngine.DetailMergeAction.EqualMerge
        val merged = engine.mergeOfficialBillIntoTransaction(
            billTxId = restored.id,
            targetTxId = mergeAgain.target.id,
            expectedBillRevision = restored.revision,
            expectedTargetRevision = mergeAgain.target.revision
        )
        assertNotNull(merged)
        assertTrue(engine.undoChange(merged!!.second.opId))
    }

    // -------------------------------------------------------------------------
    // P0-3: Force local-only zero background network (startup, queue, restore)
    // -------------------------------------------------------------------------

    @Test
    fun forceLocalOnlyBlocksCloudCallsOnStartupLegacyQueueAndPostRestore() {
        var clock = 1_700_002_400_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val legacyCloudCfg = AiConfig(
            mode = AiConfig.MODE_OPENAI_COMPATIBLE,
            baseUrl = "https://cloud.example.invalid/v1",
            apiKey = "sk-synthetic-legacy-key",
            model = "synthetic-model"
        )
        store.saveAiConfig(legacyCloudCfg)

        // Seed a legacy pending offline queue item
        val legacyPayload = MergedPayload(
            groupId = "legacy-queue-1",
            createdAtMs = clock,
            observedAtMs = clock,
            sourceChannels = listOf("微信"),
            amountMinor = 1500L,
            currency = "CNY",
            scale = 2,
            sanitizedText = "[微信] 付款15.00元，商户：合成商户戊",
            redactionNotes = emptyList(),
            roughDirection = "OUT",
            paymentMethod = "零钱",
            mergedNotifications = 1,
            preInternalReason = null,
            isZeroAuth = false,
            deepLink = "weixin://",
            deepLinkLabel = "查微信"
        )
        store.enqueueOffline(OfflineQueueItem("legacy-queue-1", clock, legacyPayload))

        val cloudCalls = AtomicInteger(0)
        val localCalls = AtomicInteger(0)
        val spyParse: (AiConfig, com.walletwatcher.app.core.UserProfile, MergedPayload) -> com.walletwatcher.app.core.AiParseResult =
            { cfg, prof, payload ->
                if (cfg.isRealApiEnabled || cfg.mode == AiConfig.MODE_OPENAI_COMPATIBLE) {
                    cloudCalls.incrementAndGet()
                    throw AssertionError("Cloud AI must NEVER be invoked when forceLocalOnly=true")
                }
                localCalls.incrementAndGet()
                AiClient.parseMock(prof, payload)
            }

        val engine = LedgerEngine(
            store = store,
            isNetworkAvailable = { true },
            nowProvider = { clock },
            parse = spyParse,
            forceLocalOnly = true
        )

        // Startup config is coerced to local
        assertEquals(AiConfig.MODE_LOCAL, engine.aiConfig.mode)
        assertFalse(engine.aiConfig.isRealApiEnabled)

        // Replaying legacy offline queue preserves & commits data strictly locally with 0 cloud calls
        val replayed = engine.replayOfflineQueue()
        assertEquals(1, replayed)
        assertEquals(0, cloudCalls.get())
        assertEquals(1, localCalls.get())
        assertEquals(1, store.listTransactions().size)

        // Backup & restore with cloud config in snapshot still stays strictly local
        val backupMgr = BackupManager(engine)
        val pwd = "SyntheticPass#2026".toCharArray()
        val encrypted = backupMgr.exportEncryptedBackup(pwd, iterations = 10_000, nowMs = clock)
        // Corrupt DB config back to cloud before restore, and verify restore keeps engine local-only
        store.saveAiConfig(legacyCloudCfg)
        backupMgr.restoreEncryptedBackup(encrypted, pwd)
        assertEquals(AiConfig.MODE_LOCAL, engine.aiConfig.mode)

        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_WECHAT,
                appName = "微信",
                title = "微信支付",
                content = "微信支付凭证：向合成商户己付款22.00元",
                timestampMs = clock + 20_000L,
                notificationId = "after-restore-1"
            )
        )
        clock += 40_000L
        engine.flushExpired(forceAll = true)
        assertEquals(0, cloudCalls.get())
        assertTrue(localCalls.get() >= 2)
    }

    // -------------------------------------------------------------------------
    // P0-4: Diagnostic bundle closed-set currency & bounded merged count
    // -------------------------------------------------------------------------

    @Test
    fun diagnosticBundleProjectsClosedSetCurrencyAndBoundedMergedCount() {
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, forceLocalOnly = true)

        val sentinelTxHigh = Transaction(
            id = "diag-tx-1",
            occurredAtMs = 1_700_002_500_000L,
            observedAtMs = 1_700_002_500_000L,
            direction = TxDirection.EXPENSE,
            amountMinor = 99999L,
            currency = "XYZ", // non-whitelist 3-letter sentinel
            merchant = "绝密商户哨兵",
            itemSummary = "绝密摘要",
            category = "日用",
            paymentMethod = "微信零钱",
            sourceChannels = listOf("微信"),
            mergedNotifications = 123456, // unbounded sentinel
            status = TxStatus.RECORDED
        )
        val sentinelTxLow = sentinelTxHigh.copy(
            id = "diag-tx-2",
            currency = "CNY",
            mergedNotifications = -7
        )
        store.saveTransaction(sentinelTxHigh)
        store.saveTransaction(sentinelTxLow)

        // Round-trip via BackupCodec to prove restored values are also safely projected
        val pwd = "DiagPass#2026".toCharArray()
        val mgr = BackupManager(engine)
        val blob = mgr.exportEncryptedBackup(pwd, iterations = 10_000)
        mgr.restoreEncryptedBackup(blob, pwd)

        val buf = DiagnosticLogBuffer(capacity = 32)
        buf.record("INTENT", "EXTERNAL_INTAKE", mapOf("mime" to "text/csv; name=\"secret_bill.csv\"", "currency" to "XYZ"))
        val bundle = buf.formatDiagnosticBundle(
            env = DiagnosticEnvSnapshot(
                versionName = "0.2.0-beta.8",
                versionCode = 9,
                androidSdk = 35,
                manufacturer = "SyntheticOEM",
                model = "ModelX",
                listenerConnected = true,
                accessibilityConnected = false,
                ignoringBatteryOpt = true,
                aiMode = AiConfig.MODE_LOCAL,
                totalActiveTx = 2,
                needsReviewTx = 0,
                ignoredTx = 0,
                lastExitReason = "无历史退出记录"
            ),
            txSamples = engine.exportSanitizedDebugSamples(40) + "\nEXPENSE RECORDED QWE 合并通知=999999999999\nEXPENSE RECORDED CNY 合并通知=-99",
            auditLogs = listOf(
                AuditLogEntry(1L, 1_700_002_500_000L, "RECORD", "绝密审计原文 123456.78", "绝密脱敏样本文本")
            )
        )

        assertFalse("Non-whitelist currency XYZ must never leak", bundle.contains("XYZ"))
        assertFalse("Non-whitelist currency QWE must never leak", bundle.contains("QWE"))
        assertFalse("Unbounded count 123456 must never leak", bundle.contains("123456"))
        assertFalse("Negative count -7 must never leak", bundle.contains("-7"))
        assertFalse("Raw merchant must never leak", bundle.contains("绝密商户哨兵"))
        assertFalse("Raw MIME param must never leak", bundle.contains("secret_bill.csv"))
        assertFalse("Raw audit message must never leak", bundle.contains("绝密审计原文"))
        assertTrue("Closed-set OTHER currency must appear", bundle.contains("EXPENSE RECORDED OTHER 合并通知=99"))
        assertTrue("Lower-bounded count 0 must appear", bundle.contains("EXPENSE RECORDED CNY 合并通知=0"))
    }

    // -------------------------------------------------------------------------
    // P1-2: Undoable change lookup (>30 unrelated changes, other party mutated, reopen after undo)
    //       + Active target guard for EqualMerge / SplitFundingLink
    // -------------------------------------------------------------------------

    @Test
    fun undoableChangeLookupHandles30UnrelatedChangesOtherPartyMutationAndReopen() {
        var clock = 1_700_002_600_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        // Create pair A + B and merge them
        engine.ingestNotification(
            RawNotification(ScreenBillParser.PKG_ALIPAY, "支付宝", "支付成功", "向合成商户甲付款65.45元", clock, notificationId = "u1", merchantOverride = "合成商户甲")
        )
        clock += 15_000L
        engine.flushExpired(true)
        clock += 20_000L
        engine.ingestNotification(
            RawNotification("com.chinamworld.main", "中国建设银行", "动账提醒", "您尾号1234储蓄卡向合成收单支出人民币65.45元", clock, notificationId = "u2")
        )
        clock += 15_000L
        engine.flushExpired(true)

        val primary = store.listTransactions().first { it.status == TxStatus.RECORDED }
        val bankTx = store.listTransactions().first { it.status == TxStatus.NEEDS_REVIEW }
        val merged = engine.mergeOfficialBillIntoTransaction(bankTx.id, primary.id, bankTx.revision, primary.revision)!!

        // Create 35 unrelated edits on another transaction (exceeds old limit=30!)
        val otherTx = Transaction(
            id = "unrelated-tx",
            occurredAtMs = clock,
            observedAtMs = clock,
            direction = TxDirection.EXPENSE,
            amountMinor = 1000L,
            merchant = "无关商户0",
            itemSummary = "无关摘要",
            category = "日用",
            paymentMethod = "微信零钱",
            sourceChannels = listOf("微信"),
            mergedNotifications = 1,
            status = TxStatus.RECORDED
        )
        store.saveTransaction(otherTx)
        var rev = otherTx.revision
        for (i in 1..35) {
            val res = engine.editTransaction(otherTx.id, expectedRevision = rev, newMerchant = "无关商户$i") as EditTransactionResult.Updated
            rev = res.transaction.revision
        }

        // Assertion 1: Still finds the MERGE change past 35 unrelated changes
        val found = engine.findLatestUndoableChangeForTransaction(primary.id)
        assertNotNull("Must find undoable MERGE even after >30 unrelated changes", found)
        assertEquals(merged.second.opId, found!!.opId)
        assertEquals(ChangeOpType.MERGE, found.opType)

        // Assertion 2: After undoing, reopening returns null (never selects old MERGE again)
        assertTrue(engine.undoChange(found.opId))
        assertNull("Reopening after UNDO must return null", engine.findLatestUndoableChangeForTransaction(primary.id))

        // Assertion 3: Re-merge, then mutate the OTHER affected tx (bankTx) -> returns null!
        val primaryAfterUndo = store.getTransaction(primary.id)!!
        val bankAfterUndo = store.getTransaction(bankTx.id)!!
        val merged2 = engine.mergeOfficialBillIntoTransaction(
            bankAfterUndo.id,
            primaryAfterUndo.id,
            bankAfterUndo.revision,
            primaryAfterUndo.revision
        )!!
        assertNotNull(engine.findLatestUndoableChangeForTransaction(primary.id))

        val mutatedOther = store.getTransaction(bankTx.id)!!.let { it.copy(revision = it.revision + 1) }
        store.saveTransaction(mutatedOther)
        assertNull(
            "When another transaction affected by MERGE has a newer revision, undo must not be offered",
            engine.findLatestUndoableChangeForTransaction(primary.id)
        )
        assertFalse(engine.undoChange(merged2.second.opId))
    }

    @Test
    fun detailMergeRejectsIgnoredTargetTransaction() {
        var clock = 1_700_002_700_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false }, nowProvider = { clock }, dedupWindowMs = 10_000L)

        engine.ingestNotification(
            RawNotification(ScreenBillParser.PKG_ALIPAY, "支付宝", "支付成功", "向合成商户甲付款65.45元", clock, notificationId = "ig1", merchantOverride = "合成商户甲")
        )
        clock += 15_000L
        engine.flushExpired(true)
        clock += 20_000L
        engine.ingestNotification(
            RawNotification("com.chinamworld.main", "中国建设银行", "动账提醒", "您尾号1234储蓄卡向合成收单支出人民币65.45元", clock, notificationId = "ig2")
        )
        clock += 15_000L
        engine.flushExpired(true)

        val primary = store.listTransactions().first { it.status == TxStatus.RECORDED }
        val bankTx = store.listTransactions().first { it.status == TxStatus.NEEDS_REVIEW }
        assertTrue(bankTx.aiReasoning.contains("独立记录"))
        assertFalse(bankTx.aiReasoning.contains("独立消费"))

        // Ignore the target transaction -> merge action & merge call must both refuse
        assertNotNull(engine.markAsIgnored(primary.id, expectedRevision = primary.revision))
        assertNull(engine.findDetailMergeAction(bankTx.id))
        assertNull(engine.mergeOfficialBillIntoTransaction(bankTx.id, primary.id))
    }

    // -------------------------------------------------------------------------
    // P1-3: Bounded backup reading (exact boundary, short reads, over-limit)
    // -------------------------------------------------------------------------

    @Test
    fun backupReadBoundedBytesEnforcesLimitAndHandlesShortReads() {
        val payload = ByteArray(1024) { (it % 127).toByte() }

        // 1. Exact boundary with 1-byte short reads
        val shortReadStream = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < payload.size) payload[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= payload.size) return -1
                b[off] = payload[pos++]
                return 1
            }
        }
        val readExact = BackupCodec.readBoundedBytes(shortReadStream, maxBytes = 1024)
        assertArrayEquals(payload, readExact)

        // 2. Over-limit by 1 byte -> throws BackupException and preserves original ledger
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, forceLocalOnly = true)
        store.saveTransaction(
            Transaction(
                id = "orig-keep-1",
                occurredAtMs = 1_700_002_800_000L,
                observedAtMs = 1_700_002_800_000L,
                direction = TxDirection.EXPENSE,
                amountMinor = 5000L,
                merchant = "原账本商户",
                itemSummary = "原摘要",
                category = "日用",
                paymentMethod = "微信零钱",
                sourceChannels = listOf("微信"),
                mergedNotifications = 1,
                status = TxStatus.RECORDED
            )
        )
        val overLimitStream = ByteArray(1025) { 1 }.inputStream()
        try {
            BackupCodec.readBoundedBytes(overLimitStream, maxBytes = 1024)
            fail("Expected BackupException when stream exceeds maxBytes")
        } catch (e: BackupException) {
            assertTrue(e.message!!.contains("安全体积上限"))
        }
        assertEquals(1, store.listTransactions().size)
        assertEquals("orig-keep-1", store.listTransactions().single().id)
    }

    // -------------------------------------------------------------------------
    // P1-4: Official bill strict amount parsing & malformed row counting
    // -------------------------------------------------------------------------

    @Test
    fun officialBillStrictAmountParsingAndMalformedRowCounting() {
        // Valid official formats
        assertEquals(1234L, OfficialBillImporter.parseBillAmountMinor("12.34"))
        assertEquals(1234L, OfficialBillImporter.parseBillAmountMinor("-12.34"))
        assertEquals(123450L, OfficialBillImporter.parseBillAmountMinor("+¥1,234.50元"))
        assertEquals(1230L, OfficialBillImporter.parseBillAmountMinor("￥-12.3"))
        assertEquals(0L, OfficialBillImporter.parseBillAmountMinor("¥0.00"))

        // Malformed formats MUST return null instead of stripping internal symbols
        assertNull(OfficialBillImporter.parseBillAmountMinor("12-34.56"))
        assertNull(OfficialBillImporter.parseBillAmountMinor("1¥2.34"))
        assertNull(OfficialBillImporter.parseBillAmountMinor("12+34"))
        assertNull(OfficialBillImporter.parseBillAmountMinor("+-12.34"))
        assertNull(OfficialBillImporter.parseBillAmountMinor(""))
        assertNull(OfficialBillImporter.parseBillAmountMinor("1,23.45"))

        // Mixed CSV: 1 valid, 1 non-completed (0.00), 1 bad date, 1 bad amount -> skippedMalformedCount == 2
        val csv = """
            微信支付账单明细
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-11-26 10:00:00,商户消费,合成商户甲,午餐,支出,¥25.50,零钱,支付成功,42000099990000000001,M001,/
            2026-11-26 10:01:00,商户消费,合成商户乙,取消单,支出,¥0.00,零钱,支付成功,42000099990000000002,M002,/
            not-a-date,商户消费,合成商户丙,坏日期,支出,¥10.00,零钱,支付成功,42000099990000000003,M003,/
            2026-11-26 10:03:00,商户消费,合成商户丁,坏金额,支出,12-34.56,零钱,支付成功,42000099990000000004,M004,/
        """.trimIndent()
        val doc = OfficialBillImporter.parseBytes(
            bytes = csv.toByteArray(Charsets.UTF_8),
            fileNameHint = "wechat_mixed.csv",
            zoneId = ZoneId.of("Asia/Shanghai")
        )
        assertEquals(1, doc.rows.size)
        assertEquals(2550L, doc.rows.single().amountMinor)
        assertEquals(1, doc.skippedNonCompletedCount)
        assertEquals(2, doc.skippedMalformedCount)
    }

    @Test
    fun officialBillReorderedHeaderPreservesMerchantsStartingWithFooterPrefixesAndSkipsRealFooters() {
        // Reordered WeChat CSV with 交易对方 in column 0: merchants starting with 共/合计/总计 MUST NOT be dropped!
        val csv = """
            微信支付账单明细
            交易对方,交易时间,交易类型,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            共享单车合成商户,2026-11-26 09:00:00,商户消费,骑行,支出,¥1.50,零钱,支付成功,42000088880000000001,M101,/
            合计合成餐饮,2026-11-26 12:00:00,商户消费,午餐,支出,¥28.00,零钱,支付成功,42000088880000000002,M102,/
            总计合成超市,2026-11-26 18:00:00,商户消费,日用品,支出,¥30.50,零钱,支付成功,42000088880000000003,M103,/
            异常商户,not-a-date,商户消费,坏日期,支出,¥9.00,零钱,支付成功,42000088880000000004,M104,/
            共3笔记录,,,,,¥60.00,,,,,
            合计：,,,,,¥60.00,,,,,
        """.trimIndent()

        val doc = OfficialBillImporter.parseBytes(
            bytes = csv.toByteArray(Charsets.UTF_8),
            fileNameHint = "wechat_reordered.csv",
            zoneId = ZoneId.of("Asia/Shanghai")
        )
        assertEquals(3, doc.rows.size)
        assertEquals(listOf("共享单车合成商户", "合计合成餐饮", "总计合成超市"), doc.rows.map { it.merchant })
        assertEquals(0, doc.skippedNonCompletedCount)
        assertEquals(1, doc.skippedMalformedCount)
    }

    @Test
    fun officialBillNativeNumericXlsxVariantsParseEquivalentlyWhileTextRejectsMalformed() {
        val sheetXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>交易时间</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>交易类型</t></is></c>
                  <c r="C1" t="inlineStr"><is><t>交易对方</t></is></c>
                  <c r="D1" t="inlineStr"><is><t>商品</t></is></c>
                  <c r="E1" t="inlineStr"><is><t>收/支</t></is></c>
                  <c r="F1" t="inlineStr"><is><t>金额(元)</t></is></c>
                  <c r="G1" t="inlineStr"><is><t>支付方式</t></is></c>
                  <c r="H1" t="inlineStr"><is><t>当前状态</t></is></c>
                  <c r="I1" t="inlineStr"><is><t>交易单号</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>2026-11-26 10:00:00</t></is></c>
                  <c r="B2" t="inlineStr"><is><t>商户消费</t></is></c>
                  <c r="C2" t="inlineStr"><is><t>数值商户1</t></is></c>
                  <c r="D2" t="inlineStr"><is><t>品1</t></is></c>
                  <c r="E2" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F2"><v>12.34</v></c>
                  <c r="G2" t="inlineStr"><is><t>零钱</t></is></c>
                  <c r="H2" t="inlineStr"><is><t>支付成功</t></is></c>
                  <c r="I2" t="inlineStr"><is><t>42000077770000000001</t></is></c>
                </row>
                <row r="3">
                  <c r="A3" t="inlineStr"><is><t>2026-11-26 10:01:00</t></is></c>
                  <c r="B3" t="inlineStr"><is><t>商户消费</t></is></c>
                  <c r="C3" t="inlineStr"><is><t>数值商户2</t></is></c>
                  <c r="D3" t="inlineStr"><is><t>品2</t></is></c>
                  <c r="E3" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F3" t="n"><v>12.340</v></c>
                  <c r="G3" t="inlineStr"><is><t>零钱</t></is></c>
                  <c r="H3" t="inlineStr"><is><t>支付成功</t></is></c>
                  <c r="I3" t="inlineStr"><is><t>42000077770000000002</t></is></c>
                </row>
                <row r="4">
                  <c r="A4" t="inlineStr"><is><t>2026-11-26 10:02:00</t></is></c>
                  <c r="B4" t="inlineStr"><is><t>商户消费</t></is></c>
                  <c r="C4" t="inlineStr"><is><t>数值商户3</t></is></c>
                  <c r="D4" t="inlineStr"><is><t>品3</t></is></c>
                  <c r="E4" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F4"><v>1.234E1</v></c>
                  <c r="G4" t="inlineStr"><is><t>零钱</t></is></c>
                  <c r="H4" t="inlineStr"><is><t>支付成功</t></is></c>
                  <c r="I4" t="inlineStr"><is><t>42000077770000000003</t></is></c>
                </row>
                <row r="5">
                  <c r="A5" t="inlineStr"><is><t>2026-11-26 10:03:00</t></is></c>
                  <c r="B5" t="inlineStr"><is><t>商户消费</t></is></c>
                  <c r="C5" t="inlineStr"><is><t>数值商户4</t></is></c>
                  <c r="D5" t="inlineStr"><is><t>品4</t></is></c>
                  <c r="E5" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F5" t="n"><v>12.340000000000002</v></c>
                  <c r="G5" t="inlineStr"><is><t>零钱</t></is></c>
                  <c r="H5" t="inlineStr"><is><t>支付成功</t></is></c>
                  <c r="I5" t="inlineStr"><is><t>42000077770000000004</t></is></c>
                </row>
                <row r="6">
                  <c r="A6" t="inlineStr"><is><t>2026-11-26 10:04:00</t></is></c>
                  <c r="B6" t="inlineStr"><is><t>商户消费</t></is></c>
                  <c r="C6" t="inlineStr"><is><t>坏文本商户</t></is></c>
                  <c r="D6" t="inlineStr"><is><t>品5</t></is></c>
                  <c r="E6" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F6" t="inlineStr"><is><t>12-34.56</t></is></c>
                  <c r="G6" t="inlineStr"><is><t>零钱</t></is></c>
                  <c r="H6" t="inlineStr"><is><t>支付成功</t></is></c>
                  <c r="I6" t="inlineStr"><is><t>42000077770000000005</t></is></c>
                </row>
              </sheetData>
            </worksheet>
        """.trimIndent()

        val workbookXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"/></sheets>
            </workbook>
        """.trimIndent()
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("[Content_Types].xml"))
            zos.write("""<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("xl/workbook.xml"))
            zos.write(workbookXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"))
            zos.write(sheetXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        val doc = OfficialBillImporter.parseBytes(
            bytes = baos.toByteArray(),
            fileNameHint = "wechat_numeric.xlsx",
            zoneId = ZoneId.of("Asia/Shanghai")
        )
        assertEquals("All 4 native numeric XLSX variants must parse cleanly", 4, doc.rows.size)
        assertTrue(doc.rows.all { it.amountMinor == 1234L })
        assertEquals(0, doc.skippedNonCompletedCount)
        assertEquals("Malformed text amount cell must be counted as malformed", 1, doc.skippedMalformedCount)
    }
}

package com.walletwatcher.app

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.walletwatcher.app.core.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LedgerDatabaseRobolectricTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun freshDbName(prefix: String): String = "${prefix}_${UUID.randomUUID().toString().take(8)}.db"

    private class LegacyV2Helper(ctx: Context, name: String) : SQLiteOpenHelper(ctx, name, null, 2) {
        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE transactions (
                    id TEXT PRIMARY KEY,
                    created_at_ms INTEGER NOT NULL,
                    direction TEXT NOT NULL,
                    amount REAL NOT NULL,
                    merchant TEXT NOT NULL,
                    item_summary TEXT NOT NULL,
                    category TEXT NOT NULL,
                    payment_method TEXT NOT NULL,
                    source_channels TEXT NOT NULL,
                    merged_notifications INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    ignore_reason TEXT NOT NULL DEFAULT '',
                    deep_link TEXT NOT NULL DEFAULT '',
                    deep_link_label TEXT NOT NULL DEFAULT '',
                    sanitized_text TEXT NOT NULL DEFAULT '',
                    ai_mode_used TEXT NOT NULL DEFAULT 'mock',
                    ai_reasoning TEXT NOT NULL DEFAULT '',
                    related_tx_id TEXT,
                    rescued_by_user INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_tx_created ON transactions(created_at_ms DESC)")
            db.execSQL("CREATE TABLE offline_queue (queue_id TEXT PRIMARY KEY, enqueued_at_ms INTEGER NOT NULL, payload_json TEXT NOT NULL)")
            db.execSQL("CREATE TABLE audit_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at_ms INTEGER NOT NULL, stage TEXT NOT NULL, message TEXT NOT NULL, sanitized_sample TEXT NOT NULL DEFAULT '')")
            db.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value_json TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    @Test
    fun v2UpgradeWithWalDataConvertsDoubleToMinorAndMarksLegacyMissingSources() {
        val dbName = freshDbName("v2_upgrade")
        val legacy = LegacyV2Helper(context, dbName)
        val rawDb = legacy.writableDatabase
        rawDb.beginTransaction()
        try {
            fun insertOld(id: String, amt: Double, merged: Int) {
                val cv = ContentValues().apply {
                    put("id", id)
                    put("created_at_ms", 1_700_000_000_000L)
                    put("direction", "EXPENSE")
                    put("amount", amt)
                    put("merchant", "蜜雪冰城")
                    put("item_summary", "柠檬水")
                    put("category", "餐饮")
                    put("payment_method", "招商银行(6288)")
                    put("source_channels", "[\"微信\",\"招商银行\"]")
                    put("merged_notifications", merged)
                    put("status", "RECORDED")
                }
                rawDb.insert("transactions", null, cv)
            }
            insertOld("old-1", 19.95, 3)
            insertOld("old-bad", -5.0, 1)
            rawDb.setTransactionSuccessful()
        } finally {
            rawDb.endTransaction()
        }
        // Leave WAL active and reopen via v3 LedgerDatabase
        legacy.close()

        val upgraded = LedgerDatabase(context, dbName)
        try {
            val txs = upgraded.listTransactions()
            assertEquals(2, txs.size)

            val normal = upgraded.getTransaction("old-1")!!
            assertEquals(1995L, normal.amountMinor)
            assertEquals("CNY", normal.currency)
            assertEquals(2, normal.scale)
            assertTrue(normal.legacyMissingSources)
            assertEquals(3, normal.legacyMergedCount)
            assertTrue(upgraded.listSourcesForTransaction("old-1").isEmpty())

            val bad = upgraded.getTransaction("old-bad")!!
            assertEquals(0L, bad.amountMinor)
            assertEquals(TxStatus.NEEDS_REVIEW, bad.status)
            assertTrue(bad.legacyMissingSources)

            val report = upgraded.lastMigrationReport
            assertNotNull(report)
            assertEquals(2, report!!.migratedRows)
            assertEquals(1, report.anomalousRows)
            assertEquals(2, report.legacyMissingSourceRows)

            // Engine refuses to split legacy row with missing sources
            val engine = LedgerEngine(upgraded)
            assertNull(engine.splitMergedTransaction("old-1"))
        } finally {
            upgraded.close()
        }

        // Re-opening upgraded DB must remain idempotent with exact same 2 rows
        val reopened = LedgerDatabase(context, dbName)
        try {
            assertEquals(2, reopened.listTransactions().size)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun encryptedLogicalSnapshotExportAndAtomicRestoreInWalExcludesApiKey() {
        val srcDb = LedgerDatabase(context, freshDbName("backup_src"))
        val dstDb = LedgerDatabase(context, freshDbName("backup_dst"))
        try {
            val srcEngine = LedgerEngine(srcDb)
            srcEngine.updateProfile(UserProfile(realName = "林晓明", ownCardTails = listOf("6288", "3092")))
            srcEngine.updateAiConfig(
                AiConfig(mode = AiConfig.MODE_OPENAI_COMPATIBLE, apiKey = "secret-test-key-must-never-export")
            )
            // Switch back to offline parse so tests run deterministically with zero network
            srcEngine.updateAiConfig(
                newConfig = AiConfig(mode = AiConfig.MODE_LOCAL),
                persistConfig = AiConfig(mode = AiConfig.MODE_OPENAI_COMPATIBLE, apiKey = "secret-test-key-must-never-export")
            )

            val t0 = 1_700_000_000_000L
            srcEngine.ingestNotification(RawNotification("com.tencent.mm", "微信", "零钱提现", "零钱提现 1,000 元，另收手续费 1 元", t0))
            srcEngine.ingestNotification(RawNotification("cmb.pb", "招商银行", "信用卡消费", "尾号8841消费 USD 10，约合人民币 72.30 元", t0 + 1000L))
            srcEngine.flushExpired(true)

            val srcBackup = BackupManager(srcEngine)
            val encrypted = srcBackup.exportEncryptedBackup("strong-pass".toCharArray(), iterations = 10_000, nowMs = t0 + 5000L)

            // Decrypt and confirm API key is completely absent from serialized snapshot
            val decrypted = BackupCodec.decryptSnapshot(encrypted, "strong-pass".toCharArray())
            val serialized = BackupCodec.serializeSnapshot(decrypted).toString()
            assertFalse(serialized.contains("secret-test-key-must-never-export"))
            assertEquals(3, decrypted.transactions.size) // 1000 internal + 1 fee + 10 USD
            assertEquals(2, decrypted.sources.size)
            assertEquals(3, decrypted.sourceLinks.size)

            // Restore into fresh destination SQLite DB
            val dstEngine = LedgerEngine(dstDb)
            val report = BackupManager(dstEngine).restoreEncryptedBackup(encrypted, "strong-pass".toCharArray())
            assertEquals(3, report.transactionCount)
            assertEquals(2, report.sourceCount)
            assertEquals(3, report.linkCount)
            assertEquals("林晓明", dstEngine.profile.realName)
            assertEquals(AiConfig.MODE_LOCAL, dstDb.loadAiConfig().mode)
            assertEquals("", dstDb.loadAiConfig().apiKey)

            val dstSummary = dstEngine.getSummary(t0)
            assertEquals(100L, dstSummary.byCurrency["CNY"]!!.netPersonalExpenseMinor)
            assertEquals(1000L, dstSummary.byCurrency["USD"]!!.grossExpenseMinor)
            assertEquals(1, dstSummary.ignoredCount)
        } finally {
            srcDb.close()
            dstDb.close()
        }
    }

    @Test
    fun failedOrInterruptedRestoreRollsBackAndKeepsOriginalLedgerIntact() {
        val liveDb = LedgerDatabase(context, freshDbName("rollback_live"))
        val otherDb = LedgerDatabase(context, freshDbName("rollback_other"))
        try {
            val t0 = 1_700_000_000_000L
            val liveEngine = LedgerEngine(liveDb)
            liveEngine.ingestNotification(RawNotification("com.tencent.mm", "微信", "微信支付", "向瑞幸咖啡付款19.90元", t0))
            liveEngine.flushExpired(true)
            assertEquals(1990L, liveEngine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)

            val otherEngine = LedgerEngine(otherDb)
            otherEngine.ingestNotification(RawNotification("com.tencent.mm", "微信", "微信支付", "向星巴克付款35.00元", t0))
            otherEngine.flushExpired(true)
            val validContainer = BackupManager(otherEngine).exportEncryptedBackup("pwd1234".toCharArray(), iterations = 10_000)

            val liveBackup = BackupManager(liveEngine)

            // 1. Wrong password -> original intact
            assertThrows(BackupException::class.java) {
                liveBackup.restoreEncryptedBackup(validContainer, "wrong!".toCharArray())
            }
            assertEquals(1990L, liveEngine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)

            // 2. Truncated file -> original intact
            assertThrows(BackupException::class.java) {
                liveBackup.restoreEncryptedBackup(validContainer.copyOf(24), "pwd1234".toCharArray())
            }
            assertEquals(1990L, liveEngine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)

            // 3. Simulated crash BEFORE atomic swap -> original intact
            assertThrows(BackupException::class.java) {
                liveBackup.restoreEncryptedBackup(validContainer, "pwd1234".toCharArray(), beforeSwapHook = {
                    throw RuntimeException("simulated crash before swap")
                })
            }
            assertEquals(1990L, liveEngine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)
            assertEquals("瑞幸咖啡", liveDb.listTransactions().single().merchant)

            // 4. Simulated crash DURING swap -> rollback restores original DB cleanly!
            assertThrows(BackupException::class.java) {
                liveBackup.restoreEncryptedBackup(validContainer, "pwd1234".toCharArray(), duringSwapHook = {
                    throw RuntimeException("simulated IO error during swap")
                })
            }
            assertEquals(1990L, liveEngine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)
            assertEquals("瑞幸咖啡", liveDb.listTransactions().single().merchant)
        } finally {
            liveDb.close()
            otherDb.close()
        }
    }

    @Test
    fun inWindowPendingBackupFinalizesExactlyOnceAndMidRestoreEventsArePreserved() {
        val srcDb = LedgerDatabase(context, freshDbName("pending_src"))
        val dstDb = LedgerDatabase(context, freshDbName("pending_dst"))
        try {
            val t0 = 1_700_000_000_000L
            val srcEngine = LedgerEngine(srcDb)
            // Ingest inside dedup window WITHOUT flushing yet (snapshot is in offline_queue)
            srcEngine.ingestNotification(RawNotification("com.tencent.mm", "微信", "微信支付", "向蜜雪冰城付款12.00元", t0))
            assertEquals(1, srcEngine.activeBufferCount())
            assertEquals(0, srcDb.listTransactions().size)

            val encrypted = BackupManager(srcEngine).exportEncryptedBackup("pass9999".toCharArray(), iterations = 10_000)

            val dstEngine = LedgerEngine(dstDb)
            // Also inject a brand-new notification WHILE restore barrier is active
            val midRestoreEvent = RawNotification("com.eg.android.AlipayGphone", "支付宝", "付款成功", "向盒马鲜生付款30.00元", t0 + 60_000L)
            BackupManager(dstEngine).restoreEncryptedBackup(
                encrypted,
                "pass9999".toCharArray(),
                beforeSwapHook = {
                    dstEngine.ingestNotification(midRestoreEvent)
                }
            )

            // Replay restored pending item twice -> must commit the ¥12.00 tx EXACTLY ONCE!
            assertEquals(1, dstEngine.replayOfflineQueue())
            assertEquals(0, dstEngine.replayOfflineQueue())
            // Flush the notification that arrived during restore
            dstEngine.flushExpired(forceAll = true)

            val allTxs = dstDb.listTransactions()
            assertEquals(2, allTxs.size)
            assertEquals(4200L, dstEngine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)
            assertEquals(1, allTxs.count { it.merchant == "蜜雪冰城" && it.amountMinor == 1200L })
            assertEquals(1, allTxs.count { it.merchant == "盒马鲜生" && it.amountMinor == 3000L })
        } finally {
            srcDb.close()
            dstDb.close()
        }
    }

    @Test
    fun sqlitePersistsAccessibilityBackfillAndExternalIdIdempotency() {
        val db = LedgerDatabase(context, freshDbName("screen_backfill"))
        try {
            val engine = LedgerEngine(db)
            val zone = java.time.ZoneId.of("Asia/Shanghai")
            val t0 = ScreenBillParser.parseDateTimeMs("2026-11-26 18:20:00", zone)!!

            engine.ingestNotification(
                RawNotification("com.tencent.mm", "微信", "微信支付", "微信支付凭证：已支付¥15.00", t0, notificationId = "n-1")
            )
            engine.flushExpired(true)
            val original = db.listTransactions().single()
            assertEquals("未知商户", original.merchant)

            val detail = ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_WECHAT,
                className = "com.tencent.mm.plugin.mall.ui.MallTransactionDetailUI",
                rawTexts = listOf(
                    "返回", "全家便利店", "-15.00",
                    "当前状态", "支付成功",
                    "支付时间", "2026-11-26 18:20:05",
                    "交易单号", "42000088776655443322"
                ),
                observedAtMs = t0 + 180_000L,
                zoneId = zone
            )!!
            assertEquals(ScreenIngestOutcome.BACKFILLED_COMMITTED, engine.ingestScreenCapture(detail))
            assertTrue(db.hasActiveSourceExternalId(detail.externalId!!))
            assertEquals(ScreenIngestOutcome.ALREADY_EXISTS, engine.ingestScreenCapture(detail))

            val updated = db.getTransaction(original.id)!!
            assertEquals("全家便利店", updated.merchant)
            assertEquals("餐饮", updated.category)
            assertEquals(2, db.listSourcesForTransaction(updated.id).size)

            // Undoing backfill removes link and frees active externalId in real SQLite!
            val mergeOp = db.listChanges().first { it.opType == ChangeOpType.MERGE }
            assertTrue(engine.undoChange(mergeOp.opId))
            assertFalse(db.hasActiveSourceExternalId(detail.externalId!!))
            assertEquals(1, db.listSourcesForTransaction(original.id).size)

            // Updating an existing transaction in-place (e.g. markAsInternal) MUST preserve its source links!
            val afterUndo = db.getTransaction(original.id)!!
            assertNotNull(engine.markAsInternal(afterUndo.id, expectedRevision = afterUndo.revision))
            assertEquals(1, db.listSourcesForTransaction(original.id).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteFindBackfillCandidatesQueriesBeyond200RowsAndExcludesReverted() {
        val db = LedgerDatabase(context, freshDbName("backfill_query"))
        try {
            val tOld = 1_700_000_000_000L
            db.saveTransaction(
                Transaction(
                    id = "old-target",
                    occurredAtMs = tOld,
                    direction = TxDirection.EXPENSE,
                    amountMinor = 330L,
                    merchant = "未知商户",
                    itemSummary = "未知商户 交易",
                    category = "日用",
                    paymentMethod = "微信零钱",
                    sourceChannels = listOf("微信"),
                    mergedNotifications = 1,
                    status = TxStatus.RECORDED
                )
            )
            db.saveTransaction(
                Transaction(
                    id = "old-reverted",
                    occurredAtMs = tOld + 1000L,
                    direction = TxDirection.EXPENSE,
                    amountMinor = 330L,
                    merchant = "未知商户",
                    itemSummary = "已撤销",
                    category = "日用",
                    paymentMethod = "微信零钱",
                    sourceChannels = listOf("微信"),
                    mergedNotifications = 1,
                    status = TxStatus.REVERTED
                )
            )
            // Insert 205 newer transactions to exceed any 200-row scan limit
            for (i in 1..205) {
                db.saveTransaction(
                    Transaction(
                        id = "newer-$i",
                        occurredAtMs = tOld + 86_400_000L + i * 1000L,
                        direction = TxDirection.EXPENSE,
                        amountMinor = 1000L + i,
                        merchant = "商户$i",
                        itemSummary = "消费",
                        category = "日用",
                        paymentMethod = "微信零钱",
                        sourceChannels = listOf("微信"),
                        mergedNotifications = 1,
                        status = TxStatus.RECORDED
                    )
                )
            }
            val matches = db.findBackfillCandidates(330L, "CNY", tOld - 60_000L, tOld + 60_000L)
            assertEquals(1, matches.size)
            assertEquals("old-target", matches.single().id)

            // Verify hasActiveSourceFingerprint works against real SQLite WAL
            val engine = LedgerEngine(db)
            val zone = java.time.ZoneId.of("Asia/Shanghai")
            val rTime = ScreenBillParser.parseDateTimeMs("2026-11-26 13:05:10", zone)!!
            val receipt = ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_WECHAT,
                className = "RemittanceDetailUI",
                rawTexts = listOf("你已收款，资金已存入零钱", "¥3.30", "转账时间", "2026-11-26 13:05:00", "收款时间", "2026-11-26 13:05:10"),
                observedAtMs = rTime + 1000L,
                zoneId = zone
            )!!
            assertEquals(ScreenIngestOutcome.ENQUEUED_NEW, engine.ingestScreenCapture(receipt))
            engine.flushExpired(true)
            assertTrue(db.hasActiveSourceFingerprint(receipt.receiptDedupKey!!))
            assertEquals(ScreenIngestOutcome.ALREADY_EXISTS, engine.ingestScreenCapture(receipt.copy(observedAtMs = rTime + 20_000L)))
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteMarkAsIgnoredPreservesSourceLinksAndUndoRestoresExpense() {
        val db = LedgerDatabase(context, freshDbName("mark_ignored"))
        try {
            val engine = LedgerEngine(db)
            val t0 = 1_700_000_000_000L
            engine.ingestNotification(
                RawNotification("com.tencent.mm", "微信", "微信支付", "微信支付凭证：向瑞幸咖啡付款15.00元", t0, notificationId = "wx-ign-1")
            )
            engine.flushExpired(true)

            val tx = db.listTransactions().single()
            assertEquals(1, db.listSourcesForTransaction(tx.id).size)
            assertEquals(1500L, engine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)

            val ch = engine.markAsIgnored(tx.id, expectedRevision = tx.revision)!!
            val updated = db.getTransaction(tx.id)!!
            assertEquals(TxDirection.IGNORED, updated.direction)
            assertEquals(TxStatus.IGNORED, updated.status)
            assertEquals(1, db.listSourcesForTransaction(tx.id).size)
            val sumAfter = engine.getSummary(t0)
            assertEquals(0L, sumAfter.byCurrency["CNY"]!!.netPersonalExpenseMinor)
            assertEquals(1, sumAfter.otherIgnoredCount)
            assertEquals(0, sumAfter.internalTransferCount)

            assertTrue(engine.undoChange(ch.opId))
            val restored = db.getTransaction(tx.id)!!
            assertEquals(TxDirection.EXPENSE, restored.direction)
            assertEquals(TxStatus.RECORDED, restored.status)
            assertEquals(1, db.listSourcesForTransaction(tx.id).size)
            assertEquals(1500L, engine.getSummary(t0).byCurrency["CNY"]!!.netPersonalExpenseMinor)
        } finally {
            db.close()
        }
    }

    @Test
    fun sqliteOfficialBillReconciliationUserMergeAndBackupPreserveLinksAndPrivacy() {
        val srcDb = LedgerDatabase(context, freshDbName("bill_src"))
        val dstDb = LedgerDatabase(context, freshDbName("bill_dst"))
        try {
            val engine = LedgerEngine(srcDb)
            val zone = java.time.ZoneId.of("Asia/Shanghai")
            val tCoffee = ScreenBillParser.parseDateTimeMs("2026-11-28 09:15:05", zone)!!

            // 1. Notification captured unknown merchant first (no platform order ID)
            engine.ingestNotification(
                RawNotification("com.tencent.mm", "微信", "微信支付", "微信支付凭证：已支付¥19.90", tCoffee, notificationId = "sql-wx-1")
            )
            engine.flushExpired(true)
            val initial = srcDb.listTransactions().single()
            assertEquals("未知商户", initial.merchant)

            // 2. Import password-protected WeChat .zip containing .xlsx into real SQLite WAL
            val encryptedZip = OfficialBillImporterAndCsvTest.buildEncryptedZip(
                entryName = "微信支付账单.xlsx",
                entryBytes = OfficialBillImporterAndCsvTest.buildWeChatSampleXlsx(),
                password = "839201".toCharArray(),
                method = net.lingala.zip4j.model.enums.EncryptionMethod.ZIP_STANDARD
            )
            val report1 = engine.importOfficialBillBytes(encryptedZip, password = "839201".toCharArray(), zoneId = zone)
            assertEquals(0, report1.backfilledCount)
            assertEquals(5, report1.insertedCount)
            assertEquals(1, report1.needsReviewCount)

            val pendingBill = srcDb.listTransactions().first { it.amountMinor == 1990L && it.id != initial.id }
            assertEquals(TxStatus.NEEDS_REVIEW, pendingBill.status)
            assertEquals(initial.id, pendingBill.relatedTxId)

            // 3. Explicit user merge moves official bill source onto initial tx WITHOUT ON DELETE CASCADE wipe
            val (merged, _) = engine.mergeOfficialBillIntoTransaction(
                billTxId = pendingBill.id,
                targetTxId = initial.id,
                expectedBillRevision = pendingBill.revision,
                expectedTargetRevision = initial.revision
            )!!
            assertEquals("瑞幸咖啡", merged.merchant)
            assertEquals("餐饮", merged.category)
            assertEquals(2, srcDb.listSourcesForTransaction(merged.id).size)
            assertEquals(TxStatus.REVERTED, srcDb.getTransaction(pendingBill.id)!!.status)

            // 4. Second import into real SQLite is 100% idempotent
            val report2 = engine.importOfficialBillBytes(encryptedZip, password = "839201".toCharArray(), zoneId = zone)
            assertEquals(0, report2.insertedCount)
            assertEquals(5, report2.skippedDuplicateCount)

            // 5. Persist a UserMerchantRule via editTransaction and verify schemaVersion=3 backup/restore preserves everything
            val editRes = engine.editTransaction(
                txId = merged.id,
                expectedRevision = merged.revision,
                newCategory = "娱乐订阅",
                saveMerchantRule = true
            ) as EditTransactionResult.Updated
            assertEquals("娱乐订阅", editRes.transaction.category)
            assertEquals(2, srcDb.listSourcesForTransaction(merged.id).size)

            val backupBytes = BackupManager(engine).exportEncryptedBackup("pwd5678".toCharArray(), iterations = 10_000)
            val dstEngine = LedgerEngine(dstDb)
            val restoreReport = BackupManager(dstEngine).restoreEncryptedBackup(backupBytes, "pwd5678".toCharArray())
            assertEquals(6, restoreReport.transactionCount) // 5 active + 1 REVERTED audit record
            assertEquals(1, dstDb.listUserRules().size)
            assertEquals("娱乐订阅", dstDb.listUserRules().single().category)

            // 6. Subsequent notification on restored DB inherits the persisted UserMerchantRule!
            dstEngine.ingestNotification(
                RawNotification("com.tencent.mm", "微信", "微信支付", "微信支付凭证：向瑞幸咖啡(机场店)付款22.00元", tCoffee + 3600_000L, notificationId = "sql-wx-2")
            )
            dstEngine.flushExpired(true)
            val newTx = dstDb.listTransactions().first { it.amountMinor == 2200L }
            assertEquals("娱乐订阅", newTx.category)

            // 7. Privacy sentinel audit: user typing personal name + phone number in editTransaction (with & without saveMerchantRule),
            //    saveMerchantCategoryRule, AND mergeOfficialBillIntoTransaction MUST NEVER leak into SQLite audit_logs!
            val sentinelName = "张伟私聊收款"
            val sentinelPhone = "13812345678"
            val piiEdit1 = engine.editTransaction(
                txId = editRes.transaction.id,
                expectedRevision = editRes.transaction.revision,
                newMerchant = "$sentinelName $sentinelPhone",
                saveMerchantRule = false
            ) as EditTransactionResult.Updated
            val piiEdit2 = engine.editTransaction(
                txId = piiEdit1.transaction.id,
                expectedRevision = piiEdit1.transaction.revision,
                newMerchant = "$sentinelName $sentinelPhone",
                newCategory = "人情转账",
                saveMerchantRule = true
            ) as EditTransactionResult.Updated
            assertNotNull(engine.saveMerchantCategoryRule("$sentinelName $sentinelPhone", "日用", TxDirection.EXPENSE))
            assertEquals("人情转账", piiEdit2.transaction.category)

            // Also verify BILL_MERGE with a sentinel merchant leaks ZERO PII into SQLite audit_logs
            val tMergePii = ScreenBillParser.parseDateTimeMs("2026-11-28 18:30:02", zone)!!
            engine.ingestNotification(
                RawNotification("com.tencent.mm", "微信", "微信支付", "微信支付凭证：已支付¥66.00", tMergePii, notificationId = "sql-wx-pii-merge")
            )
            engine.flushExpired(true)
            val unknown66 = srcDb.listTransactions().first { it.amountMinor == 6600L }
            val piiMergeCsv = (
                "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n" +
                    "2026-11-28 18:30:00,商户消费,$sentinelName,转交费用,支出,¥66.00,零钱,支付成功,42000024112800006600,M66,/\n"
                ).toByteArray(Charsets.UTF_8)
            val mergeImportRep = engine.importOfficialBillBytes(piiMergeCsv, zoneId = zone)
            assertEquals(1, mergeImportRep.needsReviewCount)
            val pending66 = srcDb.listTransactions().first { it.amountMinor == 6600L && it.id != unknown66.id }
            assertNotNull(
                engine.mergeOfficialBillIntoTransaction(
                    billTxId = pending66.id,
                    targetTxId = unknown66.id,
                    expectedBillRevision = pending66.revision,
                    expectedTargetRevision = unknown66.revision
                )
            )

            val allSqlLogs = srcDb.listLogs(limit = 500)
            assertTrue(allSqlLogs.isNotEmpty())
            for (log in allSqlLogs) {
                assertFalse("Audit log message leaked personal name: ${log.message}", log.message.contains(sentinelName))
                assertFalse("Audit log message leaked phone sentinel: ${log.message}", log.message.contains(sentinelPhone))
                assertFalse("Audit log sample leaked personal name: ${log.sanitizedSample}", log.sanitizedSample.contains(sentinelName))
                assertFalse("Audit log sample leaked phone sentinel: ${log.sanitizedSample}", log.sanitizedSample.contains(sentinelPhone))
            }

            // 8. Symmetric cross-channel strong externalId idempotency on real Android SQLite + Android XML DTD rejection
            val tAli = ScreenBillParser.parseDateTimeMs("2026-11-28 12:10:00", zone)!!
            val aliScreen = ScreenBillParser.parse(
                packageName = ScreenBillParser.PKG_ALIPAY,
                className = "BillDetailActivity",
                rawTexts = listOf(
                    "支付成功", "星巴克", "¥32.50",
                    "付款方式", "花呗",
                    "创建时间", "2026-11-28 12:10:00",
                    "订单号", "202611282200140000000099"
                ),
                observedAtMs = tAli + 500L,
                zoneId = zone
            )!!
            val aliCsv = (
                "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n" +
                    "2026-11-28 12:10:00,餐饮美食,星巴克,a@b.com,美式咖啡,支出,32.50,花呗,交易成功,202611282200140000000099,M99,/\n"
                ).toByteArray(Charsets.UTF_8)
            val repBillFirst = dstEngine.importOfficialBillBytes(aliCsv, zoneId = zone)
            assertEquals(1, repBillFirst.insertedCount)
            assertEquals(ScreenIngestOutcome.ALREADY_EXISTS, dstEngine.ingestScreenCapture(aliScreen))
            val aliTxs = dstDb.listTransactions().filter { it.merchant == "星巴克" && it.amountMinor == 3250L }
            assertEquals(1, aliTxs.size)
            assertEquals(1, dstDb.listSourcesForTransaction(aliTxs.single().id).size)

            // Verify Android runtime rejects internal DTD inside .xlsx deterministically via full parseBytes
            val dtdXlsx = java.io.ByteArrayOutputStream().apply {
                java.util.zip.ZipOutputStream(this).use { zos ->
                    fun put(name: String, content: String) {
                        zos.putNextEntry(java.util.zip.ZipEntry(name))
                        zos.write(content.toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                    }
                    put("[Content_Types].xml", """<?xml version="1.0"?><Types/>""")
                    put("xl/workbook.xml", """<?xml version="1.0"?><workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S1" sheetId="1" r:id="rId1"/></sheets></workbook>""")
                    put("xl/_rels/workbook.xml.rels", """<?xml version="1.0"?><Relationships><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>""")
                    put("xl/worksheets/sheet1.xml", """<?xml version="1.0"?><!DOCTYPE a [<!ENTITY b "boom">]><worksheet><sheetData/></worksheet>""")
                }
            }.toByteArray()
            assertThrows(BillImportException::class.java) {
                OfficialBillImporter.parseBytes(dtdXlsx, zoneId = zone)
            }
        } finally {
            srcDb.close()
            dstDb.close()
        }
    }

    @Test
    fun realSqliteCloseReopenPreservesQueueReceiptAndClearsOnWipe() {
        val dbName = freshDbName("b16_crash_reopen")
        var now = 1_765_300_000_000L
        val db1 = LedgerDatabase(context, dbName)
        val sms = RawNotification(
            appPackage = "com.hihonor.mms",
            appName = "短信",
            sourceType = "sms",
            title = "建设银行",
            content = "【建设银行】您账户7742于12月8日21:00向支付宝-合成商店02支出36.00元,可用余额264.00元。",
            timestampMs = now,
            notificationId = "sqlite-crash-1",
            observationReceiptId = "rcpt-sqlite-001"
        )
        try {
            val engine1 = LedgerEngine(store = db1, dedupWindowMs = 10_000L, nowProvider = { now }, forceLocalOnly = true)
            assertEquals(IngestAck.DURABLE, engine1.ingestNotification(sms, deferOnRestore = false))
            assertTrue(db1.hasIngestReceipt("rcpt-sqlite-001"))
            assertEquals(1, db1.listOfflineQueue().size)
        } finally {
            db1.close()
        }

        // Reopen real SQLite DB simulating cold restart after crash
        val db2 = LedgerDatabase(context, dbName)
        try {
            now += 15_000L
            val engine2 = LedgerEngine(store = db2, dedupWindowMs = 10_000L, nowProvider = { now }, forceLocalOnly = true)
            assertTrue("Persisted ingest receipt must survive SQLite close/reopen", db2.hasIngestReceipt("rcpt-sqlite-001"))
            assertEquals(1, engine2.replayOfflineQueue())
            assertEquals(1, db2.listTransactions().size)
            assertEquals(3600L, db2.listTransactions().single().amountMinor)

            // Retrying the same observationReceiptId after queue item moved to ledger must be idempotent
            assertEquals(IngestAck.DURABLE, engine2.ingestNotification(sms, deferOnRestore = false))
            engine2.flushExpired(forceAll = true, nowMs = now + 20_000L)
            assertEquals(1, db2.listTransactions().size)

            // clearAllData must wipe persisted ingest receipts
            engine2.clearAllData()
            assertFalse("clearAllData must invalidate persisted ingest receipts", db2.hasIngestReceipt("rcpt-sqlite-001"))
        } finally {
            db2.close()
        }
    }

    @Test
    fun realSqliteAuditLogAbortTriggerReturnsFailedRetainsCountAndPersistsExactlyOnceAfterRemoval() {
        val db = LedgerDatabase(context, freshDbName("b16_gap_trigger"))
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            val now = 1_765_310_000_000L
            val engine = LedgerEngine(store = db, dedupWindowMs = 1_000L, nowProvider = { now }, forceLocalOnly = true)

            // Inject real SQLite BEFORE INSERT trigger aborting ONLY NOTIFY_GAP writes
            db.writableDatabase.execSQL(
                """
                CREATE TRIGGER trg_inject_notify_gap_fail
                BEFORE INSERT ON audit_logs
                WHEN NEW.stage = 'NOTIFY_GAP'
                BEGIN
                    SELECT RAISE(ABORT, 'inject');
                END
                """.trimIndent()
            )

            // 1. Direct addLogStrict throws real SQLite error and engine translates it to IngestAck.FAILED
            assertThrows(android.database.SQLException::class.java) {
                db.addLogStrict("NOTIFY_GAP", "direct-trigger-probe")
            }
            assertEquals(
                IngestAck.FAILED,
                engine.recordNotificationOverflowGap(
                    reason = "DIRECT_PROBE",
                    droppedCount = 1,
                    expectedClearEpoch = engine.currentRestoreGateState().clearEpoch
                )
            )
            assertTrue("Aborted write must leave zero NOTIFY_GAP rows in SQLite", db.listLogs(limit = 50).none { it.stage == "NOTIFY_GAP" })

            // 2. Coordinator retries FAILED writes while retaining exact dropped count (2)
            val failedAttempts = AtomicInteger(0)
            val observedCounts = CopyOnWriteArrayList<Int>()
            val durableLatch = CountDownLatch(1)
            val coord = NotificationDeliveryCoordinator(
                ingestFn = { raw, defer, ep -> engine.ingestNotification(raw, deferOnRestore = defer, expectedClearEpoch = ep) },
                gateStateProvider = { engine.currentRestoreGateState() },
                addGateListener = { l -> engine.addRestoreGateListener(l) },
                removeGateListener = { l -> engine.removeRestoreGateListener(l) },
                nowProvider = { now },
                maxPendingDeliveries = 1,
                maxQueuedBacklog = 1,
                gapLogCooldownMs = 30L,
                onOverflowGap = { reason, count, expectedClearEpoch ->
                    observedCounts.add(count)
                    val ack = engine.recordNotificationOverflowGap(reason, count, expectedClearEpoch)
                    if (ack == IngestAck.FAILED) {
                        failedAttempts.incrementAndGet()
                    } else if (ack == IngestAck.DURABLE) {
                        durableLatch.countDown()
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
                        notifKey = "sqlite-gap-trig-$k",
                        title = "建设银行",
                        content = "【建设银行】您账户7742向支付宝-触发器测试店${k}支出${10 + k}.00元，可用余额${400 - k * 15}.00元。",
                        timestampMs = now + k * 100L,
                        sourceType = "sms",
                        isGroupSummary = false,
                        textLines = emptyList()
                    )
                )
            }
            assertEquals(1, coord.queuedBacklogUnitsForTest())
            assertEquals(2, coord.pendingGapCountForTest())

            releaseBlocker.countDown()
            val retryDeadline = System.currentTimeMillis() + 3_000L
            while (failedAttempts.get() < 2 && System.currentTimeMillis() < retryDeadline) {
                Thread.sleep(15L)
            }
            assertTrue("Coordinator must retry after real SQLite trigger FAILED", failedAttempts.get() >= 2)
            assertTrue("Every retry must preserve exact dropped count=2", observedCounts.all { it == 2 })
            assertTrue("SQLite must still contain zero NOTIFY_GAP while trigger is active", db.listLogs(limit = 50).none { it.stage == "NOTIFY_GAP" })

            // 3. Remove trigger -> next coordinator retry persists EXACTLY 1 NOTIFY_GAP row with count=2
            db.writableDatabase.execSQL("DROP TRIGGER trg_inject_notify_gap_fail")
            assertTrue("Coordinator must persist NOTIFY_GAP once trigger is dropped", durableLatch.await(3, TimeUnit.SECONDS))
            Thread.sleep(80L)

            assertEquals(0, coord.pendingGapCountForTest())
            val gapLogs = db.listLogs(limit = 50).filter { it.stage == "NOTIFY_GAP" }
            assertEquals("SQLite must contain EXACTLY 1 NOTIFY_GAP row after recovery", 1, gapLogs.size)
            assertTrue("Persisted SQLite row must carry BACKLOG_SATURATED", gapLogs.single().message.contains("BACKLOG_SATURATED"))
            assertTrue("Persisted SQLite row must carry exact count 2", gapLogs.single().message.contains("2 条"))
        } finally {
            exec.shutdownNow()
            db.close()
        }
    }
}

package com.walletwatcher.app

import com.walletwatcher.app.core.*
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

/**
 * Beta.17 unit suite (100% synthetic data):
 * Part A: OfficialBillImporter explicit non-CNY / currency-conflict guard (with standard CNY compatibility).
 * Part B: Reproducible synthetic counterexample characterization archive for the 3 known OfficialBillImporter debts
 *         (green characterization tests so main CI never breaks while preserving exact repros for beta.18+).
 */
class Beta17OfficialBillGuardAndDebtFixturesTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")

    // ============================================================================================
    // Part A: Explicit Non-CNY / Currency-Conflict Guard
    // ============================================================================================

    @Test
    fun officialBillSkipsExplicitNonCnyColumnAmountSymbolsAndConflictsWhileKeepingStandardCny() {
        val rows = listOf(
            listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "币种", "支付方式", "当前状态", "交易单号", "商户单号", "备注"),
            // 1. Standard CNY row (explicit CNY) -> MUST import
            listOf("2026-12-10 09:00:00", "商户消费", "合成咖啡馆", "美式咖啡", "支出", "¥18.50", "CNY", "零钱", "支付成功", "42000026121000000001", "/", "/"),
            // 2. Standard CNY row (blank currency col, merchant/item containing "美元"/"欧元" noise) -> MUST import
            listOf("2026-12-10 09:05:00", "商户消费", "美元炸鸡店", "欧元简史图书", "支出", "¥35.00", "", "零钱", "支付成功", "42000026121000000002", "/", "/"),
            // 3. Cross-border settled in CNY with informational original currency in remark -> MUST import
            listOf("2026-12-10 09:10:00", "商户消费", "合成跨境书店", "电子书", "支出", "¥72.50", "人民币", "零钱", "支付成功", "42000026121000000003", "/", "折合人民币72.50元（原币种USD 10.00）"),
            // 4. Dedicated currency column = USD -> MUST skip as unsupported currency
            listOf("2026-12-10 09:15:00", "商户消费", "SyntheticCloud", "Subscription", "支出", "12.00", "USD", "Visa", "支付成功", "42000026121000000004", "/", "/"),
            // 5. Currency column = JPY conflicting with ¥ symbol -> MUST skip as unsupported currency
            listOf("2026-12-10 09:20:00", "商户消费", "SyntheticMart", "Snack", "支出", "¥1000", "JPY", "信用卡", "支付成功", "42000026121000000005", "/", "/"),
            // 6. Currency column = CNY conflicting with $ amount symbol -> MUST skip as unsupported currency
            listOf("2026-12-10 09:25:00", "商户消费", "SyntheticApp", "Tools", "支出", "$9.99", "CNY", "零钱", "支付成功", "42000026121000000006", "/", "/"),
            // 7. Blank currency column with HK$ amount symbol -> MUST skip as unsupported currency
            listOf("2026-12-10 09:30:00", "商户消费", "SyntheticHK", "Transit", "支出", "HK$42.00", "", "零钱", "支付成功", "42000026121000000007", "/", "/"),
            // 8. Structured currency declaration in remark (not CNY-settled) -> MUST skip as unsupported currency
            listOf("2026-12-10 09:35:00", "商户消费", "SyntheticEU", "Software", "支出", "19.90", "", "信用卡", "支付成功", "42000026121000000008", "/", "结算币种:EUR"),
            // 9. Explicit foreign payment method without CNY settlement -> MUST skip as unsupported currency
            listOf("2026-12-10 09:40:00", "商户消费", "SyntheticUS", "Hosting", "支出", "25.00", "", "Visa美元卡", "支付成功", "42000026121000000009", "/", "/")
        )

        val doc = OfficialBillImporter.parseTableRows(rows, zoneId = shanghai)
        assertEquals(OfficialBillPlatform.WECHAT, doc.platform)
        assertEquals(3, doc.rows.size)
        assertEquals(6, doc.skippedUnsupportedCurrencyCount)
        assertEquals(0, doc.skippedMalformedCount)
        assertEquals(listOf(1850L, 3500L, 7250L), doc.rows.map { it.amountMinor })
        assertTrue(doc.rows.all { it.currency == "CNY" })

        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, forceLocalOnly = true)
        val report = engine.importOfficialBillDocument(doc)
        assertEquals(3, report.totalRowsParsed)
        assertEquals(3, report.insertedCount)
        assertEquals(6, report.skippedUnsupportedCurrencyCount)
    }

    @Test
    fun officialBillAmountHeaderWithNonCnyUnitSkipsAllRowsCleanly() {
        val rows = listOf(
            listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(USD)", "支付方式", "当前状态", "交易单号", "商户单号", "备注"),
            listOf("2026-12-10 10:00:00", "商户消费", "SyntheticSaaS", "Plan", "支出", "15.00", "信用卡", "支付成功", "42000026121000000010", "/", "/"),
            listOf("2026-12-10 10:05:00", "商户消费", "SyntheticSaaS", "Addon", "支出", "5.00", "信用卡", "支付成功", "42000026121000000011", "/", "/")
        )

        val doc = OfficialBillImporter.parseTableRows(rows, zoneId = shanghai)
        assertEquals(0, doc.rows.size)
        assertEquals(2, doc.skippedUnsupportedCurrencyCount)
        assertEquals(0, doc.skippedMalformedCount)
    }

    @Test
    fun officialBillDetectsMultiCurrencyColumnConflictRemarkMultipleLabelsAndNumericXlsxConflict() {
        val rows = listOf(
            listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "币种", "结算币种", "支付方式", "当前状态", "交易单号", "商户单号", "备注"),
            // 1. 币种=CNY but 结算币种=USD (CSV string amount) -> MUST skip
            listOf("2026-12-10 10:10:00", "商户消费", "SyntheticMulti1", "Item", "支出", "19.90", "CNY", "USD", "信用卡", "支付成功", "42000026121000000020", "/", "/"),
            // 2. Native numeric XLSX amount cell with 币种=CNY & 结算币种=USD -> MUST skip
            listOf("2026-12-10 10:15:00", "商户消费", "SyntheticMulti2", "Item", "支出", "29.9", "CNY", "USD", "信用卡", "支付成功", "42000026121000000021", "/", "/"),
            // 3. Remark carries BOTH "折合人民币" AND explicit non-CNY "结算币种:USD" -> MUST skip
            listOf("2026-12-10 10:20:00", "商户消费", "SyntheticMulti3", "Item", "支出", "¥72.50", "CNY", "", "零钱", "支付成功", "42000026121000000022", "/", "折合人民币72.50元 结算币种:USD"),
            // 4. Remark has two structured labels: first CNY, second EUR -> MUST skip
            listOf("2026-12-10 10:25:00", "商户消费", "SyntheticMulti4", "Item", "支出", "¥50.00", "", "", "零钱", "支付成功", "42000026121000000023", "/", "币种:CNY 结算币种:EUR"),
            // 5. Genuine CNY row with native numeric XLSX cell -> MUST import
            listOf("2026-12-10 10:30:00", "商户消费", "合成正常商户", "午餐", "支出", "22.5", "CNY", "CNY", "零钱", "支付成功", "42000026121000000024", "/", "/")
        )
        val numericColsByRow = listOf(
            emptySet(),
            emptySet(),
            setOf(5), // row 2 native numeric XLSX
            emptySet(),
            emptySet(),
            setOf(5)  // row 5 native numeric XLSX
        )

        val doc = OfficialBillImporter.parseTableRows(
            rows = rows,
            zoneId = shanghai,
            numericColsByRow = numericColsByRow
        )
        assertEquals(1, doc.rows.size)
        assertEquals(2250L, doc.rows.single().amountMinor)
        assertEquals(4, doc.skippedUnsupportedCurrencyCount)
    }

    // ============================================================================================
    // Part B: Reproducible Synthetic Counterexample Archive for the 3 Known OfficialBillImporter Debts
    // (Characterization tests: assert current verified behavior so CI stays green while locking repros.)
    // ============================================================================================

    @Test
    fun knownDebt1_refundParentLinkAndWeakDuplicateCandidateCompeteForSingleRelatedTxId() {
        // Reproduces LedgerEngine.kt:2270 (`explicitRelatedTxId = explicitRefundRelatedTxId ?: suspectedDupTargetId`).
        // When an official Alipay refund row has BOTH a strong parent expense link AND a weak duplicate refund
        // notification within 3 minutes, the single relatedTxId slot is occupied by the parent expense, dropping
        // the weak duplicate target link so DetailMergeAction cannot offer 1-tap dedup merge.
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, forceLocalOnly = true)

        val parentOrderNo = "20261210220014000001"
        val purchaseRows = listOf(
            listOf("交易时间", "交易分类", "交易对方", "商品说明", "收/支", "金额", "收/付款方式", "交易状态", "交易订单号", "商家订单号", "备注"),
            listOf("2026-12-10 11:00:00", "日用百货", "合成商户甲", "合成商品", "支出", "50.00", "余额宝", "交易成功", parentOrderNo, "M1001", "/")
        )
        val purchaseDoc = OfficialBillImporter.parseTableRows(purchaseRows, zoneId = shanghai)
        engine.importOfficialBillDocument(purchaseDoc)
        val parentExpense = store.listTransactions(limit = 50).single { it.direction == TxDirection.EXPENSE }

        // Weak notification refund (same amount, within 3 minutes, no platform orderNo)
        val refundTimeMs = OfficialBillImporter.parseBillTimestampMs("2026-12-10 11:10:00", shanghai)!!
        engine.ingestNotification(
            RawNotification(
                appPackage = ScreenBillParser.PKG_ALIPAY,
                appName = "支付宝",
                title = "支付宝退款通知",
                content = "合成商户甲退款50.00元已退回余额宝",
                timestampMs = refundTimeMs - 30_000L,
                notificationId = "notif-weak-refund-1",
                merchantOverride = "合成商户甲"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = refundTimeMs)
        val weakRefundTx = store.listTransactions(limit = 50).single { it.direction == TxDirection.REFUND }

        // Official Alipay refund row referencing parentOrderNo_1
        val refundRows = listOf(
            listOf("交易时间", "交易分类", "交易对方", "商品说明", "收/支", "金额", "收/付款方式", "交易状态", "交易订单号", "商家订单号", "备注"),
            listOf("2026-12-10 11:10:00", "退款", "合成商户甲", "退款-合成商品", "不计收支", "50.00", "余额宝", "退款成功", "${parentOrderNo}_1", "M1001", "/")
        )
        val refundDoc = OfficialBillImporter.parseTableRows(refundRows, zoneId = shanghai)
        val report = engine.importOfficialBillDocument(refundDoc)
        assertEquals(1, report.insertedCount)
        assertEquals(1, report.needsReviewCount)

        val importedRefund = store.listTransactions(limit = 50)
            .single { it.direction == TxDirection.REFUND && it.id != weakRefundTx.id }

        // KNOWN DEBT characterization: relatedTxId points to parentExpense instead of weakRefundTx,
        // so findDetailMergeAction cannot resolve the weak duplicate refund target.
        assertEquals(parentExpense.id, importedRefund.relatedTxId)
        assertNull(engine.findDetailMergeAction(importedRefund.id))
    }

    @Test
    fun knownDebt2_weakCandidateLookupTreatsCrossNamespaceExternalIdAsConflictingOrder() {
        // Reproduces LedgerEngine.kt:2760 (`findOfficialBillWeakCandidatesLocked`):
        // Existing bank notification for the SAME Alipay-acquirer spend carries a bank-namespace externalId
        // ("bank_ref_20261210_01"). Because findOfficialBillWeakCandidatesLocked compares externalId without
        // namespace scoping (`src.externalId != row.externalId`), it falsely discards the matching candidate
        // as a conflicting platform order and imports the official bill row as RECORDED without NEEDS_REVIEW.
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, forceLocalOnly = true)

        val baseMs = OfficialBillImporter.parseBillTimestampMs("2026-12-10 12:00:00", shanghai)!!
        engine.ingestNotification(
            RawNotification(
                appPackage = "cmb.pb",
                appName = "招商银行",
                title = "动账提醒",
                content = "您尾号6288储蓄卡在支付宝-合成便利店消费人民币20.00元",
                timestampMs = baseMs,
                notificationId = "bank-notif-cross-ns",
                externalId = "bank_ref_20261210_01",
                merchantOverride = "合成便利店"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = baseMs + 60_000L)
        val bankTx = store.listTransactions(limit = 50).single()

        val billRows = listOf(
            listOf("交易时间", "交易分类", "交易对方", "商品说明", "收/支", "金额", "收/付款方式", "交易状态", "交易订单号", "商家订单号", "备注"),
            listOf("2026-12-10 12:00:30", "日用百货", "合成便利店", "同笔消费", "支出", "20.00", "招商银行(6288)", "交易成功", "20261210990000000002", "M2002", "/")
        )
        val billDoc = OfficialBillImporter.parseTableRows(billRows, zoneId = shanghai)
        val report = engine.importOfficialBillDocument(billDoc)
        assertEquals(1, report.insertedCount)

        // KNOWN DEBT characterization: cross-namespace bank externalId falsely disqualifies bankTx from
        // weak candidate matching, so the official bill row is booked as RECORDED (needsReviewCount == 0).
        assertEquals(0, report.needsReviewCount)
        val importedTx = store.listTransactions(limit = 50).single { it.id != bankTx.id }
        assertEquals(TxStatus.RECORDED, importedTx.status)
        assertNull(importedTx.relatedTxId)
    }

    @Test
    fun knownDebt3_sameSecondSameAmountPartialRefundsCollideOnCanonicalRefundHash() {
        // Reproduces OfficialBillImporter.kt:1107 (`ScreenBillParser.hashRefundOrderId(pkg, order, amountMinor, occurredAtMs)`).
        // Two distinct partial refunds of the same parent orderNo, identical amount, and identical timestamp second
        // produce identical canonical externalId hashes, causing the second refund to be skipped as duplicate.
        val rows = listOf(
            listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注"),
            listOf("2026-12-10 13:00:00", "商户消费退款", "合成电商甲", "退款-子项A", "收入", "¥15.00", "零钱", "已全额退款", "42000026121088888888", "M3001A", "/"),
            listOf("2026-12-10 13:00:00", "商户消费退款", "合成电商甲", "退款-子项B", "收入", "¥15.00", "零钱", "已全额退款", "42000026121088888888", "M3001B", "/")
        )
        val doc = OfficialBillImporter.parseTableRows(rows, zoneId = shanghai)
        assertEquals(2, doc.rows.size)
        // KNOWN DEBT characterization: both partial refund rows collide on externalId
        assertEquals(doc.rows[0].externalId, doc.rows[1].externalId)

        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, forceLocalOnly = true)
        val report = engine.importOfficialBillDocument(doc)
        assertEquals(1, report.insertedCount)
        assertEquals(1, report.skippedDuplicateCount)
    }
}

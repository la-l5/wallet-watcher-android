package com.walletwatcher.app

import com.walletwatcher.app.core.*
import net.lingala.zip4j.io.outputstream.ZipOutputStream as Zip4jOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream as JdkZipOutputStream

class OfficialBillImporterAndCsvTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test
    fun wechatXlsxEncryptedZipRequiresPasswordRejectsWrongPasswordAndParsesRows() {
        val xlsxBytes = buildWeChatSampleXlsx()
        val encryptedZip = buildEncryptedZip(
            entryName = "微信支付账单(20261101-20261129).xlsx",
            entryBytes = xlsxBytes,
            password = "839201".toCharArray(),
            method = EncryptionMethod.ZIP_STANDARD,
            includeMacOsJunk = true
        )

        // 1. No password -> must prompt user cleanly
        assertThrows(BillPasswordRequiredException::class.java) {
            OfficialBillImporter.parseBytes(encryptedZip, password = null, zoneId = shanghai)
        }

        // 2. Wrong password -> must throw BillWrongPasswordException
        assertThrows(BillWrongPasswordException::class.java) {
            OfficialBillImporter.parseBytes(encryptedZip, password = "000000".toCharArray(), zoneId = shanghai)
        }

        // 3. Correct user-entered password -> parses all valid completed rows cleanly
        val doc = OfficialBillImporter.parseBytes(
            bytes = encryptedZip,
            password = "839201".toCharArray(),
            zoneId = shanghai
        )
        assertEquals(OfficialBillPlatform.WECHAT, doc.platform)
        assertEquals(2, doc.skippedNonCompletedCount) // 1 对方已退还 + 1 等待付款
        assertEquals(5, doc.rows.size)

        val coffee = doc.rows[0]
        assertEquals(TxDirection.EXPENSE, coffee.direction)
        assertEquals(1990L, coffee.amountMinor)
        assertEquals("瑞幸咖啡", coffee.merchant)
        assertEquals("生椰拿铁", coffee.itemSummary)
        assertEquals("微信零钱", coffee.paymentMethod)
        assertEquals("42000024112800000001", coffee.orderNo)
        // Canonical strong externalId matches ScreenBillParser.hashOrderId for symmetric cross-channel dedup
        val expectedCanonicalId = ScreenBillParser.hashOrderId(ScreenBillParser.PKG_WECHAT, "42000024112800000001")
        assertEquals(expectedCanonicalId, coffee.externalId)
        assertEquals(expectedCanonicalId, coffee.screenCompatibleExternalId)
        assertNull(coffee.needsReviewReason)

        val groupAa = doc.rows[1]
        assertEquals(TxDirection.REIMBURSEMENT_OFFSET, groupAa.direction)
        assertEquals(3500L, groupAa.amountMinor)
        assertEquals("王凯", groupAa.merchant)

        val refundOrig = doc.rows[2]
        assertEquals(TxDirection.EXPENSE, refundOrig.direction)
        assertEquals(3800L, refundOrig.amountMinor)

        val refundRow = doc.rows[3]
        assertEquals(TxDirection.REFUND, refundRow.direction)
        assertEquals(3800L, refundRow.amountMinor)

        val withdraw = doc.rows[4]
        assertEquals(TxDirection.INTERNAL_TRANSFER, withdraw.direction)
        assertEquals(50000L, withdraw.amountMinor)
    }

    @Test
    fun alipayGbkEncryptedZipAndCsvHandleEncodingTabOrderIdsAndStatuses() {
        val csvText = buildString {
            appendLine("支付宝交易记录明细查询")
            appendLine("账号:[13812345678]")
            appendLine("起始时间:[2026-11-01 00:00:00] 终止时间:[2026-11-29 23:59:59]")
            appendLine("------------------------------------------------------------------------------------")
            appendLine("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注,")
            appendLine("2026-11-28 12:10:00,餐饮美食,星巴克,starbucks@example.com,\"美式咖啡,大杯\",支出,32.50,花呗,交易成功,202611282200140000000001\t,M001\t,/,")
            appendLine("2026-11-28 12:25:00,退款,星巴克,starbucks@example.com,退款-美式咖啡,不计收支,32.50,花呗,退款成功,202611282200140000000002\t,M001\t,/,")
            appendLine("2026-11-28 13:00:00,投资理财,余额宝,yuebao@alipay.com,余额宝-自动转入,不计收支,1000.00,招商银行储蓄卡(6288),交易成功,202611282200140000000003\t,/,/,")
            appendLine("2026-11-28 13:15:00,日用百货,某网店,shop@example.com,未付款订单,不计收支,99.00,/,交易关闭,202611282200140000000004\t,/,/,")
            appendLine("2026-11-28 14:00:00,交通出行,滴滴出行,didi@example.com,快车行程,支出,24.80,账户余额,支付成功,202611282200140000000005\t,/,/,")
        }
        val gb18030 = Charset.forName("GB18030")
        val csvBytes = csvText.toByteArray(gb18030)

        val docRaw = OfficialBillImporter.parseBytes(csvBytes, zoneId = shanghai)
        assertEquals(OfficialBillPlatform.ALIPAY, docRaw.platform)
        assertEquals(1, docRaw.skippedNonCompletedCount)
        assertEquals(4, docRaw.rows.size)

        val coffee = docRaw.rows[0]
        assertEquals(TxDirection.EXPENSE, coffee.direction)
        assertEquals(3250L, coffee.amountMinor)
        assertEquals("星巴克", coffee.merchant)
        assertEquals("美式咖啡,大杯", coffee.itemSummary)
        assertEquals("花呗", coffee.paymentMethod)
        assertEquals("202611282200140000000001", coffee.orderNo)
        assertEquals(
            ScreenBillParser.hashOrderId(ScreenBillParser.PKG_ALIPAY, "202611282200140000000001"),
            coffee.externalId
        )
        assertFalse("Counterparty email must never leak into summary", coffee.sanitizedSummaryLine.contains("starbucks@example.com"))

        val refund = docRaw.rows[1]
        assertEquals(TxDirection.REFUND, refund.direction)
        assertEquals(3250L, refund.amountMinor)

        val yuebao = docRaw.rows[2]
        assertEquals(TxDirection.INTERNAL_TRANSFER, yuebao.direction)
        assertEquals(100000L, yuebao.amountMinor)

        val didi = docRaw.rows[3]
        assertEquals(TxDirection.EXPENSE, didi.direction)
        assertEquals("支付宝余额", didi.paymentMethod)

        val aesZip = buildEncryptedZip(
            entryName = "alipay_record_20261129.csv",
            entryBytes = csvBytes,
            password = "654321".toCharArray(),
            method = EncryptionMethod.AES
        )
        assertThrows(BillPasswordRequiredException::class.java) {
            OfficialBillImporter.parseBytes(aesZip, password = null, zoneId = shanghai)
        }
        assertThrows(BillWrongPasswordException::class.java) {
            OfficialBillImporter.parseBytes(aesZip, password = "111111".toCharArray(), zoneId = shanghai)
        }
        val docFromZip = OfficialBillImporter.parseBytes(aesZip, password = "654321".toCharArray(), zoneId = shanghai)
        assertEquals(4, docFromZip.rows.size)
        assertEquals("星巴克", docFromZip.rows[0].merchant)
    }

    @Test
    fun freeTextInternalKeywordsNeverAutoIgnoreStructuredExpenseAndFlagNeedsReviewInstead() {
        val csv = buildString {
            appendLine("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注")
            // Free-text item mentions 余额宝, but structured 收/支 is 支出 and 交易类型 is 商户消费 -> must stay EXPENSE + NEEDS_REVIEW!
            appendLine("2026-11-28 10:00:00,商户消费,极客学院,余额宝理财课程,支出,¥199.00,零钱,支付成功,42000024112800000101,M201,/")
            // Free-text remark mentions 信用卡还款, but structured 收/支 is 支出 -> must stay EXPENSE + NEEDS_REVIEW!
            appendLine("2026-11-28 10:05:00,商户消费,书店,个人理财书,支出,¥49.00,零钱,支付成功,42000024112800000102,M202,信用卡还款攻略")
            // Genuine trusted structured 交易类型="信用卡还款" -> auto INTERNAL_TRANSFER
            appendLine("2026-11-28 10:10:00,信用卡还款,招商银行信用卡,/,支出,¥1500.00,零钱,已还款,42000024112800000103,M203,/")
            // Genuine self-transfer matching profile.realName -> auto INTERNAL_TRANSFER
            appendLine("2026-11-28 10:15:00,转账,林晓明,自转,支出,¥500.00,零钱,已收钱,42000024112800000104,M204,/")
        }.toByteArray(Charsets.UTF_8)

        val profile = UserProfile(realName = "林晓明", aliases = listOf("小明"))
        val doc = OfficialBillImporter.parseBytes(csv, zoneId = shanghai, profile = profile)
        assertEquals(4, doc.rows.size)

        val course = doc.rows[0]
        assertEquals(TxDirection.EXPENSE, course.direction)
        assertEquals(19900L, course.amountMinor)
        assertNotNull("Free-text conflict with structured 支出 must flag NEEDS_REVIEW", course.needsReviewReason)

        val book = doc.rows[1]
        assertEquals(TxDirection.EXPENSE, book.direction)
        assertEquals(4900L, book.amountMinor)
        assertNotNull(book.needsReviewReason)

        val cardRepay = doc.rows[2]
        assertEquals(TxDirection.INTERNAL_TRANSFER, cardRepay.direction)
        assertNull(cardRepay.needsReviewReason)

        val selfTx = doc.rows[3]
        assertEquals(TxDirection.INTERNAL_TRANSFER, selfTx.direction)
        assertNull(selfTx.needsReviewReason)
    }

    @Test
    fun alipayRefundDirectionPaidClosedUnpaidClosedAndPartialRefundAreAccurate() {
        val csv = buildString {
            appendLine("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注,")
            // Case 1: Normal original payment (¥50.00)
            appendLine("2026-11-28 09:00:00,餐饮美食,肯德基,kfc@a.com,早餐套餐,支出,50.00,花呗,交易成功,2026112800000000000001,M-KFC1,/,")
            // Case 2: Paid order later fully refunded -> original row marked 交易关闭+支出+花呗 WITH matching standalone refund row -> 100.00 expense + 100.00 refund = net 0
            appendLine("2026-11-28 10:00:00,服饰装扮,优衣库,uq@a.com,外套,支出,100.00,花呗,交易关闭,2026112800000000000002,M-UQ1,/,")
            appendLine("2026-11-28 10:30:00,退款,优衣库,uq@a.com,退款-外套,不计收支,100.00,花呗,退款成功,2026112800000000000002_ref1,M-UQ1,/,")
            // Case 3a: Unpaid closed order (不计收支, no payment method) -> skipped
            appendLine("2026-11-28 11:00:00,日用百货,某网店,s@a.com,未付订单A,不计收支,88.00,/,交易关闭,2026112800000000000003,M-UNP1,/,")
            // Case 3b: Unpaid closed order EVEN WITH 支出 + pre-selected 花呗, but NO matching refund row -> MUST be skipped (no phantom expense!)
            appendLine("2026-11-28 11:05:00,日用百货,某网店,s@a.com,未付订单B,支出,77.00,花呗,交易关闭,2026112800000000000004,M-UNP2,/,")
            // Case 3c: Cross-order isolation! Same store/item/amount/paymentMethod (优衣库 外套 100.00 花呗) as Case 2,
            //          but DIFFERENT order ID (unpaid closed retry) -> Case 2's refund MUST NOT corroborate Case 3c!
            appendLine("2026-11-28 09:58:00,服饰装扮,优衣库,uq@a.com,外套,支出,100.00,花呗,交易关闭,2026112800000000000099,M-UQ-UNPAID,/,")
            // Case 3d: Even if merchant retried with the SAME merchantOrderNo M-UQ1, refund orderNo 2026...0002_ref1
            //          explicitly identifies 2026...0002 and MUST NOT corroborate unpaid attempt 2026...0098!
            appendLine("2026-11-28 09:59:00,服饰装扮,优衣库,uq@a.com,外套,支出,100.00,花呗,交易关闭,2026112800000000000098,M-UQ1,/,")
            // Case 3e: SAME merchantOrderNo (M-RETRY) + DIFFERENT PLAIN platform orderNo (no underscore on refund)!
            //          Attempt A (...0097) unpaid closed MUST NOT be corroborated by Attempt B (...0096)'s plain-orderNo refund!
            appendLine("2026-11-28 10:40:00,服饰装扮,优衣库,uq@a.com,围巾,支出,60.00,花呗,交易关闭,2026112800000000000097,M-RETRY,/,")
            appendLine("2026-11-28 10:41:00,服饰装扮,优衣库,uq@a.com,围巾,支出,60.00,花呗,交易关闭,2026112800000000000096,M-RETRY,/,")
            appendLine("2026-11-28 10:50:00,退款,优衣库,uq@a.com,退款-围巾,不计收支,60.00,花呗,退款成功,2026112800000000000096,M-RETRY,/,")
            // Case 4: Partial refund -> original 120.00 支出 (交易成功) + separate 35.00 refund row -> gross 120.00, refund 35.00, net 85.00
            appendLine("2026-11-28 12:00:00,日用百货,天猫超市,tm@a.com,生鲜组合,支出,120.00,余额,交易成功,2026112800000000000005,M-TM1,/,")
            appendLine("2026-11-28 13:00:00,退款,天猫超市,tm@a.com,退款-生鲜组合,不计收支,35.00,余额,退款成功,2026112800000000000005_ref1,M-TM1,/,")
            // Case 5: Original 支出 row stamped 退款成功 paired with a separate refund row (reusing same orderNo!) -> MUST produce 1 EXPENSE + 1 REFUND, NOT 2 REFUNDS!
            appendLine("2026-11-28 14:00:00,餐饮美食,奶茶店,tea@a.com,奶茶,支出,20.00,花呗,退款成功,2026112800000000000006,M-TEA1,/,")
            appendLine("2026-11-28 14:10:00,退款,奶茶店,tea@a.com,退款-奶茶,不计收支,20.00,花呗,退款成功,2026112800000000000006,M-TEA1,/,")
        }.toByteArray(Charsets.UTF_8)

        val doc = OfficialBillImporter.parseBytes(csv, zoneId = shanghai)
        assertEquals(5, doc.skippedNonCompletedCount) // Case 3a + 3b + 3c + 3d + 3e(Attempt A) all skipped!
        assertEquals(9, doc.rows.size)

        val expenses = doc.rows.filter { it.direction == TxDirection.EXPENSE }
        val refunds = doc.rows.filter { it.direction == TxDirection.REFUND }
        assertEquals(5, expenses.size) // KFC 50 + UQ 100 + UQ retry-B 60 + Tmall 120 + Tea 20 (NOT retry-A!)
        assertEquals(4, refunds.size)  // UQ 100 + UQ retry-B 60 + Tmall 35 + Tea 20
        // Gross expense = 50 + 100 + 60 + 120 + 20 = 350.00 (35000 minor) — retry-A (60.00) contributed 0!
        assertEquals(35000L, expenses.sumOf { it.amountMinor })
        // Gross refund = 100 + 60 + 35 + 20 = 215.00 (21500 minor)
        assertEquals(21500L, refunds.sumOf { it.amountMinor })
        // Net = 135.00 (50.00 KFC + 85.00 Tmall partial)
        assertEquals(13500L, expenses.sumOf { it.amountMinor } - refunds.sumOf { it.amountMinor })
        // Case 5 duplicate-orderNo refund uses canonical scr_ref_ event ID matching ScreenBillParser!
        val teaExp = expenses.first { it.merchant == "奶茶店" }
        val teaRef = refunds.first { it.merchant == "奶茶店" }
        val tTeaRef = ScreenBillParser.parseDateTimeMs("2026-11-28 14:10:00", shanghai)!!
        assertEquals(ScreenBillParser.hashOrderId(ScreenBillParser.PKG_ALIPAY, "2026112800000000000006"), teaExp.externalId)
        assertEquals(ScreenBillParser.hashRefundOrderId(ScreenBillParser.PKG_ALIPAY, "2026112800000000000006", 2000L, tTeaRef), teaRef.externalId)
        assertNotEquals(teaExp.externalId, teaRef.externalId)
    }

    @Test
    fun cumulativeDecompressionBudgetRejectsMultiSheetXlsxAndSkippedEntryBombs() {
        // 1. Multi-sheet XLSX bomb: 5 sheets x 10MB of repeated whitespace/tags compresses to < 100KB,
        //    yet total decompressed size (50MB) exceeds the 32MB cumulative production budget!
        val bigFiller = " ".repeat(10 * 1024 * 1024)
        val multiSheetBomb = ByteArrayOutputStream().apply {
            JdkZipOutputStream(this).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("[Content_Types].xml", """<?xml version="1.0"?><Types/>""")
                put("xl/workbook.xml", """<?xml version="1.0"?><workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S1" sheetId="1" r:id="rId1"/></sheets></workbook>""")
                put("xl/_rels/workbook.xml.rels", """<?xml version="1.0"?><Relationships><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>""")
                for (s in 1..5) {
                    put("xl/worksheets/sheet$s.xml", """<?xml version="1.0"?><worksheet><sheetData><!--$bigFiller--></sheetData></worksheet>""")
                }
            }
        }.toByteArray()
        assertTrue("Compressed bomb must stay well below 20MB file limit", multiSheetBomb.size < 2 * 1024 * 1024)
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytes(multiSheetBomb, zoneId = shanghai)
        }

        // 2. Outer ZIP skipped-entry bomb (40MB junk.txt before bill.csv) must also trip the cumulative budget!
        val outerSkippedBomb = ByteArrayOutputStream().apply {
            JdkZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("junk_bomb.txt"))
                val chunk = ByteArray(1024 * 1024) { 'A'.code.toByte() }
                repeat(40) { zos.write(chunk) }
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("bill.csv"))
                zos.write("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        assertTrue(outerSkippedBomb.size < 2 * 1024 * 1024)
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytes(outerSkippedBomb, zoneId = shanghai)
        }

        // 3. Crafted non-empty directory entry in outer ZIP AND in XLSX must be rejected immediately!
        val nonEmptyOuterDirZip = ByteArrayOutputStream().apply {
            JdkZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("evil_dir/"))
                zos.write("hidden-payload".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("bill.csv"))
                zos.write("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytes(nonEmptyOuterDirZip, zoneId = shanghai)
        }

        val nonEmptyXlsxDir = ByteArrayOutputStream().apply {
            JdkZipOutputStream(this).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("[Content_Types].xml", """<?xml version="1.0"?><Types/>""")
                put("xl/workbook.xml", """<?xml version="1.0"?><workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S1" sheetId="1" r:id="rId1"/></sheets></workbook>""")
                put("xl/_rels/workbook.xml.rels", """<?xml version="1.0"?><Relationships><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>""")
                put("xl/dir_bomb/", "non-empty-directory-payload")
                put("xl/worksheets/sheet1.xml", """<?xml version="1.0"?><worksheet><sheetData/></worksheet>""")
            }
        }.toByteArray()
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytes(nonEmptyXlsxDir, zoneId = shanghai)
        }
    }

    @Test
    fun exceedingRowLimitFailsExplicitlyBeforeReturningPartialBillForBothCsvAndXlsx() {
        // Preamble rows (5 lines) + 4 data rows with maxRows = 3 -> MUST throw BillImportException!
        val csv = buildString {
            appendLine("微信支付账单明细")
            appendLine("导出说明1")
            appendLine("导出说明2")
            appendLine("----------------------")
            appendLine("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注")
            for (i in 1..4) {
                appendLine("2026-11-28 10:0$i:00,商户消费,瑞幸咖啡,咖啡$i,支出,¥19.90,零钱,支付成功,4200002411280000900$i,M$i,/")
            }
        }.toByteArray(Charsets.UTF_8)

        // Exactly 4 data rows allowed even though total lines = 9 (preamble doesn't steal data row quota!)
        val okDoc = OfficialBillImporter.parseBytesWithLimits(csv, zoneId = shanghai, maxRows = 4)
        assertEquals(4, okDoc.rows.size)

        // With maxRows = 3, 4 data rows MUST fail loudly instead of silently importing 3 rows!
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytesWithLimits(csv, zoneId = shanghai, maxRows = 3)
        }

        // Same explicit failure for XLSX when rows exceed maxRows
        val xlsxBytes = buildWeChatSampleXlsx() // 7 data rows (5 valid + 2 non-completed)
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytesWithLimits(xlsxBytes, zoneId = shanghai, maxRows = 3)
        }
    }

    @Test
    fun xxeExternalEntityAndInternalBillionLaughsDtdInXlsxAreRejectedDeterministically() {
        fun buildXlsxWithSheetXml(sheetXml: String): ByteArray {
            val baos = ByteArrayOutputStream()
            JdkZipOutputStream(baos).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("[Content_Types].xml", """<?xml version="1.0"?><Types/>""")
                put("xl/workbook.xml", """<?xml version="1.0"?><workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S1" sheetId="1" r:id="rId1"/></sheets></workbook>""")
                put("xl/_rels/workbook.xml.rels", """<?xml version="1.0"?><Relationships><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>""")
                put("xl/worksheets/sheet1.xml", sheetXml)
            }
            return baos.toByteArray()
        }

        val xxeXlsx = buildXlsxWithSheetXml(
            """<?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE worksheet [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>&xxe;</t></is></c></row></sheetData></worksheet>"""
        )
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytes(xxeXlsx, zoneId = shanghai)
        }

        val billionLaughsXlsx = buildXlsxWithSheetXml(
            """<?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE lolz [
              <!ENTITY lol "lol">
              <!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">
            ]>
            <worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>&lol2;</t></is></c></row></sheetData></worksheet>"""
        )
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.parseBytes(billionLaughsXlsx, zoneId = shanghai)
        }

        // UTF-16LE (BOM-less) DTD smuggling & disallowed non-Unicode encoding declaration must both be rejected!
        val utf16LeNoBomDtd = """<?xml version="1.0" encoding="UTF-16LE"?><!DOCTYPE a [<!ENTITY b "x">]><worksheet/>"""
            .toByteArray(Charsets.UTF_16LE)
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.decodeAndValidateSafeXmlText(utf16LeNoBomDtd)
        }
        val disallowedEncodingDecl = """<?xml version="1.0" encoding="ISO-8859-1"?><worksheet/>"""
            .toByteArray(Charsets.UTF_8)
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.decodeAndValidateSafeXmlText(disallowedEncodingDecl)
        }
        // Endianness mismatch (UTF-16LE bytes declaring UTF-16BE) must also be rejected!
        val endianMismatch = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            """<?xml version="1.0" encoding="UTF-16BE"?><worksheet/>""".toByteArray(Charsets.UTF_16LE)
        assertThrows(BillImportException::class.java) {
            OfficialBillImporter.decodeAndValidateSafeXmlText(endianMismatch)
        }
        // Valid UTF-16LE (with BOM) XML without DTD decodes cleanly via the exact same unified decoder
        val validUtf16WithBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            """<?xml version="1.0" encoding="UTF-16"?><worksheet/>""".toByteArray(Charsets.UTF_16LE)
        assertTrue(OfficialBillImporter.decodeAndValidateSafeXmlText(validUtf16WithBom).contains("<worksheet/>"))
    }

    @Test
    fun csvExporterProducesUtf8BomAndNeutralizesFormulaAndControlCharInjection() {
        val t0 = ScreenBillParser.parseDateTimeMs("2026-11-28 20:40:34", shanghai)!!
        val normalTx = Transaction(
            id = "tx-1",
            occurredAtMs = t0,
            direction = TxDirection.EXPENSE,
            amountMinor = 1990L,
            merchant = "=CMD|'/C calc'!A0",
            itemSummary = "生椰拿铁,\"大杯\"",
            category = "餐饮",
            paymentMethod = "微信零钱",
            sourceChannels = listOf("微信", "招商银行"),
            mergedNotifications = 2,
            status = TxStatus.RECORDED,
            aiReasoning = "+SUM(A1:A2) 正常判定"
        )
        val revertedTx = normalTx.copy(id = "tx-reverted", status = TxStatus.REVERTED)

        val bytes = LedgerCsvExporter.exportToCsvBytes(listOf(normalTx, revertedTx), zoneId = shanghai)
        assertTrue(bytes.size > 3)
        assertEquals(0xEF.toByte(), bytes[0])
        assertEquals(0xBB.toByte(), bytes[1])
        assertEquals(0xBF.toByte(), bytes[2])

        val csv = String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        val lines = csv.trimEnd().split("\r\n")
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("交易时间,收支类型,状态,金额,币种,商户"))
        assertTrue("Formula merchant must be neutralized with leading apostrophe", lines[1].contains("'=CMD|'/C calc'!A0"))
        assertTrue("Formula reasoning must be neutralized", lines[1].contains("'+SUM(A1:A2) 正常判定"))
        assertTrue("Quoted item with comma and quotes must be RFC-4180 escaped", lines[1].contains("\"生椰拿铁,\"\"大杯\"\"\""))
        assertTrue("Amount column must remain clean numeric decimal", lines[1].contains(",19.90,CNY,"))

        // Empty, whitespace-only, leading control characters (\n, \r, \t) and leading-space formulas
        assertEquals("", LedgerCsvExporter.escapeTextCell(""))
        assertEquals("   ", LedgerCsvExporter.escapeTextCell("   "))
        assertEquals("\"'\\n=1+1\"".replace("\\n", "\n"), LedgerCsvExporter.escapeTextCell("\n=1+1"))
        assertTrue(LedgerCsvExporter.escapeTextCell("\nnormal").startsWith("\"'"))
        assertTrue(LedgerCsvExporter.escapeTextCell("\t=SUM(A1)").startsWith("'"))
        assertTrue(LedgerCsvExporter.escapeTextCell("\r+1").startsWith("\"'"))
        assertEquals("\"'  =HYPERLINK(\"\"http://x\"\")\"", LedgerCsvExporter.escapeTextCell("  =HYPERLINK(\"http://x\")"))
    }

    companion object {
        fun buildWeChatSampleXlsx(): ByteArray {
            val sharedStrings = listOf(
                "微信支付账单明细",
                "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注",
                "2026-11-28 09:15:00", "商户消费", "瑞幸咖啡", "生椰拿铁", "支出", "¥19.90", "零钱", "支付成功", "42000024112800000001\t", "M1001", "/",
                "2026-11-28 12:30:00", "群收款", "王凯", "团队聚餐AA", "收入", "¥35.00", "/", "已存入零钱", "42000024112800000002\t", "/", "/",
                "2026-11-28 14:00:00", "商户消费", "美团外卖", "午餐", "支出", "¥38.00", "零钱", "已全额退款", "42000024112800000003\t", "M1003", "/",
                "2026-11-28 14:20:00", "商户消费-退款", "美团外卖", "午餐", "收入", "¥38.00", "零钱", "已全额退款", "50300024112800000004\t", "M1003", "/",
                "2026-11-28 16:00:00", "零钱提现", "/", "/", "/", "¥500.00", "零钱", "提现已到账", "42000024112800000005\t", "/", "服务费¥0.50",
                "2026-11-28 17:00:00", "微信红包", "好友甲", "/", "收入", "¥10.00", "/", "对方已退还", "42000024112800000006\t", "/", "/",
                "2026-11-28 17:10:00", "商户消费", "某商户", "待付商品", "支出", "¥88.00", "/", "等待付款", "42000024112800000007\t", "/", "/"
            )
            val idx = sharedStrings.withIndex().associate { it.value to it.index }

            val ssXml = buildString {
                append("""<?xml version="1.0" encoding="UTF-8"?>""")
                append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${sharedStrings.size}" uniqueCount="${sharedStrings.size}">""")
                for (s in sharedStrings) {
                    val escaped = xmlEscape(s)
                    if (s == "瑞幸咖啡") {
                        append("<si><r><t>瑞幸</t></r><r><t>咖啡</t></r><rPh sb=\"0\" eb=\"2\"><t>ruixing</t></rPh></si>")
                    } else {
                        append("<si><t>$escaped</t></si>")
                    }
                }
                append("</sst>")
            }

            fun rowXml(rowNum: Int, cells: List<String>): String = buildString {
                append("<row r=\"$rowNum\">")
                cells.forEachIndexed { cIdx, v ->
                    val colLetter = ('A' + cIdx)
                    val sIdx = idx[v]
                    if (sIdx != null) {
                        append("<c r=\"$colLetter$rowNum\" t=\"s\"><v>$sIdx</v></c>")
                    } else {
                        append("<c r=\"$colLetter$rowNum\" t=\"inlineStr\"><is><t>${xmlEscape(v)}</t></is></c>")
                    }
                }
                append("</row>")
            }

            val sheetXml = buildString {
                append("""<?xml version="1.0" encoding="UTF-8"?>""")
                append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
                append(rowXml(1, listOf("微信支付账单明细")))
                append(rowXml(17, listOf("交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注")))
                append(rowXml(18, listOf("2026-11-28 09:15:00", "商户消费", "瑞幸咖啡", "生椰拿铁", "支出", "¥19.90", "零钱", "支付成功", "42000024112800000001\t", "M1001", "/")))
                append(rowXml(19, listOf("2026-11-28 12:30:00", "群收款", "王凯", "团队聚餐AA", "收入", "¥35.00", "/", "已存入零钱", "42000024112800000002\t", "/", "/")))
                append(rowXml(20, listOf("2026-11-28 14:00:00", "商户消费", "美团外卖", "午餐", "支出", "¥38.00", "零钱", "已全额退款", "42000024112800000003\t", "M1003", "/")))
                append(rowXml(21, listOf("2026-11-28 14:20:00", "商户消费-退款", "美团外卖", "午餐", "收入", "¥38.00", "零钱", "已全额退款", "50300024112800000004\t", "M1003", "/")))
                append(rowXml(22, listOf("2026-11-28 16:00:00", "零钱提现", "/", "/", "/", "¥500.00", "零钱", "提现已到账", "42000024112800000005\t", "/", "服务费¥0.50")))
                append(rowXml(23, listOf("2026-11-28 17:00:00", "微信红包", "好友甲", "/", "收入", "¥10.00", "/", "对方已退还", "42000024112800000006\t", "/", "/")))
                append(rowXml(24, listOf("2026-11-28 17:10:00", "商户消费", "某商户", "待付商品", "支出", "¥88.00", "/", "等待付款", "42000024112800000007\t", "/", "/")))
                append("</sheetData></worksheet>")
            }

            val contentTypes = """<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"></Types>"""
            val workbookXml = """<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>"""
            val relsXml = """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>"""

            val baos = ByteArrayOutputStream()
            JdkZipOutputStream(baos).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("[Content_Types].xml", contentTypes)
                put("xl/workbook.xml", workbookXml)
                put("xl/_rels/workbook.xml.rels", relsXml)
                put("xl/sharedStrings.xml", ssXml)
                put("xl/worksheets/sheet1.xml", sheetXml)
            }
            return baos.toByteArray()
        }

        fun buildEncryptedZip(
            entryName: String,
            entryBytes: ByteArray,
            password: CharArray,
            method: EncryptionMethod,
            includeMacOsJunk: Boolean = false
        ): ByteArray {
            val baos = ByteArrayOutputStream()
            Zip4jOutputStream(baos, password).use { zos ->
                if (includeMacOsJunk) {
                    val junkParams = ZipParameters().apply {
                        fileNameInZip = "__MACOSX/._junk.xlsx"
                        isEncryptFiles = false
                    }
                    zos.putNextEntry(junkParams)
                    zos.write("junk".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                val params = ZipParameters().apply {
                    fileNameInZip = entryName
                    isEncryptFiles = true
                    encryptionMethod = method
                }
                zos.putNextEntry(params)
                zos.write(entryBytes)
                zos.closeEntry()
            }
            return baos.toByteArray()
        }

        private fun xmlEscape(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}

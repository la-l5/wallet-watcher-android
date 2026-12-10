package com.walletwatcher.app.core

import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.inputstream.ZipInputStream as Zip4jInputStream
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.ext.DefaultHandler2
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.zip.ZipInputStream as JdkZipInputStream
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToLong

enum class OfficialBillPlatform(val appPackage: String, val appName: String) {
    WECHAT(ScreenBillParser.PKG_WECHAT, "微信"),
    ALIPAY(ScreenBillParser.PKG_ALIPAY, "支付宝")
}

open class BillImportException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BillPasswordRequiredException(
    message: String = "该官方账单压缩包已加密，请输入解压密码"
) : BillImportException(message)

class BillWrongPasswordException(
    message: String = "解压密码错误，请核对后重试",
    cause: Throwable? = null
) : BillImportException(message, cause)

data class ParsedBillRow(
    val platform: OfficialBillPlatform,
    val occurredAtMs: Long,
    val direction: TxDirection,
    val amountMinor: Long,
    val currency: String = "CNY",
    val scale: Int = 2,
    val merchant: String,
    val itemSummary: String,
    val officialCategory: String = "",
    val tradeType: String = "",
    val paymentMethod: String = "",
    val statusText: String = "",
    val orderNo: String? = null,
    val merchantOrderNo: String? = null,
    val externalId: String,
    val screenCompatibleExternalId: String? = null,
    val shortFingerprint: String,
    val sanitizedSummaryLine: String,
    val needsReviewReason: String? = null
)

data class ParsedBillDocument(
    val platform: OfficialBillPlatform,
    val rows: List<ParsedBillRow>,
    val skippedNonCompletedCount: Int,
    val skippedMalformedCount: Int = 0,
    val skippedUnsupportedCurrencyCount: Int = 0
)

data class BillImportReport(
    val platformName: String,
    val totalRowsParsed: Int,
    val insertedCount: Int,
    val backfilledCount: Int,
    val skippedDuplicateCount: Int,
    val skippedNonCompletedCount: Int,
    val internalTransferCount: Int,
    val needsReviewCount: Int,
    val skippedMalformedCount: Int = 0,
    val skippedUnsupportedCurrencyCount: Int = 0
)

/**
 * Pure-Kotlin, offline-only parser for official WeChat Pay (.xlsx / .csv / encrypted .zip)
 * and Alipay (.csv / encrypted .zip) statement exports.
 * - Uses Zip4j (Apache-2.0) in-memory streaming for password-protected ZIP archives; passwords
 *   are strictly supplied by the user and never stored or read from notifications.
 * - Enforces a cumulative decompression budget across outer ZIP, XLSX probing, and inner XML
 *   entries, retaining only the single selected worksheet in memory.
 * - Rejects XML DOCTYPE / ENTITY declarations deterministically before SAX parsing (plus SAX
 *   features, LexicalHandler, DTDHandler, and fail-closed EntityResolver) across Android API 26-35.
 * - Fails explicitly before DB writes when row limits are exceeded rather than importing partial bills.
 */
object OfficialBillImporter {

    const val SOURCE_TYPE_OFFICIAL_BILL = "official_bill_import"
    const val MAX_IMPORT_FILE_BYTES = 20 * 1024 * 1024
    const val MAX_TOTAL_DECOMPRESSED_BYTES = 32 * 1024 * 1024
    private const val MAX_METADATA_XML_BYTES = 2 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 24
    private const val MAX_XLSX_ENTRIES = 128
    const val MAX_ROWS = 50_000
    private const val MAX_HEADER_PREAMBLE_ROWS = 80
    private const val MAX_COLS = 64

    private val GB18030: Charset = runCatching { Charset.forName("GB18030") }
        .getOrElse { Charset.forName("GBK") }

    private val UNSAFE_XML_DTD_REGEX = Regex("""<!\s*(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val XML_DECL_ENCODING_REGEX = Regex(
        """^\s*<\?xml\b[^>]*\bencoding\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ALLOWED_UTF8_DECL_ENCODINGS = setOf("UTF-8", "UTF8", "US-ASCII", "ASCII")
    private val ALLOWED_UTF16LE_DECL_ENCODINGS = setOf("UTF-16", "UTF-16LE")
    private val ALLOWED_UTF16BE_DECL_ENCODINGS = setOf("UTF-16", "UTF-16BE")

    private val NON_COMPLETED_STATUSES = listOf(
        "交易关闭", "已关闭", "等待付款", "待付款", "未付款", "未支付",
        "已取消", "支付失败", "付款失败", "交易失败", "退款失败",
        "已撤销", "已撤回", "已过期", "对方已退还"
    )

    // System-controlled WeChat 交易类型 values that reliably denote internal fund movements
    private val TRUSTED_WECHAT_INTERNAL_TRADE_TYPES = listOf(
        "零钱提现", "零钱充值", "转入零钱通", "零钱通转出", "零钱通转入",
        "信用卡还款", "理财通"
    )

    // Known own-wallet / credit-repayment counterparties for Alipay structured categories
    private val TRUSTED_ALIPAY_INTERNAL_CATEGORIES = setOf("投资理财", "账户存取", "信用借还")
    private val TRUSTED_INTERNAL_COUNTERPARTIES = listOf(
        "余额宝", "余利宝", "花呗", "蚂蚁花呗", "信用卡", "零钱通"
    )

    // Free-text cues: NEVER auto-ignore structured "支出"/"收入" rows; flag NEEDS_REVIEW on conflict instead
    private val FREE_TEXT_INTERNAL_CUES = listOf(
        "零钱提现", "零钱充值", "余额提现", "余额充值",
        "转入零钱通", "零钱通转出", "零钱通转入", "零钱通",
        "余额宝转入", "余额宝转出", "转入余额宝", "余额宝",
        "余利宝", "信用卡还款", "花呗还款", "还花呗", "白条还款", "还白条", "月付还款",
        "理财通", "基金申购", "基金赎回", "货币基金", "银证转账", "第三方存管"
    )

    private val AA_OFFSET_CUES = listOf(
        "aa", "聚餐", "分摊", "饭费", "餐费", "打车", "车费", "报销", "垫付"
    )

    internal class DecompressionBudget(val maxBytes: Int) {
        var consumedBytes: Long = 0L
            private set

        fun consume(delta: Int) {
            if (delta <= 0) return
            consumedBytes += delta.toLong()
            if (consumedBytes > maxBytes.toLong()) {
                val limitDesc = if (maxBytes >= 1024 * 1024) {
                    "${maxBytes / (1024 * 1024)}MB"
                } else {
                    "${maxBytes}B"
                }
                throw BillImportException("解压累计数据量超过安全上限（$limitDesc），已中止导入")
            }
        }
    }

    private class RowLimitSaxAbort(val maxRows: Int) : RuntimeException()
    private class UnsafeXmlSaxAbort : RuntimeException()

    fun parseBytes(
        bytes: ByteArray,
        password: CharArray? = null,
        fileNameHint: String = "",
        zoneId: ZoneId = ZoneId.systemDefault(),
        profile: UserProfile = UserProfile()
    ): ParsedBillDocument {
        return parseBytesWithLimits(
            bytes = bytes,
            password = password,
            fileNameHint = fileNameHint,
            zoneId = zoneId,
            profile = profile,
            maxTotalDecompressedBytes = MAX_TOTAL_DECOMPRESSED_BYTES,
            maxRows = MAX_ROWS
        )
    }

    internal fun parseBytesWithLimits(
        bytes: ByteArray,
        password: CharArray? = null,
        fileNameHint: String = "",
        zoneId: ZoneId = ZoneId.systemDefault(),
        profile: UserProfile = UserProfile(),
        maxTotalDecompressedBytes: Int = MAX_TOTAL_DECOMPRESSED_BYTES,
        maxRows: Int = MAX_ROWS
    ): ParsedBillDocument {
        if (bytes.isEmpty()) throw BillImportException("导入文件为空")
        if (bytes.size > MAX_IMPORT_FILE_BYTES) {
            throw BillImportException("账单文件超过安全大小上限（20MB）")
        }

        val budget = DecompressionBudget(maxTotalDecompressedBytes)
        val (payloadBytes, resolvedName, alreadyVerifiedXlsx) = unwrapArchiveIfNeeded(bytes, password, fileNameHint, budget)
        val isXlsx = alreadyVerifiedXlsx || isXlsxWorkbookBytes(payloadBytes, budget)
        val (rows, numericColsByRow) = if (isXlsx) {
            val table = parseXlsxTable(payloadBytes, budget, maxRows)
            table.rows to table.numericColsByRow
        } else {
            val text = decodeTextAutoCharset(payloadBytes)
            parseCsvRows(text, maxRows) to null
        }
        if (rows.isEmpty()) {
            throw BillImportException("未能从文件（${resolvedName.ifBlank { "账单文件" }}）读取到有效表格内容")
        }
        return parseTableRows(rows, zoneId, profile, maxRows, numericColsByRow)
    }

    private data class UnwrappedPayload(
        val payloadBytes: ByteArray,
        val resolvedName: String,
        val verifiedXlsx: Boolean
    )

    private fun unwrapArchiveIfNeeded(
        bytes: ByteArray,
        password: CharArray?,
        fileNameHint: String,
        budget: DecompressionBudget
    ): UnwrappedPayload {
        if (!hasZipMagic(bytes)) {
            return UnwrappedPayload(bytes, fileNameHint, verifiedXlsx = false)
        }
        if (isXlsxWorkbookBytes(bytes, budget)) {
            return UnwrappedPayload(bytes, fileNameHint, verifiedXlsx = true)
        }

        val hasPassword = password != null && password.isNotEmpty()
        var foundBillEntry: Pair<ByteArray, String>? = null
        var sawEncryptedEntry = false
        var scannedEntries = 0

        try {
            Zip4jInputStream(ByteArrayInputStream(bytes), if (hasPassword) password else null, GB18030).use { zis ->
                while (true) {
                    val header = zis.nextEntry ?: break
                    scannedEntries++
                    if (scannedEntries > MAX_ZIP_ENTRIES) {
                        throw BillImportException("压缩包内文件数量超过安全上限（$MAX_ZIP_ENTRIES）")
                    }
                    if (header.isEncrypted) {
                        sawEncryptedEntry = true
                        if (!hasPassword) {
                            throw BillPasswordRequiredException()
                        }
                    }
                    val rawName = header.fileName.orEmpty().replace('\\', '/')
                    if (header.isDirectory) {
                        verifyEmptyDirectoryEntryBounded(zis, budget)
                        continue
                    }
                    val isJunk = rawName.startsWith("__MACOSX/") || rawName.substringAfterLast('/').startsWith("._")
                    val lower = rawName.lowercase(Locale.US)
                    val isBillCandidate = !isJunk && (lower.endsWith(".xlsx") || lower.endsWith(".csv"))
                    if (!isBillCandidate) {
                        drainEntryBounded(zis, budget)
                        continue
                    }
                    val entryBytes = readBoundedBytes(zis, budget)
                    foundBillEntry = entryBytes to rawName
                    break
                }
            }
        } catch (e: BillImportException) {
            throw e
        } catch (e: ZipException) {
            if (!hasPassword) {
                if (sawEncryptedEntry || e.type == ZipException.Type.WRONG_PASSWORD ||
                    e.message.orEmpty().contains("password", ignoreCase = true) ||
                    e.message.orEmpty().contains("encrypt", ignoreCase = true)
                ) {
                    throw BillPasswordRequiredException()
                }
                throw BillImportException("压缩包读取失败：${e.message ?: "格式异常"}", e)
            }
            if (e.type == ZipException.Type.WRONG_PASSWORD ||
                e.type == ZipException.Type.CHECKSUM_MISMATCH ||
                sawEncryptedEntry
            ) {
                throw BillWrongPasswordException(cause = e)
            }
            throw BillImportException("压缩包解压失败：${e.message ?: "格式异常"}", e)
        } catch (e: IOException) {
            if (sawEncryptedEntry && !hasPassword) {
                throw BillPasswordRequiredException()
            }
            if (sawEncryptedEntry && hasPassword) {
                throw BillWrongPasswordException(cause = e)
            }
            throw BillImportException("读取压缩包失败：${e.message ?: e.javaClass.simpleName}", e)
        }

        val extracted = foundBillEntry
            ?: throw BillImportException("压缩包内未找到微信/支付宝账单文件（.xlsx 或 .csv）")

        val extractedLower = extracted.second.lowercase(Locale.US)
        if (extractedLower.endsWith(".xlsx")) {
            val validXlsx = isXlsxWorkbookBytes(extracted.first, budget)
            if (!validXlsx) {
                if (sawEncryptedEntry && hasPassword) {
                    throw BillWrongPasswordException()
                }
                throw BillImportException("解压出的 .xlsx 文件结构损坏或无法识别")
            }
            return UnwrappedPayload(extracted.first, extracted.second, verifiedXlsx = true)
        }
        return UnwrappedPayload(extracted.first, extracted.second, verifiedXlsx = false)
    }

    private fun hasZipMagic(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    private fun isXlsxWorkbookBytes(bytes: ByteArray, budget: DecompressionBudget): Boolean {
        if (!hasZipMagic(bytes)) return false
        var hasContentTypes = false
        var hasXlDir = false
        return try {
            JdkZipInputStream(ByteArrayInputStream(bytes), GB18030).use { zis ->
                var count = 0
                while (count < MAX_XLSX_ENTRIES) {
                    val entry = zis.nextEntry ?: break
                    count++
                    val name = entry.name.replace('\\', '/').removePrefix("/")
                    val lower = name.lowercase(Locale.US)
                    if (lower.endsWith(".xlsx") || lower.endsWith(".csv")) return@use false
                    if (name == "[Content_Types].xml") hasContentTypes = true
                    if (name.startsWith("xl/")) hasXlDir = true
                    if (hasContentTypes && hasXlDir) return@use true
                    if (entry.isDirectory) {
                        verifyEmptyDirectoryEntryBounded(zis, budget)
                    } else {
                        drainEntryBounded(zis, budget)
                    }
                }
                false
            }
        } catch (e: BillImportException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun readBoundedBytes(
        input: InputStream,
        budget: DecompressionBudget,
        entryMaxBytes: Int = budget.maxBytes
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var entryTotal = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            entryTotal += n
            budget.consume(n)
            if (entryTotal > entryMaxBytes) {
                throw BillImportException("单个账单条目解压后超过安全上限（${entryMaxBytes / (1024 * 1024)}MB）")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun drainEntryBounded(input: InputStream, budget: DecompressionBudget) {
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            budget.consume(n)
        }
    }

    private fun verifyEmptyDirectoryEntryBounded(input: InputStream, budget: DecompressionBudget) {
        val probe = ByteArray(64)
        val n = input.read(probe)
        if (n > 0) {
            budget.consume(n)
            throw BillImportException("检测到异常非空压缩目录条目，已拒绝导入")
        }
    }

    internal fun decodeTextAutoCharset(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val utf8Attempt = runCatching {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
        if (utf8Attempt != null) {
            return utf8Attempt.removePrefix("\uFEFF")
        }
        return String(bytes, GB18030).removePrefix("\uFEFF")
    }

    internal fun parseCsvRows(text: String, maxDataRows: Int = MAX_ROWS): List<List<String>> {
        val hardTableLimit = maxDataRows + MAX_HEADER_PREAMBLE_ROWS
        val rows = ArrayList<List<String>>()
        var currentRow = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val len = text.length

        fun commitRowIfNonEmpty() {
            if (currentRow.any { it.isNotEmpty() }) {
                if (rows.size >= hardTableLimit) {
                    throw BillImportException("账单行数超过单次安全上限（${maxDataRows} 行），为防漏导已中止导入；请按时间段拆分导出后再试")
                }
                rows.add(currentRow)
            }
            currentRow = ArrayList()
        }

        while (i < len) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && text[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        if (currentRow.size < MAX_COLS) {
                            currentRow.add(cleanCellValue(field.toString()))
                        }
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < len && text[i + 1] == '\n') i++
                        if (currentRow.size < MAX_COLS) {
                            currentRow.add(cleanCellValue(field.toString()))
                        }
                        field.setLength(0)
                        commitRowIfNonEmpty()
                    }
                    '\n' -> {
                        if (currentRow.size < MAX_COLS) {
                            currentRow.add(cleanCellValue(field.toString()))
                        }
                        field.setLength(0)
                        commitRowIfNonEmpty()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }

        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            if (currentRow.size < MAX_COLS) {
                currentRow.add(cleanCellValue(field.toString()))
            }
            commitRowIfNonEmpty()
        }
        return rows
    }

    private data class ParsedXlsxTable(
        val rows: List<List<String>>,
        val numericColsByRow: List<Set<Int>>
    )

    internal fun parseXlsxRows(
        xlsxBytes: ByteArray,
        budget: DecompressionBudget = DecompressionBudget(MAX_TOTAL_DECOMPRESSED_BYTES),
        maxDataRows: Int = MAX_ROWS
    ): List<List<String>> = parseXlsxTable(xlsxBytes, budget, maxDataRows).rows

    private fun parseXlsxTable(
        xlsxBytes: ByteArray,
        budget: DecompressionBudget = DecompressionBudget(MAX_TOTAL_DECOMPRESSED_BYTES),
        maxDataRows: Int = MAX_ROWS
    ): ParsedXlsxTable {
        var sharedStringsBytes: ByteArray? = null
        var workbookBytes: ByteArray? = null
        var workbookRelsBytes: ByteArray? = null
        var resolvedTargetSheetPath: String? = null
        var selectedSheetBytes: ByteArray? = null
        val availableSheetPaths = LinkedHashSet<String>()

        fun tryResolveTargetEarly() {
            if (resolvedTargetSheetPath == null && workbookBytes != null && workbookRelsBytes != null) {
                resolvedTargetSheetPath = resolveTargetSheetFromWorkbookXml(workbookBytes!!, workbookRelsBytes!!)
            }
        }

        // Pass 1: collect metadata, sharedStrings, and (when order permits) ONLY the single target worksheet.
        // Never retain multiple worksheets in memory; every skipped entry counts toward the cumulative budget.
        JdkZipInputStream(ByteArrayInputStream(xlsxBytes), Charsets.UTF_8).use { zis ->
            var count = 0
            while (true) {
                val entry = zis.nextEntry ?: break
                count++
                if (count > MAX_XLSX_ENTRIES) {
                    throw BillImportException("账单工作簿条目数超过安全上限（$MAX_XLSX_ENTRIES），已中止导入")
                }
                if (entry.isDirectory) {
                    verifyEmptyDirectoryEntryBounded(zis, budget)
                    continue
                }
                val name = entry.name.replace('\\', '/').removePrefix("/")
                when {
                    name.equals("xl/sharedStrings.xml", ignoreCase = true) -> {
                        sharedStringsBytes = readBoundedBytes(zis, budget)
                    }
                    name.equals("xl/workbook.xml", ignoreCase = true) -> {
                        workbookBytes = readBoundedBytes(zis, budget, MAX_METADATA_XML_BYTES)
                        tryResolveTargetEarly()
                    }
                    name.equals("xl/_rels/workbook.xml.rels", ignoreCase = true) -> {
                        workbookRelsBytes = readBoundedBytes(zis, budget, MAX_METADATA_XML_BYTES)
                        tryResolveTargetEarly()
                    }
                    name.startsWith("xl/worksheets/", ignoreCase = true) && name.endsWith(".xml", ignoreCase = true) -> {
                        availableSheetPaths.add(name)
                        val target = resolvedTargetSheetPath
                        if (selectedSheetBytes == null && target != null && name.equals(target, ignoreCase = true)) {
                            selectedSheetBytes = readBoundedBytes(zis, budget)
                        } else {
                            drainEntryBounded(zis, budget)
                        }
                    }
                    else -> {
                        drainEntryBounded(zis, budget)
                    }
                }
            }
        }

        val targetSheetPath = resolveFirstWorksheetPath(
            workbookBytes = workbookBytes,
            relsBytes = workbookRelsBytes,
            availableSheets = availableSheetPaths
        ) ?: throw BillImportException("未能从 .xlsx 文件中找到账单工作表")

        // Pass 2 (only needed if the target worksheet appeared BEFORE workbook.xml/rels in the ZIP):
        // extract ONLY targetSheetPath and stop immediately.
        if (selectedSheetBytes == null) {
            JdkZipInputStream(ByteArrayInputStream(xlsxBytes), Charsets.UTF_8).use { zis ->
                var count = 0
                while (true) {
                    val entry = zis.nextEntry ?: break
                    count++
                    if (count > MAX_XLSX_ENTRIES) {
                        throw BillImportException("账单工作簿条目数超过安全上限（$MAX_XLSX_ENTRIES），已中止导入")
                    }
                    if (entry.isDirectory) {
                        verifyEmptyDirectoryEntryBounded(zis, budget)
                        continue
                    }
                    val name = entry.name.replace('\\', '/').removePrefix("/")
                    if (name.equals(targetSheetPath, ignoreCase = true)) {
                        selectedSheetBytes = readBoundedBytes(zis, budget)
                        break
                    } else {
                        drainEntryBounded(zis, budget)
                    }
                }
            }
        }

        val sheetBytes = selectedSheetBytes
            ?: throw BillImportException("未能读取 .xlsx 工作表数据")
        val sharedStrings = sharedStringsBytes?.let { parseSharedStringsXml(it) } ?: emptyList()
        return parseWorksheetXml(sheetBytes, sharedStrings, maxDataRows)
    }

    internal fun decodeAndValidateSafeXmlText(xmlBytes: ByteArray): String {
        val (charset, offset) = when {
            xmlBytes.size >= 2 && xmlBytes[0] == 0xFE.toByte() && xmlBytes[1] == 0xFF.toByte() ->
                Charsets.UTF_16BE to 2
            xmlBytes.size >= 2 && xmlBytes[0] == 0xFF.toByte() && xmlBytes[1] == 0xFE.toByte() ->
                Charsets.UTF_16LE to 2
            xmlBytes.size >= 3 && xmlBytes[0] == 0xEF.toByte() && xmlBytes[1] == 0xBB.toByte() && xmlBytes[2] == 0xBF.toByte() ->
                Charsets.UTF_8 to 3
            xmlBytes.size >= 4 && xmlBytes[0] == 0x00.toByte() && xmlBytes[1] == 0x3C.toByte() && xmlBytes[2] == 0x00.toByte() ->
                Charsets.UTF_16BE to 0
            xmlBytes.size >= 4 && xmlBytes[0] == 0x3C.toByte() && xmlBytes[1] == 0x00.toByte() && xmlBytes[3] == 0x00.toByte() ->
                Charsets.UTF_16LE to 0
            else -> Charsets.UTF_8 to 0
        }

        val xmlText = try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(xmlBytes, offset, xmlBytes.size - offset)).toString()
        } catch (e: Exception) {
            throw BillImportException("不支持的 XML 字符编码或内容损坏，已拒绝解析", e)
        }

        if (xmlText.indexOf('\u0000') >= 0) {
            throw BillImportException("XML 内容含非法空字节或不受支持的编码，已拒绝解析")
        }

        val declEncoding = XML_DECL_ENCODING_REGEX.find(xmlText)?.groupValues?.getOrNull(1)?.trim()?.uppercase(Locale.US)
        if (declEncoding != null) {
            val allowed = when (charset) {
                Charsets.UTF_16LE -> ALLOWED_UTF16LE_DECL_ENCODINGS
                Charsets.UTF_16BE -> ALLOWED_UTF16BE_DECL_ENCODINGS
                else -> ALLOWED_UTF8_DECL_ENCODINGS
            }
            if (declEncoding !in allowed) {
                throw BillImportException("不支持的 XML 声明编码（$declEncoding），已拒绝解析")
            }
        }

        if (UNSAFE_XML_DTD_REGEX.containsMatchIn(xmlText)) {
            throw BillImportException("检测到不安全的 XML DTD/实体声明，已拒绝解析")
        }
        return xmlText
    }

    private open class SafeXmlHandler : DefaultHandler2() {
        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw UnsafeXmlSaxAbort()
        }

        override fun notationDecl(name: String?, publicId: String?, systemId: String?) {
            throw UnsafeXmlSaxAbort()
        }

        override fun unparsedEntityDecl(name: String?, publicId: String?, systemId: String?, notationName: String?) {
            throw UnsafeXmlSaxAbort()
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
            throw UnsafeXmlSaxAbort()
        }

        override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource {
            throw UnsafeXmlSaxAbort()
        }
    }

    private fun parseXmlSafely(xmlBytes: ByteArray, handler: SafeXmlHandler) {
        // Layer 1: Decode once with strict allowed Unicode encodings and deterministically reject
        // DOCTYPE / ENTITY declarations. Feed the EXACT same decoded Char stream via StringReader
        // to SAX so no parser-vs-prescanner encoding differential can exist on Android API 26-35.
        val xmlText = decodeAndValidateSafeXmlText(xmlBytes)

        // Layer 2: Hardened SAXParserFactory + LexicalHandler + DTDHandler + fail-closed EntityResolver
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }

        val parser = factory.newSAXParser()
        val reader = parser.xmlReader
        reader.contentHandler = handler
        reader.dtdHandler = handler
        reader.entityResolver = handler
        runCatching { reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler) }

        try {
            reader.parse(InputSource(StringReader(xmlText)))
        } catch (_: UnsafeXmlSaxAbort) {
            throw BillImportException("检测到不安全的 XML DTD/实体声明，已拒绝解析")
        } catch (e: RowLimitSaxAbort) {
            throw BillImportException("账单行数超过单次安全上限（${e.maxRows} 行），为防漏导已中止导入；请按时间段拆分导出后再试")
        } catch (e: BillImportException) {
            throw e
        } catch (e: Exception) {
            if (e.cause is UnsafeXmlSaxAbort ||
                e.message.orEmpty().contains("DOCTYPE", ignoreCase = true) ||
                e.message.orEmpty().contains("entity", ignoreCase = true)
            ) {
                throw BillImportException("检测到不安全的 XML DTD/实体声明，已拒绝解析", e)
            }
            throw BillImportException("解析 .xlsx XML 内容失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun parseSharedStringsXml(xmlBytes: ByteArray): List<String> {
        val strings = ArrayList<String>(256)
        parseXmlSafely(xmlBytes, object : SafeXmlHandler() {
            private var inSi = false
            private var inRPh = false
            private var inT = false
            private val buf = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = qName?.substringAfter(':') ?: return
                when (tag) {
                    "si" -> {
                        inSi = true
                        inRPh = false
                        buf.setLength(0)
                    }
                    "rPh" -> if (inSi) inRPh = true
                    "t" -> if (inSi && !inRPh) inT = true
                }
            }

            override fun characters(ch: CharArray?, start: Int, length: Int) {
                if (inSi && !inRPh && inT && ch != null) {
                    buf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = qName?.substringAfter(':') ?: return
                when (tag) {
                    "t" -> inT = false
                    "rPh" -> inRPh = false
                    "si" -> {
                        inSi = false
                        inRPh = false
                        strings.add(buf.toString())
                    }
                }
            }
        })
        return strings
    }

    private fun resolveTargetSheetFromWorkbookXml(workbookBytes: ByteArray, relsBytes: ByteArray): String? {
        var firstRid: String? = null
        parseXmlSafely(workbookBytes, object : SafeXmlHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = qName?.substringAfter(':')
                if (tag == "sheet" && firstRid == null && attributes != null) {
                    firstRid = attributes.getValue("r:id") ?: attributes.getValue("id")
                }
            }
        })
        if (firstRid.isNullOrBlank()) return null

        var target: String? = null
        parseXmlSafely(relsBytes, object : SafeXmlHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = qName?.substringAfter(':')
                if (tag == "Relationship" && attributes != null && attributes.getValue("Id") == firstRid) {
                    target = attributes.getValue("Target")
                }
            }
        })
        if (target.isNullOrBlank()) return null
        val normalized = target!!.replace('\\', '/').removePrefix("/")
        return if (normalized.startsWith("xl/", ignoreCase = true)) normalized else "xl/$normalized"
    }

    private fun resolveFirstWorksheetPath(
        workbookBytes: ByteArray?,
        relsBytes: ByteArray?,
        availableSheets: Set<String>
    ): String? {
        if (workbookBytes != null && relsBytes != null) {
            val fullPath = resolveTargetSheetFromWorkbookXml(workbookBytes, relsBytes)
            if (!fullPath.isNullOrBlank()) {
                availableSheets.firstOrNull { it.equals(fullPath, ignoreCase = true) }?.let { return it }
            }
        }
        return availableSheets.firstOrNull { it.equals("xl/worksheets/sheet1.xml", ignoreCase = true) }
            ?: availableSheets.sorted().firstOrNull()
    }

    private fun parseWorksheetXml(
        sheetBytes: ByteArray,
        sharedStrings: List<String>,
        maxDataRows: Int = MAX_ROWS
    ): ParsedXlsxTable {
        val hardTableLimit = maxDataRows + MAX_HEADER_PREAMBLE_ROWS
        val rows = ArrayList<List<String>>()
        val numericColsByRow = ArrayList<Set<Int>>()
        parseXmlSafely(sheetBytes, object : SafeXmlHandler() {
            private var inRow = false
            private var currentRow = ArrayList<String>()
            private var currentNumericCols = HashSet<Int>()
            private var nextColIdx = 0
            private var curColIdx = 0
            private var cellType = ""
            private var inV = false
            private var inIs = false
            private var inT = false
            private val vBuf = StringBuilder()
            private val isBuf = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = qName?.substringAfter(':') ?: return
                when (tag) {
                    "row" -> {
                        inRow = true
                        currentRow = ArrayList()
                        currentNumericCols = HashSet()
                        nextColIdx = 0
                    }
                    "c" -> if (inRow) {
                        val ref = attributes?.getValue("r")
                        curColIdx = ref?.let { columnRefToIndex(it) } ?: nextColIdx
                        cellType = attributes?.getValue("t").orEmpty()
                        vBuf.setLength(0)
                        isBuf.setLength(0)
                        inV = false
                        inIs = false
                        inT = false
                    }
                    "v" -> if (inRow) inV = true
                    "is" -> if (inRow) inIs = true
                    "t" -> if (inRow && inIs) inT = true
                }
            }

            override fun characters(ch: CharArray?, start: Int, length: Int) {
                if (!inRow || ch == null) return
                if (inV) vBuf.append(ch, start, length)
                if (inIs && inT) isBuf.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val tag = qName?.substringAfter(':') ?: return
                when (tag) {
                    "v" -> inV = false
                    "t" -> inT = false
                    "is" -> inIs = false
                    "c" -> if (inRow && curColIdx in 0 until MAX_COLS) {
                        val rawVal = when (cellType) {
                            "s" -> {
                                val idx = vBuf.toString().trim().toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                            }
                            "inlineStr" -> isBuf.toString()
                            else -> vBuf.toString()
                        }
                        val cleaned = cleanCellValue(rawVal)
                        while (currentRow.size <= curColIdx) currentRow.add("")
                        currentRow[curColIdx] = cleaned
                        if ((cellType.isEmpty() || cellType == "n") && cleaned.isNotEmpty()) {
                            currentNumericCols.add(curColIdx)
                        }
                        nextColIdx = curColIdx + 1
                    }
                    "row" -> if (inRow) {
                        inRow = false
                        while (currentRow.isNotEmpty() && currentRow.last().isEmpty()) {
                            currentRow.removeAt(currentRow.lastIndex)
                        }
                        if (currentRow.isNotEmpty()) {
                            if (rows.size >= hardTableLimit) {
                                throw RowLimitSaxAbort(maxDataRows)
                            }
                            rows.add(currentRow)
                            numericColsByRow.add(currentNumericCols)
                        }
                    }
                }
            }
        })
        return ParsedXlsxTable(rows, numericColsByRow)
    }

    internal fun columnRefToIndex(cellRef: String): Int? {
        var idx = 0
        var sawLetter = false
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                sawLetter = true
                idx = idx * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                sawLetter = true
                idx = idx * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return if (sawLetter && idx > 0) idx - 1 else null
    }

    private fun cleanCellValue(raw: String): String {
        return raw.replace('\u00A0', ' ')
            .replace("\uFEFF", "")
            .trim(' ', '\t', '\r', '\n')
    }

    private data class RawExtractedRow(
        val occurredAtMs: Long,
        val amountMinor: Long,
        val statusText: String,
        val inOut: String,
        val tradeType: String,
        val officialCategory: String,
        val rawCounterparty: String,
        val rawItem: String,
        val paymentMethodRaw: String,
        val rawRemark: String,
        val orderNo: String?,
        val merchantOrderNo: String?
    )

    private fun isAlipayExplicitRefundRow(raw: RawExtractedRow): Boolean {
        if (raw.statusText.contains("退款失败")) return false
        if (raw.inOut == "支出") return false
        return raw.officialCategory == "退款" ||
            raw.rawItem.startsWith("退款-") ||
            raw.statusText.contains("退款成功")
    }

    private fun hasStrongAlipayRefundMatch(
        purchase: RawExtractedRow,
        alipayRefunds: List<RawExtractedRow>
    ): Boolean {
        return alipayRefunds.any { ref ->
            // 1. Explicit merchantOrderNo conflict immediately disqualifies
            if (!purchase.merchantOrderNo.isNullOrBlank() &&
                !ref.merchantOrderNo.isNullOrBlank() &&
                purchase.merchantOrderNo != ref.merchantOrderNo
            ) {
                return@any false
            }

            // 2. When BOTH rows carry a platform orderNo, they MUST match (equal or "<orig>_<suffix>").
            //    An explicit platform orderNo conflict ALWAYS disqualifies — even if merchantOrderNo is identical!
            val bothHaveOrderNo = !purchase.orderNo.isNullOrBlank() && !ref.orderNo.isNullOrBlank()
            val sameOrderPrefix = bothHaveOrderNo &&
                (ref.orderNo == purchase.orderNo || ref.orderNo!!.startsWith("${purchase.orderNo}_"))
            if (bothHaveOrderNo && !sameOrderPrefix) {
                return@any false
            }

            // 3. Require at least one strong order-ID match (sameOrderPrefix, or sameMerchantOrder when orderNo is absent)
            val sameMerchantOrder = !purchase.merchantOrderNo.isNullOrBlank() &&
                purchase.merchantOrderNo == ref.merchantOrderNo
            if (!sameOrderPrefix && !sameMerchantOrder) {
                return@any false
            }

            val timePlausible = ref.occurredAtMs >= purchase.occurredAtMs - 60_000L &&
                (ref.occurredAtMs - purchase.occurredAtMs) <= 30L * 86400_000L
            timePlausible && ref.amountMinor <= purchase.amountMinor
        }
    }

    private val SUMMARY_FOOTER_REGEX = Regex(
        """^(?:---.*|特别提示.*|导出时间.*|共\s*\d+\s*笔.*|(?:合计|总计)[：:\s].*|合计|总计)$"""
    )

    internal fun parseTableRows(
        rows: List<List<String>>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        profile: UserProfile = UserProfile(),
        maxDataRows: Int = MAX_ROWS,
        numericColsByRow: List<Set<Int>>? = null
    ): ParsedBillDocument {
        val (headerRowIndex, platform, colMap) = detectHeader(rows)
            ?: throw BillImportException("未能识别微信或支付宝官方账单表头，请确认导入的是官方导出的原始账单文件")

        val rawRows = ArrayList<RawExtractedRow>()
        var skippedNonCompleted = 0
        var skippedMalformed = 0
        var skippedUnsupportedCurrency = 0
        var dataRowCount = 0

        val amountHeaderKey = colMap.keys.firstOrNull { isAmountHeaderName(it) }
        val amountHeaderCurrency = amountHeaderKey?.let { extractCurrencyFromAmountHeader(it) }

        for (rIdx in (headerRowIndex + 1) until rows.size) {
            val row = rows[rIdx]
            if (row.isEmpty() || row.all { it.isBlank() }) continue
            val firstCell = row.firstOrNull().orEmpty().trim()
            val numericCols = numericColsByRow?.getOrNull(rIdx)

            fun colWithIndex(vararg names: String): Pair<String, Int> {
                for (name in names) {
                    val idx = colMap[name] ?: continue
                    if (idx in row.indices) {
                        val v = cleanCellValue(row[idx])
                        if (v.isNotEmpty()) return v to idx
                    }
                }
                return "" to -1
            }

            fun col(vararg names: String): String = colWithIndex(*names).first

            val (timeRaw, _) = colWithIndex("交易时间", "交易创建时间", "付款时间")
            val (amountRaw, amountColIdx) = if (amountHeaderKey != null) {
                colWithIndex(amountHeaderKey, "金额(元)", "金额（元）", "金额")
            } else {
                colWithIndex("金额(元)", "金额（元）", "金额")
            }
            val occurredAtMs = parseBillTimestampMs(timeRaw, zoneId)
            if (occurredAtMs == null) {
                val isStructuredFooter = timeRaw.isEmpty() && SUMMARY_FOOTER_REGEX.matches(firstCell)
                val isLeadingNotice = firstCell.startsWith("---") ||
                    firstCell.startsWith("特别提示") ||
                    firstCell.startsWith("导出时间")
                if (!isStructuredFooter && !isLeadingNotice && (timeRaw.isNotEmpty() || amountRaw.isNotEmpty())) {
                    skippedMalformed++
                }
                continue
            }

            dataRowCount++
            if (dataRowCount > maxDataRows) {
                throw BillImportException("账单有效明细行数超过单次安全上限（${maxDataRows} 行），为防漏导已中止导入；请按时间段拆分导出后再试")
            }

            val currencyColValues = listOf("币种", "货币", "交易币种", "结算币种", "Currency", "currency")
                .mapNotNull { name ->
                    val idx = colMap[name] ?: return@mapNotNull null
                    if (idx in row.indices) sanitizeBlankPlaceholder(cleanCellValue(row[idx])) else ""
                }
                .filter { it.isNotEmpty() }
            val statusText = col("当前状态", "交易状态")
            val paymentMethodRaw = sanitizeBlankPlaceholder(col("支付方式", "收/付款方式"))
            val rawRemark = sanitizeBlankPlaceholder(col("备注"))

            if (hasUnsupportedOrConflictingCurrency(
                    amountHeaderCurrency = amountHeaderCurrency,
                    currencyColValues = currencyColValues,
                    amountRaw = amountRaw,
                    statusText = statusText,
                    paymentMethodRaw = paymentMethodRaw,
                    rawRemark = rawRemark
                )
            ) {
                skippedUnsupportedCurrency++
                continue
            }

            val isNumericXlsxAmount = amountColIdx >= 0 && numericCols?.contains(amountColIdx) == true
            val amountMinor = if (isNumericXlsxAmount) {
                parseNumericXlsxAmountMinor(amountRaw)
            } else {
                parseBillAmountMinor(amountRaw)
            }
            if (amountMinor == null) {
                skippedMalformed++
                continue
            }
            if (amountMinor <= 0L) {
                skippedNonCompleted++
                continue
            }

            rawRows.add(
                RawExtractedRow(
                    occurredAtMs = occurredAtMs,
                    amountMinor = amountMinor,
                    statusText = statusText,
                    inOut = col("收/支").trim(),
                    tradeType = col("交易类型"),
                    officialCategory = col("交易分类"),
                    rawCounterparty = sanitizeBlankPlaceholder(col("交易对方")),
                    rawItem = sanitizeBlankPlaceholder(col("商品", "商品说明", "商品名称")),
                    paymentMethodRaw = paymentMethodRaw,
                    rawRemark = rawRemark,
                    orderNo = sanitizeOrderId(col("交易单号", "交易订单号", "交易号")),
                    merchantOrderNo = sanitizeOrderId(col("商户单号", "商家订单号"))
                )
            )
        }

        val alipayRefunds = if (platform == OfficialBillPlatform.ALIPAY) {
            rawRows.filter { isAlipayExplicitRefundRow(it) }
        } else {
            emptyList()
        }

        val parsed = ArrayList<ParsedBillRow>(rawRows.size)
        for (raw in rawRows) {
            val resolved = resolveDirectionAndReview(
                platform = platform,
                raw = raw,
                alipayRefunds = alipayRefunds,
                profile = profile
            )
            if (resolved == null) {
                skippedNonCompleted++
                continue
            }
            val (direction, needsReviewReason) = resolved
            val merchant = resolveMerchant(
                rawCounterparty = raw.rawCounterparty,
                tradeType = raw.tradeType,
                officialCategory = raw.officialCategory,
                direction = direction,
                platform = platform
            )
            val itemSummary = resolveItemSummary(
                rawItem = raw.rawItem,
                tradeType = raw.tradeType,
                rawRemark = raw.rawRemark,
                merchant = merchant,
                direction = direction
            )
            val paymentMethod = normalizePaymentMethod(raw.paymentMethodRaw, platform)

            val fp = buildBillRowFingerprint(
                pkg = platform.appPackage,
                occurredAtMs = raw.occurredAtMs,
                direction = direction,
                amountMinor = raw.amountMinor,
                merchant = merchant,
                itemSummary = itemSummary,
                orderNo = raw.orderNo ?: raw.merchantOrderNo
            )

            // File-independent, channel-symmetric canonical event ID shared verbatim with ScreenBillParser:
            // - Non-refund events -> scr_<hash(pkg|orderNo)>
            // - Refund events -> scr_ref_<hash(pkg|refund|orderNo|amountMinor|occurredAtSec)>
            //   so multiple partial refunds reusing the same orderNo get distinct, stable IDs
            //   regardless of whether imported in split files, one combined file, or via Screen BILL_DETAIL!
            val canonicalOrderHash: String? = raw.orderNo?.let { order ->
                if (direction == TxDirection.REFUND) {
                    ScreenBillParser.hashRefundOrderId(platform.appPackage, order, raw.amountMinor, raw.occurredAtMs)
                } else {
                    ScreenBillParser.hashOrderId(platform.appPackage, order)
                }
            }
            val externalId = canonicalOrderHash ?: fp

            val rawSummaryLine = buildString {
                append("[${platform.appName}官方账单] ")
                if (raw.tradeType.isNotBlank()) append("${raw.tradeType} · ")
                if (raw.officialCategory.isNotBlank()) append("${raw.officialCategory} · ")
                append("$merchant · ${MoneyMath.formatUnsignedMinor(raw.amountMinor)}")
                if (itemSummary.isNotBlank() && itemSummary != "$merchant 交易") {
                    append(" · $itemSummary")
                }
                if (paymentMethod.isNotBlank()) append(" · $paymentMethod")
                if (raw.statusText.isNotBlank()) append(" · ${raw.statusText}")
            }
            val (sanitizedSummary, _) = PrivacySanitizer.sanitize(rawSummaryLine, profile)

            parsed.add(
                ParsedBillRow(
                    platform = platform,
                    occurredAtMs = raw.occurredAtMs,
                    direction = direction,
                    amountMinor = raw.amountMinor,
                    currency = "CNY",
                    scale = 2,
                    merchant = merchant,
                    itemSummary = itemSummary,
                    officialCategory = raw.officialCategory,
                    tradeType = raw.tradeType,
                    paymentMethod = paymentMethod,
                    statusText = raw.statusText,
                    orderNo = raw.orderNo,
                    merchantOrderNo = raw.merchantOrderNo,
                    externalId = externalId,
                    screenCompatibleExternalId = canonicalOrderHash,
                    shortFingerprint = fp,
                    sanitizedSummaryLine = sanitizedSummary,
                    needsReviewReason = needsReviewReason
                )
            )
        }

        return ParsedBillDocument(
            platform = platform,
            rows = parsed,
            skippedNonCompletedCount = skippedNonCompleted,
            skippedMalformedCount = skippedMalformed,
            skippedUnsupportedCurrencyCount = skippedUnsupportedCurrency
        )
    }

    private val AMOUNT_HEADER_REGEX = Regex("""^金额(?:\s*[(（]([^()（）]{1,16})[)）])?$""")
    private val CNY_EXPLICIT_TOKENS = setOf("CNY", "RMB", "CN¥", "CN￥", "人民币", "元", "¥", "￥")
    private val NON_CNY_CODE_OR_SYMBOL_REGEX = Regex(
        """(?:(?<![A-Za-z])(?:USD|HKD|EUR|JPY|GBP|MOP|TWD|SGD|AUD|CAD|KRW|CHF|THB|MYR|NZD)(?![A-Za-z])|(?:US|HK|NT|AU|CA|SG|NZ|S|A|C)?\$|€|£|₩|JP¥|JP￥|美元|美金|港币|港元|欧元|日元|英镑|澳门元|葡币|新台币|台币|新加坡元|新元|澳元|加元|韩元|泰铢|瑞士法郎)""",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_STRUCTURED_CURRENCY_LABEL_REGEX = Regex(
        """(?:交易|结算|计价)?币种\s*[:：=]\s*([A-Za-z]{3}|人民币|美元|美金|港币|港元|欧元|日元|英镑|澳门元|新台币|台币|新加坡元|新元|澳元|加元|韩元)""",
        RegexOption.IGNORE_CASE
    )
    private val CNY_SETTLED_HINT_REGEX = Regex("""(?:折合人民币|人民币结算|实付人民币|按人民币)""")

    private fun isAmountHeaderName(name: String): Boolean {
        return name == "金额(元)" || name == "金额（元）" || name == "金额" || AMOUNT_HEADER_REGEX.matches(name)
    }

    private fun extractCurrencyFromAmountHeader(header: String): String? {
        val m = AMOUNT_HEADER_REGEX.matchEntire(header.trim()) ?: return null
        val unit = m.groupValues[1].trim()
        if (unit.isEmpty()) return null
        return normalizeCurrencyToken(unit)
    }

    private fun normalizeCurrencyToken(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val up = trimmed.uppercase(Locale.US)
        if (up in CNY_EXPLICIT_TOKENS || trimmed in CNY_EXPLICIT_TOKENS) return "CNY"
        return up
    }

    internal fun hasUnsupportedOrConflictingCurrency(
        amountHeaderCurrency: String?,
        currencyColValues: List<String>,
        amountRaw: String,
        statusText: String = "",
        paymentMethodRaw: String = "",
        rawRemark: String = ""
    ): Boolean {
        // 1. Amount column header explicitly declares a non-CNY unit (e.g. 金额(USD))
        if (!amountHeaderCurrency.isNullOrBlank() && amountHeaderCurrency != "CNY") {
            return true
        }

        // 2. EVERY non-empty currency column (币种 / 交易币种 / 结算币种 / Currency) must agree on CNY
        for (rawCol in currencyColValues) {
            val colNorm = normalizeCurrencyToken(rawCol)
            if (colNorm.isNotEmpty() && colNorm != "CNY") {
                return true
            }
        }

        // 3. Amount cell explicitly carries a foreign currency code/symbol (including conflicts when currencyCol says CNY)
        if (NON_CNY_CODE_OR_SYMBOL_REGEX.containsMatchIn(amountRaw)) {
            return true
        }

        // 4. Inspect ALL structured currency declarations inside status/paymentMethod/remark.
        //    Explicit non-CNY 交易币种/结算币种/计价币种/币种 ALWAYS rejects even if remark also mentions "折合人民币".
        val structuredFields = "$statusText $paymentMethodRaw $rawRemark"
        for (match in EXPLICIT_STRUCTURED_CURRENCY_LABEL_REGEX.findAll(structuredFields)) {
            val declared = normalizeCurrencyToken(match.groupValues[1])
            if (declared.isNotEmpty() && declared != "CNY") {
                return true
            }
        }
        val explicitCnyAmountCell = amountHeaderCurrency == "CNY" ||
            amountRaw.contains('¥') || amountRaw.contains('￥') ||
            amountRaw.contains("CNY", ignoreCase = true) || amountRaw.contains("RMB", ignoreCase = true)
        val allowInformationalForeignInRemark = explicitCnyAmountCell && CNY_SETTLED_HINT_REGEX.containsMatchIn(rawRemark)
        if (!allowInformationalForeignInRemark &&
            NON_CNY_CODE_OR_SYMBOL_REGEX.containsMatchIn(paymentMethodRaw) &&
            !paymentMethodRaw.contains("人民币") &&
            !paymentMethodRaw.contains("CNY", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private fun detectHeader(rows: List<List<String>>): Triple<Int, OfficialBillPlatform, Map<String, Int>>? {
        val scanLimit = minOf(rows.size, MAX_HEADER_PREAMBLE_ROWS)
        for (i in 0 until scanLimit) {
            val row = rows[i]
            if (row.size < 5) continue
            val map = LinkedHashMap<String, Int>()
            row.forEachIndexed { idx, cell ->
                val key = cleanCellValue(cell)
                if (key.isNotEmpty() && key !in map) {
                    map[key] = idx
                }
            }
            val hasTime = "交易时间" in map || "交易创建时间" in map
            val hasAmount = map.keys.any { isAmountHeaderName(it) }
            if (!hasTime || !hasAmount) continue

            val isAlipay = "交易订单号" in map || "商家订单号" in map || "交易分类" in map ||
                "收/付款方式" in map || "交易号" in map
            val isWeChat = "交易类型" in map || "交易单号" in map || "商户单号" in map || "当前状态" in map
            when {
                isAlipay -> return Triple(i, OfficialBillPlatform.ALIPAY, map)
                isWeChat -> return Triple(i, OfficialBillPlatform.WECHAT, map)
            }
        }
        return null
    }

    internal fun parseBillTimestampMs(raw: String, zoneId: ZoneId): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        ScreenBillParser.parseDateTimeMs(trimmed, zoneId)?.let { return it }
        val serial = trimmed.toDoubleOrNull()
        if (serial != null && serial in 35_000.0..75_000.0) {
            val wholeDays = serial.toLong()
            val secOfDay = ((serial - wholeDays) * 86_400.0).roundToLong()
            return runCatching {
                LocalDate.of(1899, 12, 30)
                    .atStartOfDay()
                    .plusDays(wholeDays)
                    .plusSeconds(secOfDay)
                    .atZone(zoneId)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
        }
        return null
    }

    private val STRICT_BILL_AMOUNT_REGEX = Regex(
        """^(?:(?:[+-]\s*)?(?:(?:¥|￥|CNY|RMB)\s*)?|(?:(?:¥|￥|CNY|RMB)\s*)(?:[+-]\s*))(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d{1,2}))?(?:\s*元)?$""",
        RegexOption.IGNORE_CASE
    )
    private val NUMERIC_XLSX_AMOUNT_REGEX = Regex(
        """^[+-]?(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d{1,3})?$"""
    )

    internal fun parseNumericXlsxAmountMinor(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) return null
        if (!NUMERIC_XLSX_AMOUNT_REGEX.matches(trimmed)) return null
        val bd = runCatching { java.math.BigDecimal(trimmed) }.getOrNull() ?: return null
        val absBd = bd.abs()
        if (absBd.scale() > 30 || absBd.scale() < -20) return null
        return MoneyMath.parseDecimalToMinor(absBd.toPlainString(), 2)
    }

    internal fun parseBillAmountMinor(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val m = STRICT_BILL_AMOUNT_REGEX.matchEntire(trimmed) ?: return null
        val intPart = m.groupValues[1].replace(",", "")
        val fracPart = m.groupValues[2]
        val normalized = if (fracPart.isEmpty()) intPart else "$intPart.$fracPart"
        return MoneyMath.parseDecimalToMinor(normalized, 2)
    }

    private fun resolveDirectionAndReview(
        platform: OfficialBillPlatform,
        raw: RawExtractedRow,
        alipayRefunds: List<RawExtractedRow>,
        profile: UserProfile
    ): Pair<TxDirection, String?>? {
        val inOut = raw.inOut
        val statusText = raw.statusText
        val tradeType = raw.tradeType
        val officialCategory = raw.officialCategory
        val counterparty = raw.rawCounterparty
        val item = raw.rawItem
        val remark = raw.rawRemark
        val freeText = "$item $remark"

        // 1. Explicit Refund rows (must NEVER misclassify an original 收/支="支出" row as REFUND!)
        val isWeChatRefundRow = platform == OfficialBillPlatform.WECHAT && inOut != "支出" && (
            tradeType.contains("退款") ||
                statusText.contains("已退回") ||
                statusText.contains("退款成功")
            )
        val isAlipayRefundRow = platform == OfficialBillPlatform.ALIPAY && isAlipayExplicitRefundRow(raw)
        if (isWeChatRefundRow || isAlipayRefundRow) {
            if (statusText.contains("退款失败")) return null
            return TxDirection.REFUND to null
        }

        // 1b. Alipay original purchase row whose status was updated to "退款成功" while 收/支="支出"
        if (platform == OfficialBillPlatform.ALIPAY && inOut == "支出" && statusText.contains("退款成功")) {
            val pairedRefund = hasStrongAlipayRefundMatch(raw, alipayRefunds)
            val review = if (pairedRefund) {
                null
            } else {
                "支付宝账单该笔支出状态标为「退款成功」，但文件内未找到同单号独立退款行，请核对是否已实际退款。"
            }
            return TxDirection.EXPENSE to review
        }

        // 2. Skip unpaid / closed / cancelled / failed rows
        if (NON_COMPLETED_STATUSES.any { statusText.contains(it) }) {
            // Alipay ONLY keeps a "交易关闭" purchase row as EXPENSE when 收/支="支出", a real payment method is present,
            // AND a STRONG order-ID / merchant-order-ID refund row corroborates THIS exact order in the same statement.
            // Weak (merchant + amount) similarity or conflicting order IDs NEVER count a closed order into net expense.
            val isCorroboratedPaidAlipayClosedOrder = platform == OfficialBillPlatform.ALIPAY &&
                statusText.contains("交易关闭") &&
                inOut == "支出" &&
                raw.paymentMethodRaw.isNotBlank() &&
                hasStrongAlipayRefundMatch(raw, alipayRefunds)
            if (!isCorroboratedPaidAlipayClosedOrder) {
                return null
            }
        }

        // 3. Auto-ignore as INTERNAL_TRANSFER ONLY on trusted structured evidence (never free-text item/remark!)
        val isNeutralInOut = inOut.isEmpty() || inOut == "/" || inOut == "不计收支" || inOut == "中性交易" || inOut == "其他"
        val hitsSelfProfile = (listOf(profile.realName) + profile.aliases)
            .filter { it.isNotBlank() }
            .any { name -> counterparty == name }
        val trustedWeChatInternal = platform == OfficialBillPlatform.WECHAT &&
            TRUSTED_WECHAT_INTERNAL_TRADE_TYPES.any { tradeType.contains(it) }
        val trustedAlipayInternal = platform == OfficialBillPlatform.ALIPAY &&
            officialCategory in TRUSTED_ALIPAY_INTERNAL_CATEGORIES &&
            TRUSTED_INTERNAL_COUNTERPARTIES.any { counterparty.contains(it) }
        val hitsBrokerStructured = profile.brokers.any { counterparty.contains(it) } &&
            (isNeutralInOut || tradeType.contains("银证") || tradeType.contains("存管") || officialCategory == "投资理财") &&
            listOf("会员", "续费", "课程", "软件", "商城").none { freeText.contains(it) }

        if (isNeutralInOut || hitsSelfProfile || trustedWeChatInternal || trustedAlipayInternal || hitsBrokerStructured) {
            return TxDirection.INTERNAL_TRANSFER to null
        }

        // 4. Structured "支出" / "收入": free-text internal-transfer cues NEVER override official 收/支 into IGNORED;
        // instead keep the official direction in the main ledger and flag NEEDS_REVIEW for user confirmation.
        val hasFreeTextInternalConflict = FREE_TEXT_INTERNAL_CUES.any { freeText.contains(it) }
        return when (inOut) {
            "支出" -> {
                val review = if (hasFreeTextInternalConflict) {
                    "官方账单收支标为「支出」，但商品/备注含资金流转词，未自动忽略，请核对是否为真实消费或内部互转。"
                } else {
                    null
                }
                TxDirection.EXPENSE to review
            }
            "收入" -> {
                val lowerMeta = "$tradeType $officialCategory $counterparty $freeText".lowercase(Locale.ROOT)
                val isGroupAaOrReimburse = (tradeType.contains("群收款") && AA_OFFSET_CUES.any { lowerMeta.contains(it) }) ||
                    listOf("AA返还", "AA收款", "分摊返还", "差旅报销", "费用报销", "垫付返还").any {
                        "$tradeType $freeText".contains(it, ignoreCase = true)
                    }
                val dir = if (isGroupAaOrReimburse) TxDirection.REIMBURSEMENT_OFFSET else TxDirection.INCOME
                val review = if (hasFreeTextInternalConflict) {
                    "官方账单收支标为「收入」，但商品/备注含资金流转词，未自动忽略，请核对是否为真实收入或内部互转。"
                } else {
                    null
                }
                dir to review
            }
            else -> null
        }
    }

    private fun resolveMerchant(
        rawCounterparty: String,
        tradeType: String,
        officialCategory: String,
        direction: TxDirection,
        platform: OfficialBillPlatform
    ): String {
        val cleaned = rawCounterparty
            .removePrefix("扫二维码付款-给")
            .removePrefix("二维码收款-来自")
            .trim()
            .take(36)
        if (cleaned.length >= 2 && cleaned != "/" && cleaned !in AiClient.GENERIC_GATEWAY_MERCHANTS) {
            return cleaned
        }
        return when (direction) {
            TxDirection.INTERNAL_TRANSFER -> when {
                tradeType.contains("零钱通") -> "零钱通"
                tradeType.contains("余额宝") || officialCategory.contains("余额宝") -> "余额宝"
                tradeType.contains("提现") -> "零钱提现"
                tradeType.contains("充值") -> "零钱充值"
                tradeType.contains("还款") || officialCategory.contains("信用借还") -> "信用账单还款"
                else -> "本人内部账户"
            }
            TxDirection.INCOME -> if (tradeType.contains("群收款")) "微信群收款" else "${platform.appName}收款"
            TxDirection.REIMBURSEMENT_OFFSET -> if (tradeType.contains("群收款")) "群收款AA分摊" else "AA/报销冲抵"
            else -> if (tradeType.isNotBlank() && tradeType != "/") tradeType.take(20) else "未知商户"
        }
    }

    private fun resolveItemSummary(
        rawItem: String,
        tradeType: String,
        rawRemark: String,
        merchant: String,
        direction: TxDirection
    ): String {
        val item = rawItem.take(40)
        if (item.length >= 2 && item != "/") return item
        if (rawRemark.length >= 2 && rawRemark != "/") return rawRemark.take(40)
        if (tradeType.length >= 2 && tradeType != "/") return tradeType.take(32)
        return when (direction) {
            TxDirection.REFUND -> "$merchant 订单退款"
            TxDirection.INTERNAL_TRANSFER -> "本人内部流转"
            else -> "$merchant 交易"
        }
    }

    private fun normalizePaymentMethod(raw: String, platform: OfficialBillPlatform): String {
        val cleaned = raw.trim()
        if (cleaned.isEmpty() || cleaned == "/") {
            return if (platform == OfficialBillPlatform.WECHAT) "微信零钱" else "支付宝"
        }
        return when (cleaned) {
            "零钱" -> "微信零钱"
            "账户余额", "余额" -> if (platform == OfficialBillPlatform.ALIPAY) "支付宝余额" else "微信零钱"
            else -> cleaned.take(32)
        }
    }

    private fun sanitizeBlankPlaceholder(value: String): String {
        val trimmed = value.trim()
        return if (trimmed == "/" || trimmed == "-" || trimmed == "--") "" else trimmed
    }

    private fun sanitizeOrderId(raw: String): String? {
        val cleaned = raw.trim().replace("\t", "").replace(" ", "")
        if (cleaned.length < 8 || cleaned == "/") return null
        return cleaned
    }

    private fun buildBillRowFingerprint(
        pkg: String,
        occurredAtMs: Long,
        direction: TxDirection,
        amountMinor: Long,
        merchant: String,
        itemSummary: String,
        orderNo: String?
    ): String {
        val raw = "$pkg|billfp|$occurredAtMs|${direction.name}|$amountMinor|$merchant|$itemSummary|${orderNo.orEmpty()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return "billfp_" + digest.take(10).joinToString("") { "%02x".format(it) }
    }
}

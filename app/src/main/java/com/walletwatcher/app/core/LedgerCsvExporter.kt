package com.walletwatcher.app.core

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Pure-Kotlin RFC-4180 CSV exporter with UTF-8 BOM (Excel/WPS friendly)
 * and OWASP CSV formula injection neutralization on free-text columns.
 */
object LedgerCsvExporter {

    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    private val HEADER = listOf(
        "交易时间", "收支类型", "状态", "金额", "币种", "商户",
        "分类", "支付方式", "商品/摘要", "来源渠道", "合并条数", "判定说明"
    )

    fun exportToCsvBytes(
        transactions: List<Transaction>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        includeIgnored: Boolean = true
    ): ByteArray {
        val csv = exportToCsvString(transactions, zoneId, includeIgnored)
        val body = csv.toByteArray(Charsets.UTF_8)
        return UTF8_BOM + body
    }

    fun exportToCsvString(
        transactions: List<Transaction>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        includeIgnored: Boolean = true
    ): String {
        val rows = transactions
            .filter { it.status != TxStatus.REVERTED }
            .filter { includeIgnored || it.status != TxStatus.IGNORED }
            .sortedByDescending { it.occurredAtMs }

        return buildString {
            appendLineCrLf(HEADER.joinToString(",") { escapeTextCell(it) })
            for (tx in rows) {
                val timeStr = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId).format(DATE_FMT)
                val amountDecimal = BigDecimal.valueOf(tx.amountMinor, tx.scale)
                    .setScale(tx.scale, RoundingMode.HALF_UP)
                    .toPlainString()
                val cols = listOf(
                    escapeTextCell(timeStr),
                    escapeTextCell(directionLabel(tx.direction)),
                    escapeTextCell(statusLabel(tx.status)),
                    amountDecimal,
                    escapeTextCell(tx.currency),
                    escapeTextCell(tx.merchant),
                    escapeTextCell(tx.category),
                    escapeTextCell(tx.paymentMethod),
                    escapeTextCell(tx.itemSummary),
                    escapeTextCell(tx.sourceChannels.joinToString("/")),
                    tx.mergedNotifications.toString(),
                    escapeTextCell(if (tx.status == TxStatus.IGNORED) tx.ignoreReason.ifBlank { tx.aiReasoning } else tx.aiReasoning)
                )
                appendLineCrLf(cols.joinToString(","))
            }
        }
    }

    fun directionLabel(direction: TxDirection): String = when (direction) {
        TxDirection.EXPENSE -> "支出"
        TxDirection.INCOME -> "收入"
        TxDirection.REFUND -> "退款"
        TxDirection.REIMBURSEMENT_OFFSET -> "AA/报销冲抵"
        TxDirection.INTERNAL_TRANSFER -> "内部互转"
        TxDirection.IGNORED -> "误记/忽略"
    }

    fun statusLabel(status: TxStatus): String = when (status) {
        TxStatus.RECORDED -> "已入账"
        TxStatus.NEEDS_REVIEW -> "待核对"
        TxStatus.IGNORED -> "已忽略"
        TxStatus.REVERTED -> "已撤销"
    }

    private val DANGER_LEADING_CHARS = setOf('=', '+', '-', '@', '\t', '\r', '\n')
    private val FORMULA_TRIGGER_CHARS = setOf('=', '+', '-', '@')

    internal fun escapeTextCell(raw: String): String {
        val cleaned = raw.replace('\u0000', ' ')
        val startsWithDangerControl = cleaned.isNotEmpty() && cleaned[0] in DANGER_LEADING_CHARS
        val firstNonWs: Char? = cleaned.trimStart().firstOrNull()
        val trimmedStartsWithFormula = firstNonWs != null && firstNonWs in FORMULA_TRIGGER_CHARS
        val neutralized = if (startsWithDangerControl || trimmedStartsWithFormula) {
            "'$cleaned"
        } else {
            cleaned
        }
        val needsQuotes = neutralized.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) {
            "\"${neutralized.replace("\"", "\"\"")}\""
        } else {
            neutralized
        }
    }

    private fun StringBuilder.appendLineCrLf(line: String) {
        append(line)
        append("\r\n")
    }
}

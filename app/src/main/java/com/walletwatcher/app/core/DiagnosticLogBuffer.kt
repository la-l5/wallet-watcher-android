package com.walletwatcher.app.core

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

data class DiagnosticEvent(
    val timestampMs: Long,
    val category: String,
    val action: String,
    val fields: Map<String, String>
)

data class DiagnosticEnvSnapshot(
    val versionName: String,
    val versionCode: Int,
    val androidSdk: Int,
    val manufacturer: String,
    val model: String,
    val listenerConnected: Boolean,
    val accessibilityConnected: Boolean,
    val ignoringBatteryOpt: Boolean,
    val aiMode: String,
    val totalActiveTx: Int,
    val needsReviewTx: Int,
    val ignoredTx: Int,
    val lastExitReason: String
)

/**
 * In-memory ring buffer for strictly closed-set, privacy-preserving diagnostic telemetry.
 * - Every event category, action, and field value is projected into a fixed enum or bounded integer.
 * - Legacy AuditLogEntry.message / sanitizedSample are NEVER exported (only closed-set stage codes & counts).
 * - Guarantees zero leakage of merchant names, contact names, amounts, short codes, card numbers, or raw MIME params.
 */
class DiagnosticLogBuffer(
    private val capacity: Int = 200,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val ring = ArrayDeque<DiagnosticEvent>(capacity.coerceAtLeast(16))

    fun record(
        category: String,
        action: String,
        fields: Map<String, Any?> = emptyMap()
    ) {
        val safeCat = projectCategory(category)
        val safeAct = projectAction(action)
        val safeFields = LinkedHashMap<String, String>()
        for ((k, v) in fields) {
            val projected = projectFieldValue(k, v) ?: continue
            safeFields[k] = projected
        }
        val ev = DiagnosticEvent(
            timestampMs = nowProvider(),
            category = safeCat,
            action = safeAct,
            fields = safeFields
        )
        synchronized(lock) {
            while (ring.size >= capacity) {
                ring.removeFirst()
            }
            ring.addLast(ev)
        }
    }

    fun snapshotEvents(): List<DiagnosticEvent> = synchronized(lock) {
        ring.toList()
    }

    fun clear() = synchronized(lock) {
        ring.clear()
    }

    fun formatDiagnosticBundle(
        env: DiagnosticEnvSnapshot,
        txSamples: String,
        auditLogs: List<AuditLogEntry>
    ): String {
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val events = snapshotEvents()
        val safeVersion = env.versionName.filter { it.isLetterOrDigit() || it == '.' || it == '-' }.take(24).ifBlank { "unknown" }
        val safeMfr = env.manufacturer.filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }.trim().take(20).ifBlank { "unknown" }
        val safeModel = env.model.filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }.trim().take(24).ifBlank { "unknown" }
        val safeAiMode = when (env.aiMode.lowercase(Locale.US)) {
            AiConfig.MODE_LOCAL -> "local"
            AiConfig.MODE_OPENAI_COMPATIBLE -> "cloud"
            else -> "unknown"
        }
        val safeExitCode = projectExitReasonCode(env.lastExitReason)

        val recentAudit = auditLogs.take(40)
        val stageCounts = LinkedHashMap<String, Int>()
        for (log in auditLogs) {
            val code = projectAuditStage(log.stage)
            stageCounts[code] = (stageCounts[code] ?: 0) + 1
        }

        val safeTxLines = txSamples.lineSequence()
            .mapNotNull { reprojectSanitizedTxLine(it.trim()) }
            .take(40)
            .toList()

        return buildString {
            appendLine("=== Wallet Watcher 脱敏诊断包 ===")
            appendLine("【声明】严格闭集枚举与有界计数投影：不含商户原文、联系人名、金额、短码、原始 MIME 参数、OCR 全文、卡号或密码。")
            appendLine()
            appendLine("[1. 环境快照]")
            appendLine("app=$safeVersion(${env.versionCode.coerceAtLeast(0)}) sdk=${env.androidSdk.coerceIn(0, 99)} device=$safeMfr/$safeModel")
            appendLine("listener=${env.listenerConnected} a11y=${env.accessibilityConnected} ignoreBatteryOpt=${env.ignoringBatteryOpt} aiMode=$safeAiMode")
            appendLine("ledger: active=${env.totalActiveTx.coerceAtLeast(0)} needsReview=${env.needsReviewTx.coerceAtLeast(0)} ignored=${env.ignoredTx.coerceAtLeast(0)} lastExit=$safeExitCode")
            appendLine()
            appendLine("[2. 结构化事件环形缓冲 (${events.size}/$capacity)]")
            if (events.isEmpty()) {
                appendLine("(暂无结构化事件)")
            } else {
                for (ev in events.takeLast(80)) {
                    val ts = fmt.format(Date(ev.timestampMs))
                    val kv = if (ev.fields.isEmpty()) "" else " " + ev.fields.entries.joinToString(" ") { "${it.key}=${it.value}" }
                    appendLine("$ts [${ev.category}] ${ev.action}$kv")
                }
            }
            appendLine()
            appendLine("[3. 引擎审计阶段流 (仅闭集阶段码与频次，不导出原文；最近 ${recentAudit.size} 条)]")
            if (recentAudit.isEmpty()) {
                appendLine("(暂无引擎审计记录)")
            } else {
                val summaryStr = stageCounts.entries.joinToString(" ") { "${it.key}=${it.value}" }
                appendLine("stageCounts: $summaryStr")
                for (log in recentAudit) {
                    val ts = fmt.format(Date(log.createdAtMs))
                    val code = projectAuditStage(log.stage)
                    appendLine("$ts [$code] ${AUDIT_STAGE_TEMPLATES[code] ?: "engine_event"}")
                }
            }
            appendLine()
            appendLine("[4. 脱敏账单摘要 (仅方向/状态/币种/合并数，共 ${safeTxLines.size} 条)]")
            if (safeTxLines.isEmpty()) {
                appendLine("(暂无活跃账单)")
            } else {
                safeTxLines.forEach { appendLine(it) }
            }
        }.trimEnd()
    }

    companion object {
        const val MAX_MERGED_COUNT_BOUND = 99
        private val ALLOWED_CURRENCIES = setOf(
            "CNY", "USD", "HKD", "EUR", "JPY", "GBP", "MOP", "TWD", "SGD", "AUD", "CAD", "KRW", "OTHER"
        )
        private val SAFE_TX_SAMPLE_LINE_REGEX = Regex(
            """^(EXPENSE|INCOME|REFUND|INTERNAL_TRANSFER|REIMBURSEMENT_OFFSET|IGNORED) (RECORDED|NEEDS_REVIEW|IGNORED|REVERTED) ([A-Za-z0-9_]{1,16}) 合并通知=(-?\d+)$"""
        )

        fun projectCurrency(raw: String?): String {
            val up = raw.orEmpty().trim().uppercase(Locale.US)
            return if (up in ALLOWED_CURRENCIES) up else "OTHER"
        }

        fun projectMergedCount(raw: Int): Int = raw.coerceIn(0, MAX_MERGED_COUNT_BOUND)

        fun formatSanitizedTxLine(
            direction: TxDirection,
            status: TxStatus,
            currency: String,
            mergedNotifications: Int
        ): String {
            val safeDir = direction.name.takeIf { it in ALLOWED_DIRECTIONS } ?: "UNKNOWN"
            val safeStatus = status.name.takeIf { it in ALLOWED_STATUSES } ?: "RECORDED"
            val safeCur = projectCurrency(currency)
            val safeCount = projectMergedCount(mergedNotifications)
            return "$safeDir $safeStatus $safeCur 合并通知=$safeCount"
        }

        internal fun reprojectSanitizedTxLine(line: String): String? {
            val m = SAFE_TX_SAMPLE_LINE_REGEX.matchEntire(line) ?: return null
            val dir = m.groupValues[1]
            val status = m.groupValues[2]
            val cur = projectCurrency(m.groupValues[3])
            val rawCountStr = m.groupValues[4]
            val boundedCount = when {
                rawCountStr.startsWith("-") -> 0
                rawCountStr.length > 4 -> MAX_MERGED_COUNT_BOUND
                else -> (rawCountStr.toIntOrNull() ?: 0).coerceIn(0, MAX_MERGED_COUNT_BOUND)
            }
            return "$dir $status $cur 合并通知=$boundedCount"
        }

        private val ALLOWED_CATEGORIES = setOf("INTENT", "OCR", "USER_OP", "LEDGER", "SYSTEM")
        private val ALLOWED_ACTIONS = setOf(
            "EXTERNAL_INTAKE", "COMMIT", "UNDO", "EDIT", "IGNORE", "RESCUE", "MERGE", "SPLIT", "EXPORT"
        )

        private val ALLOWED_SNIFF_KINDS = setOf("IMAGE", "BILL_ARCHIVE_OR_TABLE", "UNSUPPORTED")
        private val ALLOWED_DIRECTIONS = setOf(
            "EXPENSE", "INCOME", "REFUND", "INTERNAL_TRANSFER", "REIMBURSEMENT_OFFSET", "IGNORED", "UNKNOWN"
        )
        private val ALLOWED_STATUSES = setOf("RECORDED", "NEEDS_REVIEW", "IGNORED", "REVERTED")
        private val ALLOWED_CHANNEL_ROLES = setOf("PAYMENT_APP", "BANK_APP", "SMS", "OTHER")
        private val ALLOWED_OP_TYPES = setOf(
            "CREATE_NEW", "MERGE_INTO_EXISTING", "OCR_CREATE", "OCR_MERGE",
            "EDIT", "IGNORE", "RESTORE", "RESCUE", "SPLIT", "MERGE", "OFFICIAL_MERGE", "UNDO"
        )
        private val ALLOWED_ERROR_CODES = setOf(
            "NONE", "TIMEOUT", "SECURITY", "OOM", "UNSUPPORTED", "CANCELLED", "IO_ERROR"
        )

        private val BOUNDED_INT_KEYS = setOf(
            "uriCount", "truncated", "rejected", "mergedCount", "elapsedMs", "candidateCount", "revision", "sourceCount"
        )

        private val AUDIT_STAGE_TEMPLATES: Map<String, String> = mapOf(
            "INGEST" to "notification_ingested",
            "DEDUP" to "buffer_dedup_matched",
            "SANITIZE" to "privacy_redaction_applied",
            "OFFLINE_QUEUE" to "queued_offline",
            "SPLIT_LINK" to "split_funding_linked",
            "CROSS_CHANNEL_REVIEW" to "cross_channel_review_flagged",
            "MIRROR" to "mirror_transfer_netted",
            "RECORD" to "transaction_recorded",
            "USER_EDIT" to "user_edited_tx",
            "USER_IGNORE" to "user_ignored_tx",
            "USER_RESCUE" to "user_rescued_tx",
            "USER_UNDO" to "user_undid_change",
            "USER_SPLIT" to "user_split_merged_tx",
            "SCREEN_INGEST" to "screen_capture_ingested",
            "OFFICIAL_IMPORT" to "official_bill_imported",
            "OCR_COMMIT" to "ocr_candidate_committed",
            "BACKUP" to "backup_or_restore_op",
            "CLEAR" to "local_data_cleared"
        )

        private val ALLOWED_MIME_CATEGORIES = setOf(
            "IMAGE", "ZIP", "CSV", "EXCEL", "PLAIN_TEXT", "OCTET_STREAM", "EMPTY", "OTHER_MIME"
        )

        fun classifyMimeCategory(rawMime: String?): String {
            val trimmed = rawMime.orEmpty().trim()
            if (trimmed.isEmpty()) return "EMPTY"
            val upper = trimmed.uppercase(Locale.US)
            if (upper in ALLOWED_MIME_CATEGORIES) return upper
            val base = trimmed.substringBefore(';').trim().lowercase(Locale.US)
            if (base.isEmpty()) return "EMPTY"
            return when {
                base.startsWith("image/") -> "IMAGE"
                base == "application/zip" || base == "application/x-zip-compressed" -> "ZIP"
                base == "text/csv" || base == "text/comma-separated-values" || base == "text/tab-separated-values" -> "CSV"
                base == "application/vnd.ms-excel" ||
                    base == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "EXCEL"
                base == "text/plain" -> "PLAIN_TEXT"
                base == "application/octet-stream" -> "OCTET_STREAM"
                else -> "OTHER_MIME"
            }
        }

        private fun projectCategory(raw: String): String {
            val up = raw.trim().uppercase(Locale.US)
            return if (up in ALLOWED_CATEGORIES) up else "OTHER"
        }

        private fun projectAction(raw: String): String {
            val up = raw.trim().uppercase(Locale.US)
            return if (up in ALLOWED_ACTIONS) up else "OTHER"
        }

        private fun projectIntentAction(raw: String): String {
            return when (raw.trim()) {
                "android.intent.action.VIEW" -> "ACTION_VIEW"
                "android.intent.action.SEND" -> "ACTION_SEND"
                "android.intent.action.SEND_MULTIPLE" -> "ACTION_SEND_MULTIPLE"
                else -> "OTHER_ACTION"
            }
        }

        private fun projectOutcome(raw: String): String {
            val normalized = raw.trim()
            return when (normalized) {
                "OK" -> "OK"
                "STALE_REV" -> "STALE_REV"
                "CommittedNew", "COMMITTED_NEW" -> "COMMITTED_NEW"
                "MergedExisting", "MERGED_EXISTING" -> "MERGED_EXISTING"
                "AlreadyExists", "ALREADY_EXISTS" -> "ALREADY_EXISTS"
                "StrongIdConflict", "STRONG_ID_CONFLICT" -> "STRONG_ID_CONFLICT"
                "StrongIdIgnoredConflict", "STRONG_ID_IGNORED" -> "STRONG_ID_IGNORED"
                "TargetNotFound", "TARGET_NOT_FOUND" -> "TARGET_NOT_FOUND"
                "MergeTargetMismatch", "MERGE_TARGET_MISMATCH" -> "MERGE_TARGET_MISMATCH"
                "DeferredRestore", "DEFERRED_RESTORE" -> "DEFERRED_RESTORE"
                "REJECTED" -> "REJECTED"
                "ERROR" -> "ERROR"
                else -> "OTHER_OUTCOME"
            }
        }

        private fun projectAuditStage(rawStage: String): String {
            val up = rawStage.trim().uppercase(Locale.US)
            return if (up in AUDIT_STAGE_TEMPLATES) up else "OTHER_STAGE"
        }

        private fun projectExitReasonCode(raw: String): String {
            return when {
                raw.contains("低内存") -> "LOW_MEMORY"
                raw.contains("崩溃") -> "CRASH"
                raw.contains("无响应") -> "ANR"
                raw.contains("用户") -> "USER_REQUESTED"
                raw.contains("资源") -> "RESOURCE_LIMIT"
                raw.contains("冻结") -> "FREEZER"
                raw.contains("无历史") -> "NONE"
                else -> "UNKNOWN"
            }
        }

        private fun projectFieldValue(key: String, value: Any?): String? {
            if (value == null) return null
            val raw = value.toString().trim()
            if (raw.isEmpty()) return null
            if (key in BOUNDED_INT_KEYS) {
                val n = raw.toLongOrNull() ?: return null
                return n.coerceIn(0L, 1_000_000L).toString()
            }
            return when (key) {
                "intentAction" -> projectIntentAction(raw)
                "mime" -> classifyMimeCategory(raw)
                "sniffKind" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_SNIFF_KINDS } ?: "UNSUPPORTED"
                "direction" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_DIRECTIONS } ?: "UNKNOWN"
                "status" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_STATUSES } ?: "RECORDED"
                "currency" -> projectCurrency(raw)
                "channelRole" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_CHANNEL_ROLES } ?: "OTHER"
                "opType" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_OP_TYPES } ?: "OTHER_OP"
                "outcome" -> projectOutcome(raw)
                "errorCode" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_ERROR_CODES } ?: "OTHER_ERR"
                else -> null
            }
        }
    }
}

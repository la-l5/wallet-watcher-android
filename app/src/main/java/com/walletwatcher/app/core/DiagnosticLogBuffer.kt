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
    private val recentNoisyA11yRing = ArrayDeque<DiagnosticEvent>(MAX_RECENT_NOISY_A11Y)
    private val noisyA11yCounts = LinkedHashMap<String, Int>()
    private var totalNoisyA11yCount: Int = 0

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
        val isNoisyA11y = safeCat == "A11Y" &&
            safeAct == "SCAN" &&
            safeFields["stage"] in NOISY_A11Y_STAGES
        synchronized(lock) {
            if (isNoisyA11y) {
                val pkg = safeFields["pkgBucket"] ?: "OTHER"
                val stage = safeFields["stage"] ?: "other"
                val bucket = safeFields["windowBucket"] ?: "None"
                val rawKey = "$pkg/$stage/$bucket"
                val overflowKey = "OTHER/other/OtherUI"
                val reservedSlots = if (overflowKey in noisyA11yCounts) MAX_NOISY_A11Y_BUCKETS else MAX_NOISY_A11Y_BUCKETS - 1
                val key = if (rawKey in noisyA11yCounts || rawKey == overflowKey || noisyA11yCounts.size < reservedSlots) {
                    rawKey
                } else {
                    overflowKey
                }
                val prev = noisyA11yCounts[key] ?: 0
                noisyA11yCounts[key] = (prev + 1).coerceAtMost(MAX_NOISY_A11Y_BUCKET_COUNT)
                totalNoisyA11yCount = (totalNoisyA11yCount + 1).coerceAtMost(MAX_NOISY_A11Y_TOTAL_COUNT)
                while (recentNoisyA11yRing.size >= MAX_RECENT_NOISY_A11Y) {
                    recentNoisyA11yRing.removeFirst()
                }
                recentNoisyA11yRing.addLast(ev)
            } else {
                while (ring.size >= capacity) {
                    ring.removeFirst()
                }
                ring.addLast(ev)
            }
        }
    }

    fun snapshotEvents(): List<DiagnosticEvent> = synchronized(lock) {
        (ring.toList() + recentNoisyA11yRing.toList()).sortedBy { it.timestampMs }
    }

    fun clear() = synchronized(lock) {
        ring.clear()
        recentNoisyA11yRing.clear()
        noisyA11yCounts.clear()
        totalNoisyA11yCount = 0
    }

    fun formatDiagnosticBundle(
        env: DiagnosticEnvSnapshot,
        txSamples: String,
        auditLogs: List<AuditLogEntry>
    ): String {
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val criticalEvents: List<DiagnosticEvent>
        val recentNoisyEvents: List<DiagnosticEvent>
        val noiseCountSnapshot: List<Pair<String, Int>>
        val totalNoisySnapshot: Int
        synchronized(lock) {
            criticalEvents = ring.toList()
            recentNoisyEvents = recentNoisyA11yRing.toList()
            noiseCountSnapshot = noisyA11yCounts.entries
                .sortedByDescending { it.value }
                .map { it.key to it.value }
            totalNoisySnapshot = totalNoisyA11yCount
        }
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
        val aggregatedTxLines = LinkedHashMap<String, Int>()
        for (line in safeTxLines) {
            aggregatedTxLines[line] = (aggregatedTxLines[line] ?: 0) + 1
        }

        // Preserve every non-A11Y critical event verbatim (never folded or evicted by A11Y diagnostics);
        // cap only critical A11Y entries (e.g. rebind_rejected/password_field) to the most recent 20.
        val criticalA11yIndices = criticalEvents.indices.filter { criticalEvents[it].category == "A11Y" }
        val keptA11yIndices = criticalA11yIndices.takeLast(MAX_EXPORTED_CRITICAL_A11Y).toHashSet()
        val visibleEvents = criticalEvents.filterIndexed { idx, ev ->
            ev.category != "A11Y" || idx in keptA11yIndices
        }

        data class FoldedAudit(val firstTsMs: Long, val code: String, val count: Int)
        val foldedAudits = ArrayList<FoldedAudit>()
        for (log in recentAudit) {
            val code = projectAuditStage(log.stage)
            val prev = foldedAudits.lastOrNull()
            if (prev != null && prev.code == code) {
                foldedAudits[foldedAudits.lastIndex] = prev.copy(count = prev.count + 1)
            } else {
                foldedAudits.add(FoldedAudit(log.createdAtMs, code, 1))
            }
        }
        val visibleAudits = foldedAudits.take(30)

        return buildString {
            appendLine("=== Wallet Watcher 脱敏诊断包 ===")
            appendLine("【声明】严格闭集枚举与有界计数投影：不含商户原文、联系人名、金额、短码、原始 MIME 参数、OCR 全文、卡号或密码。")
            appendLine()
            appendLine("[1. 环境快照]")
            appendLine("app=$safeVersion(${env.versionCode.coerceAtLeast(0)}) sdk=${env.androidSdk.coerceIn(0, 99)} device=$safeMfr/$safeModel")
            appendLine("listener=${env.listenerConnected} a11y=${env.accessibilityConnected} ignoreBatteryOpt=${env.ignoringBatteryOpt} aiMode=$safeAiMode")
            appendLine("ledger: active=${env.totalActiveTx.coerceAtLeast(0)} needsReview=${env.needsReviewTx.coerceAtLeast(0)} ignored=${env.ignoredTx.coerceAtLeast(0)} lastExit=$safeExitCode")
            appendLine()
            appendLine("[2. 结构化事件 (${criticalEvents.size}/$capacity 关键 + $totalNoisySnapshot 条高频屏幕噪音)]")
            if (noiseCountSnapshot.isNotEmpty()) {
                val noiseSummary = noiseCountSnapshot.joinToString(" ") { "${it.first}=${it.second}" }
                appendLine("a11yNoiseCounts: $noiseSummary")
                for (ev in recentNoisyEvents) {
                    val ts = fmt.format(Date(ev.lastTsMsOrSelf()))
                    val kv = if (ev.fields.isEmpty()) "" else " " + ev.fields.entries.joinToString(" ") { "${it.key}=${it.value}" }
                    appendLine("$ts [${ev.category}] ${ev.action}$kv")
                }
            }
            if (visibleEvents.isEmpty() && noiseCountSnapshot.isEmpty()) {
                appendLine("(暂无结构化事件)")
            } else {
                for (ev in visibleEvents) {
                    val ts = fmt.format(Date(ev.timestampMs))
                    val kv = if (ev.fields.isEmpty()) "" else " " + ev.fields.entries.joinToString(" ") { "${it.key}=${it.value}" }
                    appendLine("$ts [${ev.category}] ${ev.action}$kv")
                }
            }
            appendLine()
            appendLine("[3. 引擎审计阶段流 (闭集汇总 + 折叠近 ${visibleAudits.size} 段)]")
            if (visibleAudits.isEmpty()) {
                appendLine("(暂无引擎审计记录)")
            } else {
                val summaryStr = stageCounts.entries.joinToString(" ") { "${it.key}=${it.value}" }
                appendLine("stageCounts: $summaryStr")
                for (row in visibleAudits) {
                    val ts = fmt.format(Date(row.firstTsMs))
                    val suffix = if (row.count > 1) " (x${row.count})" else ""
                    appendLine("$ts [${row.code}] ${AUDIT_STAGE_TEMPLATES[row.code] ?: "engine_event"}$suffix")
                }
            }
            appendLine()
            appendLine("[4. 脱敏账单摘要 (聚合共 ${safeTxLines.size} 条)]")
            if (aggregatedTxLines.isEmpty()) {
                appendLine("(暂无活跃账单)")
            } else {
                aggregatedTxLines.entries
                    .sortedByDescending { it.value }
                    .forEach { (line, count) ->
                        val suffix = if (count > 1) " (x$count)" else ""
                        appendLine("$line$suffix")
                    }
            }
        }.trimEnd()
    }

    private fun DiagnosticEvent.lastTsMsOrSelf(): Long = timestampMs

    companion object {
        const val MAX_MERGED_COUNT_BOUND = 99
        const val MAX_RECENT_NOISY_A11Y = 5
        const val MAX_EXPORTED_CRITICAL_A11Y = 20
        const val MAX_NOISY_A11Y_BUCKETS = 64
        const val MAX_NOISY_A11Y_BUCKET_COUNT = 9999
        const val MAX_NOISY_A11Y_TOTAL_COUNT = 999_999
        private val NOISY_A11Y_STAGES = setOf(
            "empty_texts", "window_id_mismatch", "no_anchor", "null_root"
        )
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

        private val ALLOWED_CATEGORIES = setOf("INTENT", "OCR", "USER_OP", "LEDGER", "SYSTEM", "A11Y", "NOTIFY", "PERM")
        private val ALLOWED_ACTIONS = setOf(
            "EXTERNAL_INTAKE", "EXTERNAL_INTAKE_IGNORED",
            "WECHAT_LINK_DETECTED", "WECHAT_LINK_CONFIRMED", "WECHAT_LINK_CANCELLED", "WECHAT_LINK_DOWNLOAD",
            "COMMIT", "UNDO", "EDIT", "IGNORE", "RESCUE", "MERGE", "SPLIT", "EXPORT",
            "SCAN", "INGEST", "SKIP", "REJECT", "OPEN_SETTINGS", "SMS_REPOST_SHAPE", "OVERFLOW_GAP"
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
            "NONE", "TIMEOUT", "SECURITY", "OOM", "UNSUPPORTED", "CANCELLED", "IO_ERROR",
            "INVALID_URL", "REDIRECT_BLOCKED", "HTTP_ERROR", "HTML_OR_JSON_REJECTED",
            "ENCRYPTED_ARCHIVE", "SIZE_EXCEEDED", "NETWORK_ERROR", "PARSE_FAILED", "BUSY",
            "URL_EMPTY", "URL_TOO_LONG", "URL_WHITESPACE", "URL_MALFORMED", "URL_BAD_SCHEME",
            "URL_USERINFO", "URL_EXPLICIT_PORT", "URL_BAD_HOST", "URL_FRAGMENT", "URL_BAD_PATH",
            "URL_NO_QUERY", "URL_MULTI_PARAM", "URL_BAD_QUERY_KEY", "URL_TOKEN_LEN", "URL_TOKEN_CHAR",
            "NO_CLASS_EVIDENCE", "UNTRUSTED_CLASS", "BLOCKED_UI", "STALE_SESSION"
        )
        private val ALLOWED_WINDOW_BUCKETS = setOf(
            "None", "BlockedUI", "WalletOrderUI", "RemittanceUI", "LuckyMoneyUI",
            "BillDetailUI", "WalletPayUI", "WebViewUI", "MiniProgramUI", "DialogUI", "OtherUI"
        )
        private val ALLOWED_SCAN_STAGES = setOf(
            "accepted", "no_anchor", "deduped", "stale_session", "empty_texts",
            "unsafe_snapshot", "disallowed_event_package", "null_root",
            "root_package_mismatch", "window_id_mismatch", "blocked_window_class",
            "budget_truncated", "truncated", "password_field", "child_read_error",
            "rebind_pending", "rebind_superseded", "rebind_active_changed", "rebind_accepted", "rebind_rejected",
            "no_uri", "unsupported_uri", "other"
        )
        private val ALLOWED_SCHEMES = setOf("CONTENT", "FILE", "HTTP", "EMPTY", "OTHER")
        private val ALLOWED_PKG_BUCKETS = setOf("WECHAT", "ALIPAY", "BANK", "SMS", "CONSUMER", "OTHER")
        private val ALLOWED_EVENT_KINDS = setOf("WINDOW_STATE", "WINDOW_CONTENT", "REBIND", "UNKNOWN")
        private val ALLOWED_WIN_ID_STATES = setOf("UNKNOWN_ID", "SAME_ID", "MISMATCH", "REBIND_DISALLOWED")
        private val ALLOWED_EVIDENCE_STATES = setOf(
            "NO_ACTIVE_WINDOW", "NONE", "TRUSTED", "OTHER_UI", "BLOCKED_UI", "STALE_SESSION"
        )
        private val ALLOWED_SMS_KEY_SHAPES = setOf("SAME_KEY", "SUMMARY_LEAF", "DISTINCT_KEY")
        private val ALLOWED_SMS_WHEN_SHAPES = setOf("WHEN_EQ", "WHEN_DIFF", "WHEN_MISSING")
        private val ALLOWED_SMS_GROUP_SHAPES = setOf("GROUP_EQ", "GROUP_DIFF", "GROUP_NONE")

        private val BOUNDED_INT_KEYS = setOf(
            "uriCount", "truncated", "rejected", "mergedCount", "elapsedMs",
            "candidateCount", "revision", "sourceCount", "visitedNodes", "textCount", "droppedCount"
        )

        private val AUDIT_STAGE_TEMPLATES: Map<String, String> = mapOf(
            "INGEST" to "notification_ingested",
            "CAPTURE" to "notification_captured",
            "UNPACK" to "grouped_notification_unpacked",
            "DEDUP" to "buffer_dedup_matched",
            "DEDUP_MERGE" to "buffer_dedup_merged",
            "AI_DECISION" to "ledger_decision_computed",
            "SANITIZE" to "privacy_redaction_applied",
            "OFFLINE_QUEUE" to "queued_offline",
            "OFFLINE_REPLAY" to "offline_queue_replayed",
            "SPLIT_LINK" to "split_funding_linked",
            "CROSS_CHANNEL_REVIEW" to "cross_channel_review_flagged",
            "SAME_CHANNEL_REPOST_REVIEW" to "same_channel_repost_review_flagged",
            "AUTO_MERGE" to "high_confidence_auto_merged",
            "SPLIT_BLOCKED" to "split_blocked_post_merge_modified",
            "AI_GATE_PAUSED" to "ai_gatekeeper_auth_paused",
            "NOTIFY_GAP" to "notification_overflow_gap",
            "MIRROR" to "mirror_transfer_netted",
            "MIRROR_NETTING" to "mirror_transfer_netted",
            "RECORD" to "transaction_recorded",
            "USER_EDIT" to "user_edited_tx",
            "USER_IGNORE" to "user_ignored_tx",
            "USER_RESCUE" to "user_rescued_tx",
            "USER_UNDO" to "user_undid_change",
            "USER_SPLIT" to "user_split_merged_tx",
            "USER_MERGE" to "user_merged_tx",
            "USER_RULE" to "user_merchant_rule_updated",
            "SCREEN_INGEST" to "screen_capture_ingested",
            "SCREEN_BACKFILL" to "screen_capture_backfilled",
            "SCREEN_DIAG" to "screen_scan_diagnostic",
            "SCREEN_SKIP" to "screen_capture_skipped",
            "ACCESSIBILITY" to "accessibility_service_state",
            "SERVICE" to "notification_service_state",
            "OFFICIAL_IMPORT" to "official_bill_imported",
            "BILL_IMPORT" to "official_bill_imported",
            "BILL_MERGE" to "official_bill_merged",
            "OCR_COMMIT" to "ocr_candidate_committed",
            "OCR_MERGE" to "ocr_candidate_merged",
            "OCR_DIAG" to "ocr_pipeline_diagnostic",
            "CONFIG" to "local_config_updated",
            "BACKUP" to "backup_or_restore_op",
            "RESTORE_REPLAY_ERR" to "restore_replay_error",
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
                base == "text/csv" || base == "application/csv" ||
                    base == "text/comma-separated-values" || base == "text/x-comma-separated-values" ||
                    base == "text/tab-separated-values" -> "CSV"
                base == "application/vnd.ms-excel" || base == "application/x-excel" ||
                    base == "application/msexcel" ||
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
                "windowBucket" -> raw.takeIf { it in ALLOWED_WINDOW_BUCKETS } ?: "OtherUI"
                "stage" -> raw.lowercase(Locale.US).takeIf { it in ALLOWED_SCAN_STAGES } ?: "other"
                "scheme" -> projectScheme(raw)
                "pkgBucket" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_PKG_BUCKETS } ?: "OTHER"
                "eventKind" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_EVENT_KINDS } ?: "UNKNOWN"
                "winIdState" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_WIN_ID_STATES } ?: "UNKNOWN_ID"
                "evidenceState" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_EVIDENCE_STATES } ?: "NONE"
                "keyShape" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_SMS_KEY_SHAPES } ?: "DISTINCT_KEY"
                "whenShape" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_SMS_WHEN_SHAPES } ?: "WHEN_MISSING"
                "groupShape" -> raw.uppercase(Locale.US).takeIf { it in ALLOWED_SMS_GROUP_SHAPES } ?: "GROUP_NONE"
                else -> null
            }
        }

        private fun projectScheme(raw: String): String {
            val lower = raw.trim().lowercase(Locale.US)
            return when {
                lower.isEmpty() -> "EMPTY"
                lower == "content" -> "CONTENT"
                lower == "file" -> "FILE"
                lower == "http" || lower == "https" -> "HTTP"
                else -> "OTHER"
            }
        }
    }
}

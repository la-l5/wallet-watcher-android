package com.walletwatcher.app.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.walletwatcher.app.core.PersonalDiagnosticSink
import com.walletwatcher.app.core.SecureKeyCipher
import java.io.File
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Active `personalDebug`-only factory.
 * Never compiled into public CI `debug` or `release` APKs.
 */
object PersonalDiagFactory {
    fun create(context: Context): PersonalDiagnosticSink {
        val dir = File(context.noBackupFilesDir, "personal_diag")
        val store = PersonalRawDiagnosticStore(
            storageDir = dir,
            cipher = AndroidKeyStorePersonalDiagCipher()
        )
        return PersonalRawDiagnosticController(store)
    }
}

internal class PersonalRawDiagnosticController(
    internal val store: PersonalRawDiagnosticStore
) : PersonalDiagnosticSink {

    @Volatile
    private var mainUiRefresher: java.lang.ref.WeakReference<() -> Unit>? = null

    override val isPersonalBuild: Boolean = true

    override fun isSamplingActive(): Boolean = store.isSamplingActive()

    override fun onAppCreated(context: Context) {
        val now = System.currentTimeMillis()
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = now,
                kind = "LIFECYCLE",
                sourceRole = "SYSTEM",
                pkg = context.packageName,
                decision = "APP_START",
                reasonCode = "SDK_${Build.VERSION.SDK_INT}",
                hasRawBody = false
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val exits = runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val list = am?.getHistoricalProcessExitReasons(context.packageName, 0, 5).orEmpty()
                list.map { info ->
                    // Strictly closed-set reason enum + timestamp ONLY; never read traceInputStream or description.
                    ExitReasonSample(
                        timestampMs = info.timestamp,
                        reasonCode = mapExitReasonClosedSet(info.reason)
                    )
                }
            }.getOrDefault(emptyList())
            store.recordExitReasons(exits)
        }
    }

    override fun onServiceLifecycle(service: String, event: String, detail: String) {
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = System.currentTimeMillis(),
                kind = "LIFECYCLE",
                sourceRole = "SYSTEM",
                pkg = service.take(40),
                decision = event.take(40),
                reasonCode = detail.take(64).ifBlank { event.take(40) },
                hasRawBody = false
            )
        )
    }

    override fun onNotificationCandidate(
        pkg: String,
        appName: String,
        sourceType: String,
        isDefaultSmsApp: Boolean,
        isKnownFinancePackage: Boolean,
        channelId: String,
        category: String,
        isMessagingStyle: Boolean,
        isGroupConversation: Boolean,
        isGroupSummary: Boolean,
        notifKeyHash: String,
        title: String,
        content: String,
        textLines: List<String>,
        timestampMs: Long,
        decision: String
    ) {
        if (!store.isSamplingActive()) return
        val policy = PersonalRawCapturePolicy.evaluateNotification(
            pkg = pkg,
            appName = appName,
            sourceType = sourceType,
            isDefaultSmsApp = isDefaultSmsApp,
            channelId = channelId,
            category = category,
            isMessagingStyle = isMessagingStyle,
            isGroupConversation = isGroupConversation,
            isGroupSummary = isGroupSummary,
            title = title,
            content = content,
            textLines = textLines
        )
        val meta = linkedMapOf(
            "sourceType" to sourceType,
            "summary" to isGroupSummary.toString(),
            "knownFin" to isKnownFinancePackage.toString()
        ).apply {
            if (notifKeyHash.isNotEmpty()) put("keyHash", notifKeyHash.take(12))
            if (channelId.isNotEmpty()) put("channel", channelId.take(48))
        }
        when (policy.disposition) {
            CaptureDisposition.CAPTURE_RAW -> {
                store.enqueueRecord(
                    PersonalDiagRecord(
                        timestampMs = timestampMs,
                        kind = "NOTIF_RAW",
                        sourceRole = policy.sourceRole,
                        pkg = pkg,
                        decision = decision,
                        reasonCode = policy.reasonCode,
                        hasRawBody = true,
                        title = title,
                        content = content,
                        lines = textLines,
                        meta = meta
                    )
                )
            }
            CaptureDisposition.CLOSED_SET_AND_EPHEMERAL -> {
                store.enqueueRecord(
                    PersonalDiagRecord(
                        timestampMs = timestampMs,
                        kind = "NOTIF_META",
                        sourceRole = policy.sourceRole,
                        pkg = pkg,
                        decision = decision,
                        reasonCode = policy.reasonCode,
                        hasRawBody = false,
                        meta = meta
                    )
                )
                store.offerEphemeralUnknown(
                    EphemeralUnknownCandidate(
                        timestampMs = timestampMs,
                        pkg = pkg,
                        appName = appName,
                        sourceRole = policy.sourceRole,
                        title = title,
                        content = content,
                        lines = textLines,
                        decision = decision
                    )
                )
            }
            CaptureDisposition.CLOSED_SET_ONLY -> {
                store.enqueueRecord(
                    PersonalDiagRecord(
                        timestampMs = timestampMs,
                        kind = "NOTIF_META",
                        sourceRole = policy.sourceRole,
                        pkg = pkg,
                        decision = decision,
                        reasonCode = policy.reasonCode,
                        hasRawBody = false,
                        meta = meta
                    )
                )
            }
        }
    }

    override fun onNotificationEngineDecision(
        pkg: String,
        sourceType: String,
        timestampMs: Long,
        decision: String,
        detail: String
    ) {
        if (!store.isSamplingActive()) return
        // Engine stage NEVER records raw text (raw capture is strictly gated once at listener with full OS metadata).
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = timestampMs,
                kind = "ENGINE_DECISION",
                sourceRole = if (sourceType == "sms") "SMS" else "ENGINE",
                pkg = pkg,
                decision = decision.take(48),
                reasonCode = detail.take(64).ifBlank { decision.take(48) },
                hasRawBody = false,
                meta = mapOf("sourceType" to sourceType.take(24))
            )
        )
    }

    override fun onAccessibilityOutcome(
        pkg: String,
        windowBucket: String,
        stage: String,
        hasPasswordField: Boolean,
        isSafeToParse: Boolean,
        collectedLines: List<String>,
        timestampMs: Long
    ) {
        if (!store.isSamplingActive()) return
        val policy = PersonalRawCapturePolicy.evaluateAccessibility(
            windowBucket = windowBucket,
            hasPasswordField = hasPasswordField,
            isSafeToParse = isSafeToParse,
            collectedLines = collectedLines
        )
        val allowRaw = policy.disposition == CaptureDisposition.CAPTURE_RAW && collectedLines.isNotEmpty()
        store.enqueueRecord(
            PersonalDiagRecord(
                timestampMs = timestampMs,
                kind = if (allowRaw) "A11Y_RAW" else "A11Y_META",
                sourceRole = "A11Y",
                pkg = pkg,
                decision = stage,
                reasonCode = policy.reasonCode,
                hasRawBody = allowRaw,
                lines = if (allowRaw) collectedLines else emptyList(),
                meta = mapOf("windowBucket" to windowBucket, "lineCount" to collectedLines.size.toString())
            )
        )
    }

    override fun onLedgerCleared(nowMs: Long): Boolean {
        return store.clearAll(nowMs)
    }

    override fun attachMainUi(
        activity: AppCompatActivity,
        rootContainer: ViewGroup,
        insertIndex: Int
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val exportLauncher = activity.registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain")
        ) { uri ->
            if (uri == null) return@registerForActivityResult
            Thread {
                val res = runCatching {
                    val content = store.exportAllAsText()
                    activity.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    } ?: error("无法打开导出文件流")
                    content.length
                }
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    res.onSuccess { len ->
                        Toast.makeText(activity, "个人原文诊断已导出（${(len + 1023) / 1024} KB）", Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        Toast.makeText(activity, "导出失败：${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        val banner = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#FEF3C7"))
            setPadding(dp(10), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(10), dp(6), dp(10), 0)
            }
        }

        val tvStatus = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#92400E"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnToggle = Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#B45309"))
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }

        val btnManage = Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
            text = "导出/清空"
            textSize = 11.5f
            setTextColor(Color.parseColor("#1D4ED8"))
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }

        fun refreshBanner() {
            val st = store.getStatusSnapshot()
            if (st.samplingActive) {
                banner.setBackgroundColor(Color.parseColor("#FEF3C7"))
                tvStatus.text = "个人原文采样中 · 共 ${st.recordCount} 条（原文 ${st.rawBodyCount}）"
                btnToggle.text = "暂停"
            } else {
                banner.setBackgroundColor(Color.parseColor("#E2E8F0"))
                tvStatus.text = "个人原文采样已暂停 · 共 ${st.recordCount} 条"
                btnToggle.text = "恢复"
            }
        }

        btnToggle.setOnClickListener {
            val nextPaused = store.isSamplingActive()
            btnToggle.isEnabled = false
            Thread {
                val ok = store.setPaused(nextPaused)
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    btnToggle.isEnabled = true
                    refreshBanner()
                    val msg = when {
                        !ok -> "保存采样开关失败"
                        nextPaused -> "已暂停个人原文采样"
                        else -> "已恢复个人原文采样"
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            }.start()
        }

        btnManage.setOnClickListener {
            refreshBanner()
            showManageDialog(activity, exportLauncher) { refreshBanner() }
        }

        banner.addView(tvStatus)
        banner.addView(btnToggle)
        banner.addView(btnManage)
        rootContainer.addView(banner, insertIndex.coerceIn(0, rootContainer.childCount))
        val refresher: () -> Unit = {
            if (!activity.isDestroyed && !activity.isFinishing) {
                activity.runOnUiThread {
                    if (!activity.isDestroyed && !activity.isFinishing) refreshBanner()
                }
            }
        }
        // Pin refresher lifetime to the banner view so it is neither GC'd prematurely nor leaks the Activity
        banner.tag = refresher
        mainUiRefresher = java.lang.ref.WeakReference(refresher)
        refreshBanner()
    }

    override fun refreshMainUi() {
        mainUiRefresher?.get()?.invoke()
    }

    private fun showManageDialog(
        activity: AppCompatActivity,
        exportLauncher: androidx.activity.result.ActivityResultLauncher<String>,
        onChanged: () -> Unit
    ) {
        val st = store.getStatusSnapshot()
        val unknowns = store.listEphemeralUnknowns()
        val msg = buildString {
            appendLine("当前构建：personalDebug（仅个人本地使用，公开包零代码）")
            appendLine("采样状态：${if (st.samplingActive) "运行中（默认开启，7天滚动）" else "已暂停"}")
            appendLine("本地加密记录：${st.recordCount} 条（含可信交易原文 ${st.rawBodyCount} 条）")
            appendLine("内存待选未知渠道：${unknowns.size} 条（仅内存暂存，点下方按钮才单条落盘）")
            appendLine()
            appendLine("已自动剔除：微信私聊/群聊、含验证码/OTP、密码页。")
        }.trimEnd()

        val builder = AlertDialog.Builder(activity)
            .setTitle("个人原文黑匣子管理")
            .setMessage(msg)
            .setPositiveButton("导出文件") { _, _ ->
                val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                exportLauncher.launch("wallet_watcher_personal_diag_$stamp.txt")
            }
            .setNeutralButton("一键复制") { _, _ ->
                Thread {
                    val text = store.exportAllAsText()
                    activity.runOnUiThread {
                        if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ww_personal_diag", text))
                        Toast.makeText(activity, "已复制个人诊断原文（严禁直接提交公开仓库）", Toast.LENGTH_LONG).show()
                    }
                }.start()
            }
            .setNegativeButton("清空采样") { _, _ ->
                Thread {
                    val ok = store.clearAll()
                    activity.runOnUiThread {
                        if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                        onChanged()
                        Toast.makeText(
                            activity,
                            if (ok) "已彻底清空个人原文采样并推进清除水位" else "清空个人采样写盘失败，请检查存储后重试",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.start()
            }

        val dialog = builder.create()
        if (unknowns.isNotEmpty()) {
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val p = (16 * activity.resources.displayMetrics.density).toInt()
                setPadding(p, p / 2, p, p / 2)
            }
            container.addView(TextView(activity).apply {
                text = msg
                textSize = 12.5f
            })
            val btnPickUnknown = Button(activity).apply {
                text = "单条留存未知来源候选（${unknowns.size} 条可选）"
                setOnClickListener {
                    dialog.dismiss()
                    showPickSingleUnknownDialog(activity, unknowns, onChanged)
                }
            }
            container.addView(btnPickUnknown)
            dialog.setMessage(null)
            dialog.setView(ScrollView(activity).apply { addView(container) })
        }
        dialog.show()
    }

    private fun showPickSingleUnknownDialog(
        activity: AppCompatActivity,
        unknowns: List<EphemeralUnknownCandidate>,
        onChanged: () -> Unit
    ) {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val labels = unknowns.map { c ->
            "${fmt.format(Date(c.timestampMs))} [${c.appName}] ${c.title.take(18)} · ${c.content.take(24)}"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("选择单条未知来源本地留存")
            .setItems(labels) { _, which ->
                val chosen = unknowns.getOrNull(which) ?: return@setItems
                Thread {
                    val ok = store.saveSingleUnknownCandidate(chosen.id)
                    activity.runOnUiThread {
                        if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                        onChanged()
                        Toast.makeText(
                            activity,
                            if (ok) "已单条留存至加密本地诊断库" else "留存失败（条目可能已过期或清空）",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun mapExitReasonClosedSet(reason: Int): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            when (reason) {
                ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
                ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                ApplicationExitInfo.REASON_OTHER -> "OTHER"
                ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
                else -> "OTHER_$reason"
            }
        } else {
            "UNSUPPORTED_SDK"
        }
    }
}

private class AndroidKeyStorePersonalDiagCipher : SecureKeyCipher {

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        cipher.updateAAD(aad)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(iv.size + ciphertext.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ciphertext, 0, this, iv.size, ciphertext.size)
        }
    }

    override fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray {
        if (ciphertextWithIv.size <= IV_LEN + 16) error("Ciphertext too short")
        val iv = ciphertextWithIv.copyOfRange(0, IV_LEN)
        val payload = ciphertextWithIv.copyOfRange(IV_LEN, ciphertextWithIv.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(payload)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "wallet_watcher_personal_diag_v1"
        private const val IV_LEN = 12
    }
}

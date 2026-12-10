package com.walletwatcher.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.service.notification.NotificationListenerService
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.walletwatcher.app.BuildConfig
import com.walletwatcher.app.R
import com.walletwatcher.app.WalletApp
import com.walletwatcher.app.core.AiClient
import com.walletwatcher.app.core.AiConfig
import com.walletwatcher.app.core.ApkInstallPreflight
import com.walletwatcher.app.core.AppUpdater
import com.walletwatcher.app.core.BackupCodec
import com.walletwatcher.app.core.BackupException
import com.walletwatcher.app.core.BillImportException
import com.walletwatcher.app.core.BillImportReport
import com.walletwatcher.app.core.BillPasswordRequiredException
import com.walletwatcher.app.core.BillWrongPasswordException
import com.walletwatcher.app.core.DeepSeekClassifierClient
import com.walletwatcher.app.core.DeepSeekClassifyResult
import com.walletwatcher.app.core.DeepSeekMerchantPrepareResult
import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.EditTransactionResult
import com.walletwatcher.app.core.ExternalIntentGuard
import com.walletwatcher.app.core.ExternalPayloadKind
import com.walletwatcher.app.core.LedgerCsvExporter
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.MoneyMath
import com.walletwatcher.app.core.OfficialBillImporter
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ReleaseUpdateInfo
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.SourceLinkRole
import com.walletwatcher.app.core.Transaction
import com.walletwatcher.app.core.TransactionChange
import com.walletwatcher.app.core.TransactionSource
import com.walletwatcher.app.core.TransactionSourceLink
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.ValidatedWeChatBillLink
import com.walletwatcher.app.core.WeChatBillLinkDownloader
import com.walletwatcher.app.core.WeChatLinkDownloadResult
import com.walletwatcher.app.core.WeChatLinkParseResult
import com.walletwatcher.app.core.UpdateCheckResult
import com.walletwatcher.app.core.UserProfile
import com.walletwatcher.app.core.VerifiedApkArchive
import com.walletwatcher.app.ocr.OcrBillCandidate
import com.walletwatcher.app.ocr.OcrBillCandidateParser
import com.walletwatcher.app.ocr.OcrBillParseOutcome
import com.walletwatcher.app.ocr.OcrBitmapLoader
import com.walletwatcher.app.ocr.OcrBudgetConfig
import com.walletwatcher.app.ocr.OcrEngineException
import com.walletwatcher.app.service.WalletNotificationListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private val app: WalletApp
        get() = application as WalletApp

    private enum class Tab { LEDGER, IGNORED, LOGS }
    private var currentTab = Tab.LEDGER
    private var filterNeedsReviewOnly: Boolean = false

    private lateinit var tvServiceStatus: TextView
    private lateinit var btnPermissionPipeline: Button
    private lateinit var btnScreenEnhance: Button
    private lateinit var bannerPermissionTodo: LinearLayout
    private lateinit var tvBannerTodo: TextView
    private lateinit var tvNetExpense: TextView
    private lateinit var tvIncome: TextView
    private lateinit var tvBalance: TextView
    private lateinit var tvSubStats: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var tabLedger: Button
    private lateinit var tabIgnored: Button
    private lateinit var tabLogs: Button
    private lateinit var ledgerToolbarScroll: HorizontalScrollView
    private lateinit var ledgerToolbar: LinearLayout
    private lateinit var btnFilterAll: Button
    private lateinit var btnFilterNeedsReview: Button
    private lateinit var btnQuickOcrImport: Button
    private lateinit var btnQuickImportBill: Button
    private lateinit var btnQuickExportCsv: Button
    private lateinit var logToolbar: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: TransactionAdapter

    private var ocrJob: kotlinx.coroutines.Job? = null
    private var wechatLinkJob: kotlinx.coroutines.Job? = null
    private val activeWeChatLinkAbort = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
    private val aiClassifyCoordinator = com.walletwatcher.app.core.AiClassifyRequestCoordinator()
    private val ocrBatchBusy = AtomicBoolean(false)
    private val externalBillIntakeBusy = AtomicBoolean(false)
    private val restoreInProgress = AtomicBoolean(false)

    private fun dispatchDetachedAiCancel(detached: com.walletwatcher.app.core.AiClassifyRequestCoordinator.DetachedCancel?) {
        if (detached == null) return
        detached.job?.cancel()
        detached.abortFn?.let { fn ->
            app.appScope.launch(Dispatchers.IO) { runCatching { fn() } }
        }
    }

    private val cloudAiInvalidationListener: () -> Unit = {
        dispatchDetachedAiCancel(aiClassifyCoordinator.detachActiveForCancel())
    }

    private var activePipelineRefresher: (() -> Unit)? = null

    private val screenJob = kotlinx.coroutines.SupervisorJob()
    private val screenScope = kotlinx.coroutines.CoroutineScope(screenJob + Dispatchers.IO)

    private var pendingBackupPassword: CharArray? = null
    private var updateJob: kotlinx.coroutines.Job? = null
    private var pendingInstallArchive: VerifiedApkArchive? = null

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pwd = pendingBackupPassword
        pendingBackupPassword = null
        if (uri == null || pwd == null) {
            pwd?.fill('\u0000')
            return@registerForActivityResult
        }
        screenScope.launch {
            try {
                val encrypted = app.backupManager.exportEncryptedBackup(pwd)
                contentResolver.openOutputStream(uri)?.use { it.write(encrypted) }
                    ?: error("无法打开导出文件写入流")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "加密备份已导出（${encrypted.size / 1024}KB）",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                pwd.fill('\u0000')
            }
        }
    }

    private val restoreBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        promptPasswordDialog(
            title = "输入备份密码以恢复账本",
            hint = "原账本在校验全部通过前不会被修改"
        ) { pwd ->
            if (!restoreInProgress.compareAndSet(false, true)) {
                pwd.fill('\u0000')
                Toast.makeText(this@MainActivity, "正在恢复账本，请等待完成后再试", Toast.LENGTH_SHORT).show()
                return@promptPasswordDialog
            }
            screenScope.launch {
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use {
                        BackupCodec.readBoundedBytes(it, BackupCodec.MAX_CONTAINER_BYTES)
                    } ?: throw BackupException("无法读取备份文件")
                    // Disable cloud AI BEFORE restore; abort restore if persisting disabled state fails
                    try {
                        app.cloudAiStore.disableBeforeRestoreOrThrow()
                    } catch (e: Exception) {
                        throw BackupException("恢复前禁用云端 AI 配置落盘失败，已中止恢复以保障安全")
                    }
                    val report = app.backupManager.restoreEncryptedBackup(bytes, pwd)
                    val summaryLine = report.currencyChecks.joinToString("，") { c ->
                        "${c.currency} ${c.txCount}笔/${MoneyMath.formatUnsignedMinor(c.totalAmountMinor, c.currency, c.scale)}"
                    }
                    withContext(Dispatchers.Main) {
                        refreshUi()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("账本恢复并校验成功")
                            .setMessage(
                                "已恢复 ${report.transactionCount} 笔账单、${report.sourceCount} 条来源证据、${report.pendingQueueCount} 条待处理队列。\n" +
                                    "分币种核对：$summaryLine"
                            )
                            .setPositiveButton("确定", null)
                            .show()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@MainActivity,
                            "恢复未生效（原账本保持完整）：${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } finally {
                    pwd.fill('\u0000')
                    restoreInProgress.set(false)
                }
            }
        }
    }

    private val importBillLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val displayName = queryDisplayName(uri)
        screenScope.launch {
            try {
                val bytes = readBoundedUriBytes(uri, OfficialBillImporter.MAX_IMPORT_FILE_BYTES)
                runOfficialBillImport(bytes, displayName, password = null)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed && !isFinishing) {
                        Toast.makeText(
                            this@MainActivity,
                            "读取账单文件失败：${e.message ?: e.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private val pickOcrImagesLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(OcrBudgetConfig.MAX_BATCH_IMAGES)
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val capped = uris.distinct().take(OcrBudgetConfig.MAX_BATCH_IMAGES)
        if (uris.size > OcrBudgetConfig.MAX_BATCH_IMAGES) {
            Toast.makeText(
                this,
                "单次最多识别 ${OcrBudgetConfig.MAX_BATCH_IMAGES} 张截图，已截取前 ${OcrBudgetConfig.MAX_BATCH_IMAGES} 张",
                Toast.LENGTH_LONG
            ).show()
        }
        startManualOcrBatch(capped)
    }

    private val exportCsvLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        screenScope.launch {
            try {
                val allTxs = app.engine.store.listTransactions(limit = Int.MAX_VALUE)
                    .filter { it.status != TxStatus.REVERTED }
                val csvBytes = LedgerCsvExporter.exportToCsvBytes(allTxs, includeIgnored = true)
                contentResolver.openOutputStream(uri)?.use { it.write(csvBytes) }
                    ?: error("无法打开 CSV 写入流")
                withContext(Dispatchers.Main) {
                    if (!isDestroyed && !isFinishing) {
                        Toast.makeText(
                            this@MainActivity,
                            "CSV 账单已导出（共 ${allTxs.size} 笔，UTF-8 BOM 兼容 Excel/WPS）",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed && !isFinishing) {
                        Toast.makeText(this@MainActivity, "CSV 导出失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private val engineListener: () -> Unit = {
        runOnUiThread { if (!isDestroyed && !isFinishing) refreshUi() }
    }

    private val serviceStateListener: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                refreshUi()
                activePipelineRefresher?.invoke()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        app.personalDiag.attachMainUi(this, findViewById(R.id.mainRoot), 1)
        setupWindowInsets()
        setupListeners()
        requestPostNotificationIfNeeded()
        app.engine.addOnChangeListener(engineListener)
        app.addServiceStateListener(serviceStateListener)
        app.cloudAiStore.addInvalidationListener(cloudAiInvalidationListener)
        refreshUi()
        if (savedInstanceState == null) {
            handleExternalIntakeIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalIntakeIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (PermissionRouter.isNotificationListenerGranted(this) && !app.isListenerConnected) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(this, WalletNotificationListenerService::class.java)
                )
            }
        }
        refreshUi()
        activePipelineRefresher?.invoke()
        resumePendingApkInstallIfAuthorized()
    }

    override fun onDestroy() {
        app.engine.removeOnChangeListener(engineListener)
        app.removeServiceStateListener(serviceStateListener)
        app.cloudAiStore.removeInvalidationListener(cloudAiInvalidationListener)
        activePipelineRefresher = null
        refreshJob?.cancel()
        updateJob?.cancel()
        ocrJob?.cancel()
        dispatchDetachedAiCancel(aiClassifyCoordinator.detachActiveForCancel())
        activeWeChatLinkAbort.getAndSet(null)?.let { abortFn ->
            app.appScope.launch(Dispatchers.IO) { runCatching { abortFn() } }
        }
        wechatLinkJob?.cancel()
        pendingInstallArchive = null
        screenJob.cancel()
        pendingBackupPassword?.fill('\u0000')
        pendingBackupPassword = null
        super.onDestroy()
    }

    private fun bindViews() {
        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        btnPermissionPipeline = findViewById(R.id.btnPermissionPipeline)
        btnScreenEnhance = findViewById(R.id.btnScreenEnhance)
        bannerPermissionTodo = findViewById(R.id.bannerPermissionTodo)
        tvBannerTodo = findViewById(R.id.tvBannerTodo)
        tvNetExpense = findViewById(R.id.tvNetExpense)
        tvIncome = findViewById(R.id.tvIncome)
        tvBalance = findViewById(R.id.tvBalance)
        tvSubStats = findViewById(R.id.tvSubStats)
        tvEmpty = findViewById(R.id.tvEmpty)
        tabLedger = findViewById(R.id.tabLedger)
        tabIgnored = findViewById(R.id.tabIgnored)
        tabLogs = findViewById(R.id.tabLogs)
        ledgerToolbarScroll = findViewById(R.id.ledgerToolbarScroll)
        ledgerToolbar = findViewById(R.id.ledgerToolbar)
        btnFilterAll = findViewById(R.id.btnFilterAll)
        btnFilterNeedsReview = findViewById(R.id.btnFilterNeedsReview)
        btnQuickOcrImport = findViewById(R.id.btnQuickOcrImport)
        btnQuickImportBill = findViewById(R.id.btnQuickImportBill)
        btnQuickExportCsv = findViewById(R.id.btnQuickExportCsv)
        logToolbar = findViewById(R.id.logToolbar)
        recyclerView = findViewById(R.id.recyclerView)

        adapter = TransactionAdapter(
            onRescueClick = { tx -> showTransactionDetailSheet(tx) },
            onManageClick = { tx -> showTransactionDetailSheet(tx) },
            onDeepLinkClick = { tx -> openDeepLink(tx) }
        )
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter
    }

    private fun setupListeners() {
        btnPermissionPipeline.setOnClickListener {
            showPermissionPipelineDialog()
        }

        btnScreenEnhance.setOnClickListener {
            showPermissionPipelineDialog()
        }

        findViewById<Button>(R.id.btnBannerFix).setOnClickListener {
            showPermissionPipelineDialog()
        }

        findViewById<Button>(R.id.btnSelfTest).setOnClickListener {
            runBuiltInSelfTest()
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            showSettingsDialog()
        }

        tabLedger.setOnClickListener { switchTab(Tab.LEDGER) }
        tabIgnored.setOnClickListener { switchTab(Tab.IGNORED) }
        tabLogs.setOnClickListener { switchTab(Tab.LOGS) }

        btnFilterAll.setOnClickListener {
            if (filterNeedsReviewOnly) {
                filterNeedsReviewOnly = false
                refreshUi()
            }
        }
        btnFilterNeedsReview.setOnClickListener {
            if (!filterNeedsReviewOnly) {
                filterNeedsReviewOnly = true
                refreshUi()
            }
        }
        btnQuickOcrImport.setOnClickListener {
            pickOcrImagesLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        btnQuickImportBill.setOnClickListener {
            launchOfficialBillPicker()
        }
        btnQuickExportCsv.setOnClickListener {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            exportCsvLauncher.launch("wallet_watcher_ledger_$stamp.csv")
        }

        findViewById<Button>(R.id.btnCopySamples).setOnClickListener {
            showDiagnosticPreviewAndExportDialog()
        }

        findViewById<Button>(R.id.btnClearAll).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空所有本地记录？")
                .setMessage("仅清空账单、来源证据、内存缓冲和抓包日志，不会清空个人档案和设置。")
                .setPositiveButton("清空") { _, _ ->
                    app.appScope.launch {
                        app.diagnosticLogs.clear()
                        val diagCleared = app.engine.clearAllDataWithDiagResult()
                        if (!diagCleared) {
                            withContext(Dispatchers.Main) {
                                if (!isDestroyed && !isFinishing) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "账本已清空，但个人诊断存储清盘失败，请在顶部状态条重试清空",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun showDiagnosticPreviewAndExportDialog() {
        screenScope.launch {
            val allTxs = app.engine.store.listTransactions(limit = 500)
                .filter { it.status != TxStatus.REVERTED }
            val env = DiagnosticEnvSnapshot(
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                androidSdk = Build.VERSION.SDK_INT,
                manufacturer = Build.MANUFACTURER.orEmpty(),
                model = Build.MODEL.orEmpty(),
                listenerConnected = app.isListenerConnected,
                accessibilityConnected = app.isAccessibilityConnected,
                ignoringBatteryOpt = app.isIgnoringBatteryOptimizations(),
                aiMode = app.engine.aiConfig.mode,
                totalActiveTx = allTxs.count { it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW },
                needsReviewTx = allTxs.count { it.status == TxStatus.NEEDS_REVIEW },
                ignoredTx = allTxs.count { it.status == TxStatus.IGNORED },
                lastExitReason = app.getLastReadableExitReason()
            )
            val bundleText = app.diagnosticLogs.formatDiagnosticBundle(
                env = env,
                txSamples = app.engine.exportSanitizedDebugSamples(limit = 40),
                auditLogs = app.engine.store.listLogs(limit = 40)
            )
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                val pad = (14 * resources.displayMetrics.density).toInt()
                val tv = TextView(this@MainActivity).apply {
                    text = bundleText
                    textSize = 11f
                    setTextIsSelectable(true)
                    setPadding(pad, pad / 2, pad, pad / 2)
                }
                val scroll = ScrollView(this@MainActivity).apply {
                    addView(tv)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("脱敏诊断包预览（导出前核对）")
                    .setView(scroll)
                    .setPositiveButton("一键复制") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("wallet_watcher_diag", bundleText))
                        Toast.makeText(this@MainActivity, "已复制脱敏诊断包，可直接粘贴排查", Toast.LENGTH_LONG).show()
                    }
                    .setNeutralButton("系统分享") { _, _ ->
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Wallet Watcher 脱敏诊断包 (${BuildConfig.VERSION_NAME})")
                            putExtra(Intent.EXTRA_TEXT, bundleText)
                        }
                        runCatching {
                            startActivity(Intent.createChooser(shareIntent, "分享脱敏诊断包"))
                        }.onFailure {
                            Toast.makeText(this@MainActivity, "无可用分享应用，请使用一键复制", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        ledgerToolbarScroll.visibility = if (tab == Tab.LEDGER) View.VISIBLE else View.GONE
        logToolbar.visibility = if (tab == Tab.LOGS) View.VISIBLE else View.GONE
        refreshUi()
    }

    private fun setupWindowInsets() {
        val root = findViewById<View>(R.id.mainRoot)
        val topHeader = findViewById<View>(R.id.topHeaderBar)
        val rootBaseLeft = root.paddingLeft
        val rootBaseRight = root.paddingRight
        val headerBaseTop = topHeader.paddingTop
        val listBaseBottom = recyclerView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            root.setPadding(
                rootBaseLeft + sysBars.left,
                root.paddingTop,
                rootBaseRight + sysBars.right,
                root.paddingBottom
            )
            topHeader.setPadding(
                topHeader.paddingLeft,
                headerBaseTop + sysBars.top,
                topHeader.paddingRight,
                topHeader.paddingBottom
            )
            recyclerView.setPadding(
                recyclerView.paddingLeft,
                recyclerView.paddingTop,
                recyclerView.paddingRight,
                listBaseBottom + maxOf(sysBars.bottom, imeBottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private var refreshJob: kotlinx.coroutines.Job? = null

    private fun refreshUi() {
        val notifGranted = PermissionRouter.isNotificationListenerGranted(this)
        val batteryExempt = PermissionRouter.isIgnoringBatteryOptimizations(this)
        val screenEnabled = PermissionRouter.isAccessibilityServiceEnabled(this)
        val powerSave = app.isPowerSaveMode()

        val connText = when {
            !notifGranted -> "通知未开"
            app.isListenerConnected -> "通知守护中"
            powerSave -> "通知已断(省电模式)"
            else -> "通知已授权待重连"
        }
        val screenText = when {
            screenEnabled && app.isAccessibilityConnected -> "屏幕只读中"
            screenEnabled -> "屏幕已开"
            else -> "屏幕关(可选)"
        }
        val bufCount = app.engine.activeBufferCount()
        val cloudSettings = app.cloudAiStore.loadSettings()
        val engineStatusLabel = when {
            cloudSettings.enabled && cloudSettings.autoGateEnabled && cloudSettings.hasApiKey -> "DeepSeek 入账审单中"
            cloudSettings.enabled && cloudSettings.hasApiKey -> "DeepSeek 手动分类就绪"
            else -> app.engine.aiConfig.displayLabel
        }
        tvServiceStatus.text = "$connText · $screenText | $engineStatusLabel" +
            if (bufCount > 0) " | 缓冲($bufCount)" else ""
        app.personalDiag.refreshMainUi()

        val coreReadyCount = (if (notifGranted) 1 else 0) + (if (batteryExempt) 1 else 0)
        btnPermissionPipeline.text = if (coreReadyCount == 2) "权限已就绪 ✓" else "配权限 ($coreReadyCount/2)"
        btnScreenEnhance.text = if (screenEnabled) "屏幕增强: 开" else "屏幕增强: 关"

        if (coreReadyCount < 2) {
            bannerPermissionTodo.visibility = View.VISIBLE
            val missing = buildList {
                if (!notifGranted) add("通知使用权")
                if (!batteryExempt) add("忽略电池优化")
            }.joinToString("、")
            tvBannerTodo.text = "待开启：$missing（配置完返回即自动变绿）"
        } else {
            bannerPermissionTodo.visibility = View.GONE
        }

        refreshJob?.cancel()
        val tab = currentTab
        val onlyReview = filterNeedsReviewOnly
        refreshJob = screenScope.launch {
            val summary = app.engine.getSummary()
            val allTxs = app.engine.store.listTransactions().filter { it.status != TxStatus.REVERTED }
            val rows: List<ListRow> = when (tab) {
                Tab.LEDGER -> allTxs
                    .filter {
                        if (onlyReview) {
                            it.status == TxStatus.NEEDS_REVIEW
                        } else {
                            it.status == TxStatus.RECORDED || it.status == TxStatus.NEEDS_REVIEW
                        }
                    }
                    .map { ListRow.TxRow(it, isIgnoredTab = false) }
                Tab.IGNORED -> allTxs
                    .filter { it.status == TxStatus.IGNORED }
                    .map { ListRow.TxRow(it, isIgnoredTab = true) }
                Tab.LOGS -> app.engine.store.listLogs(120).map { ListRow.LogRow(it) }
            }

            withContext(Dispatchers.Main) {
                val cny = summary.byCurrency["CNY"]
                tvNetExpense.text = MoneyMath.formatSignedMinor(cny?.netPersonalExpenseMinor ?: 0L, "CNY", 2)
                tvIncome.text = MoneyMath.formatSignedMinor(cny?.totalIncomeMinor ?: 0L, "CNY", 2)
                tvBalance.text = MoneyMath.formatSignedMinor(cny?.netBalanceMinor ?: 0L, "CNY", 2)

                val dbKb = String.format(Locale.CHINA, "%.1f", summary.dbSizeBytes / 1024.0)
                val foreignNote = summary.byCurrency.values
                    .filter { it.currency != "CNY" && it.grossExpenseMinor > 0L }
                    .joinToString(" · ") { c ->
                        "${c.currency}支出 ${MoneyMath.formatUnsignedMinor(c.grossExpenseMinor, c.currency, c.scale)}"
                    }
                    .let { if (it.isBlank()) "" else " · $it" }

                val dedupNote = if ((cny?.suspectDuplicateExpenseMinor ?: 0L) > 0L) {
                    " · 去疑预估净支出 ${MoneyMath.formatUnsignedMinor(cny!!.estimatedDedupedNetMinor)}" +
                        "（待核对疑似重复差额 ${MoneyMath.formatUnsignedMinor(cny.suspectDuplicateExpenseMinor)}）"
                } else {
                    ""
                }
                val queueNote = when {
                    summary.offlineQueueCount > 0 && summary.pausedQueueCount > 0 ->
                        "待审队列 ${summary.offlineQueueCount}（${summary.pausedQueueCount} 暂停，点设置可本地入账）"
                    summary.offlineQueueCount > 0 ->
                        "待AI审核队列 ${summary.offlineQueueCount}"
                    else -> "队列 0"
                }

                tvSubStats.text = "总支出 ${MoneyMath.formatUnsignedMinor(cny?.grossExpenseMinor ?: 0L)}$dedupNote · " +
                    "退款 ${MoneyMath.formatUnsignedMinor(cny?.totalRefundMinor ?: 0L)} · " +
                    "AA/报销 ${MoneyMath.formatUnsignedMinor(cny?.totalOffsetMinor ?: 0L)} · " +
                    "待核对 ${summary.needsReviewCount} · 内部互转 ${summary.internalTransferCount} · " +
                    "广告/忽略 ${summary.otherIgnoredCount} · $queueNote · ${dbKb}KB$foreignNote"

                tabLedger.text = "主账本(${summary.recordedCount})"
                tabIgnored.text = "内部/忽略(${summary.ignoredCount})"
                ledgerToolbar.visibility = if (tab == Tab.LEDGER) View.VISIBLE else View.GONE
                btnFilterAll.text = "全部(${summary.recordedCount})"
                btnFilterNeedsReview.text = "待核对(${summary.needsReviewCount})"
                updateLedgerFilterStyles(onlyReview, summary.needsReviewCount)

                adapter.submitList(rows)
                if (rows.isEmpty()) {
                    tvEmpty.text = when {
                        tab == Tab.LEDGER && onlyReview -> "当前没有待核对账单，全部记录已归类清晰。"
                        tab == Tab.IGNORED -> "暂无内部互转或忽略提醒记录。"
                        tab == Tab.LOGS -> "暂无抓包或操作日志。"
                        else -> "暂无记录。请先点击上方“一键配权限”开启通知使用权，或点击“导入账单对账”补齐历史账单。"
                    }
                    tvEmpty.visibility = View.VISIBLE
                } else {
                    tvEmpty.visibility = View.GONE
                }
            }
        }
    }

    private fun updateLedgerFilterStyles(onlyReview: Boolean, reviewCount: Int) {
        val activeBg = ContextCompat.getColor(this, R.color.primary)
        val activeText = ContextCompat.getColor(this, R.color.surface)
        val warnBg = ContextCompat.getColor(this, R.color.status_warn_bg)
        val warnText = ContextCompat.getColor(this, R.color.status_warn_text)
        val surfaceBg = ContextCompat.getColor(this, R.color.surface)
        val mutedText = ContextCompat.getColor(this, R.color.text_muted)

        if (!onlyReview) {
            btnFilterAll.backgroundTintList = ColorStateList.valueOf(activeBg)
            btnFilterAll.setTextColor(activeText)
            btnFilterNeedsReview.backgroundTintList = ColorStateList.valueOf(if (reviewCount > 0) warnBg else surfaceBg)
            btnFilterNeedsReview.setTextColor(if (reviewCount > 0) warnText else mutedText)
        } else {
            btnFilterAll.backgroundTintList = ColorStateList.valueOf(surfaceBg)
            btnFilterAll.setTextColor(mutedText)
            btnFilterNeedsReview.backgroundTintList = ColorStateList.valueOf(activeBg)
            btnFilterNeedsReview.setTextColor(activeText)
        }
    }

    private fun requestPostNotificationIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }
    }

    private fun showPermissionPipelineDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_permission_pipeline, null)
        val btnNextPendingStep = view.findViewById<Button>(R.id.btnNextPendingStep)
        val cardCompletedSummary = view.findViewById<LinearLayout>(R.id.cardCompletedSummary)
        val tvCompletedSummary = view.findViewById<TextView>(R.id.tvCompletedSummary)
        val btnToggleCompletedSteps = view.findViewById<Button>(R.id.btnToggleCompletedSteps)

        val cardStepNotify = view.findViewById<LinearLayout>(R.id.cardStepNotify)
        val tvStepNotifyStatus = view.findViewById<TextView>(R.id.tvStepNotifyStatus)
        val tvStepNotifyDesc = view.findViewById<TextView>(R.id.tvStepNotifyDesc)
        val btnStepNotify = view.findViewById<Button>(R.id.btnStepNotify)

        val cardStepBattery = view.findViewById<LinearLayout>(R.id.cardStepBattery)
        val tvStepBatteryStatus = view.findViewById<TextView>(R.id.tvStepBatteryStatus)
        val btnStepBattery = view.findViewById<Button>(R.id.btnStepBattery)

        val cardStepOem = view.findViewById<LinearLayout>(R.id.cardStepOem)
        val tvStepOemTitle = view.findViewById<TextView>(R.id.tvStepOemTitle)
        val tvStepOemStatus = view.findViewById<TextView>(R.id.tvStepOemStatus)
        val tvStepOemDesc = view.findViewById<TextView>(R.id.tvStepOemDesc)
        val btnStepOem = view.findViewById<Button>(R.id.btnStepOem)
        val btnStepOemSkip = view.findViewById<Button>(R.id.btnStepOemSkip)

        val cardStepScreen = view.findViewById<LinearLayout>(R.id.cardStepScreen)
        val tvStepScreenStatus = view.findViewById<TextView>(R.id.tvStepScreenStatus)
        val btnStepScreen = view.findViewById<Button>(R.id.btnStepScreen)
        val btnScreenRestrictedHelp = view.findViewById<Button>(R.id.btnScreenRestrictedHelp)

        val cardStepPayAppNotify = view.findViewById<LinearLayout>(R.id.cardStepPayAppNotify)
        val tvStepPayAppNotifyStatus = view.findViewById<TextView>(R.id.tvStepPayAppNotifyStatus)
        val tvStepPayAppNotifyDesc = view.findViewById<TextView>(R.id.tvStepPayAppNotifyDesc)
        val btnOpenAlipayNotify = view.findViewById<Button>(R.id.btnOpenAlipayNotify)
        val btnOpenWeChatNotify = view.findViewById<Button>(R.id.btnOpenWeChatNotify)
        val btnOpenOwnPostNotify = view.findViewById<Button>(R.id.btnOpenOwnPostNotify)
        val btnOpenInstallUnknownApps = view.findViewById<Button>(R.id.btnOpenInstallUnknownApps)

        val cardRestrictedHint = view.findViewById<LinearLayout>(R.id.cardRestrictedHint)
        val btnOpenAppDetails = view.findViewById<Button>(R.id.btnOpenAppDetails)
        val tvPipelineDiagnostics = view.findViewById<TextView>(R.id.tvPipelineDiagnostics)

        var showCompletedCards = false

        fun styleBadge(tv: TextView, text: String, bgColorRes: Int, textColorRes: Int) {
            tv.text = text
            tv.setBackgroundColor(ContextCompat.getColor(this, bgColorRes))
            tv.setTextColor(ContextCompat.getColor(this, textColorRes))
        }

        val refreshCards: () -> Unit = {
            val notifGranted = PermissionRouter.isNotificationListenerGranted(this)
            val batteryExempt = PermissionRouter.isIgnoringBatteryOptimizations(this)
            val screenEnabled = PermissionRouter.isAccessibilityServiceEnabled(this)
            val ownPostNotifGranted = PermissionRouter.isPostNotificationsGranted(this)
            val installUnknownGranted = PermissionRouter.isInstallUnknownAppsGranted(this)
            val oemGuide = PermissionRouter.detectOemGuide()
            val hasOemCandidates = oemGuide.candidates.isNotEmpty()
            val oemVisited = PermissionRouter.isOemAutoStartVisited(this)
            val oemAcknowledged = PermissionRouter.isOemStepAcknowledged(this)

            // Use strictly real NotificationListener observations (never Accessibility/OCR/bill import)
            val hasAlipayNotif = PermissionRouter.hasObservedRealNotification(this, com.walletwatcher.app.core.ScreenBillParser.PKG_ALIPAY)
            val hasWeChatNotif = PermissionRouter.hasObservedRealNotification(this, com.walletwatcher.app.core.ScreenBillParser.PKG_WECHAT)

            // Top one-tap relay button pointing directly to the next incomplete step
            val totalRelaySteps = if (hasOemCandidates) 3 else 2
            when (
                PermissionRouter.resolveNextPendingStep(
                    notifGranted = notifGranted,
                    batteryExempt = batteryExempt,
                    oemVisited = oemVisited,
                    hasOemCandidates = hasOemCandidates,
                    oemAcknowledged = oemAcknowledged
                )
            ) {
                NextPermissionStep.NOTIFY -> {
                    btnNextPendingStep.visibility = View.VISIBLE
                    btnNextPendingStep.text = "下一步 (1/$totalRelaySteps)：去开启通知使用权 →"
                    btnNextPendingStep.setOnClickListener { PermissionRouter.openNotificationListenerSettings(this) }
                }
                NextPermissionStep.BATTERY -> {
                    btnNextPendingStep.visibility = View.VISIBLE
                    btnNextPendingStep.text = "下一步 (2/$totalRelaySteps)：弹窗允许忽略电池优化 →"
                    btnNextPendingStep.setOnClickListener { PermissionRouter.requestIgnoreBatteryOptimizations(this) }
                }
                NextPermissionStep.OEM_AUTOSTART -> {
                    btnNextPendingStep.visibility = View.VISIBLE
                    btnNextPendingStep.text = "下一步 (3/3)：去设置${oemGuide.displayName}防杀后台 →"
                    btnNextPendingStep.setOnClickListener { btnStepOem.performClick() }
                }
                NextPermissionStep.ALL_READY -> {
                    if (!ownPostNotifGranted) {
                        btnNextPendingStep.visibility = View.VISIBLE
                        btnNextPendingStep.text = "补充一步：开启本应用守护通知 →"
                        btnNextPendingStep.setOnClickListener {
                            PermissionRouter.openAppNotificationSettings(this, packageName)
                        }
                    } else {
                        btnNextPendingStep.visibility = View.GONE
                    }
                }
            }

            // Step 1: Notification Listener
            val notifyDone = notifGranted && app.isListenerConnected
            when {
                notifyDone -> {
                    styleBadge(tvStepNotifyStatus, "✓ 守护中", R.color.status_ok_bg, R.color.status_ok_text)
                    tvStepNotifyDesc.text = "通知监听已绑定在线，正在自动识别支付与动账通知。"
                    btnStepNotify.text = "已开启（点此可复查）"
                }
                notifGranted -> {
                    styleBadge(tvStepNotifyStatus, "待重连", R.color.status_warn_bg, R.color.status_warn_text)
                    tvStepNotifyDesc.text = "已授权但暂未绑定（省电或系统重启后常见），可进入先关再开恢复。"
                    btnStepNotify.text = "一键直达重连"
                }
                else -> {
                    styleBadge(tvStepNotifyStatus, "未开启", R.color.status_warn_bg, R.color.status_warn_text)
                    tvStepNotifyDesc.text = "自动记账必备底座，开启后即可后台离线记录微信、支付宝和银行通知。"
                    btnStepNotify.text = "一键直达通知使用权"
                }
            }

            // Step 2: Battery Optimization
            if (batteryExempt) {
                styleBadge(tvStepBatteryStatus, "✓ 已豁免", R.color.status_ok_bg, R.color.status_ok_text)
                btnStepBattery.text = "已豁免电池优化 ✓"
                btnStepBattery.isEnabled = false
            } else {
                styleBadge(tvStepBatteryStatus, "待豁免", R.color.status_warn_bg, R.color.status_warn_text)
                btnStepBattery.text = "应用内弹窗允许"
                btnStepBattery.isEnabled = true
            }

            // Step 3: OEM Auto-Start (distinguishes generic device, direct OEM opened, and manual skip/done)
            val oemDone = !hasOemCandidates || oemVisited || oemAcknowledged
            tvStepOemTitle.text = "3. ${oemGuide.displayName}保活（防杀后台）"
            tvStepOemDesc.text = oemGuide.stepTip
            when {
                !hasOemCandidates -> {
                    styleBadge(tvStepOemStatus, "此机型无需", R.color.status_opt_bg, R.color.status_opt_text)
                    btnStepOem.text = "查看应用详情（可选手动）"
                    btnStepOemSkip.visibility = View.GONE
                }
                oemVisited -> {
                    styleBadge(tvStepOemStatus, "✓ 已直达", R.color.status_ok_bg, R.color.status_ok_text)
                    btnStepOem.text = "复查${oemGuide.displayName}启动管理"
                    btnStepOemSkip.visibility = View.GONE
                }
                oemAcknowledged -> {
                    styleBadge(tvStepOemStatus, "已手动处理", R.color.status_ok_bg, R.color.status_ok_text)
                    btnStepOem.text = "复查${oemGuide.displayName}启动管理"
                    btnStepOemSkip.visibility = View.GONE
                }
                else -> {
                    styleBadge(tvStepOemStatus, "建议开启", R.color.status_warn_bg, R.color.status_warn_text)
                    btnStepOem.text = "一键直达${oemGuide.displayName}启动管理"
                    btnStepOemSkip.visibility = View.VISIBLE
                }
            }

            // Step 4: Optional Read-Only Accessibility
            val screenDone = screenEnabled && app.isAccessibilityConnected
            when {
                screenDone -> {
                    styleBadge(tvStepScreenStatus, "✓ 只读运行中", R.color.status_ok_bg, R.color.status_ok_text)
                    btnStepScreen.text = "已开启（点此可随时关闭）"
                }
                screenEnabled -> {
                    styleBadge(tvStepScreenStatus, "已开启·待绑定", R.color.status_warn_bg, R.color.status_warn_text)
                    btnStepScreen.text = "已开启（点此管理）"
                }
                else -> {
                    styleBadge(tvStepScreenStatus, "可选·已关", R.color.status_opt_bg, R.color.status_opt_text)
                    btnStepScreen.text = "自愿开启只读屏幕增强"
                }
            }

            // Step 5: Pay-App notification settings one-tap router & app self-permissions.
            // Never claim third-party system switch state from history; keep pay-app shortcuts reachable.
            val payAppObservedBoth = hasAlipayNotif && hasWeChatNotif
            if (payAppObservedBoth && ownPostNotifGranted && installUnknownGranted) {
                styleBadge(tvStepPayAppNotifyStatus, "曾收到通知", R.color.status_ok_bg, R.color.status_ok_text)
                tvStepPayAppNotifyDesc.text = "本机通知监听曾收到过微信与支付宝推送；系统不允许读取对方开关，若花呗/免密漏记可随时直达复查。"
            } else {
                styleBadge(tvStepPayAppNotifyStatus, "一键直达", R.color.status_opt_bg, R.color.status_opt_text)
                tvStepPayAppNotifyDesc.text = "系统禁止读取其他 App 通知开关，花呗/免密漏记或未收到推送时，可一键直达其系统通知设置页开启。"
            }
            btnOpenAlipayNotify.text = if (hasAlipayNotif) "支付宝通知 ✓" else "去开支付宝通知"
            btnOpenWeChatNotify.text = if (hasWeChatNotif) "微信通知 ✓" else "去开微信通知"
            btnOpenOwnPostNotify.visibility = if (!ownPostNotifGranted) View.VISIBLE else View.GONE
            btnOpenInstallUnknownApps.visibility = if (!installUnknownGranted) View.VISIBLE else View.GONE

            // Auto-skip already-completed own-app permission cards by default so only pending items stand out
            val completedLabels = buildList {
                if (notifyDone) add("通知监听")
                if (batteryExempt) add("电池优化")
                if (oemDone && hasOemCandidates) add("厂商保活")
                if (screenDone) add("屏幕增强")
                if (ownPostNotifGranted) add("本应用通知")
                if (installUnknownGranted) add("应用内更新安装")
            }
            if (completedLabels.isNotEmpty()) {
                cardCompletedSummary.visibility = View.VISIBLE
                tvCompletedSummary.text = "已自动跳过 ${completedLabels.size} 项已开启权限：${completedLabels.joinToString(" / ")}"
                btnToggleCompletedSteps.text = if (showCompletedCards) "收起已开项" else "展开复查"
            } else {
                cardCompletedSummary.visibility = View.GONE
            }
            cardStepNotify.visibility = if (notifyDone && !showCompletedCards) View.GONE else View.VISIBLE
            cardStepBattery.visibility = if (batteryExempt && !showCompletedCards) View.GONE else View.VISIBLE
            cardStepOem.visibility = if (oemDone && !showCompletedCards) View.GONE else View.VISIBLE
            cardStepScreen.visibility = if (screenDone && !showCompletedCards) View.GONE else View.VISIBLE
            // Pay-app system switches cannot be read by third-party apps; keep this card accessible
            // while hiding already-granted own-app sub-buttons (btnOpenOwnPostNotify / btnOpenInstallUnknownApps).
            cardStepPayAppNotify.visibility = View.VISIBLE

            // Show on-demand Restricted Settings helper under Step 4 on Android 13+ when Step 4 is off
            btnScreenRestrictedHelp.visibility = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !screenEnabled && notifGranted
            ) View.VISIBLE else View.GONE

            // Auto-show prominent Restricted Settings card ONLY when required Notification Listener is missing on Android 13+
            cardRestrictedHint.visibility = if (
                PermissionRouter.shouldAutoShowRestrictedBanner(notifGranted = notifGranted)
            ) View.VISIBLE else View.GONE

            // Live verifiable diagnostics footer (strictly metadata-only, zero raw screen text; refreshes on return)
            val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
            val lastNotif = if (app.lastObservedEventAtMs > 0L) timeFmt.format(Date(app.lastObservedEventAtMs)) else "尚无"
            val lastScreen = if (app.lastScreenCaptureAtMs > 0L) timeFmt.format(Date(app.lastScreenCaptureAtMs)) else "尚无"
            val powerSaveText = if (app.isPowerSaveMode()) "省电模式开启" else "省电模式关闭"
            tvPipelineDiagnostics.text = "最近通知：$lastNotif · 最近屏幕补全：$lastScreen\n" +
                "屏幕事件：收到 ${app.screenEventsCount} 次（返回本页刷新） · ${app.lastScreenDiagSummary}\n" +
                "$powerSaveText · 上次退出：${app.getLastReadableExitReason()}"
        }

        btnToggleCompletedSteps.setOnClickListener {
            showCompletedCards = !showCompletedCards
            refreshCards()
        }
        btnStepNotify.setOnClickListener {
            PermissionRouter.openNotificationListenerSettings(this)
        }
        btnStepBattery.setOnClickListener {
            PermissionRouter.requestIgnoreBatteryOptimizations(this)
        }
        btnStepOem.setOnClickListener {
            val res = PermissionRouter.openOemAutoStartSettings(this)
            if (!res.usedDirectOemPage) {
                Toast.makeText(
                    this,
                    "当前系统未开放直达入口，已降级打开应用详情：${res.guide.stepTip}",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(this, res.guide.stepTip, Toast.LENGTH_LONG).show()
            }
            refreshCards()
        }
        btnStepOemSkip.setOnClickListener {
            PermissionRouter.markOemStepAcknowledged(this)
            refreshCards()
        }
        btnStepScreen.setOnClickListener {
            PermissionRouter.openAccessibilitySettings(this)
        }
        btnOpenAlipayNotify.setOnClickListener {
            app.diagnosticLogs.record("PERM", "OPEN_SETTINGS", mapOf("pkgBucket" to "ALIPAY"))
            if (!PermissionRouter.openAppNotificationSettings(this, com.walletwatcher.app.core.ScreenBillParser.PKG_ALIPAY)) {
                Toast.makeText(this, "未找到支付宝，请确认已安装", Toast.LENGTH_SHORT).show()
            }
        }
        btnOpenWeChatNotify.setOnClickListener {
            app.diagnosticLogs.record("PERM", "OPEN_SETTINGS", mapOf("pkgBucket" to "WECHAT"))
            if (!PermissionRouter.openAppNotificationSettings(this, com.walletwatcher.app.core.ScreenBillParser.PKG_WECHAT)) {
                Toast.makeText(this, "未找到微信，请确认已安装", Toast.LENGTH_SHORT).show()
            }
        }
        btnOpenOwnPostNotify.setOnClickListener {
            PermissionRouter.openAppNotificationSettings(this, packageName)
        }
        btnOpenInstallUnknownApps.setOnClickListener {
            PermissionRouter.openInstallUnknownAppsSettings(this)
        }
        btnScreenRestrictedHelp.setOnClickListener {
            PermissionRouter.openAppDetails(this)
            Toast.makeText(this, "点右上角 ⋮ → 允许受限设置，再返回开启无障碍", Toast.LENGTH_LONG).show()
        }
        btnOpenAppDetails.setOnClickListener {
            PermissionRouter.openAppDetails(this)
            Toast.makeText(this, "点右上角 ⋮ → 允许受限设置，再返回开启开关", Toast.LENGTH_LONG).show()
        }

        refreshCards()
        activePipelineRefresher = refreshCards

        AlertDialog.Builder(this)
            .setTitle("一键权限配置与运行状态")
            .setView(view)
            .setNegativeButton("完成") { _, _ ->
                activePipelineRefresher = null
                refreshUi()
            }
            .setOnDismissListener {
                activePipelineRefresher = null
            }
            .show()
    }

    private fun showTransactionDetailSheet(initialTx: Transaction) {
        val sheet = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_transaction_detail, null)
        sheet.setContentView(view)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true

        val tvDetailAmount = view.findViewById<TextView>(R.id.tvDetailAmount)
        val tvDetailDirectionBadge = view.findViewById<TextView>(R.id.tvDetailDirectionBadge)
        val tvDetailStatusBadge = view.findViewById<TextView>(R.id.tvDetailStatusBadge)
        val btnDetailClose = view.findViewById<Button>(R.id.btnDetailClose)
        val tvDetailMetaLine = view.findViewById<TextView>(R.id.tvDetailMetaLine)
        val tvDetailSettlement = view.findViewById<TextView>(R.id.tvDetailSettlement)
        val bannerDetailReview = view.findViewById<LinearLayout>(R.id.bannerDetailReview)
        val tvDetailReviewHint = view.findViewById<TextView>(R.id.tvDetailReviewHint)
        val btnMergeIntoCandidate = view.findViewById<Button>(R.id.btnMergeIntoCandidate)
        val btnConfirmReviewed = view.findViewById<Button>(R.id.btnConfirmReviewed)
        val layoutQuickCategorySection = view.findViewById<LinearLayout>(R.id.layoutQuickCategorySection)
        val cbRememberMerchantRule = view.findViewById<CheckBox>(R.id.cbRememberMerchantRule)
        val chipGroupCategories = view.findViewById<ChipGroup>(R.id.chipGroupCategories)
        val btnDetailAiClassify = view.findViewById<Button>(R.id.btnDetailAiClassify)
        val etDetailMerchant = view.findViewById<EditText>(R.id.etDetailMerchant)
        val etDetailSummary = view.findViewById<EditText>(R.id.etDetailSummary)
        val btnDetailSaveText = view.findViewById<Button>(R.id.btnDetailSaveText)
        val layoutActiveCorrectionRow1 = view.findViewById<LinearLayout>(R.id.layoutActiveCorrectionRow1)
        val btnActionMarkIgnored = view.findViewById<Button>(R.id.btnActionMarkIgnored)
        val btnActionMarkInternal = view.findViewById<Button>(R.id.btnActionMarkInternal)
        val layoutActiveCorrectionRow2 = view.findViewById<LinearLayout>(R.id.layoutActiveCorrectionRow2)
        val btnActionMarkOffset = view.findViewById<Button>(R.id.btnActionMarkOffset)
        val btnActionFlipDirection = view.findViewById<Button>(R.id.btnActionFlipDirection)
        val layoutIgnoredRescueRow = view.findViewById<LinearLayout>(R.id.layoutIgnoredRescueRow)
        val btnActionRescueExpense = view.findViewById<Button>(R.id.btnActionRescueExpense)
        val btnActionRescueIncome = view.findViewById<Button>(R.id.btnActionRescueIncome)
        val btnCopySanitized = view.findViewById<Button>(R.id.btnCopySanitized)
        val tvDetailSanitizedText = view.findViewById<TextView>(R.id.tvDetailSanitizedText)
        val btnToggleSources = view.findViewById<Button>(R.id.btnToggleSources)
        val layoutSourcesContainer = view.findViewById<LinearLayout>(R.id.layoutSourcesContainer)
        val tvDetailSourcesText = view.findViewById<TextView>(R.id.tvDetailSourcesText)
        val btnDetailSplitMerged = view.findViewById<Button>(R.id.btnDetailSplitMerged)
        val btnDetailUndoLast = view.findViewById<Button>(R.id.btnDetailUndoLast)
        val btnDetailOpenApp = view.findViewById<Button>(R.id.btnDetailOpenApp)

        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        var currentTx = initialTx
        var currentSourceCount = 0
        var currentMergeAction: LedgerEngine.DetailMergeAction? = null
        var sourcesExpanded = false

        fun updateRememberCheckboxState(merchantInput: String) {
            val concrete = !AiClient.isGenericMerchant(merchantInput)
            cbRememberMerchantRule.isEnabled = concrete
            if (!concrete) {
                cbRememberMerchantRule.isChecked = false
                cbRememberMerchantRule.text = "填真实商户后可记住规则"
            } else {
                cbRememberMerchantRule.text = "记住该商户默认分类"
            }
        }

        etDetailMerchant.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateRememberCheckboxState(s?.toString().orEmpty())
            }
        })

        fun renderSheetState(
            tx: Transaction,
            sources: List<Pair<TransactionSource, TransactionSourceLink>>,
            latestChange: TransactionChange?,
            syncInputs: Boolean,
            mergeAction: LedgerEngine.DetailMergeAction? = currentMergeAction
        ) {
            currentTx = tx
            currentSourceCount = sources.size
            currentMergeAction = mergeAction
            val sign = when (tx.direction) {
                TxDirection.EXPENSE -> "-"
                TxDirection.INCOME -> "+"
                TxDirection.REFUND -> "退 "
                TxDirection.REIMBURSEMENT_OFFSET -> "冲 "
                else -> ""
            }
            tvDetailAmount.text = "$sign${MoneyMath.formatUnsignedMinor(tx.amountMinor, tx.currency, tx.scale)}"
            val amountColor = when (tx.direction) {
                TxDirection.EXPENSE -> R.color.expense_red
                TxDirection.INCOME -> R.color.income_green
                TxDirection.REFUND, TxDirection.REIMBURSEMENT_OFFSET -> R.color.refund_blue
                else -> R.color.text_muted
            }
            tvDetailAmount.setTextColor(ContextCompat.getColor(this, amountColor))

            tvDetailDirectionBadge.text = "${LedgerCsvExporter.directionLabel(tx.direction)} · ${tx.category}"
            tvDetailStatusBadge.text = LedgerCsvExporter.statusLabel(tx.status)
            when (tx.status) {
                TxStatus.NEEDS_REVIEW -> {
                    tvDetailStatusBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.status_warn_bg))
                    tvDetailStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
                }
                TxStatus.IGNORED -> {
                    tvDetailStatusBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.status_opt_bg))
                    tvDetailStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_opt_text))
                }
                else -> {
                    tvDetailStatusBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.status_ok_bg))
                    tvDetailStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
                }
            }

            val channelsDesc = tx.sourceChannels.joinToString("+").ifBlank { tx.paymentMethod }
            tvDetailMetaLine.text = "${timeFmt.format(Date(tx.occurredAtMs))} · ${tx.paymentMethod.ifBlank { "默认钱包" }} · 来源：$channelsDesc"

            if (tx.settlementAmountMinor != null && tx.settlementCurrency != null) {
                val label = if (tx.settlementIsEstimated) "外币估值折合：" else "外币确认结算："
                tvDetailSettlement.text = "$label${MoneyMath.formatUnsignedMinor(tx.settlementAmountMinor, tx.settlementCurrency, tx.settlementScale)}"
                tvDetailSettlement.visibility = View.VISIBLE
            } else {
                tvDetailSettlement.visibility = View.GONE
            }

            if (tx.status == TxStatus.NEEDS_REVIEW) {
                bannerDetailReview.visibility = View.VISIBLE
                tvDetailReviewHint.text = "待核对：${tx.aiReasoning.ifBlank { "请核对金额、商户与分类" }.replace("独立消费", "独立记录")}"
                when (mergeAction) {
                    is LedgerEngine.DetailMergeAction.EqualMerge -> {
                        btnMergeIntoCandidate.visibility = View.VISIBLE
                        btnMergeIntoCandidate.text = "合并回填「${mergeAction.target.merchant.take(8)}」"
                        btnConfirmReviewed.text = "保留为独立记录"
                    }
                    is LedgerEngine.DetailMergeAction.SplitFundingLink -> {
                        btnMergeIntoCandidate.visibility = View.VISIBLE
                        btnMergeIntoCandidate.text = "关联为「${mergeAction.target.merchant.take(8)}」分摊"
                        btnConfirmReviewed.text = "保留为独立记录"
                    }
                    null -> {
                        btnMergeIntoCandidate.visibility = View.GONE
                        btnConfirmReviewed.text = "确认无误"
                    }
                }
            } else {
                bannerDetailReview.visibility = View.GONE
            }

            if (syncInputs) {
                etDetailMerchant.setText(tx.merchant)
                etDetailSummary.setText(tx.itemSummary)
                val concrete = !AiClient.isGenericMerchant(tx.merchant)
                cbRememberMerchantRule.isChecked = concrete
                updateRememberCheckboxState(tx.merchant)
            }

            // Quick 1-tap category chips for EXPENSE / INCOME
            val quickCategories = when (tx.direction) {
                TxDirection.EXPENSE -> AiClient.expenseQuickCategories()
                TxDirection.INCOME -> AiClient.incomeQuickCategories()
                else -> emptyList()
            }
            if (tx.status != TxStatus.IGNORED && quickCategories.isNotEmpty()) {
                layoutQuickCategorySection.visibility = View.VISIBLE
                chipGroupCategories.removeAllViews()
                for (cat in quickCategories) {
                    val chip = Chip(this).apply {
                        text = cat
                        isCheckable = true
                        isChecked = (cat == tx.category)
                        isClickable = true
                        textSize = 12f
                        setEnsureMinTouchTargetSize(false)
                        setOnClickListener {
                            val typedMerchant = etDetailMerchant.text.toString().trim()
                            val typedSummary = etDetailSummary.text.toString().trim()
                            val remember = cbRememberMerchantRule.isChecked && !AiClient.isGenericMerchant(typedMerchant)
                            app.appScope.launch {
                                val res = app.engine.editTransaction(
                                    txId = currentTx.id,
                                    expectedRevision = currentTx.revision,
                                    newMerchant = typedMerchant.ifEmpty { null },
                                    newCategory = cat,
                                    newItemSummary = typedSummary.ifEmpty { null },
                                    confirmReviewed = true,
                                    saveMerchantRule = remember
                                )
                                val refreshed = app.engine.store.getTransaction(currentTx.id)
                                val refreshedSources = app.engine.store.listSourcesForTransaction(currentTx.id)
                                val refreshedChange = app.engine.findLatestUndoableChangeForTransaction(currentTx.id)
                                val refreshedAction = refreshed?.id?.let { app.engine.findDetailMergeAction(it) }
                                withContext(Dispatchers.Main) {
                                    if (isDestroyed || isFinishing || !sheet.isShowing) return@withContext
                                    when (res) {
                                        is EditTransactionResult.Updated -> {
                                            if (refreshed != null) {
                                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                                            }
                                            val msg = if (res.ruleSaved) "已改为「$cat」并记住该商户规则" else "已改为「$cat」"
                                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                                        }
                                        is EditTransactionResult.RuleOnlySaved -> {
                                            if (refreshed != null) {
                                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                                            }
                                            Toast.makeText(this@MainActivity, "已记住该商户分类规则：「$cat」", Toast.LENGTH_SHORT).show()
                                        }
                                        is EditTransactionResult.RevisionConflict -> {
                                            if (refreshed != null) {
                                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = true, mergeAction = refreshedAction)
                                            }
                                            Toast.makeText(this@MainActivity, "该账单已在后台更新，已刷新最新内容，请重新操作", Toast.LENGTH_SHORT).show()
                                        }
                                        is EditTransactionResult.NotFound -> {
                                            Toast.makeText(this@MainActivity, "该账单已不存在", Toast.LENGTH_SHORT).show()
                                            sheet.dismiss()
                                        }
                                        is EditTransactionResult.NoChange -> Unit
                                    }
                                }
                            }
                        }
                    }
                    chipGroupCategories.addView(chip)
                }
            } else {
                layoutQuickCategorySection.visibility = View.GONE
            }

            btnDetailAiClassify.setOnClickListener {
                val typedMerchant = etDetailMerchant.text.toString().trim()
                if (typedMerchant != currentTx.merchant.trim()) {
                    Toast.makeText(
                        this,
                        "请先点击「保存商户与摘要修改」，再对已保存的商户标签发起智能分类",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                val savedMerchant = currentTx.merchant
                val targetDirection = currentTx.direction
                val settings = app.cloudAiStore.loadSettings()
                if (!settings.enabled || !settings.hasApiKey) {
                    Toast.makeText(
                        this,
                        "请先在右上角「设置/备份」中开启 DeepSeek 智能分类并填写 API Key",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                val prep = DeepSeekClassifierClient.prepareMerchantLabelForCloud(savedMerchant, app.engine.profile)
                if (prep is DeepSeekMerchantPrepareResult.Rejected) {
                    Toast.makeText(this, prep.errorCode.userMessage, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val outboundLabel = (prep as DeepSeekMerchantPrepareResult.Ready).cleanMerchantLabel
                val dirText = if (targetDirection == TxDirection.EXPENSE) "支出 (EXPENSE)" else "收入 (INCOME)"
                val expectedGen = app.cloudAiStore.currentGeneration()
                val expectedTxId = currentTx.id
                val expectedRev = currentTx.revision

                AlertDialog.Builder(this)
                    .setTitle("确认发送给 DeepSeek 分类")
                    .setMessage(
                        "即将向官方接口（https://api.deepseek.com）仅发送以下两项字段：\n\n" +
                            "• 商户标签：$outboundLabel\n" +
                            "• 收支方向：$dirText\n\n" +
                            "绝不发送金额、原通知、OCR 原文、截图或备注。点击取消则零联网。"
                    )
                    .setPositiveButton("确认发送") { _, _ ->
                        val (reqToken, prevCancel) = aiClassifyCoordinator.startNewRequest()
                        dispatchDetachedAiCancel(prevCancel)
                        val loadingDialog = AlertDialog.Builder(this)
                            .setTitle("DeepSeek 分类中")
                            .setMessage("正在请求分类建议（最多 15 秒）…")
                            .setNegativeButton("取消") { _, _ ->
                                dispatchDetachedAiCancel(aiClassifyCoordinator.detachTokenForCancel(reqToken))
                            }
                            .setOnCancelListener {
                                dispatchDetachedAiCancel(aiClassifyCoordinator.detachTokenForCancel(reqToken))
                            }
                            .show()

                        val job = screenScope.launch(Dispatchers.IO) {
                            try {
                                val result = DeepSeekClassifierClient.classifyConfirmedSingle(
                                    store = app.cloudAiStore,
                                    expectedGeneration = expectedGen,
                                    confirmedMerchantLabel = outboundLabel,
                                    direction = targetDirection,
                                    profile = app.engine.profile,
                                    isCancelled = { reqToken.isCancelled() || !isActive },
                                    onAbortHandle = { fn -> aiClassifyCoordinator.registerAbort(reqToken, fn) }
                                )
                                withContext(Dispatchers.Main) {
                                    runCatching { loadingDialog.dismiss() }
                                    if (isDestroyed || isFinishing || !sheet.isShowing || reqToken.isCancelled()) return@withContext
                                    if (app.cloudAiStore.currentGeneration() != expectedGen) return@withContext
                                    when (result) {
                                        is DeepSeekClassifyResult.Success -> {
                                            val suggested = result.suggestedCategory
                                            AlertDialog.Builder(this@MainActivity)
                                                .setTitle("DeepSeek 分类建议")
                                                .setMessage("建议将「$outboundLabel」归类为「$suggested」。\n\n是否应用该分类？")
                                                .setPositiveButton("应用分类") { _, _ ->
                                                    val remember = cbRememberMerchantRule.isChecked && !AiClient.isGenericMerchant(outboundLabel)
                                                    app.appScope.launch {
                                                        val editRes = app.engine.editTransaction(
                                                            txId = expectedTxId,
                                                            expectedRevision = expectedRev,
                                                            newCategory = suggested,
                                                            confirmReviewed = false,
                                                            saveMerchantRule = remember
                                                        )
                                                        val refreshed = app.engine.store.getTransaction(expectedTxId)
                                                        val refreshedSources = app.engine.store.listSourcesForTransaction(expectedTxId)
                                                        val refreshedChange = app.engine.findLatestUndoableChangeForTransaction(expectedTxId)
                                                        val refreshedAction = refreshed?.id?.let { app.engine.findDetailMergeAction(it) }
                                                        withContext(Dispatchers.Main) {
                                                            if (isDestroyed || isFinishing || !sheet.isShowing) return@withContext
                                                            when (editRes) {
                                                                is EditTransactionResult.Updated -> {
                                                                    if (refreshed != null) {
                                                                        renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                                                                    }
                                                                    val msg = if (editRes.ruleSaved) "已应用「$suggested」并记住该商户规则" else "已应用「$suggested」"
                                                                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                                                                }
                                                                is EditTransactionResult.RuleOnlySaved -> {
                                                                    if (refreshed != null) {
                                                                        renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                                                                    }
                                                                    Toast.makeText(this@MainActivity, "已记住该商户分类规则：「$suggested」", Toast.LENGTH_SHORT).show()
                                                                }
                                                                is EditTransactionResult.RevisionConflict -> {
                                                                    if (refreshed != null) {
                                                                        renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = true, mergeAction = refreshedAction)
                                                                    }
                                                                    Toast.makeText(this@MainActivity, "该账单已在后台更新，已刷新最新内容，请重新操作", Toast.LENGTH_SHORT).show()
                                                                }
                                                                else -> Unit
                                                            }
                                                        }
                                                    }
                                                }
                                                .setNegativeButton("取消", null)
                                                .show()
                                        }
                                        is DeepSeekClassifyResult.Failure -> {
                                            if (result.errorCode != com.walletwatcher.app.core.DeepSeekErrorCode.CANCELLED) {
                                                Toast.makeText(this@MainActivity, result.errorCode.userMessage, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                }
                            } finally {
                                aiClassifyCoordinator.finishToken(reqToken)
                                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                                    runCatching { loadingDialog.dismiss() }
                                }
                            }
                        }
                        aiClassifyCoordinator.registerJob(reqToken, job)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }

            // Quick correction rows
            if (tx.status == TxStatus.IGNORED) {
                layoutActiveCorrectionRow1.visibility = View.GONE
                layoutActiveCorrectionRow2.visibility = View.GONE
                layoutIgnoredRescueRow.visibility = View.VISIBLE
            } else {
                layoutActiveCorrectionRow1.visibility = View.VISIBLE
                layoutIgnoredRescueRow.visibility = View.GONE
                val canOffsetOrFlip = tx.direction == TxDirection.EXPENSE || tx.direction == TxDirection.INCOME
                layoutActiveCorrectionRow2.visibility = if (canOffsetOrFlip) View.VISIBLE else View.GONE
                btnActionFlipDirection.text = if (tx.direction == TxDirection.EXPENSE) "改为收入" else "改为支出"
            }

            // Visible sanitized original text + reasoning
            val originalText = tx.sanitizedText.ifBlank { "（历史迁移或加密恢复记录，无原始通知文本）" }
            val reasonLine = if (tx.status == TxStatus.IGNORED) {
                tx.ignoreReason.ifBlank { tx.aiReasoning }
            } else {
                tx.aiReasoning
            }
            tvDetailSanitizedText.text = "$originalText\n\n判定说明：$reasonLine"

            // Collapsible technical sources & undo
            val toggleArrow = if (sourcesExpanded) "▴" else "▾"
            btnToggleSources.text = "${if (sourcesExpanded) "收起" else "展开"}来源证据与撤销操作（共 ${sources.size} 条 · v${tx.revision}）$toggleArrow"
            tvDetailSourcesText.text = buildString {
                if (tx.legacyMissingSources) {
                    appendLine("历史迁移记录（原合并 ${tx.legacyMergedCount} 条），缺少独立来源，不支持自动拆分。")
                } else if (sources.isEmpty()) {
                    appendLine("无关联来源记录。")
                } else {
                    sources.forEachIndexed { i, (src, link) ->
                        val srcTypeLabel = when (src.sourceType) {
                            "notification" -> "通知"
                            "sms" -> "短信"
                            ScreenBillParser.SOURCE_TYPE_ACCESSIBILITY -> "只读屏幕"
                            OfficialBillImporter.SOURCE_TYPE_OFFICIAL_BILL -> "官方账单对账"
                            else -> src.sourceType
                        }
                        val roleLabel = when (link.linkRole) {
                            SourceLinkRole.PRIMARY_PAYMENT -> "主来源"
                            SourceLinkRole.CORROBORATING_CHANNEL -> "交叉核验/回填"
                            SourceLinkRole.SPLIT_FUNDING -> "组合支付分摊"
                            SourceLinkRole.FEE -> "手续费"
                            SourceLinkRole.MIRROR_COUNTERPART -> "镜像对冲"
                            SourceLinkRole.REFUND_REF -> "退款关联"
                            SourceLinkRole.OFFSET_REF -> "报销关联"
                        }
                        val cands = src.amountCandidates.joinToString(", ") { c ->
                            "${c.candidateId}:${MoneyMath.formatUnsignedMinor(c.amountMinor, c.currency, c.scale)}[${c.role.name}]"
                        }
                        appendLine("${i + 1}. ${src.appName}（$srcTypeLabel · $roleLabel）")
                        if (!src.externalId.isNullOrBlank()) {
                            appendLine("   去重单号哈希：${src.externalId}")
                        }
                        if (cands.isNotBlank()) {
                            appendLine("   提取金额候选：$cands")
                        }
                    }
                }
            }.trimEnd()

            btnDetailSplitMerged.visibility = if (!tx.legacyMissingSources && sources.size >= 2) View.VISIBLE else View.GONE
            if (latestChange != null) {
                btnDetailUndoLast.visibility = View.VISIBLE
                val opLabel = when (latestChange.opType.name) {
                    "OCR_CREATE" -> "撤回本次识图入账"
                    "OCR_MERGE" -> "撤销识图合并"
                    "EDIT" -> "撤销上次编辑"
                    "IGNORE" -> "撤销忽略"
                    "RESTORE" -> "撤销恢复"
                    "RESCUE" -> "撤销恢复"
                    "MERGE" -> "撤销合并"
                    "MARK_INTERNAL" -> "撤销标为内部互转"
                    "MARK_OFFSET" -> "撤销标为冲抵"
                    "SPLIT" -> "撤销拆分"
                    "OFFICIAL_MERGE" -> "撤销账单合并"
                    else -> "撤销上次操作(${latestChange.opType.name})"
                }
                btnDetailUndoLast.text = opLabel
                btnDetailUndoLast.setOnClickListener {
                    app.appScope.launch {
                        val ok = app.engine.undoChange(latestChange.opId)
                        app.diagnosticLogs.record(
                            category = "USER_OP",
                            action = "UNDO",
                            fields = mapOf(
                                "opType" to latestChange.opType.name,
                                "outcome" to if (ok) "OK" else "STALE_REV"
                            )
                        )
                        withContext(Dispatchers.Main) {
                            if (isDestroyed || isFinishing) return@withContext
                            Toast.makeText(
                                this@MainActivity,
                                if (ok) "已安全撤销上次操作" else "该记录已有更新编辑，无法撤销旧操作",
                                Toast.LENGTH_SHORT
                            ).show()
                            if (ok) sheet.dismiss()
                        }
                    }
                }
            } else {
                btnDetailUndoLast.visibility = View.GONE
            }
            btnDetailOpenApp.text = tx.deepLinkLabel.ifBlank { "查原账单" }
        }

        btnDetailClose.setOnClickListener { sheet.dismiss() }

        btnMergeIntoCandidate.setOnClickListener {
            val action = currentMergeAction ?: return@setOnClickListener
            app.appScope.launch {
                val merged = when (action) {
                    is LedgerEngine.DetailMergeAction.EqualMerge -> app.engine.mergeOfficialBillIntoTransaction(
                        billTxId = currentTx.id,
                        targetTxId = action.target.id,
                        expectedBillRevision = currentTx.revision,
                        expectedTargetRevision = action.target.revision
                    )
                    is LedgerEngine.DetailMergeAction.SplitFundingLink -> app.engine.linkSplitFundingCandidate(
                        splitTxId = currentTx.id,
                        compositeTxId = action.target.id,
                        expectedSplitRevision = currentTx.revision,
                        expectedCompositeRevision = action.target.revision
                    )
                }
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    if (merged != null) {
                        val toastMsg = when (action) {
                            is LedgerEngine.DetailMergeAction.EqualMerge -> "已合并回填既有账单并完成去重"
                            is LedgerEngine.DetailMergeAction.SplitFundingLink -> "已关联为组合支付分摊来源，不重复计入支出"
                        }
                        Toast.makeText(this@MainActivity, toastMsg, Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                    } else {
                        Toast.makeText(this@MainActivity, "合并失败（相关账单可能已被修改，请重新打开）", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnConfirmReviewed.setOnClickListener {
            app.appScope.launch {
                val res = app.engine.editTransaction(
                    txId = currentTx.id,
                    expectedRevision = currentTx.revision,
                    confirmReviewed = true
                )
                val refreshed = app.engine.store.getTransaction(currentTx.id)
                val refreshedSources = app.engine.store.listSourcesForTransaction(currentTx.id)
                val refreshedChange = app.engine.findLatestUndoableChangeForTransaction(currentTx.id)
                val refreshedAction = refreshed?.id?.let { app.engine.findDetailMergeAction(it) }
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    when (res) {
                        is EditTransactionResult.Updated -> {
                            if (refreshed != null && sheet.isShowing) {
                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                            }
                            Toast.makeText(this@MainActivity, "已确认核对无误", Toast.LENGTH_SHORT).show()
                        }
                        is EditTransactionResult.RevisionConflict -> {
                            if (refreshed != null && sheet.isShowing) {
                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = true, mergeAction = refreshedAction)
                            }
                            Toast.makeText(this@MainActivity, "该账单已在后台更新，已刷新最新内容", Toast.LENGTH_SHORT).show()
                        }
                        else -> Unit
                    }
                }
            }
        }

        btnDetailSaveText.setOnClickListener {
            val typedMerchant = etDetailMerchant.text.toString().trim()
            val typedSummary = etDetailSummary.text.toString().trim()
            if (typedMerchant.isEmpty()) {
                Toast.makeText(this, "商户名称不能为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            app.appScope.launch {
                val res = app.engine.editTransaction(
                    txId = currentTx.id,
                    expectedRevision = currentTx.revision,
                    newMerchant = typedMerchant,
                    newItemSummary = typedSummary.ifEmpty { null },
                    confirmReviewed = false,
                    saveMerchantRule = false
                )
                val refreshed = app.engine.store.getTransaction(currentTx.id)
                val refreshedSources = app.engine.store.listSourcesForTransaction(currentTx.id)
                val refreshedChange = app.engine.findLatestUndoableChangeForTransaction(currentTx.id)
                val refreshedAction = refreshed?.id?.let { app.engine.findDetailMergeAction(it) }
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    when (res) {
                        is EditTransactionResult.Updated -> {
                            if (refreshed != null && sheet.isShowing) {
                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                            }
                            Toast.makeText(this@MainActivity, "已保存商户与摘要", Toast.LENGTH_SHORT).show()
                        }
                        is EditTransactionResult.RevisionConflict -> {
                            if (refreshed != null && sheet.isShowing) {
                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = true, mergeAction = refreshedAction)
                            }
                            Toast.makeText(this@MainActivity, "该账单已在后台更新，已刷新最新内容，请重试", Toast.LENGTH_SHORT).show()
                        }
                        is EditTransactionResult.NotFound -> {
                            Toast.makeText(this@MainActivity, "该账单已不存在", Toast.LENGTH_SHORT).show()
                            sheet.dismiss()
                        }
                        else -> {
                            Toast.makeText(this@MainActivity, "未检测到内容变化", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        btnActionMarkIgnored.setOnClickListener {
            app.appScope.launch {
                val ch = app.engine.markAsIgnored(currentTx.id, expectedRevision = currentTx.revision)
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        if (ch != null) "已标为误记并移出主账本（可在内部/忽略中撤销）" else "操作失败（记录可能已被修改）",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (ch != null) sheet.dismiss()
                }
            }
        }

        btnActionMarkInternal.setOnClickListener {
            app.appScope.launch {
                val ch = app.engine.markAsInternal(currentTx.id, expectedRevision = currentTx.revision)
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        if (ch != null) "已标为内部互转并移入内部/忽略" else "操作失败（记录可能已被修改）",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (ch != null) sheet.dismiss()
                }
            }
        }

        btnActionMarkOffset.setOnClickListener {
            app.appScope.launch {
                val ch = app.engine.markAsReimbursementOffset(currentTx.id, expectedRevision = currentTx.revision)
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        if (ch != null) "已标为 AA/报销冲抵" else "操作失败（记录可能已被修改）",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (ch != null) sheet.dismiss()
                }
            }
        }

        btnActionFlipDirection.setOnClickListener {
            val targetDir = if (currentTx.direction == TxDirection.EXPENSE) TxDirection.INCOME else TxDirection.EXPENSE
            app.appScope.launch {
                val res = app.engine.editTransaction(
                    txId = currentTx.id,
                    expectedRevision = currentTx.revision,
                    newDirection = targetDir,
                    confirmReviewed = true
                )
                val refreshed = app.engine.store.getTransaction(currentTx.id)
                val refreshedSources = app.engine.store.listSourcesForTransaction(currentTx.id)
                val refreshedChange = app.engine.findLatestUndoableChangeForTransaction(currentTx.id)
                val refreshedAction = refreshed?.id?.let { app.engine.findDetailMergeAction(it) }
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    when (res) {
                        is EditTransactionResult.Updated -> {
                            if (refreshed != null && sheet.isShowing) {
                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = false, mergeAction = refreshedAction)
                            }
                            Toast.makeText(
                                this@MainActivity,
                                "已切换为${LedgerCsvExporter.directionLabel(targetDir)}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        is EditTransactionResult.RevisionConflict -> {
                            if (refreshed != null && sheet.isShowing) {
                                renderSheetState(refreshed, refreshedSources, refreshedChange, syncInputs = true, mergeAction = refreshedAction)
                            }
                            Toast.makeText(this@MainActivity, "该账单已在后台更新，已刷新最新内容", Toast.LENGTH_SHORT).show()
                        }
                        else -> Unit
                    }
                }
            }
        }

        btnActionRescueExpense.setOnClickListener {
            app.appScope.launch {
                val rescued = app.engine.rescueIgnored(currentTx.id, TxDirection.EXPENSE, currentTx.revision)
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        if (rescued != null) "已恢复至主账本（重分类为支出）" else "恢复失败（记录可能已被修改）",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (rescued != null) sheet.dismiss()
                }
            }
        }

        btnActionRescueIncome.setOnClickListener {
            app.appScope.launch {
                val rescued = app.engine.rescueIgnored(currentTx.id, TxDirection.INCOME, currentTx.revision)
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        if (rescued != null) "已恢复至主账本（重分类为收入）" else "恢复失败（记录可能已被修改）",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (rescued != null) sheet.dismiss()
                }
            }
        }

        btnCopySanitized.setOnClickListener {
            val text = currentTx.sanitizedText.ifBlank { currentTx.aiReasoning }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("wallet_sanitized_text", text))
            Toast.makeText(this, "已复制该笔账单脱敏原文", Toast.LENGTH_SHORT).show()
        }

        btnToggleSources.setOnClickListener {
            sourcesExpanded = !sourcesExpanded
            layoutSourcesContainer.visibility = if (sourcesExpanded) View.VISIBLE else View.GONE
            val arrow = if (sourcesExpanded) "▴" else "▾"
            val label = if (sourcesExpanded) "收起" else "展开"
            btnToggleSources.text = "${label}来源证据与撤销操作（共 ${currentSourceCount} 条 · v${currentTx.revision}）$arrow"
        }

        btnDetailSplitMerged.setOnClickListener {
            app.appScope.launch {
                val res = app.engine.splitMergedTransaction(currentTx.id, currentTx.revision)
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    Toast.makeText(
                        this@MainActivity,
                        if (res != null) "已按合并边界拆回 ${res.first.size} 笔独立记录" else "无法直接拆分：该账单在合并后已被编辑或更改状态，为防覆盖修改已阻止拆分",
                        Toast.LENGTH_LONG
                    ).show()
                    if (res != null) sheet.dismiss()
                }
            }
        }

        btnDetailOpenApp.setOnClickListener {
            openDeepLink(currentTx)
        }

        sheet.setOnDismissListener {
            dispatchDetachedAiCancel(aiClassifyCoordinator.detachActiveForCancel())
        }

        // Initial fast render, then hydrate linked sources & undo state from IO thread
        renderSheetState(initialTx, emptyList(), null, syncInputs = true)
        sheet.show()

        screenScope.launch {
            val latestTx = app.engine.store.getTransaction(initialTx.id) ?: initialTx
            val sources = app.engine.store.listSourcesForTransaction(latestTx.id)
            val latestChange = app.engine.findLatestUndoableChangeForTransaction(latestTx.id)
            val mergeAction = app.engine.findDetailMergeAction(latestTx.id)
            withContext(Dispatchers.Main) {
                if (!isDestroyed && !isFinishing && sheet.isShowing) {
                    renderSheetState(latestTx, sources, latestChange, syncInputs = false, mergeAction = mergeAction)
                }
            }
        }
    }

    private fun launchOfficialBillPicker() {
        // Use */* so Honor/OEM SAF pickers never grey out .zip / .xlsx / .csv official bill exports
        importBillLauncher.launch(arrayOf("*/*"))
    }

    private fun queryDisplayName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment.orEmpty() }
    }

    private fun readBoundedUriBytes(uri: Uri, maxBytes: Int): ByteArray {
        val stream = contentResolver.openInputStream(uri) ?: throw BillImportException("无法打开所选账单文件")
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw BillImportException("所选账单文件超过安全大小上限（20MB）")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private suspend fun runOfficialBillImport(
        bytes: ByteArray,
        displayName: String,
        password: CharArray?
    ) {
        try {
            val report = app.engine.importOfficialBillBytes(
                bytes = bytes,
                password = password,
                fileNameHint = displayName
            )
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                refreshUi()
                showBillImportReportDialog(report)
            }
        } catch (_: BillPasswordRequiredException) {
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                promptBillPasswordDialog(
                    title = "输入官方账单解压密码",
                    hint = "请输入微信/支付宝提供的 6 位解压密码（仅本机内存解压，不保存不上传）"
                ) { enteredPwd ->
                    screenScope.launch {
                        try {
                            runOfficialBillImport(bytes, displayName, enteredPwd)
                        } finally {
                            enteredPwd.fill('\u0000')
                        }
                    }
                }
            }
        } catch (_: BillWrongPasswordException) {
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                Toast.makeText(this@MainActivity, "解压密码错误，请核对后重新输入", Toast.LENGTH_LONG).show()
                promptBillPasswordDialog(
                    title = "密码错误，请重新输入",
                    hint = "请核对微信/支付宝官方账单 6 位解压密码"
                ) { enteredPwd ->
                    screenScope.launch {
                        try {
                            runOfficialBillImport(bytes, displayName, enteredPwd)
                        } finally {
                            enteredPwd.fill('\u0000')
                        }
                    }
                }
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("官方账单导入失败")
                    .setMessage(e.message ?: e.javaClass.simpleName)
                    .setPositiveButton("确定", null)
                    .show()
            }
        }
    }

    private fun extractTrimmedCharsAndClear(editable: Editable?): CharArray {
        if (editable == null || editable.isEmpty()) return CharArray(0)
        var start = 0
        var end = editable.length
        while (start < end && editable[start].isWhitespace()) start++
        while (end > start && editable[end - 1].isWhitespace()) end--
        val len = end - start
        val out = CharArray(len)
        for (i in 0 until len) {
            out[i] = editable[start + i]
        }
        editable.clear()
        return out
    }

    private fun promptBillPasswordDialog(title: String, hint: String, onConfirm: (CharArray) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            this.hint = hint
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("开始对账") { _, _ ->
                val chars = extractTrimmedCharsAndClear(input.text)
                if (chars.isEmpty()) {
                    Toast.makeText(this, "请输入解压密码", Toast.LENGTH_SHORT).show()
                } else {
                    onConfirm(chars)
                }
            }
            .setNeutralButton("粘贴密码", null)
            .setNegativeButton("取消") { _, _ ->
                input.text?.clear()
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                // Explicit user-triggered clipboard read only: plain text only, never URI/Intent, never background
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip
                val item = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
                if (item == null || item.uri != null || item.intent != null) {
                    Toast.makeText(this, "剪贴板中没有可用的纯文本密码", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val rawText = item.text?.toString()?.trim().orEmpty()
                if (rawText.isBlank()) {
                    Toast.makeText(this, "剪贴板中没有纯文本内容", Toast.LENGTH_SHORT).show()
                } else {
                    val clipped = rawText.take(32)
                    input.setText(clipped)
                    input.setSelection(clipped.length)
                }
            }
        }
        dialog.setOnDismissListener {
            input.text?.clear()
        }
        dialog.show()
    }

    private fun handleExternalIntakeIntent(incoming: Intent?) {
        val rawAction = incoming?.action.orEmpty()
        val isExternalAction = rawAction == Intent.ACTION_VIEW ||
            rawAction == Intent.ACTION_SEND ||
            rawAction == Intent.ACTION_SEND_MULTIPLE
        if (!isExternalAction) return
        val rawMime = incoming?.type.orEmpty()
        val rawScheme = incoming?.data?.scheme
            ?: incoming?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri?.scheme
            ?: ""
        val batch = ExternalIntentGuard.extractSafeBatch(incoming, packageName)
        if (batch == null) {
            val sharedText = if (rawAction == Intent.ACTION_SEND &&
                rawMime.substringBefore(';').trim().equals("text/plain", ignoreCase = true)
            ) {
                incoming?.getStringExtra(Intent.EXTRA_TEXT)
            } else {
                null
            }
            // Consume intent immediately before showing any UI so rotation/recreation never replays it
            incoming?.action = Intent.ACTION_MAIN
            incoming?.data = null
            incoming?.clipData = null
            incoming?.removeExtra(Intent.EXTRA_TEXT)
            incoming?.removeExtra(Intent.EXTRA_STREAM)

            val parseResult = WeChatBillLinkDownloader.parseAndValidateSharedTextResult(sharedText)
            if (parseResult is WeChatLinkParseResult.Valid) {
                app.diagnosticLogs.record(
                    category = "INTENT",
                    action = "WECHAT_LINK_DETECTED",
                    fields = mapOf("intentAction" to rawAction, "mime" to rawMime)
                )
                showWeChatBillLinkConfirmDialog(parseResult.link)
                return
            }

            val isWebUrl = WeChatBillLinkDownloader.looksLikeWebUrlText(sharedText)
            val rejectReasonCode = (parseResult as? WeChatLinkParseResult.Rejected)?.reason?.diagCode
            val diagFields = LinkedHashMap<String, Any?>().apply {
                put("intentAction", rawAction)
                put("mime", rawMime)
                put("scheme", if (isWebUrl) "HTTP" else rawScheme)
                put("stage", if (isWebUrl) "unsupported_uri" else "no_uri")
                if (isWebUrl && rejectReasonCode != null) {
                    put("errorCode", rejectReasonCode)
                }
            }
            app.diagnosticLogs.record(
                category = "INTENT",
                action = "EXTERNAL_INTAKE_IGNORED",
                fields = diagFields
            )
            Toast.makeText(
                this,
                if (isWebUrl) {
                    "收到的是网页链接而非账单文件，请先用浏览器下载 .xlsx/.csv 后，在主界面点「导入账单」"
                } else {
                    "未收到可读取的外部文件，请在微信内先下载原文件后重试，或在主界面点「导入账单」"
                },
                Toast.LENGTH_LONG
            ).show()
            return
        }
        app.diagnosticLogs.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE",
            fields = mapOf(
                "intentAction" to rawAction,
                "mime" to rawMime,
                "scheme" to rawScheme,
                "sniffKind" to batch.kind.name,
                "uriCount" to batch.uris.size,
                "truncated" to batch.truncatedCount,
                "rejected" to batch.rejectedCount
            )
        )
        // Consume intent immediately so screen rotation / activity recreation never replays it
        incoming?.action = Intent.ACTION_MAIN
        incoming?.data = null
        incoming?.clipData = null
        incoming?.removeExtra(Intent.EXTRA_STREAM)

        if (batch.uris.isEmpty()) {
            Toast.makeText(this, "外部文件来源不受支持或无读取权限，已拦截", Toast.LENGTH_LONG).show()
            return
        }
        if (batch.truncatedCount > 0) {
            Toast.makeText(
                this,
                "超出单次处理上限，已仅保留前 ${batch.uris.size} 项",
                Toast.LENGTH_LONG
            ).show()
        }

        if (batch.kind == ExternalPayloadKind.IMAGE) {
            startManualOcrBatch(batch.uris)
            return
        }

        // Enforce single in-flight external bill intake BEFORE touching ContentResolver
        if (!externalBillIntakeBusy.compareAndSet(false, true)) {
            Toast.makeText(this, "正在处理上一份外部账单，请先完成或取消", Toast.LENGTH_LONG).show()
            return
        }

        val targetUri = batch.uris.first()
        screenScope.launch {
            var handedOffToDialog = false
            try {
                // Query external provider metadata strictly off the main thread with a hard deadline
                val displayName = ExternalIntentGuard.queryProviderWithTimeout(
                    timeoutMs = 2_000L,
                    fallback = "外部官方账单"
                ) {
                    queryDisplayName(targetUri)
                }
                val bytes = ExternalIntentGuard.readBoundedExternalBytes(
                    resolver = contentResolver,
                    uri = targetUri,
                    maxBytes = ExternalIntentGuard.MAX_BILL_FILE_BYTES,
                    timeoutMs = ExternalIntentGuard.DEFAULT_STREAM_READ_TIMEOUT_MS,
                    isCancelled = { !isActive }
                )
                when (ExternalIntentGuard.sniffPayloadKind(bytes)) {
                    ExternalPayloadKind.IMAGE -> {
                        externalBillIntakeBusy.set(false)
                        withContext(Dispatchers.Main) {
                            if (!isDestroyed && !isFinishing) {
                                startManualOcrBatch(listOf(targetUri))
                            }
                        }
                    }
                    ExternalPayloadKind.BILL_ARCHIVE_OR_TABLE -> {
                        val formatLabel = ExternalIntentGuard.detectBillFormatLabel(bytes)
                        handedOffToDialog = true
                        withContext(Dispatchers.Main) {
                            if (isDestroyed || isFinishing) {
                                externalBillIntakeBusy.set(false)
                            } else {
                                showExternalBillConfirmDialog(
                                    bytes = bytes,
                                    displayName = displayName,
                                    formatLabel = formatLabel
                                )
                            }
                        }
                    }
                    ExternalPayloadKind.UNSUPPORTED -> {
                        withContext(Dispatchers.Main) {
                            if (!isDestroyed && !isFinishing) {
                                Toast.makeText(this@MainActivity, "不支持的文件格式（仅支持账单 ZIP/XLSX/CSV 或静态图片）", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed && !isFinishing) {
                        Toast.makeText(
                            this@MainActivity,
                            "读取外部文件失败：${e.message ?: "权限或格式受限"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } finally {
                if (!handedOffToDialog) {
                    externalBillIntakeBusy.set(false)
                }
            }
        }
    }

    /**
     * Strictly opt-in manual fallback for WeChat official bill download links (`tenpay.wechatpay.cn`).
     * - Zero network requests occur before the user explicitly taps "下载并导入".
     * - Single in-flight guard prevents duplicate/concurrent downloads; cancelling releases all resources.
     */
    private fun showWeChatBillLinkConfirmDialog(link: ValidatedWeChatBillLink) {
        if (!externalBillIntakeBusy.compareAndSet(false, true)) {
            app.diagnosticLogs.record(
                category = "INTENT",
                action = "WECHAT_LINK_DOWNLOAD",
                fields = mapOf("outcome" to "REJECTED", "errorCode" to "BUSY")
            )
            Toast.makeText(this, "正在处理上一份外部账单，请先完成或取消", Toast.LENGTH_LONG).show()
            return
        }
        val confirmed = AtomicBoolean(false)
        AlertDialog.Builder(this)
            .setTitle("直连下载微信官方账单？")
            .setMessage(
                "检测到微信官方账单下载链接（tenpay.wechatpay.cn）。\n\n" +
                    "点击「下载并导入」后，本应用将仅本次直连腾讯官方服务器拉取该账单并完全在本地离线解析入账，不经过任何第三方，不保存链接。\n\n" +
                    "说明：若腾讯要求登录态或返回加密压缩包，将自动停止并引导你用浏览器下载后手动导入。"
            )
            .setPositiveButton("下载并导入") { _, _ ->
                if (!confirmed.compareAndSet(false, true)) return@setPositiveButton
                app.diagnosticLogs.record(category = "INTENT", action = "WECHAT_LINK_CONFIRMED")
                startWeChatBillLinkDownload(link)
            }
            .setNegativeButton("取消") { _, _ ->
                if (confirmed.compareAndSet(false, true)) {
                    externalBillIntakeBusy.set(false)
                    app.diagnosticLogs.record(category = "INTENT", action = "WECHAT_LINK_CANCELLED")
                    Toast.makeText(this, "已取消下载微信账单", Toast.LENGTH_SHORT).show()
                }
            }
            .setOnCancelListener {
                if (confirmed.compareAndSet(false, true)) {
                    externalBillIntakeBusy.set(false)
                    app.diagnosticLogs.record(category = "INTENT", action = "WECHAT_LINK_CANCELLED")
                }
            }
            .show()
    }

    private fun startWeChatBillLinkDownload(link: ValidatedWeChatBillLink) {
        val cancelledByUser = AtomicBoolean(false)
        fun triggerCancel() {
            cancelledByUser.set(true)
            activeWeChatLinkAbort.getAndSet(null)?.let { abortFn ->
                // Run socket disconnect/close strictly off the main thread
                app.appScope.launch(Dispatchers.IO) { runCatching { abortFn() } }
            }
            wechatLinkJob?.cancel()
        }
        val loadingDialog = AlertDialog.Builder(this)
            .setTitle("正在直连下载微信账单")
            .setMessage("正在从 tenpay.wechatpay.cn 获取账单并在本地解析，请稍候…")
            .setNegativeButton("取消") { _, _ -> triggerCancel() }
            .setCancelable(true)
            .setOnCancelListener { triggerCancel() }
            .show()

        wechatLinkJob?.cancel()
        wechatLinkJob = screenScope.launch {
            val startMs = System.currentTimeMillis()
            try {
                val result = withContext(Dispatchers.IO) {
                    WeChatBillLinkDownloader.downloadAndParse(
                        link = link,
                        profile = app.engine.profile,
                        isCancelled = { cancelledByUser.get() || !isActive },
                        onAbortHandle = { abortFn ->
                            activeWeChatLinkAbort.set(abortFn)
                            if (cancelledByUser.get() || !isActive) {
                                activeWeChatLinkAbort.getAndSet(null)?.invoke()
                            }
                        }
                    )
                }
                val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                when (result) {
                    is WeChatLinkDownloadResult.Success -> {
                        if (cancelledByUser.get() || !isActive) return@launch
                        val report = withContext(Dispatchers.IO) {
                            app.engine.importOfficialBillDocument(result.document)
                        }
                        app.diagnosticLogs.record(
                            category = "INTENT",
                            action = "WECHAT_LINK_DOWNLOAD",
                            fields = mapOf(
                                "outcome" to "OK",
                                "elapsedMs" to elapsedMs
                            )
                        )
                        withContext(Dispatchers.Main) {
                            runCatching { loadingDialog.dismiss() }
                            if (!isDestroyed && !isFinishing) {
                                refreshUi()
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("微信官方账单导入完成")
                                    .setMessage(
                                        "已直连解析并入账（纯本地离线计算）：\n\n" +
                                            "新增入账：${report.insertedCount} 笔\n" +
                                            "补全已有：${report.backfilledCount} 笔\n" +
                                            "重复跳过：${report.skippedDuplicateCount} 笔\n" +
                                            "待核对：${report.needsReviewCount} 笔" +
                                            if (report.skippedUnsupportedCurrencyCount > 0) {
                                                "\n非人民币/币种冲突跳过：${report.skippedUnsupportedCurrencyCount} 行"
                                            } else {
                                                ""
                                            }
                                    )
                                    .setPositiveButton("确定", null)
                                    .show()
                            }
                        }
                    }
                    is WeChatLinkDownloadResult.Failure -> {
                        app.diagnosticLogs.record(
                            category = "INTENT",
                            action = "WECHAT_LINK_DOWNLOAD",
                            fields = mapOf(
                                "outcome" to if (result.errorCode.diagCode == "CANCELLED") "REJECTED" else "ERROR",
                                "errorCode" to result.errorCode.diagCode,
                                "elapsedMs" to elapsedMs
                            )
                        )
                        withContext(Dispatchers.Main) {
                            runCatching { loadingDialog.dismiss() }
                            if (!isDestroyed && !isFinishing && result.errorCode.diagCode != "CANCELLED") {
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("直连下载未完成")
                                    .setMessage(result.errorCode.userMessage)
                                    .setPositiveButton("从文件导入") { _, _ ->
                                        launchOfficialBillPicker()
                                    }
                                    .setNegativeButton("关闭", null)
                                    .show()
                            }
                        }
                    }
                }
            } finally {
                activeWeChatLinkAbort.set(null)
                externalBillIntakeBusy.set(false)
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    runCatching { loadingDialog.dismiss() }
                }
            }
        }
    }

    /**
     * Mandatory user confirmation gate for external ACTION_VIEW / ACTION_SEND bill files.
     * Cancelling writes zero rows to the database; confirming runs official import exactly once.
     */
    private fun showExternalBillConfirmDialog(
        bytes: ByteArray,
        displayName: String,
        formatLabel: String
    ) {
        val safeName = displayName.trim().ifBlank { "外部官方账单" }.take(64)
        val sizeKb = ((bytes.size + 1023) / 1024).coerceAtLeast(1)
        val confirmed = AtomicBoolean(false)
        AlertDialog.Builder(this)
            .setTitle("确认导入外部官方账单")
            .setMessage(
                "检测到外部传入的账单文件：\n\n" +
                    "• 文件：$safeName\n" +
                    "• 格式：$formatLabel\n" +
                    "• 大小：约 $sizeKb KB\n\n" +
                    "仅在本机离线解析与幂等对账，不会上传云端。确认后将导入账本；点击取消不会写入任何数据。"
            )
            .setPositiveButton("确认导入") { _, _ ->
                if (!confirmed.compareAndSet(false, true)) return@setPositiveButton
                screenScope.launch {
                    try {
                        runOfficialBillImport(bytes, safeName, password = null)
                    } finally {
                        externalBillIntakeBusy.set(false)
                    }
                }
            }
            .setNegativeButton("取消") { _, _ ->
                externalBillIntakeBusy.set(false)
                Toast.makeText(this, "已取消导入外部账单", Toast.LENGTH_SHORT).show()
            }
            .setOnCancelListener {
                if (!confirmed.get()) {
                    externalBillIntakeBusy.set(false)
                    Toast.makeText(this, "已取消导入外部账单", Toast.LENGTH_SHORT).show()
                }
            }
            .setCancelable(true)
            .show()
    }

    private fun startManualOcrBatch(uris: List<Uri>) {
        if (uris.isEmpty()) return
        // Strictly bound in-flight OCR batches BEFORE opening/decoding any URI so rapid bursts never pile up
        if (!ocrBatchBusy.compareAndSet(false, true)) {
            Toast.makeText(this, "正在离线识图中，请先等待当前批次完成或取消", Toast.LENGTH_SHORT).show()
            return
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("正在纯离线识图…")
            .setMessage("本机 ONNX 引擎正在识别第 1 / ${uris.size} 张截图（零联网、不落盘）")
            .setCancelable(true)
            .setNegativeButton("取消") { _, _ -> ocrJob?.cancel() }
            .create()
        progressDialog.setOnCancelListener { ocrJob?.cancel() }
        progressDialog.show()

        ocrJob = screenScope.launch {
            val candidates = ArrayList<OcrBillCandidate>(uris.size)
            val failedHints = ArrayList<String>()
            try {
                for ((idx, uri) in uris.withIndex()) {
                    if (!isActive) break
                    withContext(Dispatchers.Main) {
                        if (!isDestroyed && !isFinishing && progressDialog.isShowing) {
                            progressDialog.setMessage("本机 ONNX 引擎正在识别第 ${idx + 1} / ${uris.size} 张截图（零联网、不落盘）")
                        }
                    }
                    try {
                        val imageInput = OcrBitmapLoader.loadFromContentUri(
                            resolver = contentResolver,
                            uri = uri,
                            timeoutMs = OcrBudgetConfig.STREAM_READ_TIMEOUT_MS,
                            isCancelled = { !isActive }
                        )
                        val recognized = app.ocrEngine.recognize(
                            image = imageInput,
                            isCancelled = { !isActive }
                        )
                        when (val parsed = OcrBillCandidateParser.parse(recognized, System.currentTimeMillis())) {
                            is OcrBillParseOutcome.Candidate -> candidates.add(parsed.candidate)
                            is OcrBillParseOutcome.Rejected -> {
                                app.engine.store.addLog("OCR_DIAG", "手动识图拦截：${parsed.diagCode.code}")
                                failedHints.add("第 ${idx + 1} 张：${parsed.userHint}")
                            }
                        }
                    } catch (e: OcrEngineException) {
                        app.engine.store.addLog("OCR_DIAG", "手动识图失败：${e.diagCode.code}")
                        failedHints.add("第 ${idx + 1} 张：无法解码或超出安全预算（${e.diagCode.code}）")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        app.engine.store.addLog("OCR_DIAG", "手动识图异常：ocr_inference_failed")
                        failedHints.add("第 ${idx + 1} 张：识别失败")
                    }
                }
            } finally {
                ocrBatchBusy.set(false)
                withContext(Dispatchers.Main) {
                    if (!isDestroyed && !isFinishing) {
                        runCatching { progressDialog.dismiss() }
                    }
                }
            }

            if (!isActive) return@launch
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                if (candidates.isEmpty()) {
                    val msg = if (failedHints.isNotEmpty()) failedHints.joinToString("\n") else "未识别到可确认的账单记录"
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("未生成账单候选")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                } else {
                    showOcrCandidateQueue(candidates, 0, failedHints)
                }
            }
        }
    }

    private fun showOcrCandidateQueue(
        candidates: List<OcrBillCandidate>,
        index: Int,
        failedHints: List<String>
    ) {
        if (isDestroyed || isFinishing) return
        if (index >= candidates.size) {
            refreshUi()
            if (failedHints.isNotEmpty()) {
                Toast.makeText(this, "另 ${failedHints.size} 张截图未识别为账单", Toast.LENGTH_LONG).show()
            }
            return
        }
        val cand = candidates[index]
        screenScope.launch {
            val conflict = app.engine.inspectOcrCandidate(cand)
            withContext(Dispatchers.Main) {
                if (!isDestroyed && !isFinishing) {
                    showOcrCandidateConfirmDialog(
                        candidate = cand,
                        conflict = conflict,
                        positionLabel = "${index + 1}/${candidates.size}",
                        onDone = { showOcrCandidateQueue(candidates, index + 1, failedHints) }
                    )
                }
            }
        }
    }

    private fun showOcrCandidateConfirmDialog(
        candidate: OcrBillCandidate,
        conflict: LedgerEngine.OcrConflictCheck,
        positionLabel: String,
        onDone: () -> Unit
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val infoTv = TextView(this).apply {
            textSize = 12f
            val dirLabel = when (candidate.direction) {
                TxDirection.INCOME -> "收入 (+)"
                TxDirection.REFUND -> "退款"
                else -> "支出 (-)"
            }
            val timeStr = candidate.eventTimeMs?.let {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(it))
            } ?: "未识别到精确时间（将使用当前时间）"
            val warnLines = buildList {
                if (conflict.strongIdExactMatchTxId != null) {
                    add("⚠ 已存在同强单号/同收款时间记录，确认将自动幂等跳过。")
                }
                if (conflict.strongIdConflictTxId != null) {
                    add("⚠ 强单号冲突：账本中同单号记录金额或方向不一致，禁止静默覆盖。")
                }
                if (conflict.strongIdIgnoredTxId != null) {
                    add("⚠ 账本中已存在同强单号的「已忽略」记录，禁止静默重复入账。")
                }
                if (conflict.weakCandidates.isNotEmpty()) {
                    add("ℹ 检测到 ${conflict.weakCandidates.size} 笔同额近时间既有账单，请在下方勾选具体合并目标，或选择「确认记一笔」。")
                }
                addAll(candidate.reviewReasons.map { "• $it" })
            }
            text = buildString {
                appendLine("来源：${candidate.appName} · $dirLabel · 耗时 ${candidate.elapsedMs}ms")
                appendLine("时间：$timeStr")
                if (warnLines.isNotEmpty()) {
                    appendLine()
                    warnLines.forEach { appendLine(it) }
                }
            }.trimEnd()
        }
        container.addView(infoTv)

        var selectedDirection = candidate.direction
        val dirRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnDirOut = Button(this).apply { text = "支出" }
        val btnDirIn = Button(this).apply { text = "收入" }
        val btnDirRefund = Button(this).apply { text = "退款" }
        fun refreshDirButtons() {
            btnDirOut.alpha = if (selectedDirection == TxDirection.EXPENSE) 1.0f else 0.45f
            btnDirIn.alpha = if (selectedDirection == TxDirection.INCOME) 1.0f else 0.45f
            btnDirRefund.alpha = if (selectedDirection == TxDirection.REFUND) 1.0f else 0.45f
        }
        btnDirOut.setOnClickListener { selectedDirection = TxDirection.EXPENSE; refreshDirButtons() }
        btnDirIn.setOnClickListener { selectedDirection = TxDirection.INCOME; refreshDirButtons() }
        btnDirRefund.setOnClickListener { selectedDirection = TxDirection.REFUND; refreshDirButtons() }
        refreshDirButtons()
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        dirRow.addView(btnDirOut, lp)
        dirRow.addView(btnDirIn, lp)
        dirRow.addView(btnDirRefund, lp)
        container.addView(dirRow)

        val etMerchant = EditText(this).apply {
            hint = "商户/对方名称"
            setText(candidate.merchant)
        }
        container.addView(etMerchant)

        val etAmount = EditText(this).apply {
            hint = "金额（元，例如 506.00）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.2f", MoneyMath.minorToDouble(candidate.amountMinor, candidate.scale)))
        }
        container.addView(etAmount)

        val inferredCat = AiClient.inferCategory(
            "${candidate.noteTag} ${candidate.merchant}",
            candidate.merchant,
            candidate.direction
        )
        val etCategory = EditText(this).apply {
            hint = "分类（如 餐饮 / 交通 / 日用 / 人情转账）"
            setText(inferredCat)
        }
        container.addView(etCategory)

        val etSummary = EditText(this).apply {
            hint = "摘要备注"
            setText(candidate.noteTag.ifBlank { "${candidate.merchant} ${candidate.appName}截图" })
        }
        container.addView(etSummary)

        var selectedMergeTarget: LedgerEngine.OcrWeakCandidate? = null
        if (conflict.weakCandidates.isNotEmpty()) {
            val mergeHeader = TextView(this).apply {
                textSize = 12f
                text = "选择要合并的既有账单（仅点击「合并至选中账单」时生效）："
                setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt())
            }
            container.addView(mergeHeader)

            val radioGroup = RadioGroup(this).apply {
                orientation = RadioGroup.VERTICAL
            }
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
            conflict.weakCandidates.forEachIndexed { idx, option ->
                val statusLabel = if (option.status == TxStatus.NEEDS_REVIEW) "待核对" else "已入账"
                val amtLabel = MoneyMath.formatUnsignedMinor(option.amountMinor, option.currency, option.scale)
                val rb = RadioButton(this).apply {
                    id = View.generateViewId()
                    textSize = 12f
                    text = "${option.merchant} · $amtLabel · ${fmt.format(Date(option.occurredAtMs))} ($statusLabel)"
                    setOnClickListener { selectedMergeTarget = option }
                }
                radioGroup.addView(rb)
                if (conflict.weakCandidates.size == 1 && idx == 0) {
                    rb.isChecked = true
                    selectedMergeTarget = option
                }
            }
            container.addView(radioGroup)
        }

        val scrollWrapper = ScrollView(this).apply {
            addView(container)
        }

        fun commitWith(
            mode: LedgerEngine.OcrCommitMode,
            mergeTarget: LedgerEngine.OcrWeakCandidate?,
            dialogToDismiss: AlertDialog
        ) {
            val editedAmt = etAmount.text.toString().trim().toDoubleOrNull()?.let { MoneyMath.doubleToMinor(it, candidate.scale) }
            if (editedAmt == null || editedAmt <= 0L) {
                Toast.makeText(this, "请输入大于 0 的有效金额", Toast.LENGTH_SHORT).show()
                return
            }
            if (mode == LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING && mergeTarget == null) {
                Toast.makeText(this, "请先在列表中明确勾选要合并的既有账单", Toast.LENGTH_SHORT).show()
                return
            }
            val editedMerchant = etMerchant.text.toString().trim()
            val editedCategory = etCategory.text.toString().trim()
            val editedSummary = etSummary.text.toString().trim()
            dialogToDismiss.dismiss()
            screenScope.launch {
                val res = app.engine.commitOcrCandidate(
                    candidate = candidate,
                    editedMerchant = editedMerchant,
                    editedCategory = editedCategory,
                    editedAmountMinor = editedAmt,
                    editedDirection = selectedDirection,
                    editedSummary = editedSummary,
                    mode = mode,
                    mergeTargetTxId = mergeTarget?.txId,
                    expectedMergeTargetRevision = mergeTarget?.revision
                )
                app.diagnosticLogs.record(
                    category = "OCR",
                    action = "COMMIT",
                    fields = mapOf(
                        "opType" to mode.name,
                        "direction" to selectedDirection.name,
                        "elapsedMs" to candidate.elapsedMs,
                        "outcome" to res.javaClass.simpleName
                    )
                )
                withContext(Dispatchers.Main) {
                    if (isDestroyed || isFinishing) return@withContext
                    if (res is LedgerEngine.OcrCommitResult.StrongIdIgnoredConflict) {
                        val ignoredId = conflict.strongIdIgnoredTxId
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("该单号此前已被忽略")
                            .setMessage("账本「内部/忽略」中已存在同强单号记录，已阻止重复入账。你可以前往查看详情，按需撤销误记或手动恢复为支出/收入。")
                            .setPositiveButton("去查看") { _, _ ->
                                openIgnoredTransactionById(ignoredId)
                                onDone()
                            }
                            .setNegativeButton("暂不处理") { _, _ ->
                                onDone()
                            }
                            .setOnCancelListener { onDone() }
                            .show()
                        return@withContext
                    }
                    val msg = when (res) {
                        is LedgerEngine.OcrCommitResult.CommittedNew -> "已离线确认入账（点该条记录可一键撤回）"
                        is LedgerEngine.OcrCommitResult.MergedExisting -> "已合并至选中账单"
                        is LedgerEngine.OcrCommitResult.AlreadyExists -> "同单号记录已存在，未重复入账"
                        is LedgerEngine.OcrCommitResult.StrongIdConflict -> "强单号金额/方向冲突，已阻止覆盖"
                        is LedgerEngine.OcrCommitResult.StrongIdIgnoredConflict -> "同强单号记录已被忽略，已阻止重复入账"
                        LedgerEngine.OcrCommitResult.TargetNotFound -> "目标账单不存在，未合并"
                        LedgerEngine.OcrCommitResult.MergeTargetMismatch -> "目标账单状态、版本或金额已变化，已阻止合并"
                        LedgerEngine.OcrCommitResult.DeferredRestore -> "正在恢复备份，请稍后重试"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    onDone()
                }
            }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("核对离线识图候选 ($positionLabel)")
            .setView(scrollWrapper)
            .setPositiveButton("确认记一笔", null)
            .setNegativeButton("跳过/取消") { _, _ ->
                onDone()
            }
        val ignoredTxId = conflict.strongIdIgnoredTxId
        if (ignoredTxId != null) {
            builder.setNeutralButton("去查看") { _, _ ->
                openIgnoredTransactionById(ignoredTxId)
                onDone()
            }
        } else if (conflict.weakCandidates.isNotEmpty()) {
            builder.setNeutralButton("合并至选中账单", null)
        }
        val dialog = builder.setCancelable(false).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                commitWith(LedgerEngine.OcrCommitMode.CREATE_NEW, null, dialog)
            }
            if (ignoredTxId == null && conflict.weakCandidates.isNotEmpty()) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                    commitWith(LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING, selectedMergeTarget, dialog)
                }
            }
        }
        dialog.show()
    }

    private fun openIgnoredTransactionById(txId: String?) {
        switchTab(Tab.IGNORED)
        if (txId.isNullOrBlank()) return
        screenScope.launch {
            val tx = app.engine.store.getTransaction(txId)
            withContext(Dispatchers.Main) {
                if (!isDestroyed && !isFinishing && tx != null) {
                    showTransactionDetailSheet(tx)
                }
            }
        }
    }

    private fun showBillImportReportDialog(report: BillImportReport) {
        val msg = buildString {
            appendLine("识别来源：${report.platformName}官方账单（共解析 ${report.totalRowsParsed} 条有效成交）")
            appendLine()
            appendLine("• 新增导入：${report.insertedCount} 笔（含群收款/离线消费）")
            if (report.backfilledCount > 0) {
                appendLine("• 强单号回填：${report.backfilledCount} 笔")
            }
            appendLine("• 幂等跳过：${report.skippedDuplicateCount} 笔（同单号已存在，未重复）")
            appendLine("• 内部互转：${report.internalTransferCount} 笔（已归入内部/忽略）")
            appendLine("• 跳过非成交：${report.skippedNonCompletedCount} 笔（未付款/关闭等）")
            if (report.skippedMalformedCount > 0) {
                appendLine("• 格式异常跳过：${report.skippedMalformedCount} 行（日期或金额格式无效）")
            }
            if (report.skippedUnsupportedCurrencyCount > 0) {
                appendLine("• 不支持币种/币种冲突跳过：${report.skippedUnsupportedCurrencyCount} 行（当前仅支持人民币 CNY）")
            }
            if (report.needsReviewCount > 0) {
                appendLine("• 待核对：${report.needsReviewCount} 笔（含疑似与既有通知重复的记录；点主账本「待核对」可一键合并回填或确认独立）")
            }
        }.trimEnd()

        AlertDialog.Builder(this)
            .setTitle("${report.platformName}官方账单对账完成")
            .setMessage(msg)
            .setPositiveButton("确定", null)
            .show()
    }

    private fun runBuiltInSelfTest() {
        val btnSelfTest = findViewById<Button>(R.id.btnSelfTest)
        if (!btnSelfTest.isEnabled) return
        btnSelfTest.isEnabled = false

        Toast.makeText(this, "已注入 3 组内置演示账单，约 2 秒结算...", Toast.LENGTH_SHORT).show()
        app.appScope.launch {
            try {
                val now = System.currentTimeMillis()
                app.engine.ingestNotification(
                    RawNotification("com.tencent.mm", "微信", "微信支付", "微信支付凭证：向蜜雪冰城付款12.00元，商品：柠檬水", now)
                )
                app.engine.ingestNotification(
                    RawNotification("cmb.pb", "招商银行", "动账提醒", "您尾号6288储蓄卡消费人民币12.00元，商户：财付通-蜜雪冰城", now + 300L)
                )
                app.engine.ingestNotification(
                    RawNotification("cmb.pb", "招商银行", "银证转账", "您尾号6288账户银行转证券向华泰证券第三方存管转出10000.00元", now + 500L)
                )
                app.engine.ingestNotification(
                    RawNotification("com.tencent.mm", "微信", "微信支付分", "您已在拼多多0元下单，已使用先用后付，确认收货后自动扣款59.00元", now + 700L)
                )
                delay(1500L)
                app.engine.flushExpired(forceAll = true)
                withContext(Dispatchers.Main) {
                    refreshUi()
                    Toast.makeText(this@MainActivity, "自检完成！主账本已入账 2 笔（含 1 笔待核对），内部/忽略栏已拦 2 笔", Toast.LENGTH_LONG).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    btnSelfTest.isEnabled = true
                }
            }
        }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etRealName = view.findViewById<EditText>(R.id.etRealName)
        val etAliases = view.findViewById<EditText>(R.id.etAliases)
        val etCardTails = view.findViewById<EditText>(R.id.etCardTails)
        val etBrokers = view.findViewById<EditText>(R.id.etBrokers)
        val cbUseRealApi = view.findViewById<CheckBox>(R.id.cbUseRealApi)
        val cbAutoAiGatekeeper = view.findViewById<CheckBox>(R.id.cbAutoAiGatekeeper)
        val cbCreditRepaymentAsExpense = view.findViewById<CheckBox>(R.id.cbCreditRepaymentAsExpense)
        val cbAutoMergeHighConfidence = view.findViewById<CheckBox>(R.id.cbAutoMergeHighConfidence)
        val tvCloudAiStatus = view.findViewById<TextView>(R.id.tvCloudAiStatus)
        val etModel = view.findViewById<EditText>(R.id.etModel)
        val etApiKey = view.findViewById<EditText>(R.id.etApiKey)
        val btnClearCloudAiKey = view.findViewById<Button>(R.id.btnClearCloudAiKey)
        val btnCommitPendingQueueLocal = view.findViewById<Button>(R.id.btnCommitPendingQueueLocal)
        val btnImportOfficialBill = view.findViewById<Button>(R.id.btnImportOfficialBill)
        val btnExportCsv = view.findViewById<Button>(R.id.btnExportCsv)
        val btnExportBackup = view.findViewById<Button>(R.id.btnExportBackup)
        val btnRestoreBackup = view.findViewById<Button>(R.id.btnRestoreBackup)
        val tvAppVersionInfo = view.findViewById<TextView>(R.id.tvAppVersionInfo)
        val btnCheckUpdate = view.findViewById<Button>(R.id.btnCheckUpdate)

        val buildFlavorLabel = if (BuildConfig.DEBUG) "调试共存版(.debug)" else "正式签名版"
        tvAppVersionInfo.text = "当前版本：v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) · $buildFlavorLabel\n" +
            "更新源：GitHub Releases (${BuildConfig.GITHUB_REPO})，下载前强制校验 SHA-256。"

        val p = app.engine.profile
        etRealName.setText(p.realName)
        etAliases.setText(p.aliases.joinToString(","))
        etCardTails.setText(p.ownCardTails.joinToString(","))
        etBrokers.setText(p.brokers.joinToString(","))

        val cloudSettings = app.cloudAiStore.loadSettings()
        cbUseRealApi.isChecked = cloudSettings.enabled
        cbAutoAiGatekeeper.isChecked = cloudSettings.autoGateEnabled
        cbCreditRepaymentAsExpense.isChecked = cloudSettings.creditRepaymentPolicy == com.walletwatcher.app.core.CreditRepaymentPolicy.RECORD_AS_EXPENSE
        cbAutoMergeHighConfidence.isChecked = cloudSettings.autoMergeHighConfidence
        etModel.setText(cloudSettings.model)
        etApiKey.setText("")
        fun renderCloudStatus(s: com.walletwatcher.app.core.CloudAiSettings) {
            tvCloudAiStatus.text = when {
                s.enabled && s.autoGateEnabled && s.hasApiKey -> "状态：已启用 DeepSeek（含每笔入账前 AI 审单 · 模型 ${s.model}）"
                s.enabled && s.hasApiKey -> "状态：已启用 DeepSeek（仅手动单笔分类 · 模型 ${s.model}）"
                s.hasApiKey -> "状态：已关闭（已加密保存 API Key，当前纯离线）"
                else -> "状态：未配置 API Key（纯离线）"
            }
        }
        renderCloudStatus(cloudSettings)
        btnClearCloudAiKey.setOnClickListener {
            btnClearCloudAiKey.isEnabled = false
            screenScope.launch(Dispatchers.IO) {
                val clearResult = runCatching { app.cloudAiStore.clearApiKeyAndDisable() }
                val actualSettings = clearResult.getOrElse { app.cloudAiStore.loadSettings() }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    btnClearCloudAiKey.isEnabled = true
                    cbUseRealApi.isChecked = actualSettings.enabled
                    cbAutoAiGatekeeper.isChecked = actualSettings.autoGateEnabled
                    etApiKey.setText("")
                    renderCloudStatus(actualSettings)
                    if (clearResult.isSuccess) {
                        Toast.makeText(
                            this@MainActivity,
                            "已清空 DeepSeek API Key 并关闭云端分类",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "清空 DeepSeek 配置写盘失败，已强制关闭云端分类，请检查存储空间后重试",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
        btnCommitPendingQueueLocal.setOnClickListener {
            btnCommitPendingQueueLocal.isEnabled = false
            screenScope.launch(Dispatchers.IO) {
                val committed = runCatching { app.engine.commitPendingQueueLocally() }.getOrDefault(0)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    btnCommitPendingQueueLocal.isEnabled = true
                    val msg = if (committed > 0) {
                        "已将 $committed 笔待审队列记录改用本地引擎入账"
                    } else {
                        "当前没有待处理的离线/待审队列记录"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("档案、备份与更新")
            .setView(view)
            .setPositiveButton("保存") { _, _ ->
                fun splitCsv(s: String) = s.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                val newProfile = UserProfile(
                    realName = etRealName.text.toString().trim(),
                    aliases = splitCsv(etAliases.text.toString()),
                    ownCardTails = splitCsv(etCardTails.text.toString()),
                    brokers = splitCsv(etBrokers.text.toString()).ifEmpty { UserProfile().brokers }
                )
                val wantCloudEnabled = cbUseRealApi.isChecked
                val wantAutoGate = cbAutoAiGatekeeper.isChecked
                val wantRepaymentPolicy = if (cbCreditRepaymentAsExpense.isChecked) {
                    com.walletwatcher.app.core.CreditRepaymentPolicy.RECORD_AS_EXPENSE
                } else {
                    com.walletwatcher.app.core.CreditRepaymentPolicy.IGNORE_AS_INTERNAL
                }
                val wantAutoMerge = cbAutoMergeHighConfidence.isChecked
                val modelInput = etModel.text.toString().trim().ifBlank { DeepSeekClassifierClient.DEFAULT_MODEL }
                val apiKeyRaw = etApiKey.text.toString()
                val newKeyParam: String? = if (apiKeyRaw.isBlank()) null else apiKeyRaw.trim()

                if (!DeepSeekClassifierClient.isValidModelName(modelInput)) {
                    Toast.makeText(this@MainActivity, "DeepSeek 模型名格式不合法，未保存云端配置", Toast.LENGTH_LONG).show()
                }
                app.appScope.launch {
                    app.engine.updateProfile(newProfile)
                    val modelValid = DeepSeekClassifierClient.isValidModelName(modelInput)
                    val savedCloudResult = if (modelValid) {
                        runCatching {
                            app.cloudAiStore.saveSettings(
                                enabled = wantCloudEnabled,
                                model = modelInput,
                                newApiKey = newKeyParam,
                                autoGateEnabled = wantAutoGate,
                                creditRepaymentPolicy = wantRepaymentPolicy,
                                autoMergeHighConfidence = wantAutoMerge
                            )
                        }
                    } else {
                        null
                    }
                    if (app.engine.aiConfig.mode != AiConfig.MODE_LOCAL) {
                        val localAi = AiConfig(mode = AiConfig.MODE_LOCAL)
                        app.engine.updateAiConfig(newConfig = localAi, persistConfig = localAi)
                    }
                    withContext(Dispatchers.Main) {
                        val savedCloud = savedCloudResult?.getOrNull()
                        val cloudHint = when {
                            !modelValid -> "（本地档案已保存，DeepSeek 模型名不合法未修改）"
                            savedCloudResult != null && savedCloudResult.isFailure -> "（本地档案已保存，DeepSeek 配置写盘失败，仅本次运行已暂停自动审单，请重试确认关闭）"
                            savedCloud == null -> "（本地档案已保存）"
                            savedCloud.enabled && savedCloud.autoGateEnabled -> "（已启用 DeepSeek 单笔分类与入账前 AI 审单）"
                            savedCloud.enabled -> "（已启用 DeepSeek 单笔分类，自动记账保持纯离线）"
                            (wantCloudEnabled || wantAutoGate) && !savedCloud.hasApiKey -> "（未填 API Key，DeepSeek 保持关闭）"
                            else -> "（纯离线本地解析）"
                        }
                        Toast.makeText(
                            this@MainActivity,
                            "已保存$cloudHint",
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshUi()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .create()

        btnImportOfficialBill.setOnClickListener {
            dialog.dismiss()
            launchOfficialBillPicker()
        }

        btnExportCsv.setOnClickListener {
            dialog.dismiss()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            exportCsvLauncher.launch("wallet_watcher_ledger_$stamp.csv")
        }

        btnExportBackup.setOnClickListener {
            dialog.dismiss()
            promptPasswordDialog(
                title = "设置加密备份密码",
                hint = "采用 PBKDF2 + AES-256-GCM 本地加密，请妥善记住密码"
            ) { pwd ->
                pendingBackupPassword?.fill('\u0000')
                pendingBackupPassword = pwd
                val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                exportBackupLauncher.launch("wallet_watcher_backup_$stamp.wwbk")
            }
        }

        btnRestoreBackup.setOnClickListener {
            dialog.dismiss()
            restoreBackupLauncher.launch(arrayOf("*/*"))
        }

        btnCheckUpdate.setOnClickListener {
            dialog.dismiss()
            startManualUpdateCheck()
        }

        dialog.show()
    }

    private fun startManualUpdateCheck() {
        if (updateJob?.isActive == true) {
            Toast.makeText(this, "正在检查或下载更新，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        val loadingDialog = AlertDialog.Builder(this)
            .setTitle("检查更新")
            .setMessage("正在连接 GitHub Releases（仅手动触发）…")
            .setNegativeButton("取消") { _, _ -> updateJob?.cancel() }
            .setCancelable(true)
            .setOnCancelListener { updateJob?.cancel() }
            .show()

        updateJob = screenScope.launch {
            val res = runCatching {
                AppUpdater.checkForUpdate(currentVersionName = BuildConfig.VERSION_NAME)
            }
            res.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                runCatching { loadingDialog.dismiss() }
                res.onSuccess { outcome ->
                    when (outcome) {
                        is UpdateCheckResult.UpdateAvailable -> showUpdateAvailableDialog(outcome.release)
                        is UpdateCheckResult.UpToDate -> {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("已是最新版本")
                                .setMessage("当前版本 v${BuildConfig.VERSION_NAME} 已不低于 GitHub 最新 Release（${outcome.latestTag ?: "-"}）。")
                                .setPositiveButton("确定", null)
                                .setNeutralButton("浏览器查看 Releases") { _, _ ->
                                    openValidatedReleaseBrowser(AppUpdater.RELEASES_PAGE_URL)
                                }
                                .show()
                        }
                        UpdateCheckResult.NoReleasePublished -> {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("尚未发布正式 Release")
                                .setMessage("仓库 ${BuildConfig.GITHUB_REPO} 尚未找到包含 APK 与 checksums.txt 的 GitHub Release。配置好固定 Release 签名并推送 v* 标签后，即可在此一键检查并覆盖更新。")
                                .setPositiveButton("确定", null)
                                .setNeutralButton("打开 Releases 页") { _, _ ->
                                    openValidatedReleaseBrowser(AppUpdater.RELEASES_PAGE_URL)
                                }
                                .show()
                        }
                    }
                }.onFailure { err ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("检查更新失败")
                        .setMessage("无法从 GitHub 获取版本信息：${err.message ?: err.javaClass.simpleName}\n\n如当前网络直连 GitHub 受限，可尝试用浏览器打开 Releases 页面下载。")
                        .setPositiveButton("重试") { _, _ -> startManualUpdateCheck() }
                        .setNeutralButton("浏览器打开") { _, _ ->
                            openValidatedReleaseBrowser(AppUpdater.RELEASES_PAGE_URL)
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(release: ReleaseUpdateInfo) {
        val sizeText = if (release.apkSizeBytes > 0L) {
            String.format(Locale.CHINA, "%.2f MB", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "未知大小"
        }
        val canInstallInApp = AppUpdater.canInstallReleaseFromBuild(
            isDebugBuild = BuildConfig.DEBUG,
            trustedReleaseCertSha256Raw = BuildConfig.TRUSTED_RELEASE_CERT_SHA256
        )
        val buildNotice = when {
            !BuildConfig.DEBUG -> {
                "\n\n提示：将自动核对 checksums.txt 中的 SHA-256 与签名证书，验证通过后再拉起系统安装器保留数据覆盖更新。"
            }
            canInstallInApp -> {
                "\n\n提示：当前安装的是调试版（.debug），下载后会严格校验 SHA-256 与官方正式签名证书指纹，验证通过后作为独立正式应用安装共存（建议先导出加密备份）。"
            }
            else -> {
                "\n\n提示：当前调试版未内置官方正式签名证书指纹，为保证首次安装身份可信，应用内下载安装已禁用。请点击「浏览器打开发行页」核对 checksums.txt 与签名指纹后手动下载安装正式版。"
            }
        }
        val notesPreview = if (release.notes.isNotBlank()) {
            "\n\n更新说明：\n${release.notes.take(450)}"
        } else {
            ""
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("发现新版本：${release.tagName}")
            .setMessage("当前版本：v${BuildConfig.VERSION_NAME}\n最新版本：${release.tagName}（$sizeText）$buildNotice$notesPreview")
            .setNegativeButton("稍后", null)
        if (canInstallInApp) {
            builder.setPositiveButton("下载并校验安装") { _, _ ->
                startDownloadAndVerifyUpdate(release)
            }
            builder.setNeutralButton("浏览器打开") { _, _ ->
                openValidatedReleaseBrowser(release.htmlUrl)
            }
        } else {
            builder.setPositiveButton("浏览器打开发行页") { _, _ ->
                openValidatedReleaseBrowser(release.htmlUrl)
            }
        }
        builder.show()
    }

    private fun startDownloadAndVerifyUpdate(release: ReleaseUpdateInfo) {
        if (updateJob?.isActive == true) return
        val progressView = TextView(this).apply {
            setPadding(48, 32, 48, 16)
            text = "正在获取 checksums.txt 并下载 ${release.apkAssetName}…"
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("正在下载并校验 ${release.tagName}")
            .setView(progressView)
            .setNegativeButton("取消") { _, _ -> updateJob?.cancel() }
            .setCancelable(false)
            .show()

        var lastUiUpdateMs = 0L
        updateJob = screenScope.launch {
            val res = runCatching {
                val targetDir = AppUpdater.getUpdatesCacheDir(this@MainActivity)
                val (apkFile, sha256) = AppUpdater.downloadAndVerifyApk(
                    release = release,
                    targetDir = targetDir,
                    userAgentVersion = BuildConfig.VERSION_NAME,
                    shouldCancel = { !isActive }
                ) { downloaded, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdateMs >= 180L || (total > 0L && downloaded >= total)) {
                        lastUiUpdateMs = now
                        val msg = if (total > 0L) {
                            val pct = ((downloaded * 100L) / total).coerceIn(0L, 100L)
                            "已下载 ${downloaded / 1024} KB / ${total / 1024} KB（$pct%），完成后自动校验 SHA-256…"
                        } else {
                            "已下载 ${downloaded / 1024} KB，完成后自动校验 SHA-256…"
                        }
                        runOnUiThread {
                            if (!isDestroyed && !isFinishing) progressView.text = msg
                        }
                    }
                }
                val (archive, preflight) = try {
                    val inspected = AppUpdater.inspectApkArchive(this@MainActivity, apkFile, sha256)
                    val installedCode = AppUpdater.getInstalledVersionCode(this@MainActivity)
                        .takeIf { it > 0L } ?: BuildConfig.VERSION_CODE.toLong()
                    val check = AppUpdater.evaluateInstallPreflight(
                        installedPackageName = packageName,
                        installedVersionCode = installedCode,
                        installedSigningCertSha256s = AppUpdater.getInstalledSigningCertSha256s(this@MainActivity),
                        archive = inspected,
                        trustedReleaseCertSha256s = AppUpdater.parseTrustedCertFingerprints(
                            BuildConfig.TRUSTED_RELEASE_CERT_SHA256
                        )
                    )
                    if (check is ApkInstallPreflight.Blocked) {
                        runCatching { apkFile.delete() }
                    }
                    inspected to check
                } catch (t: Throwable) {
                    runCatching { apkFile.delete() }
                    throw t
                }
                archive to preflight
            }
            if (!isActive) return@launch
            res.exceptionOrNull()?.let { if (it is CancellationException) throw it }

            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                runCatching { progressDialog.dismiss() }
                res.onSuccess { (archive, preflight) ->
                    when (preflight) {
                        is ApkInstallPreflight.Blocked -> {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("已阻止安装")
                                .setMessage(preflight.reason)
                                .setPositiveButton("知道了", null)
                                .show()
                        }
                        is ApkInstallPreflight.ReadyToInstall -> {
                            launchOrRequestInstallPermission(archive)
                        }
                    }
                }.onFailure { err ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("下载或校验失败")
                        .setMessage("${err.message ?: err.javaClass.simpleName}\n\n可改用浏览器手动打开 GitHub Releases 下载核对。")
                        .setPositiveButton("浏览器打开") { _, _ ->
                            openValidatedReleaseBrowser(release.htmlUrl)
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
        }
    }

    private fun launchOrRequestInstallPermission(archive: VerifiedApkArchive) {
        if (!AppUpdater.canRequestPackageInstalls(this)) {
            pendingInstallArchive = archive
            AlertDialog.Builder(this)
                .setTitle("需要允许安装应用更新")
                .setMessage("安装包已通过 SHA-256 校验（${archive.sha256Hex.take(12)}…）。首次在应用内更新需在系统设置中开启「允许来自此来源的应用」，开启后返回即可继续安装。")
                .setPositiveButton("前往开启") { _, _ ->
                    runCatching { startActivity(AppUpdater.buildUnknownAppSourcesIntent(this)) }
                        .onFailure {
                            Toast.makeText(this, "无法打开安装权限设置，请在系统设置中手动授权", Toast.LENGTH_LONG).show()
                        }
                }
                .setNegativeButton("取消") { _, _ ->
                    pendingInstallArchive = null
                }
                .show()
            return
        }
        pendingInstallArchive = null
        launchVerifiedApkInstaller(archive)
    }

    private fun resumePendingApkInstallIfAuthorized() {
        val pending = pendingInstallArchive ?: return
        if (!AppUpdater.canRequestPackageInstalls(this)) return
        pendingInstallArchive = null
        screenScope.launch {
            val valid = runCatching {
                val updatesDir = AppUpdater.getUpdatesCacheDir(this@MainActivity).canonicalFile
                val canonicalFile = pending.file.canonicalFile
                if (!canonicalFile.isFile || canonicalFile.parentFile != updatesDir) {
                    false
                } else {
                    val recomputed = AppUpdater.computeFileSha256(canonicalFile).lowercase(Locale.US)
                    java.security.MessageDigest.isEqual(
                        recomputed.toByteArray(Charsets.US_ASCII),
                        pending.sha256Hex.lowercase(Locale.US).toByteArray(Charsets.US_ASCII)
                    )
                }
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (isDestroyed || isFinishing) return@withContext
                if (valid) {
                    launchVerifiedApkInstaller(pending)
                } else {
                    runCatching { pending.file.delete() }
                    Toast.makeText(this@MainActivity, "待安装缓存文件已失效，请重新检查更新", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchVerifiedApkInstaller(archive: VerifiedApkArchive) {
        runCatching {
            val intent = AppUpdater.buildInstallApkIntent(this, archive.file)
            startActivity(intent)
        }.onFailure { err ->
            Toast.makeText(this, "无法拉起系统安装器：${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openValidatedReleaseBrowser(url: String) {
        val safeUrl = if (AppUpdater.isAllowedReleaseHtmlUrl(url)) url else AppUpdater.RELEASES_PAGE_URL
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)))
        }.onFailure {
            Toast.makeText(this, "未找到可用浏览器打开更新页面", Toast.LENGTH_SHORT).show()
        }
    }

    private fun promptPasswordDialog(title: String, hint: String, onConfirm: (CharArray) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            this.hint = hint
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val raw = input.text.toString()
                if (raw.length < 4) {
                    Toast.makeText(this, "密码至少需要 4 位字符", Toast.LENGTH_SHORT).show()
                } else {
                    onConfirm(raw.toCharArray())
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openDeepLink(tx: Transaction) {
        val link = tx.deepLink.trim()
        if (link == "walletwatcher://launch/${ScreenBillParser.PKG_WECHAT}" || link.startsWith("weixin://")) {
            if (PermissionRouter.openWeChatApp(this)) {
                Toast.makeText(
                    this,
                    "已打开微信，请依次点击：我 → 服务 → 钱包 → 账单",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(this, "未检测到已安装的微信 App", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (link.startsWith("walletwatcher://launch/")) {
            val targetPkg = link.removePrefix("walletwatcher://launch/").trim()
            val launchIntent = runCatching { packageManager.getLaunchIntentForPackage(targetPkg) }.getOrNull()
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(launchIntent) }
            } else {
                Toast.makeText(this, "未能拉起目标 App（可能未安装）", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (link.isBlank() || link.startsWith("walletwatcher://")) {
            Toast.makeText(this, "脱敏摘要：\n${tx.sanitizedText.ifBlank { tx.aiReasoning }}", Toast.LENGTH_LONG).show()
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        }.onFailure {
            Toast.makeText(this, "未能拉起目标 App（可能未安装）", Toast.LENGTH_SHORT).show()
        }
    }
}

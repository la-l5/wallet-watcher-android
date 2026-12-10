package com.walletwatcher.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.walletwatcher.app.WalletApp
import com.walletwatcher.app.core.AccessibilitySnapshotCollector
import com.walletwatcher.app.core.AccessibleNode
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenCaptureDeduplicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ScreenProcessOutcome(
    val accepted: Boolean,
    val stage: String,
    val windowClassBucket: String,
    val visitedNodes: Int,
    val textCount: Int,
    val elapsedMs: Long,
    val observedActiveWindowId: Int = -1
)

internal data class TrailingScanToken(
    val pkg: String,
    val expectedWindowId: Int,
    val expectedSessionId: Long,
    val eventSeq: Long = 0L,
    val expectedBindGen: Long = 0L,
    val allowMismatchRebind: Boolean = true,
    val sourceEventKind: String = "UNKNOWN"
)

internal data class RebindDiagContext(
    val eventKind: String,
    val winIdState: String,
    val evidenceState: String
)

internal data class RebindScheduleDecision(
    val slot: MismatchRebindSlot?,
    val stage: String,
    val reasonCode: String,
    val diagContext: RebindDiagContext
)

internal data class MismatchRebindSlot(
    val pkg: String,
    val targetWindowId: Int,
    val expectedSessionId: Long,
    val expectedBindGen: Long,
    val deadlineMonoMs: Long
)

/**
 * Strictly read-only, opt-in AccessibilityService for WeChat and Alipay payment/receipt/bill detail pages.
 * - XML packageNames locks OS delivery to com.tencent.mm and com.eg.android.AlipayGphone only.
 * - Zero gesture/click permissions (canPerformGestures="false").
 * - Runs root resolution, bounded tree traversal, and parsing on a single-thread background executor
 *   with coalesced trailing settle rescans so Binder IPC never stalls the main thread.
 * - Binds trailing rescans to (pkg, expectedWindowId, expectedSessionId) and strictly verifies the active
 *   window + session before traversing or ingesting (never falls back to an inactive window when active root is null).
 * - Aborts immediately on password fields, keyboards, login screens, or chat windows.
 * - Emits only closed-set, metadata-only diagnostics with global monotonic rate limiting (ZERO raw text or external strings).
 */
class WalletAccessibilityService : AccessibilityService() {

    private val app: WalletApp
        get() = application as WalletApp

    private val appOrNull: WalletApp?
        get() = application as? WalletApp

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val scanExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ww-accessibility-scan").apply { isDaemon = true }
    }
    private val eventSeqCounter = AtomicLong(0L)
    private val deduplicator = ScreenCaptureDeduplicator()
    private val lifecycleLock = Any()
    @Volatile
    private var serviceBound: Boolean = false
    @Volatile
    private var bindGeneration: Long = 0L
    private var ingestJob: CompletableJob = SupervisorJob()

    private val windowLock = Any()
    private val windowClassById = LinkedHashMap<Int, String>()
    // Tracks (pkg, className, sessionId) per explicit windowId (!= -1) so mismatch rebind strictly requires
    // trustworthy page evidence observed in the SAME package and SAME session (never borrowing -1 fallback).
    private val windowClassEvidenceById = LinkedHashMap<Int, Triple<String, String, Long>>()
    private val lastUnknownWindowClassByPackage = LinkedHashMap<String, String>()
    private var activeWindowSignature: Pair<Int, String>? = null
    private var windowSessionCounter: Long = 0L

    private val scheduleLock = Any()
    private var scanWorkerBusy: Boolean = false
    private var pendingRescanRunnable: Runnable? = null
    private var pendingRescanToken: TrailingScanToken? = null
    private var pendingRebindRunnable: Runnable? = null
    private var pendingRebindSlot: MismatchRebindSlot? = null
    private var deferredReadyRebindSlot: MismatchRebindSlot? = null
    private var deferredReadyExpiresMonoMs: Long = 0L
    private var latestAcceptedEventSeq: Long = 0L

    private val diagLock = Any()
    private var lastGlobalDiagAtMs: Long = Long.MIN_VALUE
    private val lastDiagByKeyAtMs = LinkedHashMap<String, Long>()

    @Volatile
    private var lastScanMonotonicMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        markBoundLifecycle()
        app.isAccessibilityConnected = true
        app.personalDiag.onServiceLifecycle("ACCESSIBILITY", "CONNECTED")
        app.engine.store.addLog(
            "ACCESSIBILITY",
            "只读屏幕增强已开启（仅监听微信/支付宝支付、收款与账单详情页，无模拟点击权限）"
        )
        app.notifyServiceStateChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        handleUnbindLifecycle()
        appOrNull?.let {
            it.isAccessibilityConnected = false
            it.personalDiag.onServiceLifecycle("ACCESSIBILITY", "UNBIND")
            it.engine.store.addLog("ACCESSIBILITY", "只读屏幕增强服务已关闭或断开")
            it.notifyServiceStateChanged()
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handleUnbindLifecycle()
        runCatching { scanExecutor.shutdownNow() }
        appOrNull?.let {
            it.isAccessibilityConnected = false
            it.notifyServiceStateChanged()
        }
        super.onDestroy()
    }

    internal fun markBoundLifecycle(): Long {
        return synchronized(lifecycleLock) {
            ingestJob.cancel()
            ingestJob = SupervisorJob()
            bindGeneration++
            serviceBound = true
            bindGeneration
        }
    }

    internal fun handleUnbindLifecycle() {
        cancelTrailingScan()
        cancelPendingWeChatRebind()
        synchronized(lifecycleLock) {
            serviceBound = false
            bindGeneration++
            ingestJob.cancel()
        }
        synchronized(windowLock) {
            windowClassById.clear()
            windowClassEvidenceById.clear()
            lastUnknownWindowClassByPackage.clear()
            activeWindowSignature = null
            windowSessionCounter++
        }
    }

    override fun onInterrupt() {
        // Read-only observer; record interrupt distinctly (never conflate with unbind/disconnect).
        appOrNull?.personalDiag?.onServiceLifecycle("ACCESSIBILITY", "INTERRUPT")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val eventType = event.eventType

        if (pkg !in ScreenBillParser.ALLOWED_PACKAGES) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                cancelTrailingScan()
                cancelPendingWeChatRebind()
                synchronized(windowLock) {
                    windowClassEvidenceById.clear()
                    lastUnknownWindowClassByPackage.clear()
                    activeWindowSignature = null
                    windowSessionCounter++
                }
            }
            return
        }

        val eventWinId = event.windowId
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString()
            if (!cls.isNullOrBlank() && !isTransientWidgetClass(cls)) {
                val prevSession = currentSessionId()
                val newSession = recordWindowState(pkg, eventWinId, cls)
                if (newSession != prevSession || ScreenBillParser.isBlockedWindowClass(cls)) {
                    cancelPendingWeChatRebind()
                }
            }
        } else if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return
        }

        appOrNull?.let { it.screenEventsCount++ }

        val seq = eventSeqCounter.incrementAndGet()
        synchronized(scheduleLock) {
            if (seq > latestAcceptedEventSeq) {
                latestAcceptedEventSeq = seq
            }
        }
        val sessionAtEvent = currentSessionId()
        val bindGenAtEvent = currentBindGeneration()
        val token = TrailingScanToken(
            pkg = pkg,
            expectedWindowId = eventWinId,
            expectedSessionId = sessionAtEvent,
            eventSeq = seq,
            expectedBindGen = bindGenAtEvent,
            sourceEventKind = if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                "WINDOW_STATE"
            } else {
                "WINDOW_CONTENT"
            }
        )
        val monoNow = SystemClock.elapsedRealtime()
        val elapsedSinceScan = monoNow - lastScanMonotonicMs

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && elapsedSinceScan < CONTENT_SCAN_THROTTLE_MS) {
            scheduleTrailingScanOnMain(
                delayMs = (CONTENT_SCAN_THROTTLE_MS - elapsedSinceScan).coerceAtLeast(80L),
                token = token
            )
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && elapsedSinceScan < STATE_SCAN_MIN_INTERVAL_MS) {
            scheduleTrailingScanOnMain(delayMs = STATE_SCAN_MIN_INTERVAL_MS, token = token)
            return
        }

        cancelTrailingScan()
        dispatchBackgroundScan(
            token = token,
            isTrailing = false,
            scheduleSettleOnMiss = (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && eventWinId != -1)
        )
    }

    private fun currentSessionId(): Long = synchronized(windowLock) { windowSessionCounter }

    private fun currentBindGeneration(): Long = synchronized(lifecycleLock) { bindGeneration }

    private fun isBindGenerationActive(expectedBindGen: Long): Boolean {
        if (expectedBindGen == 0L) return true
        return synchronized(lifecycleLock) { serviceBound && bindGeneration == expectedBindGen }
    }

    private fun tryAcceptTrailingTokenLocked(token: TrailingScanToken): Boolean {
        if (token.expectedWindowId == -1) return false
        if (!isBindGenerationActive(token.expectedBindGen)) return false
        if (currentSessionId() != token.expectedSessionId) return false
        if (token.eventSeq < latestAcceptedEventSeq) return false
        val existing = pendingRescanToken
        if (existing != null &&
            (existing.expectedSessionId > token.expectedSessionId ||
                existing.eventSeq > token.eventSeq)
        ) {
            return false
        }
        if (token.eventSeq > latestAcceptedEventSeq) {
            latestAcceptedEventSeq = token.eventSeq
        }
        return true
    }

    /**
     * Atomically validates that a trailing scan token has a valid windowId, still matches the active session
     * & bind generation, and is NOT older than either the latest event or any already-pending rescan token.
     */
    internal fun tryAcceptTrailingToken(token: TrailingScanToken): Boolean {
        return synchronized(scheduleLock) {
            if (!tryAcceptTrailingTokenLocked(token)) return@synchronized false
            pendingRescanToken = token
            true
        }
    }

    internal fun currentPendingTrailingTokenForTest(): TrailingScanToken? {
        return synchronized(scheduleLock) { pendingRescanToken }
    }

    private fun scheduleTrailingScanOnMain(delayMs: Long, token: TrailingScanToken) {
        // Delayed trailing rescans strictly require a known triggering windowId
        if (token.expectedWindowId == -1) return
        val scheduleAction = Runnable {
            synchronized(scheduleLock) {
                if (!tryAcceptTrailingTokenLocked(token)) return@Runnable
                pendingRescanRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingRescanToken = token
                val runnable = Runnable {
                    val shouldRun = synchronized(scheduleLock) {
                        if (pendingRescanToken == token) {
                            pendingRescanRunnable = null
                            pendingRescanToken = null
                            true
                        } else {
                            false
                        }
                    }
                    if (!shouldRun) return@Runnable
                    if (!isBindGenerationActive(token.expectedBindGen)) return@Runnable
                    if (currentSessionId() != token.expectedSessionId) return@Runnable
                    dispatchBackgroundScan(
                        token = token,
                        isTrailing = true,
                        scheduleSettleOnMiss = false
                    )
                }
                pendingRescanRunnable = runnable
                mainHandler.postDelayed(runnable, delayMs)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scheduleAction.run()
        } else {
            mainHandler.post(scheduleAction)
        }
    }

    private fun cancelTrailingScan() {
        synchronized(scheduleLock) {
            pendingRescanRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingRescanRunnable = null
            pendingRescanToken = null
        }
    }

    internal fun cancelPendingWeChatRebind() {
        synchronized(scheduleLock) {
            pendingRebindRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingRebindRunnable = null
            pendingRebindSlot = null
            deferredReadyRebindSlot = null
            deferredReadyExpiresMonoMs = 0L
        }
    }

    internal fun currentPendingRebindSlotForTest(): MismatchRebindSlot? {
        return synchronized(scheduleLock) { pendingRebindSlot }
    }

    internal fun currentDeferredRebindSlotForTest(): MismatchRebindSlot? {
        return synchronized(scheduleLock) { deferredReadyRebindSlot }
    }

    /**
     * Checks whether [targetWindowId] has trustworthy page-class evidence recorded in the SAME package
     * and SAME session (never borrowing -1 unknown-windowId fallback or generic OtherUI/BlockedUI classes).
     * Returns pair of (trustedClassOrNull, rejectStageIfUntrusted).
     */
    private fun resolveTrustedRebindEvidenceLocked(
        pkg: String,
        targetWindowId: Int,
        expectedSessionId: Long
    ): Triple<String?, String, String> {
        if (targetWindowId == -1) return Triple(null, "rebind_rejected", "NO_CLASS_EVIDENCE")
        val evidence = synchronized(windowLock) { windowClassEvidenceById[targetWindowId] }
            ?: return Triple(null, "rebind_rejected", "NO_CLASS_EVIDENCE")
        val (evPkg, evCls, evSession) = evidence
        if (evPkg != pkg || evSession != expectedSessionId) {
            return Triple(null, "rebind_rejected", "STALE_SESSION")
        }
        if (ScreenBillParser.isBlockedWindowClass(evCls)) {
            return Triple(null, "blocked_window_class", "BLOCKED_UI")
        }
        if (!isTrustedWeChatRebindWindowClass(evCls)) {
            return Triple(null, "rebind_rejected", "UNTRUSTED_CLASS")
        }
        return Triple(evCls, "ok", "NONE")
    }

    private val rebindRejectDiagLock = Any()
    private val lastRebindRejectDiagMsByKey = LinkedHashMap<String, Long>()

    /**
     * Zero-node-traversal, closed-set diagnostic classifier for WeChat rebind rejections.
     * Never reads accessibility nodes, raw window IDs, class names, or window titles.
     * - Never uses [activeWindowSignature] to infer whether an active root exists.
     * - Checks active bind generation and current session BEFORE inspecting cached evidence so
     *   stale tokens never report TRUSTED.
     */
    internal fun inspectRebindDiagContext(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int
    ): RebindDiagContext {
        val eventKind = normalizeEventKind(staleToken.sourceEventKind)
        val winIdState = classifyWinIdState(staleToken, observedActiveWindowId)
        val evidenceState = synchronized(scheduleLock) {
            if (!isBindGenerationActive(staleToken.expectedBindGen) ||
                currentSessionId() != staleToken.expectedSessionId
            ) {
                return@synchronized "STALE_SESSION"
            }
            if (observedActiveWindowId == -1) {
                return@synchronized "NONE"
            }
            val (_, _, rejectReason) = resolveTrustedRebindEvidenceLocked(
                pkg = staleToken.pkg,
                targetWindowId = observedActiveWindowId,
                expectedSessionId = staleToken.expectedSessionId
            )
            evidenceStateFromReason(rejectReason)
        }
        return RebindDiagContext(
            eventKind = eventKind,
            winIdState = winIdState,
            evidenceState = evidenceState
        )
    }

    private fun normalizeEventKind(raw: String): String = when (raw) {
        "WINDOW_STATE", "WINDOW_CONTENT", "REBIND" -> raw
        else -> "UNKNOWN"
    }

    private fun classifyWinIdState(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int
    ): String = when {
        !staleToken.allowMismatchRebind -> "REBIND_DISALLOWED"
        observedActiveWindowId == -1 || staleToken.expectedWindowId == -1 -> "UNKNOWN_ID"
        observedActiveWindowId == staleToken.expectedWindowId -> "SAME_ID"
        else -> "MISMATCH"
    }

    private fun evidenceStateFromReason(reasonCode: String): String = when (reasonCode) {
        "STALE_SESSION" -> "STALE_SESSION"
        "BLOCKED_UI" -> "BLOCKED_UI"
        "UNTRUSTED_CLASS" -> "OTHER_UI"
        "NO_CLASS_EVIDENCE" -> "NONE"
        "NONE" -> "TRUSTED"
        else -> "NONE"
    }

    private fun recordRebindDiagnosticRateLimited(
        stage: String,
        reasonCode: String,
        nowMonoMs: Long,
        pkgBucket: String = "WECHAT",
        diagContext: RebindDiagContext? = null
    ) {
        val key = if (diagContext != null) {
            "$pkgBucket:$stage:$reasonCode:${diagContext.eventKind}:${diagContext.winIdState}:${diagContext.evidenceState}"
        } else {
            "$pkgBucket:$stage:$reasonCode"
        }
        val shouldRecord = synchronized(rebindRejectDiagLock) {
            val prev = lastRebindRejectDiagMsByKey[key]
            if (prev != null && nowMonoMs - prev < PER_KEY_DIAG_LOG_INTERVAL_MS) {
                false
            } else {
                lastRebindRejectDiagMsByKey[key] = nowMonoMs
                if (lastRebindRejectDiagMsByKey.size > 16) {
                    lastRebindRejectDiagMsByKey.remove(lastRebindRejectDiagMsByKey.keys.first())
                }
                true
            }
        }
        if (!shouldRecord) return
        val fields = LinkedHashMap<String, Any?>().apply {
            put("pkgBucket", pkgBucket)
            put("stage", stage)
            put("windowBucket", if (reasonCode == "BLOCKED_UI" || stage == "blocked_window_class") "BlockedUI" else "None")
            if (reasonCode != "NONE") {
                put("errorCode", reasonCode)
            }
            if (diagContext != null) {
                put("eventKind", diagContext.eventKind)
                put("winIdState", diagContext.winIdState)
                put("evidenceState", diagContext.evidenceState)
            }
        }
        appOrNull?.diagnosticLogs?.record(
            category = "A11Y",
            action = "SCAN",
            fields = fields
        )
    }

    /**
     * Single-slot, fixed-deadline WeChat mismatch recovery coordinator.
     * - Strictly limited to WeChat and tokens with allowMismatchRebind=true (never rebinds a rebind).
     * - Requires same-package, same-session trustworthy page class evidence for observedActiveWindowId.
     * - Repeated mismatch signals for the same active target coalesce without postponing deadlineMonoMs.
     * - Lock ordering strictly preserves scheduleLock -> lifecycleLock / windowLock.
     */
    internal fun tryScheduleWeChatMismatchRebind(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int,
        nowMonoMs: Long
    ): Pair<MismatchRebindSlot?, String> {
        val (slot, stage, _) = tryScheduleWeChatMismatchRebindWithReason(staleToken, observedActiveWindowId, nowMonoMs)
        return slot to stage
    }

    internal fun tryScheduleWeChatMismatchRebindWithReason(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int,
        nowMonoMs: Long
    ): Triple<MismatchRebindSlot?, String, String> {
        val decision = tryScheduleWeChatMismatchRebindDetailed(staleToken, observedActiveWindowId, nowMonoMs)
        return Triple(decision.slot, decision.stage, decision.reasonCode)
    }

    internal fun tryScheduleWeChatMismatchRebindDetailed(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int,
        nowMonoMs: Long
    ): RebindScheduleDecision {
        val eventKind = normalizeEventKind(staleToken.sourceEventKind)
        val winIdState = classifyWinIdState(staleToken, observedActiveWindowId)
        if (!staleToken.allowMismatchRebind ||
            staleToken.pkg != ScreenBillParser.PKG_WECHAT ||
            observedActiveWindowId == -1 ||
            observedActiveWindowId == staleToken.expectedWindowId
        ) {
            return RebindScheduleDecision(
                slot = null,
                stage = "rebind_rejected",
                reasonCode = "NO_CLASS_EVIDENCE",
                diagContext = RebindDiagContext(eventKind, winIdState, "NONE")
            )
        }
        return synchronized(scheduleLock) {
            if (!isBindGenerationActive(staleToken.expectedBindGen) ||
                currentSessionId() != staleToken.expectedSessionId
            ) {
                return@synchronized RebindScheduleDecision(
                    slot = null,
                    stage = "rebind_rejected",
                    reasonCode = "STALE_SESSION",
                    diagContext = RebindDiagContext(eventKind, winIdState, "STALE_SESSION")
                )
            }
            val (trustedCls, rejectStage, rejectReason) = resolveTrustedRebindEvidenceLocked(
                pkg = staleToken.pkg,
                targetWindowId = observedActiveWindowId,
                expectedSessionId = staleToken.expectedSessionId
            )
            if (trustedCls == null) {
                if (rejectStage == "blocked_window_class") {
                    pendingRebindRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingRebindRunnable = null
                    pendingRebindSlot = null
                    deferredReadyRebindSlot = null
                    deferredReadyExpiresMonoMs = 0L
                }
                return@synchronized RebindScheduleDecision(
                    slot = null,
                    stage = rejectStage,
                    reasonCode = rejectReason,
                    diagContext = RebindDiagContext(eventKind, winIdState, evidenceStateFromReason(rejectReason))
                )
            }
            val existing = pendingRebindSlot
            if (existing != null &&
                existing.pkg == staleToken.pkg &&
                existing.targetWindowId == observedActiveWindowId &&
                existing.expectedSessionId == staleToken.expectedSessionId &&
                existing.expectedBindGen == staleToken.expectedBindGen
            ) {
                // Coalesce without postponing the original fixed deadline
                return@synchronized RebindScheduleDecision(
                    slot = null,
                    stage = "rebind_pending",
                    reasonCode = "NONE",
                    diagContext = RebindDiagContext(eventKind, winIdState, "TRUSTED")
                )
            }
            val superseded = existing != null
            pendingRebindRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingRebindRunnable = null
            val newSlot = MismatchRebindSlot(
                pkg = staleToken.pkg,
                targetWindowId = observedActiveWindowId,
                expectedSessionId = staleToken.expectedSessionId,
                expectedBindGen = staleToken.expectedBindGen,
                deadlineMonoMs = nowMonoMs + MISMATCH_REBIND_DELAY_MS
            )
            pendingRebindSlot = newSlot
            RebindScheduleDecision(
                slot = newSlot,
                stage = if (superseded) "rebind_superseded" else "rebind_pending",
                reasonCode = "NONE",
                diagContext = RebindDiagContext(eventKind, winIdState, "TRUSTED")
            )
        }
    }

    internal fun tryAcquireRegularScanWorkerForTest(): Boolean {
        return synchronized(scheduleLock) {
            if (scanWorkerBusy) {
                false
            } else {
                scanWorkerBusy = true
                true
            }
        }
    }

    internal fun isScanWorkerBusyForTest(): Boolean {
        return synchronized(scheduleLock) { scanWorkerBusy }
    }

    /**
     * Atomically acquires the single scan worker OR registers [slot] as a bounded deferred candidate
     * under the SAME [scheduleLock] critical section (eliminating any lost-handoff race between
     * busy-check and worker release).
     * - Lock ordering strictly preserves scheduleLock -> lifecycleLock / windowLock.
     */
    internal fun tryAcquireWorkerOrDeferRebindSlot(
        slot: MismatchRebindSlot,
        nowMonoMs: Long
    ): Boolean {
        return synchronized(scheduleLock) {
            if (!isBindGenerationActive(slot.expectedBindGen) || currentSessionId() != slot.expectedSessionId) {
                return@synchronized false
            }
            val (trustedCls, _, _) = resolveTrustedRebindEvidenceLocked(
                pkg = slot.pkg,
                targetWindowId = slot.targetWindowId,
                expectedSessionId = slot.expectedSessionId
            )
            if (trustedCls == null) return@synchronized false

            if (!scanWorkerBusy) {
                scanWorkerBusy = true
                if (deferredReadyRebindSlot == slot) {
                    deferredReadyRebindSlot = null
                    deferredReadyExpiresMonoMs = 0L
                }
                true
            } else {
                deferredReadyRebindSlot = slot
                deferredReadyExpiresMonoMs = nowMonoMs + REBIND_BUSY_GRACE_MS
                false
            }
        }
    }

    /**
     * Unified worker-exit handoff under the SAME [scheduleLock] critical section.
     * - If a still-valid, non-expired deferred rebind slot is waiting, pops it and keeps
     *   [scanWorkerBusy]=true (transferring ownership seamlessly with zero gap).
     * - Otherwise clears [scanWorkerBusy]=false and returns null.
     */
    internal fun releaseWorkerAndPopDeferredRebind(nowMonoMs: Long): MismatchRebindSlot? {
        return synchronized(scheduleLock) {
            val candidate = deferredReadyRebindSlot
            val expiresAt = deferredReadyExpiresMonoMs
            deferredReadyRebindSlot = null
            deferredReadyExpiresMonoMs = 0L
            if (candidate != null &&
                nowMonoMs <= expiresAt &&
                isBindGenerationActive(candidate.expectedBindGen) &&
                currentSessionId() == candidate.expectedSessionId
            ) {
                val (trustedCls, _, _) = resolveTrustedRebindEvidenceLocked(
                    pkg = candidate.pkg,
                    targetWindowId = candidate.targetWindowId,
                    expectedSessionId = candidate.expectedSessionId
                )
                if (trustedCls != null) {
                    // Ownership transfers directly to the relayed rebind worker (scanWorkerBusy stays true)
                    return@synchronized candidate
                }
            }
            scanWorkerBusy = false
            null
        }
    }

    private fun scheduleWeChatMismatchRebindOnMain(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int
    ) {
        val nowMono = SystemClock.elapsedRealtime()
        val decision = tryScheduleWeChatMismatchRebindDetailed(staleToken, observedActiveWindowId, nowMono)
        val slot = decision.slot
        val stage = decision.stage
        val reasonCode = decision.reasonCode
        if (slot == null) {
            if (stage == "rebind_pending") {
                recordRebindDiagnosticRateLimited(stage, "NONE", nowMono)
            } else if (stage == "rebind_rejected" || stage == "blocked_window_class") {
                recordRebindDiagnosticRateLimited(stage, reasonCode, nowMono, diagContext = decision.diagContext)
            }
            return
        }
        val delayMs = (slot.deadlineMonoMs - SystemClock.elapsedRealtime()).coerceAtLeast(20L)
        val postAction = Runnable {
            synchronized(scheduleLock) {
                if (pendingRebindSlot != slot) return@Runnable
                val runnable = Runnable {
                    val shouldExecute = synchronized(scheduleLock) {
                        if (pendingRebindSlot == slot) {
                            pendingRebindRunnable = null
                            pendingRebindSlot = null
                            true
                        } else {
                            false
                        }
                    }
                    if (!shouldExecute) return@Runnable
                    dispatchWeChatRebindWorker(slot)
                }
                pendingRebindRunnable = runnable
                mainHandler.postDelayed(runnable, delayMs)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            postAction.run()
        } else {
            mainHandler.post(postAction)
        }
    }

    private fun dispatchWeChatRebindWorker(slot: MismatchRebindSlot) {
        val nowMono = SystemClock.elapsedRealtime()
        if (!tryAcquireWorkerOrDeferRebindSlot(slot, nowMono)) {
            return
        }
        submitAcquiredWeChatRebindWorker(slot, nowMono)
    }

    private fun submitAcquiredWeChatRebindWorker(slot: MismatchRebindSlot, startMonoMs: Long) {
        lastScanMonotonicMs = startMonoMs
        val submitted = runCatching {
            scanExecutor.execute {
                var relayedSlot: MismatchRebindSlot? = null
                try {
                    val nowWallMs = System.currentTimeMillis()
                    val execMonoMs = SystemClock.elapsedRealtime()
                    val rawRoot = resolveActiveTargetRoot(
                        eventPackage = slot.pkg,
                        expectedWindowId = slot.targetWindowId,
                        isTrailing = true,
                        allowMismatchRebind = false
                    )
                    val wrapped = rawRoot?.let { AndroidAccessibleNode(it) }
                    val outcome = try {
                        executeWeChatRebind(
                            slot = slot,
                            activeRoot = wrapped,
                            nowMs = nowWallMs
                        )
                    } finally {
                        wrapped?.recycleSafely()
                    }
                    if (outcome.stage != "left_target_app" && outcome.stage != "stale_session") {
                        recordLiveDiagnostics(slot.pkg, outcome, execMonoMs)
                    }
                } finally {
                    relayedSlot = releaseWorkerAndPopDeferredRebind(SystemClock.elapsedRealtime())
                }
                relayedSlot?.let { next ->
                    submitAcquiredWeChatRebindWorker(next, SystemClock.elapsedRealtime())
                }
            }
            true
        }.getOrDefault(false)
        if (!submitted) {
            synchronized(scheduleLock) {
                scanWorkerBusy = false
            }
        }
    }

    /**
     * Pure testable executor for a fired WeChat mismatch recovery slot.
     * - Re-verifies bind generation, session, same-package/same-session trustworthy class evidence BEFORE reading any node text,
     *   active target pkg/windowId, and non-BlockedUI class for targetWindowId (never borrows -1 fallback).
     * - Runs strictly with allowMismatchRebind=false so a rebind can NEVER trigger another rebind.
     */
    internal fun executeWeChatRebind(
        slot: MismatchRebindSlot,
        activeRoot: AccessibleNode?,
        nowMs: Long,
        onCaptureAccepted: ((com.walletwatcher.app.core.ScreenBillCapture, Long) -> Unit)? = null
    ): ScreenProcessOutcome {
        val (trustedClass, rejectStage, _) = synchronized(scheduleLock) {
            if (!isBindGenerationActive(slot.expectedBindGen) || currentSessionId() != slot.expectedSessionId) {
                return@synchronized Triple(null, "stale_session", "STALE_SESSION")
            }
            resolveTrustedRebindEvidenceLocked(
                pkg = slot.pkg,
                targetWindowId = slot.targetWindowId,
                expectedSessionId = slot.expectedSessionId
            )
        }
        if (trustedClass == null) {
            val bucket = if (rejectStage == "blocked_window_class") "BlockedUI" else "None"
            return ScreenProcessOutcome(false, rejectStage, bucket, 0, 0, 0L)
        }
        if (activeRoot == null) {
            return ScreenProcessOutcome(false, "rebind_active_changed", "None", 0, 0, 0L)
        }
        if (activeRoot.packageName != slot.pkg) {
            return ScreenProcessOutcome(false, "left_target_app", "None", 0, 0, 0L)
        }
        if (activeRoot.windowId == -1 || activeRoot.windowId != slot.targetWindowId) {
            return ScreenProcessOutcome(false, "rebind_active_changed", "None", 0, 0, 0L)
        }
        val seq = synchronized(scheduleLock) { latestAcceptedEventSeq }
        val rebindToken = TrailingScanToken(
            pkg = slot.pkg,
            expectedWindowId = slot.targetWindowId,
            expectedSessionId = slot.expectedSessionId,
            eventSeq = seq,
            expectedBindGen = slot.expectedBindGen,
            allowMismatchRebind = false,
            sourceEventKind = "REBIND"
        )
        return evaluateBoundRoot(
            token = rebindToken,
            rootNode = activeRoot,
            isTrailing = true,
            nowMs = nowMs,
            onCaptureAccepted = onCaptureAccepted
        )
    }

    private fun dispatchBackgroundScan(
        token: TrailingScanToken,
        isTrailing: Boolean,
        scheduleSettleOnMiss: Boolean
    ) {
        val acquired = synchronized(scheduleLock) {
            if (scanWorkerBusy) {
                false
            } else {
                scanWorkerBusy = true
                true
            }
        }
        if (!acquired) {
            // Another scan is currently running on the single worker thread: coalesce into one trailing scan
            scheduleTrailingScanOnMain(delayMs = CONTENT_SCAN_THROTTLE_MS, token = token)
            return
        }
        lastScanMonotonicMs = SystemClock.elapsedRealtime()
        val submitted = runCatching {
            scanExecutor.execute {
                var shouldScheduleSettle = false
                var rebindObservedWindowId = -1
                var relayedSlot: MismatchRebindSlot? = null
                try {
                    val outcome = scanLiveWindowWorker(token = token, isTrailing = isTrailing)
                    if (token.allowMismatchRebind &&
                        token.pkg == ScreenBillParser.PKG_WECHAT &&
                        outcome.stage == "window_id_mismatch" &&
                        outcome.observedActiveWindowId != -1
                    ) {
                        rebindObservedWindowId = outcome.observedActiveWindowId
                    }
                    shouldScheduleSettle = scheduleSettleOnMiss &&
                        token.expectedWindowId != -1 &&
                        !outcome.accepted &&
                        outcome.stage != "window_id_mismatch" &&
                        outcome.stage != "blocked_window_class" &&
                        outcome.stage != "password_field" &&
                        outcome.stage != "stale_session" &&
                        isBindGenerationActive(token.expectedBindGen) &&
                        currentSessionId() == token.expectedSessionId
                } finally {
                    relayedSlot = releaseWorkerAndPopDeferredRebind(SystemClock.elapsedRealtime())
                }
                if (relayedSlot != null) {
                    submitAcquiredWeChatRebindWorker(relayedSlot!!, SystemClock.elapsedRealtime())
                } else if (rebindObservedWindowId != -1) {
                    // Isolated single-slot, fixed-deadline WeChat recovery; never competes with pendingRescanToken
                    scheduleWeChatMismatchRebindOnMain(
                        staleToken = token,
                        observedActiveWindowId = rebindObservedWindowId
                    )
                } else if (shouldScheduleSettle) {
                    // Routed back to main thread and ordered atomically under scheduleLock so an older scan
                    // can NEVER cancel or replace a newer window/event's scheduled rescan.
                    scheduleTrailingScanOnMain(delayMs = SETTLE_RESCAN_DELAY_MS, token = token)
                }
            }
            true
        }.getOrDefault(false)
        if (!submitted) {
            synchronized(scheduleLock) {
                scanWorkerBusy = false
            }
        }
    }

    private fun scanLiveWindowWorker(
        token: TrailingScanToken,
        isTrailing: Boolean
    ): ScreenProcessOutcome {
        val nowWallMs = System.currentTimeMillis()
        val nowMonoMs = SystemClock.elapsedRealtime()

        if (!isBindGenerationActive(token.expectedBindGen) || currentSessionId() != token.expectedSessionId) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "stale_session",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }

        if (isTrailing && token.expectedWindowId == -1) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "trailing_unknown_window_id",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }

        val root = resolveActiveTargetRoot(
            eventPackage = token.pkg,
            expectedWindowId = token.expectedWindowId,
            isTrailing = isTrailing,
            allowMismatchRebind = token.allowMismatchRebind
        )
        if (root == null) {
            val outcome = ScreenProcessOutcome(
                accepted = false,
                stage = if (isTrailing) "trailing_inactive_or_null" else "null_root",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
            if (!isTrailing) {
                recordLiveDiagnostics(token.pkg, outcome, nowMonoMs)
            }
            return outcome
        }

        val wrappedRoot = AndroidAccessibleNode(root)
        return try {
            val outcome = evaluateBoundRoot(
                token = token,
                rootNode = wrappedRoot,
                isTrailing = isTrailing,
                nowMs = nowWallMs
            )
            if (outcome.stage != "left_target_app" &&
                outcome.stage != "stale_session" &&
                outcome.stage != "trailing_unknown_window_id"
            ) {
                recordLiveDiagnostics(token.pkg, outcome, nowMonoMs)
            }
            outcome
        } finally {
            wrappedRoot.recycleSafely()
        }
    }

    /**
     * Resolves ONLY an active window root matching the triggering package & windowId.
     * - Trailing rescans strictly require a valid expectedWindowId (!= -1) and an active matching root
     *   (never fall back to inactive background windows or unknown windowIds).
     * - On API 26-32, every AccessibilityWindowInfo returned by `windows` is recycled in a `finally` block.
     */
    private fun resolveActiveTargetRoot(
        eventPackage: String,
        expectedWindowId: Int,
        isTrailing: Boolean,
        allowMismatchRebind: Boolean = false
    ): AccessibilityNodeInfo? {
        if (isTrailing && expectedWindowId == -1) return null
        val active = runCatching { rootInActiveWindow }.getOrNull()
        if (active != null) {
            val activePkg = active.packageName?.toString()
            if (isTrailing && activePkg != eventPackage) {
                recycleNodeSafely(active)
                return null
            }
            if ((!isTrailing && expectedWindowId == -1) || active.windowId == expectedWindowId) {
                return active
            }
            // Active root has a different windowId than the event: only accept an explicitly active matching window
            val matchedActive = findActiveWindowRootById(eventPackage, expectedWindowId)
            if (matchedActive != null) {
                recycleNodeSafely(active)
                return matchedActive
            }
            if (isTrailing) {
                if (allowMismatchRebind &&
                    eventPackage == ScreenBillParser.PKG_WECHAT &&
                    activePkg == eventPackage &&
                    active.windowId != -1
                ) {
                    // Hand off active root so evaluateBoundRoot emits window_id_mismatch with observedActiveWindowId
                    // for one-shot WeChat recovery (rebind scans run with allowMismatchRebind=false and fail closed).
                    return active
                }
                recycleNodeSafely(active)
                return null
            }
            return active
        }

        // When rootInActiveWindow is null: trailing rescans fail closed; immediate scans only accept an explicitly active window with matching ID
        if (isTrailing || expectedWindowId == -1) return null
        return findActiveWindowRootById(eventPackage, expectedWindowId)
    }

    private fun findActiveWindowRootById(
        eventPackage: String,
        expectedWindowId: Int
    ): AccessibilityNodeInfo? {
        if (expectedWindowId == -1) return null
        val winList = runCatching { windows }.getOrNull() ?: return null
        var matched: AccessibilityNodeInfo? = null
        try {
            // Check window metadata BEFORE touching w.root: reject multi-window active-app ambiguity
            var activeAppCount = 0
            var candidateWindow: AccessibilityWindowInfo? = null
            for (w in winList) {
                if (!w.isActive) continue
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                activeAppCount++
                if (w.id == expectedWindowId && candidateWindow == null) {
                    candidateWindow = w
                }
            }
            if (activeAppCount == 1 && candidateWindow != null) {
                val r = runCatching { candidateWindow.root }.getOrNull()
                if (r != null) {
                    val rPkg = r.packageName?.toString()
                    if (rPkg == eventPackage && r.windowId == expectedWindowId) {
                        matched = r
                    } else {
                        recycleNodeSafely(r)
                    }
                }
            }
        } finally {
            for (w in winList) {
                recycleWindowSafely(w)
            }
        }
        return matched
    }

    @Suppress("DEPRECATION")
    private fun recycleNodeSafely(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    private fun recycleWindowSafely(win: AccessibilityWindowInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { win.recycle() }
        }
    }

    /**
     * Pure testable trailing/bound-root verifier:
     * - Rejects immediately if session changed or active root is null / switched to another app / different windowId.
     * - Delegates to processRootNodeDetailed which re-verifies session before ingest.
     */
    internal fun evaluateBoundRoot(
        token: TrailingScanToken,
        rootNode: AccessibleNode?,
        isTrailing: Boolean,
        nowMs: Long,
        onCaptureAccepted: ((com.walletwatcher.app.core.ScreenBillCapture, Long) -> Unit)? = null
    ): ScreenProcessOutcome {
        if (!isBindGenerationActive(token.expectedBindGen) || currentSessionId() != token.expectedSessionId) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "stale_session",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }
        if (isTrailing && token.expectedWindowId == -1) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "trailing_unknown_window_id",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }
        if (rootNode == null) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = if (isTrailing) "trailing_inactive_or_null" else "null_root",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }
        if (isTrailing && rootNode.packageName != token.pkg) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "left_target_app",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }
        if (token.expectedWindowId != -1 && (rootNode.windowId == -1 || rootNode.windowId != token.expectedWindowId)) {
            val samePkgActiveWinId = if (rootNode.packageName == token.pkg && rootNode.windowId != -1) {
                rootNode.windowId
            } else {
                -1
            }
            return ScreenProcessOutcome(
                accepted = false,
                stage = "window_id_mismatch",
                windowClassBucket = "None",
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L,
                observedActiveWindowId = samePkgActiveWinId
            )
        }
        return processRootNodeDetailed(
            eventPackage = token.pkg,
            eventWindowId = token.expectedWindowId,
            rootNode = rootNode,
            nowMs = nowMs,
            expectedSessionId = token.expectedSessionId,
            expectedBindGen = token.expectedBindGen,
            onCaptureAccepted = onCaptureAccepted
        )
    }

    internal fun recordDiagnosticsToTargets(
        pkg: String,
        outcome: ScreenProcessOutcome,
        nowMonoMs: Long,
        updateSummary: (String) -> Unit,
        writeStoreLog: (String) -> Unit
    ): Boolean {
        val appLabel = if (pkg == ScreenBillParser.PKG_WECHAT) "微信" else "支付宝"
        val bucketPart = if (outcome.windowClassBucket != "None") " ${outcome.windowClassBucket}" else ""
        val hint = when (outcome.stage) {
            "accepted" -> "已捕获($appLabel$bucketPart, ${outcome.textCount}文本, ${outcome.elapsedMs}ms)"
            "deduped" -> "已去重($appLabel$bucketPart, ${outcome.textCount}文本)"
            "no_anchor" -> "无支付锚点($appLabel$bucketPart, ${outcome.visitedNodes}节点/${outcome.textCount}文本, ${outcome.elapsedMs}ms)"
            "null_root" -> "null_root($appLabel, 当前页面受限或未就绪)"
            "budget_truncated" -> "遍历超限($appLabel$bucketPart, ${outcome.visitedNodes}节点, ${outcome.elapsedMs}ms)"
            else -> "${outcome.stage}($appLabel$bucketPart, ${outcome.visitedNodes}节点/${outcome.textCount}文本)"
        }
        updateSummary(hint)

        val isRoutineNoise = outcome.accepted ||
            outcome.stage == "password_field" ||
            outcome.stage == "deduped" ||
            outcome.stage == "stale_session" ||
            outcome.stage == "left_target_app" ||
            outcome.stage == "trailing_inactive_or_null" ||
            (outcome.stage == "blocked_window_class" && outcome.windowClassBucket == "BlockedUI")
        if (isRoutineNoise) return false

        val diagKey = "$pkg|${outcome.stage}|${outcome.windowClassBucket}"
        val shouldWrite = synchronized(diagLock) {
            val globalOk = lastGlobalDiagAtMs == Long.MIN_VALUE || (nowMonoMs - lastGlobalDiagAtMs) >= GLOBAL_DIAG_LOG_INTERVAL_MS
            val prevKeyAt = lastDiagByKeyAtMs[diagKey]
            val keyOk = prevKeyAt == null || (nowMonoMs - prevKeyAt) >= PER_KEY_DIAG_LOG_INTERVAL_MS
            if (globalOk && keyOk) {
                lastGlobalDiagAtMs = nowMonoMs
                lastDiagByKeyAtMs[diagKey] = nowMonoMs
                while (lastDiagByKeyAtMs.size > 32) {
                    val oldest = lastDiagByKeyAtMs.keys.firstOrNull() ?: break
                    lastDiagByKeyAtMs.remove(oldest)
                }
                true
            } else {
                false
            }
        }
        if (shouldWrite) {
            writeStoreLog("屏幕诊断：$hint")
        }
        return shouldWrite
    }

    private fun recordLiveDiagnostics(pkg: String, outcome: ScreenProcessOutcome, nowMonoMs: Long) {
        val liveApp = appOrNull ?: return
        val pkgBucket = when (pkg) {
            ScreenBillParser.PKG_WECHAT -> "WECHAT"
            ScreenBillParser.PKG_ALIPAY -> "ALIPAY"
            else -> "OTHER"
        }
        if (outcome.accepted) {
            liveApp.diagnosticLogs.record(
                category = "A11Y",
                action = "INGEST",
                fields = mapOf(
                    "pkgBucket" to pkgBucket,
                    "stage" to outcome.stage,
                    "windowBucket" to outcome.windowClassBucket,
                    "visitedNodes" to outcome.visitedNodes,
                    "textCount" to outcome.textCount,
                    "elapsedMs" to outcome.elapsedMs
                )
            )
        }
        if (outcome.stage == "password_field" || outcome.stage == "blocked_window_class") {
            val reason = if (outcome.stage == "blocked_window_class") "BLOCKED_UI" else "NONE"
            recordRebindDiagnosticRateLimited(
                stage = outcome.stage,
                reasonCode = reason,
                nowMonoMs = nowMonoMs,
                pkgBucket = pkgBucket
            )
        }
        val wrote = recordDiagnosticsToTargets(
            pkg = pkg,
            outcome = outcome,
            nowMonoMs = nowMonoMs,
            updateSummary = { liveApp.lastScreenDiagSummary = it },
            writeStoreLog = { msg ->
                liveApp.appScope.launch {
                    runCatching { liveApp.engine.store.addLog("SCREEN_DIAG", msg) }
                }
            }
        )
        if (wrote) {
            liveApp.diagnosticLogs.record(
                category = "A11Y",
                action = "SCAN",
                fields = mapOf(
                    "pkgBucket" to pkgBucket,
                    "stage" to outcome.stage,
                    "windowBucket" to outcome.windowClassBucket,
                    "visitedNodes" to outcome.visitedNodes,
                    "textCount" to outcome.textCount,
                    "elapsedMs" to outcome.elapsedMs
                )
            )
        }
    }

    internal fun recordWindowState(pkg: String, eventWinId: Int, cls: String): Long {
        return synchronized(windowLock) {
            val sig = eventWinId to cls
            if (activeWindowSignature != sig) {
                activeWindowSignature = sig
                windowSessionCounter++
            }
            if (eventWinId != -1) {
                windowClassById[eventWinId] = cls
                windowClassEvidenceById[eventWinId] = Triple(pkg, cls, windowSessionCounter)
                lastUnknownWindowClassByPackage.remove(pkg)
                while (windowClassById.size > 16) {
                    val oldest = windowClassById.keys.firstOrNull() ?: break
                    windowClassById.remove(oldest)
                }
                while (windowClassEvidenceById.size > 16) {
                    val oldest = windowClassEvidenceById.keys.firstOrNull() ?: break
                    windowClassEvidenceById.remove(oldest)
                }
            } else {
                // Only record package-level fallback when ROM omits windowId (-1) on state events
                lastUnknownWindowClassByPackage[pkg] = cls
            }
            windowSessionCounter
        }
    }

    /**
     * Core service-layer pipeline separated cleanly from Android's final rootInActiveWindow getter
     * so unit/Robolectric tests can directly exercise cross-window switches and async ingestion rollback.
     */
    internal fun processRootNode(
        eventPackage: String,
        eventWindowId: Int,
        rootNode: AccessibleNode,
        nowMs: Long,
        onCaptureAccepted: ((com.walletwatcher.app.core.ScreenBillCapture, Long) -> Unit)? = null
    ): Boolean {
        return processRootNodeDetailed(
            eventPackage = eventPackage,
            eventWindowId = eventWindowId,
            rootNode = rootNode,
            nowMs = nowMs,
            onCaptureAccepted = onCaptureAccepted
        ).accepted
    }

    internal fun processRootNodeDetailed(
        eventPackage: String,
        eventWindowId: Int,
        rootNode: AccessibleNode,
        nowMs: Long,
        expectedSessionId: Long? = null,
        expectedBindGen: Long = 0L,
        onCaptureAccepted: ((com.walletwatcher.app.core.ScreenBillCapture, Long) -> Unit)? = null
    ): ScreenProcessOutcome {
        val (windowClass, sessionId) = synchronized(windowLock) {
            val rootWinId = rootNode.windowId
            val byId = if (rootWinId != -1) windowClassById[rootWinId] else null
            // Valid new windowIds never inherit an earlier valid window's class; fallback applies only
            // when the ROM itself emitted an unknown-windowId (-1) state event for this same package.
            val cls = byId ?: if (rootNode.packageName == eventPackage) {
                lastUnknownWindowClassByPackage[eventPackage]
            } else {
                null
            }
            cls to windowSessionCounter
        }
        val bucket = classifyWindowClassBucket(windowClass)

        if (!isBindGenerationActive(expectedBindGen) || (expectedSessionId != null && sessionId != expectedSessionId)) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "stale_session",
                windowClassBucket = bucket,
                visitedNodes = 0,
                textCount = 0,
                elapsedMs = 0L
            )
        }

        val snapshot = AccessibilitySnapshotCollector.collect(
            eventPackage = eventPackage,
            eventWindowId = eventWindowId,
            root = rootNode,
            windowClassForRoot = windowClass
        )

        // Strict fail-closed: discard on window mismatch, blocked window, password field, or ANY budget truncation
        if (!snapshot.isSafeToParse) {
            val stage = snapshot.rejectedReason ?: if (snapshot.texts.isEmpty()) "empty_texts" else "unsafe_snapshot"
            if (appOrNull?.personalDiag?.isSamplingActive() == true) {
                appOrNull?.personalDiag?.onAccessibilityOutcome(
                    pkg = eventPackage,
                    windowBucket = bucket,
                    stage = stage,
                    hasPasswordField = snapshot.hasPasswordField,
                    isSafeToParse = false,
                    collectedLines = emptyList(),
                    timestampMs = nowMs
                )
            }
            return ScreenProcessOutcome(
                accepted = false,
                stage = stage,
                windowClassBucket = bucket,
                visitedNodes = snapshot.visitedNodes,
                textCount = snapshot.texts.size,
                elapsedMs = snapshot.elapsedMs
            )
        }

        val capture = ScreenBillParser.parse(
            packageName = eventPackage,
            className = windowClass,
            rawTexts = snapshot.texts,
            hasPasswordField = snapshot.hasPasswordField,
            observedAtMs = nowMs
        )

        // Re-verify bind lifecycle & session BEFORE ANY raw diagnostic emission or ingest so unbind/window switch
        // mid-scan NEVER leaks stale-window text into personal diagnostics or commits stale ledger data.
        if (!isBindGenerationActive(expectedBindGen) || currentSessionId() != sessionId) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "stale_session",
                windowClassBucket = bucket,
                visitedNodes = snapshot.visitedNodes,
                textCount = snapshot.texts.size,
                elapsedMs = snapshot.elapsedMs
            )
        }

        if (capture == null) {
            if (appOrNull?.personalDiag?.isSamplingActive() == true) {
                appOrNull?.personalDiag?.onAccessibilityOutcome(
                    pkg = eventPackage,
                    windowBucket = bucket,
                    stage = "no_anchor",
                    hasPasswordField = false,
                    isSafeToParse = true,
                    collectedLines = snapshot.texts,
                    timestampMs = nowMs
                )
            }
            return ScreenProcessOutcome(
                accepted = false,
                stage = "no_anchor",
                windowClassBucket = bucket,
                visitedNodes = snapshot.visitedNodes,
                textCount = snapshot.texts.size,
                elapsedMs = snapshot.elapsedMs
            )
        }
        if (appOrNull?.personalDiag?.isSamplingActive() == true) {
            appOrNull?.personalDiag?.onAccessibilityOutcome(
                pkg = eventPackage,
                windowBucket = bucket,
                stage = "parsed_${capture.pageKind.name}",
                hasPasswordField = false,
                isSafeToParse = true,
                collectedLines = snapshot.texts,
                timestampMs = nowMs
            )
        }

        if (!deduplicator.tryAcquire(sessionId, capture, nowMs)) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "deduped",
                windowClassBucket = bucket,
                visitedNodes = snapshot.visitedNodes,
                textCount = snapshot.texts.size,
                elapsedMs = snapshot.elapsedMs
            )
        }

        if (onCaptureAccepted != null) {
            onCaptureAccepted(capture, sessionId)
            return ScreenProcessOutcome(
                accepted = true,
                stage = "accepted",
                windowClassBucket = bucket,
                visitedNodes = snapshot.visitedNodes,
                textCount = snapshot.texts.size,
                elapsedMs = snapshot.elapsedMs
            )
        }

        val effectiveBindGen = if (expectedBindGen != 0L) expectedBindGen else currentBindGeneration()
        val liveApp = app
        val job = enqueueCaptureIngest(
            capture = capture,
            expectedBindGen = effectiveBindGen,
            expectedSessionId = sessionId,
            dispatcher = Dispatchers.IO,
            ingestAction = { cap -> liveApp.engine.ingestScreenCapture(cap) },
            onError = { err ->
                liveApp.engine.store.addLog(
                    "ACCESSIBILITY",
                    "屏幕增强入账异常（已允许重试）：${err.javaClass.simpleName}"
                )
            },
            onSuccess = {
                liveApp.lastScreenCaptureAtMs = nowMs
            }
        )
        if (job == null) {
            return ScreenProcessOutcome(
                accepted = false,
                stage = "stale_session",
                windowClassBucket = bucket,
                visitedNodes = snapshot.visitedNodes,
                textCount = snapshot.texts.size,
                elapsedMs = snapshot.elapsedMs
            )
        }
        return ScreenProcessOutcome(
            accepted = true,
            stage = "accepted",
            windowClassBucket = bucket,
            visitedNodes = snapshot.visitedNodes,
            textCount = snapshot.texts.size,
            elapsedMs = snapshot.elapsedMs
        )
    }

    /**
     * Service-bound ingestion dispatcher:
     * - Runs under the service's per-bind SupervisorJob (cancelled immediately on onUnbind/onDestroy).
     * - Re-verifies serviceBound + bindGeneration + sessionId at coroutine execution entry before
     *   touching LedgerEngine, rolling back deduplicator if invalidated while queued.
     */
    internal fun enqueueCaptureIngest(
        capture: com.walletwatcher.app.core.ScreenBillCapture,
        expectedBindGen: Long,
        expectedSessionId: Long,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ingestAction: (com.walletwatcher.app.core.ScreenBillCapture) -> Unit,
        onError: ((Throwable) -> Unit)? = null,
        onSuccess: (() -> Unit)? = null
    ): Job? {
        val activeParentJob = synchronized(lifecycleLock) {
            if (!serviceBound || bindGeneration != expectedBindGen || !ingestJob.isActive) {
                null
            } else {
                ingestJob
            }
        }
        if (activeParentJob == null) {
            deduplicator.releaseOnFailure(expectedSessionId, capture)
            return null
        }

        val scope = CoroutineScope(activeParentJob + dispatcher)
        val launched = scope.launch {
            val stillValid = synchronized(lifecycleLock) {
                serviceBound && bindGeneration == expectedBindGen
            } && currentSessionId() == expectedSessionId
            if (!stillValid) {
                deduplicator.releaseOnFailure(expectedSessionId, capture)
                return@launch
            }
            try {
                ingestAction(capture)
                onSuccess?.invoke()
            } catch (ce: CancellationException) {
                deduplicator.releaseOnFailure(expectedSessionId, capture)
                throw ce
            } catch (t: Throwable) {
                deduplicator.releaseOnFailure(expectedSessionId, capture)
                onError?.invoke(t)
            }
        }
        launched.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                deduplicator.releaseOnFailure(expectedSessionId, capture)
            }
        }
        return launched
    }

    internal fun buildMismatchRebindToken(
        staleToken: TrailingScanToken,
        observedActiveWindowId: Int
    ): TrailingScanToken? {
        if (!staleToken.allowMismatchRebind) return null
        if (observedActiveWindowId == -1 || observedActiveWindowId == staleToken.expectedWindowId) return null
        if (!isBindGenerationActive(staleToken.expectedBindGen)) return null
        if (currentSessionId() != staleToken.expectedSessionId) return null
        // Preserve the original causal eventSeq so scheduleTrailingScanOnMain's atomic check under
        // scheduleLock rejects this derived rebind whenever a newer real event has already arrived.
        return TrailingScanToken(
            pkg = staleToken.pkg,
            expectedWindowId = observedActiveWindowId,
            expectedSessionId = staleToken.expectedSessionId,
            eventSeq = staleToken.eventSeq,
            expectedBindGen = staleToken.expectedBindGen,
            allowMismatchRebind = false
        )
    }

    private fun isTransientWidgetClass(cls: String): Boolean {
        return cls.startsWith("android.widget.") ||
            cls.startsWith("android.view.") ||
            cls.endsWith("Toast")
    }

    private class AndroidAccessibleNode(private val delegate: AccessibilityNodeInfo) : AccessibleNode {
        override val packageName: String?
            get() = delegate.packageName?.toString()
        override val windowId: Int
            get() = delegate.windowId
        override val isPassword: Boolean
            get() = delegate.isPassword
        override val text: String?
            get() = delegate.text?.toString()
        override val contentDescription: String?
            get() = delegate.contentDescription?.toString()
        override val childCount: Int
            get() = delegate.childCount

        override fun getChild(index: Int): AccessibleNode? {
            return delegate.getChild(index)?.let { AndroidAccessibleNode(it) }
        }

        @Suppress("DEPRECATION")
        override fun recycleSafely() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                runCatching { delegate.recycle() }
            }
        }
    }

    companion object {
        private const val CONTENT_SCAN_THROTTLE_MS = 250L
        private const val STATE_SCAN_MIN_INTERVAL_MS = 120L
        private const val MISMATCH_REBIND_DELAY_MS = 120L
        internal const val REBIND_BUSY_GRACE_MS = 1_500L
        private const val SETTLE_RESCAN_DELAY_MS = 350L
        internal const val GLOBAL_DIAG_LOG_INTERVAL_MS = 10_000L
        internal const val PER_KEY_DIAG_LOG_INTERVAL_MS = 30_000L

        internal fun isTrustedWeChatRebindWindowClass(className: String?): Boolean {
            if (className.isNullOrBlank()) return false
            if (ScreenBillParser.isBlockedWindowClass(className)) return false
            val bucket = classifyWindowClassBucket(className)
            return bucket != "None" && bucket != "BlockedUI" && bucket != "OtherUI"
        }

        /**
         * Maps an external AccessibilityEvent className into a strictly closed set of constant buckets.
         * Guarantees no arbitrary external string ever enters UI diagnostics or SQLite logs.
         */
        internal fun classifyWindowClassBucket(className: String?): String {
            if (className.isNullOrBlank()) return "None"
            if (ScreenBillParser.isBlockedWindowClass(className)) return "BlockedUI"
            val lower = className.substringAfterLast('.').lowercase(Locale.US)
            return when {
                lower.contains("walletorder") || lower.contains("walletpaid") -> "WalletOrderUI"
                lower.contains("remittance") -> "RemittanceUI"
                lower.contains("luckymoney") -> "LuckyMoneyUI"
                lower.contains("bill") || lower.contains("mall") || lower.contains("transaction") -> "BillDetailUI"
                lower.contains("wallet") || lower.contains("cashier") || lower.contains("msp") -> "WalletPayUI"
                lower.contains("webview") || lower.contains("xweb") -> "WebViewUI"
                lower.contains("appbrand") -> "MiniProgramUI"
                lower.contains("dialog") -> "DialogUI"
                else -> "OtherUI"
            }
        }
    }
}

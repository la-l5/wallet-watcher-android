package com.walletwatcher.app.core

import android.content.Context
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity

/**
 * Narrow compile-time-isolated diagnostic hook.
 * - Both public `debug` (uploaded by GitHub CI) and public `release` bind [NoOpPersonalDiagnosticSink],
 *   performing zero extra tree traversal, zero raw-text assembly, zero file I/O, and zero UI injection.
 * - Only the local-only `personalDebug` build type provides an active implementation under `src/personalDebug/`.
 */
interface PersonalDiagnosticSink {
    val isPersonalBuild: Boolean get() = false

    fun isSamplingActive(): Boolean = false

    fun onAppCreated(context: Context) {}

    fun onServiceLifecycle(service: String, event: String, detail: String = "") {}

    fun onNotificationCandidate(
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
    ) {}

    fun onNotificationEngineDecision(
        pkg: String,
        sourceType: String,
        timestampMs: Long,
        decision: String,
        detail: String = ""
    ) {}

    fun onAccessibilityOutcome(
        pkg: String,
        windowBucket: String,
        stage: String,
        hasPasswordField: Boolean,
        isSafeToParse: Boolean,
        collectedLines: List<String>,
        timestampMs: Long
    ) {}

    /**
     * Synchronous epoch-barrier clear invoked when the user clears local data.
     * Returns true if disk storage and in-memory state were cleanly purged.
     */
    fun onLedgerCleared(nowMs: Long = System.currentTimeMillis()): Boolean = true

    fun attachMainUi(
        activity: AppCompatActivity,
        rootContainer: ViewGroup,
        insertIndex: Int
    ) {}

    fun refreshMainUi() {}
}

object NoOpPersonalDiagnosticSink : PersonalDiagnosticSink

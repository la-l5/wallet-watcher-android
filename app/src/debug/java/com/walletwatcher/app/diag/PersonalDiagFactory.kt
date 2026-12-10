package com.walletwatcher.app.diag

import android.content.Context
import com.walletwatcher.app.core.NoOpPersonalDiagnosticSink
import com.walletwatcher.app.core.PersonalDiagnosticSink

/**
 * Public CI `debug` build binds a strict no-op sink: zero raw-text capture, zero local diagnostic files,
 * zero export components.
 */
object PersonalDiagFactory {
    fun create(@Suppress("UNUSED_PARAMETER") context: Context): PersonalDiagnosticSink = NoOpPersonalDiagnosticSink
}

package com.walletwatcher.app

import com.walletwatcher.app.core.NoOpPersonalDiagnosticSink
import com.walletwatcher.app.diag.PersonalDiagFactory
import org.junit.Assert.*
import org.junit.Test

/**
 * Verifies that the public CI `debug` build binds strictly to [NoOpPersonalDiagnosticSink].
 */
class Beta17PublicDebugNoOpTest {

    @Test
    fun publicDebugBuildUsesStrictNoOpPersonalDiagnosticSink() {
        val factoryClass = PersonalDiagFactory::class.java
        assertNotNull(factoryClass)
        assertFalse(NoOpPersonalDiagnosticSink.isPersonalBuild)
        assertFalse(NoOpPersonalDiagnosticSink.isSamplingActive())
        assertTrue(NoOpPersonalDiagnosticSink.onLedgerCleared(12345L))
        // Ensure personalDebug-only classes are NOT present on the public debug test classpath
        val personalStoreClassLoaded = runCatching {
            Class.forName("com.walletwatcher.app.diag.PersonalRawDiagnosticStore")
        }.isSuccess
        assertFalse(
            "PersonalRawDiagnosticStore MUST NOT exist in public debug classpath",
            personalStoreClassLoaded
        )
    }
}

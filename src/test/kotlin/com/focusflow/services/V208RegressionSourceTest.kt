package com.focusflow.services

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Source-pattern guards for two v2.0.7 findings that live inside Compose dialogs and the shutdown
 * lambda, where a behavioural test would need a running Compose window. They are in the style of
 * PinOnlyForWeakeningSourceTest.
 */
class V208RegressionSourceTest {
    private fun source(path: String): String = File("src/main/kotlin/com/focusflow/$path").readText()

    // ── PIN dialogs: validate and use the SAME captured value (F1, crash of 2026-11-30) ──────

    private val pinDialogFiles = listOf(
        "ui/screens/SettingsScreen.kt",
        "ui/components/GlobalPinSetupDialog.kt",
        "ui/components/NuclearPinDialogs.kt"
    )

    @Test
    fun noPinDialogReadsItsComposeStateAgainAfterTheDispatcherHop() {
        val stateReadInsideSet = Regex("""\b(GlobalPin|SessionPin|NuclearPin)\.set\(\s*(newPin|customPin|confirmPin)\s*\)""")
        for (path in pinDialogFiles) {
            val hits = stateReadInsideSet.findAll(source(path)).map { it.value }.toList()
            assertTrue(hits.isEmpty(), "$path passes live Compose state to a PIN setter: $hits")
        }
    }

    @Test
    fun everyPinDialogCapturesTheTypedValueOnceAndCatchesARejectedPin() {
        val settings = source("ui/screens/SettingsScreen.kt")
        assertEquals(2, Regex("""val pin = newPin""").findAll(settings).count(), "Global and Session PIN dialogs")
        assertEquals(2, Regex("""catch \(failure: IllegalArgumentException\)""").findAll(settings).count())

        val setup = source("ui/components/GlobalPinSetupDialog.kt")
        assertTrue("val pin = customPin" in setup && "GlobalPin.set(pin)" in setup)
        assertTrue("catch (failure: IllegalArgumentException)" in setup)

        val nuclear = source("ui/components/NuclearPinDialogs.kt")
        assertTrue("val pin = newPin" in nuclear && "NuclearPin.set(pin)" in nuclear)
        assertTrue("catch (failure: IllegalArgumentException)" in nuclear)
    }

    // ── Shutdown: one failing step must not skip Database.close(), the lock release or the exit (F2/F4) ──

    @Test
    fun shutdownRunsEveryStepInIsolationAndAlwaysReachesExit() {
        val main = source("Main.kt")
        val start = main.indexOf("fun step(name: String, action: () -> Unit)")
        val end = main.indexOf("\"FocusFlow-Shutdown\"")
        assertTrue(start in 0 until end, "doShutdown must define the isolated step helper")
        val block = main.substring(start, end)

        assertTrue("step(\"database-close\") { Database.close() }" in block)
        assertTrue("step(\"instance-lock\") { launch.release() }" in block)
        assertTrue("exitApplication()" in block)

        val bareCalls = Regex("""(?m)^\s*(Database\.close\(\)|launch\.release\(\)|ProcessMonitor\.dispose\(\)|AppBlocker\.dispose\(\))\s*$""")
        assertFalse(bareCalls.containsMatchIn(block), "a shutdown call outside step() can skip every later step")
    }

    // ── CrashReporter: the cleanup is no longer reachable for non-fatal exceptions (CC-1 / F5) ──

    @Test
    fun theSafetyCleanupIsOnlyCalledThroughTheSeverityGate() {
        val reporter = source("services/CrashReporter.kt")
        val directCalls = reporter.lines()
            .map { it.trim() }
            .filter { "safetyCleanup()" in it && !it.startsWith("//") && !it.startsWith("*") && !it.contains("fun ") }
        assertEquals(1, directCalls.size, "only runSafetyCleanup() may call safetyCleanup(): $directCalls")
        assertTrue("override()" in directCalls.single())
        assertEquals(2, Regex("""if \(severity == CrashSeverity\.FATAL\) runSafetyCleanup\(\)""").findAll(reporter).count())
    }
}

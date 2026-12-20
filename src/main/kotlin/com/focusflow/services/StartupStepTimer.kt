package com.focusflow.services

// Red-phase stub: nothing is timed in v2.0.8. StartupStepTimerTest describes what it must do instead;
// the next commit replaces this file.

internal const val SLOW_SERVICES_REPORT_MS = 3_000L

internal class StartupStepTimer(private val clockNs: () -> Long = System::nanoTime) {
    fun <T> step(name: String, action: () -> T): T = action()

    fun recorded(): List<Pair<String, Long>> = emptyList()

    val totalMs: Long get() = 0L

    fun slowNote(thresholdMs: Long = SLOW_SERVICES_REPORT_MS): String? = null
}

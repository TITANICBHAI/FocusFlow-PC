package com.focusflow.data

/**
 * Text of the "database busy" startup report.
 *
 * CrashReporter keeps only the first 240 characters of this message in telemetry, so the facts
 * that tell the startup bugs apart (phase timings, file sizes) come BEFORE the fixed closing
 * sentence, which is the part that may be cut. Only timings, counts and sizes: no paths or contents.
 */
internal fun startupBusyMessage(attempts: Int, waitedMs: Long, phases: String, files: String): String {
    val head = if (attempts > 0) {
        "The database remained locked after $attempts attempts and ${waitedMs}ms."
    } else {
        "The database startup deadline expired before the first open attempt (${waitedMs}ms); nothing was locked."
    }
    return "$head Phases: ${phases.ifEmpty { "n/a" }}. Files: ${files.ifEmpty { "n/a" }}." +
        " Background services were not started; FocusFlow will retry automatically."
}

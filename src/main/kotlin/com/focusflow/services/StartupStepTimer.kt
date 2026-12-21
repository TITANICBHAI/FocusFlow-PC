package com.focusflow.services

/**
 * A start whose background services took this long (together) is worth a report. Same bar as a slow
 * database open. It is deliberately not lower: with thousands of installations a lower bar would
 * send a report on every launch of every machine whose firewall or task scheduler is merely a bit
 * slow, which is noise, not a finding.
 */
internal const val SLOW_SERVICES_REPORT_MS = 5_000L

/** CrashReporter keeps only the first 240 characters of a report's context. */
private const val SERVICES_NOTE_LIMIT = 240

/**
 * Times the background services that start after the database opens, one step at a time.
 *
 * v2.0.8 reported how long the database took to open but nothing about these services: scheduled
 * tasks, firewall sync, the tray icon. Several of them start Windows tools and they run one after
 * another before the app is ready, so part of a slow start may be hiding there. This only measures:
 * it does not change the order of the steps, skip one, or swallow what one throws.
 *
 * Only step names and durations are recorded, never a path or a value.
 */
internal class StartupStepTimer(private val clockNs: () -> Long = System::nanoTime) {
    private val lock = Any()
    private val steps = mutableListOf<Pair<String, Long>>()

    /** Runs [action], records how long it took even if it throws, and hands back what it returned. */
    fun <T> step(name: String, action: () -> T): T {
        val startedNs = clockNs()
        try {
            return action()
        } finally {
            val tookMs = (clockNs() - startedNs) / 1_000_000L
            synchronized(lock) { steps += name to tookMs }
        }
    }

    /** Step names and milliseconds, in the order the steps ran. */
    fun recorded(): List<Pair<String, Long>> = synchronized(lock) { steps.toList() }

    /** All steps together. */
    val totalMs: Long get() = recorded().sumOf { it.second }

    /**
     * A one-line note when the steps took [thresholdMs] or more together (inclusive), otherwise null.
     * The slowest steps come first and the note is cut to the telemetry limit by dropping the
     * quickest ones, so the step that matters is never the one that is lost.
     */
    fun slowNote(thresholdMs: Long = SLOW_SERVICES_REPORT_MS): String? {
        val snapshot = recorded()
        if (snapshot.isEmpty()) return null
        val total = snapshot.sumOf { it.second }
        if (total < thresholdMs) return null

        val note = StringBuilder("Background services took ${total}ms to start. Slowest: ")
        var included = 0
        for ((name, tookMs) in snapshot.sortedByDescending { it.second }) {
            val piece = (if (included == 0) "" else ", ") + "$name=${tookMs}ms"
            // One more character is kept free for the closing full stop.
            if (included > 0 && note.length + piece.length + 1 > SERVICES_NOTE_LIMIT) break
            note.append(piece)
            included++
        }
        return note.append('.').toString()
    }
}

package com.focusflow.services

import com.focusflow.data.Database
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A crash, a kill or a power cut leaves the focus session's row unfinished, and focus sessions are
 * not resumed. Quit and uninstall treat such a row as a running session, so it is closed once the
 * time the session was planned for is over, with whatever the session had switched on.
 */
object InterruptedSessionCleanup {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** Call once at start-up, before a new session can be started. */
    fun schedule() {
        val leftByEarlierRun = Database.getOpenFocusSessions().map { it.id }.toSet()
        // Only a PIN that was already there at start-up may be forgotten later.
        val pinGeneration = SessionPin.currentGeneration()
        var waiting = closeExpired(leftByEarlierRun, pinGeneration = pinGeneration)
        if (waiting.isEmpty()) return
        scope.launch {
            while (waiting.isNotEmpty()) {
                delay(30_000)
                waiting = closeExpired(waiting, pinGeneration = pinGeneration)
            }
        }
    }

    /** Closes those of [ids] whose planned time is over and returns the ones still to wait for. */
    fun closeExpired(
        ids: Set<String>,
        now: LocalDateTime = LocalDateTime.now(),
        pinGeneration: Int? = null
    ): Set<String> {
        val open = Database.getOpenFocusSessions().filter { it.id in ids }
        val (over, waiting) = open.partition {
            ChronoUnit.MINUTES.between(it.startTime, now) >= it.plannedMinutes
        }
        over.forEach { Database.closeOpenFocusSession(it.id) }
        if (waiting.isEmpty() && !FocusSessionService.state.value.isActive) {
            runCatching { SessionPin.discardOneTime(pinGeneration) }
            runCatching { FocusModeExtras.release() }
        }
        return waiting.map { it.id }.toSet()
    }
}

package com.focusflow.services

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * v2.0.8 reported how long the database took to open, but nothing about the background services that
 * start after it: scheduled tasks, firewall sync, the tray icon. Several of those start Windows tools
 * and they run one after another before the app is ready, so part of a slow start may be hiding there.
 */
class StartupStepTimerTest {

    private class FakeClock {
        var nowNs = 0L
        fun advanceMs(ms: Long) {
            nowNs += ms * 1_000_000L
        }
    }

    private fun timer(clock: FakeClock) = StartupStepTimer { clock.nowNs }

    @Test
    fun recordsHowLongEachStepTookInTheOrderTheyRan() {
        val clock = FakeClock()
        val timer = timer(clock)

        timer.step("ProcessMonitor.start") { clock.advanceMs(120) }
        timer.step("WatchdogInstaller.install") { clock.advanceMs(2_300) }

        assertEquals(
            listOf("ProcessMonitor.start" to 120L, "WatchdogInstaller.install" to 2_300L),
            timer.recorded()
        )
        assertEquals(2_420L, timer.totalMs)
    }

    @Test
    fun aStepThatThrowsIsStillRecordedAndTheFailureIsNotSwallowed() {
        val clock = FakeClock()
        val timer = timer(clock)

        assertFailsWith<IllegalStateException> {
            timer.step("NuclearMode.loadFromDb") {
                clock.advanceMs(40)
                throw IllegalStateException("boom")
            }
        }

        assertEquals(listOf("NuclearMode.loadFromDb" to 40L), timer.recorded())
    }

    @Test
    fun stepHandsBackWhatTheActionReturned() {
        assertEquals(7, timer(FakeClock()).step("Anything") { 7 })
    }

    @Test
    fun aQuickStartProducesNoNoteAndTheThresholdIsInclusive() {
        val clock = FakeClock()
        val timer = timer(clock)
        timer.step("ProcessMonitor.start") { clock.advanceMs(400) }

        assertNull(timer.slowNote())
        assertNull(timer.slowNote(thresholdMs = 401L))
        assertNotNull(timer.slowNote(thresholdMs = 400L))
    }

    @Test
    fun aSlowStartNamesTheSlowestStepsFirstWithTheTotal() {
        val clock = FakeClock()
        val timer = timer(clock)
        timer.step("AutoBackupService.start") { clock.advanceMs(100) }
        timer.step("WatchdogInstaller.install") { clock.advanceMs(3_100) }
        timer.step("NetworkBlocker.syncFromFirewall") { clock.advanceMs(1_500) }
        timer.step("ProcessMonitor.start") { clock.advanceMs(300) }

        // Exactly the default bar (5 s): it is inclusive, so this start is reported.
        val note = assertNotNull(timer.slowNote())

        assertTrue("took 5000ms" in note, note)
        val watchdog = note.indexOf("WatchdogInstaller.install=3100ms")
        val firewall = note.indexOf("NetworkBlocker.syncFromFirewall=1500ms")
        val monitor = note.indexOf("ProcessMonitor.start=300ms")
        assertTrue(watchdog in 0 until firewall && firewall < monitor, note)
    }

    @Test
    fun aStartJustUnderTheDefaultBarIsNotReportedSoSlowMachinesDoNotFloodTheReports() {
        val clock = FakeClock()
        val timer = timer(clock)
        timer.step("WatchdogInstaller.install") { clock.advanceMs(2_900) }
        timer.step("NetworkBlocker.syncFromFirewall") { clock.advanceMs(2_099) }

        assertNull(timer.slowNote(), "4999 ms in total is below the 5000 ms bar")
        assertEquals(5_000L, SLOW_SERVICES_REPORT_MS)
    }

    @Test
    fun theNoteStaysInsideTheTelemetryLimitWithManyLongStepNames() {
        val clock = FakeClock()
        val timer = timer(clock)
        repeat(12) { index ->
            timer.step("SomeVeryLongServiceName$index.startBackgroundWork") { clock.advanceMs(10_000L + index) }
        }

        val note = assertNotNull(timer.slowNote())

        // CrashReporter keeps only the first 240 characters of a report's context.
        assertTrue(note.length <= 240, "was ${note.length}: $note")
        assertTrue(
            "SomeVeryLongServiceName11.startBackgroundWork=10011ms" in note,
            "the slowest step must survive the cut: $note"
        )
    }
}

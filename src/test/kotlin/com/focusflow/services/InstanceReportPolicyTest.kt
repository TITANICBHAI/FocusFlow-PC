package com.focusflow.services

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * v2.0.8 telemetry: "FocusFlow could not take or reach the startup lock. Reason: NO_REPLY."
 *
 * The report used to go out on the first failed attempt, so a FocusFlow that was only slow to answer
 * (a slow start on a busy machine) was reported as a "Critical Silent Error". The report also
 * carried only the reason, which cannot tell a frozen holder from a stale port or a reset.
 *
 * These tests pin WHEN a startup-lock problem is reported and WHAT the report contains. The text
 * is limited to 240 characters by CrashReporter, and holds counts, flags and durations only.
 */
class InstanceReportPolicyTest {

    // ── When to report ─────────────────────────────────────────────────────────────

    @Test
    fun problemsOnThisMachineAreReportedAtOnce() {
        listOf(
            InstanceFailureReason.LOCK_DIR_FAILED,
            InstanceFailureReason.LOCK_FILE_OPEN_FAILED,
            InstanceFailureReason.SERVER_BIND_FAILED,
            InstanceFailureReason.PORT_FILE_WRITE_FAILED
        ).forEach { reason ->
            assertTrue(shouldReportInstanceFailure(reason, consecutiveFailures = 1), reason.name)
        }
    }

    @Test
    fun aSlowOrBusyHolderIsNotReportedUntilItStaysSilent() {
        listOf(
            InstanceFailureReason.PORT_FILE_MISSING,
            InstanceFailureReason.PORT_FILE_INVALID,
            InstanceFailureReason.CONNECT_FAILED,
            InstanceFailureReason.NO_REPLY,
            InstanceFailureReason.BAD_REPLY
        ).forEach { reason ->
            assertFalse(shouldReportInstanceFailure(reason, consecutiveFailures = 1), "$reason on the 1st failure")
            assertFalse(shouldReportInstanceFailure(reason, consecutiveFailures = 2), "$reason on the 2nd failure")
            assertTrue(shouldReportInstanceFailure(reason, consecutiveFailures = 3), "$reason on the 3rd failure")
        }
    }

    @Test
    fun aHolderThatIsQuittingIsNotReportedDuringANormalQuitAndAHandoffWaitIsNeverReported() {
        (1..29).forEach { polls ->
            assertFalse(shouldReportInstanceFailure(InstanceFailureReason.HOLDER_EXITING, polls), "closing, poll $polls")
        }
        (1..100).forEach { polls ->
            assertFalse(shouldReportInstanceFailure(InstanceFailureReason.HANDOFF_WAIT, polls), "handoff, poll $polls")
        }
    }

    @Test
    fun aHolderThatStaysInItsClosingStateIsReportedAfterThirtyPolls() {
        // The closing wait looks again every 1.5 s, so 30 polls is about 45 s. A normal quit takes a
        // few seconds. v2.0.8 waited for a holder that kept saying "closing" forever and said nothing.
        assertTrue(shouldReportInstanceFailure(InstanceFailureReason.HOLDER_EXITING, consecutiveFailures = 30))
        assertTrue(shouldReportInstanceFailure(InstanceFailureReason.HOLDER_EXITING, consecutiveFailures = 31))
    }

    @Test
    fun anUnrecordedReasonIsReportedAtOnce() {
        assertTrue(shouldReportInstanceFailure(null, consecutiveFailures = 1))
    }

    // ── What the report says ───────────────────────────────────────────────────────

    @Test
    fun reportNamesTheReasonTheExceptionTheDetailAndTheEnvironment() {
        val text = instanceFailureReport(
            failure = InstanceFailure(
                InstanceFailureReason.NO_REPLY,
                exceptionClass = "SocketTimeoutException",
                detail = "reply=none"
            ),
            environment = InstanceEnvironment(elevated = false, otherFocusFlowProcesses = 1, portFileAgeSeconds = 412L),
            consecutiveFailures = 3
        )

        assertTrue("NO_REPLY (SocketTimeoutException)" in text, text)
        assertTrue("reply=none" in text, text)
        assertTrue("elev=0 others=1 portAge=412s" in text, text)
    }

    @Test
    fun aRealisticLockReportFitsTheTelemetryLimitWithoutLosingAnything() {
        val detail = "file=file sz=0 ro=0 w=1 own=other; folder=dir w=1 make=1"
        val text = instanceFailureReport(
            failure = InstanceFailure(
                InstanceFailureReason.LOCK_FILE_OPEN_FAILED,
                exceptionClass = "AccessDeniedException",
                detail = detail
            ),
            environment = InstanceEnvironment(elevated = true, otherFocusFlowProcesses = 12, portFileAgeSeconds = 123_456L),
            consecutiveFailures = 12
        )

        assertTrue(text.length <= 240, "${text.length} characters: $text")
        assertTrue(detail in text, text)
        assertTrue("LOCK_FILE_OPEN_FAILED (AccessDeniedException)" in text, text)
    }

    @Test
    fun anOverlongDetailIsShortenedAndNeverPushesOutTheReasonOrEnvironment() {
        val text = instanceFailureReport(
            failure = InstanceFailure(
                InstanceFailureReason.PORT_FILE_WRITE_FAILED,
                exceptionClass = "AccessDeniedException",
                detail = "x".repeat(500)
            ),
            environment = InstanceEnvironment(elevated = null, otherFocusFlowProcesses = null, portFileAgeSeconds = null),
            consecutiveFailures = 3
        )

        assertTrue(text.length <= 240, "${text.length} characters: $text")
        assertTrue("PORT_FILE_WRITE_FAILED (AccessDeniedException)" in text, text)
        assertTrue("elev=? others=? portAge=none" in text, text)
    }

    @Test
    fun aStuckClosingHolderIsReportedAsStuckNotAsAnUnavailableLock() {
        val text = instanceFailureReport(
            failure = InstanceFailure(InstanceFailureReason.HOLDER_EXITING),
            environment = InstanceEnvironment(elevated = false, otherFocusFlowProcesses = 1, portFileAgeSeconds = 3_600L),
            consecutiveFailures = 30
        )

        assertTrue("still closing" in text, text)
        assertTrue("portAge=3600s" in text, text)
        assertTrue(text.length <= 240, text)
    }

    @Test
    fun aReportWithoutARecordedFailureStillSaysSo() {
        val text = instanceFailureReport(
            failure = null,
            environment = InstanceEnvironment(false, 0, null),
            consecutiveFailures = 1
        )

        assertTrue("UNKNOWN" in text, text)
        assertTrue(text.length <= 240, text)
    }

    @Test
    fun environmentSummaryShowsFlagsAsDigitsAndUnknownsAsQuestionMarks() {
        assertEquals("elev=0 others=2 portAge=15s", InstanceEnvironment(false, 2, 15L).summary)
        assertEquals("elev=1 others=? portAge=none", InstanceEnvironment(true, null, null).summary)
        assertEquals("elev=? others=0 portAge=none", InstanceEnvironment(null, 0, null).summary)
    }

    // ── Counting other FocusFlow processes ────────────────────────────────────────

    private fun entry(pid: Long, name: String) = ProcessSnapshotEntry(pid = pid, processName = name)

    @Test
    fun otherInstancesAreCountedByImageNameAndNeverIncludeThisProcess() {
        val entries = listOf(
            entry(10, "FocusFlow.exe"),
            entry(11, "focusflow.exe"),
            entry(12, "chrome.exe"),
            entry(13, "")
        )

        val count = countOtherInstances(
            entries = entries,
            selfPid = 10,
            selfImageName = "FocusFlow.exe",
            resolveImagePath = { process ->
                // Image of an elevated process, found with a limited-rights query.
                if (process.pid == 13L) "C:\\Program Files\\FocusFlow\\FocusFlow.exe" else null
            }
        )

        assertEquals(2, count)
    }

    @Test
    fun noOtherInstanceMeansZero() {
        val count = countOtherInstances(
            entries = listOf(entry(10, "FocusFlow.exe"), entry(20, "explorer.exe")),
            selfPid = 10,
            selfImageName = "FocusFlow.exe",
            resolveImagePath = { null }
        )

        assertEquals(0, count)
    }
}

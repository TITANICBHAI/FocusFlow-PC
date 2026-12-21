package com.focusflow

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * v2.0.8 showed no window at all while FocusFlow was starting normally. The slow starts that were
 * reported took 6, 6 and 17 seconds, so people started it again and nothing seemed to happen.
 *
 * The window must appear once a start is slow, can be hidden without quitting FocusFlow, and must
 * come back if the start then fails: a failure screen is the only way anyone learns FocusFlow is
 * not protecting them.
 */
class StartupWindowPolicyTest {

    @Test
    fun aNormalStartStaysInvisibleUntilItIsSlow() {
        assertFalse(
            startupWindowShown(windowVisible = true, ready = false, starting = true, slowStartNoticeDue = false),
            "a start that is still quick must not flash a window"
        )
        assertTrue(
            startupWindowShown(windowVisible = true, ready = false, starting = true, slowStartNoticeDue = true),
            "a start that is still going after the delay must show a window"
        )
    }

    @Test
    fun theWindowIsShownOnceTheAppIsReadyAndForEveryFailureScreen() {
        assertTrue(startupWindowShown(windowVisible = true, ready = true, starting = false, slowStartNoticeDue = false))
        // Waiting for another copy, database unavailable, service failure: none of these is "starting".
        assertTrue(startupWindowShown(windowVisible = true, ready = false, starting = false, slowStartNoticeDue = false))
    }

    @Test
    fun aHiddenWindowStaysHiddenInEveryState() {
        for (ready in listOf(true, false)) {
            for (starting in listOf(true, false)) {
                for (due in listOf(true, false)) {
                    assertFalse(
                        startupWindowShown(windowVisible = false, ready = ready, starting = starting, slowStartNoticeDue = due),
                        "ready=$ready starting=$starting due=$due"
                    )
                }
            }
        }
    }

    @Test
    fun hidingTheStartingNoticeDoesNotQuitFocusFlow() {
        assertEquals(
            StartupCloseAction.HIDE_NOTICE,
            startupCloseAction(ready = false, starting = true, trayAvailable = true)
        )
        assertEquals(
            StartupCloseAction.HIDE_NOTICE,
            startupCloseAction(ready = false, starting = true, trayAvailable = false)
        )
    }

    @Test
    fun closingAFailureScreenStillQuitsAndClosingTheReadyAppKeepsItsOldBehaviour() {
        assertEquals(
            StartupCloseAction.QUIT_GATE,
            startupCloseAction(ready = false, starting = false, trayAvailable = true)
        )
        assertEquals(
            StartupCloseAction.HIDE_TO_TRAY,
            startupCloseAction(ready = true, starting = false, trayAvailable = true)
        )
        assertEquals(
            StartupCloseAction.SHUTDOWN,
            startupCloseAction(ready = true, starting = false, trayAvailable = false)
        )
    }

    @Test
    fun aFailureScreenMustComeBackEvenIfTheNoticeWasHidden() {
        assertTrue(startupFailureNeedsWindow(ready = false, starting = false))
        assertFalse(startupFailureNeedsWindow(ready = false, starting = true))
        assertFalse(startupFailureNeedsWindow(ready = true, starting = false))
    }

    @Test
    fun theDelayIsLongEnoughToAvoidAFlashAndShortEnoughToMatterForSlowStarts() {
        assertTrue(SLOW_START_WINDOW_DELAY_MS in 2_000L..5_000L, "was $SLOW_START_WINDOW_DELAY_MS ms")
    }

    @Test
    fun theNoticeSaysHowLongItHasTakenAndThatBlockingIsOff() {
        val text = startingNoticeText(elapsedSeconds = 12)

        assertTrue(text.title.isNotBlank(), "the notice needs a title")
        assertTrue("12 seconds" in text.message, text.message)
        assertTrue("longer than usual" in text.message, text.message)
        assertTrue("Blocking is off" in text.message, text.message)
        assertFalse("retry" in text.message.lowercase(), "a first start is not a retry: ${text.message}")
    }

    @Test
    fun anEarlyNoticeDoesNotClaimTheStartIsSlow() {
        val text = startingNoticeText(elapsedSeconds = 1)

        assertFalse("longer than usual" in text.message, text.message)
        assertTrue("Blocking is off" in text.message, text.message)
    }
}

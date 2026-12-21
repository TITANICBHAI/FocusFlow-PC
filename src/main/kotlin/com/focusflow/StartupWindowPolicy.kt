package com.focusflow

/**
 * When the startup window is shown, what closing it does, and what it says. Kept out of Main.kt so
 * the rules can be tested.
 *
 * v2.0.8 showed nothing at all while FocusFlow was starting normally. The slow starts that were
 * reported took 6, 6 and 17 seconds, so people started it again and nothing seemed to happen. From
 * v2.0.9 a start that is still going after [SLOW_START_WINDOW_DELAY_MS] shows a small window that
 * says so and can be hidden. A quick start still shows nothing, so there is no flash.
 */

/** How long a start may take before the notice appears. A normal start is faster than this. */
internal const val SLOW_START_WINDOW_DELAY_MS = 3_000L

/** From this many seconds on, the notice says the start is taking longer than usual. */
internal const val SLOW_START_WORDING_AFTER_SECONDS = 5L

/**
 * Whether the startup window is on screen. While FocusFlow is starting normally it stays hidden
 * until [slowStartNoticeDue]; the ready app and every failure screen are shown whenever the window
 * is wanted at all ([windowVisible]).
 */
internal fun startupWindowShown(
    windowVisible: Boolean,
    ready: Boolean,
    starting: Boolean,
    slowStartNoticeDue: Boolean
): Boolean = windowVisible && (ready || !starting || slowStartNoticeDue)

internal enum class StartupCloseAction {
    /** The starting notice: hide it. Starting must go on, so this is never a quit. */
    HIDE_NOTICE,

    /** A failure screen: closing it quits, as in v2.0.8 (its Quit button does the same). */
    QUIT_GATE,

    /** The ready app with a tray icon: hide to the tray and keep blocking. */
    HIDE_TO_TRAY,

    /** The ready app without a tray icon: quit. */
    SHUTDOWN
}

internal fun startupCloseAction(ready: Boolean, starting: Boolean, trayAvailable: Boolean): StartupCloseAction =
    when {
        ready -> if (trayAvailable) StartupCloseAction.HIDE_TO_TRAY else StartupCloseAction.SHUTDOWN
        starting -> StartupCloseAction.HIDE_NOTICE
        else -> StartupCloseAction.QUIT_GATE
    }

/**
 * A failure screen (waiting for another copy, database unavailable, a service that failed) is the
 * only way anyone learns FocusFlow is not protecting them, so it must come back even when the
 * starting notice before it was hidden.
 */
internal fun startupFailureNeedsWindow(ready: Boolean, starting: Boolean): Boolean = !ready && !starting

internal class StartingNoticeText(val title: String, val message: String)

/**
 * What the notice says after [elapsedSeconds]. Early on it only says FocusFlow is starting; from
 * [SLOW_START_WORDING_AFTER_SECONDS] on it says the start is slow and for how long. It never says
 * "retry": this is the first attempt, not a retry.
 */
internal fun startingNoticeText(elapsedSeconds: Long): StartingNoticeText {
    val message = if (elapsedSeconds >= SLOW_START_WORDING_AFTER_SECONDS) {
        "FocusFlow is taking longer than usual to start (about $elapsedSeconds seconds so far). " +
            "It is still working, and this window turns into the app when it is ready. " +
            "Blocking is off until then."
    } else {
        "FocusFlow is starting. This window turns into the app when it is ready. " +
            "Blocking is off until then."
    }
    return StartingNoticeText(title = "Starting safely", message = message)
}

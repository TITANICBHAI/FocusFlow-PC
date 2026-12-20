package com.focusflow

// Red-phase stub: what FocusFlow does in v2.0.8. StartupWindowPolicyTest describes what it must do
// instead; the next commit replaces this file.

internal const val SLOW_START_WINDOW_DELAY_MS = 0L

internal fun startupWindowShown(
    windowVisible: Boolean,
    ready: Boolean,
    starting: Boolean,
    slowStartNoticeDue: Boolean
): Boolean = windowVisible && (ready || !starting)

internal enum class StartupCloseAction { HIDE_NOTICE, QUIT_GATE, HIDE_TO_TRAY, SHUTDOWN }

internal fun startupCloseAction(ready: Boolean, starting: Boolean, trayAvailable: Boolean): StartupCloseAction =
    when {
        ready -> if (trayAvailable) StartupCloseAction.HIDE_TO_TRAY else StartupCloseAction.SHUTDOWN
        else -> StartupCloseAction.QUIT_GATE
    }

internal fun startupFailureNeedsWindow(ready: Boolean, starting: Boolean): Boolean = false

internal class StartingNoticeText(val title: String, val message: String)

internal fun startingNoticeText(elapsedSeconds: Long): StartingNoticeText = StartingNoticeText("", "")

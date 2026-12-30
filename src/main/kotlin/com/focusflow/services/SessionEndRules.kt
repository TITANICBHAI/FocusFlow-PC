package com.focusflow.services

/** What the End button of a running focus session may do. Used by every screen that has one. */
object SessionEndRules {
    enum class Action { LOCKED, ASK_PIN, END }

    fun action(lockUntilTimer: Boolean, pinSet: Boolean): Action =
        when {
            lockUntilTimer -> Action.LOCKED
            pinSet -> Action.ASK_PIN
            else -> Action.END
        }
}

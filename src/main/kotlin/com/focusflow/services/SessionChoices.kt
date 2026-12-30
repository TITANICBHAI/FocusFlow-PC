package com.focusflow.services

import com.focusflow.data.models.Task

/** What is chosen on the Focus screen for the next session. */
data class SessionChoices(
    val name: String = "",
    val minutes: String = "25",
    val taskId: String? = null,
    val focusMode: Boolean = false,
    val intensity: String = "standard",
    val requirePin: Boolean = false,
    /** Every extra app to block; all of them are shown on the screen. */
    val extraApps: Set<String> = emptySet(),
    /** Which of [extraApps] came from the loaded task, so they leave with it. */
    val taskApps: Set<String> = emptySet(),
    /** True when Focus Mode and its options were set by the loaded task, not by hand. */
    val focusFromTask: Boolean = false
) {
    /** Loads [task] with all of its setup. Choices made by hand stay. */
    fun withTask(task: Task): SessionChoices {
        val byHand = extraApps - taskApps
        val apps = task.focusBlockedApps.toSet()
        val loaded = copy(
            name = task.title, minutes = task.durationMinutes.toString(), taskId = task.id,
            extraApps = byHand + apps, taskApps = apps - byHand
        )
        return when {
            task.focusMode -> loaded.copy(
                focusMode = true, intensity = task.focusIntensity,
                requirePin = task.focusRequirePin, focusFromTask = true
            )
            // A task without Focus Mode must not inherit the previous task's.
            focusFromTask -> loaded.withoutFocusMode()
            else -> loaded
        }
    }

    /** The choices once a task's session is over, so the next one does not inherit them. */
    fun afterTaskSession(): SessionChoices {
        val cleared = copy(name = "", taskId = null, extraApps = extraApps - taskApps, taskApps = emptySet())
        return if (focusFromTask) cleared.withoutFocusMode() else cleared
    }

    private fun withoutFocusMode() =
        copy(focusMode = false, intensity = "standard", requirePin = false, focusFromTask = false)
}

/** Whether to ask "mark it done?" after a session on [task]. */
fun needsDoneQuestion(task: Task?): Boolean = task != null && !task.completed && !task.skipped

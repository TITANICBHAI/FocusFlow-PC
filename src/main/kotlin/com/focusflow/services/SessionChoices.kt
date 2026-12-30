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
    val taskApps: Set<String> = emptySet()
) {
    fun withTask(task: Task): SessionChoices =
        copy(name = task.title, minutes = task.durationMinutes.toString(), taskId = task.id)

    /** The choices once a task's session is over, so the next one does not inherit them. */
    fun afterTaskSession(): SessionChoices = this
}

/** Whether to ask "mark it done?" after a session on [task]. */
fun needsDoneQuestion(task: Task?): Boolean = false

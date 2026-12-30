package com.focusflow.ui.screens

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import com.focusflow.data.models.Task
import com.focusflow.services.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals

/** The two task dialogs, rendered and driven for real. */
@OptIn(ExperimentalTestApi::class)
class TaskDialogsUiTest {

    @Test
    fun theTitleHasTheCursorAndEnterSaves() = runComposeUiTest {
        val saved = mutableListOf<Task>()
        setContent { AddTaskDialog(onDismiss = {}, onSave = { saved += it }) }
        waitForIdle()

        // No click first: typing only works if the title already has the cursor.
        val focusedField = onNode(isFocused() and hasSetTextAction())
        focusedField.performTextInput("Essay")
        focusedField.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals(listOf("Essay"), saved.map { it.title })
    }

    @Test
    fun anEmptyTitleIsPointedOut() = runComposeUiTest {
        val saved = mutableListOf<Task>()
        setContent { AddTaskDialog(onDismiss = {}, onSave = { saved += it }) }
        waitForIdle()

        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        onNodeWithText("Give the task a name", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, saved.size)
    }

    @Test
    fun aFinishedTaskSessionCanBeMarkedDoneOrGivenMoreTime() = runComposeUiTest {
        var done = 0
        val added = mutableListOf<Int>()
        setContent {
            SessionSummaryDialog(
                summary = SessionSummary("Essay", 25, 0, completed = true, taskId = "t1"),
                askDone = true, canAddTime = true,
                onMarkDone = { done++ }, onAddTime = { added += it }, onDismiss = {}
            )
        }

        onNodeWithText("+15m").performClick()
        onNodeWithText("+60m").performClick()
        onNodeWithText("Yes, mark done").performClick()
        waitForIdle()

        assertEquals(listOf(15, 60), added)
        assertEquals(1, done)
    }
}

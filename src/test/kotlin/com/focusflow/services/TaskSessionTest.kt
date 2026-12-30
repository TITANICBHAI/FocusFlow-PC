package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.data.DbInitResult
import com.focusflow.data.InitPolicy
import com.focusflow.data.NativeSqlite
import com.focusflow.data.NativeSqliteTestHooks
import com.focusflow.data.models.Task
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

private fun task(id: String, apps: List<String> = emptyList(), intensity: String? = null) = Task(
    id = id, title = "Task $id", durationMinutes = 40,
    focusMode = intensity != null, focusIntensity = intensity ?: "standard",
    focusBlockedApps = apps, focusRequirePin = intensity != null
)

/** Picking a task brings all of its setup, and takes it away again. */
class SessionChoicesTest {
    @Test
    fun pickingATaskBringsItsProtection() {
        val picked = SessionChoices(extraApps = setOf("mine.exe")).withTask(task("a", listOf("game.exe"), "deep"))

        assertEquals(
            SessionChoices(
                name = "Task a", minutes = "40", taskId = "a", focusMode = true, intensity = "deep",
                requirePin = true, extraApps = setOf("mine.exe", "game.exe"), taskApps = setOf("game.exe"),
                focusFromTask = true
            ),
            picked
        )
    }

    @Test
    fun pickingAnotherTaskDropsTheFirstTasksSetup() {
        val picked = SessionChoices(extraApps = setOf("mine.exe"))
            .withTask(task("a", listOf("game.exe"), "nuclear"))
            .withTask(task("b"))

        assertEquals(SessionChoices(name = "Task b", minutes = "40", taskId = "b", extraApps = setOf("mine.exe")), picked)
    }

    @Test
    fun aChoiceMadeByHandSurvivesPickingAPlainTask() {
        val picked = SessionChoices(focusMode = true, intensity = "deep", requirePin = true).withTask(task("b"))

        assertTrue(picked.focusMode)
        assertEquals("deep", picked.intensity)
        assertTrue(picked.requirePin)
    }

    @Test
    fun nothingFromATaskIsLeftAfterItsSession() {
        val after = SessionChoices(extraApps = setOf("mine.exe"))
            .withTask(task("a", listOf("game.exe"), "deep"))
            .afterTaskSession()

        assertEquals(SessionChoices(minutes = "40", extraApps = setOf("mine.exe")), after)
    }

    @Test
    fun onlyAnOpenTaskIsAskedAbout() {
        assertTrue(needsDoneQuestion(task("a")))
        assertFalse(needsDoneQuestion(task("a").copy(completed = true)))
        assertFalse(needsDoneQuestion(task("a").copy(skipped = true)))
        assertFalse(needsDoneQuestion(null))
    }
}

/** A finished session remembers what it was, so time can be added to it. */
class SessionFollowUpTest {
    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        SoundAversion.resetForTest()
        SoundAversion.launchSound = { }
        Database.resetForTest()
        NativeSqlite.testHooksForTest = NativeSqliteTestHooks(
            candidates = emptyList(),
            defaultInitialize = { org.sqlite.SQLiteJDBCLoader.initialize() },
            cacheSuccessfulLoad = true
        )
        assertIs<DbInitResult.Ready>(
            Database.init(
                dbFile = tempDir.resolve("follow.db").toFile(),
                policy = InitPolicy(busyTimeoutMs = 50, maxAttempts = 1, backoffMs = emptyList(), totalDeadlineMs = 2_000),
                allowRecovery = false
            )
        )
    }

    @AfterEach
    fun tearDown() {
        if (FocusSessionService.state.value.isActive) FocusSessionService.end(completed = false)
        FocusSessionService.clearSummary()
        Database.resetForTest()
        SoundAversion.resetForTest()
    }

    @Test
    fun theSummaryKeepsTheTaskAndItsProtection() {
        FocusSessionService.start(
            "Essay", 25, tid = "t1", blockedProcesses = listOf("game.exe"),
            focusIntensity = "deep", requirePin = true
        )
        repeat(30) { FocusSessionService.countSecond() }
        FocusSessionService.end(completed = false)

        val summary = FocusSessionService.lastSummary.value!!
        assertEquals("t1", summary.taskId)
        assertEquals(listOf("game.exe"), summary.blockedProcesses)
        assertEquals("deep", summary.focusIntensity)
        assertTrue(summary.requirePin)
    }
}

/** The screens use the rules above. */
class TaskFlowWiringTest {
    private fun source(path: String) = File("src/main/kotlin/com/focusflow/$path").readText()

    @Test
    fun theFocusScreenLoadsTasksOneWay() {
        val screen = source("ui/screens/FocusScreen.kt")

        assertTrue("onClick  = { loadTask(task) }" in screen)
        assertFalse("preloadTask?.focusBlockedApps" in screen)
        assertTrue("onPreloadConsumed = { focusPreloadTask = null }" in source("App.kt"))
    }

    @Test
    fun theFinishDialogCanMarkDoneOrAddTime() {
        val screen = source("ui/screens/FocusScreen.kt")

        assertTrue("Database.completeTask(" in screen)
        assertTrue("listOf(15, 30, 45, 60)" in screen)
    }

    @Test
    fun theNewTaskDialogFocusesTheTitleSavesOnEnterAndSaysWhenItIsEmpty() {
        val dialog = source("ui/screens/TasksScreen.kt")
            .substringAfter("fun AddTaskDialog(").substringBefore("fun EditTaskDialog(")

        assertTrue("titleFocus.requestFocus()" in dialog)
        assertTrue("Key.Enter" in dialog)
        assertTrue("Give the task a name" in dialog)
    }
}

package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.data.DbInitResult
import com.focusflow.data.InitPolicy
import com.focusflow.data.NativeSqlite
import com.focusflow.data.NativeSqliteTestHooks
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/** What a person types or picks must be what the app then acts on. */
class TypedInputTest {
    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        Database.resetForTest()
        NativeSqlite.testHooksForTest = NativeSqliteTestHooks(
            candidates = emptyList(),
            defaultInitialize = { org.sqlite.SQLiteJDBCLoader.initialize() },
            cacheSuccessfulLoad = true
        )
        assertIs<DbInitResult.Ready>(
            Database.init(
                dbFile = tempDir.resolve("typed-input.db").toFile(),
                policy = InitPolicy(busyTimeoutMs = 50, maxAttempts = 1, backoffMs = emptyList(), totalDeadlineMs = 2_000),
                allowRecovery = false
            )
        )
    }

    @AfterEach
    fun tearDown() {
        Database.resetForTest()
    }

    @Test
    fun namesTypedOnSeparateLinesAreSeparateApps() {
        assertEquals(listOf("chrome.exe", "discord.exe"), parseTypedProcessNames("chrome.exe\ndiscord.exe\n"))
    }

    @Test
    fun aNameTypedWithoutExeStillMatchesTheRunningApp() {
        assertEquals(listOf("chrome.exe", "discord.exe"), parseTypedProcessNames(" Chrome , discord.EXE,, "))
    }

    @Test
    fun theQuickBlockBoxUsesTheSharedParser() {
        val screen = File("src/main/kotlin/com/focusflow/ui/screens/FocusScreen.kt").readText()
        assertTrue("parseTypedProcessNames(apps)" in screen)
    }

    @Test
    fun theFocusLengthIsSavedWithoutTouchingBreaks() {
        BreakEnforcer.saveSettings(work = 25, short = 7, long = 20, cycles = 3)
        BreakEnforcer.saveWorkMinutes(45)
        BreakEnforcer.loadSettings()
        val state = BreakEnforcer.state.value
        assertEquals(listOf(45, 7, 20, 3), listOf(state.workMinutes, state.shortBreakMinutes, state.longBreakMinutes, state.cyclesBeforeLongBreak))
        BreakEnforcer.saveSettings(work = 25, short = 5, long = 15, cycles = 4)
    }

    @Test
    fun theWelcomeScreensFocusLengthReachesTheTimer() {
        val onboarding = File("src/main/kotlin/com/focusflow/ui/components/OnboardingScreen.kt").readText()
        assertTrue("BreakEnforcer.saveWorkMinutes(focusDuration)" in onboarding)
    }
}

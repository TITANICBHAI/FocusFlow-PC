package com.focusflow.services

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach

/** Every sound can be silenced, and the choice holds after a restart. */
class SoundChoicesTest {
    private var started = 0

    @BeforeEach
    fun setUp() {
        SoundAversion.resetForTest()
        started = 0
        SoundAversion.launchSound = { started++ }
    }

    @AfterEach
    fun tearDown() = SoundAversion.resetForTest()

    private fun source(path: String) = File("src/main/kotlin/com/focusflow/$path").readText()

    private fun playTheThreeChimes() {
        SoundAversion.playSessionStart()
        SoundAversion.playBreakReminder()
        SoundAversion.playBlockAlert()
    }

    @Test
    fun noSoundStylesPlayNothing() {
        SoundAversion.workChimeStyle = ChimeStyle.NONE
        SoundAversion.breakChimeStyle = ChimeStyle.NONE
        SoundAversion.blockAlertStyle = ChimeStyle.NONE
        playTheThreeChimes()

        assertEquals(0, started)
    }

    @Test
    fun sessionEndAndProgressChimesCanBeSilenced() {
        SoundAversion.sessionEndEnabled = false
        SoundAversion.milestoneEnabled = false
        SoundAversion.playSessionEnd()
        SoundAversion.playMilestone()

        assertEquals(0, started)
    }

    @Test
    fun savedChoicesAreApplied() {
        val saved = mapOf(
            "sound_aversion" to "false",
            "sound_volume" to "0.3",
            "pomodoro_work_chime" to "NONE",
            "pomodoro_break_chime" to "DEEP",
            "aversion_sound_style" to "MINIMAL",
            "sound_session_end" to "false",
            "sound_milestone" to "false"
        )
        SoundAversion.loadSettings(saved::get)

        assertFalse(SoundAversion.isEnabled)
        assertEquals(0.3f, SoundAversion.volumeMultiplier)
        assertEquals(ChimeStyle.NONE, SoundAversion.workChimeStyle)
        assertEquals(ChimeStyle.DEEP, SoundAversion.breakChimeStyle)
        assertEquals(ChimeStyle.MINIMAL, SoundAversion.blockAlertStyle)
        assertFalse(SoundAversion.sessionEndEnabled)
        assertFalse(SoundAversion.milestoneEnabled)
    }

    @Test
    fun startUpAppliesTheSavedChoices() {
        assertTrue("SoundAversion.loadSettings(" in source("services/StartupBootstrap.kt"))
    }

    @Test
    fun aBreakStartsWithOnlyTheBreakChime() {
        val breakStarted = source("services/NotificationService.kt")
            .substringAfter("fun breakStarted(").substringBefore("fun breakEnded(")

        assertFalse("playSessionEnd" in breakStarted)
    }

    @Test
    fun theBlockDefenseSwitchTakesEffectAtOnce() {
        assertTrue("SoundAversion.isEnabled = newVal" in source("ui/screens/BlockDefenseScreen.kt"))
    }
}

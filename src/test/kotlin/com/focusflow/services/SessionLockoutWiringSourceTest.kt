package com.focusflow.services

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The screens must use the shared rules; these fail if a screen goes back to its own copy. */
class SessionLockoutWiringSourceTest {
    private fun source(path: String) = File("src/main/kotlin/com/focusflow/$path").readText()

    @Test
    fun focusScreenLeavesPinAndFocusModeToTheServices() {
        val text = source("ui/screens/FocusScreen.kt")
        assertFalse(text.contains("SessionPin.autoGenerate("))
        assertFalse(text.contains("SessionPin.clearForced("))
        assertFalse(text.contains("NuclearMode.enable("))
        assertFalse(text.contains("focusModeAutoEnabled"))
        assertTrue(text.split("FocusSessionService.start(").size == 2, "one start path for button and Ctrl+Enter")
    }

    @Test
    fun turningAlwaysOnOffFromTheFocusScreenNeedsTheGlobalPin() {
        assertTrue(source("ui/screens/FocusScreen.kt").contains("LooseningCoolOff.requestAlwaysOnOff()"))
    }

    @Test
    fun dashboardUsesTheSharedEndRules() {
        assertTrue(source("ui/screens/DashboardScreen.kt").contains("SessionEndRules.action("))
    }

    @Test
    fun theSessionPinSetupFieldIsSingleLine() {
        val dialog = source("ui/screens/SettingsScreen.kt").substringAfter("private fun PinDialog(").substringBefore("private fun SessionPinChangeDialog(")
        assertTrue(dialog.contains("singleLine"))
        assertTrue(dialog.contains("cleanTypedPin("))
    }
}

package com.focusflow.enforcement

import com.focusflow.data.Database
import com.focusflow.data.SettingsStore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach

/**
 * When FocusFlow crashes, the crash handler must release the machine (stop the monitor, remove the
 * firewall lock) but must NOT forget that the person had turned Nuclear Mode on. Before this,
 * safetyCleanup() called NuclearMode.disable(), which also wrote nuclear_mode=false to the database, so
 * a crash silently turned a protection off for good, without the Nuclear PIN or the cool-off.
 * Enforcement is switched off for these tests (enforcementRunsForTest): no real process or rule is touched.
 */
class NuclearModeCrashStopTest {
    private lateinit var store: MapSettingsStore

    @BeforeEach
    fun setUp() {
        Database.resetForTest()
        store = MapSettingsStore()
        Database.settingsStoreForTest = store
        NuclearMode.resetForTest()
        NuclearMode.enforcementRunsForTest = false
    }

    @AfterEach
    fun tearDown() {
        NuclearMode.resetForTest()
        Database.resetForTest()
    }

    private fun settle() = NuclearMode.awaitCleanup(2_000)

    @Test
    fun aCrashStopsEnforcementButKeepsTheRememberedNuclearSetting() {
        NuclearMode.enable(silent = true)
        settle()
        assertEquals("true", store.values["nuclear_mode"])

        NuclearMode.stopForCrash()
        settle()

        assertFalse(NuclearMode.isActive, "enforcement must be released so the PC is usable after a crash")
        assertEquals("true", store.values["nuclear_mode"], "the remembered setting must survive a crash")
    }

    @Test
    fun aLaterSettingsWriteCannotOverwriteTheRememberedSettingAfterACrashStop() {
        NuclearMode.enable(silent = true)
        settle()

        NuclearMode.stopForCrash()
        // Anything that persists the hold afterwards (for example another change) must not write "false".
        NuclearMode.disable(silent = true)
        settle()

        assertEquals("true", store.values["nuclear_mode"])
    }

    @Test
    fun aCrashAlsoDropsAFocusLauncherSessionHold() {
        NuclearMode.acquireSessionHold()

        NuclearMode.stopForCrash()
        settle()

        assertFalse(NuclearMode.sessionHeld)
        assertFalse(NuclearMode.isActive)
        assertEquals(null, store.values["nuclear_mode"], "a session hold is never remembered")
    }

    @Test
    fun theCrashCleanupNoLongerCallsTheForgettingDisable() {
        val source = File("src/main/kotlin/com/focusflow/services/CrashReporter.kt").readText()
        val start = source.indexOf("private fun safetyCleanup()")
        // Slice up to the next section; do not rely on line endings (the Windows checkout uses CRLF).
        val end = source.indexOf("Public utilities", start)
        assertTrue(start in 0 until end, "could not locate safetyCleanup()")
        val body = source.substring(start, end)
        assertFalse("NuclearMode.disable(" in body, "safetyCleanup must not forget the person's Nuclear Mode setting")
        assertTrue("NuclearMode.stopForCrash()" in body)
    }

    private class MapSettingsStore : SettingsStore {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun readSetting(key: String): Database.SettingRead =
            values[key]?.let { Database.SettingRead.Present(it) } ?: Database.SettingRead.Absent
        override fun writeSetting(key: String, value: String): Database.SettingWrite {
            values[key] = value
            return Database.SettingWrite.Ok
        }
        override fun writeSettings(pairs: Map<String, String>): Database.SettingWrite {
            values.putAll(pairs)
            return Database.SettingWrite.Ok
        }
    }
}

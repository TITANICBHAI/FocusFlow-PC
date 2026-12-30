package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.data.DbInitResult
import com.focusflow.data.InitPolicy
import com.focusflow.data.NativeSqlite
import com.focusflow.data.NativeSqliteTestHooks
import com.focusflow.data.SettingsStore
import com.focusflow.data.models.NetworkCutoffRule
import com.focusflow.data.models.NetworkRuleMode
import com.focusflow.data.models.Task
import com.focusflow.enforcement.KillSwitchService
import java.io.File
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

private class MemorySettings : SettingsStore {
    val values = mutableMapOf<String, String>()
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

/** The daily emergency break refills each day, also while the app stays open. */
class EmergencyBreakNewDayTest {
    private val store = MemorySettings()
    private val monday: LocalDate = LocalDate.of(2026, 3, 2)

    @BeforeEach
    fun setUp() {
        Database.resetForTest()
        KillSwitchService.resetForTest()
        Database.settingsStoreForTest = store
        KillSwitchService.today = { monday }
        store.values["killswitch_reset_date"] = monday.toString()
    }

    @AfterEach
    fun tearDown() {
        KillSwitchService.deactivate()
        KillSwitchService.resetForTest()
        Database.resetForTest()
    }

    @Test
    fun aSpentBudgetIsFullAgainTheNextDay() {
        store.values["killswitch_remaining_today"] = "0"
        assertTrue(KillSwitchService.loadFromDb())
        assertFalse(KillSwitchService.activate())

        KillSwitchService.today = { monday.plusDays(1) }
        KillSwitchService.rollOverIfNewDay()

        assertEquals(KillSwitchService.DAILY_BUDGET_SECONDS, KillSwitchService.remainingSecondsToday.value)
        assertTrue(KillSwitchService.activate())
    }

    @Test
    fun startingABreakOnANewDayUsesThatDaysFullBudget() {
        store.values["killswitch_remaining_today"] = "10"
        assertTrue(KillSwitchService.loadFromDb())

        KillSwitchService.today = { monday.plusDays(1) }
        assertTrue(KillSwitchService.activate())
        KillSwitchService.deactivate()

        assertEquals(monday.plusDays(1).toString(), store.values["killswitch_reset_date"])
        assertEquals(KillSwitchService.DAILY_BUDGET_SECONDS.toString(), store.values["killswitch_remaining_today"])
    }
}

/** What is typed as a website, and what stays blocked after a restart. */
class WebsiteBlockingTest {
    @TempDir
    lateinit var tempDir: Path
    private lateinit var hosts: File

    @BeforeEach
    fun setUp() {
        HostsBlocker.resetForTest()
        hosts = tempDir.resolve("hosts").toFile().apply { writeText("127.0.0.1 localhost\n") }
        HostsBlocker.hostsFileForTest = hosts
    }

    @AfterEach
    fun tearDown() = HostsBlocker.resetForTest()

    @Test
    fun aPastedAddressBecomesItsDomain() {
        assertEquals("youtube.com", parseTypedDomain("https://www.YouTube.com/watch?v=1"))
        assertEquals("youtube.com", parseTypedDomain(" youtube.com/ "))
        assertEquals("reddit.com", parseTypedDomain("*.reddit.com"))
        assertEquals("app.slack.com", parseTypedDomain("http://user@app.slack.com:443/x#y"))
        assertEquals("xn--bcher-kva.de", parseTypedDomain("bücher.de"))
    }

    @Test
    fun textThatIsNotAWebAddressIsRefused() {
        for (bad in listOf("", "youtube", "two words.com", "a.com\n127.0.0.1 b.com", "10.0.0.1", "https://")) {
            assertNull(parseTypedDomain(bad), "accepted: $bad")
        }
    }

    @Test
    fun savedRulesThatAreOnAreBlockedAgain() {
        fun rule(pattern: String, mode: NetworkRuleMode, enabled: Boolean) =
            NetworkCutoffRule(id = pattern, pattern = pattern, mode = mode, targetProcess = null, targetDisplayName = null, enabled = enabled)

        HostsBlocker.restoreSavedRules(
            listOf(
                rule("https://youtube.com/", NetworkRuleMode.DOMAIN, true),
                rule("reddit.com", NetworkRuleMode.DOMAIN, false),
                rule("casino.com", NetworkRuleMode.KEYWORD, true)
            )
        )

        val written = hosts.readText()
        assertTrue("127.0.0.1  youtube.com  # FocusFlow" in written, written)
        assertTrue("::1  www.youtube.com  # FocusFlow" in written, written)
        assertFalse("reddit" in written)
        assertFalse("casino" in written)
    }

    @Test
    fun sitesStartingWithAppOrMAreStillSeenAsBlocked() {
        hosts.writeText(
            listOf("app.slack.com", "m.facebook.com", "news.com").flatMap { root ->
                listOf("", "www.", "m.", "mobile.", "app.").map { "127.0.0.1  $it$root  # FocusFlow" }
            }.joinToString("\n", postfix = "\n")
        )

        assertEquals(setOf("app.slack.com", "m.facebook.com", "news.com"), HostsBlocker.getBlockedDomains().toSet())
    }

    @Test
    fun theScreenAndStartUpUseTheseRules() {
        val screen = File("src/main/kotlin/com/focusflow/ui/screens/VpnNetworkScreen.kt").readText()
        val startup = File("src/main/kotlin/com/focusflow/services/StartupBootstrap.kt").readText()
        assertTrue("parseTypedDomain(newPattern)" in screen)
        assertTrue("HostsBlocker.restoreSavedRules(" in startup)
        assertTrue("NetworkBlocker.requestRule(it, FirewallOwner.USER)" in startup)
    }
}

/** Finished sessions, typed task times and dates, and reminders. */
class SessionAndTaskTest {
    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        Database.resetForTest()
        TaskAlarmService.resetForTest()
        NativeSqlite.testHooksForTest = NativeSqliteTestHooks(
            candidates = emptyList(),
            defaultInitialize = { org.sqlite.SQLiteJDBCLoader.initialize() },
            cacheSuccessfulLoad = true
        )
        assertIs<DbInitResult.Ready>(
            Database.init(
                dbFile = tempDir.resolve("hunt.db").toFile(),
                policy = InitPolicy(busyTimeoutMs = 50, maxAttempts = 1, backoffMs = emptyList(), totalDeadlineMs = 2_000),
                allowRecovery = false
            )
        )
    }

    @AfterEach
    fun tearDown() {
        if (FocusSessionService.state.value.isActive) FocusSessionService.end(completed = false)
        TaskAlarmService.resetForTest()
        Database.resetForTest()
    }

    @Test
    fun aFinishedSessionIsRecordedWithItsFullLength() {
        FocusSessionService.start("full-minute", 1)
        repeat(60) { if (FocusSessionService.countSecond()) FocusSessionService.end(completed = true) }

        val summary = FocusSessionService.lastSummary.value
        assertEquals("full-minute" to 1, summary?.taskName to summary?.actualMinutes)
    }

    @Test
    fun typedTimesAreStoredAsHoursAndMinutes() {
        val expected = mapOf(
            "9:00" to "09:00", "09:00" to "09:00", "21:05" to "21:05", "9pm" to "21:00",
            "9:30 PM" to "21:30", "12am" to "00:00", "12 pm" to "12:00"
        )
        assertEquals(expected, expected.keys.associateWith { normalizeTaskTime(it) })
        for (bad in listOf("9", "25:00", "9:70", "13pm", "soon", "")) {
            assertNull(normalizeTaskTime(bad), "accepted: $bad")
        }
    }

    @Test
    fun aDateWithoutLeadingZerosIsUnderstood() {
        assertEquals(LocalDate.of(2026, 1, 5), parseTaskDate("2026-1-5"))
        assertEquals(LocalDate.of(2026, 1, 5), parseTaskDate("2026/01/05"))
        assertNull(parseTaskDate("29/12/2026"))
        assertNull(parseTaskDate("2026-02-30"))
    }

    @Test
    fun theTaskWindowsRefuseWhatTheyCannotUnderstand() {
        val screen = File("src/main/kotlin/com/focusflow/ui/screens/TasksScreen.kt").readText()
        assertTrue("normalizeTaskTime(" in screen)
        assertTrue("parseTaskDate(" in screen)
        assertFalse("catch (_: Exception) { LocalDate.now() }" in screen)
    }

    @Test
    fun aTaskSavedWithAOneDigitHourStillReminds() {
        val rung = mutableListOf<String>()
        val nine = LocalDate.now().atTime(9, 0)
        TaskAlarmService.ringDue(listOf(Task(id = "a", title = "Stand up", scheduledTime = "9:00")), nine) { title, _ -> rung += title }

        assertEquals(listOf("Task due: Stand up"), rung)
    }

    @Test
    fun aTaskMovedLaterTheSameDayRemindsAgain() {
        val rung = mutableListOf<String>()
        val task = Task(id = "b", title = "Review", scheduledTime = "09:00")
        val today = LocalDate.now()
        TaskAlarmService.ringDue(listOf(task), today.atTime(9, 0)) { title, _ -> rung += title }
        TaskAlarmService.ringDue(listOf(task), today.atTime(9, 0, 30)) { title, _ -> rung += title }
        TaskAlarmService.ringDue(listOf(task.copy(scheduledTime = "11:00")), today.atTime(11, 0)) { title, _ -> rung += title }

        assertEquals(listOf("Task due: Review", "Task due: Review"), rung)
    }
}

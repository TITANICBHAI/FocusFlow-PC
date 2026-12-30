package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.data.DbInitResult
import com.focusflow.data.InitPolicy
import com.focusflow.data.NativeSqlite
import com.focusflow.data.NativeSqliteTestHooks
import com.focusflow.data.models.FocusSession
import com.focusflow.enforcement.ProcessMonitor
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/** A user's review: "Pin/Password doesn't work ... you will be locked in the session". */
class SessionPinLifecycleTest {
    @TempDir
    lateinit var tempDir: Path

    private val own = "my own-password"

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
                dbFile = tempDir.resolve("session-pin.db").toFile(),
                policy = InitPolicy(busyTimeoutMs = 50, maxAttempts = 1, backoffMs = emptyList(), totalDeadlineMs = 2_000),
                allowRecovery = false
            )
        )
    }

    @AfterEach
    fun tearDown() {
        FocusModeExtras.nuclear = null
        ProcessMonitor.alwaysOnEnabled = false
        Database.resetForTest()
    }

    // ── The user's own PIN ───────────────────────────────────────────────────

    @Test
    fun ownPinStillWorksAfterStartingASessionThatRequiresAPin() {
        SessionPin.set(own)
        assertEquals(SessionStartPin.OwnPin, SessionPin.prepareForSession(requirePin = true))
        assertEquals(PinVerificationResult.ACCEPTED, SessionPin.verifyResult(own))
    }

    @Test
    fun ownPinIsNotErasedByStartingASessionWithoutRequirePin() {
        SessionPin.set(own)
        assertEquals(SessionStartPin.OwnPin, SessionPin.prepareForSession(requirePin = false))
        assertEquals(PinState.SET, SessionPin.state())
        assertEquals(PinVerificationResult.ACCEPTED, SessionPin.verifyResult(own))
    }

    @Test
    fun ownPinIsKeptWhenASessionEnds() {
        SessionPin.set(own)
        SessionPin.discardOneTime()
        assertEquals(PinVerificationResult.ACCEPTED, SessionPin.verifyResult(own))
    }

    // ── One-time PINs ────────────────────────────────────────────────────────

    @Test
    fun oneTimePinIsDiscardedAfterTheSession() {
        assertIs<SessionStartPin.OneTime>(SessionPin.prepareForSession(requirePin = true))
        SessionPin.discardOneTime()
        assertEquals(PinState.NOT_SET, SessionPin.state())
    }

    @Test
    fun aLeftoverHashFromAnOlderVersionIsNotTreatedAsTheUsersOwnPin() {
        // v2.0.8 left the random PIN of a finished session stored, with nothing to say whose it was.
        Database.writeSetting("session_pin_hash", sha256("LeftoverRandomPin1234"))
        assertEquals(SessionStartPin.None, SessionPin.prepareForSession(requirePin = false))
        assertEquals(PinState.NOT_SET, SessionPin.state())
    }

    @Test
    fun aLateDiscardDoesNotRemoveTheNextSessionsPin() {
        SessionPin.autoGenerate()
        val finished = SessionPin.currentGeneration()
        val next = SessionPin.autoGenerate()
        SessionPin.discardOneTime(finished)
        assertEquals(PinVerificationResult.ACCEPTED, SessionPin.verifyResult(next))
    }

    @Test
    fun endingASessionRemovesItsOneTimePin() {
        assertIs<SessionStartPin.OneTime>(SessionPin.prepareForSession(requirePin = true))
        FocusSessionService.start("lifecycle", 25)
        FocusSessionService.end(completed = false)
        val deadline = System.currentTimeMillis() + 10_000
        while (SessionPin.state() != PinState.NOT_SET && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(PinState.NOT_SET, SessionPin.state())
    }

    // ── Focus Launcher ───────────────────────────────────────────────────────

    @Test
    fun launcherAcceptsTheUsersOwnPin() {
        SessionPin.set(own)
        try {
            assertNull(FocusLauncherService.preparePin(), "no one-time code when the user has a PIN")
            assertTrue(FocusLauncherService.verifyPin(own))
            assertFalse(FocusLauncherService.verifyPin("something else"))
        } finally {
            FocusLauncherService.discardPreparedPin()
        }
    }

    @Test
    fun launcherOneTimeCodeMayBeTypedInGroups() {
        try {
            val code = checkNotNull(FocusLauncherService.preparePin())
            assertTrue(FocusLauncherService.verifyPin(code.chunked(4).joinToString(" ")))
        } finally {
            FocusLauncherService.discardPreparedPin()
        }
    }

    // ── Typed PINs ───────────────────────────────────────────────────────────

    @Test
    fun enterAndTabNeverBecomePartOfAPin() {
        assertEquals("pass word-1", PinPolicy.cleanTypedPin("pass word-1\n\t\r"))
    }

    // ── Ending a session ─────────────────────────────────────────────────────

    @Test
    fun lockUntilTimerBeatsThePin() {
        assertEquals(SessionEndRules.Action.LOCKED, SessionEndRules.action(lockUntilTimer = true, pinSet = true))
        assertEquals(SessionEndRules.Action.LOCKED, SessionEndRules.action(lockUntilTimer = true, pinSet = false))
        assertEquals(SessionEndRules.Action.ASK_PIN, SessionEndRules.action(lockUntilTimer = false, pinSet = true))
        assertEquals(SessionEndRules.Action.END, SessionEndRules.action(lockUntilTimer = false, pinSet = false))
    }

    // ── What Focus Mode switches on for a session ────────────────────────────

    @Test
    fun alwaysOnSwitchedOnForASessionIsSwitchedOffAfterIt() {
        FocusModeExtras.apply("deep")
        assertEquals("true", Database.getSetting("always_on_enforcement"))
        FocusModeExtras.release()
        assertEquals("false", Database.getSetting("always_on_enforcement"))
        assertFalse(ProcessMonitor.alwaysOnEnabled)
    }

    @Test
    fun alwaysOnTheUserHadOnStaysOn() {
        Database.setSetting("always_on_enforcement", "true")
        ProcessMonitor.alwaysOnEnabled = true
        FocusModeExtras.apply("deep")
        FocusModeExtras.release()
        assertEquals("true", Database.getSetting("always_on_enforcement"))
    }

    @Test
    fun nuclearModeSwitchedOnForASessionIsSwitchedOffAfterIt() {
        val fake = object : NuclearSwitch {
            var on = false
            override fun isOn() = on
            override fun enable() { on = true }
            override fun disable() { on = false }
        }
        FocusModeExtras.nuclear = fake
        FocusModeExtras.apply("nuclear")
        assertTrue(fake.on)
        FocusModeExtras.release()
        assertFalse(fake.on)
    }

    // ── Sessions cut short by a crash or power cut ───────────────────────────

    @Test
    fun aCrashedSessionStopsBlockingQuitAndUninstallOnceItsTimeIsUp() {
        val now = LocalDateTime.now()
        Database.insertSession(row("over", now.minusMinutes(40)))
        val left = InterruptedSessionCleanup.closeExpired(setOf("over"), now)
        assertEquals(emptySet(), left)
        assertFalse(Database.hasUnfinishedFocusSession(now))
    }

    @Test
    fun aCrashedSessionStillCountsUntilItsPlannedEnd() {
        val now = LocalDateTime.now()
        Database.insertSession(row("running", now.minusMinutes(5)))
        assertEquals(setOf("running"), InterruptedSessionCleanup.closeExpired(setOf("running"), now))
        assertTrue(Database.hasUnfinishedFocusSession(now))
    }

    private fun row(id: String, start: LocalDateTime) = FocusSession(
        id = id, taskId = null, taskName = "t", startTime = start, endTime = null,
        plannedMinutes = 25, actualMinutes = 0, completed = false, interrupted = false
    )

    private fun sha256(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

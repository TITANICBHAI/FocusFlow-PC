package com.focusflow.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/**
 * v2.0.7 diagnosis, F3 (`Database.busy` "locked after 0 attempts and 102436ms") and F2
 * (`DatabaseUnavailableException ... unavailable: Ready`).
 *
 * F3: the 35 s startup deadline started before the native-library load and the sidecar snapshot,
 * so a slow pre-open phase used up the whole budget and no open attempt was ever made. The result
 * was reported as "locked" although SQLite never touched the file.
 *
 * F2: Database.close() left lastInitResult at Ready, so a screen reading after the app closed the
 * database got a message that said the database was both unavailable and Ready.
 */
class DatabaseStartupLifecycleTest {

    @TempDir
    lateinit var tempDir: Path

    private var previousUserHome: String? = null
    private var previousTelemetry: String? = null

    @BeforeEach
    fun isolateProfileAndNativeBootstrap() {
        Database.resetForTest()
        previousUserHome = System.getProperty("user.home")
        previousTelemetry = System.getProperty("focusflow.telemetry")
        val profileHome = tempDir.resolve("profile-home")
        Files.createDirectories(profileHome)
        System.setProperty("user.home", profileHome.toString())
        System.setProperty("focusflow.telemetry", "off")
        NativeSqlite.testHooksForTest = NativeSqliteTestHooks(
            candidates = emptyList(),
            defaultInitialize = { org.sqlite.SQLiteJDBCLoader.initialize() },
            cacheSuccessfulLoad = true
        )
    }

    @AfterEach
    fun restoreProfileProperties() {
        Database.preOpenHookForTest = null
        Database.resetForTest()
        restoreProperty("user.home", previousUserHome)
        restoreProperty("focusflow.telemetry", previousTelemetry)
    }

    // ── F3: the open budget must not be spent before the first open attempt ────────

    @Test
    fun aSlowPreOpenPhaseDoesNotUseUpTheOpenBudget() {
        val dbFile = tempDir.resolve("slow-pre-open.db").toFile()
        // Stands in for a slow native-library load or a slow sidecar snapshot (antivirus, huge WAL).
        Database.preOpenHookForTest = { Thread.sleep(600) }

        val result = Database.init(
            dbFile = dbFile,
            policy = InitPolicy(
                busyTimeoutMs = 200,
                maxAttempts = 1,
                backoffMs = emptyList(),
                totalDeadlineMs = 300
            ),
            allowRecovery = false
        )

        assertIs<DbInitResult.Ready>(
            result,
            "the 300 ms open budget was spent in the pre-open phase, so SQLite was never asked to open the file"
        )
        assertTrue(Database.isReady)
    }

    @Test
    fun aRealLockStillReportsBusyAndAlwaysMakesAtLeastOneAttempt() {
        val dbFile = tempDir.resolve("locked-after-slow-pre-open.db").toFile()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { holder ->
            holder.createStatement().use { it.execute("PRAGMA journal_mode=DELETE") }
            holder.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            Database.preOpenHookForTest = { Thread.sleep(400) }
            try {
                val result = Database.init(
                    dbFile = dbFile,
                    policy = InitPolicy(
                        busyTimeoutMs = 20,
                        maxAttempts = 2,
                        backoffMs = listOf(0),
                        totalDeadlineMs = 300
                    ),
                    allowRecovery = false
                )

                val busy = assertIs<DbInitResult.Busy>(result)
                assertTrue(busy.attempts >= 1, "Busy with 0 attempts means nothing was ever locked")
            } finally {
                holder.createStatement().use { it.execute("ROLLBACK") }
            }
        }
    }

    @Test
    fun phaseTimingsOfTheLastStartupAreRecordedForTelemetry() {
        val dbFile = tempDir.resolve("phases.db").toFile()
        Database.preOpenHookForTest = { Thread.sleep(50) }

        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        val summary = Database.lastStartupPhaseSummary
        assertTrue("native=" in summary && "snapshot=" in summary && "open=" in summary, summary)
    }

    // ── Telemetry detail (v2.0.8): enough facts per startup bug, no private data ───────

    @Test
    fun startupRecordsSizesOfDatabaseAndSidecarsButNoPaths() {
        val dbFile = tempDir.resolve("sizes.db").toFile()

        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        val files = Database.lastStartupFileSummary
        assertTrue(Regex("""db=\d+KB wal=\d+KB shm=\d+KB""").matches(files), files)
        assertFalse(tempDir.toString() in files, "file summary must not contain a path: $files")
    }

    @Test
    fun slowStartupNoteIsOnlyProducedWhenPreOpenWasSlow() {
        val dbFile = tempDir.resolve("slow.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        assertEquals(null, Database.slowStartupNote(thresholdMs = 3_600_000L))
        val note = assertNotNull(Database.slowStartupNote(thresholdMs = 0L))
        assertTrue("native=" in note && "db=" in note, note)
    }

    @Test
    fun slowStartupNoteAlsoCoversAStartThatWasSlowOnlyWhileOpeningTheDatabase() {
        val dbFile = tempDir.resolve("slow-open.db").toFile()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { holder ->
            holder.createStatement().use { it.execute("PRAGMA journal_mode=DELETE") }
            holder.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            // Another process holds the database for 1.5 s: the open waits, the pre-open phase does not.
            val release = Thread {
                Thread.sleep(1_500)
                runCatching { holder.createStatement().use { it.execute("ROLLBACK") } }
            }.also { it.start() }
            try {
                val result = Database.init(
                    dbFile = dbFile,
                    // Waits either inside SQLite (busy timeout) or between attempts: both end after the hold.
                    policy = InitPolicy(
                        busyTimeoutMs = 5_000,
                        maxAttempts = 20,
                        backoffMs = List(19) { 200L },
                        totalDeadlineMs = 20_000
                    ),
                    allowRecovery = false
                )
                assertIs<DbInitResult.Ready>(result)
            } finally {
                release.join()
            }
        }

        // v2.0.8 looked only at the pre-open phase (native load + snapshot), so a start that spent
        // its seconds opening the database was never reported.
        assertNotNull(
            Database.slowStartupNote(thresholdMs = 1_000L),
            "a start that waited 1.5 s to open the database was not reported: ${Database.lastStartupPhaseSummary}"
        )
        assertEquals(null, Database.slowStartupNote(thresholdMs = 60_000L))
    }

    @Test
    fun slowStartupNoteNamesTheNativeSubStepsBeforeTheFileSizes() {
        val dbFile = tempDir.resolve("slow-native.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        val note = assertNotNull(Database.slowStartupNote(thresholdMs = 0L))

        // CrashReporter keeps the first 240 characters: the new sub-step timings must come before
        // the file sizes, which are the part that is cut when a report is long.
        assertTrue("Native: log=" in note, note)
        assertTrue(note.indexOf("Native:") < note.indexOf("Files:"), note)
        assertTrue(note.take(240).contains("Native: log="), note)
    }

    @Test
    fun busyReportKeepsPhasesAndFilesInsideTheTelemetryContextLimit() {
        val message = startupBusyMessage(
            attempts = 0,
            waitedMs = 123_456L,
            phases = "native=123456ms snapshot=123456ms preOpen=246912ms open=123456ms",
            files = "db=188KB wal=292KB shm=32KB"
        )

        // CrashReporter keeps only the first 240 characters of the context.
        val sent = message.take(240)
        assertTrue("Phases: native=" in sent && "open=123456ms" in sent, sent)
        assertTrue("Files: db=188KB wal=292KB shm=32KB" in sent, sent)
    }

    @Test
    fun busyReportSaysNothingWasLockedWhenNoAttemptWasMade() {
        val message = startupBusyMessage(0, 40_083L, "", "")

        assertTrue("before the first open attempt" in message, message)
        assertTrue("nothing was locked" in message, message)
        assertTrue("Phases: n/a" in message, message)
    }

    // ── v2.0.9: the slow-start report says how many tries opening the database took ─────────

    @Test
    fun slowStartupNoteSaysHowManyTriesOpeningTheDatabaseTook() {
        val dbFile = tempDir.resolve("tries.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        val note = assertNotNull(Database.slowStartupNote(thresholdMs = 0L))

        assertTrue("Open tries: 1." in note, note)
    }

    @Test
    fun slowStartupNoteCountsTheRetriesOfAStartThatHadToWaitForALock() {
        val dbFile = tempDir.resolve("tries-retry.db").toFile()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { holder ->
            holder.createStatement().use { it.execute("PRAGMA journal_mode=DELETE") }
            holder.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            val release = Thread {
                Thread.sleep(1_500)
                runCatching { holder.createStatement().use { it.execute("ROLLBACK") } }
            }.also { it.start() }
            try {
                val result = Database.init(
                    dbFile = dbFile,
                    // Short busy waits and short pauses, so the start has to try again several times.
                    policy = InitPolicy(
                        busyTimeoutMs = 100,
                        maxAttempts = 30,
                        backoffMs = List(29) { 150L },
                        totalDeadlineMs = 20_000
                    ),
                    allowRecovery = false
                )
                assertIs<DbInitResult.Ready>(result)
            } finally {
                release.join()
            }
        }

        val note = assertNotNull(Database.slowStartupNote(thresholdMs = 0L))
        val tries = assertNotNull(
            Regex("""Open tries: (\d+)\.""").find(note)?.groupValues?.get(1)?.toInt(),
            "the note does not say how many tries were needed: $note"
        )
        assertTrue(tries >= 2, "a start that had to wait for a lock needed more than one try: $note")
    }

    @Test
    fun theOpenTriesComeAfterTheNativeStepsAndBeforeTheFileSizesInsideTheTelemetryLimit() {
        val dbFile = tempDir.resolve("tries-order.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        val note = assertNotNull(Database.slowStartupNote(thresholdMs = 0L))

        assertTrue(note.indexOf("Native:") < note.indexOf("Open tries:"), note)
        assertTrue(note.indexOf("Open tries:") < note.indexOf("Files:"), note)
        assertTrue("Open tries: 1." in note.take(240), "CrashReporter keeps only the first 240 characters: $note")
    }

    // ── v2.0.9: a lock held by someone else must not make FocusFlow touch the holder's files ──

    @Test
    fun aDatabaseHeldByAnotherCopyStaysBusyAndItsWalIsNotReplacedByAnOlderSnapshot() {
        val dbFile = tempDir.resolve("busy-keeps-wal.db").toFile()
        val walFile = java.io.File(dbFile.path + "-wal")
        val marker = "written-while-focusflow-was-starting".toByteArray()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { holder ->
            holder.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
            holder.createStatement().use { it.execute("CREATE TABLE held(x INTEGER)") }
            holder.createStatement().use { it.execute("INSERT INTO held VALUES (1)") }
            assertTrue(walFile.exists(), "the holder's WAL must exist for this test to mean anything")
            // The other copy starts writing only AFTER FocusFlow has taken its startup snapshot (the
            // hook runs right after the snapshot), so its WAL changes while FocusFlow is trying to open.
            Database.preOpenHookForTest = {
                holder.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                Files.write(walFile.toPath(), marker, StandardOpenOption.APPEND)
            }
            try {
                val result = Database.init(
                    dbFile = dbFile,
                    policy = InitPolicy(
                        busyTimeoutMs = 50,
                        maxAttempts = 1,
                        backoffMs = emptyList(),
                        totalDeadlineMs = 500
                    ),
                    allowRecovery = false
                )

                assertIs<DbInitResult.Busy>(
                    result,
                    "a lock held by another copy must stay a plain Busy that is retried by itself: $result"
                )
                assertTrue(
                    walFile.readBytes().takeLast(marker.size) == marker.toList(),
                    "the holder's WAL was replaced by FocusFlow's older copy of it"
                )
                val leftovers = dbFile.parentFile.list().orEmpty().filter { ".startup_" in it }
                assertEquals(emptyList(), leftovers, "FocusFlow's own startup snapshots must be removed")
            } finally {
                runCatching { holder.createStatement().use { it.execute("ROLLBACK") } }
            }
        }
    }

    @Test
    fun aCopyThatIsSavingAtThatMomentDoesNotMakeStartupFailBecauseItsFilesCannotBeCopied() {
        // Found by this test suite on Windows (CI), not seen in a user report: while another copy is
        // inside a write, its -shm file is locked and cannot be copied ("another process has locked a
        // portion of the file"). v2.0.8 turned that into a hard "Database unavailable" error that
        // needs a manual Retry, although the other copy is done a moment later.
        val dbFile = tempDir.resolve("busy-at-snapshot.db").toFile()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { holder ->
            holder.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
            holder.createStatement().use { it.execute("CREATE TABLE held(x INTEGER)") }
            holder.createStatement().use { it.execute("INSERT INTO held VALUES (1)") }
            assertTrue(
                java.io.File(dbFile.path + "-shm").exists(),
                "the holder's shared-memory file must exist for this test to mean anything"
            )
            holder.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            val release = Thread {
                Thread.sleep(500)
                runCatching { holder.createStatement().use { it.execute("ROLLBACK") } }
            }.also { it.start() }
            try {
                val result = Database.init(
                    dbFile = dbFile,
                    policy = InitPolicy(
                        busyTimeoutMs = 2_000,
                        maxAttempts = 3,
                        backoffMs = listOf(100L, 100L),
                        totalDeadlineMs = 10_000
                    ),
                    allowRecovery = false
                )

                assertIs<DbInitResult.Ready>(
                    result,
                    "a write that ends half a second later must be waited for, not reported as a failure: $result"
                )
                val leftovers = dbFile.parentFile.list().orEmpty().filter { ".startup_" in it }
                assertEquals(emptyList(), leftovers, "FocusFlow's own startup snapshots must be removed")
            } finally {
                release.join()
            }
        }
    }

    // ── F2: a closed database must say it is closed ─────────────────────────────────

    @Test
    fun readingAfterCloseReportsAClosedDatabaseNotReady() {
        val dbFile = tempDir.resolve("closed.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))
        Database.close()

        val failure = assertNotNull(runCatching { Database.getBlockSchedules() }.exceptionOrNull())
        val unavailable = assertIs<DatabaseUnavailableException>(failure)
        assertTrue(unavailable.closed)
        assertFalse(
            "unavailable: Ready" in unavailable.message.orEmpty(),
            "a closed database must not claim to be Ready: ${unavailable.message}"
        )
        assertTrue("closed" in unavailable.message.orEmpty().lowercase(), unavailable.message)
    }

    @Test
    fun aDatabaseThatWasNeverOpenedIsNotReportedAsClosed() {
        val failure = assertNotNull(runCatching { Database.getBlockSchedules() }.exceptionOrNull())
        val unavailable = assertIs<DatabaseUnavailableException>(failure)
        assertFalse(unavailable.closed)
    }

    @Test
    fun settingReadsAfterCloseCarryTheClosedFlag() {
        val dbFile = tempDir.resolve("closed-settings.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))
        Database.close()

        val read = assertIs<Database.SettingRead.Unreadable>(Database.readSetting("always_on_enforcement"))
        assertTrue(assertIs<DatabaseUnavailableException>(read.cause).closed)
    }

    @Test
    fun reopeningAfterCloseClearsTheClosedState() {
        val dbFile = tempDir.resolve("reopen.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))
        Database.close()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))

        assertEquals(emptyList(), Database.getBlockSchedules())
    }

    // ── Test hygiene: a reset must not leave the profile folder's log file open (Windows CI) ──

    @Test
    fun resetForTestReleasesTheSqliteJdbcLogFile() {
        val dbFile = tempDir.resolve("log-release.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))
        val dataDir = tempDir.resolve("profile-home").resolve(".focusflow")
        val lockBefore = Files.list(dataDir).use { files -> files.anyMatch { it.fileName.toString().endsWith(".lck") } }
        assertTrue(lockBefore, "precondition: the JUL FileHandler holds sqlite-jdbc-0.log.lck while open")

        Database.resetForTest()

        val lockAfter = Files.list(dataDir).use { files -> files.anyMatch { it.fileName.toString().endsWith(".lck") } }
        assertFalse(lockAfter, "the log file handler is still open; Windows cannot delete the profile folder")
    }

    private fun restoreProperty(name: String, value: String?) {
        if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }
}

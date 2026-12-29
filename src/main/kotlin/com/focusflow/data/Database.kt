package com.focusflow.data

import com.focusflow.AppPaths
import com.focusflow.data.models.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.sqlite.SQLiteDataSource
import java.sql.Connection
import java.sql.SQLException
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException

sealed interface DbInitResult {
    data object Ready : DbInitResult
    data class Busy(
        val cause: SQLException,
        val attempts: Int,
        val waitedMs: Long
    ) : DbInitResult
    data class Failed(
        val cause: Throwable,
        val untouchedPath: File
    ) : DbInitResult
}

sealed interface DbStartupState {
    data object NotStarted : DbStartupState
    data class Opening(val attempt: Int, val elapsedMs: Long) : DbStartupState
    data class Busy(val attempts: Int, val waitedMs: Long, val cause: SQLException) : DbStartupState
    data class Failed(val cause: Throwable, val untouchedPath: File) : DbStartupState
    data object Ready : DbStartupState
}

data class InitPolicy(
    val busyTimeoutMs: Int = 10_000,
    val maxAttempts: Int = 3,
    val backoffMs: List<Long> = listOf(1_000, 2_000),
    val totalDeadlineMs: Long = 35_000
) {
    init {
        require(busyTimeoutMs >= 0)
        require(maxAttempts >= 1)
        require(backoffMs.all { it >= 0 })
        require(totalDeadlineMs > 0)
    }

    companion object {
        val Default = InitPolicy()
    }
}

enum class SqliteFailureKind {
    BUSY, LOCKED, CORRUPT, NOTADB, IOERR, CANTOPEN, FULL, OTHER
}

internal fun classifySqliteFailure(failure: SQLException): SqliteFailureKind {
    return when (failure.errorCode and 0xFF) {
        5 -> SqliteFailureKind.BUSY
        6 -> SqliteFailureKind.LOCKED
        11 -> SqliteFailureKind.CORRUPT
        26 -> SqliteFailureKind.NOTADB
        10 -> SqliteFailureKind.IOERR
        14 -> SqliteFailureKind.CANTOPEN
        13 -> SqliteFailureKind.FULL
        else -> {
            val message = failure.message.orEmpty().lowercase()
            if ("database is locked" in message || "sqlite_busy" in message) {
                SqliteFailureKind.BUSY
            } else {
                SqliteFailureKind.OTHER
            }
        }
    }
}

/**
 * Thrown by any raw database accessor while there is no usable connection.
 *
 * [closed] is true when the connection existed and was then closed on purpose (quit, restart,
 * relaunch as administrator). In v2.0.7 and earlier that case printed the stale startup result, so the
 * message read "unavailable: Ready", which looked like a contradiction and hid the real cause.
 */
class DatabaseUnavailableException(
    val state: DbInitResult?,
    val closed: Boolean = false
) : IllegalStateException(
    if (closed) {
        "FocusFlow database is closed (the app is shutting down or restarting); last startup result: $state"
    } else {
        "FocusFlow database is unavailable: $state"
    }
)

class SchemaMismatchException(
    val missingColumn: String
) : IllegalStateException("Database schema is missing required column: $missingColumn")

internal interface SettingsStore {
    fun readSetting(key: String): Database.SettingRead
    fun writeSetting(key: String, value: String): Database.SettingWrite
    fun writeSettings(pairs: Map<String, String>): Database.SettingWrite
}

internal class SettingWriteException(
    operation: String,
    cause: Throwable,
) : IllegalStateException("Could not persist setting: $operation", cause)

internal class SettingReadException(
    operation: String,
    cause: Throwable,
) : IllegalStateException("Could not read setting: $operation", cause)

internal fun Database.SettingWrite.requireSuccess(operation: String) {
    if (this is Database.SettingWrite.Failed) {
        throw SettingWriteException(operation, cause)
    }
}

internal interface RecoveryFileOps {
    fun copy(source: File, destination: File)
    fun move(source: File, destination: File)
    fun delete(file: File)
}

object Database {

    private val dtFmt   = DateTimeFormatter.ISO_LOCAL_DATE_TIME
    private val dateFmt = DateTimeFormatter.ISO_LOCAL_DATE
    internal const val UNFINISHED_FOCUS_SESSION_MAX_AGE_HOURS = 12L
    private const val SLOW_PRE_OPEN_LOG_MS = 2_000L
    private const val SLOW_START_REPORT_MS = 5_000L

    /** Copying the -wal/-shm files before opening is tried this many times, this far apart. */
    private const val SNAPSHOT_COPY_TRIES = 10
    private const val SNAPSHOT_COPY_PAUSE_MS = 200L

    internal const val UPDATE_DAILY_FOCUS_MINUTES_SQL =
        "SELECT COALESCE(SUM(actual_minutes), 0) FROM focus_sessions WHERE start_time >= ? AND start_time < ? AND actual_minutes > 0"
    internal const val SESSIONS_IN_DATE_RANGE_SQL =
        "SELECT * FROM focus_sessions WHERE start_time >= ? AND start_time < ? ORDER BY start_time DESC"
    internal const val TOTAL_FOCUS_MINUTES_TODAY_SQL =
        "SELECT COALESCE(SUM(actual_minutes), 0) FROM focus_sessions WHERE start_time >= ? AND start_time < ? AND actual_minutes > 0"
    internal const val FOCUS_MINUTES_BY_DAY_SQL =
        "SELECT substr(start_time, 1, 10) AS day, COALESCE(SUM(CASE WHEN actual_minutes > 0 THEN actual_minutes ELSE 0 END), 0) AS mins, COALESCE(SUM(CASE WHEN completed = 1 THEN 1 ELSE 0 END), 0) AS cnt FROM focus_sessions WHERE start_time >= ? AND start_time < ? GROUP BY substr(start_time, 1, 10)"
    internal const val RECENT_DAY_COMPLETIONS_SQL =
        "SELECT date, completed_count, total_count, COALESCE((SELECT SUM(s.actual_minutes) FROM focus_sessions s WHERE s.actual_minutes > 0 AND s.start_time >= daily_completions.date AND s.start_time < date(daily_completions.date, '+1 day')), 0) AS focus_minutes FROM daily_completions WHERE date >= ? AND date < ? ORDER BY date ASC"
    internal const val SESSIONS_IN_RANGE_SQL =
        "SELECT * FROM focus_sessions WHERE start_time >= ? AND start_time < ? ORDER BY start_time ASC"
    internal const val COMPLETED_TASKS_IN_RANGE_SQL =
        "SELECT COUNT(*) FROM tasks WHERE completed = 1 AND completed_at >= ? AND completed_at < ?"
    internal const val TEMPTATIONS_IN_RANGE_SQL =
        "SELECT COUNT(*) FROM temptation_log WHERE timestamp >= ? AND timestamp < ?"
    internal const val TEMPTATION_BREAKDOWN_IN_RANGE_SQL =
        "SELECT display_name, COUNT(*) AS cnt FROM temptation_log WHERE timestamp >= ? AND timestamp < ? GROUP BY display_name ORDER BY cnt DESC LIMIT ?"

    @Volatile private var conn: Connection? = null
    @Volatile private var wizardReadOnlyConnection = false
    @Volatile private var wizardReadOnlyDatabasePath: String? = null
    private val migrationConnection = ThreadLocal<Connection?>()
    @Volatile private var lastInitResult: DbInitResult? = null

    /** True between a deliberate [close] and the next successful [init]. */
    @Volatile private var closedAfterOpen = false

    /**
     * Test seam: runs after the native-library load and the sidecar snapshot, i.e. inside the
     * pre-open phase, so a test can simulate a slow antivirus scan or a very large WAL file.
     */
    @Volatile
    internal var preOpenHookForTest: (() -> Unit)? = null

    /**
     * Human-readable timings of the most recent startup ("native=12ms snapshot=40ms open=3ms ..."),
     * for the startup report and telemetry. Empty until [init] has run.
     */
    @Volatile
    var lastStartupPhaseSummary: String = ""
        private set

    /**
     * Sizes only ("db=188KB wal=292KB shm=32KB") of the database and its sidecar files at the start
     * of the most recent startup. Never a path or content. A large WAL is the cheapest explanation
     * for a slow pre-open phase, so the startup report carries it.
     */
    @Volatile
    var lastStartupFileSummary: String = ""
        private set

    /**
     * Sub-step timings of the native-library load of the most recent startup ("log=3 read=12
     * install=5900(reused) load=40 init=130"), empty when the load was not part of it. Durations
     * only. v2.0.8 reported the whole 6 seconds as one "native" number.
     */
    @Volatile
    var lastNativeTimingSummary: String = ""
        private set

    /**
     * How many times SQLite was asked to open the database in the most recent startup: 1 when the
     * first try worked, more when it had to wait for a lock. 0 until [init] has made a try. A count
     * only, for the slow-start report: v2.0.8 gave the time but not whether it was one slow try or
     * several short ones.
     */
    @Volatile
    private var lastOpenTries: Int = 0

    @Volatile
    private var lastPreOpenMs: Long = 0L

    /** Pre-open phase plus the open phase of the most recent startup: how long until the database was open. */
    @Volatile
    private var lastStartupTotalMs: Long = 0L

    /**
     * A one-line note for telemetry when the last startup took [thresholdMs] or more to get the
     * database open (the pre-open phase plus the open phase), even though it then succeeded. Null
     * otherwise. v2.0.8 looked only at the pre-open phase, so a start that spent its seconds waiting
     * to open the database was never reported.
     */
    fun slowStartupNote(thresholdMs: Long = SLOW_START_REPORT_MS): String? =
        if (lastStartupPhaseSummary.isNotEmpty() && lastStartupTotalMs >= thresholdMs) {
            // The native sub-steps come before the file sizes: CrashReporter keeps only the first
            // 240 characters, and the sizes are the part that was already known to be harmless.
            buildString {
                append("Database startup was slow but succeeded. Phases: ").append(lastStartupPhaseSummary).append('.')
                if (lastNativeTimingSummary.isNotEmpty()) {
                    append(" Native: ").append(lastNativeTimingSummary).append('.')
                }
                if (lastOpenTries > 0) {
                    append(" Open tries: ").append(lastOpenTries).append('.')
                }
                append(" Files: ").append(lastStartupFileSummary).append('.')
            }
        } else null

    private fun sidecarSizeSummary(dbFile: File): String {
        fun kb(file: File) = if (file.exists()) file.length() / 1024L else 0L
        return "db=${kb(dbFile)}KB wal=${kb(File(dbFile.path + "-wal"))}KB shm=${kb(File(dbFile.path + "-shm"))}KB"
    }

    private fun unavailable(): DatabaseUnavailableException =
        DatabaseUnavailableException(lastInitResult, closedAfterOpen)

    private val connection: Connection
        get() {
            val active = conn
            if (active != null && runCatching { !active.isClosed }.getOrDefault(false)) return active
            migrationConnection.get()?.let { return it }
            throw unavailable()
        }

    @PublishedApi
    internal fun transactionConnectionForInline(): Connection = connection

    internal inline fun <T> inTransaction(crossinline block: () -> T): T =
        synchronized(this) {
            val transactionConnection = transactionConnectionForInline()
            transactionConnection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                val result = block()
                transactionConnection.createStatement().use { it.execute("COMMIT") }
                result
            } catch (failure: Throwable) {
                runCatching {
                    transactionConnection.createStatement().use { it.execute("ROLLBACK") }
                }.exceptionOrNull()?.let { rollbackFailure ->
                    if (rollbackFailure !== failure) failure.addSuppressed(rollbackFailure)
                }
                throw failure
            }
        }

    /** True only after a migrated, open connection has been published. */
    val isReady: Boolean
        get() = conn?.let { runCatching { !it.isClosed }.getOrDefault(false) } == true

    private val _startupState = MutableStateFlow<DbStartupState>(DbStartupState.NotStarted)
    val startupState: StateFlow<DbStartupState> = _startupState.asStateFlow()

    @Volatile
    internal var recoveryFileOpsForTest: RecoveryFileOps? = null

    @Volatile
    internal var dataSourceFactoryForTest: (() -> javax.sql.DataSource)? = null

    @Volatile
    internal var settingsStoreForTest: SettingsStore? = null

    @Synchronized
    fun init(
        dbFile: File = defaultDbFile(),
        policy: InitPolicy = InitPolicy.Default,
        allowRecovery: Boolean = true
    ): DbInitResult {
        if (isReady) {
            return if (wizardReadOnlyConnection) {
                DbInitResult.Failed(
                    IllegalStateException("The uninstall wizard database connection is read-only."),
                    dbFile
                )
            } else {
                DbInitResult.Ready
            }
        }

        try {
            val dbDir = dbFile.absoluteFile.parentFile ?: File(".")
            val initStartedNs = System.nanoTime()
            lastStartupFileSummary = sidecarSizeSummary(dbFile)
            lastNativeTimingSummary = ""
            lastOpenTries = 0
            if (!dbDir.exists() && !dbDir.mkdirs()) {
                return finishFailed(IOException("Could not create database directory: $dbDir"), dbFile)
            }

            // Load SQLite before taking sidecar snapshots or opening the user's
            // database. Test data sources bypass the native driver entirely.
            if (dataSourceFactoryForTest == null) {
                when (val nativeStatus = NativeSqlite.ensureLoaded()) {
                    is NativeSqliteStatus.Loaded -> Unit
                    is NativeSqliteStatus.Unavailable ->
                        return finishFailed(nativeStatus.failure, dbFile)
                }
                lastNativeTimingSummary = NativeSqlite.lastLoadTimings?.summary.orEmpty()
            }
            val nativeDoneNs = System.nanoTime()

            val (sidecarSnapshots, snapshotFailure) = captureSidecarSnapshots(dbFile)
            if (snapshotFailure != null) return finishFailed(snapshotFailure, dbFile)
            val snapshotDoneNs = System.nanoTime()

            preOpenHookForTest?.invoke()

            // The open budget (InitPolicy.totalDeadlineMs) exists to bound waiting on a LOCK.
            // Its clock therefore starts here, at the first open attempt. In v2.0.7 and earlier it
            // started at the top of this function, so a slow native load or sidecar snapshot
            // (antivirus, a very large WAL) used the whole budget, no attempt was made, and
            // the result was reported as "locked after 0 attempts".
            val openStartedNs = System.nanoTime()
            val nativeMs = (nativeDoneNs - initStartedNs) / 1_000_000L
            val snapshotMs = (snapshotDoneNs - nativeDoneNs) / 1_000_000L
            val preOpenMs = (openStartedNs - initStartedNs) / 1_000_000L

            val first = openWithRetries(dbFile, policy, openStartedNs)
            val openMs = (System.nanoTime() - openStartedNs) / 1_000_000L
            lastOpenTries = first.attempts
            lastStartupPhaseSummary = "native=${nativeMs}ms snapshot=${snapshotMs}ms preOpen=${preOpenMs}ms open=${openMs}ms"
            lastPreOpenMs = preOpenMs
            lastStartupTotalMs = preOpenMs + openMs
            if (preOpenMs >= SLOW_PRE_OPEN_LOG_MS) {
                logDatabaseMessage(dbFile, "Slow database pre-open phase: $lastStartupPhaseSummary")
            }
            if (first is OpenResult.Ready) {
                cleanupSidecarSnapshots(sidecarSnapshots)
                return finishReady()
            }

            val failure = first as OpenResult.Failure
            val kind = failure.kind
            if (kind == SqliteFailureKind.BUSY || kind == SqliteFailureKind.LOCKED) {
                // Another copy of FocusFlow (or a tool) is using the database. Its files are not ours
                // to put back: restoring the startup snapshot over a live WAL either fails on Windows
                // (a plain wait became "Database unavailable", which is not retried by itself) or
                // would replace what the other copy wrote since. Nothing was recovered, so there is
                // nothing to undo. Only FocusFlow's own snapshot copies are removed.
                cleanupSidecarSnapshots(sidecarSnapshots)
                return finishBusy(failure, openStartedNs, dbFile)
            }

            val sidecarRestoreFailure = restoreSidecarSnapshots(sidecarSnapshots)
            if (sidecarRestoreFailure != null) {
                return finishFailed(sidecarRestoreFailure, dbFile)
            }
            cleanupSidecarSnapshots(sidecarSnapshots)

            if (kind != SqliteFailureKind.CORRUPT && kind != SqliteFailureKind.NOTADB) {
                return finishFailed(failure.cause, dbFile)
            }

            if (!allowRecovery) return finishFailed(failure.cause, dbFile)

            val archiveFailure = preserveCorruptDatabaseSet(dbFile)
            if (archiveFailure != null) {
                return finishFailed(
                    IOException("Could not safely preserve the corrupt database set; original files were not intentionally removed.", archiveFailure),
                    dbFile
                )
            }

            // Archiving the corrupt set copies and hashes it, which can take a while. The retry
            // gets its own budget for the same reason as above.
            val recoveryOpenStartedNs = System.nanoTime()
            val afterRecovery = openWithRetries(dbFile, policy, recoveryOpenStartedNs)
            return when (afterRecovery) {
                is OpenResult.Ready -> finishReady()
                is OpenResult.Failure -> when (afterRecovery.kind) {
                    SqliteFailureKind.BUSY, SqliteFailureKind.LOCKED -> finishBusy(afterRecovery, recoveryOpenStartedNs, dbFile)
                    else -> finishFailed(afterRecovery.cause, dbFile)
                }
            }
        } catch (cancelled: CancellationException) {
            rememberThrownFailure(cancelled, dbFile)
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            rememberThrownFailure(fatal, dbFile)
            throw fatal
        } catch (failure: Throwable) {
            return finishFailed(failure, dbFile)
        }
    }

    /**
     * Opens the uninstall wizard's database without running normal startup.
     * This path never creates a missing database or parent directory, snapshots
     * or restores sidecars, changes pragmas, migrates, checkpoints, or recovers.
     * A missing database is represented as Ready with no published connection:
     * the wizard treats it as having no persisted protection state.
     */
    @Synchronized
    internal fun initReadOnlyForWizard(
        dbFile: File = defaultDbFile(),
        busyTimeoutMs: Int = UNINSTALL_WIZARD_BUSY_TIMEOUT_MS
    ): DbInitResult {
        require(busyTimeoutMs >= 0) { "busyTimeoutMs must not be negative" }
        val absoluteDbFile = dbFile.absoluteFile
        val normalizedPath = absoluteDbFile.toPath().normalize().toString()

        if (isReady) {
            return if (wizardReadOnlyConnection && wizardReadOnlyDatabasePath == normalizedPath) {
                DbInitResult.Ready
            } else {
                DbInitResult.Failed(
                    IllegalStateException("A writable database connection is already open."),
                    absoluteDbFile
                )
            }
        }

        if (!absoluteDbFile.exists()) {
            lastInitResult = null
            _startupState.value = DbStartupState.NotStarted
            return DbInitResult.Ready
        }
        if (!absoluteDbFile.isFile) {
            return DbInitResult.Failed(
                IOException("The uninstall wizard database path is not a file."),
                absoluteDbFile
            )
        }

        val startedAtNs = System.nanoTime()
        try {
            when (val nativeStatus = NativeSqlite.ensureLoaded()) {
                is NativeSqliteStatus.Loaded -> Unit
                is NativeSqliteStatus.Unavailable ->
                    return DbInitResult.Failed(nativeStatus.failure, absoluteDbFile)
            }

            val config = org.sqlite.SQLiteConfig().apply {
                setBusyTimeout(busyTimeoutMs)
                setReadOnly(true)
            }
            val dataSource = SQLiteDataSource(config).apply {
                url = "jdbc:sqlite:${absoluteDbFile.absolutePath}"
            }
            val readOnlyConnection = dataSource.connection
            conn = readOnlyConnection
            wizardReadOnlyConnection = true
            wizardReadOnlyDatabasePath = normalizedPath
            return finishReady()
        } catch (cancelled: CancellationException) {
            rememberThrownFailure(cancelled, absoluteDbFile)
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            rememberThrownFailure(fatal, absoluteDbFile)
            throw fatal
        } catch (failure: Throwable) {
            val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000L
            val sqlFailure = failure as? SQLException
            val kind = sqlFailure?.let(::classifySqliteFailure)
            if (sqlFailure != null &&
                (kind == SqliteFailureKind.BUSY || kind == SqliteFailureKind.LOCKED)
            ) {
                return DbInitResult.Busy(sqlFailure, attempts = 1, waitedMs = elapsedMs)
            }
            return DbInitResult.Failed(failure, absoluteDbFile)
        }
    }

    @Synchronized
    internal fun resetForTest() {
        val previous = conn
        conn = null
        wizardReadOnlyConnection = false
        wizardReadOnlyDatabasePath = null
        lastInitResult = null
        closedAfterOpen = false
        lastStartupPhaseSummary = ""
        lastStartupFileSummary = ""
        lastNativeTimingSummary = ""
        lastOpenTries = 0
        lastPreOpenMs = 0L
        lastStartupTotalMs = 0L
        _startupState.value = DbStartupState.NotStarted
        recoveryFileOpsForTest = null
        dataSourceFactoryForTest = null
        settingsStoreForTest = null
        NativeSqlite.resetForTest()
        runCatching { previous?.close() }
    }

    @Synchronized
    fun close() {
        val current = conn ?: return
        val readOnlyWizardConnection = wizardReadOnlyConnection
        // Set before the connection is dropped, so a reader that finds no connection can already
        // tell it was closed on purpose (v2.0.7 reported this as "unavailable: Ready").
        closedAfterOpen = true
        conn = null
        wizardReadOnlyConnection = false
        wizardReadOnlyDatabasePath = null
        if (!readOnlyWizardConnection) {
            runCatching {
                current.createStatement().use { statement ->
                    statement.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                }
            }
        }
        runCatching { current.close() }
    }

    private fun defaultDbFile(): File =
        AppPaths.dbFile

    private fun exclusiveEndDate(date: String): String =
        LocalDate.parse(date, dateFmt).plusDays(1).format(dateFmt)

    private sealed interface OpenResult {
        /** How many times SQLite was asked to open the file (1 when the first try worked). */
        val attempts: Int

        data class Ready(override val attempts: Int) : OpenResult
        data class Failure(
            val cause: Throwable,
            val kind: SqliteFailureKind,
            override val attempts: Int,
            val waitedMs: Long
        ) : OpenResult
    }

    private data class SidecarSnapshot(val original: File, val snapshot: File?)

    /**
     * Copies the -wal and -shm files before the first open attempt. While another copy of FocusFlow
     * is inside a write, its -shm file is locked and cannot be read (Windows: "another process has
     * locked a portion of the file"), and a copy taken while it writes does not match its original.
     * Both are over in a moment, so the copy is tried again up to [SNAPSHOT_COPY_TRIES] times,
     * [SNAPSHOT_COPY_PAUSE_MS] apart (about 2 seconds of waiting, plus the time the copies
     * themselves take) before it counts as a failure. v2.0.8 gave up at once with "Database
     * unavailable", which is not retried by itself.
     */
    private fun captureSidecarSnapshots(dbFile: File): Pair<List<SidecarSnapshot>, Throwable?> {
        var failure: Throwable? = null
        for (attempt in 1..SNAPSHOT_COPY_TRIES) {
            val (snapshots, attemptFailure) = captureSidecarSnapshotsOnce(dbFile)
            if (attemptFailure == null) return snapshots to null
            failure = attemptFailure
            if (attempt < SNAPSHOT_COPY_TRIES) {
                try {
                    Thread.sleep(SNAPSHOT_COPY_PAUSE_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return emptyList<SidecarSnapshot>() to failure
    }

    private fun captureSidecarSnapshotsOnce(dbFile: File): Pair<List<SidecarSnapshot>, Throwable?> {
        val snapshots = mutableListOf<SidecarSnapshot>()
        // The copy that is being made when a failure happens is not in [snapshots] yet.
        var unfinished: File? = null
        val runId = UUID.randomUUID().toString()
        try {
            listOf(File("${dbFile.absolutePath}-wal"), File("${dbFile.absolutePath}-shm")).forEach { sidecar ->
                if (!sidecar.exists()) {
                    snapshots += SidecarSnapshot(sidecar, null)
                } else {
                    val snapshot = File(sidecar.parentFile, ".${sidecar.name}.startup_$runId")
                    unfinished = snapshot
                    Files.copy(sidecar.toPath(), snapshot.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
                    if (sidecar.length() != snapshot.length() ||
                        !sha256(sidecar).contentEquals(sha256(snapshot))
                    ) {
                        throw IOException("Could not verify startup snapshot for ${sidecar.name}")
                    }
                    snapshots += SidecarSnapshot(sidecar, snapshot)
                    unfinished = null
                }
            }
            return snapshots to null
        } catch (failure: Exception) {
            cleanupSidecarSnapshots(snapshots)
            unfinished?.let { partial -> runCatching { Files.deleteIfExists(partial.toPath()) } }
            return emptyList<SidecarSnapshot>() to failure
        }
    }

    private fun restoreSidecarSnapshots(snapshots: List<SidecarSnapshot>): Throwable? {
        val runId = UUID.randomUUID().toString()
        try {
            snapshots.forEach { (original, snapshot) ->
                if (snapshot == null) {
                    if (original.exists()) {
                        val observed = File(original.parentFile, "${original.name}.startup_created_$runId")
                        Files.move(original.toPath(), observed.toPath())
                    }
                } else {
                    val unchanged = original.exists() &&
                        original.length() == snapshot.length() &&
                        sha256(original).contentEquals(sha256(snapshot))
                    if (!unchanged) {
                        if (original.exists()) {
                            val observed = File(original.parentFile, "${original.name}.startup_observed_$runId")
                            Files.move(original.toPath(), observed.toPath())
                        }
                        Files.copy(snapshot.toPath(), original.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
                    }
                }
            }
            return null
        } catch (failure: Exception) {
            return failure
        }
    }

    private fun cleanupSidecarSnapshots(snapshots: List<SidecarSnapshot>) {
        snapshots.mapNotNull { it.snapshot }.forEach { snapshot ->
            runCatching { Files.deleteIfExists(snapshot.toPath()) }
        }
    }

    private fun openWithRetries(dbFile: File, policy: InitPolicy, startedAtNs: Long): OpenResult {
        var attempt = 0
        while (attempt < policy.maxAttempts) {
            val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000L
            val remainingMs = policy.totalDeadlineMs - elapsedMs
            // The deadline is applied BETWEEN attempts. The first attempt always runs, so a
            // lock is never reported without SQLite having been asked to open the file.
            if (remainingMs <= 0L && attempt > 0) break

            attempt++
            _startupState.value = DbStartupState.Opening(attempt, elapsedMs)
            val effectiveBusyTimeoutMs = (if (remainingMs > 0L) minOf(policy.busyTimeoutMs.toLong(), remainingMs) else policy.busyTimeoutMs.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val failure = tryOpenAndMigrate(dbFile, effectiveBusyTimeoutMs)
            if (failure == null) return OpenResult.Ready(attempt)

            val kind = (failure as? SQLException)?.let(::classifySqliteFailure)
                ?: SqliteFailureKind.OTHER
            if (kind != SqliteFailureKind.BUSY && kind != SqliteFailureKind.LOCKED) {
                return OpenResult.Failure(
                    failure,
                    kind,
                    attempt,
                    (System.nanoTime() - startedAtNs) / 1_000_000L
                )
            }

            val backoff = policy.backoffMs.getOrNull(attempt - 1) ?: 0L
            val timeLeft = policy.totalDeadlineMs - (System.nanoTime() - startedAtNs) / 1_000_000L
            if (attempt >= policy.maxAttempts || backoff >= timeLeft) {
                return OpenResult.Failure(
                    failure,
                    kind,
                    attempt,
                    (System.nanoTime() - startedAtNs) / 1_000_000L
                )
            }
            try {
                Thread.sleep(backoff)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return OpenResult.Failure(
                    interrupted,
                    SqliteFailureKind.OTHER,
                    attempt,
                    (System.nanoTime() - startedAtNs) / 1_000_000L
                )
            }
        }

        val deadlineFailure = SQLException("SQLite initialization deadline expired", "SQLITE_BUSY", 5)
        return OpenResult.Failure(
            deadlineFailure,
            SqliteFailureKind.BUSY,
            attempt,
            (System.nanoTime() - startedAtNs) / 1_000_000L
        )
    }

    private fun tryOpenAndMigrate(dbFile: File, busyTimeoutMs: Int): Throwable? {
        var localConn: Connection? = null
        try {
            val config = org.sqlite.SQLiteConfig().apply {
                setBusyTimeout(busyTimeoutMs)
            }
            val dataSource = dataSourceFactoryForTest?.invoke()
                ?: SQLiteDataSource(config).apply {
                    url = "jdbc:sqlite:${dbFile.absolutePath}"
                }
            localConn = dataSource.connection
            localConn.autoCommit = true

            // quick_check is read-only. Run it before changing journal mode so a
            // corrupt file and its WAL/SHM companions remain untouched until copied.
            val integrity = localConn.createStatement().use { statement ->
                statement.executeQuery("PRAGMA quick_check")
                    .use { resultSet -> if (resultSet.next()) resultSet.getString(1) else "error" }
            }
            if (!integrity.equals("ok", ignoreCase = true)) {
                throw SQLException("SQLite quick_check failed: $integrity", "SQLITE_CORRUPT", 11)
            }

            val journalMode = localConn.createStatement().use { statement ->
                statement.executeQuery("PRAGMA journal_mode=WAL")
                    .use { resultSet -> if (resultSet.next()) resultSet.getString(1) else "" }
            }
            if (!journalMode.equals("wal", ignoreCase = true)) {
                throw SQLException("Could not enable WAL mode (result: $journalMode)", "SQLITE_BUSY", 5)
            }
            localConn.createStatement().use { it.execute("PRAGMA synchronous=NORMAL") }

            try {
                localConn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
            } catch (_: Exception) {
                // A read transaction may prevent truncation; WAL remains valid.
            }

            migrationConnection.set(localConn)
            try {
                migrate()
                verifySchema()
            } finally {
                migrationConnection.remove()
            }

            conn = localConn
            wizardReadOnlyConnection = false
            wizardReadOnlyDatabasePath = null
            localConn = null
            return null
        } catch (failure: Throwable) {
            migrationConnection.remove()
            when (failure) {
                is CancellationException -> throw failure
                is VirtualMachineError -> throw failure
                else -> return failure
            }
        } finally {
            migrationConnection.remove()
            try {
                localConn?.close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (_: Throwable) {
                // A failed open remains the primary result; closing its partial
                // connection is best-effort and must not replace that result.
            }
        }
    }

    private fun preserveCorruptDatabaseSet(dbFile: File): Throwable? {
        if (!dbFile.exists()) return IOException("The corrupt database file no longer exists: $dbFile")

        val sources = listOf(
            dbFile,
            File("${dbFile.absolutePath}-wal"),
            File("${dbFile.absolutePath}-shm")
        ).filter { it.exists() }
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
        val suffix = "${timestamp}_${UUID.randomUUID().toString().take(8)}"
        val stagedCopies = mutableListOf<Triple<File, File, File>>()
        val movedOriginals = mutableListOf<Pair<File, File>>()
        val operations = recoveryFileOpsForTest ?: NioRecoveryFileOps

        try {
            sources.forEach { source ->
                val archive = File(source.parentFile, "${source.name}.broken_$suffix")
                val staged = File(source.parentFile, "${archive.name}.verifycopy")
                stagedCopies += Triple(source, staged, archive)
                operations.copy(source, staged)
                if (source.length() != staged.length() || !sha256(source).contentEquals(sha256(staged))) {
                    throw IOException("Verified copy did not match original file: ${source.name}")
                }
            }

            stagedCopies.forEach { (original, _, archive) ->
                operations.move(original, archive)
                movedOriginals += original to archive
            }

            stagedCopies.forEach { (_, staged, _) -> runCatching { operations.delete(staged) } }
            logDatabaseMessage(dbFile, "Corrupt database preserved as a verified .broken_$suffix file set.")
            return null
        } catch (failure: Exception) {
            var rollbackFailure: Throwable? = null
            movedOriginals.asReversed().forEach { (original, archive) ->
                try {
                    operations.move(archive, original)
                } catch (restoreFailure: Exception) {
                    rollbackFailure = rollbackFailure?.also { it.addSuppressed(restoreFailure) } ?: restoreFailure
                }
            }
            stagedCopies.forEach { (_, staged, _) -> runCatching { operations.delete(staged) } }
            rollbackFailure?.let(failure::addSuppressed)
            return failure
        }
    }

    /**
     * Streams the file instead of loading it whole: a large WAL file no longer has to fit in the
     * 1 GB heap (v1.0.7 had 11 OutOfMemoryError crashes) just to be fingerprinted at startup.
     */
    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest()
    }

    private fun finishReady(): DbInitResult.Ready {
        closedAfterOpen = false
        lastInitResult = DbInitResult.Ready
        _startupState.value = DbStartupState.Ready
        return DbInitResult.Ready
    }

    private fun finishBusy(
        failure: OpenResult.Failure,
        startedAtNs: Long,
        dbFile: File
    ): DbInitResult.Busy {
        val sqlFailure = failure.cause as? SQLException
            ?: SQLException(failure.cause.message ?: "SQLite remained busy", failure.cause)
        val waitedMs = (System.nanoTime() - startedAtNs) / 1_000_000L
        val result = DbInitResult.Busy(sqlFailure, failure.attempts, waitedMs)
        lastInitResult = result
        _startupState.value = DbStartupState.Busy(failure.attempts, waitedMs, sqlFailure)
        logDatabaseMessage(dbFile, "Database is busy after ${failure.attempts} attempt(s) and ${waitedMs}ms; no recovery was attempted.")
        return result
    }

    private fun finishFailed(cause: Throwable, untouchedPath: File): DbInitResult.Failed {
        val result = DbInitResult.Failed(cause, untouchedPath)
        lastInitResult = result
        _startupState.value = DbStartupState.Failed(cause, untouchedPath)
        logDatabaseMessage(untouchedPath, "Database initialization failed; the file was left untouched: ${cause.message}")
        (cause as? NativeSqliteUnavailableException)?.let { nativeFailure ->
            logDatabaseMessage(untouchedPath, nativeFailure.diagnostics)
        }
        if (untouchedPath.absoluteFile == defaultDbFile().absoluteFile) {
            try {
                com.focusflow.services.CrashReporter.reportCritical(
                    source = "Database.open",
                    message = "Database initialization failed. FocusFlow is waiting without starting dependent services.\n**Cause:** ${cause.message}",
                    throwable = cause
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (reportFailure: Throwable) {
                logDatabaseMessage(
                    untouchedPath,
                    "Database initialization failed; crash reporting also failed: ${reportFailure.message}"
                )
            }
        }
        return result
    }

    private fun rememberThrownFailure(cause: Throwable, untouchedPath: File) {
        lastInitResult = DbInitResult.Failed(cause, untouchedPath)
        _startupState.value = DbStartupState.Failed(cause, untouchedPath)
    }

    private fun logDatabaseMessage(dbFile: File, message: String) {
        val logFile = File(dbFile.absoluteFile.parentFile ?: File("."), "crash.log")
        runCatching {
            logFile.parentFile?.mkdirs()
            logFile.appendText("[${LocalDateTime.now()}] $message\n\n")
        }
        runCatching {
            com.focusflow.enforcement.EnforcementLog.warn("Database", message)
        }
    }

    private object NioRecoveryFileOps : RecoveryFileOps {
        override fun copy(source: File, destination: File) {
            Files.copy(source.toPath(), destination.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
        }

        override fun move(source: File, destination: File) {
            Files.move(source.toPath(), destination.toPath())
        }

        override fun delete(file: File) {
            Files.deleteIfExists(file.toPath())
        }
    }

    // ── Versioned schema migration ─────────────────────────────────────────────
    //
    // PRAGMA user_version tracks which migrations have been applied.
    // Every new schema change gets its own numbered migrate_vN() function.
    // Never edit an existing migrate_vN() — add a new one and bump TARGET_VERSION.
    //
    private val TARGET_VERSION = 11
    private const val UNINSTALL_WIZARD_BUSY_TIMEOUT_MS = 1_000

    private val REQUIRED_SCHEMA_COLUMNS = linkedMapOf(
        "tasks" to listOf(
            "skipped",
            "focus_mode",
            "focus_intensity",
            "focus_blocked_apps",
            "focus_require_pin",
            "recurring_parent_id",
            "recurring_until"
        ),
        "daily_completions" to listOf("total_count", "focus_minutes"),
        "block_rules" to listOf("source")
    )

    private fun migrate() {
        val current = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA user_version")
                .use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

        if (current >= TARGET_VERSION) return

        // Wrap all migration steps in a single transaction — if any step fails
        // mid-way the schema is rolled back to the pre-migration state and
        // user_version is NOT bumped, so the next launch retries cleanly.
        inTransaction {
            val lockedVersion = connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA user_version")
                    .use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            if (lockedVersion >= TARGET_VERSION) return@inTransaction

            if (lockedVersion < 1) migrateV1()
            if (lockedVersion < 2) migrateV2()
            if (lockedVersion < 3) migrateV3()
            if (lockedVersion < 4) migrateV4()
            if (lockedVersion < 5) migrateV5()
            if (lockedVersion < 6) migrateV6()
            if (lockedVersion < 7) migrateV7()
            if (lockedVersion < 8) migrateV8()
            if (lockedVersion < 9) migrateV9()
            if (lockedVersion < 10) migrateV10()
            if (lockedVersion < 11) migrateV11()

            // Bump stored version only after ALL steps succeed
            connection.createStatement().use { statement ->
                statement.executeUpdate("PRAGMA user_version = $TARGET_VERSION")
            }
        }
    }

    private fun verifySchema() {
        REQUIRED_SCHEMA_COLUMNS.forEach { (table, requiredColumns) ->
            val existingColumns = tableColumns(table)
            requiredColumns.firstOrNull { it !in existingColumns }?.let { missingColumn ->
                throw SchemaMismatchException("$table.$missingColumn")
            }
        }
    }

    /**
     * Future migrations should use this instead of swallowing ALTER TABLE errors.
     * The check makes reruns idempotent while non-duplicate SQL failures still surface.
     */
    internal fun addColumnIfMissing(table: String, column: String, definition: String) {
        if (column in tableColumns(table)) return

        val quotedTable = quoteIdentifier(table)
        val quotedColumn = quoteIdentifier(column)
        connection.createStatement().use { statement ->
            statement.executeUpdate("ALTER TABLE $quotedTable ADD COLUMN $quotedColumn $definition")
        }
    }

    private fun tableColumns(table: String): Set<String> {
        val quotedTable = quoteIdentifier(table)
        return connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($quotedTable)").use { resultSet ->
                buildSet {
                    while (resultSet.next()) add(resultSet.getString("name"))
                }
            }
        }
    }

    private fun quoteIdentifier(identifier: String): String {
        require(identifier.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
            "Invalid SQLite identifier: $identifier"
        }
        return "\"$identifier\""
    }

    // v1 — full baseline schema (all original tables + additive column guards + indexes)
    // Safe on existing DBs: CREATE TABLE IF NOT EXISTS leaves existing data intact.
    private fun migrateV1() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    description TEXT DEFAULT '',
                    duration_minutes INTEGER DEFAULT 25,
                    scheduled_date TEXT,
                    scheduled_time TEXT,
                    completed INTEGER DEFAULT 0,
                    skipped INTEGER DEFAULT 0,
                    recurring INTEGER DEFAULT 0,
                    recurring_type TEXT,
                    priority TEXT DEFAULT 'medium',
                    tags TEXT DEFAULT '',
                    created_at TEXT NOT NULL,
                    completed_at TEXT,
                    focus_mode INTEGER DEFAULT 0,
                    focus_intensity TEXT DEFAULT 'standard'
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS focus_sessions (
                    id TEXT PRIMARY KEY,
                    task_id TEXT,
                    task_name TEXT NOT NULL,
                    start_time TEXT NOT NULL,
                    end_time TEXT,
                    planned_minutes INTEGER NOT NULL,
                    actual_minutes INTEGER DEFAULT 0,
                    completed INTEGER DEFAULT 0,
                    interrupted INTEGER DEFAULT 0,
                    notes TEXT DEFAULT ''
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS block_rules (
                    id TEXT PRIMARY KEY,
                    process_name TEXT NOT NULL UNIQUE,
                    display_name TEXT NOT NULL,
                    enabled INTEGER DEFAULT 1,
                    block_network INTEGER DEFAULT 0
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS block_schedules (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    days_of_week TEXT NOT NULL,
                    start_hour INTEGER NOT NULL,
                    start_minute INTEGER NOT NULL,
                    end_hour INTEGER NOT NULL,
                    end_minute INTEGER NOT NULL,
                    enabled INTEGER DEFAULT 1,
                    process_names TEXT DEFAULT ''
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS daily_allowances (
                    process_name TEXT PRIMARY KEY,
                    display_name TEXT NOT NULL,
                    allowance_minutes INTEGER NOT NULL
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS daily_notes (
                    date TEXT PRIMARY KEY,
                    content TEXT NOT NULL,
                    mood INTEGER DEFAULT 3,
                    updated_at TEXT NOT NULL
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS temptation_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    process_name TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    timestamp TEXT NOT NULL
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS daily_completions (
                    date TEXT PRIMARY KEY,
                    completed_count INTEGER DEFAULT 0,
                    total_count INTEGER DEFAULT 0,
                    focus_minutes INTEGER DEFAULT 0
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS habits (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    emoji TEXT DEFAULT '✅',
                    created_at TEXT NOT NULL
                )
            """.trimIndent())

            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS habit_entries (
                    habit_id TEXT NOT NULL,
                    date TEXT NOT NULL,
                    done INTEGER DEFAULT 1,
                    PRIMARY KEY (habit_id, date)
                )
            """.trimIndent())

            // Additive column guards — safe on DBs that already have these columns
            try { st.executeUpdate("ALTER TABLE tasks ADD COLUMN skipped INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE tasks ADD COLUMN focus_mode INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE tasks ADD COLUMN focus_intensity TEXT DEFAULT 'standard'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE daily_completions ADD COLUMN total_count INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE daily_completions ADD COLUMN focus_minutes INTEGER DEFAULT 0") } catch (_: Exception) {}

            // Indexes
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_tasks_date ON tasks(scheduled_date)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_sessions_start ON focus_sessions(start_time)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_temptation_ts ON temptation_log(timestamp)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notes_date ON daily_notes(date)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_habit_entries ON habit_entries(habit_id, date)")
        }
    }

    // v2 — onboarding preset tracking
    // Adds block_rule_source column so we can later know which rules came from presets vs manual picks.
    private fun migrateV2() {
        connection.createStatement().use { st ->
            try {
                st.executeUpdate("ALTER TABLE block_rules ADD COLUMN source TEXT DEFAULT 'manual'")
            } catch (_: Exception) {}
        }
    }

    // v3 — per-task focus blocked apps + require-pin flag
    private fun migrateV3() {
        connection.createStatement().use { st ->
            try { st.executeUpdate("ALTER TABLE tasks ADD COLUMN focus_blocked_apps TEXT DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE tasks ADD COLUMN focus_require_pin INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
    }

    // v5 — user-created block presets
    private fun migrateV5() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS custom_block_presets (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    emoji TEXT NOT NULL DEFAULT '🚫',
                    process_names TEXT NOT NULL DEFAULT '',
                    created_at TEXT NOT NULL
                )
            """.trimIndent())
        }
    }

    // v6 — persist daily allowance usage so a reboot does not reset the counter
    private fun migrateV6() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS daily_usage (
                    date TEXT NOT NULL,
                    process_name TEXT NOT NULL,
                    seconds_used INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (date, process_name)
                )
            """.trimIndent())
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_daily_usage_date ON daily_usage(date)")
        }
    }

    // v7 — Focus Launcher allowed-app presets
    private fun migrateV7() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS focus_launcher_presets (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    process_names TEXT NOT NULL DEFAULT '',
                    created_at TEXT NOT NULL
                )
            """.trimIndent())
        }
    }

    // v8 — durable Focus Launcher session recovery
    private fun migrateV8() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS focus_launcher_session (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    session_start_ms INTEGER NOT NULL,
                    session_end_ms INTEGER NOT NULL DEFAULT 0,
                    breaks_total INTEGER NOT NULL DEFAULT 1,
                    breaks_used INTEGER NOT NULL DEFAULT 0,
                    break_duration_seconds INTEGER NOT NULL DEFAULT 300,
                    break_seconds_accumulated INTEGER NOT NULL DEFAULT 0,
                    hard_locked INTEGER NOT NULL DEFAULT 0,
                    break_active INTEGER NOT NULL DEFAULT 0,
                    break_end_ms INTEGER NOT NULL DEFAULT 0,
                    pin_hash TEXT NOT NULL
                )
            """.trimIndent())
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS focus_launcher_session_apps (
                    session_id INTEGER NOT NULL,
                    position INTEGER NOT NULL,
                    process_name TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    exe_path TEXT,
                    PRIMARY KEY (session_id, position)
                )
            """.trimIndent())
        }
    }

    // v9 — canonicalize process keys and merge legacy case variants safely.
    private fun migrateV9() {
        val allowances = connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT process_name, display_name, allowance_minutes FROM daily_allowances"
            ).use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            DailyAllowance(
                                rs.getString("process_name"),
                                rs.getString("display_name"),
                                rs.getInt("allowance_minutes")
                            )
                        )
                    }
                }
            }
        }
        val normalizedAllowances = allowances
            .groupBy { normalizeProcessKey(it.processName) }
            .map { (key, variants) ->
                variants.minBy { it.allowanceMinutes }.copy(processName = key)
            }

        connection.createStatement().use { it.executeUpdate("DELETE FROM daily_allowances") }
        connection.prepareStatement(
            "INSERT INTO daily_allowances (process_name, display_name, allowance_minutes) VALUES (?, ?, ?)"
        ).use { statement ->
            normalizedAllowances.forEach { allowance ->
                statement.setString(1, allowance.processName)
                statement.setString(2, allowance.displayName)
                statement.setInt(3, allowance.allowanceMinutes)
                statement.addBatch()
            }
            statement.executeBatch()
        }

        data class UsageRow(val date: String, val processName: String, val seconds: Long)
        val usage = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT date, process_name, seconds_used FROM daily_usage")
                .use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(UsageRow(rs.getString("date"), rs.getString("process_name"), rs.getLong("seconds_used")))
                        }
                    }
                }
        }
        val normalizedUsage = usage
            .groupBy { it.date to normalizeProcessKey(it.processName) }
            .map { (key, variants) -> UsageRow(key.first, key.second, variants.maxOf { it.seconds }) }

        connection.createStatement().use { it.executeUpdate("DELETE FROM daily_usage") }
        connection.prepareStatement(
            "INSERT INTO daily_usage (date, process_name, seconds_used) VALUES (?, ?, ?)"
        ).use { statement ->
            normalizedUsage.forEach { row ->
                statement.setString(1, row.date)
                statement.setString(2, row.processName)
                statement.setLong(3, row.seconds)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    // v10 — distinguish recurring templates from generated task copies.
    private fun migrateV10() {
        addColumnIfMissing("tasks", "recurring_parent_id", "TEXT")
    }

    // v11 — repeating tasks can end (tasks.recurring_until), and a day the user deleted or
    // moved is remembered (recurring_skips) so the series does not re-create it.
    private fun migrateV11() {
        addColumnIfMissing("tasks", "recurring_until", "TEXT")
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS recurring_skips (
                    parent_id TEXT NOT NULL,
                    skip_date TEXT NOT NULL,
                    PRIMARY KEY (parent_id, skip_date)
                )
            """.trimIndent())
        }
    }

    // v4 — network cutoff rules (domain + keyword, with optional per-app targeting)
    private fun migrateV4() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS network_cutoff_rules (
                    id TEXT PRIMARY KEY,
                    pattern TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    target_process TEXT,
                    target_display_name TEXT,
                    enabled INTEGER DEFAULT 1
                )
            """.trimIndent())
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_net_rules_mode ON network_cutoff_rules(mode)")
        }
    }

    // ── Tasks ─────────────────────────────────────────────────────────────────

    @Synchronized fun getTasks(date: LocalDate? = null): List<Task> {
        val sql = if (date != null)
            "SELECT * FROM tasks WHERE scheduled_date = ? ORDER BY scheduled_time ASC NULLS LAST, created_at DESC"
        else
            "SELECT * FROM tasks ORDER BY created_at DESC"
        return connection.prepareStatement(sql).use { ps ->
            if (date != null) ps.setString(1, date.format(dateFmt))
            ps.executeQuery().use { rs ->
                val list = mutableListOf<Task>()
                while (rs.next()) list.add(rowToTask(rs))
                list
            }
        }
    }

    @Synchronized fun getTasksForDate(date: LocalDate): List<Task> {
        return connection.prepareStatement(
            "SELECT * FROM tasks WHERE scheduled_date = ? ORDER BY scheduled_time ASC NULLS LAST"
        ).use { ps ->
            ps.setString(1, date.format(dateFmt))
            ps.executeQuery().use { rs ->
                val list = mutableListOf<Task>()
                while (rs.next()) list.add(rowToTask(rs))
                list
            }
        }
    }

    @Synchronized fun getTasksInRange(startDate: LocalDate, endDate: LocalDate): List<Task> {
        return connection.prepareStatement(
            "SELECT * FROM tasks WHERE scheduled_date BETWEEN ? AND ? ORDER BY scheduled_date ASC, scheduled_time ASC NULLS LAST"
        ).use { ps ->
            ps.setString(1, startDate.format(dateFmt))
            ps.setString(2, endDate.format(dateFmt))
            ps.executeQuery().use { rs ->
                val list = mutableListOf<Task>()
                while (rs.next()) list.add(rowToTask(rs))
                list
            }
        }
    }

    @Synchronized fun upsertTask(task: Task) {
        connection.prepareStatement("""
            INSERT OR REPLACE INTO tasks
            (id, title, description, duration_minutes, scheduled_date, scheduled_time,
             completed, skipped, recurring, recurring_type, priority, tags, created_at, completed_at,
             focus_mode, focus_intensity, focus_blocked_apps, focus_require_pin, recurring_parent_id,
             recurring_until)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, task.id)
            ps.setString(2, task.title)
            ps.setString(3, task.description)
            ps.setInt(4, task.durationMinutes)
            ps.setString(5, task.scheduledDate?.format(dateFmt))
            ps.setString(6, task.scheduledTime)
            ps.setInt(7, if (task.completed) 1 else 0)
            ps.setInt(8, if (task.skipped) 1 else 0)
            ps.setInt(9, if (task.recurring) 1 else 0)
            ps.setString(10, task.recurringType)
            ps.setString(11, task.priority)
            ps.setString(12, task.tags.joinToString(","))
            ps.setString(13, task.createdAt.format(dtFmt))
            ps.setString(14, task.completedAt?.format(dtFmt))
            ps.setInt(15, if (task.focusMode) 1 else 0)
            ps.setString(16, task.focusIntensity)
            ps.setString(17, task.focusBlockedApps.joinToString(","))
            ps.setInt(18, if (task.focusRequirePin) 1 else 0)
            ps.setString(19, task.recurringParentId)
            ps.setString(20, task.recurringUntil?.format(dateFmt))
            ps.executeUpdate()
        }
    }

    @Synchronized fun deleteTask(id: String) {
        connection.prepareStatement("DELETE FROM tasks WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    @Synchronized fun completeTask(id: String): Boolean {
        val completedAt = LocalDateTime.now()
        return inTransaction {
            val updatedRows = connection.prepareStatement(
                "UPDATE tasks SET completed = 1, completed_at = ? WHERE id = ? AND completed = 0"
            ).use { ps ->
                ps.setString(1, completedAt.format(dtFmt))
                ps.setString(2, id)
                ps.executeUpdate()
            }
            if (updatedRows != 1) {
                false
            } else {
                recordDailyCompletion(completedAt.toLocalDate())
                true
            }
        }
    }

    @Synchronized fun skipTask(id: String) {
        connection.prepareStatement("UPDATE tasks SET skipped = 1 WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    private fun recordDailyCompletion(date: LocalDate) {
        val key = date.format(dateFmt)
        connection.prepareStatement("""
            INSERT INTO daily_completions (date, completed_count, total_count) VALUES (?, 1, 1)
            ON CONFLICT(date) DO UPDATE SET completed_count = completed_count + 1,
            total_count = MAX(total_count, completed_count + 1)
        """.trimIndent()).use { ps -> ps.setString(1, key); ps.executeUpdate() }
    }

    @Synchronized fun updateDailyFocusMinutes(date: LocalDate) {
        val key = date.format(dateFmt)
        val endExclusive = date.plusDays(1).format(dateFmt)
        // Recalculate the daily total from all sessions that logged time (completed or stopped early) rather than
        // incrementing. Incrementing causes double-counting when insertSession is
        // called more than once for the same session (e.g. on re-save / retry).
        // The `minutes` parameter was removed: it was declared and passed by the
        // caller but silently discarded here, creating a misleading API contract.
        val total = connection.prepareStatement(UPDATE_DAILY_FOCUS_MINUTES_SQL).use { ps ->
            ps.setString(1, key)
            ps.setString(2, endExclusive)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        connection.prepareStatement("""
            INSERT INTO daily_completions (date, focus_minutes) VALUES (?, ?)
            ON CONFLICT(date) DO UPDATE SET focus_minutes = excluded.focus_minutes
        """.trimIndent()).use { ps ->
            ps.setString(1, key); ps.setInt(2, total)
            ps.executeUpdate()
        }
    }

    /** Safe backup using SQLite's VACUUM INTO — produces a WAL-free, fully
     *  consistent snapshot even while the DB is actively used. */
    @Synchronized fun vacuumInto(destPath: String) {
        connection.createStatement().use { st ->
            st.execute("VACUUM INTO '${destPath.replace("'", "''")}'")
        }
    }

    @Synchronized fun clearAllTasks() {
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM tasks")
            statement.executeUpdate("DELETE FROM recurring_skips")
        }
    }

    @Synchronized fun clearUserActivity() {
        inTransaction {
            connection.createStatement().use { statement ->
                statement.executeUpdate("DELETE FROM focus_sessions")
                statement.executeUpdate("DELETE FROM daily_completions")
                statement.executeUpdate("DELETE FROM tasks")
                statement.executeUpdate("DELETE FROM recurring_skips")
                statement.executeUpdate("DELETE FROM daily_notes")
                statement.executeUpdate("DELETE FROM temptation_log")
            }
        }
    }

    @Synchronized fun getRecurringTemplates(): List<Task> {
        return connection.prepareStatement(
            "SELECT * FROM tasks WHERE recurring = 1 AND recurring_parent_id IS NULL ORDER BY created_at ASC"
        ).use { ps ->
            ps.executeQuery().use { rs ->
                val list = mutableListOf<Task>()
                while (rs.next()) list.add(rowToTask(rs))
                list
            }
        }
    }

    // ── Repeating-task series (schema v11) ──────────────────────────────────

    @Synchronized fun getTaskById(id: String): Task? {
        return connection.prepareStatement("SELECT * FROM tasks WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rowToTask(rs) else null }
        }
    }

    /** The series original plus every copy that was created from it. */
    @Synchronized fun countSeriesOccurrences(templateId: String): Int {
        return connection.prepareStatement(
            "SELECT COUNT(*) FROM tasks WHERE id = ? OR recurring_parent_id = ?"
        ).use { ps ->
            ps.setString(1, templateId)
            ps.setString(2, templateId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }

    /** Remember that series [parentId] must not auto-create a copy on [date] (the user deleted or moved it). */
    @Synchronized fun addRecurringSkip(parentId: String, date: LocalDate) {
        connection.prepareStatement(
            "INSERT OR IGNORE INTO recurring_skips (parent_id, skip_date) VALUES (?, ?)"
        ).use { ps ->
            ps.setString(1, parentId)
            ps.setString(2, date.format(dateFmt))
            ps.executeUpdate()
        }
    }

    /** Ids of the series that must not auto-create a copy on [date]. */
    @Synchronized fun getRecurringSkipParentIds(date: LocalDate): Set<String> {
        return connection.prepareStatement(
            "SELECT parent_id FROM recurring_skips WHERE skip_date = ?"
        ).use { ps ->
            ps.setString(1, date.format(dateFmt))
            ps.executeQuery().use { rs ->
                val ids = mutableSetOf<String>()
                while (rs.next()) ids.add(rs.getString(1))
                ids
            }
        }
    }

    /**
     * Ends a series: the original (kept as an ordinary task) and every still-open copy dated
     * [from] or later stop being "recurring". Past, completed and skipped copies are untouched.
     * Nothing is deleted.
     */
    @Synchronized fun stopRecurringSeries(templateId: String, from: LocalDate) {
        inTransaction {
            connection.prepareStatement(
                "UPDATE tasks SET recurring = 0, recurring_type = NULL WHERE id = ?"
            ).use { ps ->
                ps.setString(1, templateId)
                ps.executeUpdate()
            }
            connection.prepareStatement(
                "UPDATE tasks SET recurring = 0, recurring_type = NULL " +
                    "WHERE recurring_parent_id = ? AND completed = 0 AND skipped = 0 " +
                    "AND scheduled_date IS NOT NULL AND scheduled_date >= ?"
            ).use { ps ->
                ps.setString(1, templateId)
                ps.setString(2, from.format(dateFmt))
                ps.executeUpdate()
            }
        }
    }

    /**
     * Closes missed repeats: open repeat copies dated before [before] become "skipped" so they
     * stop piling up as Overdue. Never deletes anything. Returns how many rows were closed.
     */
    @Synchronized fun expireStaleSeriesCopies(before: LocalDate): Int {
        return connection.prepareStatement(
            "UPDATE tasks SET skipped = 1 WHERE recurring_parent_id IS NOT NULL " +
                "AND completed = 0 AND skipped = 0 " +
                "AND scheduled_date IS NOT NULL AND scheduled_date < ?"
        ).use { ps ->
            ps.setString(1, before.format(dateFmt))
            ps.executeUpdate()
        }
    }

    internal data class RecurringTaskRepairResult(
        val dryRun: Boolean,
        val duplicateGroups: Int,
        val rowsToMark: Int,
        val rowsMarked: Int
    )

    private data class RecurringTaskRepairRow(
        val id: String,
        val title: String,
        val scheduledTime: String?,
        val recurringType: String?,
        val createdAt: LocalDateTime
    )

    private data class RecurringTaskRepairKey(
        val title: String,
        val scheduledTime: String?,
        val recurringType: String?
    )

    private data class RecurringTaskRepairPlan(
        val duplicateGroups: Int,
        val links: List<Pair<String, String>>
    )

    /**
     * Identifies legacy recurring rows that appear to be generated copies.
     * The dry-run default is read-only. Applying this repair to a real profile
     * must wait until F15 provides verified backup support.
     */
    @Synchronized
    internal fun repairRecurringTaskParents(dryRun: Boolean = true): RecurringTaskRepairResult {
        fun findPlan(): RecurringTaskRepairPlan {
            val rows = connection.createStatement().use { statement ->
                statement.executeQuery(
                    """
                    SELECT id, title, scheduled_time, recurring_type, created_at
                    FROM tasks
                    WHERE recurring = 1 AND recurring_parent_id IS NULL
                    """.trimIndent()
                ).use { resultSet ->
                    buildList {
                        while (resultSet.next()) {
                            add(
                                RecurringTaskRepairRow(
                                    id = resultSet.getString("id"),
                                    title = resultSet.getString("title"),
                                    scheduledTime = resultSet.getString("scheduled_time"),
                                    recurringType = resultSet.getString("recurring_type"),
                                    createdAt = LocalDateTime.parse(resultSet.getString("created_at"), dtFmt)
                                )
                            )
                        }
                    }
                }
            }
            val groups = rows.groupBy { row ->
                RecurringTaskRepairKey(
                    title = row.title.trim().lowercase(Locale.ROOT),
                    scheduledTime = row.scheduledTime,
                    recurringType = row.recurringType?.lowercase(Locale.ROOT)
                )
            }.values.filter { it.size > 1 }

            val links = groups.flatMap { group ->
                val template = group.minWith(compareBy<RecurringTaskRepairRow>({ it.createdAt }, { it.id }))
                group.asSequence()
                    .filter { it.id != template.id }
                    .map { duplicate -> duplicate.id to template.id }
                    .toList()
            }
            return RecurringTaskRepairPlan(groups.size, links)
        }

        val (plan, rowsMarked) = if (dryRun) {
            findPlan() to 0
        } else {
            inTransaction {
                val currentPlan = findPlan()
                var marked = 0
                connection.prepareStatement(
                    """
                    UPDATE tasks
                    SET recurring_parent_id = ?
                    WHERE id = ? AND recurring = 1 AND recurring_parent_id IS NULL
                    """.trimIndent()
                ).use { statement ->
                    currentPlan.links.forEach { (duplicateId, templateId) ->
                        statement.setString(1, templateId)
                        statement.setString(2, duplicateId)
                        check(statement.executeUpdate() == 1) {
                            "Recurring task repair could not mark a planned duplicate row"
                        }
                        marked++
                    }
                }
                currentPlan to marked
            }
        }

        return RecurringTaskRepairResult(
            dryRun = dryRun,
            duplicateGroups = plan.duplicateGroups,
            rowsToMark = plan.links.size,
            rowsMarked = rowsMarked
        )
    }

    // ── Sessions ──────────────────────────────────────────────────────────────

    @Synchronized fun insertSession(session: FocusSession) {
        // Transaction: the session row and the daily-focus-minutes update must be atomic.
        // A crash between them leaves the session saved but the daily total permanently stale.
        inTransaction {
            connection.prepareStatement("""
                INSERT OR REPLACE INTO focus_sessions
                (id, task_id, task_name, start_time, end_time, planned_minutes,
                 actual_minutes, completed, interrupted, notes)
                VALUES (?,?,?,?,?,?,?,?,?,?)
            """.trimIndent()).use { ps ->
                ps.setString(1, session.id)
                ps.setString(2, session.taskId)
                ps.setString(3, session.taskName)
                ps.setString(4, session.startTime.format(dtFmt))
                ps.setString(5, session.endTime?.format(dtFmt))
                ps.setInt(6, session.plannedMinutes)
                ps.setInt(7, session.actualMinutes)
                ps.setInt(8, if (session.completed) 1 else 0)
                ps.setInt(9, if (session.interrupted) 1 else 0)
                ps.setString(10, session.notes)
                ps.executeUpdate()
            }
            // Every session that logged time counts, completed or stopped early.
            if (session.actualMinutes > 0) {
                updateDailyFocusMinutes(session.startTime.toLocalDate())
            }
        }
    }

    @Synchronized fun getRecentSessions(limit: Int = 50): List<FocusSession> {
        return connection.prepareStatement(
            "SELECT * FROM focus_sessions ORDER BY start_time DESC LIMIT ?"
        ).use { ps ->
            ps.setInt(1, limit)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<FocusSession>()
                while (rs.next()) list.add(rowToSession(rs))
                list
            }
        }
    }

    @Synchronized fun getSessionsInDateRange(start: LocalDate, end: LocalDate): List<FocusSession> {
        return connection.prepareStatement(SESSIONS_IN_DATE_RANGE_SQL).use { ps ->
            ps.setString(1, start.format(dateFmt))
            ps.setString(2, end.plusDays(1).format(dateFmt))
            ps.executeQuery().use { rs ->
                val list = mutableListOf<FocusSession>()
                while (rs.next()) list.add(rowToSession(rs))
                list
            }
        }
    }

    @Synchronized fun getTotalFocusMinutesToday(): Int {
        val today = LocalDate.now()
        return connection.prepareStatement(TOTAL_FOCUS_MINUTES_TODAY_SQL).use { ps ->
            ps.setString(1, today.format(dateFmt))
            ps.setString(2, today.plusDays(1).format(dateFmt))
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
    }

    @Synchronized fun getAllTimeFocusMinutes(): Int {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT COALESCE(SUM(actual_minutes), 0) FROM focus_sessions WHERE actual_minutes > 0"
            ).use { if (it.next()) it.getInt(1) else 0 }
        }
    }

    @Synchronized fun getAllTimeFocusSessions(): Int {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT COUNT(*) FROM focus_sessions WHERE completed = 1"
            ).use { if (it.next()) it.getInt(1) else 0 }
        }
    }

    @Synchronized fun getFocusMinutesByDay(days: Int = 7): List<DayFocusStats> {
        val today = LocalDate.now()
        if (days <= 0) return emptyList()
        val requestedDates = (days - 1 downTo 0).map { today.minusDays(it.toLong()) }
        val startDate = requestedDates.first()
        val totalsByDate = connection.prepareStatement(FOCUS_MINUTES_BY_DAY_SQL).use { ps ->
            ps.setString(1, startDate.format(dateFmt))
            ps.setString(2, today.plusDays(1).format(dateFmt))
            ps.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        put(rs.getString("day"), rs.getInt("mins") to rs.getInt("cnt"))
                    }
                }
            }
        }
        return requestedDates.map { date ->
            val result = totalsByDate[date.format(dateFmt)] ?: (0 to 0)
            DayFocusStats(date = date, totalMinutes = result.first, sessionsCount = result.second)
        }
    }

    @Synchronized fun getRecentDayCompletions(days: Int = 84): List<DayCompletionStats> {
        if (days <= 0) return emptyList()
        val today = LocalDate.now()
        val requestedDates = (days - 1 downTo 0).map { today.minusDays(it.toLong()) }
        val valuesByDate = connection.prepareStatement(RECENT_DAY_COMPLETIONS_SQL).use { ps ->
            ps.setString(1, requestedDates.first().format(dateFmt))
            ps.setString(2, today.plusDays(1).format(dateFmt))
            ps.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        put(
                            rs.getString("date"),
                            Triple(
                                rs.getInt("completed_count"),
                                rs.getInt("total_count"),
                                rs.getInt("focus_minutes")
                            )
                        )
                    }
                }
            }
        }
        return requestedDates.map { date ->
            val row = valuesByDate[date.format(dateFmt)] ?: Triple(0, 0, 0)
            DayCompletionStats(date, row.first, row.second, row.third)
        }
    }

    @Synchronized fun clearAllSessions() {
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM focus_sessions")
        }
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM daily_completions")
        }
    }

    // ── Block Rules ───────────────────────────────────────────────────────────

    @Synchronized fun getBlockRules(): List<BlockRule> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM block_rules ORDER BY display_name"
            ).use { rs ->
                val list = mutableListOf<BlockRule>(); while (rs.next()) list.add(rowToBlockRule(rs)); list
            // Defensive dedup: legacy DBs may have rows with duplicate IDs or duplicate
            // process_name values (pre-UNIQUE-constraint schema). distinctBy on both fields
            // ensures the LazyColumn key is always unique even on corrupt/migrated data.
            }.distinctBy { it.id }.distinctBy { it.processName }
        }
    }

    @Synchronized fun getEnabledBlockProcesses(): Set<String> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT process_name FROM block_rules WHERE enabled = 1"
            ).use { rs ->
                val set = mutableSetOf<String>(); while (rs.next()) set.add(rs.getString("process_name").lowercase()); set
            }
        }
    }

    @Synchronized fun upsertBlockRule(rule: BlockRule) {
        connection.prepareStatement("""
            INSERT OR REPLACE INTO block_rules (id, process_name, display_name, enabled, block_network)
            VALUES (?,?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, rule.id); ps.setString(2, rule.processName)
            ps.setString(3, rule.displayName); ps.setInt(4, if (rule.enabled) 1 else 0)
            ps.setInt(5, if (rule.blockNetwork) 1 else 0); ps.executeUpdate()
        }
    }

    @Synchronized fun deleteBlockRule(id: String) {
        connection.prepareStatement("DELETE FROM block_rules WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    // ── Block Schedules ───────────────────────────────────────────────────────

    @Synchronized fun getBlockSchedules(): List<BlockSchedule> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM block_schedules ORDER BY name"
            ).use { rs ->
                val list = mutableListOf<BlockSchedule>()
                while (rs.next()) list.add(rowToSchedule(rs))
                list
            }
        }
    }

    @Synchronized fun upsertBlockSchedule(s: BlockSchedule) {
        // Keep legacy invalid rows readable so they can be disabled or deleted,
        // but never allow an enabled schedule with an unrepresentable time to
        // be written back to the database.
        if (s.enabled) {
            require(s.hasValidTimeRange()) {
                "Enabled block schedule has invalid time: " +
                    "${s.startHour}:${s.startMinute}–${s.endHour}:${s.endMinute}"
            }
        }
        connection.prepareStatement("""
            INSERT OR REPLACE INTO block_schedules
            (id, name, days_of_week, start_hour, start_minute, end_hour, end_minute, enabled, process_names)
            VALUES (?,?,?,?,?,?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, s.id); ps.setString(2, s.name)
            ps.setString(3, s.daysOfWeek.joinToString(","))
            ps.setInt(4, s.startHour); ps.setInt(5, s.startMinute)
            ps.setInt(6, s.endHour); ps.setInt(7, s.endMinute)
            ps.setInt(8, if (s.enabled) 1 else 0)
            ps.setString(9, s.processNames.joinToString(","))
            ps.executeUpdate()
        }
    }

    @Synchronized fun deleteBlockSchedule(id: String) {
        connection.prepareStatement("DELETE FROM block_schedules WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    // ── Daily Allowances ──────────────────────────────────────────────────────

    @Synchronized fun getDailyAllowances(): List<DailyAllowance> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM daily_allowances ORDER BY display_name"
            ).use { rs ->
                val list = mutableListOf<DailyAllowance>()
                while (rs.next()) list.add(DailyAllowance(
                    normalizeProcessKey(rs.getString("process_name")),
                    rs.getString("display_name"),
                    rs.getInt("allowance_minutes")
                ))
                list
            // Defensive dedup: legacy DBs may have process_name duplicates if the table
            // was originally created without the PRIMARY KEY constraint. Dedup here
            // prevents the Compose key("discord.exe") crash in DashboardScreen.
            }.distinctBy { it.processName }
        }
    }

    @Synchronized fun upsertDailyAllowance(a: DailyAllowance) {
        connection.prepareStatement("""
            INSERT OR REPLACE INTO daily_allowances (process_name, display_name, allowance_minutes)
            VALUES (?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, normalizeProcessKey(a.processName)); ps.setString(2, a.displayName)
            ps.setInt(3, a.allowanceMinutes); ps.executeUpdate()
        }
    }

    @Synchronized fun deleteDailyAllowance(processName: String) {
        connection.prepareStatement("DELETE FROM daily_allowances WHERE process_name = ?").use { ps ->
            ps.setString(1, normalizeProcessKey(processName)); ps.executeUpdate()
        }
    }

    // ── Daily Usage (persists allowance counters across reboots) ──────────────

    @Synchronized fun getDailyUsage(date: LocalDate): Map<String, Long> {
        if (!isReady) return emptyMap()
        return connection.prepareStatement(
            "SELECT process_name, seconds_used FROM daily_usage WHERE date = ?"
        ).use { ps ->
            ps.setString(1, date.format(dateFmt))
            ps.executeQuery().use { rs ->
                val map = mutableMapOf<String, Long>()
                while (rs.next()) map[normalizeProcessKey(rs.getString("process_name"))] = rs.getLong("seconds_used")
                map
            }
        }
    }

    @Synchronized fun upsertDailyUsage(date: LocalDate, processName: String, seconds: Long) {
        if (!isReady) return
        connection.prepareStatement("""
            INSERT INTO daily_usage (date, process_name, seconds_used)
            VALUES (?, ?, ?)
            ON CONFLICT(date, process_name) DO UPDATE
            SET seconds_used = MAX(daily_usage.seconds_used, excluded.seconds_used)
        """.trimIndent()).use { ps ->
            ps.setString(1, date.format(dateFmt))
            ps.setString(2, normalizeProcessKey(processName))
            ps.setLong(3, seconds)
            ps.executeUpdate()
        }
    }

    @Synchronized fun deleteDailyUsageBefore(date: LocalDate) {
        if (!isReady) return
        connection.prepareStatement("DELETE FROM daily_usage WHERE date < ?").use { ps ->
            ps.setString(1, date.format(dateFmt))
            ps.executeUpdate()
        }
    }

    // ── Settings ──────────────────────────────────────────────────────────────

    internal sealed interface SettingRead {
        data class Present(val value: String) : SettingRead
        data object Absent : SettingRead
        data class Unreadable(val cause: Throwable) : SettingRead
    }

    internal sealed interface SettingWrite {
        data object Ok : SettingWrite
        data class Failed(val cause: Throwable) : SettingWrite
    }

    @Synchronized
    internal fun readSetting(key: String): SettingRead {
        val testStore = settingsStoreForTest
        if (testStore == null && !isReady) {
            return SettingRead.Unreadable(unavailable())
        }

        return try {
            testStore?.let { return it.readSetting(key) }
            connection.prepareStatement("SELECT value FROM settings WHERE key = ?").use { ps ->
                ps.setString(1, key)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getString("value")?.let(SettingRead::Present) ?: SettingRead.Absent
                    } else {
                        SettingRead.Absent
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            SettingRead.Unreadable(failure)
        }
    }

    @Synchronized
    internal fun writeSetting(key: String, value: String): SettingWrite {
        val testStore = settingsStoreForTest
        if (testStore == null && !isReady) {
            return SettingWrite.Failed(unavailable())
        }

        return try {
            testStore?.let { return it.writeSetting(key, value) }
            connection.prepareStatement("INSERT OR REPLACE INTO settings (key, value) VALUES (?,?)").use { ps ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.executeUpdate()
            }
            SettingWrite.Ok
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            SettingWrite.Failed(failure)
        }
    }

    @Synchronized
    internal fun writeSettings(pairs: Map<String, String>): SettingWrite {
        val testStore = settingsStoreForTest
        if (testStore == null && !isReady) {
            return SettingWrite.Failed(unavailable())
        }

        return try {
            testStore?.let { return it.writeSettings(pairs) }
            inTransaction {
                pairs.forEach { (key, value) ->
                    connection.prepareStatement(
                        "INSERT OR REPLACE INTO settings (key, value) VALUES (?,?)"
                    ).use { ps ->
                        ps.setString(1, key)
                        ps.setString(2, value)
                        ps.executeUpdate()
                    }
                }
            }
            SettingWrite.Ok
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            SettingWrite.Failed(failure)
        }
    }

    internal sealed interface SettingReadResult {
        data class Found(val value: String) : SettingReadResult
        data object Missing : SettingReadResult
        data object NotReady : SettingReadResult
        data class Unreadable(val failure: Throwable) : SettingReadResult
    }

    /**
     * Typed read used only by the one-time telemetry-consent migration. Unlike
     * getSetting(), this keeps a missing setting distinct from a failed read.
     */
    @Synchronized
    internal fun readSettingForConsentMigration(key: String): SettingReadResult {
        if (!isReady) return SettingReadResult.NotReady
        return try {
            connection.prepareStatement("SELECT value FROM settings WHERE key = ?").use { ps ->
                ps.setString(1, key)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getString("value")?.let(SettingReadResult::Found)
                            ?: SettingReadResult.Missing
                    } else {
                        SettingReadResult.Missing
                    }
                }
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            throw fatal
        } catch (failure: Throwable) {
            SettingReadResult.Unreadable(failure)
        }
    }

    @Synchronized fun getSetting(key: String): String? {
        if (!isReady) return null
        return try {
            connection.prepareStatement("SELECT value FROM settings WHERE key = ?").use { ps ->
                ps.setString(1, key)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString("value") else null }
            }
        } catch (_: Exception) { null }
    }

    /**
     * Marks persisted unfinished sessions as interrupted without deleting rows.
     * Dry-run is the safe default. Applying this to a real profile must wait for
     * F15's verified backup support; no startup caller is wired yet.
     */
    @Synchronized
    internal fun reconcileOrphanFocusSessions(dryRun: Boolean = true): Int {
        if (dryRun) {
            return connection.prepareStatement(
                "SELECT COUNT(*) FROM focus_sessions WHERE end_time IS NULL AND completed = 0"
            ).use { statement ->
                statement.executeQuery().use { resultSet ->
                    if (resultSet.next()) resultSet.getInt(1) else 0
                }
            }
        }

        return inTransaction {
            connection.prepareStatement(
                """
                UPDATE focus_sessions
                SET end_time = start_time, interrupted = 1
                WHERE end_time IS NULL AND completed = 0
                """.trimIndent()
            ).use { it.executeUpdate() }
        }
    }

    /**
     * Returns true for a persisted unfinished focus session started within the
     * last 12 hours. The uninstall wizard runs in a separate JVM, so it cannot
     * inspect FocusSessionService's in-memory StateFlow.
     */
    @Synchronized
    fun hasUnfinishedFocusSession(now: LocalDateTime = LocalDateTime.now()): Boolean {
        if (!isReady) return false
        return try {
            connection.prepareStatement(
                """
                SELECT 1
                FROM focus_sessions
                WHERE end_time IS NULL AND completed = 0 AND start_time >= ?
                LIMIT 1
                """.trimIndent()
            ).use { ps ->
                ps.setString(
                    1,
                    now.minusHours(UNFINISHED_FOCUS_SESSION_MAX_AGE_HOURS).format(dtFmt)
                )
                ps.executeQuery().use { rs -> rs.next() }
            }
        } catch (_: Exception) {
            false
        }
    }

    internal data class OpenFocusSession(val id: String, val startTime: LocalDateTime, val plannedMinutes: Int)

    /** Focus sessions that were never given an end. */
    @Synchronized
    internal fun getOpenFocusSessions(): List<OpenFocusSession> {
        if (!isReady) return emptyList()
        return try {
            connection.prepareStatement(
                "SELECT id, start_time, planned_minutes FROM focus_sessions WHERE end_time IS NULL AND completed = 0"
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val start = runCatching { LocalDateTime.parse(rs.getString(2), dtFmt) }.getOrNull()
                            if (start != null) add(OpenFocusSession(rs.getString(1), start, rs.getInt(3)))
                        }
                    }
                }
            }
        } catch (_: Exception) { emptyList() }
    }

    @Synchronized
    internal fun closeOpenFocusSession(id: String) {
        if (!isReady) return
        try {
            connection.prepareStatement(
                "UPDATE focus_sessions SET end_time = start_time, interrupted = 1 WHERE id = ? AND end_time IS NULL"
            ).use { ps -> ps.setString(1, id); ps.executeUpdate() }
        } catch (_: Exception) {}
    }

    @Synchronized fun setSetting(key: String, value: String) {
        if (!isReady) return
        try {
            connection.prepareStatement("INSERT OR REPLACE INTO settings (key, value) VALUES (?,?)").use { ps ->
                ps.setString(1, key); ps.setString(2, value); ps.executeUpdate()
            }
        } catch (_: Exception) {}
    }

    // ── Keyword Blocker ───────────────────────────────────────────────────────

    fun getBlockedKeywords(): List<String> {
        val raw = getSetting("blocked_keywords") ?: return emptyList()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    @Synchronized fun setBlockedKeywords(keywords: List<String>) {
        setSetting("blocked_keywords", keywords.joinToString(","))
    }

    fun isKeywordBlockerEnabled(): Boolean = getSetting("keyword_blocker_enabled") == "true"
    fun setKeywordBlockerEnabled(enabled: Boolean) = setSetting("keyword_blocker_enabled", if (enabled) "true" else "false")

    // ── Streak ────────────────────────────────────────────────────────────────

    @Synchronized fun getCurrentStreak(): Int {
        val rows = connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT date FROM daily_completions WHERE completed_count > 0 ORDER BY date DESC"
            ).use { rs ->
                val l = mutableListOf<LocalDate>()
                while (rs.next()) l.add(LocalDate.parse(rs.getString("date"), dateFmt))
                l
            }
        }
        if (rows.isEmpty()) return 0
        var streak = 0
        var expected = LocalDate.now()
        for (date in rows) {
            if (date == expected) { streak++; expected = expected.minusDays(1) }
            else if (date == LocalDate.now().minusDays(1) && streak == 0) { expected = date.minusDays(1); streak++ }
            else break
        }
        return streak
    }

    @Synchronized fun getBestStreak(): Int {
        val rows = connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT date FROM daily_completions WHERE completed_count > 0 ORDER BY date ASC"
            ).use { rs ->
                val l = mutableListOf<LocalDate>()
                while (rs.next()) l.add(LocalDate.parse(rs.getString("date"), dateFmt))
                l
            }
        }
        if (rows.isEmpty()) return 0
        var best = 0; var current = 0; var prev: LocalDate? = null
        for (date in rows) {
            current = if (prev != null && date == prev.plusDays(1)) current + 1 else 1
            if (current > best) best = current
            prev = date
        }
        return best
    }

    // ── Temptation Log ────────────────────────────────────────────────────────

    @Synchronized fun logTemptation(processName: String, displayName: String) {
        connection.prepareStatement(
            "INSERT INTO temptation_log (process_name, display_name, timestamp) VALUES (?,?,?)"
        ).use { ps ->
            ps.setString(1, processName); ps.setString(2, displayName)
            ps.setString(3, LocalDateTime.now().format(dtFmt)); ps.executeUpdate()
        }
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "DELETE FROM temptation_log WHERE id NOT IN (SELECT id FROM temptation_log ORDER BY id DESC LIMIT 1000)"
            )
        }
    }

    @Synchronized fun getTemptationLog(sinceDays: Int = 7): List<TemptationEntry> {
        val cutoff = LocalDateTime.now().minusDays(sinceDays.toLong()).format(dtFmt)
        return connection.prepareStatement(
            "SELECT * FROM temptation_log WHERE timestamp >= ? ORDER BY timestamp DESC"
        ).use { ps ->
            ps.setString(1, cutoff)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<TemptationEntry>()
                while (rs.next()) list.add(TemptationEntry(
                    rs.getString("process_name"), rs.getString("display_name"),
                    LocalDateTime.parse(rs.getString("timestamp"), dtFmt)
                ))
                list
            }
        }
    }

    @Synchronized fun clearTemptationLog() {
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM temptation_log")
        }
    }

    // ── Daily Notes ───────────────────────────────────────────────────────────

    @Synchronized fun getNote(date: LocalDate): DailyNote? {
        return connection.prepareStatement("SELECT * FROM daily_notes WHERE date = ?").use { ps ->
            ps.setString(1, date.format(dateFmt))
            ps.executeQuery().use { rs ->
                if (rs.next()) DailyNote(
                    LocalDate.parse(rs.getString("date"), dateFmt),
                    rs.getString("content"), rs.getInt("mood").coerceIn(1, 5),
                    LocalDateTime.parse(rs.getString("updated_at"), dtFmt)
                ) else null
            }
        }
    }

    @Synchronized fun upsertNote(note: DailyNote) {
        require(note.mood in 1..5) { "Daily note mood must be between 1 and 5" }
        connection.prepareStatement("""
            INSERT OR REPLACE INTO daily_notes (date, content, mood, updated_at) VALUES (?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, note.date.format(dateFmt)); ps.setString(2, note.content)
            ps.setInt(3, note.mood); ps.setString(4, note.updatedAt.format(dtFmt))
            ps.executeUpdate()
        }
    }

    @Synchronized fun clearNotes() {
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM daily_notes")
        }
    }

    // ── Weekly Report ─────────────────────────────────────────────────────────

    @Synchronized fun getSessionsInRange(startDate: String, endDate: String): List<FocusSession> {
        return connection.prepareStatement(SESSIONS_IN_RANGE_SQL).use { ps ->
            ps.setString(1, startDate); ps.setString(2, exclusiveEndDate(endDate))
            ps.executeQuery().use { rs ->
                val list = mutableListOf<FocusSession>()
                while (rs.next()) list.add(rowToSession(rs))
                list
            }
        }
    }

    @Synchronized fun getCompletedTasksInRange(startDate: String, endDate: String): Int {
        return connection.prepareStatement(COMPLETED_TASKS_IN_RANGE_SQL).use { ps ->
            ps.setString(1, startDate); ps.setString(2, exclusiveEndDate(endDate))
            ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
        }
    }

    @Synchronized fun getTemptationsInRange(startDate: String, endDate: String): Int {
        return connection.prepareStatement(TEMPTATIONS_IN_RANGE_SQL).use { ps ->
            ps.setString(1, startDate); ps.setString(2, exclusiveEndDate(endDate))
            ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
        }
    }

    @Synchronized fun getTemptationBreakdownInRange(
        startDate: String,
        endDate: String,
        limit: Int = 5
    ): List<Pair<String, Int>> {
        return connection.prepareStatement(TEMPTATION_BREAKDOWN_IN_RANGE_SQL).use { ps ->
            ps.setString(1, startDate)
            ps.setString(2, exclusiveEndDate(endDate))
            ps.setInt(3, limit)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<Pair<String, Int>>()
                while (rs.next()) list.add(rs.getString("display_name") to rs.getInt("cnt"))
                list
            }
        }
    }

    // ── Habits ────────────────────────────────────────────────────────────────

    @Synchronized fun getHabits(): List<Habit> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM habits ORDER BY created_at ASC"
            ).use { rs ->
                val list = mutableListOf<Habit>()
                while (rs.next()) list.add(Habit(
                    id        = rs.getString("id"),
                    name      = rs.getString("name"),
                    emoji     = rs.getString("emoji") ?: "✅",
                    createdAt = LocalDate.parse(rs.getString("created_at"), dateFmt)
                ))
                list
            }
        }
    }

    @Synchronized fun upsertHabit(habit: Habit) {
        connection.prepareStatement(
            "INSERT OR REPLACE INTO habits (id, name, emoji, created_at) VALUES (?,?,?,?)"
        ).use { ps ->
            ps.setString(1, habit.id)
            ps.setString(2, habit.name)
            ps.setString(3, habit.emoji)
            ps.setString(4, habit.createdAt.format(dateFmt))
            ps.executeUpdate()
        }
    }

    @Synchronized fun deleteHabit(id: String) {
        // Transaction: habit row + its entries must be deleted atomically.
        // A crash between the two DELETEs leaves orphaned entries that can never be cleaned.
        inTransaction {
            connection.prepareStatement("DELETE FROM habits WHERE id = ?").use { ps ->
                ps.setString(1, id); ps.executeUpdate()
            }
            connection.prepareStatement("DELETE FROM habit_entries WHERE habit_id = ?").use { ps ->
                ps.setString(1, id); ps.executeUpdate()
            }
        }
    }

    @Synchronized fun getHabitEntries(habitId: String, since: LocalDate): List<HabitEntry> {
        return connection.prepareStatement(
            "SELECT * FROM habit_entries WHERE habit_id = ? AND date >= ? ORDER BY date ASC"
        ).use { ps ->
            ps.setString(1, habitId)
            ps.setString(2, since.format(dateFmt))
            ps.executeQuery().use { rs ->
                val list = mutableListOf<HabitEntry>()
                while (rs.next()) list.add(HabitEntry(
                    habitId = rs.getString("habit_id"),
                    date    = LocalDate.parse(rs.getString("date"), dateFmt),
                    done    = rs.getInt("done") == 1
                ))
                list
            }
        }
    }

    @Synchronized fun setHabitEntry(habitId: String, date: LocalDate, done: Boolean) {
        if (done) {
            connection.prepareStatement(
                "INSERT OR REPLACE INTO habit_entries (habit_id, date, done) VALUES (?,?,1)"
            ).use { ps ->
                ps.setString(1, habitId); ps.setString(2, date.format(dateFmt))
                ps.executeUpdate()
            }
        } else {
            connection.prepareStatement(
                "DELETE FROM habit_entries WHERE habit_id = ? AND date = ?"
            ).use { ps ->
                ps.setString(1, habitId); ps.setString(2, date.format(dateFmt))
                ps.executeUpdate()
            }
        }
    }

    @Synchronized fun getHabitStreak(habitId: String): Int {
        val rows = connection.prepareStatement(
            "SELECT date FROM habit_entries WHERE habit_id = ? AND done = 1 ORDER BY date DESC LIMIT 90"
        ).use { ps ->
            ps.setString(1, habitId)
            ps.executeQuery().use { rs ->
                val l = mutableListOf<LocalDate>()
                while (rs.next()) l.add(LocalDate.parse(rs.getString("date"), dateFmt))
                l
            }
        }
        if (rows.isEmpty()) return 0
        var streak = 0
        var expected = LocalDate.now()
        for (date in rows) {
            if (date == expected) { streak++; expected = expected.minusDays(1) }
            else break
        }
        return streak
    }

    // ── Network Cutoff Rules ──────────────────────────────────────────────────

    @Synchronized fun getNetworkCutoffRules(): List<NetworkCutoffRule> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM network_cutoff_rules ORDER BY pattern"
            ).use { rs ->
                val list = mutableListOf<NetworkCutoffRule>()
                while (rs.next()) list.add(rowToNetworkCutoffRule(rs))
                list
            }
        }
    }

    @Synchronized fun getEnabledNetworkCutoffRules(): List<NetworkCutoffRule> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM network_cutoff_rules WHERE enabled = 1"
            ).use { rs ->
                val list = mutableListOf<NetworkCutoffRule>()
                while (rs.next()) list.add(rowToNetworkCutoffRule(rs))
                list
            }
        }
    }

    @Synchronized fun upsertNetworkCutoffRule(rule: NetworkCutoffRule) {
        connection.prepareStatement("""
            INSERT OR REPLACE INTO network_cutoff_rules
            (id, pattern, mode, target_process, target_display_name, enabled)
            VALUES (?,?,?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, rule.id)
            ps.setString(2, rule.pattern)
            ps.setString(3, rule.mode.name)
            ps.setString(4, rule.targetProcess)
            ps.setString(5, rule.targetDisplayName)
            ps.setInt(6, if (rule.enabled) 1 else 0)
            ps.executeUpdate()
        }
    }

    @Synchronized fun setNetworkCutoffRuleEnabled(id: String, enabled: Boolean) {
        connection.prepareStatement(
            "UPDATE network_cutoff_rules SET enabled = ? WHERE id = ?"
        ).use { ps -> ps.setInt(1, if (enabled) 1 else 0); ps.setString(2, id); ps.executeUpdate() }
    }

    @Synchronized fun deleteNetworkCutoffRule(id: String) {
        connection.prepareStatement("DELETE FROM network_cutoff_rules WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    // ── Custom Block Presets ──────────────────────────────────────────────────

    @Synchronized fun getCustomBlockPresets(): List<CustomBlockPreset> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM custom_block_presets ORDER BY created_at DESC"
            ).use { rs ->
                val list = mutableListOf<CustomBlockPreset>()
                while (rs.next()) list.add(rowToCustomBlockPreset(rs))
                list
            }
        }
    }

    @Synchronized fun upsertCustomBlockPreset(preset: CustomBlockPreset) {
        connection.prepareStatement("""
            INSERT OR REPLACE INTO custom_block_presets
            (id, name, emoji, process_names, created_at)
            VALUES (?,?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, preset.id)
            ps.setString(2, preset.name)
            ps.setString(3, preset.emoji)
            ps.setString(4, preset.processNames.joinToString(","))
            ps.setString(5, preset.createdAt.format(dtFmt))
            ps.executeUpdate()
        }
    }

    @Synchronized fun deleteCustomBlockPreset(id: String) {
        connection.prepareStatement("DELETE FROM custom_block_presets WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    // ── Focus Launcher Presets ─────────────────────────────────────────────────

    @Synchronized fun getFocusLauncherPresets(): List<FocusLauncherPreset> {
        return connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT * FROM focus_launcher_presets ORDER BY created_at DESC"
            ).use { rs ->
                val list = mutableListOf<FocusLauncherPreset>()
                while (rs.next()) list.add(rowToFocusLauncherPreset(rs))
                list
            }
        }
    }

    @Synchronized fun upsertFocusLauncherPreset(preset: FocusLauncherPreset) {
        connection.prepareStatement("""
            INSERT OR REPLACE INTO focus_launcher_presets
            (id, name, process_names, created_at)
            VALUES (?,?,?,?)
        """.trimIndent()).use { ps ->
            ps.setString(1, preset.id)
            ps.setString(2, preset.name)
            ps.setString(3, preset.processNames.joinToString(","))
            ps.setString(4, preset.createdAt.format(dtFmt))
            ps.executeUpdate()
        }
    }

    @Synchronized fun deleteFocusLauncherPreset(id: String) {
        connection.prepareStatement("DELETE FROM focus_launcher_presets WHERE id = ?").use { ps ->
            ps.setString(1, id); ps.executeUpdate()
        }
    }

    // ── Focus Launcher session recovery ────────────────────────────────────────

    @Synchronized fun getFocusLauncherSession(): FocusLauncherSession? {
        if (!isReady) return null

        var session: FocusLauncherSession? = null
        connection.prepareStatement(
            "SELECT * FROM focus_launcher_session WHERE id = 1"
        ).use { ps ->
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    session = FocusLauncherSession(
                        apps = emptyList(),
                        sessionStartMs = rs.getLong("session_start_ms"),
                        sessionEndMs = rs.getLong("session_end_ms"),
                        breaksTotal = rs.getInt("breaks_total"),
                        breaksUsed = rs.getInt("breaks_used"),
                        breakDurationSeconds = rs.getInt("break_duration_seconds"),
                        breakSecondsAccumulated = rs.getLong("break_seconds_accumulated"),
                        hardLocked = rs.getInt("hard_locked") != 0,
                        breakActive = rs.getInt("break_active") != 0,
                        breakEndMs = rs.getLong("break_end_ms"),
                        pinHash = rs.getString("pin_hash")
                    )
                }
            }
        }
        val storedSession = session ?: return null

        val apps = connection.prepareStatement(
            """
            SELECT process_name, display_name, exe_path
            FROM focus_launcher_session_apps
            WHERE session_id = 1
            ORDER BY position ASC
            """.trimIndent()
        ).use { ps ->
            ps.executeQuery().use { rs ->
                val list = mutableListOf<FocusLauncherSessionApp>()
                while (rs.next()) {
                    list.add(
                        FocusLauncherSessionApp(
                            processName = rs.getString("process_name"),
                            displayName = rs.getString("display_name"),
                            exePath = rs.getString("exe_path")
                        )
                    )
                }
                list
            }
        }

        return storedSession.copy(apps = apps)
    }

    /**
     * Replaces the complete recoverable launcher state in one transaction.
     * The session row and its app rows can never be observed half-written.
     */
    @Synchronized fun saveFocusLauncherSession(session: FocusLauncherSession) {
        if (!isReady) return

        inTransaction {
            connection.prepareStatement(
                "INSERT OR REPLACE INTO focus_launcher_session " +
                    "(id, session_start_ms, session_end_ms, breaks_total, breaks_used, " +
                    "break_duration_seconds, break_seconds_accumulated, hard_locked, " +
                    "break_active, break_end_ms, pin_hash) VALUES (1,?,?,?,?,?,?,?,?,?,?)"
            ).use { ps ->
                ps.setLong(1, session.sessionStartMs)
                ps.setLong(2, session.sessionEndMs)
                ps.setInt(3, session.breaksTotal)
                ps.setInt(4, session.breaksUsed)
                ps.setInt(5, session.breakDurationSeconds)
                ps.setLong(6, session.breakSecondsAccumulated)
                ps.setInt(7, if (session.hardLocked) 1 else 0)
                ps.setInt(8, if (session.breakActive) 1 else 0)
                ps.setLong(9, session.breakEndMs)
                ps.setString(10, session.pinHash)
                ps.executeUpdate()
            }

            connection.prepareStatement(
                "DELETE FROM focus_launcher_session_apps WHERE session_id = 1"
            ).use { it.executeUpdate() }

            connection.prepareStatement(
                """
                INSERT INTO focus_launcher_session_apps
                    (session_id, position, process_name, display_name, exe_path)
                VALUES (1, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                session.apps.forEachIndexed { index, app ->
                    ps.setInt(1, index)
                    ps.setString(2, app.processName)
                    ps.setString(3, app.displayName)
                    ps.setString(4, app.exePath)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    @Synchronized fun clearFocusLauncherSession() {
        if (!isReady) return

        inTransaction {
            connection.prepareStatement(
                "DELETE FROM focus_launcher_session_apps WHERE session_id = 1"
            ).use { it.executeUpdate() }
            connection.prepareStatement(
                "DELETE FROM focus_launcher_session WHERE id = 1"
            ).use { it.executeUpdate() }
        }
    }

    // ── Row mappers ───────────────────────────────────────────────────────────

    private fun rowToTask(rs: java.sql.ResultSet): Task = Task(
        id                = rs.getString("id"),
        title             = rs.getString("title"),
        description       = rs.getString("description") ?: "",
        durationMinutes   = rs.getInt("duration_minutes"),
        scheduledDate     = rs.getString("scheduled_date")?.let { LocalDate.parse(it, dateFmt) },
        scheduledTime     = rs.getString("scheduled_time"),
        completed         = rs.getInt("completed") == 1,
        skipped           = rs.getInt("skipped") == 1,
        recurring         = rs.getInt("recurring") == 1,
        recurringType     = rs.getString("recurring_type"),
        priority          = rs.getString("priority") ?: "medium",
        tags              = rs.getString("tags")?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
        createdAt         = LocalDateTime.parse(rs.getString("created_at"), dtFmt),
        completedAt       = rs.getString("completed_at")?.let { LocalDateTime.parse(it, dtFmt) },
        focusMode         = rs.getInt("focus_mode") == 1,
        focusIntensity    = rs.getString("focus_intensity") ?: "standard",
        focusBlockedApps  = try { rs.getString("focus_blocked_apps")?.split(",")?.filter { it.isNotBlank() } ?: emptyList() } catch (_: Exception) { emptyList() },
        focusRequirePin   = try { rs.getInt("focus_require_pin") == 1 } catch (_: Exception) { false },
        recurringParentId = rs.getString("recurring_parent_id"),
        recurringUntil    = try { rs.getString("recurring_until")?.let { LocalDate.parse(it, dateFmt) } } catch (_: Exception) { null }
    )

    private fun rowToSession(rs: java.sql.ResultSet): FocusSession = FocusSession(
        id              = rs.getString("id"),
        taskId          = rs.getString("task_id"),
        taskName        = rs.getString("task_name"),
        startTime       = LocalDateTime.parse(rs.getString("start_time"), dtFmt),
        endTime         = rs.getString("end_time")?.let { LocalDateTime.parse(it, dtFmt) },
        plannedMinutes  = rs.getInt("planned_minutes"),
        actualMinutes   = rs.getInt("actual_minutes"),
        completed       = rs.getInt("completed") == 1,
        interrupted     = rs.getInt("interrupted") == 1,
        notes           = rs.getString("notes") ?: ""
    )

    private fun rowToBlockRule(rs: java.sql.ResultSet): BlockRule = BlockRule(
        id           = rs.getString("id"),
        processName  = rs.getString("process_name"),
        displayName  = rs.getString("display_name"),
        enabled      = rs.getInt("enabled") == 1,
        blockNetwork = rs.getInt("block_network") == 1
    )

    private fun rowToSchedule(rs: java.sql.ResultSet): BlockSchedule = BlockSchedule(
        id           = rs.getString("id"),
        name         = rs.getString("name"),
        daysOfWeek   = rs.getString("days_of_week").split(",").mapNotNull { it.trim().toIntOrNull() },
        startHour    = rs.getInt("start_hour"),
        startMinute  = rs.getInt("start_minute"),
        endHour      = rs.getInt("end_hour"),
        endMinute    = rs.getInt("end_minute"),
        enabled      = rs.getInt("enabled") == 1,
        processNames = rs.getString("process_names")?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
    )

    private fun rowToNetworkCutoffRule(rs: java.sql.ResultSet): NetworkCutoffRule = NetworkCutoffRule(
        id                 = rs.getString("id"),
        pattern            = rs.getString("pattern"),
        mode               = try { NetworkRuleMode.valueOf(rs.getString("mode")) } catch (_: Exception) { NetworkRuleMode.DOMAIN },
        targetProcess      = rs.getString("target_process"),
        targetDisplayName  = rs.getString("target_display_name"),
        enabled            = rs.getInt("enabled") == 1
    )

    private fun rowToCustomBlockPreset(rs: java.sql.ResultSet): CustomBlockPreset = CustomBlockPreset(
        id           = rs.getString("id"),
        name         = rs.getString("name"),
        emoji        = rs.getString("emoji") ?: "🚫",
        processNames = rs.getString("process_names")?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
        createdAt    = LocalDateTime.parse(rs.getString("created_at"), dtFmt)
    )

    private fun rowToFocusLauncherPreset(rs: java.sql.ResultSet): FocusLauncherPreset = FocusLauncherPreset(
        id           = rs.getString("id"),
        name         = rs.getString("name"),
        processNames = rs.getString("process_names")?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
        createdAt    = LocalDateTime.parse(rs.getString("created_at"), dtFmt)
    )
}

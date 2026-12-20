package com.focusflow

import androidx.compose.runtime.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.focusflow.data.Database
import com.focusflow.data.DatabaseMonitorDiagnostics
import com.focusflow.data.DbInitResult
import com.focusflow.data.DbStartupState
import com.focusflow.data.NativeSqliteUnavailableException
import com.focusflow.enforcement.AppBlocker
import com.focusflow.enforcement.ElevationManager
import com.focusflow.enforcement.KillSwitchService
import com.focusflow.enforcement.ProcessMonitor
import com.focusflow.enforcement.RegistryLockdown
import com.focusflow.services.CrashReporter
import com.focusflow.services.FocusSessionService
import com.focusflow.services.AppLifecycle
import com.focusflow.services.BackupRecoveryService
import com.focusflow.services.InstanceAcquireResult
import com.focusflow.services.InstanceEnvironment
import com.focusflow.services.InstanceFailure
import com.focusflow.services.InstanceFailureReason
import com.focusflow.services.instanceFailureReport
import com.focusflow.services.instanceWaitText
import com.focusflow.services.shouldReportInstanceFailure
import com.focusflow.services.RelaunchHandoff
import com.focusflow.services.SLOW_SERVICES_REPORT_SOURCE
import com.focusflow.services.SLOW_START_REPORT_SOURCE
import com.focusflow.services.SingleInstanceGuard
import com.focusflow.services.StartOnceResult
import com.focusflow.services.StartupBootstrap
import com.focusflow.services.SystemTrayManager
import com.focusflow.services.UninstallProtectionService
import com.focusflow.services.UninstallWizard
import com.focusflow.services.UninstallWizardFlag
import com.focusflow.services.WindowsUninstallRegistration
import com.focusflow.ui.launcher.LauncherWindowHost
import com.focusflow.ui.startup.StartingNotice
import com.focusflow.ui.startup.StartupGateWindow
import java.awt.Desktop
import java.awt.EventQueue
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JOptionPane
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

internal suspend fun initDatabaseSafely(
    dbFile: File,
    initialize: suspend () -> DbInitResult
): Pair<DbInitResult, Boolean> {
    return try {
        initialize() to false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: VirtualMachineError) {
        throw fatal
    } catch (failure: Throwable) {
        DbInitResult.Failed(failure, dbFile) to true
    }
}

internal fun formatStartupFailureDetails(
    failure: DbInitResult.Failed,
    reportPath: String?,
    additionalDiagnostics: String? = null
): String = buildString {
    append(failure.cause.stackTraceToString())
    appendLine()
    append("File retained at: ${failure.untouchedPath.absolutePath}")
    reportPath
        ?.takeIf(String::isNotBlank)
        ?.let {
            appendLine()
            append("Local startup report: $it")
        }
    additionalDiagnostics
        ?.takeIf(String::isNotBlank)
        ?.let {
            appendLine()
            append(it)
        }
}

internal const val DATABASE_UNAVAILABLE_BLOCKING_STATUS =
    "Blocking is OFF until the database opens."

internal fun databaseUnavailableBlockingStatus(isDatabaseUnavailable: Boolean): String? =
    DATABASE_UNAVAILABLE_BLOCKING_STATUS.takeIf { isDatabaseUnavailable }

private fun currentProcessRestartCommand(): List<String>? {
    val processInfo = ProcessHandle.current().info()
    val executable = processInfo.command().orElse(null)?.takeIf(String::isNotBlank) ?: return null
    val arguments = processInfo.arguments().orElse(emptyArray())
        .filterNot { it.startsWith("--focusflow-elevation-handoff=") }
    if (arguments.isEmpty() && File(executable).name.startsWith("java", ignoreCase = true)) {
        return null
    }
    return listOf(executable) + arguments
}

private sealed interface StartupView {
    data class WaitingForInstance(val reason: InstanceFailureReason?) : StartupView
    data object SwitchingToAdministrator : StartupView
    data object Starting : StartupView
    data class DatabaseUnavailable(val result: DbInitResult) : StartupView
    data class ServiceFailure(val cause: Throwable) : StartupView
    data object Ready : StartupView
}

private class DesktopLaunch(val isHandoffChild: Boolean = false) {
    private val handle = AtomicReference<SingleInstanceGuard.Handle?>(null)
    private val preDatabaseStarted = AtomicBoolean(false)
    val showPending = AtomicBoolean(false)
    val showRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    val hasInstance: Boolean get() = handle.get() != null

    fun acquire(): InstanceAcquireResult {
        handle.get()?.let { return InstanceAcquireResult.Acquired(it) }

        val result = SingleInstanceGuard.acquire(
            onShow = {
                showPending.set(true)
                showRequests.tryEmit(Unit)
            },
            requestShowIfHeld = !isHandoffChild || !RelaunchHandoff.shouldSuppressShowRequest()
        )
        if (result !is InstanceAcquireResult.Acquired) return result

        if (handle.compareAndSet(null, result.handle)) {
            if (isHandoffChild) RelaunchHandoff.completeIncomingHandoff()
            runPreDatabaseStartup()
        } else {
            result.handle.close()
        }

        return handle.get()?.let(InstanceAcquireResult::Acquired)
            ?: InstanceAcquireResult.HolderUnresponsive
    }

    private fun runPreDatabaseStartup() {
        if (!preDatabaseStarted.compareAndSet(false, true)) return

        // These process-level actions run only after this process owns the
        // single-instance lock and never from a composable body.
        CrashReporter.install()
        runCatching { WindowsUninstallRegistration.ensureRegistered() }
            .onFailure { CrashReporter.report(Thread.currentThread(), it, source = "Windows uninstall registration") }
        runCatching { RegistryLockdown.disable() }
            .onFailure { CrashReporter.report(Thread.currentThread(), it, source = "RegistryLockdown.disable()") }
    }

    /** Quit was authorized: stop acknowledging SHOW from new launches while services shut down. */
    fun markExiting() {
        handle.get()?.markExiting()
    }

    fun release() {
        handle.getAndSet(null)?.close()
    }
}

fun main(args: Array<String>) {
    // Windows Installer asks "may this removal proceed?" before it changes anything.
    // Like the wizard this runs outside the single-instance/database bootstrap, and it
    // must end the process itself with the exit code the installer reads.
    if (com.focusflow.services.UninstallCheckFlag.isRequested(args)) {
        kotlin.system.exitProcess(com.focusflow.services.UninstallCheck.run())
    }

    // The standalone uninstaller is intentionally outside the normal
    // single-instance/database bootstrap path and is never allowed recovery.
    if (UninstallWizardFlag.isRequested(args)) {
        UninstallWizard.run()
        return
    }

    DatabaseMonitorDiagnostics.startIfEnabled()
    ElevationManager.logStartupDiagnostics()
    val handoffNonce = args.firstOrNull { it.startsWith("--focusflow-elevation-handoff=") }
        ?.substringAfter('=')
    val isHandoffChild = handoffNonce?.let { RelaunchHandoff.acceptIncoming(it) } == true
    val resumeNuclearMode = isHandoffChild && RelaunchHandoff.shouldResumeNuclearMode()
    if (handoffNonce != null && !isHandoffChild) {
        if (!RelaunchHandoff.shouldUseNormalLaunchFallback(handoffNonce)) {
            com.focusflow.enforcement.EnforcementLog.warn(
                "Elevation",
                "incoming elevation handoff rejected pid=${ProcessHandle.current().pid()}"
            )
            return
        }
        com.focusflow.enforcement.EnforcementLog.info(
            "Elevation",
            "incoming handoff was not elevated; using normal single-instance launch"
        )
    }

    val launch = DesktopLaunch(isHandoffChild)
    if (launch.acquire() is InstanceAcquireResult.AlreadyRunning) return

    application {
        FocusFlowDesktop(launch, resumeNuclearMode) { exitApplication() }
    }
}

@Composable
private fun FocusFlowDesktop(
    launch: DesktopLaunch,
    resumeNuclearMode: Boolean,
    exitApplication: () -> Unit
) {
    var startup by remember {
        mutableStateOf(
            when {
                launch.hasInstance -> StartupView.Starting
                launch.isHandoffChild && RelaunchHandoff.isWaitingForIncomingInstance() ->
                    StartupView.SwitchingToAdministrator
                else -> StartupView.WaitingForInstance(null)
            }
        )
    }
    var retryToken by remember { mutableIntStateOf(0) }
    var startupAttemptInProgress by remember { mutableStateOf(false) }
    var startupReportPath by remember { mutableStateOf<String?>(null) }
    var windowVisible by remember { mutableStateOf(true) }
    // A normal start shows no window (see StartupWindowPolicy.kt); one that is still going after a
    // few seconds shows a notice that can be hidden. Both are only meaningful while starting.
    var slowStartNoticeDue by remember { mutableStateOf(false) }
    var startingElapsedSeconds by remember { mutableLongStateOf(0L) }
    val reportedStartupIssues = remember { mutableSetOf<String>() }

    val dbStartupState by Database.startupState.collectAsState()
    val launcherActive by com.focusflow.services.FocusLauncherService.isActive.collectAsState()
    val sessionState by FocusSessionService.state.collectAsState()
    val killSwitchRemaining by KillSwitchService.remainingSecondsToday.collectAsState()
    val killSwitchActive by KillSwitchService.isActive.collectAsState()
    val killSwitchSettingsAvailable by KillSwitchService.settingsAvailable.collectAsState()
    val ready = startup is StartupView.Ready
    val blockingStatus =
        databaseUnavailableBlockingStatus(startup is StartupView.DatabaseUnavailable)

    val databaseFile = remember { AppPaths.dbFile.absoluteFile }
    val databaseLog = remember { File(databaseFile.parentFile, "crash.log").absolutePath }

    suspend fun reportStartupIssueOnce(
        key: String,
        source: String,
        message: String,
        cause: Throwable? = null,
        sendTelemetry: Boolean = true
    ) {
        if (!reportedStartupIssues.add(key)) return
        startupReportPath = withContext(Dispatchers.IO) {
            CrashReporter.reportStartupIssue(source, message, cause, sendTelemetry)?.absolutePath
        }
    }

    /**
     * A startup-lock report, built only the first time its [key] is seen: the environment facts
     * walk the process list, which is not worth repeating on every retry of a problem that was
     * already reported.
     */
    suspend fun reportInstanceFailureOnce(key: String, failure: InstanceFailure?, attempts: Int) {
        if (key in reportedStartupIssues) return
        val environment = withContext(Dispatchers.IO) { InstanceEnvironment.capture() }
        reportStartupIssueOnce(
            key = key,
            source = "SingleInstanceGuard",
            message = instanceFailureReport(failure, environment, attempts)
        )
    }

    val windowState = rememberWindowState(
        width = 1100.dp,
        height = 720.dp,
        placement = WindowPlacement.Floating
    )

    val quitGate: () -> Unit = {
        Thread({
            SystemTrayManager.remove()
            Database.close()
            launch.release()
            exitApplication()
        }, "FocusFlow-Gate-Quit").also { it.isDaemon = true }.start()
    }

    val restartGate: () -> Unit = {
        Thread({
            try {
                val command = currentProcessRestartCommand()
                    ?: throw IllegalStateException("The current application command is unavailable")
                Database.close()
                launch.release()
                ProcessBuilder(command).start()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (failure: Throwable) {
                com.focusflow.enforcement.EnforcementLog.warn(
                    "Startup",
                    "Could not automatically restart after a native SQLite load failure (${failure.javaClass.simpleName})"
                )
                try {
                    EventQueue.invokeAndWait {
                        JOptionPane.showMessageDialog(
                            null,
                            "FocusFlow could not start a replacement process automatically. " +
                                "This window will close; start FocusFlow again from its usual shortcut.",
                            "Restart FocusFlow",
                            JOptionPane.WARNING_MESSAGE
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (fatal: VirtualMachineError) {
                    throw fatal
                } catch (displayFailure: Throwable) {
                    com.focusflow.enforcement.EnforcementLog.warn(
                        "Startup",
                        "Could not show the restart message (${displayFailure.javaClass.simpleName})"
                    )
                }
            } finally {
                exitApplication()
            }
        }, "FocusFlow-Gate-Restart").also { it.isDaemon = true }.start()
    }

    // Shared shutdown action keeps service teardown off the AWT event thread.
    val shutdownStarted = remember { AtomicBoolean(false) }
    val doShutdown: (Boolean, Boolean) -> Unit = { skipQuitAuthorization, preserveNuclearMode ->
        if (shutdownStarted.compareAndSet(false, true)) {
            Thread({
                if (!skipQuitAuthorization && !UninstallProtectionService.authorizeQuit()) {
                    shutdownStarted.set(false)
                    return@Thread
                }
                launch.markExiting()
                // Every step is isolated. In v2.0.7 and earlier this was a straight line of calls, so one
                // exception (for example in NuclearMode.awaitCleanup()) skipped Database.close(),
                // launch.release() and exitApplication(): the process kept the instance lock,
                // could not quit again (shutdownStarted stayed true) and made every later launch
                // report "A previous FocusFlow process held the startup lock but did not respond".
                fun step(name: String, action: () -> Unit) {
                    try {
                        action()
                    } catch (failure: Throwable) {
                        runCatching {
                            com.focusflow.enforcement.EnforcementLog.warn(
                                "Shutdown",
                                "Step '$name' failed (${failure.javaClass.simpleName}); continuing to quit"
                            )
                        }
                    }
                }
                // A Quit the user chose and was allowed to make: the watchdog is for a crash or a
                // kill, so it must not start FocusFlow again behind their back. Starting FocusFlow
                // again switches it back on. Never throws and never delays the Quit for long.
                step("watchdog-pause") {
                    com.focusflow.enforcement.WatchdogPause.pauseIfDeliberateQuit(skipQuitAuthorization, preserveNuclearMode)
                }
                step("focus-launcher") { com.focusflow.services.FocusLauncherService.exit() }
                step("kill-switch") { KillSwitchService.deactivate() }
                step("focus-session-end") { FocusSessionService.end(completed = false) }
                step("focus-session-dispose") { FocusSessionService.dispose() }
                step("weekly-report") { com.focusflow.services.WeeklyReportService.stopScheduler() }
                step("task-alarm") { com.focusflow.services.TaskAlarmService.stop() }
                step("recurring-tasks") { com.focusflow.services.RecurringTaskService.stop() }
                step("block-schedule") { com.focusflow.services.BlockScheduleService.stop() }
                step("daily-allowance") { com.focusflow.services.DailyAllowanceTracker.stop() }
                step("auto-backup") { com.focusflow.services.AutoBackupService.stop() }
                step("nuclear-mode") {
                    if (preserveNuclearMode) {
                        com.focusflow.enforcement.NuclearMode.suspendForElevationHandoff()
                    } else {
                        // The process is ending: drop a Focus Launcher session's hold too, so
                        // the firewall rules and hardening are removed with the process.
                        com.focusflow.enforcement.NuclearMode.releaseSessionHold()
                        com.focusflow.enforcement.NuclearMode.disable()
                        com.focusflow.enforcement.NuclearMode.awaitCleanup()
                    }
                }
                step("process-monitor") { ProcessMonitor.dispose() }
                step("session-state-monitor") { com.focusflow.enforcement.WindowsSessionStateMonitor.stop() }
                step("app-blocker") { AppBlocker.dispose() }
                // Stop queued firewall work and end a PowerShell run still in progress, so the
                // process does not exit with one running or a half-finished batch pending.
                step("network-blocker") { com.focusflow.enforcement.NetworkBlocker.shutdown() }
                step("tray") { SystemTrayManager.remove() }
                step("database-close") { Database.close() }
                step("instance-lock") { launch.release() }
                exitApplication()
            }, "FocusFlow-Shutdown").also { it.isDaemon = true }.start()
        }
    }
    SideEffect { AppLifecycle.shutdown = doShutdown }

    LaunchedEffect(blockingStatus) {
        if (blockingStatus != null) {
            SystemTrayManager.installDatabaseUnavailable(
                status = blockingStatus,
                onRestore = { windowVisible = true },
                onQuit = quitGate
            )
        } else {
            SystemTrayManager.removeDatabaseUnavailable()
        }
    }

    LaunchedEffect(Unit) {
        // Somebody started FocusFlow again while it was still starting: show the notice at once
        // rather than after the delay. That second start is what "nothing happens" looks like.
        if (launch.showPending.getAndSet(false)) {
            windowVisible = true
            if (startup is StartupView.Starting) slowStartNoticeDue = true
        }
        launch.showRequests.collect {
            windowVisible = true
            if (startup is StartupView.Starting) slowStartNoticeDue = true
        }
    }

    LaunchedEffect(retryToken) {
        // Both counters decide when a startup-lock problem is worth a report (see
        // shouldReportInstanceFailure): failed attempts in a row that were not "the previous
        // FocusFlow is closing", and polls in a row that were.
        var failedAttempts = 0
        var closingPolls = 0
        while (true) {
            when (withContext(Dispatchers.IO) { launch.acquire() }) {
                is InstanceAcquireResult.Acquired -> Unit
                InstanceAcquireResult.AlreadyRunning -> {
                    launch.release()
                    exitApplication()
                    return@LaunchedEffect
                }
                InstanceAcquireResult.HolderUnresponsive -> {
                    if (launch.isHandoffChild && RelaunchHandoff.shouldSuppressShowRequest()) {
                        startupAttemptInProgress = false
                        startup = StartupView.SwitchingToAdministrator
                        delay(300L)
                        continue
                    }
                    startupAttemptInProgress = false
                    val failure = SingleInstanceGuard.lastFailure
                    val waitReason = failure?.reason
                    startup = StartupView.WaitingForInstance(waitReason)
                    if (waitReason == InstanceFailureReason.HOLDER_EXITING) {
                        // Expected while the previous instance quits: look again soon. Only a holder
                        // that still says "closing" after about 45 s is reported, as stuck.
                        closingPolls++
                        if (shouldReportInstanceFailure(waitReason, closingPolls)) {
                            reportInstanceFailureOnce("instance-lock-closing-stuck", failure, closingPolls)
                        }
                        delay(1_500L)
                        continue
                    }
                    closingPolls = 0
                    failedAttempts++
                    if (shouldReportInstanceFailure(failure?.reason, failedAttempts)) {
                        reportInstanceFailureOnce(
                            "instance-lock-${failure?.reason?.name ?: "unknown"}",
                            failure,
                            failedAttempts
                        )
                    }
                    delay(10_000L)
                    continue
                }
            }

            // Hide the ordinary startup window. Keep an existing failure visible
            // while its automatic or user-requested database retry is in progress.
            if (startup !is StartupView.DatabaseUnavailable) {
                startup = StartupView.Starting
            }
            startupAttemptInProgress = true
            val (result, initThrew) = try {
                withContext(Dispatchers.IO) {
                    initDatabaseSafely(databaseFile) {
                        BackupRecoveryService.initializeDatabaseForStartup()
                    }
                }
            } catch (cancelled: CancellationException) {
                startupAttemptInProgress = false
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                startupAttemptInProgress = false
                throw fatal
            }
            startupAttemptInProgress = false
            when (result) {
                DbInitResult.Ready -> {
                    // A slow but successful start is the early warning for the "locked after 0
                    // attempts" bug: report it once so the slow phase is known before it fails.
                    Database.slowStartupNote()?.let {
                        reportStartupIssueOnce("database-slow-start", SLOW_START_REPORT_SOURCE, it)
                    }
                    // The database recovered; do not leave its old error screen
                    // visible while background services finish starting.
                    startup = StartupView.Starting
                    startupAttemptInProgress = true
                    when (val bootstrap = withContext(Dispatchers.IO) {
                        StartupBootstrap.startServices(
                            onRestore = { windowVisible = true },
                        onQuit = { doShutdown(false, false) }
                        )
                    }) {
                        StartOnceResult.Started, StartOnceResult.AlreadyStarted -> {
                            startupAttemptInProgress = false
                            startup = StartupView.Ready
                            // Steps and milliseconds only. Nothing is reported for a normal start.
                            StartupBootstrap.slowServicesNote()?.let {
                                reportStartupIssueOnce("services-slow-start", SLOW_SERVICES_REPORT_SOURCE, it)
                            }
                        }
                        is StartOnceResult.Failed -> {
                            startupAttemptInProgress = false
                            startup = StartupView.ServiceFailure(bootstrap.cause)
                            reportStartupIssueOnce(
                                key = "background-services",
                                source = "StartupBootstrap.startServices",
                                message = "The database opened, but background services failed to initialize. FocusFlow did not finish startup.",
                                cause = bootstrap.cause
                            )
                        }
                    }
                    return@LaunchedEffect
                }
                is DbInitResult.Busy -> {
                    startup = StartupView.DatabaseUnavailable(result)
                    reportStartupIssueOnce(
                        key = "database-busy",
                        source = "Database.busy",
                        message = com.focusflow.data.startupBusyMessage(
                            attempts = result.attempts,
                            waitedMs = result.waitedMs,
                            phases = Database.lastStartupPhaseSummary,
                            files = Database.lastStartupFileSummary
                        ),
                        cause = result.cause
                    )
                    delay(10_000L)
                }
                is DbInitResult.Failed -> {
                    startup = StartupView.DatabaseUnavailable(result)
                    reportStartupIssueOnce(
                        key = "database-failed",
                        source = "Database.open",
                        message = "Database initialization failed. FocusFlow left the database file unchanged and did not start dependent services.",
                        cause = result.cause,
                        // Database.finishFailed already sends this report for a
                        // normal failure. Send here only for an unexpected throw.
                        sendTelemetry = initThrew
                    )
                    return@LaunchedEffect
                }
            }
        }
    }

    LaunchedEffect(ready, resumeNuclearMode) {
        if (ready && resumeNuclearMode) {
            withContext(Dispatchers.IO) {
                if (ElevationManager.isElevated) {
                    com.focusflow.enforcement.NuclearMode.enable(silent = true)
                } else {
                    com.focusflow.enforcement.EnforcementLog.warn(
                        "Elevation",
                        "Nuclear Mode handoff resume skipped because the incoming process is not elevated"
                    )
                }
            }
        }
    }

    LaunchedEffect(launcherActive, ready) {
        windowVisible = if (ready) !launcherActive else true
    }

    // Counts how long a start has been going, to know when to show the notice and what it says.
    // Only ever sets the "due" flag; it is cleared when the start is over.
    val startingView = startup is StartupView.Starting
    LaunchedEffect(startingView) {
        if (!startingView) {
            slowStartNoticeDue = false
            startingElapsedSeconds = 0L
            return@LaunchedEffect
        }
        val startedNs = System.nanoTime()
        while (true) {
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            startingElapsedSeconds = elapsedMs / 1_000L
            if (elapsedMs >= SLOW_START_WINDOW_DELAY_MS) slowStartNoticeDue = true
            delay(500L)
        }
    }

    // A failure screen is the only way anyone learns FocusFlow is not protecting them: it comes back
    // even if the starting notice before it was hidden.
    LaunchedEffect(startup) {
        if (startupFailureNeedsWindow(ready = startup is StartupView.Ready, starting = startup is StartupView.Starting)) {
            windowVisible = true
        }
    }

    LaunchedEffect(killSwitchRemaining, killSwitchActive, killSwitchSettingsAvailable, ready) {
        if (!ready) return@LaunchedEffect
        val minutes = killSwitchRemaining / 60
        val seconds = (killSwitchRemaining % 60).toString().padStart(2, '0')
        val label = when {
            !killSwitchSettingsAvailable -> "Emergency Break (daily budget unavailable)"
            killSwitchRemaining <= 0 -> "Emergency Break (exhausted for today)"
            killSwitchActive -> "Stop Break — ${minutes}m ${seconds}s remaining today"
            else -> "Emergency Break (${minutes}m ${seconds}s left today)"
        }
        SystemTrayManager.updateKillSwitchItem(label)
    }

    val windowTitle = when {
        sessionState.isActive && sessionState.isPaused ->
            "FocusFlow — ${sessionState.taskName} (paused)"
        sessionState.isActive -> {
            val remainingSeconds =
                (sessionState.totalSeconds - sessionState.elapsedSeconds).coerceAtLeast(0)
            val remainingMinutes = remainingSeconds / 60
            val seconds = remainingSeconds % 60
            "FocusFlow — ${sessionState.taskName} (${remainingMinutes}m ${seconds.toString().padStart(2, '0')}s left)"
        }
        else -> "FocusFlow"
    }

    val iconAvailable = remember {
        Thread.currentThread().contextClassLoader
            ?.getResourceAsStream("focusflow_256.png")
            ?.also { it.close() } != null
    }
    val appIcon = if (iconAvailable) painterResource("focusflow_256.png") else null

    if (ready) LauncherWindowHost()

    if (startupWindowShown(windowVisible, ready, startup is StartupView.Starting, slowStartNoticeDue)) {
        Window(
            onCloseRequest = {
                when (startupCloseAction(ready, startup is StartupView.Starting, SystemTrayManager.isSupported)) {
                    StartupCloseAction.HIDE_NOTICE -> {
                        // Starting must go on: this only gets the window out of the way.
                        windowVisible = false
                    }
                    StartupCloseAction.QUIT_GATE -> quitGate()
                    StartupCloseAction.HIDE_TO_TRAY -> {
                        windowVisible = false
                        SystemTrayManager.showNotification(
                            "FocusFlow is still running",
                            "Blocking stays active. Right-click the tray icon to quit."
                        )
                    }
                    StartupCloseAction.SHUTDOWN -> doShutdown(false, false)
                }
            },
            state = windowState,
            title = if (ready) windowTitle else "FocusFlow — Startup",
            icon = appIcon,
            alwaysOnTop = false
        ) {
            if (ready) {
                App()
            } else if (startup is StartupView.Starting) {
                val notice = startingNoticeText(startingElapsedSeconds)
                com.focusflow.ui.theme.FocusFlowTheme {
                    StartingNotice(
                        title = notice.title,
                        message = notice.message,
                        onHide = { windowVisible = false }
                    )
                }
            } else {
                val busy = (startup as? StartupView.DatabaseUnavailable)?.result as? DbInitResult.Busy
                val failed = (startup as? StartupView.DatabaseUnavailable)?.result as? DbInitResult.Failed
                val nativeFailure = failed?.cause as? NativeSqliteUnavailableException
                val isStarting = startup is StartupView.Starting || startupAttemptInProgress
                val title = when {
                    startup is StartupView.SwitchingToAdministrator -> "Switching to administrator mode"
                    startup is StartupView.WaitingForInstance -> instanceWaitText((startup as StartupView.WaitingForInstance).reason).title
                    busy != null -> "Waiting for the database"
                    nativeFailure != null -> "FocusFlow could not load its database engine"
                    failed != null -> "Database unavailable"
                    startup is StartupView.ServiceFailure -> "Background services could not start"
                    else -> "Starting safely"
                }
                val message = when {
                    startup is StartupView.SwitchingToAdministrator ->
                        "FocusFlow is waiting for the current instance to finish switching to administrator mode."
                    startup is StartupView.WaitingForInstance -> instanceWaitText((startup as StartupView.WaitingForInstance).reason).message
                    busy != null ->
                        "The database is locked. No recovery was attempted and FocusFlow has not started its background services. It will retry automatically."
                    nativeFailure != null ->
                        "${nativeFailure.message.orEmpty()} " +
                            "Restart FocusFlow to try loading the database engine again."
                    failed != null ->
                        "FocusFlow could not safely open the database. It did not automatically reset or replace the database file. Fix the reported issue and retry."
                    startup is StartupView.ServiceFailure ->
                        "The database is ready, but startup stopped while a background service was being initialized. No automatic service restart will be attempted."
                    else -> when (val state = dbStartupState) {
                        is DbStartupState.Opening ->
                            "Opening the database (attempt ${state.attempt}, ${state.elapsedMs / 1_000}s elapsed). Background services are waiting."
                        else -> "FocusFlow is checking the database before starting background protection."
                    }
                }
                val details = when {
                    startup is StartupView.SwitchingToAdministrator ->
                        "The elevated process confirmed startup. FocusFlow is waiting for the previous instance to release its lock."
                    startup is StartupView.WaitingForInstance -> instanceWaitText((startup as StartupView.WaitingForInstance).reason).details
                    busy != null ->
                        "SQLite busy after ${busy.attempts} attempt(s), ${busy.waitedMs}ms elapsed. ${busy.cause.message.orEmpty()}"
                    failed != null ->
                        formatStartupFailureDetails(failed, startupReportPath, nativeFailure?.diagnostics)
                    startup is StartupView.ServiceFailure -> {
                        val cause = (startup as StartupView.ServiceFailure).cause
                        "${cause::class.java.name}: ${cause.message.orEmpty()}\n${cause.stackTraceToString()}"
                    }
                    else -> dbStartupState.toString()
                }

                com.focusflow.ui.theme.FocusFlowTheme {
                    StartupGateWindow(
                        title = title,
                        message = message,
                        details = details,
                        databasePath = databaseFile.absolutePath,
                        logPath = databaseLog,
                        reportPath = startupReportPath,
                        isStarting = isStarting,
                        isBusy = busy != null,
                        retryEnabled = startup !is StartupView.ServiceFailure &&
                            nativeFailure?.requiresRestart != true,
                        requiresRestart = nativeFailure?.requiresRestart == true,
                        blockingStatus = blockingStatus,
                        onRetry = { retryToken++ },
                        onRestart = restartGate,
                        onOpenFolder = {
                            runCatching {
                                if (Desktop.isDesktopSupported()) {
                                    val reportFolder = startupReportPath?.let(::File)?.parentFile
                                    Desktop.getDesktop().open(reportFolder ?: databaseFile.parentFile)
                                }
                            }
                        },
                        onQuit = quitGate
                    )
                }
            }
        }
    }
}

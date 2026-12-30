package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.data.requireSuccess
import com.focusflow.data.models.FocusLauncherSession
import com.focusflow.data.models.FocusLauncherSessionApp
import com.focusflow.enforcement.LauncherAppIssue
import com.focusflow.enforcement.GlobalKeyboardHook
import com.focusflow.enforcement.EnforcementLog
import com.focusflow.enforcement.InstalledAppsScanner
import com.focusflow.enforcement.NuclearMode
import com.focusflow.enforcement.RegistryLockdown
import com.focusflow.enforcement.ProcessMonitor
import com.focusflow.enforcement.User32Extra
import com.focusflow.enforcement.WindowRaiser
import com.focusflow.enforcement.getForegroundProcessNameAndPidRobust
import com.focusflow.enforcement.isWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.awt.TrayIcon

data class FocusLauncherApp(
    val processName: String,
    val displayName: String,
    val exePath: String? = null,
    val candidateIssue: LauncherAppIssue? = null
) {
    val isSelectable: Boolean
        get() = candidateIssue == null
}

sealed interface FocusLauncherEntryResult {
    data object Started : FocusLauncherEntryResult
    data object Blocked : FocusLauncherEntryResult
    data class NoResolvableApps(val appNames: List<String>) : FocusLauncherEntryResult
}

object FocusLauncherService {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    init {
        // Hard safety net: if the JVM exits for ANY reason (crash, OOM, SIGKILL on Win is
        // not catchable, but SIGTERM / normal exit is) restore the taskbar immediately.
        // This runs even when our regular cleanup code never executes.
        Runtime.getRuntime().addShutdownHook(Thread {
            try { showTaskbar() } catch (_: Throwable) {}
        })
    }

    private val _isActive             = MutableStateFlow(false)
    val isActive: StateFlow<Boolean>  = _isActive

    private val _isHardLocked              = MutableStateFlow(false)
    val isHardLocked: StateFlow<Boolean>   = _isHardLocked

    private val _sessionApps                       = MutableStateFlow<List<FocusLauncherApp>>(emptyList())
    val sessionApps: StateFlow<List<FocusLauncherApp>> = _sessionApps

    private val _breakActive              = MutableStateFlow(false)
    val breakActive: StateFlow<Boolean>   = _breakActive

    private val _breakRemainingSeconds      = MutableStateFlow(0)
    val breakRemainingSeconds: StateFlow<Int> = _breakRemainingSeconds

    private val _sessionEndMs           = MutableStateFlow(0L)
    val sessionEndMs: StateFlow<Long>   = _sessionEndMs

    private val _sessionStartMs         = MutableStateFlow(0L)
    val sessionStartMs: StateFlow<Long> = _sessionStartMs

    /** Seconds of break time accumulated this session — subtracted from elapsed display.
     *  AtomicLong so addAndGet() in endBreak() and set(0) in enter()/exit() are race-free. */
    private val breakSecondsAccumulated = java.util.concurrent.atomic.AtomicLong(0L)

    /** Whether the user can still take a break today. Kept as a StateFlow so the
     *  UI can observe it without doing a synchronous DB read on the main thread. */
    private val _canTakeBreak           = MutableStateFlow(true)
    val canTakeBreak: StateFlow<Boolean> = _canTakeBreak

    /** True when the launcher window should be topmost over non-allowed apps. */
    private val _overlayVisible            = MutableStateFlow(true)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible

    /** True only when the overlay transition should intentionally take focus. */
    private val _overlayShouldActivate            = MutableStateFlow(true)
    val overlayShouldActivate: StateFlow<Boolean> = _overlayShouldActivate

    /** Plain-text PIN exposed only long enough for the setup UI to display it. */
    private val _sessionPin           = MutableStateFlow("")
    val sessionPin: StateFlow<String> = _sessionPin

    /** Configured break count; -1 means unlimited. */
    private val _breaksTotal        = MutableStateFlow(1)
    val breaksTotal: StateFlow<Int> = _breaksTotal

    /** Number of breaks already taken in this session. */
    private val _breaksUsed        = MutableStateFlow(0)
    val breaksUsed: StateFlow<Int> = _breaksUsed

    @Volatile private var breakJob:        Job? = null
    @Volatile private var sessionTimerJob: Job? = null
    @Volatile private var taskbarGuardJob: Job? = null
    @Volatile private var breakDurationSeconds: Int = 5 * 60
    @Volatile private var breakEndMs: Long = 0L
    @Volatile private var sessionPinHash: String = ""

    private const val LAUNCHER_PIN_KEY  = "launcher_session_pin_hash"
    private const val BREAK_SECONDS_KEY = "launcher_break_duration_sec"
    private const val CRASH_GUARD_KEY = "launcher_crash_guard"
    private const val HARD_LOCK_KEY   = "launcher_hard_locked"

    // ── Public API ─────────────────────────────────────────────────────────

    private fun startTaskbarGuard() {
        taskbarGuardJob?.cancel()
        taskbarGuardJob = scope.launch {
            while (_isActive.value && !_breakActive.value) {
                hideTaskbar()
                delay(500)
            }
        }
    }

    private fun stopTaskbarGuard() {
        taskbarGuardJob?.cancel()
        taskbarGuardJob = null
    }

    /**
     * Store the PIN of the next launcher session. That is the user's own Session PIN when they
     * have one, and then null is returned; otherwise a new one-time code, to be shown once.
     * Throws if it cannot be saved: a session must never start with a PIN that will not be accepted.
     */
    fun preparePin(): String? {
        val own = SessionPin.ownPinHash()
        val oneTime = if (own == null) PinPolicy.generate() else null
        val hash = own ?: sha256(checkNotNull(oneTime))
        Database.writeSetting(LAUNCHER_PIN_KEY, hash).requireSuccess("save the Focus Launcher PIN")
        sessionPinHash = hash
        _sessionPin.value = oneTime.orEmpty()
        return oneTime
    }

    /**
     * Throws away a PIN generated by [preparePin] when the user backs out before
     * starting the session. Does nothing once a session is active, so it can never
     * remove the PIN of a running session.
     */
    fun discardPreparedPin() {
        if (_isActive.value) return
        sessionPinHash = ""
        _sessionPin.value = ""
        runCatching { Database.setSetting(LAUNCHER_PIN_KEY, "") }
    }

    /**
     * Verify a session PIN.
     *
     * A launcher session always creates its PIN before entering kiosk mode.
     * Fail closed if the stored hash is missing or blank so a database read
     * failure, stale session, or dismissed setup cannot become an exit bypass.
     */
    fun verifyPin(raw: String): Boolean {
        // The copy in memory stands in if the database cannot be read during the session.
        val stored = Database.getSetting(LAUNCHER_PIN_KEY)?.takeIf { it.isNotBlank() } ?: sessionPinHash
        return SessionPinInput.matches(raw, stored)
    }

    /** Update launcher visibility from the real foreground after a launch attempt. */
    fun onForegroundChanged(processName: String) {
        onForegroundChanged(processName, 0L)
    }

    fun onForegroundChanged(processName: String, pid: Long) {
        if (!_isActive.value || _breakActive.value) return

        // The launch coordinator's callback has no PID. Resolve the current OS
        // foreground instead of assuming the selected tile actually received it.
        val foreground = if (pid > 0L) {
            processName to pid
        } else {
            getForegroundProcessNameAndPidRobust()
        }
        if (foreground == null) {
            setOverlayState(visible = true, shouldActivate = true)
            return
        }

        val (foregroundName, foregroundPid) = foreground
        val normalizedName = normalizeProcessName(foregroundName)
        val allowed = ProcessMonitor.isLauncherProcessAllowed(foregroundName, foregroundPid)
        if (!allowed) {
            setOverlayState(visible = true, shouldActivate = true)
            return
        }

        val isSafeSystemForeground =
            foregroundPid == ProcessHandle.current().pid() ||
                normalizedName in ProcessMonitor.launcherSafeProcesses
        if (isSafeSystemForeground) {
            val allowedPids = allowedLauncherProcessPids()
            // findWindows also returns minimised windows (so they can be restored),
            // but a minimised app is not on screen: it must not hide the launcher.
            val appWindows = WindowRaiser.findWindows(allowedPids)
            val hasVisibleAppWindow = appWindows.any { !it.isMinimized }
            val hasOnlyMinimizedAppWindows = appWindows.isNotEmpty() && !hasVisibleAppWindow
            when {
                hasVisibleAppWindow ->
                    setOverlayState(visible = false, shouldActivate = false)
                hasOnlyMinimizedAppWindows ->
                    // The app is running but minimised: bring the tile grid back so the
                    // user can restore it with one click, without taking focus from the
                    // safe shell window they may be interacting with.
                    setOverlayState(visible = true, shouldActivate = false)
                allowedPids.isNotEmpty() ->
                    // An allowed app is still starting or is running without a
                    // visible window. Keep the launcher available without taking
                    // focus from the safe foreground window.
                    setOverlayState(visible = true, shouldActivate = false)
                else ->
                    // A safe shell process is also the foreground after an
                    // allowed app closes. Return focus to the launcher.
                    setOverlayState(visible = true, shouldActivate = true)
            }
            return
        }

        setOverlayState(visible = false, shouldActivate = false)
    }

    private fun allowedLauncherProcessPids(): Set<Long> {
        if (!isWindows || ProcessMonitor.launcherAllowedProcesses.isEmpty()) return emptySet()

        return try {
            val ownPid = ProcessHandle.current().pid()
            val allowedNames = ProcessMonitor.launcherAllowedProcesses
            val safeNames = ProcessMonitor.launcherSafeProcesses
            ProcessSnapshot.snapshotProcesses()
                .asSequence()
                .filter { it.pid != ownPid }
                .filter { process ->
                    val name = normalizeProcessName(process.processName)
                    if (name in safeNames && name !in allowedNames) {
                        false
                    } else {
                        // Reuse the shared kiosk decision so chain members are
                        // considered only when the same enforcement policy allows them.
                        ProcessMonitor.isLauncherProcessAllowed(name, process.pid)
                    }
                }
                .map { it.pid }
                .toSet()
        } catch (failure: Exception) {
            runCatching {
                EnforcementLog.warn(
                    "Launcher",
                    "could not inspect allowed launcher processes for overlay decision",
                    failure
                )
            }
            emptySet()
        }
    }

    private fun normalizeProcessName(value: String): String =
        value.substringAfterLast('\\').substringAfterLast('/').lowercase()

    private fun setOverlayState(visible: Boolean, shouldActivate: Boolean = visible) {
        _overlayShouldActivate.value = visible && shouldActivate
        _overlayVisible.value = visible
    }

    /** Only apps in the current active launcher allow-list may be opened or raised. */
    fun isLaunchAllowed(app: FocusLauncherApp): Boolean =
        _isActive.value &&
            !_breakActive.value &&
            _sessionApps.value.any { it.processName.equals(app.processName, ignoreCase = true) }

    fun launchApp(app: FocusLauncherApp): Boolean =
        LauncherLaunchCoordinator.shared.request(app)

    private fun sha256(input: String): String {
        val bytes = java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun enter(
        apps: List<FocusLauncherApp>,
        durationMinutes: Int?,
        breaksAllowed: Int = 1,
        breakSeconds: Int = 5 * 60,
        chainAllowancePinVerified: Boolean = false
    ): FocusLauncherEntryResult {
        // Re-entrancy guard: if a session is already running, ignore the call.
        // The UI disable the Enter button while active, but this prevents any
        // race from triggering a double-enter that would orphan timer jobs.
        if (_isActive.value) return FocusLauncherEntryResult.Blocked
        val chainState = LauncherChainAllowance.refresh()
        if (!chainState.readable || (chainState.enabled && !chainAllowancePinVerified)) {
            return FocusLauncherEntryResult.Blocked
        }

        val appResolution = resolveSessionApps(apps)
        val resolvedApps = appResolution.resolved
        if (resolvedApps.isEmpty()) {
            return FocusLauncherEntryResult.NoResolvableApps(apps.map(FocusLauncherApp::displayName))
        }
        if (!_isActive.compareAndSet(false, true)) return FocusLauncherEntryResult.Blocked

        setOverlayState(visible = true)
        _breaksTotal.value        = breaksAllowed
        _breaksUsed.value         = 0
        breakDurationSeconds      = breakSeconds
        _sessionApps.value        = resolvedApps
        _sessionStartMs.value     = System.currentTimeMillis()
        breakSecondsAccumulated.set(0L)
        _sessionEndMs.value       = if (durationMinutes != null)
            System.currentTimeMillis() + durationMinutes * 60_000L
        else 0L
        _canTakeBreak.value       = breaksAllowed != 0
        breakEndMs = 0L

        Database.setSetting(CRASH_GUARD_KEY, "true")
        if (sessionPinHash.isBlank()) {
            sessionPinHash = Database.getSetting(LAUNCHER_PIN_KEY).orEmpty()
        }
        if (sessionPinHash.isBlank()) {
            _isActive.value = false
            return FocusLauncherEntryResult.Blocked
        }
        persistSession()

        ProcessMonitor.setLauncherAllowedApps(resolvedApps)
        ProcessMonitor.onLauncherProcessForegroundChanged = ::onForegroundChanged

        // The session holds Nuclear Mode for itself. It is not the person's own Nuclear
        // Mode setting: it is released when the session ends and never remembered by
        // itself, so it cannot outlive the session or switch off a manual setting.
        NuclearMode.acquireSessionHold()

        // Install the low-level keyboard hook to suppress system shortcuts
        // (Win key, Alt+Tab, Alt+F4, Ctrl+Esc, Alt+Esc).  Must come AFTER
        // NuclearMode so both enforcement layers are live at the same moment.
        GlobalKeyboardHook.enable()

        // Apply registry policy lockdown: disables Task Manager (HKCU), removes
        // Sign Out from Start/CAD screen (HKCU), and hides Fast User Switching
        // (HKLM — silently skipped when not elevated).
        RegistryLockdown.enable()

        startTaskbarGuard()

        if (durationMinutes != null) startSessionTimer()

        SystemTrayManager.showNotification(
            "Focus Launcher Active",
            "Kiosk mode enabled. ${resolvedApps.size} app(s) available.",
            TrayIcon.MessageType.INFO
        )
        if (appResolution.unavailable.isNotEmpty()) {
            EnforcementLog.warn(
                "Launcher",
                "session entry omitted unresolved app count=${appResolution.unavailable.size}"
            )
            SystemTrayManager.showNotification(
                "Focus Launcher",
                "Some selected apps could not be resolved and were left out of this session.",
                TrayIcon.MessageType.WARNING
            )
        }
        return FocusLauncherEntryResult.Started
    }

    fun exit() {
        // Re-entrancy guard: if the session is already inactive, nothing to clean up.
        // This prevents the session-timer coroutine and a concurrent UI click from
        // both running the full teardown sequence simultaneously (double showTaskbar,
        // double NuclearMode.disable, redundant DB writes, etc.).
        if (!_isActive.compareAndSet(expect = true, update = false)) return
        LauncherLaunchCoordinator.shared.cancelAll()

        runCatching { Database.clearFocusLauncherSession() }
        _isHardLocked.value       = false
        _breakActive.value        = false
        setOverlayState(visible = true)
        _breaksTotal.value        = 1
        _breaksUsed.value         = 0
        _sessionPin.value         = ""
        _sessionApps.value        = emptyList()
        _sessionEndMs.value       = 0L
        _sessionStartMs.value     = 0L
        breakSecondsAccumulated.set(0L)
        breakEndMs = 0L
        sessionPinHash = ""

        stopTaskbarGuard()
        ProcessMonitor.onLauncherProcessForegroundChanged = null

        breakJob?.cancel()
        sessionTimerJob?.cancel()
        breakJob        = null
        sessionTimerJob = null

        Database.setSetting(CRASH_GUARD_KEY, "false")
        Database.setSetting(HARD_LOCK_KEY, "false")
        Database.setSetting(LAUNCHER_PIN_KEY, "")

        ProcessMonitor.clearLauncherAllowedApps()

        // Release only this session's hold. A Nuclear Mode the person turned on
        // themselves stays on.
        NuclearMode.releaseSessionHold()

        // Remove the keyboard hook, release the foreground lock, and restore
        // all registry policies that were applied at session start.
        GlobalKeyboardHook.disable()
        RegistryLockdown.disable()

        showTaskbar()

        SystemTrayManager.updateTooltip("FocusFlow — Ready")
    }

    fun toggleHardLock() {
        // compareAndSet loop — atomic read-flip-write with no lost updates under concurrency.
        var prev: Boolean
        do { prev = _isHardLocked.value } while (!_isHardLocked.compareAndSet(prev, !prev))
        val newValue = !prev
        Database.setSetting(HARD_LOCK_KEY, newValue.toString())
        if (_isActive.value) persistSession()

    }

    /**
     * Start a 5-minute break — call this only after PIN has been verified by the UI.
     * Restores the taskbar, clears the launcher allowed-list (so normal Windows is
     * accessible), and starts a countdown that re-engages the launcher automatically.
     */
    fun startBreak() {
        if (!_isActive.value) return       // no active session — nothing to break from
        if (_isHardLocked.value) return
        if (!_canTakeBreak.value) return
        // compareAndSet prevents a rapid double-click from launching two break countdowns
        // and calling NuclearMode.disable() twice. Only one caller proceeds.
        if (!_breakActive.compareAndSet(false, true)) return
        LauncherLaunchCoordinator.shared.cancelAll()
        stopTaskbarGuard()
        showTaskbar()
        setOverlayState(visible = false)
        _breakRemainingSeconds.value = breakDurationSeconds

        // Pause the session countdown while the break runs.
        // Do NOT extend sessionEndMs here — we extend it in endBreak() by the
        // actual seconds used, so an early "End Break" doesn't gift free session time.
        sessionTimerJob?.cancel()
        sessionTimerJob = null
        _breaksUsed.value += 1
        _canTakeBreak.value = _breaksTotal.value == -1 ||
            _breaksUsed.value < _breaksTotal.value
        breakEndMs = System.currentTimeMillis() + breakDurationSeconds * 1_000L
        persistSession()

        ProcessMonitor.clearLauncherAllowedApps()
        // The break pauses the session's hold only; a manual Nuclear Mode stays on.
        NuclearMode.releaseSessionHold()

        // Lift keyboard suppression, foreground lock, and registry policies during
        // the break so the user can freely interact with their desktop.
        GlobalKeyboardHook.disable()
        RegistryLockdown.disable()

        breakJob = scope.launch {
            while (_breakActive.value) {
                delay(500)
                val remaining = maxOf(0L, (breakEndMs - System.currentTimeMillis()) / 1_000L)
                _breakRemainingSeconds.value = remaining.toInt()
                if (remaining == 0L) break
            }
            if (_breakActive.value) endBreak()
        }

        SystemTrayManager.showNotification(
            "5-Minute Break",
            "Focus Launcher will re-engage in 5 minutes.",
            TrayIcon.MessageType.INFO
        )
    }

    fun endBreak() {
        // compareAndSet prevents the countdown coroutine (reaching line 206) and a direct
        // UI call from both passing — which would double breakSecondsAccumulated and extend
        // the session end time by 2× the actual break duration.
        if (!_breakActive.compareAndSet(true, false)) return
        // Accumulate how many seconds the break actually ran (configured duration minus remaining)
        val breakUsed = (breakDurationSeconds - _breakRemainingSeconds.value).toLong()
        breakSecondsAccumulated.addAndGet(breakUsed)

        // Extend the session end time by exactly how long the break ran.
        // Doing it here (not in startBreak) ensures early-ended breaks don't
        // grant unearned session time.
        if (_sessionEndMs.value > 0L) {
            _sessionEndMs.value += breakUsed * 1_000L
        }

        breakJob?.cancel()
        breakJob = null
        _breakRemainingSeconds.value = 0
        breakEndMs = 0L
        persistSession()
        // NOTE: _breakActive is already false — compareAndSet(true, false) at the top set it.

        if (_isActive.value) {
            ProcessMonitor.setLauncherAllowedApps(_sessionApps.value)
            NuclearMode.acquireSessionHold()

            // Re-install keyboard hook, foreground lock, and registry policies.
            GlobalKeyboardHook.enable()
            RegistryLockdown.enable()

            startTaskbarGuard()
            setOverlayState(visible = true)
            // Resume the session countdown timer now that the break is over
            if (_sessionEndMs.value > 0L) startSessionTimer()
            SystemTrayManager.showNotification(
                "Focus Launcher Resumed",
                "Kiosk mode re-engaged. Stay focused.",
                TrayIcon.MessageType.WARNING
            )
        }
    }

    // ── KillSwitch integration ──────────────────────────────────────────────

    /**
     * Called by KillSwitchService when the emergency break activates.
     * If the launcher is running, temporarily restores the taskbar and lifts
     * enforcement so the user can access their desktop during the break window.
     * The kiosk overlay remains visible so they know they're still in a session.
     */
    fun onKillSwitchActivated() {
        if (!_isActive.value || _breakActive.value) return
        LauncherLaunchCoordinator.shared.cancelAll()
        ProcessMonitor.clearLauncherAllowedApps()
        // The kill switch has its own notification; release only the session's hold.
        NuclearMode.releaseSessionHold()
        GlobalKeyboardHook.disable()
        RegistryLockdown.disable()
        showTaskbar()
        setOverlayState(visible = false)
    }

    /**
     * Called by KillSwitchService when the emergency break ends (manually or expired).
     * Re-engages all kiosk enforcement if the launcher session is still active.
     */
    fun onKillSwitchDeactivated() {
        if (!_isActive.value || _breakActive.value) return
        ProcessMonitor.setLauncherAllowedApps(_sessionApps.value)
        // Re-check: exit() uses compareAndSet as its very first operation, so there is
        // a narrow window where this function passed the initial guard, exit() then ran
        // and set _isActive to false, and we would proceed to re-engage enforcement
        // during a session teardown. Catch that case and abort cleanly.
        if (!_isActive.value) {
            ProcessMonitor.clearLauncherAllowedApps()
            return
        }
        NuclearMode.acquireSessionHold()
        GlobalKeyboardHook.enable()
        RegistryLockdown.enable()
        startTaskbarGuard()
        setOverlayState(visible = true)
    }

    // ── Interrupted-session recovery ──────────────────────────────────────────

    /**
     * Called at startup. Restores Windows to a normal usable state unconditionally.
     *
     * WHY unconditional showTaskbar():
     *   If the DB was corrupted and recreated from scratch, the crash guard key
     *   will NOT be present in the new empty DB — even though the taskbar is still
     *   hidden from the previous session. Checking the guard first would silently
     *   skip the restore and leave the user with a permanently hidden taskbar.
     *
     *   ShowWindow(taskbar, SW_SHOW) on an already-visible taskbar is a no-op,
     *   so calling it unconditionally costs nothing and is always safe.
     */
    fun restoreInterruptedSession() {
        // First clear OS state left by the previous JVM. A valid saved session below
        // will immediately re-apply the launcher restrictions.
        showTaskbar()
        try { RegistryLockdown.disable() } catch (_: Throwable) {}
        ProcessMonitor.clearLauncherAllowedApps()
        LauncherChainAllowance.refresh()

        val hadLauncherMarkers =
            Database.getSetting(CRASH_GUARD_KEY) == "true" ||
                Database.getSetting(HARD_LOCK_KEY) == "true"
        val saved = Database.getFocusLauncherSession()
        if (saved == null || saved.pinHash.isBlank()) {
            clearStaleSessionMarkers(hadLauncherMarkers)
            return
        }

        val now = System.currentTimeMillis()
        if (saved.sessionEndMs > 0L && now >= saved.sessionEndMs) {
            clearStaleSessionMarkers(disableNuclear = true)
            return
        }

        if (saved.breakActive && saved.breakEndMs <= 0L) {
            clearStaleSessionMarkers(disableNuclear = true)
            return
        }

        val appResolution = resolveSessionApps(
            saved.apps.map {
                FocusLauncherApp(it.processName, it.displayName, it.exePath)
            }
        )
        if (appResolution.resolved.isEmpty()) {
            GlobalKeyboardHook.disable()
            clearStaleSessionMarkers(disableNuclear = true)
            SystemTrayManager.showNotification(
                "Focus Launcher session ended",
                "None of the saved apps could be found. Windows restrictions were restored.",
                TrayIcon.MessageType.WARNING
            )
            EnforcementLog.warn("Launcher", "interrupted session dropped: no saved apps could be resolved")
            return
        }
        val restoredSession = saved.copy(
            apps = appResolution.resolved.map {
                FocusLauncherSessionApp(it.processName, it.displayName, it.exePath)
            }
        )
        if (appResolution.unavailable.isNotEmpty()) {
            runCatching { Database.saveFocusLauncherSession(restoredSession) }
                .onFailure {
                    EnforcementLog.warn("Launcher", "could not persist repaired interrupted session", it)
                }
            EnforcementLog.warn(
                "Launcher",
                "interrupted session omitted unresolved app count=${appResolution.unavailable.size}"
            )
            SystemTrayManager.showNotification(
                "Focus Launcher session restored",
                "Some saved apps were unavailable and were removed from this session.",
                TrayIcon.MessageType.WARNING
            )
        }

        sessionPinHash = saved.pinHash
        Database.setSetting(LAUNCHER_PIN_KEY, saved.pinHash)
        Database.setSetting(CRASH_GUARD_KEY, "true")
        Database.setSetting(HARD_LOCK_KEY, saved.hardLocked.toString())

        _isActive.value = true
        _isHardLocked.value = saved.hardLocked
        _breaksTotal.value = saved.breaksTotal
        _breaksUsed.value = saved.breaksUsed
        _canTakeBreak.value = saved.breaksTotal == -1 || saved.breaksUsed < saved.breaksTotal
        breakDurationSeconds = saved.breakDurationSeconds.coerceAtLeast(1)
        breakSecondsAccumulated.set(saved.breakSecondsAccumulated.coerceAtLeast(0L))
        _sessionApps.value = appResolution.resolved
        _sessionStartMs.value = saved.sessionStartMs
        _sessionEndMs.value = saved.sessionEndMs
        breakEndMs = saved.breakEndMs
        _sessionPin.value = ""

        if (saved.breakActive) {
            restoreInterruptedBreak(restoredSession, now)
        } else {
            reenableLauncherRestrictions()
            if (_sessionEndMs.value > 0L) startSessionTimer()
        }
    }

    private fun clearStaleSessionMarkers(disableNuclear: Boolean) {
        runCatching { Database.clearFocusLauncherSession() }
        Database.setSetting(LAUNCHER_PIN_KEY, "")
        Database.setSetting(CRASH_GUARD_KEY, "false")
        Database.setSetting(HARD_LOCK_KEY, "false")
        sessionPinHash = ""
        _sessionPin.value = ""
        _isActive.value = false
        _isHardLocked.value = false
        _breakActive.value = false
        _breakRemainingSeconds.value = 0
        _sessionApps.value = emptyList()
        _sessionEndMs.value = 0L
        _sessionStartMs.value = 0L
        breakEndMs = 0L
        // The session is over, so its hold must not remain. Releasing is idempotent and
        // never touches the person's own setting, hence it no longer depends on [disableNuclear].
        NuclearMode.releaseSessionHold()
    }

    private fun resolveSessionApps(apps: List<FocusLauncherApp>): LauncherAppsResolution =
        resolveLauncherAppsForSession(apps) { app ->
            val systemUtility = InstalledAppsScanner.isHiddenSystemUtility(app.processName) ||
                app.exePath?.let { InstalledAppsScanner.isHiddenSystemUtility(it) } == true
            if (systemUtility) null else JvmLauncherLaunchPlatform.resolveForSession(app)
        }

    private fun restoreInterruptedBreak(saved: FocusLauncherSession, now: Long) {
        val remaining = ((saved.breakEndMs - now).coerceAtLeast(0L) / 1_000L).toInt()
        if (remaining == 0) {
            _breakActive.value = true
            _breakRemainingSeconds.value = 0
            endBreak()
            return
        }

        _breakActive.value = true
        _breakRemainingSeconds.value = remaining
        setOverlayState(visible = false)
        ProcessMonitor.onLauncherProcessForegroundChanged = ::onForegroundChanged
        ProcessMonitor.clearLauncherAllowedApps()
        NuclearMode.releaseSessionHold()
        GlobalKeyboardHook.disable()
        RegistryLockdown.disable()
        showTaskbar()

        breakJob = scope.launch {
            while (_breakActive.value) {
                delay(500)
                val next = maxOf(0L, (breakEndMs - System.currentTimeMillis()) / 1_000L)
                _breakRemainingSeconds.value = next.toInt()
                if (next == 0L) break
            }
            if (_breakActive.value) endBreak()
        }
    }

    private fun reenableLauncherRestrictions() {
        ProcessMonitor.setLauncherAllowedApps(_sessionApps.value)
        ProcessMonitor.onLauncherProcessForegroundChanged = ::onForegroundChanged
        NuclearMode.acquireSessionHold()
        GlobalKeyboardHook.enable()
        RegistryLockdown.enable()
        startTaskbarGuard()
        setOverlayState(visible = true)
    }

    private fun persistSession() {
        val hash = sessionPinHash
        if (!_isActive.value || hash.isBlank()) return

        Database.saveFocusLauncherSession(
            FocusLauncherSession(
                apps = _sessionApps.value.map {
                    FocusLauncherSessionApp(it.processName, it.displayName, it.exePath)
                },
                sessionStartMs = _sessionStartMs.value,
                sessionEndMs = _sessionEndMs.value,
                breaksTotal = _breaksTotal.value,
                breaksUsed = _breaksUsed.value,
                breakDurationSeconds = breakDurationSeconds,
                breakSecondsAccumulated = breakSecondsAccumulated.get(),
                hardLocked = _isHardLocked.value,
                breakActive = _breakActive.value,
                breakEndMs = breakEndMs,
                pinHash = hash
            )
        )
    }

    // ── Emergency restore (crash handler / external call) ──────────────────

    /**
     * Public entry point for the global crash handler and the JVM shutdown hook.
     * Restores the taskbar and clears the launcher allowed-list — no DB access,
     * no coroutines, no state changes that could throw — pure Win32 calls only.
     * Must be safe to call from any thread at any time, including during a crash.
     */
    fun emergencyRestoreWindows() {
        ProcessMonitor.clearLauncherAllowedApps()
        try { NuclearMode.releaseSessionHold() } catch (_: Throwable) {}
        try { GlobalKeyboardHook.disable() } catch (_: Throwable) {}
        try { RegistryLockdown.disable()   } catch (_: Throwable) {}
        showTaskbar()
    }

    // ── Session elapsed time helper ─────────────────────────────────────────

    fun elapsedSeconds(): Long {
        val start = _sessionStartMs.value
        if (start == 0L) return 0L
        val raw = (System.currentTimeMillis() - start) / 1000L
        return maxOf(0L, raw - breakSecondsAccumulated.get())
    }

    fun remainingSeconds(): Long {
        val endMs = _sessionEndMs.value
        if (endMs == 0L) return -1L
        return maxOf(0L, (endMs - System.currentTimeMillis()) / 1000L)
    }

    // ── OS-level taskbar control ────────────────────────────────────────────

    private fun hideTaskbar() {
        if (!isWindows) return
        try {
            val u32 = User32Extra.INSTANCE
            val taskbar = u32.FindWindowW("Shell_TrayWnd", null)
            if (taskbar != null) u32.ShowWindow(taskbar, SW_HIDE)
            // Enumerate ALL secondary taskbars — FindWindowW only returns the first,
            // which misses additional monitors. Loop via FindWindowExW to get all.
            var secondary = u32.FindWindowExW(null, null, "Shell_SecondaryTrayWnd", null)
            while (secondary != null) {
                u32.ShowWindow(secondary, SW_HIDE)
                secondary = u32.FindWindowExW(null, secondary, "Shell_SecondaryTrayWnd", null)
            }
        } catch (_: Exception) {}
    }

    private fun showTaskbar() {
        if (!isWindows) return
        try {
            val u32 = User32Extra.INSTANCE
            val taskbar = u32.FindWindowW("Shell_TrayWnd", null)
            if (taskbar != null) u32.ShowWindow(taskbar, SW_SHOW)
            // Enumerate ALL secondary taskbars — FindWindowW only returns the first,
            // which misses additional monitors. Loop via FindWindowExW to get all.
            var secondary = u32.FindWindowExW(null, null, "Shell_SecondaryTrayWnd", null)
            while (secondary != null) {
                u32.ShowWindow(secondary, SW_SHOW)
                secondary = u32.FindWindowExW(null, secondary, "Shell_SecondaryTrayWnd", null)
            }
        } catch (_: Exception) {}
    }

    private fun startSessionTimer() {
        sessionTimerJob?.cancel()
        sessionTimerJob = scope.launch {
            while (_isActive.value) {
                delay(1_000)
                val endMs = _sessionEndMs.value
                if (endMs > 0L && System.currentTimeMillis() >= endMs) {
                    exit()
                    SystemTrayManager.showNotification(
                        "Focus Launcher Ended",
                        "Your session is complete. Well done!",
                        TrayIcon.MessageType.INFO
                    )
                    return@launch
                }
            }
        }
    }

    // ── Constants ────────────────────────────────────────────────────────────

    private const val SW_HIDE = 0
    private const val SW_SHOW = 5
}

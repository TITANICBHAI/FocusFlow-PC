package com.focusflow.services

import com.focusflow.data.models.NetworkRuleMode
import com.focusflow.data.Database
import com.focusflow.enforcement.AppBlocker
import com.focusflow.enforcement.EnforcementLog
import com.focusflow.enforcement.FirewallOwner
import com.focusflow.enforcement.FloatingBlockOverlay
import com.focusflow.enforcement.KillSwitchService
import com.focusflow.enforcement.NetworkBlocker
import com.focusflow.enforcement.NuclearMode
import com.focusflow.enforcement.ProcessMonitor
import com.focusflow.enforcement.WatchdogInstaller
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

internal class StartOnce {
    private val started = AtomicBoolean(false)
    @Volatile private var failure: Throwable? = null

    fun run(action: () -> Unit): StartOnceResult {
        if (!started.compareAndSet(false, true)) {
            return failure?.let(StartOnceResult::Failed) ?: StartOnceResult.AlreadyStarted
        }
        return try {
            action()
            StartOnceResult.Started
        } catch (cancelled: CancellationException) {
            failure = cancelled
            throw cancelled
        } catch (fatal: VirtualMachineError) {
            failure = fatal
            throw fatal
        } catch (cause: Throwable) {
            failure = cause
            StartOnceResult.Failed(cause)
        }
    }
}

sealed interface StartOnceResult {
    data object Started : StartOnceResult
    data object AlreadyStarted : StartOnceResult
    data class Failed(val cause: Throwable) : StartOnceResult
}

internal fun alwaysOnEnabledFromSetting(setting: Database.SettingRead): Boolean =
    when (setting) {
        is Database.SettingRead.Present -> when (setting.value) {
            "true" -> true
            "false" -> false
            else -> {
                EnforcementLog.warn(
                    "StartupBootstrap",
                    "Always-On setting is malformed; enabling enforcement until it can be confirmed"
                )
                true
            }
        }
        Database.SettingRead.Absent -> false
        is Database.SettingRead.Unreadable -> {
            EnforcementLog.warn(
                "StartupBootstrap",
                "Always-On setting could not be read; enabling enforcement until it can be confirmed",
                setting.cause
            )
            true
        }
    }

/**
 * Starts every DB-dependent background service once, after Database.init()
 * has reported Ready. Compose recomposition cannot repeat this work.
 */
object StartupBootstrap {
    private val startup = StartOnce()
    private val timer = StartupStepTimer()

    /**
     * A one-line note for telemetry when the background services took long to start (3 seconds or
     * more together), naming the slowest steps; null for a normal start or before they have run.
     * Names and durations only.
     */
    fun slowServicesNote(): String? = timer.slowNote()

    private fun readStartupSettings() {
        ProcessMonitor.alwaysOnEnabled =
            alwaysOnEnabledFromSetting(Database.readSetting("always_on_enforcement"))
        SoundAversion.isEnabled = Database.getSetting("sound_aversion") != "false"
        FocusSessionService.pomodoroMode = Database.getSetting("pomodoro_mode") == "true"
        AppBlocker.overlayEnabled =
            Database.getSetting("block_overlay_enabled") != "false"
        FloatingBlockOverlay.overlayMessage =
            Database.getSetting("overlay_message") ?: "Stay focused. You've got this."
    }

    /**
     * The order below is the order of v2.0.8 and earlier. Every step is only timed (see
     * [StartupStepTimer]); none is skipped, moved or isolated, and an exception still stops startup.
     */
    fun startServices(onRestore: () -> Unit, onQuit: () -> Unit): StartOnceResult =
        startup.run {
            // Before anything reads protection settings: put back a PIN / Always-On / Nuclear Mode
            // that a deleted or reset database lost.
            timer.step("ProtectionSnapshot.restore") { ProtectionSnapshotService.restoreIfNeeded() }
            timer.step("AutoBackup.start") { AutoBackupService.start() }
            timer.step("ProtectionSnapshot.start") { ProtectionSnapshotService.start() }

            timer.step("Settings.read") { readStartupSettings() }

            timer.step("SessionStateMonitor.start") {
                com.focusflow.enforcement.WindowsSessionStateMonitor.start()
            }
            timer.step("ProcessMonitor.start") { ProcessMonitor.start() }
            timer.step("BreakEnforcer.load") { BreakEnforcer.loadSettings() }
            timer.step("NuclearMode.load") { NuclearMode.loadFromDb() }
            timer.step("InterruptedSessions.cleanup") { InterruptedSessionCleanup.schedule() }
            timer.step("TaskAlarm.start") { TaskAlarmService.start() }
            timer.step("KillSwitch.load") { KillSwitchService.loadFromDb() }
            timer.step("Watchdog.install") { WatchdogInstaller.install() }
            timer.step("RecurringTask.start") { RecurringTaskService.start() }
            timer.step("BlockSchedule.start") { BlockScheduleService.start() }
            timer.step("StandaloneBlock.load") { StandaloneBlockService.loadFromDb() }
            // Stops a Windows Installer removal of FocusFlow while any protection is
            // active, independent of Nuclear Mode and of the registry redirect.
            timer.step("UninstallGuard.start") { com.focusflow.enforcement.UninstallGuard.start() }

            timer.step("FocusLauncher.restore") {
                try {
                    FocusLauncherService.restoreInterruptedSession()
                } catch (_: Throwable) {
                    try {
                        FocusLauncherService.emergencyRestoreWindows()
                    } catch (_: Throwable) {
                        // Keep the normal app available if OS-state restoration fails.
                    }
                }
            }

            timer.step("DailyAllowance.start") { DailyAllowanceTracker.start() }
            timer.step("Firewall.sync") { NetworkBlocker.syncFromFirewall() }
            timer.step("Hosts.monitor") {
                // Saved rules are applied again: the entries may never have been written (no
                // administrator rights at the time) or were lost, for example after a restore.
                val saved = runCatching { Database.getNetworkCutoffRules() }.getOrDefault(emptyList())
                HostsBlocker.restoreSavedRules(saved)
                saved.filter { it.enabled && it.mode == NetworkRuleMode.DOMAIN }
                    .mapNotNull { it.targetProcess }
                    // Queued, so a slow firewall cannot hold up the rest of start-up.
                    .forEach { NetworkBlocker.requestRule(it, FirewallOwner.USER) }
            }

            timer.step("WeeklyReport.start") {
                WeeklyReportService.onReportReady = { report ->
                    NotificationService.weeklyReport(report)
                }
                WeeklyReportService.startScheduler()
            }

            if (SystemTrayManager.isSupported) {
                val callbacks = SystemTrayManager.TrayCallbacks(
                    onRestore = onRestore,
                    onQuit = onQuit,
                    onToggleBlocking = {
                        val newState = !ProcessMonitor.alwaysOnEnabled
                        if (!newState && GlobalPin.isSet()) {
                            SystemTrayManager.showNotification(
                                "PIN Required",
                                "Open FocusFlow to disable enforcement — a PIN is required."
                            )
                            return@TrayCallbacks
                        }
                        when (val saved = Database.writeSetting("always_on_enforcement", newState.toString())) {
                            Database.SettingWrite.Ok -> ProcessMonitor.alwaysOnEnabled = newState
                            is Database.SettingWrite.Failed -> {
                                EnforcementLog.warn(
                                    "StartupBootstrap",
                                    "Could not persist Always-On state; leaving the current state unchanged",
                                    saved.cause
                                )
                                SystemTrayManager.showNotification(
                                    "Could Not Save Setting",
                                    "Always-On enforcement was not changed because its setting could not be saved."
                                )
                                return@TrayCallbacks
                            }
                        }
                        val status = if (newState) "ON" else "OFF"
                        SystemTrayManager.showNotification(
                            "FocusFlow Blocking $status",
                            "Always-on enforcement is now $status"
                        )
                    },
                    onKillSwitch = {
                        val wasActive = KillSwitchService.isActive.value
                        if (!wasActive && !EmergencyBreakPin.authorizeStart()) {
                            SystemTrayManager.showNotification(
                                "Emergency Break not started",
                                "The Global PIN is required to start an Emergency Break."
                            )
                            return@TrayCallbacks
                        }
                        val activated = KillSwitchService.toggle()
                        when {
                            !KillSwitchService.settingsAvailable.value &&
                                !wasActive ->
                                SystemTrayManager.showNotification(
                                    "Emergency Break Unavailable",
                                    "The saved daily budget could not be read or saved. No break was started."
                                )
                            !activated -> SystemTrayManager.showNotification(
                                "Emergency Break Exhausted",
                                "You've used your 5-minute daily break budget. Resets at midnight."
                            )
                            KillSwitchService.isActive.value -> {
                                val secs = KillSwitchService.remainingSecondsToday.value
                                val m = secs / 60
                                val s = (secs % 60).toString().padStart(2, '0')
                                SystemTrayManager.showNotification(
                                    "Emergency Break — Enforcement Paused",
                                    "${m}m ${s}s remaining in your daily budget."
                                )
                            }
                            else -> {
                                val secs = KillSwitchService.remainingSecondsToday.value
                                val m = secs / 60
                                val s = (secs % 60).toString().padStart(2, '0')
                                SystemTrayManager.showNotification(
                                    "Enforcement Resumed",
                                    "${m}m ${s}s of emergency break budget remaining today."
                                )
                            }
                        }
                    }
                )
                timer.step("Tray.install") { SystemTrayManager.install(callbacks) }
            }
        }
}

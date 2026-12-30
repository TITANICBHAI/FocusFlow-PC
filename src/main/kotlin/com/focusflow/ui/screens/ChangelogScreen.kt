package com.focusflow.ui.screens

import com.focusflow.ui.components.FfVerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.focusflow.ui.theme.*

internal data class ChangelogEntry(
    val version: String,
    val date: String,
    val badge: String,
    val badgeColor: Color,
    val changes: List<Pair<String, String>>
)

internal val CHANGELOG = listOf(
    ChangelogEntry(
        version    = "2.0.9",
        date       = "December 2026",
        badge      = "RELEASED",
        badgeColor = Success,
        changes    = listOf(
            "NEW" to "When a task's session ends, FocusFlow asks whether the task is done, or adds 15, 30, 45 or 60 more minutes",
            "FIX" to "Quick picks on the Focus screen now bring the task's Focus Mode, blocked apps and PIN requirement",
            "FIX" to "A task's blocked apps and Focus Mode no longer carry into the next session",
            "FIX" to "New task: the cursor starts in the title, Enter saves, and an empty title is pointed out",
            "NEW" to "Every sound in Settings now has a \"No sound\" choice, including the session end and 25/50/75% progress chimes",
            "FIX" to "Your chosen chimes and volume now apply as soon as FocusFlow starts, not only after you open Settings",
            "FIX" to "Turning sounds off on the Block Defense screen now takes effect at once",
            "FIX" to "A break now starts with only the break chime you chose",
            "NEW" to "A small \"Starting safely\" window now shows when FocusFlow takes more than about 3 seconds to start, so you can see it is still working. You can hide it. It also appears when you open FocusFlow again while it is starting. Before, nothing was shown until it was ready",
            "FIX" to "Opening FocusFlow while it is already running now brings the running copy to the front, even when Windows or a security tool stops FocusFlow from opening its start-up file. Before, you could be left with a \"waiting\" window that did not go away",
            "FIX" to "If another copy is still using the database for a moment during start-up, FocusFlow now keeps waiting and starts by itself. Before, this could turn into \"Database unavailable\" and needed the Retry button. While it waits, it no longer touches the other copy's temporary database files",
            "FIX" to "The \"waiting\" window now says plainly that this copy of FocusFlow has not started yet and is not blocking anything. It no longer says that no other FocusFlow is involved when it has not checked",
            "IMP" to "Start-up reports are now more accurate and quieter. A slow start is labelled \"Slow Startup\" instead of \"Critical\". An earlier copy that is only slow to answer is no longer reported straight away, only if it keeps failing for about half a minute, and one that stays stuck while closing is now reported after about 45 seconds. Reports also show which part of a slow start was slow: loading the database engine, opening the database or starting the background services. They contain step names and times only, never your data",
            "SEC" to "A folder name containing a curly quote could break FocusFlow's firewall rules and run part of the name as a command. Fixed, and program paths with non-English characters are now read correctly",
            "FIX" to "The start-up file can no longer be deleted while FocusFlow is running. Deleting it let a second copy start",
            "FIX" to "If the start-up file was marked read-only, FocusFlow now removes the mark and starts. Before, it stayed waiting",
            "IMP" to "FocusFlow no longer searches the Windows temporary folder while loading its database engine. This saves a little time on PCs where that folder is very full",
            "FIX" to "Your own Session PIN now works. Starting a focus session no longer erases it or replaces it with a random one. If you set a Session PIN before this version, set it once more in Settings",
            "FIX" to "Focus Launcher now accepts your own Session PIN",
            "FIX" to "Pressing Enter or Tab while setting a Session PIN no longer makes it part of the PIN",
            "FIX" to "Always-On and Nuclear Mode that a Focus Mode session switched on are now switched off when the session ends. Cancelling the PIN window no longer leaves them on",
            "FIX" to "After a crash, an unfinished focus session no longer keeps Quit and uninstall blocked once its planned time is over",
            "FIX" to "Ctrl+Enter now starts a session with the same choices as the Start button, including extra apps, notes, intensity and the PIN",
            "FIX" to "Lock until timer now also applies on the Dashboard, and cannot be switched off while a session is running",
            "FIX" to "The quick block box now accepts app names on separate lines and without .exe. Before, those names blocked nothing",
            "FIX" to "The focus length you pick on the welcome screens is now used by the timer",
            "SEC" to "Turning Always-On off from the Focus screen now needs your Global PIN",
            "FIX" to "The daily emergency break now refills at midnight while FocusFlow stays open. Before, it needed a restart",
            "FIX" to "A pasted web address such as https://youtube.com/ is now blocked as youtube.com. Text that is not a web address is refused",
            "FIX" to "Website rules that are switched on are applied again when FocusFlow starts",
            "FIX" to "A finished focus session is now recorded at its full length, not one minute short",
            "FIX" to "Task times such as 9:00 or 9pm now remind you. A time or date that cannot be understood is shown as an error instead of being ignored or replaced with today",
            "FIX" to "A task moved to later the same day now reminds you again",
            "FIX" to "Blocked sites starting with app., m. or mobile. are now repaired after a restart",
            "UPD" to "Slow start-up is not solved in this version. On some PCs FocusFlow still needs several seconds to start. The new timings will show where that time goes, so it can be fixed next",
            "UPD" to "Windows-specific behavior still needs hands-on verification"
        )
    ),
    ChangelogEntry(
        version    = "2.0.8",
        date       = "December 2026",
        badge      = "FIX",
        badgeColor = Error,
        changes    = listOf(
            "FIX" to "Nuclear Mode no longer closes FocusFlow's own background windows, so it can no longer cut off its own network lock. Your own PowerShell and Command Prompt are still closed",
            "FIX" to "Blocking PowerShell as an app no longer breaks FocusFlow's own Network Shield and VPN Shield",
            "FIX" to "Ending a Focus session now removes only that session's network blocks. Nuclear Mode's blocks and the ones you set yourself stay on",
            "FIX" to "Network Shield and VPN Shield no longer show \"blocked\" when Windows Firewall has no rule for it",
            "SEC" to "A copy of an app placed in another folder can no longer pick up a network block meant for the real app. When an app updates into a new folder, its block follows within 10 minutes",
            "FIX" to "FocusFlow no longer freezes when a Windows tool it uses stops responding",
            "FIX" to "A small background error no longer turns off Nuclear Mode, Always-On or your Focus session. Protection is only cleaned up when FocusFlow is really crashing",
            "FIX" to "If FocusFlow crashes, Nuclear Mode is released so your PC stays usable, but it is no longer forgotten. It comes back on at the next start. Before, a crash switched it off for good without asking for your PIN",
            "FIX" to "Focus time now includes sessions you stopped early everywhere: Dashboard, weekly chart, Stats, Profile, the activity heatmap and the weekly report. Before, only some of them counted early-stopped sessions",
            "FIX" to "Setting a Session, Global or Nuclear PIN no longer crashes FocusFlow when the PIN is rejected. You now see a message instead",
            "FIX" to "The Block Defense screen no longer crashes while FocusFlow is closing, and no longer shows everything as OFF",
            "FIX" to "A slow start (for example while antivirus scans FocusFlow) no longer wrongly says your data is locked",
            "FIX" to "Focus Launcher: if an app (for example Chrome) doesn't open and you cancel, tapping it again now starts it again instead of waiting on a window that never comes",
            "FIX" to "Focus Launcher: Chrome, Edge, Brave and Vivaldi that were running in the background without a window now get one automatic request for a new window if the first start shows nothing",
            "FIX" to "Focus Launcher now covers the whole screen on displays that use Windows scaling above 100%, instead of only a corner",
            "FIX" to "Opening FocusFlow twice in quick succession no longer reports a stuck earlier copy",
            "FIX" to "Quitting FocusFlow now always finishes cleanly, so the next start is not blocked by a leftover copy",
            "IMP" to "Every different crash is now reported, and reports include more detail to help us fix problems faster",
            "UPD" to "Windows-specific behavior still needs hands-on verification"
        )
    ),
    ChangelogEntry(
        version    = "2.0.7",
        date       = "November 2026",
        badge      = "FIX",
        badgeColor = Error,
        changes    = listOf(
            "FIX" to "Focus Launcher: if starting an app fails, FocusFlow now automatically tries other ways to start it with your normal (non-administrator) rights before giving up. A way is only remembered once the app has actually opened. An app that ends up with administrator rights, or whose rights can't be checked, is not brought forward",
            "IMP" to "Focus Launcher: when Windows refuses to start an app, the log now records the facts needed to find out why (sessions, token type, required privilege, Secondary Logon service)",
            "FIX" to "Focus Launcher: a minimized app is now found and restored when you tap its tile instead of being missed",
            "FIX" to "Focus Launcher: an app that only had background processes (for example Edge with no window) is started right away instead of waiting a full minute for a window that never appears",
            "NEW" to "Focus Launcher: the \"Your Session PIN\" screen now has a \"Cancel – Go back\" button, so you can back out without starting a session",
            "SEC" to "FocusFlow now ships with a current, security-supported Java runtime (JDK 21). The previous one (JDK 19) stopped receiving security fixes in 2023",
            "IMP" to "Updated FocusFlow's foundations to current versions: Kotlin 2.2, the Compose Multiplatform user-interface toolkit 1.9, and the Gradle build tool",
            "IMP" to "Updated the Windows installer template to match the new Java runtime; the uninstall protection check works as before",
            "IMP" to "Secure (HTTPS) connections now include the encryption support modern servers expect, for example the optional Discord diagnostics webhook",
            "FIX" to "Removed an outdated startup setting that does not exist on Windows and would have broken any future network feature",
            "FIX" to "Focus Launcher no longer leaves Nuclear Mode on after a session. A session now only borrows Nuclear Mode while it runs and gives it back when it ends, restarts or is interrupted",
            "FIX" to "Nuclear Mode you turned on yourself is never switched off by a Focus Launcher session, and a session never turns it on for good. The Nuclear Mode screen and Settings show who is holding it (you, or a Focus Launcher session)",
            "IMP" to "While only a Focus Launcher session is holding Nuclear Mode, its switch on the Nuclear Mode screen is disabled with an explanation and the Nuclear PIN is not asked. Your own Nuclear Mode still needs the Nuclear PIN to turn off",
            "SEC" to "A Nuclear Mode flag left on by an older version is kept as your own setting (never silently weakened); FocusFlow tells you once so you can turn it off",
            "FIX" to "Focus Launcher and the other app pickers now find many more programs: apps that only appear in the Start Menu or under App Paths (for example Adobe apps), and installers that leave no icon path",
            "NEW" to "Installed Store apps such as Calculator, Clock, Calendar and Mail now appear in Focus Launcher greyed out as \"Store app — not supported\" instead of being missing",
            "IMP" to "Runtimes, redistributables, updates and background helpers (for example the Microsoft Edge WebView2 Runtime) are hidden from app lists",
            "IMP" to "Support (♥) dialog: the UPI details are removed and a \"Sponsor on GitHub\" button opens github.com/sponsors/TITANICBHAI (the sponsors page only works once GitHub has approved it)",
            "IMP" to "Android promo: the AppGallery button is replaced by a link to focusflowapp.pages.dev; the GitHub APK download stays. The popup conditions are unchanged",
            "UPD" to "Windows-specific behavior still needs hands-on verification"
        )
    ),
    ChangelogEntry(
        version    = "2.0.6",
        date       = "November 2026",
        badge      = "SEC",
        badgeColor = Color(0xFF29B6F6),
        changes    = listOf(
            "IMP" to "Clearer recovery guidance when FocusFlow cannot safely open its saved data or a required component",
            "SEC" to "Focus protections and PIN checks will fail safely when the settings they rely on cannot be read",
            "FIX" to "Focus-session and task changes will be saved more reliably, with failed saves reported clearly",
            "IMP" to "Daily recurring tasks will be less likely to create duplicate copies",
            "IMP" to "Repeating tasks can now end on a date, and you can stop a repeating task from its edit window",
            "FIX" to "Changing a repeating task's title or time can now apply to every future repeat instead of reverting the next day",
            "FIX" to "Deleting or moving one day of a repeating task no longer brings it back when FocusFlow restarts",
            "FIX" to "Repeating tasks no longer appear before their start date, and skipped tasks no longer sound alarms",
            "IMP" to "Missed repeats are marked as skipped the next day so the Overdue list does not fill up",
            "IMP" to "Backups will be checked before they are trusted or restored; activity exports will handle complete histories more reliably",
            "IMP" to "Stats and history views will work more efficiently with larger records",
            "IMP" to "Focus Launcher launch diagnostics will make failed app starts easier to investigate",
            "FIX" to "Focus Launcher resolves app executables before starting them and launches regular apps without inheriting administrator access",
            "IMP" to "Focus Launcher identifies unsupported Store apps, stale paths, and installer or updater entries before a session starts",
            "IMP" to "Focus Launcher shares process checks to reduce repeated scanning during focus sessions",
            "IMP" to "Slow Focus Launcher app starts show elapsed time and can be cancelled without closing an app that has already started",
            "SEC" to "Optional diagnostics will remain under your control and avoid sending identifying details",
            "SEC" to "Restoring or deleting backups and changing the backup folder will ask for your PIN when you have one",
            "SEC" to "Restoring a backup will keep the protections you already had (PIN, Always-On, block rules, schedules, limits)",
            "SEC" to "The Microsoft Store version will ask for your PIN to quit while a protection is active",
            "SEC" to "The Forgot PIN? reset link will be removed from PIN prompts, so a PIN can only be changed by someone who knows it",
            "SEC" to "On EXE/MSI installs, the auto-restart watchdog will check that the running FocusFlow is the real program, not just a process with the same name",
            "SEC" to "Focus Launcher will no longer trust a renamed copy of a Windows system program (such as explorer.exe) that runs from outside the Windows folder",
            "SEC" to "If the database file is deleted, replaced or reset while FocusFlow is closed, the last known PIN, Always-On and Nuclear Mode will be restored on the next start, and the uninstall wizard will use them too",
            "SEC" to "Starting an Emergency Break from the tray will need your Global PIN when one is set",
            "NEW" to "Optional 10-minute cool-off before turning off Always-On or Nuclear Mode (Settings, one switch per PIN, off by default)",
            "IMP" to "Nuclear Mode will say clearly when FocusFlow is not running as administrator and some protections are off",
            "FIX" to "Windows lock and unlock detection will start correctly instead of failing at launch",
            "UPD" to "Windows-specific behavior still needs hands-on verification"
        )
    ),
    ChangelogEntry(
        version    = "2.0.5",
        date       = "October 2026",
        badge      = "IMP",
        badgeColor = Warning,
        changes    = listOf(
            "FIX" to "Launcher PIN entry is clearer, accepts normalized input, and shows the one-time PIN in a readable format",
            "IMP" to "Focus Launcher prevents duplicate launches, shows progress and errors, and raises existing app windows",
            "FIX" to "Administrator relaunch now uses a verified handoff and keeps the current app open if elevation fails or is cancelled",
            "IMP" to "Admin controls track active sessions and pulse only when elevated access is needed",
            "IMP" to "Full OS lockdown and protected-process notices can be dismissed independently"
        )
    ),
    ChangelogEntry(
        version    = "2.0.4",
        date       = "October 2026",
        badge      = "FIX",
        badgeColor = Error,
        changes    = listOf(
            "FIX" to "Starting a Focus Launcher session with a custom duration no longer crashes while showing the one-time PIN",
            "FIX" to "Daily Notes safely handles out-of-range saved mood values and rejects invalid mood values when saving"
        )
    ),
    ChangelogEntry(
        version    = "2.0.3",
        date       = "October 2026",
        badge      = "IMP",
        badgeColor = Warning,
        changes    = listOf(
            "IMP" to "Focus Launcher search now filters allowed apps dynamically as you type, matching both app names and executable names",
            "IMP" to "Moved Focus Launcher search above the allowed-app list so it is easy to find while choosing which apps are available",
            "IMP" to "Added Brazilian Portuguese and improved UI localization across all seven non-English languages; documented per-language translation coverage"
        )
    ),
    ChangelogEntry(
        version    = "2.0.2",
        date       = "October 2026",
        badge      = "FIX",
        badgeColor = Error,
        changes    = listOf(
            "FIX" to "Startup now shows a retryable recovery screen when the database is busy instead of continuing with missing data",
            "SEC" to "When Global PIN protection is enabled, raising or deleting a daily allowance requires the PIN",
            "IMP" to "Daily usage tracking captures short foreground sessions and avoids counting long inactive gaps as app use",
            "FIX" to "Daily Allowance load, save, and delete failures now show clear errors and recovery options instead of false zero-use states or silent failures",
            "SEC" to "A forgotten Global PIN cannot currently be recovered. The in-app Forgot PIN option is not a usable recovery path, so protected changes may remain inaccessible",
            "IMP" to "The in-app Send Feedback form is one-way and has no reply address; use Email Support or GitHub Issues if you need a response"
        )
    ),
    ChangelogEntry(
        version    = "2.0.1",
        date       = "September 2026",
        badge      = "FIX",
        badgeColor = Error,
        changes    = listOf(
            "FIX" to "Focus Launcher now displays the real executable icon for each selected app instead of using the generic Apps icon for every tile",
            "FIX" to "Launching an app that is already running now restores and focuses its visible window instead of opening a duplicate process",
            "SEC" to "Ending a Focus Launcher session always requires the generated session PIN; dismissing a confirmation dialog can no longer bypass the PIN gate",
            "SEC" to "Launcher PIN verification now fails closed when the stored PIN hash is missing or blank",
            "IMP" to "Focus Launcher setup now includes a visible scrollbar for long installed-app lists",
            "IMP" to "Launcher PIN checks run off the UI thread so database verification does not freeze the desktop interface"
        )
    ),
    ChangelogEntry(
        version    = "2.0.0",
        date       = "August 2026",
        badge      = "NEW",
        badgeColor = Purple80,
        changes    = listOf(
            "SEC" to "Direct EXE/MSI installations now block common uninstall processes while Nuclear Mode is active, helping prevent ordinary uninstall attempts during protected focus periods",
            "SEC" to "Protected quit and uninstall flows now respect active Standalone Blocks, Always-On Global PIN protection, Focus Session or Focus Launcher Session PINs, and Nuclear Mode PINs",
            "IMP" to "MSIX installations are explicitly exempt from direct-installer uninstall protection because Windows controls Store package removal",
            "NEW" to "Dashboard notice explains how to switch from the Microsoft Store package to the latest GitHub EXE when anti-uninstall protection is needed",
            "NEW" to "Block Schedules now let you select installed apps, search the app list, add custom process names, and edit, enable, disable, or delete recurring schedules",
            "SEC" to "Global PIN protection now covers schedule changes, keyword changes, VPN and Network Shield changes, Always-On disabling, and disabling Windows startup",
            "NEW" to "Global PIN management is available directly in Block Defense, including set, change, generate, and remove actions",
            "IMP" to "Block Schedule enforcement now applies the selected apps through the same process-monitoring path as Standalone Block, Daily Allowance, and Always-On Enforcement",
            "IMP" to "VPN Shield, domain blocking, Network Shield keyword rules, and the regular Keyword Blocker remain independent enforcement layers with clear status and protection controls",
            "FIX" to "Network firewall rules now normalize process names, validate direction/action/profile state, retry unresolved executable paths, and drain PowerShell output safely",
            "FIX" to "Hosts blocking now writes both IPv4 and IPv6 loopback entries and correctly handles all loopback address forms",
            "NEW" to "Keyword Blocker now provides an explicit, PIN-protected way to suggest terms for Network Shield without copying or changing rules automatically",
            "NEW" to "Keyword Blocker links directly to the official FocusFlow Microsoft Edge extension for browser URL coverage",
            "IMP" to "Blocking documentation now distinguishes native foreground-title matching from browser URL and page-description matching, which requires the browser extension",
            "IMP" to "Windows enforcement screens explain administrator requirements and the practical limits of hosts/firewall blocking against Secure DNS, VPN routing, cached connections, and third-party uninstallers",
            "IMP" to "Keyword Blocker help now explains that regular keyword matches can close the entire browser and recommends Network Cutoff Rules when users need to keep tabs and unsaved work open",
            "REMOVED" to "Resource Monitor Service and feature-usage telemetry — FocusFlow no longer collects or sends periodic JVM/OS health snapshots, threshold alerts, or feature activity events",
            "FIX" to "Discord crash reporting now completes its bounded webhook request before the JVM exits, preventing fatal reports from being lost",
            "FIX" to "Feedback delivery now checks Discord responses and reports failures instead of showing a false success state",
            "NEW" to "Focus Launcher now uses dedicated undecorated fullscreen windows on every monitor, with a secondary-screen lock view and the normal FocusFlow window hidden during sessions",
            "NEW" to "Focus Launcher sessions now support a one-time generated session PIN for ending sessions, unlocking Hard Lock, and starting breaks",
            "NEW" to "Launcher sessions now support no-break, fixed-count, or unlimited break plans with configurable 3, 5, 10, or 15-minute break durations",
            "IMP" to "Launcher window Z-order now follows the foreground app: selected apps can be used normally while other foreground processes bring the launcher back to the top",
            "IMP" to "Taskbar hiding is continuously guarded during launcher mode and automatically released during breaks, session exit, and crash recovery",
            "IMP" to "Focus Launcher app selection now detects installed curated apps and restores the user's previous selection",
            "IMP" to "Focus Launcher now shows the same always-visible scrollbar used throughout the app, making long app lists easy to navigate",
            "REMOVED" to "Replaced the legacy single-window Focus Launcher overlay with the dedicated multi-monitor launcher window architecture"
        )
    ),
    ChangelogEntry(
        version    = "1.1.8",
        date       = "August 2026",
        badge      = "STABLE",
        badgeColor = Success,
        changes    = listOf(
            "REMOVED" to "Resource Monitor Service and feature-usage telemetry — FocusFlow no longer collects or sends periodic JVM/OS health snapshots, threshold alerts, or feature activity events",
            "NEW" to "Microsoft Edge extension promotion — shown once on the 20th app launch with a direct link to the official FocusFlow Edge Add-ons listing",
            "IMP" to "Edge extension promotion can be dismissed permanently; it will not appear again after dismissal or installation",
            "FIX" to "Discord crash reporting now completes its bounded webhook request before the JVM exits, preventing fatal reports from being lost",
            "FIX" to "Feedback delivery now checks Discord responses and reports failures instead of showing a false success state"
        )
    ),
    ChangelogEntry(
        version    = "1.1.7",
        date       = "August 2026",
        badge      = "STABLE",
        badgeColor = Success,
        changes    = listOf(
            "NEW" to "Microsoft Store rating prompt — smart review dialog shown after the 10th app open, triggered by task completion, focus session end, standalone block expiry, or PIN unlock; 30-day snooze on decline, permanent dismiss on rate",
            "NEW" to "In-app feedback channel — 'Report an Issue' option inside the rating dialog sends feedback directly to the team via Discord; shown only when webhook is configured",
            "FIX" to "Microsoft Store deep-link now correctly targets the FocusFlow listing (Product ID wired to the live Store page)"
        )
    ),
    ChangelogEntry(
        version    = "1.1.6",
        date       = "July 2026",
        badge      = "STABLE",
        badgeColor = Success,
        changes    = listOf(
            "IMP" to "Restored all improvements and fixes from v1.1.1 through v1.1.4 — collapsible sidebar, Restart as Administrator button, Nuclear Mode PIN, Nuclear Mode screen, aversion sound fix, block overlay countdown fix, donate button, Android promo dialog, kiosk break countdown drift fix, and all associated stability and concurrency fixes"
        )
    ),
    ChangelogEntry(
        version    = "1.1.5",
        date       = "July 2026",
        badge      = "STABLE",
        badgeColor = Success,
        changes    = listOf(
            "NEW" to "Nuclear Mode PIN — 4-character PIN exclusively for the Nuclear Mode off-switch; set under Settings → Advanced → Nuclear Mode PIN; independent of Global PIN and Session PIN",
            "SEC" to "Nuclear Mode off-switch is now PIN-gated — toggling off in Settings requires the PIN when one is set; kiosk mode (FocusLauncherService) bypasses the UI gate as intended",
            "FIX" to "App picker duplicate-key crash — FocusLauncher app list (×2), Allowance picker, and Timed Block picker now use composite keys (processName + index) so duplicate process names from the scanner no longer cause an IllegalStateException",
            "FIX" to "Blocked Apps report duplicate-key crash — items list now uses composite key (displayName + index) so the same process stored under different display-name casing by different enforcement paths no longer causes IllegalArgumentException in LazyColumn"
        )
    ),
    ChangelogEntry(
        version    = "1.1.4",
        date       = "July 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW" to "Collapsible sidebar — collapse to icon-only mode; hover for tooltips; state remembered between sessions",
            "NEW" to "Restart as Administrator button — one-click button in bottom-right corner",
            "FIX" to "Ctrl+4 shortcut mismatch — tooltip said 'Block Defense' but navigated to App Blocker; both now correct",
            "NEW" to "Nuclear Mode moved into Block Controls — dedicated screen with live status, escape-route coverage, blocked attempts, enable/disable, and PIN management",
            "FIX" to "Block overlay countdown — repeated detections no longer reset the dismissal timer or hide the Dismiss button",
            "FIX" to "Aversion sound not playing — audio pipeline reinitialises clip on each call so sound fires reliably",
            "IMP" to "Localization keys added for 'Standalone Block' and 'Contact & Reports' sidebar labels (7 languages)",
            "NEW" to "CPU model name in diagnostics — reported in anonymous health telemetry; queried once via wmic and cached",
            "NEW" to "CPU load tracking — process and system-wide CPU % sampled every minute; period average and peak in hourly heartbeat",
            "NEW" to "Machine tier classification — Low / Mid / High based on core count and RAM",
            "NEW" to "CPU spike alert — yellow diagnostic alert if FocusFlow's own process exceeds 25% CPU",
            "UPD" to "Telemetry consent dialog updated to mention CPU snapshots"
        )
    ),
    ChangelogEntry(
        version    = "1.1.3",
        date       = "July 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW" to "Nuclear Mode PIN — 4-character PIN exclusively for the Nuclear Mode off-switch; independent of Global PIN and session PINs",
            "SEC" to "Nuclear Mode off-switch now PIN-gated — toggling off requires the PIN when set",
            "FIX" to "App picker duplicate-key crash (FocusLauncher ×2, Allowance picker, Timed Block picker) — list index appended as tiebreaker"
        )
    ),
    ChangelogEntry(
        version    = "1.1.2",
        date       = "July 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW" to "Donate button — passive ♥ icon in Dashboard header; opens UPI / international instructions",
            "NEW" to "Android promo on app update — AndroidPromoDialog fires automatically on first open of a new version",
            "NEW" to "Android promo on block screen — typed URL appears after 3rd blocked attempt; resets every 30 days",
            "NEW" to "Android promo cooldown — resets every 30 days; shows at 3 app opens instead of 10",
            "FIX" to "Kiosk mode break countdown drift — now uses wall-clock polled at 500 ms for drift-free display",
            "FIX" to "breakSecondsAccumulated race — converted to AtomicLong",
            "FIX" to "toggleHardLock() non-atomic flip — replaced with a compareAndSet loop",
            "FIX" to "Accidental kiosk exit — Exit button now shows a confirmation dialog instead of calling exit() directly"
        )
    ),
    ChangelogEntry(
        version    = "1.1.1",
        date       = "June 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "FIX" to "Privacy & Terms onboarding — no scroll modifier; accept checkbox clipped off-screen; page is now scrollable",
            "FIX" to "Add Task / Edit Task dialogs — no scroll modifier; fields below fold unreachable; both now scroll within 520 dp max height",
            "FIX" to "OutOfMemoryError in system tray — tray icon now pre-scaled to exact OS-requested size; autoSize disabled",
            "FIX" to "JNA Memory cleaner / coroutine OOM — downstream from tray OOM; fixed at root cause; JVM heap ceiling raised",
            "FIX" to "LazyColumn missing stable keys in Stats screen",
            "FIX" to "LazyVerticalGrid missing stable keys in Focus Launcher Overlay",
            "FIX" to "File descriptor leak in process enforcement — processes now started with DISCARD redirects",
            "FIX" to "NetworkBlocker PowerShell output reader — explicit stdin close, use{} stream scope, 64 KB output cap",
            "FIX" to "WinEventHook / GlobalKeyboardHook thread null-deref race — local val captured before use",
            "FIX" to "FloatingBlockOverlay Graphics2D unsafe cast — safe cast with early return",
            "FIX" to "FocusLauncherOverlay clock ticker coroutine leak — while(true) changed to while(isActive)",
            "FIX" to "App.kt stale task pre-population — focusPreloadTask now cleared on navigation away from Focus screen",
            "FIX" to "JMX physical memory unsafe cast — cast to Number first, then .toLong()",
            "FIX" to "Nuclear Mode tasklist OOM guard — output capped at 256 KB",
            "FIX" to "Focus Launcher Overlay icon unsafe !! — captured in immutable local val before use",
            "SEC" to "Hardcoded Discord webhook URLs removed — now injected at build time via JVM system property; absent by default in user builds",
            "IMP" to "JVM heap raised to 1 GB (-Xmx1g); initial allocation 128 MB; soft-reference eviction tuned"
        )
    ),
    ChangelogEntry(
        version    = "1.1.0",
        date       = "June 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "FIX" to "Privacy & Terms onboarding screen — page had no scroll modifier so the accept checkbox was clipped below the visible area on all standard displays, leaving the Next button permanently disabled; page is now scrollable",
            "FIX" to "Add Task and Edit Task dialogs — tall form (10+ fields, focus mode card, app picker, PIN toggle) had no scroll modifier; fields below the fold were completely unreachable; both dialogs now scroll within a 520 dp max height",
            "FIX" to "OutOfMemoryError in system tray — WTrayIconPeer.updateNativeImage OOM caused by isImageAutoSize=true triggering AWT's lazy FilteredImageSource scaling pipeline; tray icon is now scaled once to the exact OS-requested size and autoSize is disabled",
            "FIX" to "JNA Memory cleaner and coroutine OOM — downstream heap exhaustion from the tray OOM; fixed by eliminating the root cause and raising JVM heap ceiling",
            "FIX" to "LazyColumn items in Stats screen missing stable keys — sessions and tasks lists now use key = { it.id } preventing incorrect animations and scroll-position loss on list updates",
            "FIX" to "LazyVerticalGrid in Focus Launcher Overlay missing stable keys — app tiles now use key = { it.processName }",
            "IMP" to "JVM heap raised from 512 MB to 1 GB (-Xmx1g); initial allocation raised to 128 MB (-Xms128m); added -XX:SoftRefLRUPolicyMSPerMB=50 to evict Skiko/JNA soft-reference caches faster under memory pressure"
        )
    ),
    ChangelogEntry(
        version    = "1.0.9",
        date       = "June 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW" to "Resource Monitor Service — anonymous JVM / OS health telemetry sent to a private developer Discord channel on an hourly heartbeat",
            "NEW" to "Heap threshold alerts — instant Discord notification when heap exceeds 75 % (warning) or 90 % (critical) of max, with 30-minute cooldown to prevent flooding",
            "NEW" to "Thread spike alert — fires when live thread count surpasses 150, helping catch runaway executor leaks early",
            "NEW" to "Resource metrics collected: heap used / total / max MB, non-heap, physical RAM, CPU cores, live / daemon / peak thread counts, GC collections and pause time",
            "NEW" to "Full feature usage telemetry — Nuclear Mode enable/disable (with blocked-attempt count), Emergency Break activate/deactivate (budget snapshot), Focus Session start/end (planned vs actual, completion rate, blocked attempts), Focus Launcher enter/exit/break/hard-lock, Standalone Block start/stop, Pomodoro cycle completed + settings saved, Launch-at-Login toggles, and Onboarding completion — all anonymous, all opt-out via Settings",
            "IMP" to "Privacy policy, onboarding screen (all 7 languages), and Settings privacy section updated to accurately describe all anonymous telemetry collected",
            "IMP" to "Privacy section in Settings updated — crash reports and resource telemetry share a single 'Send anonymous diagnostics' toggle with a clear description of what is and is not collected",
            "IMP" to "Zero PII guarantee — no usernames, task names, file paths, IP addresses or app content are ever included in any telemetry payload",
            "FIX" to "Missing @Volatile on background Job references in 8 services (DailyAllowanceTracker, AutoBackupService, RecurringTaskService, TaskAlarmService, WeeklyReportService, BlockScheduleService, HostsBlocker, FocusSessionService) — shutdown thread could read a stale null and silently skip cancel(), leaving loops running after teardown",
            "FIX" to "StandaloneBlockService build error — missing import kotlinx.coroutines.flow.update caused compilation failure",
            "FIX" to "Missing @Volatile on NuclearMode.monitorJob — shutdown thread calling disable() could see a stale null and skip cancel(), leaving the escape-process kill loop running after teardown",
            "FIX" to "Missing @Volatile on KillSwitchService.countdownJob — countdown Job written on AWT tray thread was invisible to the IO/shutdown thread reading it in deactivate(), risking a leaked timer coroutine through shutdown",
            "FIX" to "Missing @Volatile on FocusLauncherService.breakJob and sessionTimerJob — both fields written on UI/IO threads and read by exit() on the shutdown thread; without visibility guarantee, cancel() could silently no-op on a stale null",
            "FIX" to "Missing @Volatile on BreakEnforcer.breakJob — field written on the Compose main thread and read by reset() called from FocusSessionService on an IO coroutine; cross-thread read could see stale null and skip cancel()",
            "FIX" to "Session not linked to task in database — FocusSessionService.start() was never passed the task ID (tid) when launching from a task card, quick-pick chip, or Ctrl+Enter shortcut; sessions were saved with taskId = null, breaking task–session correlation in stats",
            "FIX" to "deleteWithUndo showed 'deleted' snackbar while the task was still visible — deletion was deferred until snackbar expiry with no optimistic UI update; task now disappears immediately and is restored from DB if the user clicks Undo",
            "FIX" to "Keyword Blocker count in the enforcement panel was hardcoded to 0; always showed 'None configured' regardless of configured keywords — now loaded from DB on every reload()"
        )
    ),
    ChangelogEntry(
        version    = "1.0.8",
        date       = "June 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "FIX"  to "OutOfMemoryError on startup — tray icon load now catches Throwable (not just Exception), falling back to the programmatic icon gracefully on low-memory machines",
            "FIX"  to "Onboarding crash on rapid Back clicks — 300 ms debounce prevents 'mutex not locked' error caused by Compose gesture cleanup racing AnimatedContent exit animations",
            "IMP"  to "Scrollbars always visible at rest (subtle purple track) across all 17 scrollable screens — hover near the right edge to light it up, no more invisible guessing",
            "IMP"  to "Scrollbar thumb widened to 8 dp and native Compose Desktop hover colour now works correctly (alpha modifier that was overriding it removed)",
            "NEW"  to "Android app sidebar button now opens a popup with App Gallery and GitHub APK options — GitHub path includes a SAI sideload guide explaining restricted-settings lift",
            "NEW"  to "Keyboard Shortcuts page added to onboarding flow (page 5, after Permissions) — users see all shortcuts before finishing setup",
            "NEW"  to "Keyboard Shortcuts section added to How to Use screen — Ctrl+1–5, Ctrl+,, Ctrl+N, Ctrl+F, Ctrl+P, Ctrl+Enter all documented with context notes",
            "IMP"  to "MSIX store logos now scaled from the real focusflow_256.png source — preserves rounded-corner artwork instead of flat GDI+ redraw",
            "IMP"  to "MSIX StoreLogo.png (50×50) added — was missing, causing Store listing to show a generic placeholder icon",
            "IMP"  to "Build workflow reads app version dynamically from build.gradle.kts — bumping version in one place updates manifest, artifact filename and all CI outputs automatically"
        )
    ),
    ChangelogEntry(
        version    = "1.0.7",
        date       = "May 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "FIX"  to "Daily allowances — usage tracking and quota enforcement now work correctly",
            "NEW"  to "ShortcutTooltip + AppLocals components — reusable tooltip and app-wide DI primitives",
            "NEW"  to "Global Ctrl+1–5, Ctrl+, keyboard shortcuts for instant screen navigation",
            "NEW"  to "Screen-specific shortcuts: Dashboard, Tasks and Focus shortcuts documented in tooltips",
            "NEW"  to "Sound volume slider in Settings — live-adjust aversion-tone volume (0–100%)",
            "NEW"  to "Block Overlay Duration slider in Settings — set dismiss time from 2 s to 15 s",
            "NEW"  to "Task deletion with Undo snackbar — accidental deletes are fully recoverable",
            "NEW"  to "Keyword Blocker 'Clear All' now shows a confirmation dialog before wiping the list",
            "IMP"  to "Block Defense screen — 'Edit in App Blocker →' button opens the blocker directly",
            "IMP"  to "App Blocker manual-entry errors are now field-specific (duplicate / empty / invalid)",
            "IMP"  to "Focus screen shows helper hint when Focus Mode is disabled",
            "IMP"  to "Stats (Yesterday / Week) and Reports (Sessions) tabs show loading spinners",
            "IMP"  to "Empty-state cards in App Blocker (Always-Block tab), Stats and Reports screens"
        )
    ),
    ChangelogEntry(
        version    = "1.0.5",
        date       = "May 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW"  to "Keyword Blocker — block browser tabs matching custom words or presets",
            "NEW"  to "Block Defense screen — all enforcement layers in one place",
            "NEW"  to "Active/Live status screen — real-time view of every running block",
            "NEW"  to "How to Use guide — accordion help sections for every feature",
            "NEW"  to "Changelog screen (you're reading it!)",
            "NEW"  to "Emergency Break — 5-minute daily kill switch in the tray menu; pauses all enforcement layers instantly",
            "NEW"  to "Watchdog auto-restart — FocusFlow relaunches itself every 2 minutes via Task Scheduler if it ever gets killed or crashes",
            "NEW"  to "Standalone blocker: Date Range scheduling — pick exact start and end date/time for a block",
            "IMP"  to "SideNav now shows Android-style grouped sections",
            "IMP"  to "FocusScreen Enforcement panel expanded with sub-rows",
            "IMP"  to "Dashboard header shows X/Y tasks done subtitle",
            "IMP"  to "Tray menu shows live countdown of remaining break budget (resets at midnight)",
            "IMP"  to "Kill switch respects Nuclear Mode — even escape-process blocking is paused during the grace period",
            "IMP"  to "Scheduled blocks show a live countdown until the block begins, then switch to remaining time",
            "FIX"  to "CMD, PowerShell and other shells now killed during any enforcement — Nuclear Mode no longer required",
            "FIX"  to "App crash on process kill permission denied on non-Windows OS"
        )
    ),
    ChangelogEntry(
        version    = "1.0.4",
        date       = "April 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW"  to "Habits tracker with emoji support and calendar heatmap",
            "NEW"  to "Reports screen — weekly and all-time productivity summaries",
            "NEW"  to "Daily Notes with mood selector",
            "NEW"  to "Always-On enforcement toggle in Settings",
            "NEW"  to "Onboarding dialog on first launch",
            "IMP"  to "StatsScreen redesigned with Yesterday / Today / Week / All-Time tabs",
            "IMP"  to "Streak banner and bitter truth card in Stats",
            "FIX"  to "Block schedules not reloading after changes"
        )
    ),
    ChangelogEntry(
        version    = "1.0.3",
        date       = "March 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW"  to "Block Schedules — define recurring time windows for app blocking",
            "NEW"  to "Daily Allowances — allow apps for a limited daily usage time",
            "NEW"  to "Session PIN — require a PIN to end a focus session early",
            "NEW"  to "Sound Aversion toggle in Settings",
            "IMP"  to "AppBlockerScreen rewritten with pick-from-running-apps support",
            "IMP"  to "Standalone block panel added to Focus tab",
            "FIX"  to "Network block (Windows Firewall rule) not applied consistently"
        )
    ),
    ChangelogEntry(
        version    = "1.0.2",
        date       = "February 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW"  to "Pomodoro mode with configurable work / break / long-break intervals",
            "NEW"  to "Session notes field during focus session",
            "NEW"  to "Distraction counter during session",
            "NEW"  to "TasksScreen with priority, tags, recurring task support",
            "IMP"  to "DashboardScreen shows live session countdown",
            "FIX"  to "Recurring tasks not generating correctly on weekly cadence"
        )
    ),
    ChangelogEntry(
        version    = "1.0.1",
        date       = "January 2026",
        badge      = "",
        badgeColor = Color.Transparent,
        changes    = listOf(
            "NEW"  to "App Blocker with process-kill enforcement",
            "NEW"  to "Focus session timer with pause / resume",
            "NEW"  to "Block overlay shown when blocked app is detected",
            "NEW"  to "Temptation log — records every blocked-app attempt",
            "IMP"  to "SQLite database for persistent storage",
            "FIX"  to "Window not restoring from system tray on some machines"
        )
    ),
    ChangelogEntry(
        version    = "1.0.0",
        date       = "December 2025",
        badge      = "INITIAL",
        badgeColor = OnSurface2,
        changes    = listOf(
            "NEW"  to "Initial release of FocusFlow PC desktop app",
            "NEW"  to "Dashboard, Tasks, Focus, Stats screens",
            "NEW"  to "Profile & Settings screens",
            "NEW"  to "Privacy & Permissions screen",
            "NEW"  to "TBTechs branding and FocusFlow logo"
        )
    )
)

/** The newest release entry is the source of truth for dashboard What's New. */
internal val LATEST_CHANGELOG_ENTRY: ChangelogEntry?
    get() = CHANGELOG.firstOrNull()

internal val LATEST_CHANGELOG_VERSION: String?
    get() = LATEST_CHANGELOG_ENTRY?.version

private val BADGE_COLOR = mapOf(
    "NEW" to Purple80,
    "IMP" to Warning,
    "FIX" to Error,
    "SEC" to Color(0xFF29B6F6),
    "UPD" to Color(0xFF26C6DA),
    "REMOVED" to Error
)

@Composable
fun ChangelogScreen() {
    val scrollState = rememberScrollState()

    Box(modifier = Modifier.fillMaxSize().background(Surface)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 32.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.History, contentDescription = null, tint = Purple80, modifier = Modifier.size(28.dp))
                Text("Changelog", style = MaterialTheme.typography.headlineLarge, color = OnSurface)
            }
            Text("What's new in FocusFlow PC by TBTechs", style = MaterialTheme.typography.bodyMedium, color = OnSurface2)

            CHANGELOG.forEach { entry ->
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surface2)
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "v${entry.version}",
                            color = OnSurface,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp
                        )
                        if (entry.badge.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(entry.badgeColor.copy(alpha = 0.2f))
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    entry.badge,
                                    color = entry.badgeColor,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text(entry.date, color = OnSurface2, style = MaterialTheme.typography.bodySmall)
                    }

                    HorizontalDivider(color = Surface3, thickness = 1.dp)

                    entry.changes.forEach { (tag, text) ->
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background((BADGE_COLOR[tag] ?: OnSurface2).copy(alpha = 0.15f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    tag,
                                    color = BADGE_COLOR[tag] ?: OnSurface2,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.sp
                                )
                            }
                            Text(
                                text,
                                color = OnSurface2,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 1.dp)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }

        FfVerticalScrollbar(
            scrollState = scrollState,
            modifier    = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 4.dp)
        )
    }
}

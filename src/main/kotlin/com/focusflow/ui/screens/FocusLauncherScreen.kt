package com.focusflow.ui.screens

import com.focusflow.data.SettingWriteException
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.focusflow.data.Database
import com.focusflow.data.models.FocusLauncherPreset
import com.focusflow.enforcement.EnforcementLog
import com.focusflow.enforcement.InstalledAppsScanner
import com.focusflow.enforcement.isWindows
import com.focusflow.i18n.LocalizationManager
import com.focusflow.services.FocusLauncherApp
import com.focusflow.services.FocusLauncherEntryResult
import com.focusflow.services.FocusLauncherService
import com.focusflow.ui.components.ShortcutTooltip
import com.focusflow.ui.components.FfVerticalScrollbar
import com.focusflow.ui.components.InfoTooltip
import com.focusflow.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

// The quick lengths in chip order, and the chip selected on open: see FocusLauncherDurations.
private val DURATION_PRESETS = FocusLauncherDurations.presets
private const val CUSTOM_DURATION_INDEX = -1
private const val MAX_CUSTOM_DURATION_MINUTES = 24 * 60
private const val LOCKDOWN_NOTICE_DISMISSED_SETTING = "launcher_lockdown_notice_dismissed"
private const val PROTECTED_PROCESSES_NOTICE_DISMISSED_SETTING =
    "launcher_protected_processes_notice_dismissed"

internal suspend fun <T> runLauncherSetupLoader(
    loaderName: String,
    load: suspend () -> T,
    onSuccess: (T) -> Unit,
    onFailure: (Throwable) -> Unit,
    onComplete: () -> Unit = {},
    logFailure: suspend (String, Throwable) -> Unit = { name, failure ->
        withContext(Dispatchers.IO) {
            EnforcementLog.warn("FocusLauncherScreen", "$name loader failed", failure)
        }
    }
) {
    try {
        val value = try {
            load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            try {
                logFailure(loaderName, failure)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Logging must not prevent the screen from recovering from the loader failure.
            }
            onFailure(failure)
            return
        }
        onSuccess(value)
    } finally {
        onComplete()
    }
}

private fun formatDuration(totalMinutes: Int): String {
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return when {
        hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
        hours > 0 -> "${hours}h"
        else -> "${minutes}m"
    }
}

private fun resolveDurationMinutes(durationIndex: Int, customDurationMinutes: Int?): Int? =
    when {
        durationIndex == CUSTOM_DURATION_INDEX ->
            checkNotNull(customDurationMinutes) { "Custom duration selected without a duration value" }
        durationIndex in DURATION_PRESETS.indices -> DURATION_PRESETS[durationIndex].second
        else -> error("Invalid Focus Launcher duration index: $durationIndex")
    }

@Composable
fun FocusLauncherScreen(onNavigateToSettings: () -> Unit = {}) {
    val strings = LocalizationManager.strings

    var selectedApps     by remember { mutableStateOf<Set<String>>(emptySet()) }
    var availableApps    by remember { mutableStateOf<List<FocusLauncherApp>>(emptyList()) }
    var searchQuery      by remember { mutableStateOf("") }
    var durationIndex    by remember { mutableStateOf(FocusLauncherDurations.defaultIndex) }
    var customDurationMinutes by remember { mutableStateOf<Int?>(null) }
    var showCustomDurationDialog by remember { mutableStateOf(false) }
    var customHoursText   by remember { mutableStateOf("1") }
    var customMinutesText by remember { mutableStateOf("0") }
    var isLoading        by remember { mutableStateOf(true) }
    var appScanAttempt   by remember { mutableStateOf(0) }
    var appScanFailed    by remember { mutableStateOf(false) }
    var appSelectionEdited by remember { mutableStateOf(false) }
    var confirmEnter     by remember { mutableStateOf(false) }
    var showAdminWarning by remember { mutableStateOf(false) }
    var breaksAllowed     by remember { mutableStateOf(1) }
    var breakDurationMins by remember { mutableStateOf(5) }
    var showPinBeforeEnter by remember { mutableStateOf(false) }
    var pinSaveFailed by remember { mutableStateOf(false) }
    var generatedPin       by remember { mutableStateOf("") }
    var allowedAppsExpanded by remember { mutableStateOf(false) }
    var showLockdownNotice by remember { mutableStateOf(true) }
    var showProtectedProcessesNotice by remember { mutableStateOf(true) }
    var noticesLoaded by remember { mutableStateOf(false) }
    var launcherPresets    by remember { mutableStateOf<List<FocusLauncherPreset>>(emptyList()) }
    var showPresetDialog   by remember { mutableStateOf(false) }
    var showChainEntryGate by remember { mutableStateOf(false) }
    var chainEntryPin by remember { mutableStateOf("") }
    var chainEntryError by remember { mutableStateOf<String?>(null) }
    var chainGateUnavailable by remember { mutableStateOf(false) }
    var chainEntryChecking by remember { mutableStateOf(false) }
    var chainAllowancePinVerified by remember { mutableStateOf(false) }
    var showEntryBlockedMessage by remember { mutableStateOf(false) }
    var showNoResolvableAppsDialog by remember { mutableStateOf(false) }
    var noResolvableAppNames by remember { mutableStateOf<List<String>>(emptyList()) }

    val durationMinutes = resolveDurationMinutes(durationIndex, customDurationMinutes)

    // The shared elevation manager caches the in-process token query.
    val isAdmin = remember { com.focusflow.enforcement.ElevationManager.isElevated }

    val isActive  by FocusLauncherService.isActive.collectAsState()
    val canBreak  by FocusLauncherService.canTakeBreak.collectAsState()
    val chainAllowanceState by com.focusflow.services.LauncherChainAllowance.state.collectAsState()
    val scope     = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val filteredAvailableApps = remember(searchQuery, availableApps) {
        val query = searchQuery.trim()
        if (query.isBlank()) {
            availableApps
        } else {
            availableApps.filter {
                it.displayName.contains(query, ignoreCase = true) ||
                    it.processName.contains(query, ignoreCase = true)
            }
        }
    }

    fun proceedToLauncherConfirmation() {
        if (!isAdmin && isWindows) {
            showAdminWarning = true
        } else {
            confirmEnter = true
        }
    }

    fun requestLauncherEntry() {
        chainAllowancePinVerified = false
        scope.launch {
            val state = withContext(Dispatchers.IO) {
                com.focusflow.services.LauncherChainAllowance.refresh()
            }
            when {
                !state.readable -> {
                    chainGateUnavailable = true
                    chainEntryError = strings.launcherChainUnavailable
                    showChainEntryGate = true
                }
                state.enabled -> {
                    chainGateUnavailable = false
                    chainEntryError = null
                    chainEntryPin = ""
                    showChainEntryGate = true
                }
                else -> proceedToLauncherConfirmation()
            }
        }
    }

    LaunchedEffect(appScanAttempt) {
        isLoading = true
        appScanFailed = false
        runLauncherSetupLoader(
            loaderName = "Installed app scan",
            load = {
                withContext(Dispatchers.IO) {
                    InstalledAppsScanner.getCuratedApps()
                        .map {
                            FocusLauncherApp(
                                processName = it.processName,
                                displayName = it.displayName,
                                exePath = it.exePath,
                                candidateIssue = it.issue
                            )
                        }
                        .sortedBy { it.displayName }
                }
            },
            onSuccess = { apps ->
                availableApps = apps
                selectedApps = apps.filter { it.isSelectable }
                    .map { it.processName.lowercase() }.toSet()
                appSelectionEdited = false
            },
            onFailure = {
                availableApps = emptyList()
                selectedApps = emptySet()
                appScanFailed = true
            },
            onComplete = { isLoading = false }
        )
    }

    // Each setup loader has its own recovery boundary. Failure in preferences,
    // presets, or notices must not cancel or delay the installed-app scan.
    LaunchedEffect(availableApps) {
        val apps = availableApps
        if (apps.isEmpty()) return@LaunchedEffect
        runLauncherSetupLoader(
            loaderName = "Saved app selection",
            load = {
                withContext(Dispatchers.IO) {
                    Database.getSetting("launcher_selected_apps")
                }
            },
            onSuccess = { persisted ->
                if (!appSelectionEdited) {
                    selectedApps = if (persisted != null && persisted.isNotBlank()) {
                        val saved = persisted.split(",").filter { it.isNotBlank() }
                            .map { it.trim().lowercase() }.toSet()
                        val installed = apps.filter { it.isSelectable }
                            .map { it.processName.lowercase() }.toSet()
                        installed.intersect(saved)
                    } else {
                        apps.filter { it.isSelectable }
                            .map { it.processName.lowercase() }.toSet()
                    }
                }
            },
            onFailure = {
                // Keep the selectable-app defaults installed by the app scan.
            }
        )
    }

    LaunchedEffect(Unit) {
        runLauncherSetupLoader(
            loaderName = "Launcher chain settings",
            load = {
                withContext(Dispatchers.IO) {
                    com.focusflow.services.LauncherChainAllowance.refresh()
                }
            },
            onSuccess = {},
            onFailure = {}
        )
    }

    LaunchedEffect(Unit) {
        runLauncherSetupLoader(
            loaderName = "Saved launcher presets",
            load = { withContext(Dispatchers.IO) { Database.getFocusLauncherPresets() } },
            onSuccess = { launcherPresets = it },
            onFailure = { launcherPresets = emptyList() }
        )
    }

    LaunchedEffect(Unit) {
        runLauncherSetupLoader(
            loaderName = "Launcher notice preferences",
            load = {
                withContext(Dispatchers.IO) {
                    Pair(
                        Database.getSetting(LOCKDOWN_NOTICE_DISMISSED_SETTING) == "true",
                        Database.getSetting(PROTECTED_PROCESSES_NOTICE_DISMISSED_SETTING) == "true"
                    )
                }
            },
            onSuccess = { noticeDismissals ->
                showLockdownNotice = !noticeDismissals.first
                showProtectedProcessesNotice = !noticeDismissals.second
            },
            onFailure = {
                // If dismissal state is unavailable, show both safety notices.
                showLockdownNotice = true
                showProtectedProcessesNotice = true
            },
            onComplete = { noticesLoaded = true }
        )
    }

    if (isActive) {
        ActiveLauncherBanner()
        return
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state              = listState,
            modifier           = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
        // ── Header ───────────────────────────────────────────────────────────
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(
                    modifier         = Modifier.size(48.dp).clip(RoundedCornerShape(14.dp))
                        .background(Purple80.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.GridView, null, tint = Purple80, modifier = Modifier.size(26.dp))
                }
                Column {
                    Text(strings.launcherTitle, style = MaterialTheme.typography.headlineSmall,
                        color = OnSurface, fontWeight = FontWeight.Bold)
                    Text(strings.launcherSubtitle,
                        style = MaterialTheme.typography.bodySmall, color = OnSurface2)
                }
            }
        }

        if (appScanFailed) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(Error.copy(alpha = 0.08f))
                        .border(1.dp, Error.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Warning, null, tint = Error, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            "Couldn't load installed apps",
                            color = Error,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "The app scan failed. Retry to scan again; you can still use the setup screen.",
                            color = OnSurface2,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(
                        onClick = { appScanAttempt++ },
                        enabled = !isLoading
                    ) {
                        Text("Retry")
                    }
                }
            }
        }

        if (chainAllowanceState.everEnabled) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surface2)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        strings.settingsLauncherChainAllowance,
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        when {
                            !chainAllowanceState.readable -> strings.launcherChainUnavailable
                            chainAllowanceState.enabled -> strings.launcherChainStatusOn
                            else -> strings.launcherChainStatusOff
                        },
                        color = when {
                            !chainAllowanceState.readable -> Warning
                            chainAllowanceState.enabled -> Purple80
                            else -> OnSurface2
                        },
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        // ── Warning banner ───────────────────────────────────────────────────
        if (noticesLoaded && showLockdownNotice) {
            item {
                Row(
                    modifier              = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(Warning.copy(alpha = 0.08f))
                        .border(1.dp, Warning.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment     = Alignment.Top
                ) {
                    Icon(Icons.Default.Warning, null, tint = Warning, modifier = Modifier.size(16.dp).padding(top = 2.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(strings.launcherFullOsLockdown, color = Warning, fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodySmall)
                        Text(
                            "Taskbar hidden, keyboard shortcuts disabled, all non-selected apps killed. " +
                            (if (canBreak) "One 5-minute break available today. " else "Break already used today. ") +
                            "Requires PIN to exit if hard-locked.",
                            color = OnSurface2, style = MaterialTheme.typography.bodySmall
                        )
                    }
                    IconButton(
                        onClick = {
                            showLockdownNotice = false
                            scope.launch(Dispatchers.IO) {
                                when (val write = Database.writeSetting(
                                    LOCKDOWN_NOTICE_DISMISSED_SETTING,
                                    "true"
                                )) {
                                    Database.SettingWrite.Ok -> Unit
                                    is Database.SettingWrite.Failed -> EnforcementLog.warn(
                                        "FocusLauncherScreen",
                                        "Could not persist dismissal of the full OS lockdown notice",
                                        write.cause
                                    )
                                }
                            }
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Dismiss full OS lockdown notice",
                            tint = OnSurface2,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // ── Admin status card ─────────────────────────────────────────────────
        if (isWindows) {
            item(key = "adminStatus") {
                if (isAdmin) {
                    // Green "all clear" chip
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Success.copy(alpha = 0.09f))
                            .border(1.dp, Success.copy(alpha = 0.22f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment     = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.AdminPanelSettings,
                            contentDescription = null,
                            tint     = Success,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            "Running as Administrator — full kiosk lockdown enabled",
                            color      = Success,
                            fontWeight = FontWeight.Medium,
                            style      = MaterialTheme.typography.bodySmall
                        )
                    }
                } else {
                    // Red warning card with relaunch button
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Error.copy(alpha = 0.08f))
                            .border(1.dp, Error.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
                            .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment     = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            Icons.Default.AdminPanelSettings,
                            contentDescription = null,
                            tint     = Error,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "Not running as Administrator",
                                color      = Error,
                                fontWeight = FontWeight.SemiBold,
                                style      = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "Sign-Out and Fast User Switching won't be hidden. Two OS escape routes remain open.",
                                color = OnSurface2,
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.sp
                            )
                        }
                        Button(
                            onClick = { com.focusflow.services.ElevationRelaunchService.request() },
                            colors  = ButtonDefaults.buttonColors(containerColor = Error),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Icon(
                                Icons.Default.AdminPanelSettings,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "Run as Admin",
                                fontSize   = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // ── Launcher limitations ──────────────────────────────────────────────
        if (noticesLoaded && showProtectedProcessesNotice) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(Warning.copy(alpha = 0.07f))
                        .border(1.dp, Warning.copy(alpha = 0.22f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(Icons.Default.Info, null, tint = Warning, modifier = Modifier.size(17.dp))
                    Text(
                        "Windows core, input and driver, security, audio, accessibility, " +
                            "FocusFlow, and Java runtime processes are always protected and will not be terminated. " +
                            "Some user processes may also require Administrator rights to stop.",
                        modifier = Modifier.weight(1f),
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                    IconButton(
                        onClick = {
                            showProtectedProcessesNotice = false
                            scope.launch(Dispatchers.IO) {
                                when (val write = Database.writeSetting(
                                    PROTECTED_PROCESSES_NOTICE_DISMISSED_SETTING,
                                    "true"
                                )) {
                                    Database.SettingWrite.Ok -> Unit
                                    is Database.SettingWrite.Failed -> EnforcementLog.warn(
                                        "FocusLauncherScreen",
                                        "Could not persist dismissal of the protected-process notice",
                                        write.cause
                                    )
                                }
                            }
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Dismiss protected-process notice",
                            tint = OnSurface2,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // ── Collapsible allowed-app selection ─────────────────────────────────
        item {
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Surface3)
                    .clickable { allowedAppsExpanded = !allowedAppsExpanded }
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Default.Apps, null, tint = Purple80, modifier = Modifier.size(20.dp))
                    Column {
                        Text(
                            "Select allowed apps",
                            color = OnSurface,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "${selectedApps.size} of ${availableApps.count { it.isSelectable }} selected",
                            color = OnSurface2,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Icon(
                    if (allowedAppsExpanded) Icons.Default.KeyboardArrowUp
                    else Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = OnSurface2
                )
            }
        }

        if (allowedAppsExpanded) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Allowed apps",
                        color = OnSurface,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                appSelectionEdited = true
                                selectedApps = emptySet()
                            },
                            enabled = selectedApps.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Unselect all", color = if (selectedApps.isNotEmpty()) Warning else OnSurface2)
                        }
                        TextButton(
                            onClick = {
                                appSelectionEdited = true
                                selectedApps = availableApps.filter { it.isSelectable }
                                    .map { it.processName.lowercase() }.toSet()
                            },
                            enabled = availableApps.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Select all", color = Purple80)
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(Purple80.copy(alpha = 0.07f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Info, null, tint = Purple80, modifier = Modifier.size(16.dp))
                    Text(
                        "Only selected user apps are allowed to remain open during the session. " +
                            "Protected system and driver processes are handled separately.",
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Saved presets", color = OnSurface, fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(
                        onClick = { showPresetDialog = true },
                        enabled = selectedApps.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Purple80)
                    ) {
                        Icon(Icons.Default.Add, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Save current", fontSize = 11.sp)
                    }
                }
            }

            if (launcherPresets.isNotEmpty()) {
                items(launcherPresets, key = { "launcher-preset:${it.id}" }) { preset ->
                    val availableNames = availableApps.filter { it.isSelectable }
                        .map { it.processName.lowercase() }.toSet()
                    val presetApps = preset.processNames.map { it.lowercase() }.filter { it in availableNames }.toSet()
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
                            .background(Surface3)
                            .clickable {
                                appSelectionEdited = true
                                selectedApps = presetApps
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Icon(Icons.Default.Bookmark, null, tint = Purple80, modifier = Modifier.size(17.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(preset.name, color = OnSurface, fontWeight = FontWeight.Medium,
                                style = MaterialTheme.typography.bodySmall)
                            Text("${presetApps.size} installed app${if (presetApps.size == 1) "" else "s"}",
                                color = OnSurface2, fontSize = 11.sp)
                        }
                        ShortcutTooltip("Delete preset") {
                            IconButton(
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        Database.deleteFocusLauncherPreset(preset.id)
                                        val updated = Database.getFocusLauncherPresets()
                                        withContext(Dispatchers.Main) { launcherPresets = updated }
                                    }
                                },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Default.Delete, null, tint = OnSurface2.copy(alpha = 0.55f),
                                    modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }

            item {
                Text(
                    "Installed apps detected on this computer. Uncheck anything you do not want available.",
                    color = OnSurface2,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // ── Search & add ──────────────────────────────────────────────────
            item {
                Spacer(Modifier.height(4.dp))
                    Text(strings.launcherAddMoreApps, color = OnSurface, fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(strings.launcherSearchApps, color = OnSurface2) },
                    leadingIcon = { Icon(Icons.Default.Search, null, tint = OnSurface2, modifier = Modifier.size(18.dp)) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {{
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, null, tint = OnSurface2, modifier = Modifier.size(16.dp))
                        }
                    }} else null,
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Purple80,
                        unfocusedBorderColor = Surface3
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (isLoading) {
                item {
                    Box(Modifier.fillMaxWidth().height(80.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Purple80, modifier = Modifier.size(28.dp))
                    }
                }
            } else if (availableApps.isEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .background(Surface3).padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Info, null, tint = OnSurface2, modifier = Modifier.size(16.dp))
                        Text(strings.launcherNoAppsYet, color = OnSurface2,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else if (filteredAvailableApps.isEmpty()) {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "No apps match \"$searchQuery\"",
                            color = OnSurface2,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            } else {
                // The process name is the app identity; the section prefix prevents
                // collisions with search results in this LazyColumn.
                items(filteredAvailableApps, key = { "available:${it.processName.lowercase()}" }) { app ->
                    val key = app.processName.lowercase()
                    val checked = key in selectedApps
                    AppSelectRow(
                        app = app,
                        checked = checked,
                        onToggle = {
                            appSelectionEdited = true
                            selectedApps = if (checked) selectedApps - key else selectedApps + key
                        }
                    )
                }
            }

        }

        // ── Duration ─────────────────────────────────────────────────────────
        item {
            Spacer(Modifier.height(4.dp))
            Text(strings.launcherSessionDuration, color = OnSurface, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DURATION_PRESETS.forEachIndexed { idx, (label, _) ->
                    val selected = durationIndex == idx
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) Purple80 else Surface3)
                            .border(1.dp, if (selected) Purple80 else Color.Transparent, RoundedCornerShape(8.dp))
                            .clickable { durationIndex = idx }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label,
                            color      = if (selected) Color.White else OnSurface2,
                            style      = MaterialTheme.typography.bodySmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
                val customSelected = durationIndex == CUSTOM_DURATION_INDEX
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (customSelected) Purple80 else Surface3)
                        .border(
                            1.dp,
                            if (customSelected) Purple80 else Color.Transparent,
                            RoundedCornerShape(8.dp)
                        )
                        .clickable {
                            customHoursText = customDurationMinutes
                                ?.let { (it / 60).toString() } ?: "1"
                            customMinutesText = customDurationMinutes
                                ?.let { (it % 60).toString() } ?: "0"
                            showCustomDurationDialog = true
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (customSelected && customDurationMinutes != null) {
                            "Custom · ${formatDuration(customDurationMinutes!!)}"
                        } else {
                            "Custom"
                        },
                        color = if (customSelected) Color.White else OnSurface2,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (customSelected) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }
        }

        // ── Break configuration ──────────────────────────────────────────────
        item {
            Text("Breaks", color = OnSurface, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "None", 1 to "1", 2 to "2", -1 to "∞").forEach { (count, label) ->
                    FilterChip(
                        selected = breaksAllowed == count,
                        onClick = { breaksAllowed = count },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = Purple80.copy(alpha = .2f),
                            selectedLabelColor = Purple80
                        )
                    )
                }
            }
            if (breaksAllowed != 0) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(3, 5, 10, 15).forEach { mins ->
                        FilterChip(
                            selected = breakDurationMins == mins,
                            onClick = { breakDurationMins = mins },
                            label = { Text("${mins}m") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Purple80.copy(alpha = .2f),
                                selectedLabelColor = Purple80
                            )
                        )
                    }
                }
            }
        }

        // ── Enter button ──────────────────────────────────────────────────────
        item {
            Spacer(Modifier.height(8.dp))
            val appsForSession = availableApps.filter {
                it.isSelectable && it.processName.lowercase() in selectedApps
            }
            Button(
                onClick = ::requestLauncherEntry,
                enabled  = appsForSession.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape    = RoundedCornerShape(14.dp),
                colors   = ButtonDefaults.buttonColors(containerColor = Purple80)
            ) {
                Icon(Icons.Default.Lock, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (appsForSession.isEmpty()) strings.launcherSelectAtLeastOne
                    else "${strings.launcherEnterLauncher} · ${appsForSession.size} app${if (appsForSession.size == 1) "" else "s"}",
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(24.dp))
        }
        }
        FfVerticalScrollbar(
            listState = listState,
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
        )
    }

    if (showCustomDurationDialog) {
        val hours = customHoursText.toIntOrNull() ?: 0
        val minutes = customMinutesText.toIntOrNull() ?: 0
        val customDurationError = when {
            customHoursText.isBlank() || customMinutesText.isBlank() ->
                "Enter hours and minutes."
            hours !in 0..24 ->
                "Hours must be between 0 and 24."
            minutes !in 0..59 ->
                "Minutes must be between 0 and 59."
            hours * 60 + minutes < 1 ->
                "Duration must be at least 1 minute."
            hours * 60 + minutes > MAX_CUSTOM_DURATION_MINUTES ->
                "Custom sessions can be at most 24 hours."
            else -> null
        }
        val customDurationValid = customDurationError == null

        AlertDialog(
            onDismissRequest = { showCustomDurationDialog = false },
            containerColor = Surface2,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text("Custom session duration", color = OnSurface, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Choose any duration from 1 minute up to 24 hours.",
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = customHoursText,
                            onValueChange = {
                                customHoursText = it.filter(Char::isDigit).take(2)
                            },
                            label = { Text("Hours") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Purple80,
                                unfocusedBorderColor = Surface3
                            )
                        )
                        OutlinedTextField(
                            value = customMinutesText,
                            onValueChange = {
                                customMinutesText = it.filter(Char::isDigit).take(2)
                            },
                            label = { Text("Minutes") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Purple80,
                                unfocusedBorderColor = Surface3
                            )
                        )
                    }
                    if (customDurationError != null) {
                        Text(
                            customDurationError,
                            color = Error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            "Session length: ${formatDuration(hours * 60 + minutes)}",
                            color = Purple80,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        customDurationMinutes = hours * 60 + minutes
                        durationIndex = CUSTOM_DURATION_INDEX
                        showCustomDurationDialog = false
                    },
                    enabled = customDurationValid,
                    colors = ButtonDefaults.buttonColors(containerColor = Purple80)
                ) {
                    Text("Use duration")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDurationDialog = false }) {
                    Text(strings.btnCancel, color = OnSurface2)
                }
            }
        )
    }

    // ── Admin elevation warning ───────────────────────────────────────────────
    // Shown when the user tries to enter Focus Launcher without admin rights.
    // Without admin: DisableTaskMgr (HKCU) still works, but NoLogOff (HKCU)
    // and HideFastUserSwitching (HKLM) silently skip — leaving two escape routes open.
    if (showAdminWarning) {
        AlertDialog(
            onDismissRequest = {
                showAdminWarning = false
                chainAllowancePinVerified = false
            },
            containerColor   = Surface2,
            shape            = RoundedCornerShape(20.dp),
            icon = {
                Icon(
                    Icons.Default.AdminPanelSettings,
                    null,
                    tint     = Warning,
                    modifier = Modifier.size(32.dp)
                )
            },
            title = {
                Text(
                    strings.launcherAdminRequired,
                    color      = OnSurface,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "FocusFlow is not running as Administrator. Without admin rights " +
                        "two lockdown features are skipped:",
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("•", color = Warning, style = MaterialTheme.typography.bodySmall)
                            Text(
                                "Sign Out is NOT removed from the Start / Ctrl+Alt+Del screen",
                                color = Warning,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("•", color = Warning, style = MaterialTheme.typography.bodySmall)
                            Text(
                                "Fast User Switching (Switch User button) is NOT hidden",
                                color = Warning,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    Text(
                        "Relaunch as Administrator for a complete kiosk with no OS escape routes.",
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showAdminWarning = false
                        com.focusflow.services.ElevationRelaunchService.request()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Warning)
                ) {
                    Icon(Icons.Default.AdminPanelSettings, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.launcherRelaunchAdmin, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showAdminWarning = false
                        confirmEnter     = true   // proceed anyway with degraded lockdown
                    }
                ) {
                    Text(strings.launcherContinueAnyway, color = OnSurface2)
                }
            }
        )
    }

    // ── Optional chain allowance entry gate ──────────────────────────────────
    if (showChainEntryGate) {
        AlertDialog(
            onDismissRequest = {
                showChainEntryGate = false
                chainEntryPin = ""
                chainEntryError = null
                chainGateUnavailable = false
                chainAllowancePinVerified = false
            },
            containerColor = Surface2,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(strings.settingsPinRequired, color = OnSurface, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(strings.launcherChainPinGateBody, color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall)
                    if (!chainGateUnavailable) {
                        OutlinedTextField(
                            value = chainEntryPin,
                            onValueChange = { chainEntryPin = it },
                            label = { Text(strings.settingsPinLabel) },
                            singleLine = true,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                            )
                        )
                    }
                    chainEntryError?.let { message ->
                        Text(message, color = Warning, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if (!chainGateUnavailable) {
                    Button(
                        enabled = chainEntryPin.isNotBlank() && !chainEntryChecking,
                        onClick = {
                            chainEntryChecking = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    com.focusflow.services.LauncherChainAllowance.verifyEntryPin(chainEntryPin)
                                }
                                chainEntryChecking = false
                                when (result) {
                                    com.focusflow.services.LauncherChainAllowance.EntryResult.PIN_ACCEPTED -> {
                                        chainAllowancePinVerified = true
                                        showChainEntryGate = false
                                        chainEntryPin = ""
                                        chainEntryError = null
                                        proceedToLauncherConfirmation()
                                    }
                                    com.focusflow.services.LauncherChainAllowance.EntryResult.STRICT_ALLOW_LIST -> {
                                        chainAllowancePinVerified = false
                                        showChainEntryGate = false
                                        chainEntryPin = ""
                                        proceedToLauncherConfirmation()
                                    }
                                    com.focusflow.services.LauncherChainAllowance.EntryResult.INCORRECT_PIN -> {
                                        chainEntryPin = ""
                                        chainEntryError = strings.settingsIncorrectPin
                                    }
                                    com.focusflow.services.LauncherChainAllowance.EntryResult.UNAVAILABLE -> {
                                        chainGateUnavailable = true
                                        chainEntryPin = ""
                                        chainEntryError = strings.launcherChainUnavailable
                                    }
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Purple80)
                    ) { Text(strings.pinGateConfirm) }
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            showChainEntryGate = false
                            chainEntryPin = ""
                            chainEntryError = null
                            chainAllowancePinVerified = false
                            onNavigateToSettings()
                        }
                    ) { Text(strings.launcherChainTurnOffSettings, color = Purple80) }
                    TextButton(
                        onClick = {
                            showChainEntryGate = false
                            chainEntryPin = ""
                            chainEntryError = null
                            chainGateUnavailable = false
                            chainAllowancePinVerified = false
                        }
                    ) { Text(strings.btnCancel, color = OnSurface2) }
                }
            }
        )
    }

    // ── Confirm dialog ────────────────────────────────────────────────────────
    if (confirmEnter) {
        val appsForSession = availableApps.filter {
            it.isSelectable && it.processName.lowercase() in selectedApps
        }

        AlertDialog(
            onDismissRequest = {
                confirmEnter = false
                chainAllowancePinVerified = false
            },
            containerColor   = Surface2,
            shape            = RoundedCornerShape(20.dp),
            title = {
                Text(strings.launcherEnterConfirmTitle, color = OnSurface, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "This will hide the taskbar, disable system shortcuts, and restrict you " +
                        "to ${appsForSession.size} app${if (appsForSession.size == 1) "" else "s"}" +
                        if (durationMinutes != null) " for $durationMinutes minutes." else ". No time limit.",
                        color = OnSurface2, style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        when {
                            breaksAllowed == 0 -> "Breaks are disabled for this session."
                            breaksAllowed == -1 -> "Breaks are unlimited; each lasts $breakDurationMins minutes."
                            else -> "$breaksAllowed break${if (breaksAllowed == 1) "" else "s"} available; each lasts $breakDurationMins minutes."
                        },
                        color = Warning, style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmEnter = false
                        val saved = appsForSession.joinToString(",") { it.processName.lowercase() }
                        scope.launch(Dispatchers.IO) {
                            Database.setSetting("launcher_selected_apps", saved)
                            try {
                                val pin = FocusLauncherService.preparePin()
                                withContext(Dispatchers.Main) {
                                    generatedPin = pin.orEmpty() // empty: the user's own Session PIN
                                    showPinBeforeEnter = true
                                }
                            } catch (failure: SettingWriteException) {
                                withContext(Dispatchers.Main) { pinSaveFailed = true }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Purple80)
                ) { Text(strings.launcherEnterLauncher) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmEnter = false
                    chainAllowancePinVerified = false
                }) {
                    Text(strings.btnCancel, color = OnSurface2)
                }
            }
        )
    }

    // ── One-time session PIN ──────────────────────────────────────────────────
    if (showPinBeforeEnter) {
        AlertDialog(
            onDismissRequest = { },
            containerColor = Surface2,
            shape = RoundedCornerShape(20.dp),
            icon = {
                Icon(Icons.Default.Key, null, tint = Purple80, modifier = Modifier.size(32.dp))
            },
            title = {
                Text(if (generatedPin.isEmpty()) "Your own Session PIN" else "Your Session PIN", color = OnSurface, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (generatedPin.isEmpty()) {
                        Text(
                            "Use the Session PIN you set in Settings to take breaks and end the session.",
                            color = OnSurface2,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            "Write this down — you'll need it to take breaks and end the session.",
                            color = OnSurface2,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Box(
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Surface3)
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                generatedPin.chunked(4).joinToString(" "),
                                color = Purple80,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Text(
                            "This PIN will not be shown again.",
                            color = Warning,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPinBeforeEnter = false
                        generatedPin = ""
                        val appsForSession = availableApps.filter {
                            it.isSelectable && it.processName.lowercase() in selectedApps
                        }
                        scope.launch(Dispatchers.IO) {
                            val result = FocusLauncherService.enter(
                                apps = appsForSession,
                                durationMinutes = durationMinutes,
                                breaksAllowed = breaksAllowed,
                                breakSeconds = breakDurationMins * 60,
                                chainAllowancePinVerified = chainAllowancePinVerified
                            )
                            withContext(Dispatchers.Main) {
                                chainAllowancePinVerified = false
                                when (result) {
                                    FocusLauncherEntryResult.Started -> Unit
                                    FocusLauncherEntryResult.Blocked ->
                                        showEntryBlockedMessage = true
                                    is FocusLauncherEntryResult.NoResolvableApps -> {
                                        noResolvableAppNames = result.appNames
                                        showNoResolvableAppsDialog = true
                                    }
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Purple80)
                ) { Text(if (generatedPin.isEmpty()) "Start" else "I've noted it — Start") }
            },
            dismissButton = {
                // Lets the user back out before the session starts. The PIN that was
                // just generated is discarded, so it can't be used for anything later.
                OutlinedButton(
                    onClick = {
                        showPinBeforeEnter = false
                        generatedPin = ""
                        chainAllowancePinVerified = false
                        scope.launch(Dispatchers.IO) {
                            FocusLauncherService.discardPreparedPin()
                        }
                    }
                ) { Text("Cancel – Go back", color = OnSurface) }
            }
        )
    }

    if (pinSaveFailed) {
        AlertDialog(
            onDismissRequest = { pinSaveFailed = false },
            containerColor = Surface2,
            title = { Text("PIN settings could not be saved", color = OnSurface) },
            text = { Text(com.focusflow.services.PinPolicy.SETTINGS_WRITE_ERROR, color = OnSurface2) },
            confirmButton = { TextButton(onClick = { pinSaveFailed = false }) { Text("OK", color = Purple80) } }
        )
    }

    if (showNoResolvableAppsDialog) {
        AlertDialog(
            onDismissRequest = { showNoResolvableAppsDialog = false },
            containerColor = Surface2,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text("Apps unavailable", color = OnSurface, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "None of the selected app executables could be found. No Focus Launcher restrictions were started.",
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (noResolvableAppNames.isNotEmpty()) {
                        Text(
                            noResolvableAppNames.distinct().joinToString(),
                            color = Warning,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showNoResolvableAppsDialog = false }) {
                    Text("OK", color = Purple80)
                }
            }
        )
    }

    if (showEntryBlockedMessage) {
        AlertDialog(
            onDismissRequest = { showEntryBlockedMessage = false },
            containerColor = Surface2,
            shape = RoundedCornerShape(20.dp),
            title = { Text(strings.settingsPinRequired, color = OnSurface, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    strings.launcherChainUnavailable,
                    color = OnSurface2,
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showEntryBlockedMessage = false
                        onNavigateToSettings()
                    }
                ) { Text(strings.launcherChainTurnOffSettings, color = Purple80) }
            },
            dismissButton = {
                TextButton(onClick = { showEntryBlockedMessage = false }) {
                    Text(strings.btnCancel, color = OnSurface2)
                }
            }
        )
    }

    // ── Save launcher preset ────────────────────────────────────────────────────
    if (showPresetDialog) {
        var presetName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPresetDialog = false },
            containerColor = Surface2,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text("Save allowed-app preset", color = OnSurface, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "${selectedApps.size} selected app${if (selectedApps.size == 1) "" else "s"} " +
                            "will be saved for quick reuse.",
                        color = OnSurface2,
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = presetName,
                        onValueChange = { presetName = it },
                        placeholder = { Text("Preset name", color = OnSurface2) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Purple80,
                            unfocusedBorderColor = Surface3,
                            focusedTextColor = OnSurface,
                            unfocusedTextColor = OnSurface
                        )
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val name = presetName.trim()
                        if (name.isNotBlank() && selectedApps.isNotEmpty()) {
                            val preset = FocusLauncherPreset(
                                id = UUID.randomUUID().toString(),
                                name = name,
                                processNames = selectedApps.toList()
                            )
                            showPresetDialog = false
                            scope.launch(Dispatchers.IO) {
                                Database.upsertFocusLauncherPreset(preset)
                                val updated = Database.getFocusLauncherPresets()
                                withContext(Dispatchers.Main) { launcherPresets = updated }
                            }
                        }
                    },
                    enabled = presetName.trim().isNotBlank() && selectedApps.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = Purple80)
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPresetDialog = false }) {
                    Text(strings.btnCancel, color = OnSurface2)
                }
            }
        )
    }
}

@Composable
private fun AppSelectRow(app: FocusLauncherApp, checked: Boolean, onToggle: () -> Unit) {
    val tooltipText = buildString {
        append("Executable: ")
        append(app.exePath ?: "Path not resolved")
        app.candidateIssue?.let { append("\nStatus: ${it.label}") }
    }
    InfoTooltip(text = tooltipText) {
        Row(
            modifier              = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(if (checked) Purple80.copy(alpha = 0.07f) else Surface3)
                .clickable(enabled = app.isSelectable) {
                    if (app.isSelectable) onToggle()
                }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment     = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    app.displayName,
                    color = if (app.isSelectable) OnSurface else OnSurface2,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(app.processName, color = OnSurface2,
                    style = MaterialTheme.typography.bodySmall, fontSize = 11.sp)
                app.candidateIssue?.let { issue ->
                    Text(
                        issue.label,
                        color = Warning,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 10.sp
                    )
                }
            }
            Checkbox(
                checked = checked,
                onCheckedChange = { if (app.isSelectable) onToggle() },
                enabled = app.isSelectable,
                colors = CheckboxDefaults.colors(checkedColor = Purple80)
            )
        }
    }
}

@Composable
private fun ActiveLauncherBanner() {
    val sessionApps  by FocusLauncherService.sessionApps.collectAsState()
    val sessionEndMs by FocusLauncherService.sessionEndMs.collectAsState()
    var remaining    by remember { mutableStateOf<Long>(-1L) }

    LaunchedEffect(sessionEndMs) {
        while (true) {
            remaining = FocusLauncherService.remainingSeconds()
            kotlinx.coroutines.delay(1_000)
        }
    }

    Box(
        modifier         = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier            = Modifier.padding(40.dp)
        ) {
            Box(
                modifier         = Modifier.size(64.dp).clip(CircleShape)
                    .background(Purple80.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Lock, null, tint = Purple80, modifier = Modifier.size(32.dp))
            }

            Text("Focus Launcher is active", color = OnSurface,
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

            if (sessionApps.isNotEmpty()) {
                Text(
                    "${sessionApps.size} app${if (sessionApps.size == 1) "" else "s"} in session",
                    color = OnSurface2, style = MaterialTheme.typography.bodyMedium
                )
            }

            if (remaining >= 0L) {
                val mins = remaining / 60
                val secs = remaining % 60
                Text(
                    if (remaining > 0L) "%02d:%02d remaining".format(mins, secs) else "Session ending…",
                    color      = if (remaining in 1..299L) Warning else Purple80,
                    style      = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold
                )
            } else {
                Text("No time limit", color = OnSurface2, style = MaterialTheme.typography.bodyMedium)
            }

            Text(
                "Switch to the launcher overlay to manage your session.",
                color     = OnSurface2,
                style     = MaterialTheme.typography.bodySmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

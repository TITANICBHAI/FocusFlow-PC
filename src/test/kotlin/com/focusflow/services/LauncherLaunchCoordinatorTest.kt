package com.focusflow.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LauncherLaunchCoordinatorTest {
    private val app = FocusLauncherApp(
        processName = "sample.exe",
        displayName = "Sample",
        exePath = "C:\\Apps\\sample.exe"
    )

    @Test
    fun duplicateClicksOnlyScheduleOneSpawn() = runTest {
        val platform = FakeLaunchPlatform(this)
        val coordinator = coordinator(platform, backgroundScope)

        assertTrue(coordinator.request(app))
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])
        assertFalse(coordinator.request(app))
        runCurrent()

        assertEquals(1, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun spawnFailureIsVisibleAndRetryable() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Failed("test spawn failure")
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.SpawnFailed, failed.code)
        assertEquals("Couldn't start this app. Tap to retry.", failed.reason)
        assertTrue(failed.canRetry)
        assertEquals(1, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun everyTerminalAttemptEmitsOneSummaryWithTraceFields() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Failed("test spawn failure")
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()

        platform.spawnResult = SpawnResult.Started(101L)
        platform.windowAppearsAtMs = platform.nowMs()
        val secondApp = FocusLauncherApp(
            processName = "second.exe",
            displayName = "Second",
            exePath = "C:\\Apps\\second.exe"
        )
        coordinator.request(secondApp)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()

        val summaries = logs.filter { " summary=true " in " $it " }
        assertEquals(2, summaries.size)
        val failedSummary = summaries.single { "exe=sample.exe" in it }
        val openedSummary = summaries.single { "exe=second.exe" in it }
        assertTrue("result=Failed(code=SpawnFailed)" in failedSummary)
        assertTrue("spawnPid=none" in failedSummary)
        assertTrue("spawnAlive=not-spawned" in failedSummary)
        assertTrue("snapshotMs=" in failedSummary)
        assertTrue("spawnMs=" in failedSummary)
        assertTrue("firstWindowMs=" in failedSummary)
        assertTrue("raiseMs=" in failedSummary)
        assertTrue("focusFlowElevated=true" in failedSummary)
        assertTrue("foregroundLockCall=lock=true" in failedSummary)
        assertTrue("result=Opened" in openedSummary)
        assertTrue("spawnPid=101" in openedSummary)
        assertTrue("spawnAlive=true" in openedSummary)
        assertTrue("tierResults=[fake=true" in openedSummary)

        val attemptIds = summaries.map { Regex("attemptId=([^ ]+)").find(it)!!.groupValues[1] }
        assertNotEquals(attemptIds[0], attemptIds[1])
        attemptIds.forEach { id ->
            assertEquals(1, summaries.count { "attemptId=$id " in it })
            val attemptLogs = logs.filter { it.startsWith("attemptId=$id ") }
            assertTrue(attemptLogs.size <= 10, "attempt $id logged ${attemptLogs.size} lines")
        }
        val openedAttemptId = Regex("attemptId=([^ ]+)")
            .find(openedSummary)!!
            .groupValues[1]
        val openedLogs = logs.filter { it.startsWith("attemptId=$openedAttemptId ") }
        assertTrue(openedLogs.any { "phase=snapshot start" in it })
        assertTrue(openedLogs.any { "phase=awaitWindow start reason=spawn" in it })
        assertTrue(openedLogs.any { "phase=raise start" in it })
        coordinator.cancelAll()
    }

    @Test
    fun raiseAndInternalFailuresEachEmitOneSummary() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(42L, nowMs(), app.processName)
            windows += WindowRef(handle = 420L, pid = 42L)
            raiseSuccess = false
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(
            LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS +
                LauncherLaunchCoordinator.RAISE_RETRY_DELAY_MS *
                (LauncherLaunchCoordinator.MAX_RAISE_ATTEMPTS - 1)
        )
        runCurrent()

        platform.findInstancesFailure = IllegalStateException("test snapshot failure")
        val internalErrorApp = FocusLauncherApp(
            processName = "internal-error.exe",
            displayName = "Internal error",
            exePath = "C:\\Apps\\internal-error.exe"
        )
        coordinator.request(internalErrorApp)
        runCurrent()

        val summaries = logs.filter { " summary=true " in " $it " }
        assertEquals(2, summaries.size)
        val raiseFailed = summaries.single { "exe=sample.exe" in it }
        val internalFailed = summaries.single { "exe=internal-error.exe" in it }
        assertTrue("result=Failed(code=RaiseFailed)" in raiseFailed)
        assertTrue("tierResults=[fake=false, fake=false, fake=false]" in raiseFailed)
        assertTrue("result=Failed(code=Internal)" in internalFailed)
        val attemptIds = summaries.map { Regex("attemptId=([^ ]+)").find(it)!!.groupValues[1] }
        attemptIds.forEach { id ->
            assertEquals(1, summaries.count { "attemptId=$id " in it })
        }
        coordinator.cancelAll()
    }

    @Test
    fun delayedWindowIsRaisedAfterItRemainsStable() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            windowAppearsAtMs = 300L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(600L)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertEquals(1, platform.raisedWindows.size)
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(6, platform.windowPollsForSpawnedPid)
        coordinator.cancelAll()
    }

    @Test
    fun deadOnArrivalFailsQuicklyAndTheNextTapSpawns() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnedProcessAlive = false
        }
        val logs = mutableListOf<String>()
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(4_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertTrue(failed.canRetry)
        assertEquals(1, platform.spawnCount)
        val firstAttemptId = Regex("attemptId=([^ ]+)")
            .find(logs.first())!!
            .groupValues[1]
        val firstAttemptLogs = logs.filter { it.startsWith("attemptId=$firstAttemptId ") }
        assertTrue(firstAttemptLogs.size <= 10, "attempt logged ${firstAttemptLogs.size} lines")
        assertEquals(1, firstAttemptLogs.count { " summary=true " in " $it " })
        assertTrue(firstAttemptLogs.single { " summary=true " in " $it " }
            .contains("result=Failed(code=ExitedEarly)"))

        assertTrue(coordinator.request(app))
        runCurrent()
        assertEquals(2, platform.spawnCount)
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun backwardWallClockDoesNotExtendSpawnDebounce() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnedProcessAlive = false
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(4_000L)
        runCurrent()
        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])

        platform.clockOffsetMs = -10_000L
        assertTrue(coordinator.request(app))
        runCurrent()

        assertEquals(2, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun existingWindowIsRaisedWithoutSpawning() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(42L, nowMs(), app.processName)
            windows += WindowRef(handle = 420L, pid = 42L)
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()

        assertEquals(0, platform.spawnCount)
        assertEquals(listOf(WindowRef(420L, 42L)), platform.raisedWindows)
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun foregroundVerificationAcceptsAnotherWindowFromTrackedProcess() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(42L, nowMs(), app.processName)
            windows += WindowRef(handle = 420L, pid = 42L)
            raiseSuccess = false
            foregroundPidOverride = 42L
            foregroundRootOwnerOverride = 777L
        }
        val logs = mutableListOf<String>()
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()

        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(1, platform.raiseCount)
        assertEquals(0, platform.spawnCount)
        assertTrue(logs.any { "foreground-owner=tracked-pid" in it })
        assertTrue(logs.any { "result=Opened" in it })
        coordinator.cancelAll()
    }

    @Test
    fun foreignForegroundIsRejectedAndEachRaiseAttemptReselectsTheWindow() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(42L, nowMs(), app.processName)
            raiseSuccess = false
            foregroundPidOverride = 999L
            windowSchedule = { _, pids ->
                if (42L in pids) {
                    listOf(WindowRef(420L + raisedWindows.size, 42L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(
            LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS +
                LauncherLaunchCoordinator.RAISE_RETRY_DELAY_MS *
                LauncherLaunchCoordinator.MAX_RAISE_ATTEMPTS
        )
        runCurrent()

        assertEquals(
            listOf(420L, 421L, 422L),
            platform.raisedWindows.map(WindowRef::handle)
        )
        assertEquals(0, platform.spawnCount)
        assertEquals(LauncherLaunchCoordinator.MAX_RAISE_ATTEMPTS, platform.raiseCount)
        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertTrue(coordinator.request(app), "a failed raise must allow a fresh click")
        coordinator.cancelAll()
    }

    @Test
    fun raisePhaseIsBoundedAndATimedOutRaiseCanBeRetried() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(42L, nowMs(), app.processName)
            windows += WindowRef(handle = 420L, pid = 42L)
            raiseDelayMs = 5_000L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(
            LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS +
                LauncherLaunchCoordinator.RAISE_PHASE_BUDGET_MS
        )
        runCurrent()

        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(1, platform.raiseCount)
        assertTrue(
            platform.nowMs() <= LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS +
                LauncherLaunchCoordinator.RAISE_PHASE_BUDGET_MS,
            "raise work must not exceed its hard budget"
        )

        platform.raiseDelayMs = 0L
        assertTrue(coordinator.request(app))
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(2, platform.raiseCount)
        coordinator.cancelAll()
    }

    @Test
    fun oldInstanceWithoutWindowAllowsOneNewSpawn() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                41L,
                nowMs() - LauncherLaunchCoordinator.ATTACH_WINDOW_MS - 10_000L,
                app.processName
            )
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun quickReopenSpawnsAgainAfterThePreviousProcessExits() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResults.add(SpawnResult.Started(100L))
            spawnResults.add(SpawnResult.Started(200L))
            windowAppearsAtMs = 0L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()
        assertEquals(1, platform.spawnCount)

        platform.spawnedProcessEntries.clear()
        platform.windowAppearsAtMs = null
        advanceTimeBy(7_700L)
        coordinator.request(app)
        runCurrent()

        assertEquals(2, platform.spawnCount)
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun cancelAllStopsAWindowRaiseThatHasNotStarted() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            windowAppearsAtMs = 150L
            raiseGate = CompletableDeferred()
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(150L)
        runCurrent()
        assertEquals(0, platform.raisedWindows.size)

        coordinator.cancelAll()
        runCurrent()

        assertTrue(platform.raisedWindows.isEmpty())
        assertTrue(coordinator.states.value.isEmpty())
        val summaries = logs.filter { " summary=true " in " $it " }
        assertEquals(1, summaries.size)
        assertTrue("result=Failed(code=Cancelled)" in summaries.single())
    }

    @Test
    fun timedOutLiveChainIsSpawnedAgainOnTheNextTap() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResults.add(SpawnResult.Started(100L))
            spawnResults.add(SpawnResult.Started(200L))
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_WAIT_MS)
        runCurrent()
        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(1, platform.spawnCount)

        advanceTimeBy(10 * 60_000L)
        runCurrent()
        assertTrue(coordinator.request(app))
        runCurrent()

        assertEquals(2, platform.spawnCount)
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun watchdogInvalidatesWorkerReturningFromSnapshotBeforeItCanSpawn() = runTest {
        val gate = CompletableDeferred<Unit>()
        val platform = FakeLaunchPlatform(this).apply {
            snapshotGate = gate
            snapshotGateIsNonCancellable = true
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(
            LauncherLaunchCoordinator.WINDOW_WAIT_MS +
                LauncherLaunchCoordinator.WATCHDOG_MARGIN_MS
        )
        runCurrent()
        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])

        platform.snapshotGate = null
        platform.windowAppearsAtMs = platform.nowMs()
        assertTrue(coordinator.request(app))
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(1, platform.spawnCount)

        gate.complete(Unit)
        runCurrent()
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(1, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun cancelDuringAwaitLeavesNoStateOrLateRaise() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this)
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        assertEquals(1, platform.spawnCount)

        coordinator.cancel(app)
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()

        assertTrue(coordinator.states.value.isEmpty())
        assertTrue(platform.raisedWindows.isEmpty())
        assertTrue(platform.spawnedProcessAlive, "cancelling the wait must not kill the spawned app")
        assertEquals(1, logs.count { " summary=true " in " $it " })
        assertTrue(logs.single { " summary=true " in " $it " }
            .contains("result=Failed(code=Cancelled)"))
        coordinator.cancelAll()
    }

    @Test
    fun cancelDuringSpawnCannotPublishLateState() = runTest {
        val gate = CompletableDeferred<Unit>()
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            spawnGate = gate
            spawnGateIsNonCancellable = true
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        assertEquals(0, platform.spawnCount)

        coordinator.cancel(app)
        runCurrent()
        assertTrue(coordinator.states.value.isEmpty())

        gate.complete(Unit)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertTrue(coordinator.states.value.isEmpty())
        assertEquals(1, logs.count { " summary=true " in " $it " })
        assertTrue(logs.single { " summary=true " in " $it " }
            .contains("result=Failed(code=Cancelled)"))
        coordinator.cancelAll()
    }

    @Test
    fun slowLiveProcessOpensOnTheFirstAttempt() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            snapshotProvider = { _ ->
                if (spawnCount == 0) emptyList()
                else listOf(
                    ProcessSnapshotEntry(
                        pid = 100L,
                        creationTimeMs = 0L,
                        processName = app.processName,
                        executablePath = app.exePath
                    )
                )
            }
            windowSchedule = { now, pids ->
                if (now >= 35_000L && 100L in pids) {
                    listOf(WindowRef(handle = 1_100L, pid = 100L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(36_000L)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun stubHandoffUnderTheInstallRootJoinsTheLaunchChain() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            snapshotProvider = { now ->
                when {
                    spawnCount == 0 -> emptyList()
                    now < 1_000L -> listOf(
                        ProcessSnapshotEntry(
                            pid = 100L,
                            creationTimeMs = 0L,
                            processName = app.processName,
                            executablePath = app.exePath
                        )
                    )
                    now < 2_000L -> emptyList()
                    else -> listOf(
                        ProcessSnapshotEntry(
                            pid = 200L,
                            creationTimeMs = 2_000L,
                            processName = "helper.exe",
                            executablePath = "C:\\Apps\\helper.exe"
                        )
                    )
                }
            }
            windowSchedule = { now, pids ->
                if (now >= 6_000L && 200L in pids) {
                    listOf(WindowRef(handle = 1_200L, pid = 200L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(6_600L)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertEquals(listOf(WindowRef(handle = 1_200L, pid = 200L)), platform.raisedWindows)
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun unreadableSpawnedProcessCanStillOwnTheFoundWindow() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnedProcessAlive = false
            windowAppearsAtMs = 0L
            snapshotProvider = { _ ->
                if (spawnCount == 0) emptyList()
                else listOf(
                    ProcessSnapshotEntry(
                        pid = 100L,
                        creationTimeMs = 0L,
                        processName = "",
                        executablePath = null
                    )
                )
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()

        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(100L, platform.raisedWindows.single().pid)
        coordinator.cancelAll()
    }

    @Test
    fun splashWindowIsReplacedByTheMainWindowWhenItAppears() = runTest {
        val splash = WindowRef(
            handle = 421L,
            pid = 42L,
            ownerless = false,
            hasTitle = false,
            reasonableSize = false,
            zOrder = 0
        )
        val main = WindowRef(
            handle = 422L,
            pid = 42L,
            ownerless = true,
            hasTitle = true,
            reasonableSize = true,
            zOrder = 1
        )
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                pid = 42L,
                startedAtMs = nowMs(),
                processName = app.processName,
                creationTimeMs = nowMs(),
                executablePath = app.exePath
            )
            windowSchedule = { now, pids ->
                if (42L !in pids) emptyList()
                else if (now < 300L) listOf(splash)
                else listOf(splash, main)
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(600L)
        runCurrent()

        assertEquals(listOf(main), platform.raisedWindows)
        coordinator.cancelAll()
    }

    @Test
    fun windowOrderingPrefersMainWindowQualityThenZOrder() {
        val lowerQuality = WindowRef(
            handle = 1L,
            pid = 10L,
            ownerless = false,
            hasTitle = true,
            reasonableSize = true,
            zOrder = 0
        )
        val topmostMain = WindowRef(
            handle = 2L,
            pid = 10L,
            ownerless = true,
            hasTitle = true,
            reasonableSize = true,
            zOrder = 5
        )
        val nextMain = topmostMain.copy(handle = 3L, zOrder = 8)

        assertEquals(
            listOf(topmostMain, nextMain, lowerQuality),
            orderLauncherWindows(listOf(lowerQuality, nextMain, topmostMain))
        )
    }

    @Test
    fun storeAppFailsImmediatelyWithoutSpawning() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            unsupportedLaunchReason = "Microsoft Store apps cannot be launched here."
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.StoreAppUnsupported, failed.code)
        assertFalse(failed.canRetry)
        assertEquals(0, platform.spawnCount)
        assertTrue(logs.any { "result=Failed(code=StoreAppUnsupported)" in it })
        coordinator.cancelAll()
    }

    @Test
    fun clearingANonRetryableFailureAllowsAFreshTapImmediately() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            unsupportedLaunchReason = "The executable is not available."
            executablePreflightResult = ExecutablePreflightResult.Supported
        }
        val coordinator = coordinator(platform, backgroundScope)

        assertTrue(coordinator.request(app))
        runCurrent()
        assertFalse(assertIs<LaunchState.Failed>(coordinator.states.value[app.processName]).canRetry)

        // The UI clears this terminal tile state before forwarding the new tap.
        coordinator.cancel(app)
        platform.unsupportedLaunchReason = null
        assertTrue(coordinator.request(app))
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun blockedAppGetsSpecificPreflightFailureWithoutSpawning() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this)
        val coordinator = coordinator(
            platform,
            backgroundScope,
            logs,
            ruleBlockReason = { "Schedule" }
        )

        val startedAt = testScheduler.currentTime
        assertTrue(coordinator.request(app))
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.BlockedByRule, failed.code)
        assertEquals("Blocked by FocusFlow: Schedule.", failed.reason)
        assertEquals(0, platform.spawnCount)
        assertTrue(testScheduler.currentTime - startedAt < 1_000L)
        assertTrue(logs.any { "result=Failed(code=BlockedByRule)" in it })
        coordinator.cancelAll()
    }

    @Test
    fun appRemovedFromSessionFailsWithTypedReasonWithoutSpawning() = runTest {
        val platform = FakeLaunchPlatform(this)
        val coordinator = coordinator(
            platform,
            backgroundScope,
            isAllowed = { false }
        )

        assertTrue(coordinator.request(app))
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NotAllowed, failed.code)
        assertEquals(0, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun missingExecutableFailsPreflightWithoutSpawning() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            executablePreflightResult = ExecutablePreflightResult.NotFound
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NotFound, failed.code)
        assertTrue("missing or unreadable" in failed.reason)
        assertEquals(0, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun updaterCandidateIsRejectedBeforeSpawn() = runTest {
        val updaterApp = app.copy(
            processName = "sample-update.exe",
            exePath = "C:\\Apps\\sample-update.exe"
        )
        val platform = FakeLaunchPlatform(this)
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(updaterApp)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(
            coordinator.states.value[updaterApp.processName]
        )
        assertEquals(LaunchFailureCode.UnsupportedCandidate, failed.code)
        assertEquals(0, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun preflightTimeoutFailsClosedWithoutSpawning() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            executableValidationDelayMs =
                LauncherLaunchCoordinator.PREFLIGHT_CHECK_TIMEOUT_MS + 1_000L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.PREFLIGHT_CHECK_TIMEOUT_MS)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.Internal, failed.code)
        assertEquals(0, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun commonWin32SpawnErrorsMapToFriendlyTypedFailures() = runTest {
        val cases = listOf(
            2 to LaunchFailureCode.NotFound,
            3 to LaunchFailureCode.NotFound,
            5 to LaunchFailureCode.AccessDenied,
            193 to LaunchFailureCode.UnsupportedCandidate,
            740 to LaunchFailureCode.NeedsElevation
        )

        for ((errorCode, expectedCode) in cases) {
            val testApp = app.copy(processName = "sample-$errorCode.exe")
            val logs = mutableListOf<String>()
            val platform = FakeLaunchPlatform(this).apply {
                spawnResult = SpawnResult.Failed(
                    "CreateProcess error=$errorCode, Windows launch failure detail."
                )
            }
            val coordinator = coordinator(platform, backgroundScope, logs)

            coordinator.request(testApp)
            runCurrent()

            val failed = assertIs<LaunchState.Failed>(
                coordinator.states.value[testApp.processName]
            )
            assertEquals(expectedCode, failed.code)
            assertFalse("CreateProcess error=" in failed.reason)
            assertEquals(1, platform.spawnCount)
            assertTrue(logs.any { "CreateProcess error=$errorCode" in it })
            coordinator.cancelAll()
        }
    }

    @Test
    fun cancelDuringSnapshotClearsPerAppStateAndLogsOnce() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            snapshotGate = CompletableDeferred()
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        coordinator.cancel(app)
        runCurrent()

        assertTrue(coordinator.states.value.isEmpty())
        assertEquals(1, logs.count { " summary=true " in " $it " })
        assertTrue(logs.single { " summary=true " in " $it " }
            .contains("result=Failed(code=Cancelled)"))
        coordinator.cancelAll()
    }

    @Test
    fun watchdogEndsHungRaiseAndOldAttemptCannotChangeANewerAttempt() = runTest {
        val gate = CompletableDeferred<Unit>()
        val platform = FakeLaunchPlatform(this).apply {
            spawnResults.add(SpawnResult.Started(100L))
            spawnedProcessAlive = true
            windowAppearsAtMs = 0L
            raiseGate = gate
            raiseGateIsNonCancellable = true
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()
        assertEquals(1, platform.raiseCount)
        advanceTimeBy(
            LauncherLaunchCoordinator.WINDOW_WAIT_MS +
                LauncherLaunchCoordinator.WATCHDOG_MARGIN_MS
        )
        runCurrent()

        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        platform.raiseGate = null
        platform.windowAppearsAtMs = platform.nowMs()
        assertTrue(coordinator.request(app))
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])

        gate.complete(Unit)
        runCurrent()
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(1, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun cancelDuringRaiseInvalidatesTheWorkerAndRemovesState() = runTest {
        val gate = CompletableDeferred<Unit>()
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            windowAppearsAtMs = 0L
            raiseGate = gate
            raiseGateIsNonCancellable = true
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_SELECTION_SETTLE_MS)
        runCurrent()
        coordinator.cancel(app)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertTrue(coordinator.states.value.isEmpty())
        assertEquals(1, logs.count { " summary=true " in " $it " })
        assertTrue(logs.single { " summary=true " in " $it " }
            .contains("result=Failed(code=Cancelled)"))
    }

    @Test
    fun recentBackgroundProcessWithoutAnOwnLaunchSpawnsInsteadOfWaiting() = runTest {
        // Edge-style case: helper processes keep being created, no window exists, and
        // FocusFlow did not start them. The tile must start the app, not wait 60 s.
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                pid = 77L,
                startedAtMs = nowMs(),
                processName = app.processName,
                creationTimeMs = nowMs(),
                executablePath = app.exePath
            )
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun cancelledLaunchDoesNotMakeLaterHelperProcessesLookLikeALaunchInProgress() = runTest {
        // Chrome-style, from the 2026-12-07 log: FocusFlow starts the app, no window comes,
        // the person cancels, and the app keeps creating helper processes. Those helpers
        // are not a launch in progress, so the next tap must start the app again instead
        // of waiting ("reason=attach") for a window that is never coming.
        val platform = FakeLaunchPlatform(this).apply {
            spawnResults.add(SpawnResult.Started(100L))
            spawnResults.add(SpawnResult.Started(200L))
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        assertEquals(1, platform.spawnCount)

        advanceTimeBy(5_000L)
        runCurrent()
        platform.spawnedProcessAlive = false
        platform.instances += RunningInstance(
            pid = 55L,
            startedAtMs = platform.nowMs(),
            processName = app.processName,
            creationTimeMs = platform.nowMs(),
            executablePath = app.exePath
        )
        coordinator.cancel(app)
        runCurrent()

        advanceTimeBy(1_000L)
        assertTrue(coordinator.request(app))
        runCurrent()

        assertEquals(2, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun launchThatEndedWithoutAWindowDoesNotLetLaterHelpersBlockTheNextTap() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResults.add(SpawnResult.Started(100L))
            spawnResults.add(SpawnResult.Started(200L))
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.WINDOW_WAIT_MS)
        runCurrent()
        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(1, platform.spawnCount)

        // A helper process shows up after the launch gave up.
        platform.spawnedProcessAlive = false
        platform.instances += RunningInstance(
            pid = 55L,
            startedAtMs = platform.nowMs(),
            processName = app.processName,
            creationTimeMs = platform.nowMs(),
            executablePath = app.exePath
        )
        advanceTimeBy(1_000L)
        assertTrue(coordinator.request(app))
        runCurrent()

        assertEquals(2, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun pendingOwnLaunchRequiresAProcessCreatedAfterFocusFlowStartedTheApp() {
        val now = 1_000_000L
        val launchedAt = now - 5_000L
        val none = emptySet<ProcessIdentity>()

        // Never launched by FocusFlow: nothing to wait for.
        assertFalse(
            hasPendingOwnLaunch(listOf(1L to now - 1_000L), null, now, none)
        )
        // Process older than our own launch: a leftover, not ours.
        assertFalse(
            hasPendingOwnLaunch(listOf(1L to launchedAt - 60_000L), launchedAt, now, none)
        )
        // Created after our launch and still young: attach and wait.
        assertTrue(
            hasPendingOwnLaunch(listOf(1L to launchedAt + 200L), launchedAt, now, none)
        )
        // Too old to be a launch still in progress.
        assertFalse(
            hasPendingOwnLaunch(
                listOf(1L to launchedAt + 200L),
                launchedAt,
                launchedAt + LauncherLaunchCoordinator.ATTACH_WINDOW_MS + 5_000L,
                none
            )
        )
        // A chain that already timed out is stale.
        assertFalse(
            hasPendingOwnLaunch(
                listOf(1L to launchedAt + 200L),
                launchedAt,
                now,
                setOf(ProcessIdentity(1L, launchedAt + 200L))
            )
        )
    }

    @Test
    fun shellHandoffWaitsLongerThanADirectSpawnForTheAppToAppear() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            snapshotProvider = { now ->
                if (now < 8_000L) emptyList()
                else listOf(
                    ProcessSnapshotEntry(
                        pid = 300L,
                        creationTimeMs = 8_000L,
                        processName = app.processName,
                        executablePath = app.exePath
                    )
                )
            }
            windowSchedule = { now, pids ->
                if (now >= 8_500L && 300L in pids) {
                    listOf(WindowRef(handle = 3_000L, pid = 300L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        // A direct spawn with no live process would already have failed (3 s grace).
        advanceTimeBy(6_000L)
        runCurrent()
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])

        advanceTimeBy(4_000L)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertEquals(listOf(3_000L), platform.raisedWindows.map { it.handle })
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        coordinator.cancelAll()
    }

    @Test
    fun shellHandoffGivesUpWithAClearFailureWhenNothingEverAppears() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            snapshotProvider = { _ -> emptyList() }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.HANDOFF_GONE_GRACE_MS + 2_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.ExitedEarly, failed.code)
        assertTrue(failed.canRetry)
        coordinator.cancelAll()
    }

    @Test
    fun appStartedWithAdminRightsByTheShellIsClosedAndRejected() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            elevatedPids += 300L
            snapshotProvider = { _ ->
                if (spawnCount == 0) emptyList()
                else listOf(
                    ProcessSnapshotEntry(
                        pid = 300L,
                        creationTimeMs = 0L,
                        processName = app.processName,
                        executablePath = app.exePath
                    )
                )
            }
            windowSchedule = { _, pids ->
                if (spawnCount > 0 && 300L in pids) {
                    listOf(WindowRef(handle = 3_000L, pid = 300L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NeedsElevation, failed.code)
        assertFalse(failed.canRetry)
        assertEquals(listOf(300L), platform.terminatedPids)
        assertTrue(platform.raisedWindows.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun minimizedWindowIsStillACandidateButRanksBehindANormalOne() {
        val minimized = WindowRef(
            handle = 1L, pid = 10L, ownerless = true, hasTitle = true,
            reasonableSize = true, zOrder = 0, isMinimized = true
        )
        val normal = minimized.copy(handle = 2L, zOrder = 4, isMinimized = false)

        assertEquals(
            listOf(normal, minimized),
            orderLauncherWindows(listOf(minimized, normal))
        )
        assertEquals(listOf(minimized), orderLauncherWindows(listOf(minimized)))
    }

    @Test
    fun minimizedOnlyWindowIsRaisedWithoutSpawning() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                pid = 42L,
                startedAtMs = nowMs(),
                processName = app.processName,
                creationTimeMs = nowMs(),
                executablePath = app.exePath
            )
            windowSchedule = { _, pids ->
                if (42L in pids) {
                    listOf(WindowRef(handle = 420L, pid = 42L, isMinimized = true))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(600L)
        runCurrent()

        assertEquals(0, platform.spawnCount)
        assertEquals(listOf(420L), platform.raisedWindows.map { it.handle })
        coordinator.cancelAll()
    }

    @Test
    fun spawnStrategiesTryTheLastWorkingOneFirst() {
        val token = LauncherSpawnStrategy.UserShellToken
        val full = LauncherSpawnStrategy.UserShellTokenFull
        val handoff = LauncherSpawnStrategy.ExplorerHandoff
        assertEquals(listOf(token, full, handoff), orderedSpawnStrategies(null))
        assertEquals(listOf(handoff, token, full), orderedSpawnStrategies(handoff))
        assertEquals(listOf(full, token, handoff), orderedSpawnStrategies(full))
        assertEquals(listOf(token, full, handoff), orderedSpawnStrategies(token))
    }

    @Test
    fun windowlessElevatedHandoffProcessIsRejectedWithoutWaitingForAWindow() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            elevatedPids += 300L
            snapshotProvider = { _ ->
                if (spawnCount == 0) emptyList()
                else listOf(
                    ProcessSnapshotEntry(
                        pid = 300L,
                        creationTimeMs = 0L,
                        processName = app.processName,
                        executablePath = app.exePath
                    )
                )
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NeedsElevation, failed.code)
        assertEquals(listOf(300L), platform.terminatedPids)
        assertTrue(platform.raisedWindows.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun elevatedInstanceThatWasAlreadyRunningIsNeverTerminatedByAHandoffCheck() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            elevatedPids += 301L
            snapshotProvider = { _ ->
                val old = ProcessSnapshotEntry(
                    pid = 301L,
                    creationTimeMs = -100_000L,
                    processName = app.processName,
                    executablePath = app.exePath
                )
                if (spawnCount == 0) listOf(old)
                else listOf(
                    old,
                    ProcessSnapshotEntry(
                        pid = 300L,
                        creationTimeMs = 0L,
                        processName = app.processName,
                        executablePath = app.exePath
                    )
                )
            }
            windowSchedule = { _, pids ->
                if (spawnCount > 0 && 300L in pids) {
                    listOf(WindowRef(handle = 3_000L, pid = 300L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        assertTrue(platform.terminatedPids.isEmpty())
        assertEquals(listOf(3_000L), platform.raisedWindows.map { it.handle })
        coordinator.cancelAll()
    }

    @Test
    fun handoffGivesUpAtTheShortGraceEvenWhenOldBackgroundProcessesAreStillAlive() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            snapshotProvider = { _ ->
                listOf(
                    ProcessSnapshotEntry(
                        pid = 301L,
                        creationTimeMs = -100_000L,
                        processName = app.processName,
                        executablePath = app.exePath
                    )
                )
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.HANDOFF_GONE_GRACE_MS + 2_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.ExitedEarly, failed.code)
        coordinator.cancelAll()
    }

    @Test
    fun reopeningAfterASuccessfulLaunchSpawnsEvenWithYoungLeftoverProcesses() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResults.add(SpawnResult.Started(100L))
            spawnResults.add(SpawnResult.Started(200L))
            windowSchedule = { now, pids ->
                if (now < 2_000L && 100L in pids) {
                    listOf(WindowRef(handle = 1_100L, pid = 100L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(LaunchState.Idle, coordinator.states.value[app.processName])
        assertEquals(1, platform.raisedWindows.size)

        // The window is closed but the process lingers in the background, young.
        advanceTimeBy(4_000L)
        assertTrue(coordinator.request(app))
        runCurrent()

        assertEquals(2, platform.spawnCount)
        coordinator.cancelAll()
    }

    private fun handoffProcess(pid: Long, createdAt: Long) = ProcessSnapshotEntry(
        pid = pid,
        creationTimeMs = createdAt,
        processName = app.processName,
        executablePath = app.exePath
    )

    private fun FakeLaunchPlatform.handoffOf300WithWindow() {
        spawnResult = SpawnResult.Handoff("explorer-handoff")
        snapshotProvider = { _ ->
            if (spawnCount == 0) emptyList() else listOf(handoffProcess(300L, 0L))
        }
        windowSchedule = { _, pids ->
            if (spawnCount > 0 && 300L in pids) {
                listOf(WindowRef(handle = 3_000L, pid = 300L))
            } else {
                emptyList()
            }
        }
    }

    @Test
    fun windowOwnerWithUnknownElevationIsNeverRaisedAndIsNotClosed() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            handoffOf300WithWindow()
            unknownElevationPids += 300L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.UNKNOWN_ELEVATION_GRACE_MS - 1_000L)
        runCurrent()
        // Still within the grace period: waiting, nothing raised.
        assertIs<LaunchState.Launching>(coordinator.states.value[app.processName])
        assertTrue(platform.raisedWindows.isEmpty())

        advanceTimeBy(3_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertTrue(failed.canRetry)
        assertTrue(failed.reason.contains("normal rights"))
        assertTrue(platform.raisedWindows.isEmpty())
        assertTrue(platform.terminatedPids.isEmpty())
        assertTrue(platform.verifiedMethods.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun elevationThatBecomesReadableAfterAMomentIsAcceptedWhenUnelevated() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            handoffOf300WithWindow()
            unknownElevationPids += 300L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(1_500L)
        runCurrent()
        assertTrue(platform.raisedWindows.isEmpty())

        platform.unknownElevationPids.clear()
        advanceTimeBy(1_500L)
        runCurrent()

        assertEquals(listOf(3_000L), platform.raisedWindows.map { it.handle })
        assertEquals(listOf("explorer-handoff"), platform.verifiedMethods)
        coordinator.cancelAll()
    }

    @Test
    fun elevationThatBecomesReadableAfterAMomentIsRejectedWhenElevated() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            handoffOf300WithWindow()
            unknownElevationPids += 300L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(1_500L)
        runCurrent()

        platform.unknownElevationPids.clear()
        platform.elevatedPids += 300L
        advanceTimeBy(1_500L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NeedsElevation, failed.code)
        assertEquals(listOf(300L), platform.terminatedPids)
        assertTrue(platform.raisedWindows.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun recycledPidIsNeverJudgedOrTerminatedAsTheHandoffProcess() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            handoffOf300WithWindow()
            // PID 300 now belongs to a different, elevated process.
            elevatedPids += 300L
            pidOwners[300L] = 99_999L
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(LauncherLaunchCoordinator.UNKNOWN_ELEVATION_GRACE_MS + 2_000L)
        runCurrent()

        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertTrue(platform.terminatedPids.isEmpty())
        assertTrue(platform.raisedWindows.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun pidThatChangesHandsAfterTheElevationReadIsNotTerminated() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            handoffOf300WithWindow()
            elevatedPids += 300L
            afterElevationRead = { pid -> pidOwners[pid] = 777L }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NeedsElevation, failed.code)
        assertTrue(platform.terminatedPids.isEmpty())
        assertTrue(platform.raisedWindows.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun shellStartedAppIsRememberedOnlyAfterItsProcessWasProvenUnelevated() = runTest {
        val platform = FakeLaunchPlatform(this).apply { handoffOf300WithWindow() }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        assertTrue(platform.verifiedMethods.isEmpty())
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(listOf("explorer-handoff"), platform.verifiedMethods)
        coordinator.cancelAll()
    }

    @Test
    fun handoffWhoseWindowComesFromAnOlderInstanceProvesNothingAboutTheHandoff() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            snapshotProvider = { _ -> listOf(handoffProcess(301L, -100_000L)) }
            windowSchedule = { _, pids ->
                if (spawnCount > 0 && 301L in pids) {
                    listOf(WindowRef(handle = 3_010L, pid = 301L))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(listOf(3_010L), platform.raisedWindows.map { it.handle })
        assertTrue(platform.verifiedMethods.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun tokenLaunchWhoseWindowCouldNotBeRaisedIsNotRemembered() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Started(100L, method = "user-shell-token-full")
            raiseSuccess = false
            windowSchedule = { _, pids ->
                if (100L in pids) listOf(WindowRef(handle = 1_100L, pid = 100L)) else emptyList()
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(3_000L)
        runCurrent()

        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertTrue(platform.verifiedMethods.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun tokenLaunchIsRememberedOnceTheWindowWasRaised() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Started(100L, method = "user-shell-token-full")
            windowSchedule = { _, pids ->
                if (100L in pids) listOf(WindowRef(handle = 1_100L, pid = 100L)) else emptyList()
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(listOf("user-shell-token-full"), platform.verifiedMethods)
        coordinator.cancelAll()
    }

    @Test
    fun failedSpawnNeverRemembersAMethod() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Failed("CreateProcessWithTokenW failed with Windows error=5")
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()

        assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertTrue(platform.verifiedMethods.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun repeatedShellLaunchesEachGetTheirOwnElevationCheck() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            spawnResult = SpawnResult.Handoff("explorer-handoff")
            snapshotProvider = { now ->
                when (spawnCount) {
                    0 -> emptyList()
                    1 -> listOf(handoffProcess(300L, 0L))
                    // The first app lingers in the background; the second launch is new.
                    else -> listOf(handoffProcess(300L, 0L), handoffProcess(301L, now))
                }
            }
            windowSchedule = { now, pids ->
                when {
                    spawnCount == 1 && now < 2_000L && 300L in pids ->
                        listOf(WindowRef(handle = 3_000L, pid = 300L))
                    spawnCount >= 2 && 301L in pids ->
                        listOf(WindowRef(handle = 3_010L, pid = 301L))
                    else -> emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(3_000L), platform.raisedWindows.map { it.handle })

        // Second launch: its own process is elevated, the lingering first one is not judged.
        platform.elevatedPids += 301L
        advanceTimeBy(4_000L)
        assertTrue(coordinator.request(app))
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(2, platform.spawnCount)
        assertEquals(listOf(301L), platform.terminatedPids)
        val failed = assertIs<LaunchState.Failed>(coordinator.states.value[app.processName])
        assertEquals(LaunchFailureCode.NeedsElevation, failed.code)
        assertEquals(1, platform.raisedWindows.size)
        coordinator.cancelAll()
    }

    @Test
    fun minimizedAppOpenedFromTheBackgroundIsRestoredAfterAClosedLaunchToo() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                pid = 42L,
                startedAtMs = -200_000L,
                processName = app.processName,
                creationTimeMs = -200_000L,
                executablePath = app.exePath
            )
            windowSchedule = { _, pids ->
                if (42L in pids) {
                    listOf(WindowRef(handle = 420L, pid = 42L, isMinimized = true))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope)

        repeat(2) {
            assertTrue(coordinator.request(app))
            runCurrent()
            advanceTimeBy(600L)
            runCurrent()
        }

        assertEquals(0, platform.spawnCount)
        assertEquals(listOf(420L, 420L), platform.raisedWindows.map { it.handle })
        coordinator.cancelAll()
    }

    private val chrome = FocusLauncherApp(
        processName = "chrome.exe",
        displayName = "Chrome",
        exePath = "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"
    )

    /** Chrome as in the 2026-12-07 log: alive in the background, no window, start-up process gone. */
    private fun chromeRunningInTheBackground(testPlatform: FakeLaunchPlatform) {
        testPlatform.instances += RunningInstance(
            pid = 55L,
            startedAtMs = testPlatform.nowMs() - 3_600_000L,
            processName = chrome.processName,
            creationTimeMs = testPlatform.nowMs() - 3_600_000L,
            executablePath = chrome.exePath
        )
        testPlatform.spawnResults.add(SpawnResult.Started(100L))
        testPlatform.spawnResults.add(SpawnResult.Started(200L))
    }

    @Test
    fun chromeWhoseStartProcessExitedWithoutAWindowIsAskedForOneNewWindow() = runTest {
        val platform = FakeLaunchPlatform(this)
        chromeRunningInTheBackground(platform)
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(chrome)
        runCurrent()
        assertEquals(1, platform.spawnCount)
        platform.spawnedPidAlive = false

        advanceTimeBy(LauncherLaunchCoordinator.FORWARDED_LAUNCH_WAIT_MS + 1_000L)
        runCurrent()
        assertEquals(2, platform.spawnCount)
        assertEquals(listOf(listOf("--new-window")), platform.respawnArgs)

        // The window the retry produces is raised like any other.
        platform.spawnedPidAlive = null
        platform.windowAppearsAtMs = platform.nowMs()
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(1_200L, platform.raisedWindows.single().handle)
        assertEquals(2, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun theNewWindowRetryHappensOnlyOncePerAttempt() = runTest {
        val platform = FakeLaunchPlatform(this)
        chromeRunningInTheBackground(platform)
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(chrome)
        runCurrent()
        platform.spawnedPidAlive = false
        advanceTimeBy(30_000L)
        runCurrent()

        assertEquals(2, platform.spawnCount)
        coordinator.cancelAll()
    }

    @Test
    fun chromeStillStartingItsOwnProcessIsNotStartedASecondTime() = runTest {
        val platform = FakeLaunchPlatform(this)
        chromeRunningInTheBackground(platform)
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(chrome)
        runCurrent()
        // The process we started is still alive: a slow cold start, not a hand-off.
        advanceTimeBy(20_000L)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertTrue(platform.respawnArgs.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun appsOtherThanChromiumBrowsersAreNeverStartedASecondTimeAutomatically() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                pid = 55L,
                startedAtMs = nowMs() - 3_600_000L,
                processName = app.processName,
                creationTimeMs = nowMs() - 3_600_000L,
                executablePath = app.exePath
            )
            spawnResults.add(SpawnResult.Started(100L))
            spawnResults.add(SpawnResult.Started(200L))
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(app)
        runCurrent()
        platform.spawnedPidAlive = false
        advanceTimeBy(30_000L)
        runCurrent()

        assertEquals(1, platform.spawnCount)
        assertTrue(platform.respawnArgs.isEmpty())
        coordinator.cancelAll()
    }

    @Test
    fun minimizedChromeWindowIsStillRestoredWithoutStartingAnything() = runTest {
        val platform = FakeLaunchPlatform(this).apply {
            instances += RunningInstance(
                pid = 55L,
                startedAtMs = nowMs() - 3_600_000L,
                processName = chrome.processName,
                creationTimeMs = nowMs() - 3_600_000L,
                executablePath = chrome.exePath
            )
            windows += WindowRef(handle = 550L, pid = 55L, isMinimized = true)
        }
        val coordinator = coordinator(platform, backgroundScope)

        coordinator.request(chrome)
        runCurrent()
        advanceTimeBy(600L)
        runCurrent()

        assertEquals(0, platform.spawnCount)
        assertEquals(listOf(550L), platform.raisedWindows.map { it.handle })
        coordinator.cancelAll()
    }

    @Test
    fun aWindowThatAppearsAndVanishesIsLoggedWithItsState() = runTest {
        val logs = mutableListOf<String>()
        val platform = FakeLaunchPlatform(this).apply {
            windowSchedule = { now, pids ->
                if (now in 100L..250L && 100L in pids) {
                    listOf(WindowRef(handle = 900L, pid = 100L, isMinimized = true, hasTitle = false))
                } else {
                    emptyList()
                }
            }
        }
        val coordinator = coordinator(platform, backgroundScope, logs)

        coordinator.request(app)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        coordinator.cancel(app)
        runCurrent()

        assertTrue(
            logs.any { "event=window-lost pid=100 handle=900" in it && "state=min,notitle" in it },
            logs.joinToString("\n")
        )
        val summary = logs.single { " summary=true " in " $it " }
        assertTrue("spawnExitMs=" in summary)
        assertTrue("respawned=false" in summary)
        assertTrue("windowsSeen=[100:900{min,notitle}]" in summary, summary)
    }

    @Test
    fun onlyChromiumBrowsersGetTheNewWindowArgument() {
        listOf("chrome.exe", "CHROME.EXE", "msedge.exe", "brave.exe", "vivaldi.exe").forEach {
            assertEquals(listOf("--new-window"), forwardedLaunchArguments(it), it)
        }
        assertEquals(
            listOf("--new-window"),
            forwardedLaunchArguments("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe")
        )
        listOf("firefox.exe", "discord.exe", "vlc.exe", "sample.exe", "").forEach {
            assertEquals(null, forwardedLaunchArguments(it), it)
        }
    }

    @Test
    fun commandLineQuotesTheProgramAndRefusesUnsafeArguments() {
        assertEquals(null, launcherCommandLine("C:\\a\\chrome.exe", emptyList()))
        assertEquals(
            "\"C:\\Program Files\\Google\\chrome.exe\" --new-window",
            launcherCommandLine("C:\\Program Files\\Google\\chrome.exe", listOf("--new-window"))
        )
        listOf("a b", "\"x", "", "x\ty").forEach { bad ->
            assertFailsWith<IllegalArgumentException>(bad) {
                launcherCommandLine("C:\\a\\chrome.exe", listOf(bad))
            }
        }
    }

    private fun coordinator(
        platform: FakeLaunchPlatform,
        scope: kotlinx.coroutines.CoroutineScope,
        logs: MutableList<String>? = null,
        isAllowed: (FocusLauncherApp) -> Boolean = { true },
        ruleBlockReason: (FocusLauncherApp) -> String? = { null }
    ) = LauncherLaunchCoordinator(
        platform = platform,
        scope = scope,
        isAllowed = isAllowed,
        logInfo = { line -> logs?.add(line) },
        ruleBlockReason = ruleBlockReason
    )

    private class FakeLaunchPlatform(private val testScope: TestScope) : LaunchPlatform {
        val instances = mutableListOf<RunningInstance>()
        val windows = mutableListOf<WindowRef>()
        val raisedWindows = mutableListOf<WindowRef>()
        val spawnResults = java.util.ArrayDeque<SpawnResult>()
        val spawnedProcessEntries = linkedMapOf<Long, ProcessSnapshotEntry>()
        var spawnResult: SpawnResult = SpawnResult.Started(100L)
        var spawnCount = 0
        var spawnedPid: Long? = null
        var spawnedProcessAlive = true
        var windowAppearsAtMs: Long? = null
        var snapshotProvider: ((Long) -> List<ProcessSnapshotEntry>)? = null
        var windowSchedule: ((Long, Set<Long>) -> List<WindowRef>)? = null
        var snapshotGate: CompletableDeferred<Unit>? = null
        var snapshotGateIsNonCancellable = false
        var spawnGate: CompletableDeferred<Unit>? = null
        var spawnGateIsNonCancellable = false
        var clockOffsetMs = 0L
        var unsupportedLaunchReason: String? = null
        var raiseGate: CompletableDeferred<Unit>? = null
        var raiseGateIsNonCancellable = false
        var raiseSuccess = true
        var raiseDelayMs = 0L
        var raiseCount = 0
        var foregroundPidOverride: Long? = null
        var foregroundRootOwnerOverride: Long? = null
        var executablePreflightResult: ExecutablePreflightResult? = null
        var executableValidationDelayMs = 0L
        var findInstancesFailure: Exception? = null
        var windowPollsForSpawnedPid = 0

        /** Extra arguments of every spawn that carried any (the one-time new-window retry). */
        val respawnArgs = mutableListOf<List<String>>()

        /** When set, overrides whether the spawned process counts as alive. */
        var spawnedPidAlive: Boolean? = null

        override fun nowMs(): Long = testScope.testScheduler.currentTime + clockOffsetMs

        override fun monotonicNowMs(): Long = testScope.testScheduler.currentTime

        override fun findInstances(app: FocusLauncherApp): List<RunningInstance> {
            findInstancesFailure?.let { throw it }
            return instances.toList()
        }

        override fun processSnapshot(app: FocusLauncherApp): List<ProcessSnapshotEntry> {
            snapshotProvider?.let { return it(nowMs()) }
            val existing = findInstances(app).map { instance ->
                ProcessSnapshotEntry(
                    pid = instance.pid,
                    parentPid = instance.parentPid,
                    creationTimeMs = instance.creationTimeMs,
                    processName = instance.processName,
                    executablePath = instance.executablePath
                )
            }
            val spawned = if (spawnedProcessAlive) spawnedProcessEntries.values else emptyList()
            return existing + spawned
        }

        override suspend fun processSnapshotAsync(app: FocusLauncherApp): List<ProcessSnapshotEntry> =
            run {
                val gate = snapshotGate
                if (gate != null) {
                    if (snapshotGateIsNonCancellable) {
                        withContext(NonCancellable) { gate.await() }
                    } else {
                        gate.await()
                    }
                }
                processSnapshot(app)
            }

        override fun unsupportedReason(app: FocusLauncherApp): String? =
            unsupportedLaunchReason

        override fun validateExecutable(app: FocusLauncherApp): ExecutablePreflightResult {
            executablePreflightResult?.let { return it }
            val real = super<LaunchPlatform>.validateExecutable(app)
            // On a Windows host the real check also asks whether the file exists. These tests use made-up
            // paths such as C:\Apps\sample.exe, which exist on no machine, so on Windows every launch was
            // rejected with NotFound before the spawn and 36 tests saw spawnCount == 0 (CI, 2026-12-06).
            // The file-existence rule is not what these tests cover; the name-based rules (updater,
            // installer) still apply. A missing path is still NotFound.
            return if (real == ExecutablePreflightResult.NotFound && !app.exePath.isNullOrBlank()) {
                ExecutablePreflightResult.Supported
            } else {
                real
            }
        }

        override suspend fun validateExecutableAsync(
            app: FocusLauncherApp
        ): ExecutablePreflightResult {
            if (executableValidationDelayMs > 0L) {
                kotlinx.coroutines.delay(executableValidationDelayMs)
            }
            return executablePreflightResult ?: validateExecutable(app)
        }

        override fun findWindows(pids: Set<Long>): List<WindowRef> {
            windowSchedule?.let { return it(nowMs(), pids).filter { window -> window.pid in pids } }
            val pid = spawnedPid
            if (pid != null && pid in pids) {
                windowPollsForSpawnedPid++
                if (windowAppearsAtMs != null && nowMs() >= windowAppearsAtMs!!) {
                    return listOf(WindowRef(handle = pid + 1_000L, pid = pid))
                }
            }
            return windows.filter { it.pid in pids }
        }

        override suspend fun findWindowsAsync(
            pids: Set<Long>,
            attemptId: String
        ): List<WindowRef> = findWindows(pids)

        override fun spawn(app: FocusLauncherApp): SpawnResult {
            spawnCount++
            val result = spawnResults.pollFirst() ?: spawnResult
            if (result is SpawnResult.Started) {
                spawnedPid = result.pid
                spawnedProcessEntries[result.pid] = ProcessSnapshotEntry(
                    pid = result.pid,
                    creationTimeMs = nowMs(),
                    processName = app.processName,
                    executablePath = app.exePath
                )
            }
            return result
        }

        override suspend fun spawnAsync(app: FocusLauncherApp, attemptId: String): SpawnResult {
            val gate = spawnGate
            if (gate != null) {
                if (spawnGateIsNonCancellable) {
                    return withContext(NonCancellable) {
                        gate.await()
                        spawn(app)
                    }
                }
                gate.await()
            }
            return spawn(app)
        }

        override fun spawn(
            app: FocusLauncherApp,
            attemptId: String,
            extraArgs: List<String>
        ): SpawnResult {
            respawnArgs += extraArgs
            return spawn(app)
        }

        override suspend fun spawnAsync(
            app: FocusLauncherApp,
            attemptId: String,
            extraArgs: List<String>
        ): SpawnResult = spawn(app, attemptId, extraArgs)

        override suspend fun raise(window: WindowRef): RaiseResult {
            raiseCount++
            val gate = raiseGate
            if (gate != null) {
                if (raiseGateIsNonCancellable) {
                    withContext(NonCancellable) { gate.await() }
                } else {
                    gate.await()
                }
            }
            if (raiseDelayMs > 0L) kotlinx.coroutines.delay(raiseDelayMs)
            raisedWindows += window
            return RaiseResult(
                success = raiseSuccess,
                tier = "fake",
                foregroundPid = foregroundPidOverride ?: if (raiseSuccess) window.pid else 999L,
                foregroundRootOwnerHandle = foregroundRootOwnerOverride
            )
        }

        override fun focusFlowElevated(): Boolean? = true

        override fun lastForegroundLockCall(): String? = "lock=true"

        override fun processIsAlive(pid: Long): Boolean? = spawnedPidAlive ?: (pid == spawnedPid)

        val elevatedPids = mutableSetOf<Long>()
        val unknownElevationPids = mutableSetOf<Long>()
        val terminatedPids = mutableListOf<Long>()
        val verifiedMethods = mutableListOf<String>()

        /** pid -> creation time of whatever process owns that PID now (simulates PID reuse). */
        val pidOwners = mutableMapOf<Long, Long>()

        /** Runs right after an elevation read, to simulate the PID changing hands. */
        var afterElevationRead: (Long) -> Unit = {}

        override fun processElevation(pid: Long, creationTimeMs: Long): ProcessElevation {
            pidOwners[pid]?.let { if (it != creationTimeMs) return ProcessElevation.Unknown }
            val state = when (pid) {
                in elevatedPids -> ProcessElevation.Elevated
                in unknownElevationPids -> ProcessElevation.Unknown
                else -> ProcessElevation.NotElevated
            }
            afterElevationRead(pid)
            return state
        }

        override fun terminateProcess(pid: Long, creationTimeMs: Long): Boolean {
            pidOwners[pid]?.let { if (it != creationTimeMs) return false }
            terminatedPids += pid
            return true
        }

        override fun launchVerified(method: String) {
            verifiedMethods += method
        }
    }
}

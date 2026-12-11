package com.focusflow.services

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * v2.0.8 review: while the old process was still closing services (it keeps the lock until the
 * very last shutdown step) it kept answering SHOW with OK. A launch in that window got "already
 * running", exited, and the old process then quit as well: no FocusFlow was left running.
 */
class SingleInstanceGuardShutdownTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun aLaunchDuringShutdownIsToldTheHolderIsClosingAndDoesNotExit() {
        val lockFile = tempDir.resolve("instance.lock").toFile()
        val focusRequested = CountDownLatch(1)
        val first = assertIs<InstanceAcquireResult.Acquired>(
            SingleInstanceGuard.acquire(lockFile) { focusRequested.countDown() }
        )

        try {
            first.handle.markExiting()

            assertIs<InstanceAcquireResult.HolderUnresponsive>(SingleInstanceGuard.acquire(lockFile))
            assertEquals(InstanceFailureReason.HOLDER_EXITING, SingleInstanceGuard.lastFailure?.reason)
            assertFalse(focusRequested.await(200, TimeUnit.MILLISECONDS), "a closing instance must not be asked to show")
        } finally {
            first.handle.close()
        }
    }

    @Test
    fun noLaunchIsAcknowledgedOnceMarkExitingHasReturned() {
        val lockFile = tempDir.resolve("instance.lock").toFile()
        val first = assertIs<InstanceAcquireResult.Acquired>(SingleInstanceGuard.acquire(lockFile))

        try {
            first.handle.markExiting()
            repeat(10) {
                assertIs<InstanceAcquireResult.HolderUnresponsive>(SingleInstanceGuard.acquire(lockFile))
            }
        } finally {
            first.handle.close()
        }
    }

    @Test
    fun theNewLaunchTakesOverOnceTheClosingHolderReleasesTheLock() {
        val lockFile = tempDir.resolve("instance.lock").toFile()
        val first = assertIs<InstanceAcquireResult.Acquired>(SingleInstanceGuard.acquire(lockFile))
        first.handle.markExiting()
        first.handle.close()

        val second = assertIs<InstanceAcquireResult.Acquired>(SingleInstanceGuard.acquire(lockFile))
        second.handle.close()
    }

    @Test
    fun everyFailureReasonHasWaitingScreenTextThatMatchesItsCause() {
        InstanceFailureReason.entries.forEach { reason ->
            val text = instanceWaitText(reason)
            assertTrue(text.message.isNotBlank() && text.details.isNotBlank(), "no text for $reason")
        }
        assertTrue("closing" in instanceWaitText(InstanceFailureReason.HOLDER_EXITING).message)
        // No other process is involved in these three; the screen must not blame one.
        listOf(
            InstanceFailureReason.LOCK_DIR_FAILED,
            InstanceFailureReason.LOCK_FILE_OPEN_FAILED,
            InstanceFailureReason.SERVER_BIND_FAILED,
            InstanceFailureReason.PORT_FILE_WRITE_FAILED
        ).forEach { reason ->
            val message = instanceWaitText(reason).message
            assertFalse("Another FocusFlow process" in message, "$reason blames another process: $message")
        }
        assertTrue("another focusflow process" in instanceWaitText(InstanceFailureReason.NO_REPLY).message.lowercase())
        assertNotNull(instanceWaitText(null).message)
    }
}

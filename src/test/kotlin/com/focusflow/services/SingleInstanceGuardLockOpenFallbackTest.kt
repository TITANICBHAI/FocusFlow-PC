package com.focusflow.services

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * v2.0.8 telemetry: "LOCK_FILE_OPEN_FAILED (AccessDeniedException)" 17 times from one Windows 11 PC,
 * about once every two minutes (the period of the watchdog task), each from a new process.
 *
 * A lock file that cannot be opened does not prove that nobody runs FocusFlow: a file that is being
 * deleted, a permission entry or a security tool refuses every open of that name while a FocusFlow
 * that already holds the lock keeps answering on its handoff port. Until now such a launch gave up on
 * the lock, showed "waiting", and the next watchdog start did the same, for more than an hour.
 *
 * The launch now asks the port first. A FocusFlow that answers is the running instance (this launch
 * hands over to it and exits quietly); one that says it is closing is the normal closing wait; and
 * when nobody answers the failure stays a lock-file problem and records what the question found.
 */
class SingleInstanceGuardLockOpenFallbackTest {

    @TempDir
    lateinit var tempDir: Path

    /** A running FocusFlow's handoff thread: answers SHOW with [reply], or reads it and says nothing. */
    private class FakeHolder(private val reply: String?) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val port: Int = server.localPort
        val connections = AtomicInteger(0)
        private val thread = Thread {
            try {
                while (true) {
                    server.accept().use { client ->
                        connections.incrementAndGet()
                        client.soTimeout = 2_000
                        val command = client.getInputStream().bufferedReader().readLine()
                        if (command == "SHOW" && reply != null) {
                            client.getOutputStream().write("$reply\n".toByteArray())
                            client.getOutputStream().flush()
                        }
                    }
                }
            } catch (_: Exception) {
                // The test closed the server.
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun close() {
            runCatching { server.close() }
            thread.join(2_000)
        }
    }

    /** A lock "file" that refuses every open, like the one on the affected PC. */
    private fun unopenableLockFile(): File {
        val lockFile = tempDir.resolve("instance.lock")
        Files.createDirectory(lockFile)
        return lockFile.toFile()
    }

    private fun publishPortOf(holder: FakeHolder) {
        Files.writeString(tempDir.resolve("instance.port"), holder.port.toString())
    }

    @Test
    fun aLockFileThatCannotBeOpenedStillFindsTheFocusFlowThatIsRunning() {
        val lockFile = unopenableLockFile()
        FakeHolder(reply = "OK").use { holder ->
            publishPortOf(holder)

            val result = SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1)

            assertIs<InstanceAcquireResult.AlreadyRunning>(
                result,
                "a running FocusFlow answered on its port: this launch must hand over to it and exit quietly"
            )
            assertNull(SingleInstanceGuard.lastFailure)
            assertEquals(1, holder.connections.get())
        }
    }

    @Test
    fun aLockFileThatCannotBeOpenedAndNobodyAnswersNamesWhatTheQuestionFound() {
        val lockFile = unopenableLockFile()

        val result = SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1)

        assertIs<InstanceAcquireResult.HolderUnresponsive>(result)
        val failure = assertNotNull(SingleInstanceGuard.lastFailure)
        assertEquals(InstanceFailureReason.LOCK_FILE_OPEN_FAILED, failure.reason)
        assertNotNull(failure.exceptionClass, "the exception that refused the open was not recorded")
        val detail = assertNotNull(failure.detail)
        assertTrue("file=dir" in detail, "the facts about the file must stay in the detail: $detail")
        assertTrue("handshake=PORT_FILE_MISSING" in detail, detail)
        assertFalse(tempDir.toString() in detail, "the detail must not contain a path: $detail")
    }

    @Test
    fun aLockFileThatCannotBeOpenedWhileTheHolderIsClosingIsTheNormalClosingWait() {
        val lockFile = unopenableLockFile()
        FakeHolder(reply = "EXITING").use { holder ->
            publishPortOf(holder)

            val result = SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1)

            assertIs<InstanceAcquireResult.HolderUnresponsive>(result)
            assertEquals(InstanceFailureReason.HOLDER_EXITING, SingleInstanceGuard.lastFailure?.reason)
        }
    }

    @Test
    fun aLockFileThatCannotBeOpenedWhileAForeignProgramAnswersStaysALockProblem() {
        val lockFile = unopenableLockFile()
        FakeHolder(reply = "HTTP/1.1 400 Bad Request").use { holder ->
            publishPortOf(holder)

            val result = SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1)

            assertIs<InstanceAcquireResult.HolderUnresponsive>(result)
            val failure = assertNotNull(SingleInstanceGuard.lastFailure)
            assertEquals(InstanceFailureReason.LOCK_FILE_OPEN_FAILED, failure.reason)
            assertTrue("handshake=BAD_REPLY" in assertNotNull(failure.detail), failure.detail)
        }
    }

    // A guard around the new behavior: the launch that the old instance started during the
    // switch to administrator mode must never ask that instance to show itself.
    @Test
    fun theElevationHandoffChildDoesNotAskAHolderToShowWhenTheLockFileCannotBeOpened() {
        val lockFile = unopenableLockFile()
        FakeHolder(reply = "OK").use { holder ->
            publishPortOf(holder)

            val result = SingleInstanceGuard.acquire(lockFile, requestShowIfHeld = false, handshakeAttempts = 1)

            assertIs<InstanceAcquireResult.HolderUnresponsive>(result)
            val failure = assertNotNull(SingleInstanceGuard.lastFailure)
            assertEquals(InstanceFailureReason.LOCK_FILE_OPEN_FAILED, failure.reason)
            assertFalse("handshake=" in failure.detail.orEmpty(), failure.detail)
            assertEquals(0, holder.connections.get(), "the handoff child must not connect to the holder")
        }
    }
}

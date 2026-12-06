package com.focusflow.services

import java.net.InetAddress
import java.net.ServerSocket
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.io.TempDir

/**
 * v2.0.7 diagnosis, F4 (`SingleInstanceGuard`, 2 events in v2.0.5 and 2 in v2.0.7).
 *
 * `HolderUnresponsive` was returned for at least six different situations, several of which have no
 * other process at all, and the telemetry text always claimed "a previous process held the lock but
 * did not respond". These tests pin the reason codes that make the next report diagnosable, and a
 * short retry window for the start-up race where the holder has the lock but has not published its
 * port yet.
 */
class SingleInstanceGuardReasonTest {

    @TempDir
    lateinit var tempDir: Path

    private fun reasonOf(result: InstanceAcquireResult): InstanceFailureReason {
        assertIs<InstanceAcquireResult.HolderUnresponsive>(result)
        return assertNotNull(SingleInstanceGuard.lastFailure, "no reason was recorded").reason
    }

    @Test
    fun aHeldLockWithoutAPortFileIsReportedAsPortFileMissing() {
        val lockFile = tempDir.resolve("instance.lock")
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            try {
                val result = SingleInstanceGuard.acquire(
                    lockFile.toFile(),
                    handshakeAttempts = 1
                )
                assertEquals(InstanceFailureReason.PORT_FILE_MISSING, reasonOf(result))
            } finally {
                lock.release()
            }
        }
    }

    @Test
    fun aStalePortFilePointingAtNothingIsReportedAsConnectFailed() {
        val lockFile = tempDir.resolve("instance.lock")
        val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        Files.writeString(tempDir.resolve("instance.port"), deadPort.toString())
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            try {
                val result = SingleInstanceGuard.acquire(lockFile.toFile(), handshakeAttempts = 1)
                assertEquals(InstanceFailureReason.CONNECT_FAILED, reasonOf(result))
            } finally {
                lock.release()
            }
        }
    }

    @Test
    fun theHandoffChildIsToldApartFromAnUnresponsiveHolder() {
        val lockFile = tempDir.resolve("instance.lock").toFile()
        val first = assertIs<InstanceAcquireResult.Acquired>(SingleInstanceGuard.acquire(lockFile))
        try {
            val result = SingleInstanceGuard.acquire(lockFile, requestShowIfHeld = false)
            assertEquals(InstanceFailureReason.HANDOFF_WAIT, reasonOf(result))
        } finally {
            first.handle.close()
        }
    }

    @Test
    fun aLockFolderThatCannotBeCreatedHasNoHolderAtAll() {
        val notAFolder = tempDir.resolve("file-in-the-way")
        Files.writeString(notAFolder, "x")
        val result = SingleInstanceGuard.acquire(notAFolder.resolve("child").resolve("instance.lock").toFile())

        assertEquals(InstanceFailureReason.LOCK_DIR_FAILED, reasonOf(result))
    }

    @Test
    fun aLockFileThatCannotBeOpenedHasNoHolderEither() {
        // A directory where the lock file should be: no other FocusFlow process is involved.
        val lockFile = tempDir.resolve("instance.lock")
        Files.createDirectory(lockFile)

        val result = SingleInstanceGuard.acquire(lockFile.toFile())

        assertEquals(InstanceFailureReason.LOCK_FILE_OPEN_FAILED, reasonOf(result))
        assertNotNull(SingleInstanceGuard.lastFailure?.exceptionClass)
    }

    @Test
    fun aSuccessfulAcquireClearsTheRecordedFailure() {
        val blocked = tempDir.resolve("blocked.lock")
        Files.createDirectory(blocked)
        SingleInstanceGuard.acquire(blocked.toFile())
        assertNotNull(SingleInstanceGuard.lastFailure)

        val handle = assertIs<InstanceAcquireResult.Acquired>(
            SingleInstanceGuard.acquire(tempDir.resolve("good.lock").toFile())
        ).handle
        try {
            assertNull(SingleInstanceGuard.lastFailure)
        } finally {
            handle.close()
        }
    }

    @Test
    fun aHolderThatPublishesItsPortJustAfterTakingTheLockIsStillFound() {
        val lockFile = tempDir.resolve("instance.lock")
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            val holder = Thread {
                // Start-up race: the lock is taken first, the port is published a moment later.
                Thread.sleep(300)
                Files.writeString(tempDir.resolve("instance.port"), server.localPort.toString())
                server.accept().use { client ->
                    client.getInputStream().bufferedReader().readLine()
                    client.getOutputStream().write("OK\n".toByteArray())
                    client.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }
            try {
                val result = SingleInstanceGuard.acquire(lockFile.toFile())
                assertIs<InstanceAcquireResult.AlreadyRunning>(
                    result,
                    "the second launch gave up before the first one finished starting"
                )
            } finally {
                holder.join(3_000)
                server.close()
                lock.release()
            }
        }
    }
}

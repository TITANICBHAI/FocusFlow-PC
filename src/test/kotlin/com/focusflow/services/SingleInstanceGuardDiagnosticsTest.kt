package com.focusflow.services

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * v2.0.8 telemetry: "Reason: NO_REPLY" and "LOCK_FILE_OPEN_FAILED (AccessDeniedException)" were
 * all the report said. NO_REPLY covered a silent holder and a reset connection alike, and a lock
 * file that could not be opened said nothing about the file or its folder.
 *
 * Each test plays the part of the other side (a fake holder) or of the broken file, and checks
 * that the recorded failure now tells the cases apart. No test accepts a path in the detail.
 */
class SingleInstanceGuardDiagnosticsTest {

    @TempDir
    lateinit var tempDir: Path

    /** Holds the lock the way a running FocusFlow would, with [holder] standing in for its handoff thread. */
    private fun withFakeHolder(holder: (ServerSocket) -> Unit, check: (java.io.File) -> Unit) {
        val lockPath = tempDir.resolve("instance.lock")
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        Files.writeString(tempDir.resolve("instance.port"), server.localPort.toString())
        val thread = Thread { runCatching { holder(server) } }.apply { isDaemon = true; start() }
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            try {
                check(lockPath.toFile())
            } finally {
                lock.release()
                server.close()
                thread.join(2_000)
            }
        }
    }

    private fun failureOf(result: InstanceAcquireResult): InstanceFailure {
        assertIs<InstanceAcquireResult.HolderUnresponsive>(result)
        return assertNotNull(SingleInstanceGuard.lastFailure, "no failure was recorded")
    }

    @Test
    fun aHolderThatAcceptsButNeverAnswersIsNoReplyWithATimeout() {
        val kept = CopyOnWriteArrayList<Socket>()
        withFakeHolder(
            holder = { server -> while (true) kept += server.accept() },
            check = { lockFile ->
                try {
                    val failure = failureOf(SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1))

                    assertEquals(InstanceFailureReason.NO_REPLY, failure.reason)
                    assertEquals("SocketTimeoutException", failure.exceptionClass)
                } finally {
                    kept.forEach { runCatching { it.close() } }
                }
            }
        )
    }

    @Test
    fun aHolderThatResetsTheConnectionIsNoReplyButNotATimeout() {
        withFakeHolder(
            holder = { server ->
                server.accept().use { client ->
                    // Closing with a zero linger time sends a reset instead of an orderly close.
                    client.setSoLinger(true, 0)
                }
            },
            check = { lockFile ->
                val failure = failureOf(SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1))

                assertEquals(InstanceFailureReason.NO_REPLY, failure.reason)
                assertNotNull(failure.exceptionClass, "the exception that ended the handshake was not recorded")
                assertNotEquals("SocketTimeoutException", failure.exceptionClass)
            }
        )
    }

    @Test
    fun aHolderThatClosesWithoutAReplyIsBadReplyAndSaysThereWasNone() {
        withFakeHolder(
            holder = { server ->
                server.accept().use { client -> client.getInputStream().bufferedReader().readLine() }
            },
            check = { lockFile ->
                val failure = failureOf(SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1))

                assertEquals(InstanceFailureReason.BAD_REPLY, failure.reason)
                assertEquals("reply=none", failure.detail)
            }
        )
    }

    @Test
    fun aHolderThatAnswersWithSomethingElseIsBadReplyWithoutKeepingTheText() {
        withFakeHolder(
            holder = { server ->
                server.accept().use { client ->
                    client.getInputStream().bufferedReader().readLine()
                    client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n".toByteArray())
                    client.getOutputStream().flush()
                }
            },
            check = { lockFile ->
                val failure = failureOf(SingleInstanceGuard.acquire(lockFile, handshakeAttempts = 1))

                assertEquals(InstanceFailureReason.BAD_REPLY, failure.reason)
                assertEquals("reply=unexpected", failure.detail)
            }
        )
    }

    @Test
    fun aLockFileThatCannotBeOpenedRecordsFactsAboutTheFileAndItsFolder() {
        val lockFile = tempDir.resolve("instance.lock")
        Files.createDirectory(lockFile)

        val failure = failureOf(SingleInstanceGuard.acquire(lockFile.toFile()))

        assertEquals(InstanceFailureReason.LOCK_FILE_OPEN_FAILED, failure.reason)
        val detail = assertNotNull(failure.detail)
        assertTrue("file=dir" in detail, detail)
        assertTrue("folder=dir" in detail, detail)
        assertFalse(tempDir.toString() in detail, "the detail must not contain a path: $detail")
    }

    @Test
    fun aLockFolderThatCannotBeCreatedRecordsThatTheFolderIsMissing() {
        val notAFolder = tempDir.resolve("file-in-the-way")
        Files.writeString(notAFolder, "x")

        val failure = failureOf(
            SingleInstanceGuard.acquire(notAFolder.resolve("child").resolve("instance.lock").toFile())
        )

        assertEquals(InstanceFailureReason.LOCK_DIR_FAILED, failure.reason)
        val detail = assertNotNull(failure.detail)
        assertTrue("folder=missing" in detail, detail)
    }

    @Test
    fun aSuccessfulAcquireLeavesNoFailureAndNoDetail() {
        val handle = assertIs<InstanceAcquireResult.Acquired>(
            SingleInstanceGuard.acquire(tempDir.resolve("good.lock").toFile())
        ).handle
        try {
            assertNull(SingleInstanceGuard.lastFailure)
        } finally {
            handle.close()
        }
    }
}

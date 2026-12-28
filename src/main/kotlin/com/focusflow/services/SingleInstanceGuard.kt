package com.focusflow.services

import com.focusflow.AppPaths
import com.sun.nio.file.ExtendedOpenOption
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

sealed interface InstanceAcquireResult {
    data class Acquired(val handle: SingleInstanceGuard.Handle) : InstanceAcquireResult
    data object AlreadyRunning : InstanceAcquireResult
    data object HolderUnresponsive : InstanceAcquireResult
}

/**
 * Why [InstanceAcquireResult.HolderUnresponsive] was returned.
 *
 * In v2.0.7 and earlier that result covered at least six different situations, three of which have no other
 * process at all (the lock folder or file could not be created or opened, or this process won the
 * lock and then failed to open its own handoff port). The telemetry always said "a previous process
 * held the lock but did not respond", so the four field reports could not be told apart.
 */
enum class InstanceFailureReason {
    /** The lock folder could not be created. No other process is involved. */
    LOCK_DIR_FAILED,
    /** The lock file could not be opened (permissions, antivirus, sharing violation). No other process is involved. */
    LOCK_FILE_OPEN_FAILED,
    /** This process won the lock but could not open its loopback handoff port. */
    SERVER_BIND_FAILED,
    /** This process won the lock but could not write the port file. */
    PORT_FILE_WRITE_FAILED,
    /** The lock is held and this launch is the elevation handoff child, which waits instead of asking to show. */
    HANDOFF_WAIT,
    /** The lock is held but there is no port file: the holder is still starting, or died without cleaning up. */
    PORT_FILE_MISSING,
    /** The lock is held and the port file does not contain a port number. */
    PORT_FILE_INVALID,
    /** The lock is held and nothing accepted the connection: stale port file, or a holder whose handoff thread died. */
    CONNECT_FAILED,
    /** The connection was accepted but no reply arrived in time: a frozen or starved holder. */
    NO_REPLY,
    /** The holder replied with something other than the expected acknowledgement. */
    BAD_REPLY,
    /** The holder is quitting: it still owns the lock but said so, and will release it shortly. Not an error. */
    HOLDER_EXITING
}

/**
 * The last reason recorded by [SingleInstanceGuard.acquire]. [exceptionClass] is a class name only:
 * messages can contain paths. [detail] holds flags and counts only ("file=file sz=0 ro=0 w=1 ...",
 * "reply=none"), so a report can tell a read-only lock file from a blocked folder, or a silent
 * holder from a reset connection, without containing a path or a name.
 */
data class InstanceFailure(
    val reason: InstanceFailureReason,
    val exceptionClass: String? = null,
    val detail: String? = null
) {
    val summary: String get() = if (exceptionClass == null) reason.name else "${reason.name} ($exceptionClass)"
}

/**
 * Holds a per-user file lock for the process lifetime and offers a local-only
 * SHOW handoff to launches that find an existing holder.
 */
object SingleInstanceGuard {
    class Handle internal constructor(
        private val channel: FileChannel,
        private val lock: FileLock,
        private val server: ServerSocket,
        private val portFile: File,
        private val portFileContents: String,
        private val onShow: () -> Unit
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        @Volatile
        private var exiting = false

        /**
         * Called when a Quit has been authorized and shutdown begins. The lock stays held until the
         * last shutdown step, so a launch in that window must be told to wait instead of being
         * acknowledged: acknowledging it made the new launch exit while this process quit too.
         */
        fun markExiting() {
            exiting = true
        }

        internal fun serve() {
            Thread({
                while (!closed.get()) {
                    try {
                        server.accept().use { client ->
                            client.soTimeout = HANDOFF_TIMEOUT_MS
                            val command = BufferedReader(InputStreamReader(client.getInputStream())).readLine()
                            if (command == SHOW_COMMAND) {
                                val reply = if (exiting) EXITING_REPLY else SHOW_ACK
                                if (!exiting) runCatching(onShow)
                                BufferedWriter(OutputStreamWriter(client.getOutputStream())).use { writer ->
                                    writer.write(reply)
                                    writer.newLine()
                                    writer.flush()
                                }
                            }
                        }
                    } catch (_: Exception) {
                        if (!closed.get()) Thread.sleep(SERVER_RETRY_MS)
                    } catch (error: Error) {
                        // A LinkageError or similar must not silently end the handoff thread while
                        // the process keeps the lock: every later launch would report an
                        // unresponsive holder. A VirtualMachineError is not recoverable here.
                        if (error is VirtualMachineError) throw error
                        if (!closed.get()) Thread.sleep(SERVER_RETRY_MS)
                    }
                }
            }, "FocusFlow-Instance-Handoff").apply {
                isDaemon = true
                start()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { server.close() }
            runCatching { lock.release() }
            runCatching { channel.close() }
            runCatching {
                if (portFile.exists() && portFile.readText() == portFileContents) {
                    Files.deleteIfExists(portFile.toPath())
                }
            }
        }
    }

    /** Why the most recent [acquire] returned HolderUnresponsive; null after a successful acquire or AlreadyRunning. */
    @Volatile
    var lastFailure: InstanceFailure? = null
        private set

    private fun unresponsive(
        reason: InstanceFailureReason,
        cause: Throwable? = null,
        detail: String? = null
    ): InstanceAcquireResult {
        lastFailure = InstanceFailure(reason, cause?.javaClass?.simpleName, detail)
        return InstanceAcquireResult.HolderUnresponsive
    }

    /**
     * @param handshakeAttempts how many times to try the SHOW handshake when the lock is held. The
     * holder takes the lock first and publishes its port a moment later, so a launch in that window
     * used to be reported as an unresponsive holder. Retrying briefly closes the window.
     */
    fun acquire(
        lockFile: File = defaultLockFile(),
        requestShowIfHeld: Boolean = true,
        handshakeAttempts: Int = DEFAULT_HANDSHAKE_ATTEMPTS,
        onShow: () -> Unit = {}
    ): InstanceAcquireResult {
        lastFailure = null
        val parent = lockFile.absoluteFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return unresponsive(
                InstanceFailureReason.LOCK_DIR_FAILED,
                detail = FileAccessDiagnostics.describe(lockFile)
            )
        }

        var channel: FileChannel? = null
        var lock: FileLock? = null
        var server: ServerSocket? = null
        var stage = InstanceFailureReason.LOCK_FILE_OPEN_FAILED
        // A read-only mark on the lock file refuses every later start, and nothing else removes it.
        if (lockFile.isFile && !lockFile.canWrite()) lockFile.setWritable(true)
        try {
            channel = FileChannel.open(lockFile.toPath(), *lockOpenOptions())
            lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }

            if (lock == null) {
                channel.close()
                if (!requestShowIfHeld) return unresponsive(InstanceFailureReason.HANDOFF_WAIT)
                val failure = requestShowWithRetry(portFileFor(lockFile), handshakeAttempts.coerceAtLeast(1))
                return if (failure == null) {
                    InstanceAcquireResult.AlreadyRunning
                } else {
                    unresponsive(failure.reason, failure.cause, failure.detail)
                }
            }

            stage = InstanceFailureReason.SERVER_BIND_FAILED
            server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
            val portFile = portFileFor(lockFile)
            val portFileContents = server.localPort.toString()
            stage = InstanceFailureReason.PORT_FILE_WRITE_FAILED
            writePortFile(portFile, portFileContents)

            val handle = Handle(channel, lock, server, portFile, portFileContents, onShow)
            handle.serve()
            return InstanceAcquireResult.Acquired(handle)
        } catch (failure: Exception) {
            runCatching { server?.close() }
            runCatching { lock?.release() }
            runCatching { channel?.close() }
            if (stage == InstanceFailureReason.LOCK_FILE_OPEN_FAILED) {
                return lockFileUnusable(lockFile, failure, requestShowIfHeld, handshakeAttempts)
            }
            val detail = if (stage == InstanceFailureReason.PORT_FILE_WRITE_FAILED) {
                FileAccessDiagnostics.describe(portFileFor(lockFile))
            } else {
                null
            }
            return unresponsive(stage, failure, detail)
        }
    }

    /**
     * The lock file could not be opened. That does not prove that nobody runs FocusFlow: a file that is
     * being deleted, a permission entry or a security tool can refuse every open of that name while a
     * FocusFlow that already holds the lock still answers on its handoff port. v2.0.8 gave up on the
     * lock, showed "waiting", and the next watchdog start did the same, for over an hour on one PC.
     *
     * So ask the port first, the same question a launch asks when it finds the lock held: a FocusFlow
     * that answers is the running instance (this launch hands over to it), one that says it is closing
     * is the normal closing wait, and otherwise the failure stays a lock-file problem and records what
     * the question found. The elevation handoff child never asks: it waits for its parent instead.
     */
    private fun lockFileUnusable(
        lockFile: File,
        failure: Exception,
        requestShowIfHeld: Boolean,
        handshakeAttempts: Int
    ): InstanceAcquireResult {
        val facts = FileAccessDiagnostics.describe(lockFile)
        if (!requestShowIfHeld) return unresponsive(InstanceFailureReason.LOCK_FILE_OPEN_FAILED, failure, facts)

        val attempts = handshakeAttempts.coerceIn(1, LOCK_OPEN_HANDSHAKE_ATTEMPTS)
        val handshake = requestShowWithRetry(portFileFor(lockFile), attempts)
        return when {
            handshake == null -> InstanceAcquireResult.AlreadyRunning
            handshake.reason == InstanceFailureReason.HOLDER_EXITING ->
                unresponsive(InstanceFailureReason.HOLDER_EXITING)
            else -> unresponsive(
                InstanceFailureReason.LOCK_FILE_OPEN_FAILED,
                failure,
                "$facts; handshake=${handshake.reason.name}"
            )
        }
    }

    /**
     * On Windows the lock file is opened without delete sharing. Otherwise anything could delete it
     * while FocusFlow runs, and the next launch would lock a new file and run as a second copy.
     */
    private fun lockOpenOptions(): Array<OpenOption> {
        val options: Array<OpenOption> = arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val windows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        return if (windows) options + ExtendedOpenOption.NOSHARE_DELETE else options
    }

    /** Why one SHOW handshake failed. [cause] is used for its class name only. */
    private class ShowFailure(
        val reason: InstanceFailureReason,
        val cause: Throwable? = null,
        val detail: String? = null
    )

    /** Null when the holder acknowledged SHOW; otherwise the last failed attempt. */
    private fun requestShowWithRetry(portFile: File, attempts: Int): ShowFailure? {
        var last: ShowFailure? = null
        repeat(attempts) { attempt ->
            val failure = requestShow(portFile) ?: return null
            last = failure
            // A reply that arrived but was wrong, or a frozen holder, will not improve in 250 ms.
            if (failure.reason == InstanceFailureReason.BAD_REPLY ||
                failure.reason == InstanceFailureReason.HOLDER_EXITING
            ) {
                return failure
            }
            if (attempt < attempts - 1) Thread.sleep(HANDSHAKE_RETRY_DELAY_MS)
        }
        return last
    }

    private fun requestShow(portFile: File): ShowFailure? {
        val text = try {
            portFile.readText().trim()
        } catch (failure: Exception) {
            return ShowFailure(InstanceFailureReason.PORT_FILE_MISSING, failure)
        }
        val port = text.toIntOrNull() ?: return ShowFailure(InstanceFailureReason.PORT_FILE_INVALID)
        return try {
            Socket().use { socket ->
                try {
                    socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), HANDOFF_TIMEOUT_MS)
                } catch (failure: Exception) {
                    return ShowFailure(InstanceFailureReason.CONNECT_FAILED, failure)
                }
                socket.soTimeout = HANDOFF_TIMEOUT_MS
                BufferedWriter(OutputStreamWriter(socket.getOutputStream())).use { writer ->
                    writer.write(SHOW_COMMAND)
                    writer.newLine()
                    writer.flush()
                    // Only whether a reply came, never its text: a foreign program on the port could
                    // answer with anything.
                    when (BufferedReader(InputStreamReader(socket.getInputStream())).readLine()) {
                        SHOW_ACK -> null
                        EXITING_REPLY -> ShowFailure(InstanceFailureReason.HOLDER_EXITING)
                        null -> ShowFailure(InstanceFailureReason.BAD_REPLY, detail = "reply=none")
                        else -> ShowFailure(InstanceFailureReason.BAD_REPLY, detail = "reply=unexpected")
                    }
                }
            }
        } catch (failure: Exception) {
            // A timeout (nothing came back in time) and a reset or broken connection are both "no
            // reply", but the exception class tells them apart in the report.
            ShowFailure(InstanceFailureReason.NO_REPLY, failure)
        }
    }

    private fun writePortFile(file: File, contents: String) {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        Files.writeString(
            temporary.toPath(),
            contents,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE
        )
        try {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Exception) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun defaultLockFile(): File =
        File(AppPaths.dataDir, "instance.lock")

    /** The handoff port file next to the default lock file, for the startup report. */
    internal fun defaultPortFile(): File = portFileFor(defaultLockFile())

    private fun portFileFor(lockFile: File): File =
        File(lockFile.absoluteFile.parentFile ?: File("."), "instance.port")

    private const val SHOW_COMMAND = "SHOW"
    private const val SHOW_ACK = "OK"
    private const val EXITING_REPLY = "EXITING"
    private const val HANDOFF_TIMEOUT_MS = 1_000
    private const val SERVER_RETRY_MS = 50L
    private const val DEFAULT_HANDSHAKE_ATTEMPTS = 4
    /** When the lock file cannot be opened there is no holder to wait for: ask twice at most. */
    private const val LOCK_OPEN_HANDSHAKE_ATTEMPTS = 2
    private const val HANDSHAKE_RETRY_DELAY_MS = 250L
}

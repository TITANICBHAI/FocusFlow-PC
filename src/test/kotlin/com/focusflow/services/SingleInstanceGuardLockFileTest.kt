package com.focusflow.services

import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

/** Two ways the lock file itself could defeat the single-instance guard, both reproduced on Windows. */
class SingleInstanceGuardLockFileTest {

    @TempDir
    lateinit var tempDir: Path

    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun lockFile(): File = tempDir.resolve("instance.lock").toFile()

    @Test
    fun `the lock file cannot be deleted while it is held, so no second copy can start`() {
        assumeTrue(windows)
        val lock = lockFile()
        val first = assertIs<InstanceAcquireResult.Acquired>(SingleInstanceGuard.acquire(lockFile = lock))
        first.handle.use {
            assertFalse(lock.delete(), "the held lock file was deleted")
            assertIs<InstanceAcquireResult.AlreadyRunning>(SingleInstanceGuard.acquire(lockFile = lock))
        }
        assertTrue(lock.delete(), "the lock file stayed locked after close")
    }

    @Test
    fun `a read-only lock file does not stop FocusFlow from starting`() {
        val lock = lockFile().apply { writeText("") }
        assertTrue(lock.setReadOnly())
        try {
            val result = assertIs<InstanceAcquireResult.Acquired>(SingleInstanceGuard.acquire(lockFile = lock))
            result.handle.close()
        } finally {
            lock.setWritable(true)
        }
    }
}

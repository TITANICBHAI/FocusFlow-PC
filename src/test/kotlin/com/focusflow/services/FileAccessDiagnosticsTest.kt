package com.focusflow.services

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

/**
 * v2.0.8: 17 reports of "LOCK_FILE_OPEN_FAILED (AccessDeniedException)" from one machine, and no way
 * to tell a read-only flag from a permission entry from antivirus blocking the folder.
 *
 * [FileAccessDiagnostics.describe] answers those questions with flags and sizes only. It never
 * returns a path or a user name, and it never leaves anything behind in the folder.
 */
class FileAccessDiagnosticsTest {

    @TempDir
    lateinit var tempDir: Path

    private fun isWindows() = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    @Test
    fun aMissingFileInAWritableFolderIsReportedAsMissingAndCreatable() {
        val text = FileAccessDiagnostics.describe(File(tempDir.toFile(), "instance.lock"))

        assertTrue("file=missing" in text, text)
        assertTrue("folder=dir" in text, text)
        assertTrue("make=1" in text, text)
    }

    @Test
    fun anOrdinaryLockFileIsReportedWithItsSizeAndWritability() {
        val file = Files.createFile(tempDir.resolve("instance.lock")).toFile()

        val text = FileAccessDiagnostics.describe(file)

        assertTrue("file=file" in text, text)
        assertTrue("sz=0" in text, text)
        assertTrue("ro=0" in text, text)
        assertTrue("w=1" in text, text)
        assertTrue(Regex("""own=(me|other)""").containsMatchIn(text), "owner must be answered, not unknown: $text")
    }

    @Test
    fun aReadOnlyFlagIsReportedAndMakesTheFileNotWritable() {
        assumeTrue(isWindows(), "Skipped: the DOS read-only attribute exists only on Windows")
        val file = Files.createFile(tempDir.resolve("instance.lock")).toFile()
        assertTrue(file.setReadOnly())
        try {
            val text = FileAccessDiagnostics.describe(file)

            assertTrue("ro=1" in text, text)
            assertTrue("w=0" in text, text)
        } finally {
            file.setWritable(true)
        }
    }

    @Test
    fun aDirectoryWhereTheFileShouldBeIsReported() {
        val file = Files.createDirectory(tempDir.resolve("instance.lock")).toFile()

        val text = FileAccessDiagnostics.describe(file)

        assertTrue("file=dir" in text, text)
        assertTrue("folder=dir" in text, text)
    }

    @Test
    fun aFolderThatDoesNotExistIsReported() {
        val text = FileAccessDiagnostics.describe(File(tempDir.toFile(), "no-such-folder/instance.lock"))

        assertTrue("file=missing" in text, text)
        assertTrue("folder=missing" in text, text)
    }

    @Test
    fun theFolderIsLeftExactlyAsItWas() {
        val before = tempDir.toFile().list().orEmpty().toSet()

        FileAccessDiagnostics.describe(File(tempDir.toFile(), "instance.lock"))

        assertEquals(before, tempDir.toFile().list().orEmpty().toSet(), "the writability probe left a file behind")
    }

    @Test
    fun theTextHoldsNoPathAndNoUserName() {
        val file = Files.createFile(tempDir.resolve("instance.lock")).toFile()

        val text = FileAccessDiagnostics.describe(file)

        assertFalse(tempDir.toString() in text, text)
        assertFalse("instance.lock" in text, text)
        val userName = System.getProperty("user.name").orEmpty()
        if (userName.length >= 4) assertFalse(userName in text, text)
        assertTrue(text.length <= 100, "${text.length} characters: $text")
    }
}

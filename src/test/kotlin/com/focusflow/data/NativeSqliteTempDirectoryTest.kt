package com.focusflow.data

import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.io.TempDir

class NativeSqliteTempDirectoryTest {

    @TempDir
    lateinit var tempDir: Path

    private val property = "org.sqlite.tmpdir"

    @Test
    fun `the temp directory is ours only while the block runs`() {
        val previous = System.getProperty(property)
        System.clearProperty(property)
        try {
            val own = File(tempDir.toFile(), "tmp")
            val seen = NativeSqlite.withOwnTempDirectory(own) { System.getProperty(property) }
            assertEquals(own.absolutePath, seen)
            assertNull(System.getProperty(property))
        } finally {
            previous?.let { System.setProperty(property, it) }
        }
    }

    @Test
    fun `a temp directory the user chose is left alone`() {
        val previous = System.getProperty(property)
        System.setProperty(property, "chosen-by-user")
        try {
            val seen = NativeSqlite.withOwnTempDirectory(File(tempDir.toFile(), "tmp")) { System.getProperty(property) }
            assertEquals("chosen-by-user", seen)
            assertEquals("chosen-by-user", System.getProperty(property))
        } finally {
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }
}

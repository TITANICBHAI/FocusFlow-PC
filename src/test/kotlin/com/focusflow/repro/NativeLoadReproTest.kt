package com.focusflow.repro

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue

/** What can make the "native" start-up phase take seconds? Each load is a fresh JVM. */
class NativeLoadReproTest {
    private val root: File = Files.createTempDirectory("repro-native").toFile()

    private fun load(localAppData: File, temp: File, extra: List<String> = emptyList()): String {
        val home = File(root, "home").apply { mkdirs() }
        return Repro.runToEnd(
            Repro.start(
                "com.focusflow.repro.NativeProbe",
                jvmArgs = listOf("-Duser.home=${home.path}", "-Djava.io.tmpdir=${temp.path}") + extra,
                env = mapOf("LOCALAPPDATA" to localAppData.path, "TEMP" to temp.path, "TMP" to temp.path)
            )
        ).removePrefix("RESULT ")
    }

    private fun scenario(name: String, runs: Int = 5, run: (Int) -> String) {
        repeat(runs) { Repro.log("$name #${it + 1}: ${run(it)}") }
    }

    private fun fill(directory: File, from: Int, to: Int) {
        for (i in from until to) File(directory, "junk-$i.tmp").createNewFile()
    }

    @Test
    fun nativeLoadTimings() {
        assumeTrue(Repro.enabled)
        val emptyTemp = File(root, "temp-empty").apply { mkdirs() }
        val reused = File(root, "lad-reused").apply { mkdirs() }

        scenario("first-run (library written to disk)") { load(File(root, "lad-new-$it").apply { mkdirs() }, emptyTemp) }
        load(reused, emptyTemp)
        scenario("normal (library reused)") { load(reused, emptyTemp) }

        val crowded = File(root, "temp-crowded").apply { mkdirs() }
        fill(crowded, 0, 300_000)
        scenario("TEMP holds 300000 files, with the fix") { load(reused, crowded) }
        crowded.deleteRecursively()
    }
}

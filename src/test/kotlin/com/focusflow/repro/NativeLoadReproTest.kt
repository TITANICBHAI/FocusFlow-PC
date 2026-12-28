package com.focusflow.repro

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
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
        var filled = 0
        for (count in listOf(20_000, 100_000, 300_000)) {
            val started = System.currentTimeMillis()
            fill(crowded, filled, count)
            filled = count
            Repro.log("(created $count temp files, ${System.currentTimeMillis() - started} ms)")
            scenario("TEMP holds $count files") { load(reused, crowded) }
        }
        val own = File(root, "sqlite-own-temp").apply { mkdirs() }
        scenario("TEMP holds $filled files, org.sqlite.tmpdir set to an empty folder") {
            load(reused, crowded, listOf("-Dorg.sqlite.tmpdir=${own.path}"))
        }

        val cores = Runtime.getRuntime().availableProcessors()
        val running = AtomicBoolean(true)
        val burners = (1..cores * 3).map {
            thread(isDaemon = true) { var x = 1.0; while (running.get()) x = Math.sqrt(x + 1.0) }
        }
        val writer = thread(isDaemon = true) {
            val block = ByteArray(8 * 1024 * 1024)
            val file = File(root, "io-noise.bin")
            while (running.get()) { file.outputStream().use { out -> repeat(32) { out.write(block); out.fd.sync() } } }
        }
        try {
            scenario("busy CPU (${cores * 3} spinning threads on $cores cores) and busy disk") { load(reused, emptyTemp) }
        } finally {
            running.set(false)
            burners.forEach { it.join(5_000) }
            writer.join(30_000)
        }
        crowded.deleteRecursively()
    }
}

package com.focusflow.repro

import com.focusflow.data.NativeSqlite
import com.focusflow.data.NativeSqliteStatus
import com.focusflow.services.InstanceAcquireResult
import com.focusflow.services.SingleInstanceGuard
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.TimeUnit

/** Child process: loads SQLite exactly as start-up does and prints the sub-step timings. */
object NativeProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val started = System.nanoTime()
        val status = NativeSqlite.ensureLoaded()
        val total = (System.nanoTime() - started) / 1_000_000L
        val how = if (status is NativeSqliteStatus.Loaded) status.how else "UNAVAILABLE"
        println("RESULT total=$total ${NativeSqlite.lastLoadTimings?.summary} via=$how")
    }
}

/** Child process: one launch of the single-instance guard. Keeps the lock for args[1] seconds. */
object LockProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val started = System.nanoTime()
        val result = SingleInstanceGuard.acquire(lockFile = File(args[0]))
        val ms = (System.nanoTime() - started) / 1_000_000L
        println("RESULT ${describe(result)} ms=$ms")
        System.out.flush()
        if (result is InstanceAcquireResult.Acquired) Thread.sleep(args[1].toLong() * 1_000L)
    }

    fun describe(result: InstanceAcquireResult): String = when (result) {
        is InstanceAcquireResult.Acquired -> "Acquired"
        InstanceAcquireResult.AlreadyRunning -> "AlreadyRunning"
        InstanceAcquireResult.HolderUnresponsive -> {
            val failure = SingleInstanceGuard.lastFailure
            "Unresponsive ${failure?.summary} [${failure?.detail}]"
        }
    }
}

internal object Repro {
    val enabled: Boolean get() = System.getenv("FOCUSFLOW_REPRO") == "1"
    private val phase: String get() = System.getenv("REPRO_PHASE") ?: "default"

    fun log(line: String) {
        val text = "[$phase] $line"
        println(text)
        System.getenv("REPRO_OUT")?.let { File(it).appendText(text + "\n") }
    }

    fun start(
        mainClass: String,
        jvmArgs: List<String> = emptyList(),
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap()
    ): Process {
        val java = File(System.getProperty("java.home"), "bin/java.exe").path
        val command = listOf(java) + jvmArgs + listOf(
            "-Dfocusflow.telemetry=off",
            "-Dfocusflow.app.version=repro",
            "-cp", System.getProperty("java.class.path"),
            mainClass
        ) + args
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment().putAll(env)
        return builder.start()
    }

    fun powershell(script: String): Process {
        val file = File.createTempFile("repro", ".ps1").apply { writeText(script) }
        return ProcessBuilder(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", file.path
        ).redirectErrorStream(true).start()
    }

    /** First line starting with [prefix]; other output is kept for the error message. */
    fun awaitLine(process: Process, prefix: String): String {
        val reader: BufferedReader = process.inputStream.bufferedReader()
        val other = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: return "NO-RESULT ${other.toString().take(300)}"
            if (line.startsWith(prefix)) return line
            other.append(line).append(" | ")
        }
    }

    fun runToEnd(process: Process, prefix: String = "RESULT"): String {
        val line = awaitLine(process, prefix)
        if (!process.waitFor(120, TimeUnit.SECONDS)) process.destroyForcibly()
        return line
    }

    fun stop(process: Process) {
        process.destroyForcibly()
        process.waitFor(20, TimeUnit.SECONDS)
    }
}

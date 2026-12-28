package com.focusflow.repro

import com.focusflow.services.SingleInstanceGuard
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Which Windows conditions produce the "earlier copy" reports seen in telemetry? */
class InstanceReproTest {
    private val d = '$'

    private fun folder(): File = Files.createTempDirectory("repro-lock").toFile()

    private fun launch(lock: File): String =
        Repro.runToEnd(Repro.start("com.focusflow.repro.LockProbe", args = listOf(lock.path, "0"))).removePrefix("RESULT ")

    private fun holder(lock: File): Process {
        val process = Repro.start("com.focusflow.repro.LockProbe", args = listOf(lock.path, "600"))
        val first = Repro.awaitLine(process, "RESULT")
        check(first.startsWith("RESULT Acquired")) { "holder did not start: $first" }
        return process
    }

    private fun command(vararg parts: String) {
        val process = ProcessBuilder(*parts).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(30, TimeUnit.SECONDS)
        if (process.exitValue() != 0) Repro.log("(command ${parts.first()} exit=${process.exitValue()} ${output.take(200)})")
    }

    private fun case(name: String, body: () -> String) {
        val outcome = runCatching(body).getOrElse { "EXPERIMENT FAILED: ${it.javaClass.simpleName}: ${it.message?.take(300)}" }
        Repro.log("$name => $outcome")
    }

    /** Runs [spoil] on the lock file, first with nobody running, then with a copy already running. */
    private fun both(name: String, spoil: (File) -> Unit, restore: (File) -> Unit = {}) {
        case("$name, nothing else running") {
            val lock = File(folder(), "instance.lock").apply { writeText("") }
            spoil(lock)
            try { launch(lock) } finally { restore(lock) }
        }
        case("$name, a copy already running") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            try {
                spoil(lock)
                launch(lock)
            } finally {
                Repro.stop(running)
                restore(lock)
            }
        }
    }

    @Test
    fun lockFileConditions() {
        assumeTrue(Repro.enabled)
        val user = System.getenv("USERNAME")

        case("control: nothing else running") { launch(File(folder(), "instance.lock")) }
        case("control: a copy already running") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            try { launch(lock) } finally { Repro.stop(running) }
        }
        both("read-only lock file", { it.setReadOnly() }, { it.setWritable(true) })
        both("hidden lock file", { command("attrib.exe", "+H", it.path) })
        both(
            "permission entry denies writing",
            { command("icacls.exe", it.path, "/deny", "$user:(W)") },
            { command("icacls.exe", it.path, "/remove:d", user) }
        )
        case("a folder sits where the lock file should be") {
            val lock = File(folder(), "instance.lock").apply { mkdirs() }
            launch(lock)
        }
        case("lock file deleted while a copy is running") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            try {
                val deleted = lock.delete()
                "deleted=$deleted; second launch: ${launch(lock)}"
            } finally {
                Repro.stop(running)
            }
        }
        case("lock and port files deleted while a copy is running") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            try {
                val deleted = lock.delete()
                File(lock.parentFile, "instance.port").delete()
                "deleted=$deleted; second launch: ${launch(lock)}"
            } finally {
                Repro.stop(running)
            }
        }
        for (withHolder in listOf(false, true)) {
            case("lock file stuck in delete-pending, ${if (withHolder) "a copy already running" else "nothing else running"}") {
                val lock = File(folder(), "instance.lock")
                val running = if (withHolder) holder(lock) else null.also { lock.writeText("") }
                val pending = Repro.powershell(
                    """
                    Add-Type -TypeDefinition @'
                    using System;
                    using System.Runtime.InteropServices;
                    using Microsoft.Win32.SafeHandles;
                    public static class Dp {
                        [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
                        public static extern SafeFileHandle CreateFileW(string n, uint a, uint s, IntPtr sa, uint c, uint f, IntPtr t);
                        [DllImport("kernel32.dll", SetLastError = true)]
                        public static extern bool SetFileInformationByHandle(SafeFileHandle h, int cls, ref int info, int size);
                    }
                    '@
                    ${d}h = [Dp]::CreateFileW('${lock.path}', 0x00010000, 7, [IntPtr]::Zero, 3, 0, [IntPtr]::Zero)
                    ${d}flag = 1
                    ${d}ok = [Dp]::SetFileInformationByHandle(${d}h, 4, [ref]${d}flag, 4)
                    Write-Output "PENDING ${d}ok invalid=${d}(${d}h.IsInvalid)"
                    Start-Sleep -Seconds 60
                    """.trimIndent()
                )
                try {
                    val state = Repro.awaitLine(pending, "PENDING")
                    "$state; second launch: ${launch(lock)}"
                } finally {
                    Repro.stop(pending)
                    running?.let(Repro::stop)
                }
            }
        }
        case("another program holds the lock file with no sharing") {
            val lock = File(folder(), "instance.lock").apply { writeText("") }
            val blocker = Repro.powershell(
                "${d}f = [IO.File]::Open('${lock.path}', 'Open', 'ReadWrite', 'None'); Write-Output 'OPEN'; Start-Sleep -Seconds 60"
            )
            try {
                Repro.awaitLine(blocker, "OPEN")
                launch(lock)
            } finally {
                Repro.stop(blocker)
            }
        }
    }

    @Test
    fun silentHolder() {
        assumeTrue(Repro.enabled)
        fun nt(function: String, pid: Long) = Repro.runToEnd(
            Repro.powershell(
                """
                Add-Type -Namespace W -Name N -MemberDefinition '[DllImport("ntdll.dll")] public static extern int $function(IntPtr h);'
                ${d}code = [W.N]::$function((Get-Process -Id $pid).Handle)
                Write-Output "DONE ${d}code"
                """.trimIndent()
            ),
            "DONE"
        )

        case("running copy is frozen (process suspended)") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            try {
                val suspended = nt("NtSuspendProcess", running.pid())
                val frozen = launch(lock)
                val resumed = nt("NtResumeProcess", running.pid())
                "$suspended; launch while frozen: $frozen; $resumed; launch after: ${launch(lock)}"
            } finally {
                Repro.stop(running)
            }
        }
        case("running copy while every core is saturated (20 launches)") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            val cores = Runtime.getRuntime().availableProcessors()
            val go = AtomicBoolean(true)
            val burners = (1..cores * 8).map {
                thread(isDaemon = true) { var x = 1.0; while (go.get()) x = Math.sqrt(x + 1.0) }
            }
            try {
                (1..20).map { launch(lock).substringBefore(" ms=") }.groupingBy { it }.eachCount().toString()
            } finally {
                go.set(false)
                burners.forEach { it.join(5_000) }
                Repro.stop(running)
            }
        }
        case("two launches at the same instant (30 pairs, fresh folder each)") {
            val outcomes = HashMap<String, Int>()
            repeat(30) {
                val lock = File(folder(), "instance.lock")
                val first = Repro.start("com.focusflow.repro.LockProbe", args = listOf(lock.path, "8"))
                val second = Repro.start("com.focusflow.repro.LockProbe", args = listOf(lock.path, "8"))
                val pair = listOf(first, second)
                    .map { Repro.awaitLine(it, "RESULT").removePrefix("RESULT ").substringBefore(" ms=") }
                    .sorted()
                    .joinToString(" + ")
                pair.let { key -> outcomes[key] = (outcomes[key] ?: 0) + 1 }
                Repro.stop(first)
                Repro.stop(second)
            }
            outcomes.toString()
        }
        case("handshake alone, holder idle (timing)") {
            val lock = File(folder(), "instance.lock")
            val running = holder(lock)
            try {
                (1..5).joinToString { launch(lock) }
            } finally {
                Repro.stop(running)
            }
        }
        Repro.log("(SingleInstanceGuard under test: ${SingleInstanceGuard::class.simpleName}, 1 s reply timeout)")
    }
}

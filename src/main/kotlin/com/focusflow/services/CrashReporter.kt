package com.focusflow.services

import com.focusflow.AppPaths
import com.focusflow.data.Database
import com.focusflow.data.DatabaseUnavailableException
import com.focusflow.enforcement.NuclearMode
import com.focusflow.enforcement.ProcessMonitor
import com.focusflow.enforcement.RegistryLockdown
import java.io.File
import java.lang.management.ManagementFactory
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Source of the note about a database start that was slow but worked. It travels the same consented
 * telemetry path as a critical silent error, but nothing failed, so it carries its own label.
 */
internal const val SLOW_START_REPORT_SOURCE = "Database.slowStart"

/**
 * Source of the note about background services that took long to start (v2.0.9). Nothing failed
 * there either, so it is labelled like a slow database start.
 */
internal const val SLOW_SERVICES_REPORT_SOURCE = "StartupBootstrap.slowServices"

/**
 * How bad an uncaught exception is for the process.
 *
 * FATAL: the process cannot be trusted to carry on (JVM error, native-library or class loading
 * failure, or the main thread dying). The enforcement cleanup runs so Windows is not left locked.
 *
 * NON_FATAL: anything else, for example an exception inside a dialog's coroutine. The process keeps
 * running, so protections must stay exactly as they were. It is logged and reported only.
 */
internal enum class CrashSeverity { FATAL, NON_FATAL }

/**
 * CrashReporter — production-grade crash & diagnostic logging for FocusFlow.
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  THREAD COVERAGE                                                        │
 * │  1. All Java/Kotlin threads    → Thread.setDefaultUncaughtExceptionHandler │
 * │  2. AWT Event Dispatch Thread  → sun.awt.exception.handler property     │
 * │  3. Kotlin coroutines          → fall-through to (1) via SupervisorJob  │
 * └─────────────────────────────────────────────────────────────────────────┘
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  EXCEPTION TYPES HANDLED                                                │
 * │  • NullPointerException, ClassCastException, IllegalStateException, …   │
 * │  • OutOfMemoryError   → pre-allocated 1 MB reserve freed before logging │
 * │  • StackOverflowError → handler avoids recursion; uses shallow path     │
 * │  • Full cause chain + suppressed exceptions + cycle detection           │
 * └─────────────────────────────────────────────────────────────────────────┘
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  REPORT DESTINATIONS (tried in order, first success wins)               │
 * │  1. AppPaths.crashReportDir/FocusFlow-crash-<timestamp>.log             │
 * │  2. %TEMP% / java.io.tmpdir / FocusFlow-crash-<timestamp>.log           │
 * │  3. stderr (last resort — always attempted regardless)                  │
 * └─────────────────────────────────────────────────────────────────────────┘
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  SAFETY GUARANTEES                                                      │
 * │  • Anti-re-entrancy: AtomicBoolean prevents duplicate reports           │
 * │  • Double-fault: entire handler body wrapped in try/catch               │
 * │  • OOM-safe: 1 MB heap reserve freed as the FIRST action                │
 * │  • SO-safe: appendExceptionChain depth-capped at MAX_CAUSE_DEPTH        │
 * │  • Pre-crash cleanup: restores Windows state so PC is never left locked │
 * └─────────────────────────────────────────────────────────────────────────┘
 */
object CrashReporter {

    // ── Public configuration ───────────────────────────────────────────────────
    /** Developer support email — pre-filled when the user clicks "Send Report". */
    const val SUPPORT_EMAIL = "support@tbtechs.dev"

    /** Version supplied by the Gradle project version at application launch. */
    val APP_VERSION: String = System.getProperty("focusflow.app.version")
        ?: error("Missing focusflow.app.version JVM property")

    // ── Constants ─────────────────────────────────────────────────────────────

    // Webhook stored as Base64 so plain-text scrapers crawling GitHub skip it.
    // Decoded lazily in memory at runtime — never sits as a plain URL in source.
    private const val OBFUSCATED_WEBHOOK =
        "aHR0cHM6Ly9kaXNjb3JkLmNvbS9hcGkvd2ViaG9va3MvMTUxMDY4MTk2OTYxNTE3NTgy" +
        "MS9zdDduM1VoRU4wOHNGZ3hhUjVQUUNsZDZkUjQyRFY3X0Y4Tm9tSFVVYW85cENnaElo" +
        "ZUhuVTNvazVqdnZ2UHpuWGlNcQ=="

    private val DISCORD_WEBHOOK_URL: String by lazy {
        try {
            String(java.util.Base64.getDecoder().decode(OBFUSCATED_WEBHOOK), Charsets.UTF_8)
        } catch (_: Throwable) { "" }
    }

    private const val MAX_CAUSE_DEPTH   = 20
    private const val MAX_THREAD_FRAMES = 40
    private const val MAX_THREADS       = 200

    private val TIMESTAMP_FILE = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val TIMESTAMP_STARTUP_FILE = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    private val TIMESTAMP_HUMAN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    // ── State ─────────────────────────────────────────────────────────────────

    /** App version injected at startup — defaults to APP_VERSION, overridable via install(). */
    @Volatile private var appVersion = APP_VERSION

    /**
     * Pre-allocated 1 MB emergency heap reserve.
     * Nulled out at the very start of any crash handler so the logger has
     * memory available even when the crash was an OutOfMemoryError.
     */
    @Volatile private var oomReserve: ByteArray? = ByteArray(1024 * 1024)

    /**
     * Atomic re-entrancy guard for FATAL reports only.
     * Ensures the pre-crash cleanup runs once, even if two threads die at the same time
     * (cascade failure where several coroutines fail from the same root cause).
     *
     * It is deliberately NOT consumed by non-fatal exceptions: in v2.0.7 and earlier the first harmless
     * exception of a process took this latch, which ran the cleanup and then hid every later
     * crash of that process from the log and from telemetry.
     */
    private val crashHandled = AtomicBoolean(false)

    /** Fingerprints of non-fatal exceptions already reported by this process. */
    private val nonFatalFingerprints: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Upper bound on distinct non-fatal reports per process, so a loop cannot flood the log. */
    private const val MAX_NON_FATAL_REPORTS = 25

    /** Replaces the enforcement cleanup in tests, which must not touch real singletons. */
    @Volatile
    internal var cleanupActionForTest: (() -> Unit)? = null

    internal fun resetForTest() {
        crashHandled.set(false)
        nonFatalFingerprints.clear()
        oomReserve = ByteArray(1024 * 1024)
    }

    private val productionTelemetrySink = TelemetrySink { payloadJson ->
        DiscordWebhookClient.post(DISCORD_WEBHOOK_URL, payloadJson)
    }

    @Volatile
    internal var telemetrySinkOverrideForTest: TelemetrySink? = null

    internal fun selectedTelemetrySink(): TelemetrySink =
        telemetrySinkOverrideForTest
            ?: if (System.getProperty("focusflow.telemetry")?.equals("off", ignoreCase = true) == true) {
                NoopTelemetrySink
            } else {
                productionTelemetrySink
            }

    /** Final fail-closed privacy gate shared by production and the no-network test sink. */
    private fun postConsentedTelemetry(sink: TelemetrySink, payload: String) {
        if (!TelemetryConsent.isGranted()) return
        val redacted = TelemetryRedactor.redactForCurrentUser(payload) ?: return
        sink.post(redacted)
    }

    // ── AWT EDT exception handler ─────────────────────────────────────────────

    /**
     * Loaded by AWT via the `sun.awt.exception.handler` system property.
     * AWT instantiates this class by name and calls handle(Throwable) whenever
     * an uncaught exception propagates through the Event Dispatch Thread loop.
     *
     * Must be a non-inner class with a public no-arg constructor and a
     * public `handle(Throwable)` method — this is AWT's internal contract.
     */
    class AwtExceptionHandler {
        @Suppress("unused")
        fun handle(e: Throwable) {
            report(Thread.currentThread(), e, source = "AWT-EDT")
        }
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Install all crash handlers. Call this as the very FIRST statement in main()
     * so every subsequent failure — including Database.init() — is captured.
     *
     * @param version  The app version string written into every crash report.
     */
    fun install(version: String = APP_VERSION) {
        appVersion = version

        // 1. All Java/Kotlin threads (and coroutines via thread fallthrough)
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            report(thread, throwable, source = "Thread")
        }

        // 2. AWT Event Dispatch Thread
        //    "sun.awt.exception.handler" is an undocumented but stable internal
        //    hook present in all Oracle/OpenJDK/GraalVM JVMs since Java 5.
        //    AWT resets this property after each EDT exception, so we must
        //    re-install it from the handler itself to survive repeated EDT crashes.
        System.setProperty(
            "sun.awt.exception.handler",
            "com.focusflow.services.CrashReporter\$AwtExceptionHandler"
        )
    }

    /**
     * Decides whether [throwable] on [thread] is process-fatal.
     *
     * The old behaviour treated every uncaught exception as fatal. A Compose coroutine exception
     * (a PIN dialog, a screen reloading while the app quits) does not end the process, so running
     * the cleanup for it turned protection off while the app kept running.
     *
     * FATAL when anything in the cause chain is a [VirtualMachineError] (out of memory, stack
     * overflow) or a [LinkageError] (native library or class loading), or when the thread is
     * "main". The main-thread rule is the conservative direction: if a UI exception ever arrives
     * there, the old cleanup still runs.
     */
    internal fun classify(thread: Thread, throwable: Throwable): CrashSeverity {
        var cause: Throwable? = throwable
        var depth = 0
        while (cause != null && depth++ < MAX_CAUSE_DEPTH) {
            if (cause is VirtualMachineError || cause is LinkageError) return CrashSeverity.FATAL
            cause = cause.cause
        }
        return if (thread.name == "main") CrashSeverity.FATAL else CrashSeverity.NON_FATAL
    }

    /** True the first time this process sees [throwable]'s fingerprint, within the per-process cap. */
    private fun claimNonFatalSlot(throwable: Throwable): Boolean {
        if (nonFatalFingerprints.size >= MAX_NON_FATAL_REPORTS) return false
        return nonFatalFingerprints.add(crashFingerprint(throwable))
    }

    /**
     * Reports an uncaught throwable.
     *
     * Every report is logged locally and sent to telemetry (when consent is granted). Only a
     * FATAL one runs [safetyCleanup], which switches enforcement off. See [classify].
     */
    fun report(thread: Thread, throwable: Throwable, source: String = "Manual") {
        val severity = classify(thread, throwable)
        if (severity == CrashSeverity.FATAL) {
            // Atomic check — only the first fatal caller wins; all others return immediately.
            if (!crashHandled.compareAndSet(false, true)) return
            // Free OOM reserve FIRST — before any allocation — so we have heap.
            oomReserve = null
        } else if (!claimNonFatalSlot(throwable)) {
            return
        }

        // Send before the handler returns. A daemon worker is not reliable here:
        // once the uncaught-exception handler returns, the JVM may exit before
        // that worker has opened the connection.
        sendToDiscord(throwable, source, severity)

        // Re-install AWT handler (AWT clears it after each use)
        try {
            System.setProperty(
                "sun.awt.exception.handler",
                "com.focusflow.services.CrashReporter\$AwtExceptionHandler"
            )
        } catch (_: Throwable) {}

        try {
            val ts      = LocalDateTime.now()
            val tsFile  = ts.format(TIMESTAMP_FILE)
            val tsHuman = ts.format(TIMESTAMP_HUMAN)

            val reportText = buildReport(thread, throwable, source, tsHuman)
            val logResult  = writeLog(reportText, tsFile, throwable)

            if (logResult !is CrashReportRetention.WriteResult.Duplicate) {
                // Always emit at least the exception type + message to stderr
                System.err.println("[FocusFlow] ${severity.name} [$source] ${throwable.javaClass.name}: ${throwable.message}")
                when (logResult) {
                    is CrashReportRetention.WriteResult.Written ->
                        System.err.println("[FocusFlow] Log: ${logResult.file.absolutePath}")
                    is CrashReportRetention.WriteResult.Failed ->
                        System.err.println("[FocusFlow] Crash report write failed: ${logResult.reason}")
                    CrashReportRetention.WriteResult.Duplicate -> Unit
                }
            }

            // Safety cleanup: restore Windows state. Only when the process is really failing.
            if (severity == CrashSeverity.FATAL) runSafetyCleanup()

        } catch (handlerEx: Throwable) {
            // ── Double-fault: crash handler itself crashed ────────────────────
            // This path is extremely unlikely but must be bulletproof.
            try {
                System.err.println("[FocusFlow] CRASH HANDLER FAULT: ${handlerEx.javaClass.name}: ${handlerEx.message}")
                System.err.println("[FocusFlow] Original: ${throwable.javaClass.name}: ${throwable.message}")
                throwable.printStackTrace(System.err)
                if (severity == CrashSeverity.FATAL) runSafetyCleanup()
            } catch (_: Throwable) {
                // Absolute last resort — cannot do anything more
            }
        }
    }

    // ── Report assembly ────────────────────────────────────────────────────────

    private fun buildReport(
        thread: Thread,
        throwable: Throwable,
        source: String,
        tsHuman: String,
        title: String = "FOCUSFLOW CRASH REPORT"
    ): String {
        val sb  = StringBuilder(8192)
        val SEP = "═".repeat(72)
        val DIV = "─".repeat(72)

        // ── Header ────────────────────────────────────────────────────────────
        sb.ln(SEP)
        sb.ln("  $title")
        sb.ln(SEP)
        sb.ln("Timestamp    : $tsHuman")
        sb.ln("App Version  : $appVersion")
        sb.ln("Crash Source : $source")
        sb.ln()

        // ── System ────────────────────────────────────────────────────────────
        sb.ln("── SYSTEM $DIV".take(72))
        sb.ln("OS Name      : ${prop("os.name")}")
        sb.ln("OS Version   : ${prop("os.version")}")
        sb.ln("OS Arch      : ${prop("os.arch")}")
        sb.ln("JVM Name     : ${prop("java.vm.name")}")
        sb.ln("JVM Version  : ${prop("java.vm.version")}")
        sb.ln("JVM Vendor   : ${prop("java.vendor")}")
        sb.ln("Java Version : ${prop("java.version")}")
        sb.ln("User Home    : ${prop("user.home")}")
        sb.ln("Working Dir  : ${prop("user.dir")}")
        sb.ln("File Enc     : ${prop("file.encoding")}")
        sb.ln("Render API   : ${prop("skiko.renderApi")}")
        sb.ln()

        // ── Memory ────────────────────────────────────────────────────────────
        sb.ln("── MEMORY $DIV".take(72))
        val rt   = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / 1_048_576L
        val total = rt.totalMemory() / 1_048_576L
        val max   = rt.maxMemory()   / 1_048_576L
        sb.ln("Heap Used    : ${used} MB  (of ${total} MB allocated, ${max} MB max)")
        try {
            val mx = ManagementFactory.getMemoryMXBean()
            val nh = mx.nonHeapMemoryUsage
            val nhUsed = nh.used / 1_048_576L
            val nhMax  = if (nh.max < 0) "?" else "${nh.max / 1_048_576L} MB"
            sb.ln("Non-Heap     : ${nhUsed} MB used / $nhMax max")
        } catch (_: Throwable) {}
        try {
            val osMx = ManagementFactory.getOperatingSystemMXBean()
            // Use reflection to avoid importing the internal com.sun.management package
            val getTotalPhys = osMx.javaClass.getMethod("getTotalPhysicalMemorySize")
            val getFreePhys  = osMx.javaClass.getMethod("getFreePhysicalMemorySize")
            val totalPhys = (getTotalPhys.invoke(osMx) as Number).toLong() / 1_048_576L
            val freePhys  = (getFreePhys.invoke(osMx)  as Number).toLong() / 1_048_576L
            sb.ln("Physical RAM : ${freePhys} MB free / ${totalPhys} MB total")
        } catch (_: Throwable) {}
        sb.ln("CPU Cores    : ${rt.availableProcessors()}")
        try {
            val threadMx = ManagementFactory.getThreadMXBean()
            sb.ln("Thread Count : ${threadMx.threadCount} live, ${threadMx.daemonThreadCount} daemon")
            sb.ln("Peak Threads : ${threadMx.peakThreadCount}")
            sb.ln("Total Starts : ${threadMx.totalStartedThreadCount}")
        } catch (_: Throwable) {}
        sb.ln()

        // ── Crash thread ──────────────────────────────────────────────────────
        sb.ln("── CRASH THREAD $DIV".take(72))
        @Suppress("DEPRECATION") val crashThreadId = thread.id
        sb.ln("Thread Name  : ${thread.name}")
        sb.ln("Thread ID    : $crashThreadId")
        sb.ln("Daemon       : ${thread.isDaemon}")
        sb.ln("Priority     : ${thread.priority}")
        sb.ln("State        : ${thread.state}")
        sb.ln("Thread Group : ${thread.threadGroup?.name ?: "?"}")
        sb.ln()

        // ── Exception chain ───────────────────────────────────────────────────
        sb.ln("── EXCEPTION CHAIN $DIV".take(72))
        val isOom = throwable is OutOfMemoryError
        val isSo  = throwable is StackOverflowError
        when {
            isOom -> sb.ln("! OutOfMemoryError — heap was exhausted when this crash occurred.")
            isSo  -> sb.ln("! StackOverflowError — stack trace may be truncated to protect the handler.")
        }
        appendExceptionChain(sb, throwable, depth = 0, seen = mutableSetOf())
        sb.ln()

        // ── FocusFlow enforcement state ───────────────────────────────────────
        sb.ln("── FOCUSFLOW STATE $DIV".take(72))
        appendFocusFlowState(sb)
        sb.ln()

        // ── Database file info ────────────────────────────────────────────────
        sb.ln("── DATABASE $DIV".take(72))
        appendDatabaseInfo(sb)
        sb.ln()

        // ── Thread dump ───────────────────────────────────────────────────────
        sb.ln("── ALL LIVE THREADS $DIV".take(72))
        appendThreadDump(sb, isSo)
        sb.ln()

        // ── GC info ───────────────────────────────────────────────────────────
        sb.ln("── GC ACTIVITY $DIV".take(72))
        appendGcInfo(sb)
        sb.ln()

        // ── Footer ────────────────────────────────────────────────────────────
        sb.ln(SEP)
        sb.ln("  END OF REPORT — FocusFlow $appVersion")
        sb.ln(SEP)

        return sb.toString()
    }

    // ── Section builders ───────────────────────────────────────────────────────

    /**
     * Recursively appends the full exception chain.
     * Handles:
     *   - Cause chains (getCause) — depth-capped at MAX_CAUSE_DEPTH
     *   - Suppressed exceptions (addSuppressed / try-with-resources)
     *   - Circular cause references (via identity set)
     *   - StackOverflowError (stack capped at MAX_THREAD_FRAMES to avoid re-overflow)
     */
    private fun appendExceptionChain(
        sb: StringBuilder,
        t: Throwable,
        depth: Int,
        seen: MutableSet<Int>   // IdentityHashCode, not equals() — avoids allocating IdentityHashMap
    ) {
        if (depth > MAX_CAUSE_DEPTH) {
            sb.ln("  [cause chain truncated at depth $MAX_CAUSE_DEPTH]")
            return
        }
        val id = System.identityHashCode(t)
        if (!seen.add(id)) {
            sb.ln("  [CIRCULAR CAUSE REFERENCE — stopping]")
            return
        }

        val indent  = "  ".repeat(depth)
        val label   = when (depth) { 0 -> "" else -> "${indent}Caused by: " }
        val isOOM   = t is OutOfMemoryError
        val isSO    = t is StackOverflowError

        sb.ln("$label${t.javaClass.name}: ${t.message ?: "(no message)"}")

        // Stack frames — capped for StackOverflowError to avoid re-overflowing
        val stack = t.stackTrace
        val cap   = if (isSO || isOOM) minOf(MAX_THREAD_FRAMES, stack.size) else stack.size
        for (i in 0 until cap) {
            sb.ln("$indent    at ${stack[i]}")
        }
        if (cap < stack.size) {
            sb.ln("$indent    ... ${stack.size - cap} more frames (truncated)")
        }

        // Suppressed exceptions (from try-with-resources / coroutine cancellation)
        for (sup in t.suppressed) {
            sb.ln("${indent}  Suppressed: ${sup.javaClass.name}: ${sup.message ?: "(no message)"}")
            val supStack = sup.stackTrace.take(10)
            for (f in supStack) sb.ln("${indent}      at $f")
            if (sup.stackTrace.size > 10) sb.ln("${indent}      ... ${sup.stackTrace.size - 10} more")
        }

        // Cause chain
        t.cause?.let { cause ->
            appendExceptionChain(sb, cause, depth + 1, seen)
        }
    }

    private fun appendFocusFlowState(sb: StringBuilder) {
        try {
            val sess = FocusSessionService.state.value
            sb.ln("Session Active     : ${sess.isActive}")
            sb.ln("Session Paused     : ${sess.isPaused}")
            sb.ln("Session Task       : ${sess.taskName.ifBlank { "(none)" }}")
            sb.ln("Session Elapsed    : ${sess.elapsedSeconds}s / ${sess.totalSeconds}s")
            sb.ln("Blocked Procs (s)  : ${sess.blockedProcesses.size}")
        } catch (_: Throwable) { sb.ln("  (session state unavailable)") }

        try {
            sb.ln("Always-On Block    : ${ProcessMonitor.alwaysOnEnabled}")
            sb.ln("Session Blocking   : ${ProcessMonitor.sessionActive}")
            sb.ln("Kill Switch        : ${ProcessMonitor.killSwitchActive}")
            sb.ln("Launcher Active    : ${FocusLauncherService.isActive.value}")
            sb.ln("Launcher Break     : ${FocusLauncherService.breakActive.value}")
            sb.ln("Schedule Blocked   : ${ProcessMonitor.scheduleBlockedProcesses.size} processes")
            sb.ln("Standalone Blocked : ${ProcessMonitor.standaloneBlockedProcesses.size} processes")
            sb.ln("Daily Cap Blocked  : ${ProcessMonitor.dailyAllowanceBlockedProcesses.size} processes")
            sb.ln("Launcher Allowed   : ${ProcessMonitor.launcherAllowedProcesses.size} processes")
            sb.ln("Nuclear Mode       : ${NuclearMode.isActive}")
        } catch (_: Throwable) { sb.ln("  (enforcement state unavailable)") }

        try {
            sb.ln("Sound Aversion     : ${SoundAversion.isEnabled}")
        } catch (_: Throwable) {}
    }

    private fun appendDatabaseInfo(sb: StringBuilder) {
        try {
            val dbFile = AppPaths.dbFile
            val dbDir  = AppPaths.dataDir
            sb.ln("DB Path      : ${dbFile.absolutePath}")
            sb.ln("DB Exists    : ${dbFile.exists()}")
            if (dbFile.exists()) {
                sb.ln("DB Size      : ${dbFile.length() / 1024L} KB")
                sb.ln("DB Modified  : ${java.util.Date(dbFile.lastModified())}")
            }
            // Check for WAL / SHM files (indicates a transaction was open at crash time)
            val wal = File(dbDir, "focusflow.db-wal")
            val shm = File(dbDir, "focusflow.db-shm")
            if (wal.exists()) sb.ln("WAL File     : EXISTS (${wal.length() / 1024L} KB) — open transaction at crash?")
            if (shm.exists()) sb.ln("SHM File     : EXISTS")
            // List other focusflow dir contents
            val others = dbDir.listFiles()?.filter {
                it.name != "focusflow.db" && it.name != "focusflow.db-wal" && it.name != "focusflow.db-shm"
            }?.map { "${it.name} (${it.length() / 1024L} KB)" } ?: emptyList()
            if (others.isNotEmpty()) sb.ln("Other files  : ${others.joinToString(", ")}")
        } catch (_: Throwable) { sb.ln("  (database info unavailable)") }
    }

    /**
     * Full thread dump — all live threads with stack traces.
     * Capped at MAX_THREADS to avoid gigantic logs from thread pool explosions.
     * For StackOverflowError, each thread's frames are also capped.
     */
    private fun appendThreadDump(sb: StringBuilder, isSo: Boolean) {
        try {
            val all     = Thread.getAllStackTraces()
            val sorted  = all.entries
                .sortedWith(compareBy({ it.key.isDaemon }, { it.key.name }))
                .take(MAX_THREADS)

            sb.ln("Total threads captured: ${all.size}${if (all.size > MAX_THREADS) " (showing first $MAX_THREADS)" else ""}")
            sb.ln()

            for ((t, stack) in sorted) {
                @Suppress("DEPRECATION") val tId = t.id
                sb.ln("Thread \"${t.name}\" [id=$tId state=${t.state} daemon=${t.isDaemon} priority=${t.priority}]")
                if (stack.isEmpty()) {
                    sb.ln("  (no Java frames — thread in native code)")
                } else {
                    val cap = if (isSo) minOf(MAX_THREAD_FRAMES, stack.size) else stack.size
                    for (i in 0 until cap) sb.ln("  at ${stack[i]}")
                    if (cap < stack.size) sb.ln("  ... ${stack.size - cap} more frames")
                }
                sb.ln()
            }
        } catch (_: Throwable) { sb.ln("  (thread dump unavailable)") }
    }

    private fun appendGcInfo(sb: StringBuilder) {
        try {
            var totalGcCount = 0L
            var totalGcTimeMs = 0L
            for (gc in ManagementFactory.getGarbageCollectorMXBeans()) {
                val count = gc.collectionCount
                val time  = gc.collectionTime
                sb.ln("${gc.name.padEnd(30)} : ${if (count < 0) "?" else "$count collections"}, ${if (time < 0) "?" else "${time} ms"}")
                if (count > 0) totalGcCount += count
                if (time  > 0) totalGcTimeMs += time
            }
            if (totalGcCount > 0) sb.ln("Total GC     : $totalGcCount collections, ${totalGcTimeMs} ms cumulative pause")
        } catch (_: Throwable) { sb.ln("  (GC info unavailable)") }
    }

    // ── Log file writing ───────────────────────────────────────────────────────

    /**
     * Tries the app-owned log directory and then the temp directory.
     * Also always writes the first ~4 KB of the report to stderr so there's
     * always a record even if all file paths fail.
     */
    private fun writeLog(
        content: String,
        tsFile: String,
        throwable: Throwable
    ): CrashReportRetention.WriteResult {
        val filename = "FocusFlow-crash-$tsFile.log"
        val userHome = File(System.getProperty("user.home", "."))
        val desktop = File(userHome, "Desktop")
        val appData = AppPaths.crashReportDir
        val temporary = File(
            System.getProperty("java.io.tmpdir", userHome.absolutePath)
        )
        val retention = CrashReportRetention(appData, temporary, desktop)

        return retention.write(CrashReportRetention.signatureFor(throwable)) {
            // Always write the report header unless this signature was suppressed.
            content.lines().take(30).forEach { System.err.println(it) }

            val candidates = listOf(
                File(appData, filename),
                File(temporary, filename)
            )

            var written: File? = null
            for (candidate in candidates) {
                try {
                    candidate.parentFile?.mkdirs()
                    candidate.writeText(content, Charsets.UTF_8)
                    written = candidate
                    break
                } catch (failure: Throwable) {
                    System.err.println(
                        "[FocusFlow] Could not write crash report to ${candidate.absolutePath}: " +
                            "${failure.javaClass.name}: ${failure.message}"
                    )
                }
            }

            if (written == null) {
                // All destinations failed — full content to stderr.
                System.err.println("[FocusFlow] All log destinations failed. Full crash report:")
                System.err.println(content)
            }
            written
        }
    }

    // ── Safety cleanup ─────────────────────────────────────────────────────────

    private fun runSafetyCleanup() {
        val override = cleanupActionForTest
        if (override != null) override() else safetyCleanup()
    }

    /**
     * Best-effort pre-crash cleanup.
     * Every call is individually guarded — one failure must not block the others.
     * Goal: leave Windows in a usable state if the app dies mid-session.
     */
    private fun safetyCleanup() {
        // Order matters: restore taskbar/windows first, then disable enforcement.
        //
        // RegistryLockdown.disable() is called DIRECTLY here — NOT only through
        // FocusLauncherService or NuclearMode — so that the DisableTaskMgr /
        // NoLogOff / HideFastUserSwitching keys are always cleaned up even if
        // the higher-level services throw. This is belt-and-suspenders: the
        // JVM shutdown hook and the Main.kt startup janitor cover the cases
        // where safetyCleanup() itself never runs (SIGKILL, power loss, OOM kill).
        try { FocusLauncherService.emergencyRestoreWindows() } catch (_: Throwable) {}
        // stopForCrash(), NOT disable(): disable() also saves "Nuclear Mode off", so a crash would turn
        // the person's protection off for good. This releases the machine and keeps the saved setting.
        try { NuclearMode.stopForCrash()                     } catch (_: Throwable) {}
        try { RegistryLockdown.disable()                     } catch (_: Throwable) {}
        try { ProcessMonitor.sessionActive   = false         } catch (_: Throwable) {}
        try { ProcessMonitor.alwaysOnEnabled = false         } catch (_: Throwable) {}
        try { ProcessMonitor.scheduleBlockedProcesses        = emptySet() } catch (_: Throwable) {}
        try { ProcessMonitor.standaloneBlockedProcesses      = emptySet() } catch (_: Throwable) {}
        try { ProcessMonitor.dailyAllowanceBlockedProcesses  = emptySet() } catch (_: Throwable) {}
        try { ProcessMonitor.launcherAllowedProcesses        = emptySet() } catch (_: Throwable) {}
        try { FocusSessionService.end(completed = false)     } catch (_: Throwable) {}
        // Mark in DB that a crash occurred — useful for next-launch recovery dialogs
        try { Database.setSetting("last_crash_version", appVersion) } catch (_: Throwable) {}
        try { Database.setSetting("last_crash_ts", LocalDateTime.now().toString()) } catch (_: Throwable) {}
    }

    // ── Public utilities ───────────────────────────────────────────────────────

    /**
     * Reports a non-crash **critical** silent error to Discord.
     *
     * Use this for exceptions that are swallowed (i.e. won't reach the uncaught-exception
     * handler) but that could allow enforcement bypass or leave the app in a broken state —
     * e.g. a database open failure or a kiosk sweep loop crashing silently.
     *
     * Distinct from a full crash report:
     *   • Orange embed (not red) so it's visually separate in the channel.
     *   • Title prefix "🟠 Critical Silent Error" rather than "⚠️ Production Crash".
     *   • No JVM exit — the app keeps running.
     *
     * Sends only after DB-independent explicit consent has been granted.
     * Fires on a daemon background thread; never throws.
     */
    fun reportCritical(source: String, message: String, throwable: Throwable? = null) {
        val sink = selectedTelemetrySink()
        if (sink === NoopTelemetrySink) return
        if (!TelemetryConsent.isGranted()) return

        Thread {
            try {
                val summary = criticalDiagnosticSummary(message, throwable, maxChars = 1200).jsonEscaped()
                val safeSource = source.jsonEscaped()
                val fingerprint = if (throwable != null) crashFingerprint(throwable).jsonEscaped()
                                  else source.take(40).replace("#", "_").jsonEscaped()
                val label = criticalLabel(source)
                val osName  = prop("os.name").jsonEscaped()
                val javaVer = prop("java.version").jsonEscaped()

                val payload = """
                    {
                      "username": "FocusFlow Telemetry",
                      "embeds": [{
                        "title": "${label.title} — v$appVersion",
                        "color": ${label.color},
                        "fields": [
                          { "name": "Source",      "value": "$safeSource",    "inline": true  },
                          { "name": "OS",          "value": "$osName",        "inline": true  },
                          { "name": "Java",        "value": "$javaVer",       "inline": true  },
                          { "name": "Fingerprint", "value": "`$fingerprint`", "inline": false }
                        ],
                        "description": "$summary"
                      }]
                    }
                """.trimIndent()

                postConsentedTelemetry(sink, payload)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (_: Throwable) {
                // Intentionally silent — telemetry must never cause secondary failures.
            }
        }.also { it.isDaemon = true; it.name = "focusflow-critical-telemetry" }.start()
    }

    private class CriticalLabel(val title: String, val color: Int)

    /**
     * Title and embed colour of a [reportCritical] message. A database start that was slow but
     * succeeded is not an error; v2.0.8 sent it as a "Critical Silent Error". Background services
     * that were slow to start (v2.0.9) are the same kind of note.
     */
    private fun criticalLabel(source: String): CriticalLabel =
        if (source == SLOW_START_REPORT_SOURCE || source == SLOW_SERVICES_REPORT_SOURCE) {
            CriticalLabel("🟡 Slow Startup", 16763904)
        } else {
            CriticalLabel("🟠 Critical Silent Error", 16744272)
        }

    /**
     * Save a full local startup diagnostic and optionally send its concise
     * summary through the existing privacy-gated critical-error channel.
     *
     * This deliberately avoids [report], whose fatal-crash path performs
     * enforcement cleanup and is not appropriate for a recoverable startup
     * screen.
     */
    fun reportStartupIssue(
        source: String,
        message: String,
        throwable: Throwable? = null,
        sendTelemetry: Boolean = true
    ): File? {
        val now = LocalDateTime.now()
        val reportThrowable = throwable ?: IllegalStateException(message)
        val reportFile = try {
            val reportText = buildReport(
                thread = Thread.currentThread(),
                throwable = reportThrowable,
                source = source,
                tsHuman = now.format(TIMESTAMP_HUMAN),
                title = "FOCUSFLOW STARTUP ISSUE REPORT"
            )
            val result = writeLog(
                reportText,
                now.format(TIMESTAMP_STARTUP_FILE),
                reportThrowable
            )
            (result as? CrashReportRetention.WriteResult.Written)?.file
        } catch (failure: Throwable) {
            System.err.println(
                "[FocusFlow] Could not create startup diagnostic [$source]: " +
                    "${failure.javaClass.name}: ${failure.message}"
            )
            null
        }

        if (sendTelemetry) reportCritical(source, message, throwable)
        return reportFile
    }

    /**
     * Returns all FocusFlow crash log files found on this machine, newest first.
     * Searches the current report directory plus legacy Desktop/app-data paths
     * and %TEMP%, so existing reports remain discoverable after D15.
     */
    fun findCrashLogs(): List<File> {
        val home = System.getProperty("user.home", "")
        val searchDirs = listOf(
            File(home, "Desktop"),
            AppPaths.crashReportDir,
            AppPaths.logDir,
            File(System.getProperty("java.io.tmpdir", home))
        )
        return searchDirs
            .filter { it.isDirectory }
            .flatMap { dir ->
                dir.listFiles { f -> f.isFile && f.name.startsWith("FocusFlow-crash-") && f.name.endsWith(".log") }
                    ?.toList() ?: emptyList()
            }
            .distinctBy { it.absolutePath }
            .sortedByDescending { it.lastModified() }
    }

    // ── Discord telemetry ──────────────────────────────────────────────────────

    /**
     * Known-benign exception patterns that should NEVER be sent to Discord.
     *
     * These are Compose / coroutine internals that fire harmlessly and recover
     * automatically.  Sending them would flood the webhook whenever many users
     * hit the same Compose Desktop quirk simultaneously.
     *
     * Matching rules (checked in order, OR logic):
     *   • exceptionClass  — startsWith match on the fully-qualified class name
     *   • stackFrameToken — substring match anywhere in the first 10 stack frames
     *
     * Add new entries here whenever Discord shows the same benign pattern 5+ times.
     */
    private data class BenignPattern(val exceptionClass: String, val stackFrameToken: String = "")

    private val BENIGN_PATTERNS = listOf(
        // Compose gesture-cancellation noise — fires on rapid clicks / focus loss.
        // PressGestureScopeImpl.reset throws inside a coroutine cancellation handler;
        // Compose recovers silently.  Not a real crash.
        BenignPattern(
            exceptionClass  = "kotlinx.coroutines.CompletionHandlerException",
            stackFrameToken = "PressGestureScopeImpl"
        ),
        // Generic coroutine cancellation wrappers from Compose's render loop.
        BenignPattern(
            exceptionClass  = "kotlinx.coroutines.CompletionHandlerException",
            stackFrameToken = "FlushCoroutineDispatcher"
        ),
        // Skiko/Skia render-thread interruptions on window minimise / close.
        BenignPattern(
            exceptionClass  = "kotlinx.coroutines.CompletionHandlerException",
            stackFrameToken = "ComposeSceneRecomposer"
        )
    )

    /**
     * Returns true when [t] matches a known-benign pattern and should be silently
     * dropped from Discord (the local crash log is still written as normal).
     */
    private fun isKnownBenign(t: Throwable): Boolean {
        // A screen that reads the database after Database.close() (quit, restart, relaunch as
        // administrator) is expected noise, not a defect worth a telemetry message.
        if (t is DatabaseUnavailableException && t.closed) return true
        val className = t.javaClass.name
        val topFrames = t.stackTrace.take(10).joinToString("\n") { it.toString() }

        for (pattern in BENIGN_PATTERNS) {
            if (!className.startsWith(pattern.exceptionClass)) continue
            if (pattern.stackFrameToken.isEmpty()) return true
            if (pattern.stackFrameToken in topFrames) return true
            // Also search cause chain for the token (coroutine wrappers bury the root)
            var cause = t.cause
            var depth = 0
            while (cause != null && depth++ < 5) {
                val causeFrames = cause.stackTrace.take(10).joinToString("\n") { it.toString() }
                if (pattern.stackFrameToken in causeFrames) return true
                cause = cause.cause
            }
        }
        return false
    }

    /**
     * Produces a short stable fingerprint for [t] so identical crashes from
     * different users can be grouped visually inside Discord.
     *
     * Format:  <short-class-name>#<first-app-frame-method> e.g. "NPE#loadSettings"
     * If no app frame is found the top-most frame method name is used instead.
     */
    private fun crashFingerprint(t: Throwable): String {
        val shortClass = t.javaClass.simpleName.take(24)
        val appFrame = (t.cause?.stackTrace ?: t.stackTrace)
            .firstOrNull { it.className.startsWith("com.focusflow") }
            ?: t.stackTrace.firstOrNull()
        val method = appFrame?.methodName?.take(28) ?: "unknown"
        return "$shortClass#$method"
    }

    /**
     * Creates a bounded root-cause-first summary for remote telemetry.
     * Full exception chains and stack traces remain in local crash reports only.
     */
    internal fun rootCauseSummary(t: Throwable, maxChars: Int): String {
        if (maxChars <= 0) return ""

        val seen = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Throwable, Boolean>()
        )
        val causes = mutableListOf<Throwable>()
        var current: Throwable? = t
        var cycleFound = false
        var chainTruncated = false
        while (current != null) {
            if (causes.size == 8) {
                chainTruncated = true
                break
            }
            if (!seen.add(current)) {
                cycleFound = true
                break
            }
            causes += current
            current = current.cause
        }

        val lines = mutableListOf<String>()
        causes.asReversed().forEachIndexed { index, cause ->
            val label = if (index == 0) "Root cause" else "Caused by"
            val message = cause.message
                ?.replace(Regex("\\s+"), " ")
                ?.take(160)
                ?: "(no message)"
            lines += "$label: ${cause.javaClass.name.take(160)}: $message"
        }

        causes.lastOrNull()?.stackTrace?.take(3)?.forEach { frame ->
            lines += "  at ${frame.toString().take(200)}"
        }

        val suppressed = causes
            .asReversed()
            .flatMap { it.suppressed.asList() }
            .take(3)
            .joinToString("; ") { failure ->
                "${failure.javaClass.name.take(100)}: " +
                    (failure.message?.replace(Regex("\\s+"), " ")?.take(100) ?: "(no message)")
            }
        if (suppressed.isNotEmpty()) lines += "Suppressed: $suppressed"
        if (cycleFound) lines += "[cause cycle omitted]"
        if (chainTruncated) lines += "[cause chain truncated after 8 entries]"

        return lines.joinToString("\n").take(maxChars)
    }

    private fun criticalDiagnosticSummary(
        message: String,
        throwable: Throwable?,
        maxChars: Int,
    ): String {
        val context = "Context: ${message.replace(Regex("\\s+"), " ").take(240)}"
        if (throwable == null) return context.take(maxChars)

        val causeBudget = (maxChars - context.length - 1).coerceAtLeast(0)
        val causes = rootCauseSummary(throwable, causeBudget)
        return if (causes.isEmpty()) context.take(maxChars)
        else "$causes\n$context".take(maxChars)
    }

    /**
     * Sends a compact crash embed to a Discord webhook before the fatal handler
     * returns. This is intentionally synchronous because the JVM may terminate
     * before a daemon worker gets a chance to deliver the report.
     *
     * • Known-benign Compose/coroutine exceptions are silently dropped (no Discord ping).
     * • Every real report includes a fingerprint field — identical bugs from many
     *   users produce embeds with the same fingerprint, making deduplication easy.
     * • The endpoint is stored as Base64 (OBFUSCATED_WEBHOOK) so plain-text scrapers
     *   skimming GitHub do not pick it up.
     * • All exceptions are swallowed — telemetry must never interfere with local
     *   crash handling or JVM exit.
     */
    internal fun sendToDiscord(
        throwable: Throwable,
        source: String,
        severity: CrashSeverity = CrashSeverity.FATAL
    ) {
        val sink = selectedTelemetrySink()
        if (sink === NoopTelemetrySink) return
        if (!TelemetryConsent.isGranted()) return

        // ── Benign filter — drop well-known harmless Compose/coroutine noise ──
        if (isKnownBenign(throwable)) return

        try {
                val safeMsg = (throwable.message ?: "Unknown exception")
                    .replace(Regex("\\s+"), " ")
                    .take(240)
                    .jsonEscaped()
                val safeSummary = rootCauseSummary(throwable, maxChars = 1500).jsonEscaped()
                val safeClass = throwable.javaClass.name.jsonEscaped()
                val safeSource = source.jsonEscaped()
                val osName = prop("os.name").jsonEscaped()
                val osVer = prop("os.version").jsonEscaped()
                val javaVer = prop("java.version").jsonEscaped()
                val fingerprint = crashFingerprint(throwable).jsonEscaped()

                val title = if (severity == CrashSeverity.FATAL) "⚠️ Production Crash" else "🟡 Non-fatal Uncaught Exception"
                val color = if (severity == CrashSeverity.FATAL) 16711680 else 16766720

                val payload = """
                    {
                      "username": "FocusFlow Telemetry",
                      "embeds": [{
                        "title": "$title — v$appVersion",
                        "color": $color,
                        "fields": [
                          { "name": "Exception",    "value": "$safeClass",        "inline": false },
                          { "name": "Message",      "value": "$safeMsg",          "inline": false },
                          { "name": "Source",       "value": "$safeSource",        "inline": true  },
                          { "name": "OS",           "value": "$osName $osVer",    "inline": true  },
                          { "name": "Java",         "value": "$javaVer",          "inline": true  },
                          { "name": "Fingerprint",  "value": "`$fingerprint`",    "inline": false }
                        ],
                        "description": "**Root-cause summary:**\n$safeSummary"
                      }]
                    }
                """.trimIndent()

                postConsentedTelemetry(sink, payload)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (_: Throwable) {
                // Intentionally silent — telemetry must never cause secondary failures.
            }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private fun prop(key: String): String =
        try { System.getProperty(key) ?: "(not set)" } catch (_: Throwable) { "(error reading property)" }

    private fun String.jsonEscaped(): String = buildString(length) {
        for (character in this@jsonEscaped) {
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) {
                    append("\\u")
                    append(character.code.toString(16).padStart(4, '0'))
                } else {
                    append(character)
                }
            }
        }
    }

    private fun StringBuilder.ln(s: String = "") {
        append(s)
        append('\n')
    }
}

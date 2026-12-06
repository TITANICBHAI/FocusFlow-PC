package com.focusflow.services

import com.focusflow.data.DatabaseUnavailableException
import com.focusflow.testutil.FakeTelemetrySink
import com.focusflow.testutil.TempHome
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * v2.0.7 diagnosis, finding CC-1 / F5.
 *
 * CrashReporter used to run safetyCleanup() on the FIRST uncaught exception of the process, even a
 * harmless dialog exception, and then drop every later exception through a never-reset latch. The
 * cleanup switches Nuclear Mode, Always-On, the blocked-process sets and the focus session OFF
 * without asking for the PIN. These tests pin the new policy: only process-fatal errors run the
 * cleanup, and a non-fatal exception neither runs it nor hides later reports.
 */
class CrashReporterSeverityTest {
    private val cleanups = AtomicInteger(0)

    @BeforeTest
    fun installCleanupCounter() {
        CrashReporter.resetForTest()
        CrashReporter.cleanupActionForTest = { cleanups.incrementAndGet() }
    }

    @AfterTest
    fun removeCleanupCounter() {
        CrashReporter.cleanupActionForTest = null
        CrashReporter.resetForTest()
    }

    private fun worker(): Thread = Thread("DefaultDispatcher-worker-1")

    // ── classification ───────────────────────────────────────────────────────────

    @Test
    fun ordinaryExceptionOnAWorkerThreadIsNonFatal() {
        assertEquals(
            CrashSeverity.NON_FATAL,
            CrashReporter.classify(worker(), IllegalArgumentException("PIN must be between 8 and 28 characters"))
        )
    }

    @Test
    fun databaseUnavailableOnAWorkerThreadIsNonFatal() {
        assertEquals(
            CrashSeverity.NON_FATAL,
            CrashReporter.classify(worker(), DatabaseUnavailableException(null))
        )
    }

    @Test
    fun virtualMachineErrorsAreFatalEvenWhenWrapped() {
        assertEquals(CrashSeverity.FATAL, CrashReporter.classify(worker(), OutOfMemoryError("heap")))
        assertEquals(
            CrashSeverity.FATAL,
            CrashReporter.classify(worker(), IllegalStateException("wrapper", StackOverflowError()))
        )
    }

    @Test
    fun linkageErrorsAreFatal() {
        assertEquals(CrashSeverity.FATAL, CrashReporter.classify(worker(), UnsatisfiedLinkError("sqlite")))
        assertEquals(CrashSeverity.FATAL, CrashReporter.classify(worker(), ClassFormatError("AppStrings")))
    }

    @Test
    fun theMainThreadDyingIsFatal() {
        assertEquals(
            CrashSeverity.FATAL,
            CrashReporter.classify(Thread("main"), IllegalStateException("startup"))
        )
    }

    // ── report(): cleanup policy ────────────────────────────────────────────────

    @Test
    fun aNonFatalExceptionDoesNotRunSafetyCleanup() = TempHome.withHome {
        CrashReporter.report(worker(), IllegalArgumentException("PIN must be between 8 and 28 characters"))

        assertEquals(0, cleanups.get(), "a dialog exception must not switch enforcement off")
    }

    @Test
    fun aFatalExceptionStillRunsSafetyCleanupExactlyOnce() = TempHome.withHome {
        CrashReporter.report(worker(), OutOfMemoryError("heap"))
        CrashReporter.report(worker(), OutOfMemoryError("heap again"))

        assertEquals(1, cleanups.get())
    }

    @Test
    fun aNonFatalExceptionDoesNotConsumeTheLatchThatGuardsTheFatalCleanup() = TempHome.withHome {
        CrashReporter.report(worker(), IllegalStateException("harmless"))
        CrashReporter.report(worker(), UnsatisfiedLinkError("sqlite"))

        assertEquals(1, cleanups.get(), "the later fatal error must still be cleaned up after")
    }

    // ── report(): telemetry dedupe ─────────────────────────────────────────────

    private fun withGrantedConsent(expectedPosts: Int, block: (FakeTelemetrySink) -> Unit) =
        TempHome.withHome {
            assertTrue(TelemetryConsent.save(TelemetryConsentState.GRANTED))
            val fake = FakeTelemetrySink(expectedPosts)
            val previous = CrashReporter.telemetrySinkOverrideForTest
            try {
                CrashReporter.telemetrySinkOverrideForTest = fake
                block(fake)
            } finally {
                CrashReporter.telemetrySinkOverrideForTest = previous
            }
        }

    private fun throwIllegalArgument(): Throwable = IllegalArgumentException("same site")

    @Test
    fun laterDistinctNonFatalExceptionsAreStillReported() = withGrantedConsent(expectedPosts = 2) { fake ->
        CrashReporter.report(worker(), IllegalStateException("first"))
        CrashReporter.report(worker(), java.io.IOException("second, different fingerprint"))

        assertTrue(fake.awaitPosts())
        assertEquals(2, fake.payloads().size, "the old one-shot latch dropped every report after the first")
    }

    @Test
    fun theSameNonFatalFingerprintIsReportedOncePerProcess() = withGrantedConsent(expectedPosts = 1) { fake ->
        CrashReporter.report(worker(), throwIllegalArgument())
        CrashReporter.report(worker(), throwIllegalArgument())

        assertTrue(fake.awaitPosts())
        assertEquals(1, fake.payloads().size)
    }

    @Test
    fun nonFatalReportsAreLabelledNonFatalAndFatalOnesKeepTheCrashTitle() =
        withGrantedConsent(expectedPosts = 2) { fake ->
            CrashReporter.report(worker(), IllegalStateException("harmless"))
            CrashReporter.report(worker(), OutOfMemoryError("heap"))

            assertTrue(fake.awaitPosts())
            val titles = fake.payloads()
            assertTrue(titles.any { "Non-fatal" in it }, "a non-fatal exception must not be called a crash")
            assertTrue(titles.any { "Production Crash" in it })
        }

    @Test
    fun databaseUnavailableBecauseTheAppIsShuttingDownIsNotSentToTelemetry() =
        withGrantedConsent(expectedPosts = 0) { fake ->
            CrashReporter.sendToDiscord(
                DatabaseUnavailableException(state = null, closed = true),
                "Thread"
            )

            assertTrue(fake.payloads().isEmpty(), "a read after Database.close() during quit is expected noise")
        }
}

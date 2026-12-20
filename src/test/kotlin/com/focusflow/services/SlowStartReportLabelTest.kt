package com.focusflow.services

import com.focusflow.testutil.FakeTelemetrySink
import com.focusflow.testutil.TempHome
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * v2.0.8 sent "Database startup was slow but succeeded" as a "Critical Silent Error". Nothing failed
 * in that report; the title made three slow starts look like three broken installs.
 */
class SlowStartReportLabelTest {

    @BeforeTest
    fun resetReporter() {
        CrashReporter.resetForTest()
    }

    @AfterTest
    fun resetReporterAgain() {
        CrashReporter.resetForTest()
    }

    private fun withGrantedConsent(block: (FakeTelemetrySink) -> Unit) = TempHome.withHome {
        assertTrue(TelemetryConsent.save(TelemetryConsentState.GRANTED))
        val fake = FakeTelemetrySink(expectedPosts = 1)
        val previous = CrashReporter.telemetrySinkOverrideForTest
        try {
            CrashReporter.telemetrySinkOverrideForTest = fake
            block(fake)
        } finally {
            CrashReporter.telemetrySinkOverrideForTest = previous
        }
    }

    @Test
    fun aSlowButSuccessfulStartIsLabelledAsASlowStartNotACriticalError() = withGrantedConsent { fake ->
        CrashReporter.reportCritical(
            "Database.slowStart",
            "Database startup was slow but succeeded. Phases: native=6100ms snapshot=32ms preOpen=6133ms open=121ms."
        )

        assertTrue(fake.awaitPosts())
        val payload = fake.payloads().single()
        assertTrue("Slow Startup" in payload, payload)
        assertFalse("Critical Silent Error" in payload, payload)
        assertTrue("Database.slowStart" in payload, "the source field must still name the event: $payload")
    }

    @Test
    fun otherStartupProblemsKeepTheCriticalTitle() = withGrantedConsent { fake ->
        CrashReporter.reportCritical("SingleInstanceGuard", "Startup lock unavailable (retry 1). Reason: LOCK_FILE_OPEN_FAILED.")

        assertTrue(fake.awaitPosts())
        val payload = fake.payloads().single()
        assertTrue("Critical Silent Error" in payload, payload)
        assertFalse("Slow Startup" in payload, payload)
    }

    @Test
    fun slowBackgroundServicesAreLabelledAsASlowStartToo() = withGrantedConsent { fake ->
        CrashReporter.reportCritical(
            SLOW_SERVICES_REPORT_SOURCE,
            "Background services took 4000ms to start. Slowest: WatchdogInstaller.install=2100ms."
        )

        assertTrue(fake.awaitPosts())
        val payload = fake.payloads().single()
        assertTrue("Slow Startup" in payload, payload)
        assertFalse("Critical Silent Error" in payload, payload)
        assertTrue("StartupBootstrap.slowServices" in payload, "the source field must still name the event: $payload")
    }
}

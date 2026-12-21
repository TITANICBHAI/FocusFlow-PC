package com.focusflow.data

import com.focusflow.testutil.TempHome
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * v2.0.8 telemetry: "Database startup was slow but succeeded. Phases: native=6100ms snapshot=32ms
 * preOpen=6133ms open=121ms." The 6.1 seconds are the native-library load, which is five separate
 * steps (log setup, reading the library from the jar, extracting or verifying it on disk, loading it,
 * and the sqlite-jdbc initialization). The report could not say which one was slow.
 *
 * Only durations and one flag are recorded: no paths.
 */
class NativeSqliteLoadTimingsTest {

    private fun hooksFor(home: java.nio.file.Path) = NativeSqliteTestHooks(
        candidates = listOf(NativeSqliteCandidate("test-candidate", File(home.toFile(), "native"))),
        resource = NativeSqliteResource(
            directoryPath = "org/sqlite/native/test/x86_64",
            fileName = "sqlitejdbc.dll",
            bytes = byteArrayOf(1, 2, 3, 4)
        ),
        systemLoad = { Thread.sleep(60) },
        candidateInitialize = {
            Thread.sleep(60)
            true
        }
    )

    @Test
    fun everySubStepOfARealLoadIsTimed() {
        TempHome.withHome { home ->
            NativeSqlite.testHooksForTest = hooksFor(home)

            assertIs<NativeSqliteStatus.Loaded>(NativeSqlite.ensureLoaded())

            val timings = assertNotNull(NativeSqlite.lastLoadTimings)
            // A sleep of 60 ms cannot be measured as less than 30 ms, even with coarse timer ticks.
            assertTrue(timings.systemLoadMs >= 30, "load step: ${timings.summary}")
            assertTrue(timings.jdbcInitMs >= 30, "init step: ${timings.summary}")
            assertTrue(timings.installMs >= 0 && timings.logSetupMs >= 0 && timings.resourceReadMs >= 0, timings.summary)
        }
    }

    @Test
    fun theSecondLoadReusesTheInstalledFileAndSaysSo() {
        TempHome.withHome { home ->
            NativeSqlite.testHooksForTest = hooksFor(home)

            assertIs<NativeSqliteStatus.Loaded>(NativeSqlite.ensureLoaded())
            assertEquals(false, assertNotNull(NativeSqlite.lastLoadTimings).installReused)

            assertIs<NativeSqliteStatus.Loaded>(NativeSqlite.ensureLoaded())
            assertEquals(true, assertNotNull(NativeSqlite.lastLoadTimings).installReused)
        }
    }

    @Test
    fun theSummaryIsOneShortLineOfNumbersAndOneWord() {
        TempHome.withHome { home ->
            NativeSqlite.testHooksForTest = hooksFor(home)

            assertIs<NativeSqliteStatus.Loaded>(NativeSqlite.ensureLoaded())

            val summary = assertNotNull(NativeSqlite.lastLoadTimings).summary
            assertTrue(
                Regex("""log=\d+ read=\d+ install=\d+\((new|reused)\) load=\d+ init=\d+""").matches(summary),
                summary
            )
            assertTrue(summary.length <= 80, summary)
        }
    }
}

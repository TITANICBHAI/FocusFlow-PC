package com.focusflow.ui.screens

import com.focusflow.data.Database
import com.focusflow.data.DbInitResult
import com.focusflow.data.NativeSqlite
import com.focusflow.data.NativeSqliteTestHooks
import com.focusflow.testutil.TempHome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * v2.0.7 diagnosis, F2 (event of 2026-12-01 06:27 UTC).
 *
 * BlockDefenseScreen.reload() read the database from a coroutine with no guard. When the app was
 * quitting (Database.close() already done) the strict read threw DatabaseUnavailableException out
 * of the coroutine and it was reported as a production crash. The first four reads on that screen
 * are lenient and return "off" for a closed database, so a reload that survived would also have
 * painted every toggle as OFF.
 */
class BlockDefenseSnapshotTest {

    @Test
    fun readingAfterTheDatabaseWasClosedYieldsNoSnapshotInsteadOfThrowing() = TempHome.withHome { home ->
        NativeSqlite.testHooksForTest = NativeSqliteTestHooks(
            candidates = emptyList(),
            defaultInitialize = { org.sqlite.SQLiteJDBCLoader.initialize() },
            cacheSuccessfulLoad = true
        )
        val dbFile = home.resolve("block-defense.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))
        Database.close()

        assertNull(
            readBlockDefenseSnapshot(),
            "a closed database must keep the screen's last known values, not crash or show everything OFF"
        )
    }

    @Test
    fun readingAnOpenDatabaseReturnsTheStoredToggles() = TempHome.withHome { home ->
        NativeSqlite.testHooksForTest = NativeSqliteTestHooks(
            candidates = emptyList(),
            defaultInitialize = { org.sqlite.SQLiteJDBCLoader.initialize() },
            cacheSuccessfulLoad = true
        )
        val dbFile = home.resolve("block-defense-open.db").toFile()
        assertIs<DbInitResult.Ready>(Database.init(dbFile = dbFile, allowRecovery = false))
        Database.setSetting("always_on_enforcement", "true")

        val snapshot = assertNotNull(readBlockDefenseSnapshot())
        assertEquals(true, snapshot.alwaysOn)
        assertEquals(false, snapshot.vpnEnabled)
        assertEquals(emptyList(), snapshot.blockSchedules)
    }
}

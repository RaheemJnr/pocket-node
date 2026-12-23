package com.rjnr.pocketnode.data.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The 5 -> 6 migration: every `sync_progress` row becomes a `sync_start` row
 * holding the lower of its start and a nonzero saved point, then
 * `sync_progress` is dropped.
 *
 * A v5 file is the v6 file with `sync_progress` in place of `sync_start`, so
 * each test builds the v6 file through Room, turns it back into v5 on a raw
 * connection, and opens it again. Room then runs the migration and validates
 * the result against the v6 schema.
 */
class CoreDatabaseMigration5To6IosTest {

    private val path = NSTemporaryDirectory() + "core-5to6-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `each row keeps the lower of its start and a nonzero saved point`() = runTest {
        writeVersion5 { c ->
            c.execSQL("INSERT INTO sync_progress VALUES ('zero-saved', 'TESTNET', 1000, 0, 11)")
            c.execSQL("INSERT INTO sync_progress VALUES ('saved-below', 'TESTNET', 1000, 500, 12)")
            c.execSQL("INSERT INTO sync_progress VALUES ('saved-above', 'TESTNET', 1000, 2000, 13)")
            c.execSQL("INSERT INTO sync_progress VALUES ('start-zero', 'TESTNET', 0, 300, 14)")
            c.execSQL("INSERT INTO sync_progress VALUES ('saved-below', 'MAINNET', 18000000, 17500000, 15)")
        }

        val rows = openAndReadStarts()

        assertEquals(
            listOf(
                SyncStartRow("saved-below", "MAINNET", 17_500_000L, 15L),
                SyncStartRow("saved-above", "TESTNET", 1_000L, 13L),
                SyncStartRow("saved-below", "TESTNET", 500L, 12L),
                SyncStartRow("start-zero", "TESTNET", 0L, 14L),
                SyncStartRow("zero-saved", "TESTNET", 1_000L, 11L),
            ),
            rows.sortedWith(compareBy({ it.network }, { it.walletId })),
        )
        assertMigrated()
    }

    @Test
    fun `an empty sync_progress gives an empty sync_start`() = runTest {
        writeVersion5 { }

        assertEquals(emptyList(), openAndReadStarts())
        assertMigrated()
    }

    @Test
    fun `a file with no sync_progress table still migrates`() = runTest {
        writeVersion5 { c -> c.execSQL("DROP TABLE sync_progress") }

        assertEquals(emptyList(), openAndReadStarts())
        assertMigrated()
    }

    @Test
    fun `an existing sync_start row is only ever lowered`() = runTest {
        writeVersion5(keepSyncStart = true) { c ->
            c.execSQL("INSERT INTO sync_start VALUES ('w1', 'TESTNET', 7000, 1)")
            c.execSQL("INSERT INTO sync_start VALUES ('w3', 'TESTNET', 100, 4)")
            c.execSQL("INSERT INTO sync_progress VALUES ('w3', 'TESTNET', 1000, 500, 5)")
            c.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 500, 2)")
            c.execSQL("INSERT INTO sync_progress VALUES ('w2', 'TESTNET', 1000, 500, 3)")
        }

        assertEquals(
            // w1 falls to the copied 500; w3's lower start stays; w2 is copied.
            listOf(
                SyncStartRow("w1", "TESTNET", 500L, 1L),
                SyncStartRow("w2", "TESTNET", 500L, 3L),
                SyncStartRow("w3", "TESTNET", 100L, 4L),
            ),
            openAndReadStarts().sortedBy { it.walletId },
        )
        assertMigrated()
    }

    @Test
    fun `running the migration twice changes nothing`() = runTest {
        writeVersion5 { c -> c.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 500, 2)") }
        val first = openAndReadStarts()

        withRawConnection { c ->
            c.execSQL("PRAGMA user_version = 5")
            c.execSQL(PROGRESS_SQL)
            c.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 9000, 0, 9)")
        }

        assertEquals(first, openAndReadStarts())
        assertMigrated()
    }

    /**
     * Builds a v6 file through Room, then turns it into v5: `sync_progress`
     * in place of `sync_start` and `user_version = 5`.
     */
    private suspend fun writeVersion5(keepSyncStart: Boolean = false, seed: (SQLiteConnection) -> Unit) {
        // Room creates the file lazily: one read makes it write the v6 schema.
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            db.syncStart().all()
        } finally {
            db.close()
        }
        withRawConnection { c ->
            if (!keepSyncStart) c.execSQL("DROP TABLE sync_start")
            c.execSQL(PROGRESS_SQL)
            seed(c)
            c.execSQL("PRAGMA user_version = 5")
        }
    }

    private suspend fun openAndReadStarts(): List<SyncStartRow> {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            return db.syncStart().all()
        } finally {
            db.close()
        }
    }

    private fun assertMigrated() = withRawConnection { c ->
        assertEquals(6L, scalar(c, "PRAGMA user_version"))
        assertEquals(
            0L,
            scalar(c, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'sync_progress'"),
            "sync_progress is gone",
        )
    }

    private fun withRawConnection(block: (SQLiteConnection) -> Unit) {
        val connection = BundledSQLiteDriver().open(path)
        try {
            block(connection)
        } finally {
            connection.close()
        }
    }

    private fun scalar(c: SQLiteConnection, sql: String): Long =
        c.prepare(sql).use { statement ->
            check(statement.step())
            statement.getLong(0)
        }

    private companion object {
        /** `sync_progress` exactly as `PocketNodeCoreDatabase/5.json` declares it. */
        const val PROGRESS_SQL =
            "CREATE TABLE IF NOT EXISTS `sync_progress` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, " +
                "`lightStartBlockNumber` INTEGER NOT NULL, `localSavedBlockNumber` INTEGER NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))"
    }
}

package com.rjnr.pocketnode.data.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The iOS Forgot PIN erase over a real v4 database on the simulator: every
 * wallet-scoped table is emptied, the address book is kept, and the table
 * list is pinned so a new table cannot slip past the erase unnoticed.
 */
class LocalWalletDataEraserIosTest {

    private val path = NSTemporaryDirectory() + "m4-erase-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `every wallet-scoped table is emptied and contacts are kept`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            seedEveryTable(db)
            LocalWalletDataEraser(db).eraseAll()
        } finally {
            db.close()
        }

        val counts = rowCounts()
        for (table in LocalWalletDataEraser.ERASED_TABLES) {
            assertEquals(0L, counts[table], "$table is emptied")
        }
        assertEquals(2L, counts["contacts"], "the address book is kept")
    }

    @Test
    fun `the seed fills every table so the erase test really deletes rows`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            seedEveryTable(db)
        } finally {
            db.close()
        }
        val counts = rowCounts()
        for (table in LocalWalletDataEraser.ERASED_TABLES + LocalWalletDataEraser.KEPT_TABLES) {
            assertTrue((counts[table] ?: 0L) > 0L, "$table was seeded")
        }
    }

    @Test
    fun `the erased and kept lists cover exactly the schema`() = runTest {
        // Open once so Room creates every table, then read the schema back.
        createIosPocketNodeCoreDatabase(path).also { db ->
            try {
                db.contacts().count()
            } finally {
                db.close()
            }
        }
        val tables = rowCounts().keys
        assertEquals(
            (LocalWalletDataEraser.ERASED_TABLES + LocalWalletDataEraser.KEPT_TABLES).toSet(),
            tables,
            "a table that is in neither list must be decided: erased with the wallets, or kept",
        )
        assertTrue(LocalWalletDataEraser.ERASED_TABLES.intersect(LocalWalletDataEraser.KEPT_TABLES.toSet()).isEmpty())
    }

    @Test
    fun `erasing one wallet deletes only that wallet's rows and keeps headers and contacts`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        var before1: Map<String, Long> = emptyMap()
        try {
            seedEveryTable(db)
            seedSecondWallet(db)
            // The first wallet's own wallet row and candidate, which the shared seed keys to other ids.
            db.wallets().insert(WalletRow("w1", "First", "raw_key", null, null))
            db.subAccountCandidates().insertAll(
                listOf(SubAccountCandidateRow("w1", "m/44'/309'/2'/0/0", 2, "0xargs1b", createdAt = 1L))
            )
            val before = walletRows("w1")
            for (table in LocalWalletDataEraser.WALLET_SCOPED_TABLES) {
                assertTrue((before[table] ?: 0L) > 0L, "$table was seeded for w1")
            }
            before1 = before
            LocalWalletDataEraser(db).eraseWallet("w1")
        } finally {
            db.close()
        }

        val mine = walletRows("w1")
        for (table in LocalWalletDataEraser.WALLET_SCOPED_TABLES) {
            // The event_watch row is kept on purpose (removal retires it; a retired row stops a stale
            // seed from reviving the wallet). Its claims are deleted.
            val expected = if (table == "event_watch") before1[table] else 0L
            assertEquals(expected, mine[table], "$table after erasing the wallet")
        }
        val other = walletRows("w2")
        for (table in LocalWalletDataEraser.WALLET_SCOPED_TABLES) {
            assertEquals(1L, other[table], "$table keeps the other wallet's row")
        }
        val counts = rowCounts()
        assertEquals(2L, counts["header_cache"], "chain headers are kept")
        assertEquals(3L, counts["contacts"], "the address book is kept, whoever's it was")
    }

    @Test
    fun `erasing a blank or unknown wallet deletes nothing`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            seedEveryTable(db)
            val before = rowCounts()
            LocalWalletDataEraser(db).eraseWallet("")
            LocalWalletDataEraser(db).eraseWallet("  ")
            LocalWalletDataEraser(db).eraseWallet("nobody")
            assertEquals(before, rowCounts())
        } finally {
            db.close()
        }
    }

    @Test
    fun `the per-wallet table list is the erase list minus the header cache`() {
        assertEquals(
            LocalWalletDataEraser.ERASED_TABLES.filterNot { it == "header_cache" || it == "history_recovery_epochs" },
            LocalWalletDataEraser.WALLET_SCOPED_TABLES,
        )
        assertTrue("header_cache" !in LocalWalletDataEraser.WALLET_SCOPED_TABLES)
        assertTrue("contacts" !in LocalWalletDataEraser.WALLET_SCOPED_TABLES)
    }

    /** One row per wallet-scoped table for [id], keyed by the wallet column each table uses. */
    private fun walletRows(id: String): Map<String, Long> {
        val connection = BundledSQLiteDriver().open(path)
        try {
            return LocalWalletDataEraser.WALLET_SCOPED_TABLES.associateWith { table ->
                val column = when (table) {
                    "sub_account_candidates", "history_script_recovery_jobs" -> "parentWalletId"
                    else -> "walletId"
                }
                var count = 0L
                query(connection, "SELECT COUNT(*) FROM `$table` WHERE `$column` = '$id'") { count = it.getLong(0) }
                count
            }
        } finally {
            connection.close()
        }
    }

    /** One watch row and one claim for [id], so the event tables count as seeded. */
    private suspend fun seedEvents(db: PocketNodeCoreDatabase, id: String) {
        db.chainEvents().upsertWatch(id, "TESTNET", "0xargs-$id", 1L)
        db.chainEvents().commitScan(
            id, "TESTNET", listOf(EventClaimRow("rx:TESTNET:$id:0xtx", id, "TESTNET", "rx", 5L, 1L)), 5L, 2L,
        )
        seedHistoryRecovery(db, id)
    }

    /** One row per history archive and recovery table for [id]; the archive copies the seeded transactions. */
    private suspend fun seedHistoryRecovery(db: PocketNodeCoreDatabase, id: String) {
        val recovery = db.historyRecovery()
        recovery.recordEpoch("TESTNET", "g")
        recovery.captureArchive("TESTNET")
        val connection = BundledSQLiteDriver().open(path)
        try {
            // Nothing creates job rows any more, but a database upgraded from an older build can hold
            // them, and every wipe must still clear them.
            query(connection, "INSERT OR IGNORE INTO history_recovery_jobs VALUES ('$id', 'TESTNET', 'g', 0, NULL, NULL, NULL, NULL, 'PENDING')") { }
            query(connection, "INSERT OR IGNORE INTO history_script_recovery_jobs VALUES ('$id', 'TESTNET', '{\"owner\":\"$id\"}', 'g', NULL, 'PENDING')") { }
            query(connection, "INSERT OR IGNORE INTO dao_history_archive VALUES ('$id', 'TESTNET', '0xdao-$id', '0x0', 1, NULL, 10200000000, 'DEPOSITED')") { }
        } finally {
            connection.close()
        }
    }

    @Test
    fun `erasesEventTables`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            seedEvents(db, "w1")
            seedEvents(db, "w2")
            db.chainEvents().retire("w1", 3L)
            LocalWalletDataEraser(db).eraseWallet("w1")
            assertEquals(0, db.chainEvents().getClaims("w1", "TESTNET").size, "the erased wallet keeps no claim")
            // The retired row stays, so a stale seed cannot revive the wallet.
            assertEquals(true, db.chainEvents().getWatch("w1", "TESTNET")?.retired, "the retired watch row is kept")
            assertEquals(1, db.chainEvents().getClaims("w2", "TESTNET").size, "the other wallet's claim stays")
            assertEquals("0xargs-w2", db.chainEvents().getWatch("w2", "TESTNET")?.lockArgs)

            LocalWalletDataEraser(db).eraseAll()
            assertEquals(0, db.chainEvents().getClaims("w2", "TESTNET").size)
            assertEquals(null, db.chainEvents().getWatch("w2", "TESTNET"))
            assertTrue("event_watch" in LocalWalletDataEraser.ERASED_TABLES)
            assertTrue("event_claims" in LocalWalletDataEraser.ERASED_TABLES)
        } finally {
            db.close()
        }
    }

    private suspend fun seedSecondWallet(db: PocketNodeCoreDatabase) {
        db.syncProgress().upsert(SyncProgressRow("w2", "TESTNET", 1L, 2L, 3L))
        db.transactions().insert(
            TransactionRow(
                txHash = "0xaa2", blockNumber = "0x1", blockHash = "0xbb", timestamp = 1L, balanceChange = "0x1",
                direction = "in", fee = "0x0", confirmations = 1, blockTimestampHex = null, network = "TESTNET",
                status = "CONFIRMED", isLocal = false, cachedAt = 1L, walletId = "w2",
            )
        )
        db.pendingBroadcasts().insert(
            PendingBroadcastRow(
                txHash = "0xcc2", walletId = "w2", network = "TESTNET", signedTxJson = "{}", reservedInputs = "[]",
                state = "BROADCAST", submittedAtTipBlock = 1L, nullCount = 0, createdAt = 1L, lastCheckedAt = 1L,
            )
        )
        db.balanceCache().upsert(BalanceCacheRow("w2", "TESTNET", "ckt1y", "0x1", "1", "0x1", 1L))
        db.daoCells().upsertAll(
            listOf(
                DaoCellRow(
                    txHash = "0xa2", index = "0x0", capacity = 10_200_000_000L, status = "DEPOSITED",
                    depositBlockNumber = 100L, depositBlockHash = "0xdb", depositEpochHex = "0xe1",
                    withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
                    compensation = 0L, unlockEpochHex = null, depositTimestamp = 7L,
                    network = "TESTNET", lastUpdatedAt = 9L, walletId = "w2",
                )
            )
        )
        db.headerCache().upsert(HeaderCacheRow("0xh2", "0x10", "0xep", "0x5", "0xdao", "TESTNET", 3L))
        db.pendingDaoUnlocks().upsert(PendingDaoUnlockRow("0xw2", "0x1", "0xu", "w2", "TESTNET", 4L))
        db.pendingDaoWithdraws().upsert(PendingDaoWithdrawRow("0xd2", "0x2", "0xwt", "w2", "TESTNET", 5L))
        db.wallets().insert(WalletRow("w2", "Second", "raw_key", null, null))
        seedEvents(db, "w2")
        db.subAccountCandidates().insertAll(
            listOf(SubAccountCandidateRow("w2", "m/44'/309'/1'/0/0", 1, "0xargs2", createdAt = 1L))
        )
        db.contacts().insert(
            ContactRow(
                id = "3", walletId = "w2", name = "carol", address = "ckt1carol", network = "TESTNET",
                notes = null, tags = null, createdAt = 1L, updatedAt = 2L, lastUsedAt = null, useCount = 0,
            )
        )
    }

    private suspend fun seedEveryTable(db: PocketNodeCoreDatabase) {
        db.syncProgress().upsert(SyncProgressRow("w1", "TESTNET", 1L, 2L, 3L))
        db.transactions().insert(
            TransactionRow(
                txHash = "0xaa", blockNumber = "0x1", blockHash = "0xbb", timestamp = 1L, balanceChange = "0x1",
                direction = "in", fee = "0x0", confirmations = 1, blockTimestampHex = null, network = "TESTNET",
                status = "CONFIRMED", isLocal = false, cachedAt = 1L, walletId = "w1",
            )
        )
        db.pendingBroadcasts().insert(
            PendingBroadcastRow(
                txHash = "0xcc", walletId = "w1", network = "TESTNET", signedTxJson = "{}", reservedInputs = "[]",
                state = "BROADCAST", submittedAtTipBlock = 1L, nullCount = 0, createdAt = 1L, lastCheckedAt = 1L,
            )
        )
        db.balanceCache().upsert(BalanceCacheRow("w1", "TESTNET", "ckt1x", "0x1", "1", "0x1", 1L))
        db.daoCells().upsertAll(
            listOf(
                DaoCellRow(
                    txHash = "0xa", index = "0x0", capacity = 10_200_000_000L, status = "DEPOSITED",
                    depositBlockNumber = 100L, depositBlockHash = "0xdb", depositEpochHex = "0xe1",
                    withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
                    compensation = 0L, unlockEpochHex = null, depositTimestamp = 7L,
                    network = "TESTNET", lastUpdatedAt = 9L, walletId = "w1",
                )
            )
        )
        db.headerCache().upsert(HeaderCacheRow("0xh", "0x10", "0xep", "0x5", "0xdao", "TESTNET", 3L))
        db.pendingDaoUnlocks().upsert(PendingDaoUnlockRow("0xw", "0x1", "0xu", "w1", "TESTNET", 4L))
        db.pendingDaoWithdraws().upsert(PendingDaoWithdrawRow("0xd", "0x2", "0xwt", "w1", "TESTNET", 5L))
        db.wallets().insert(WalletRow("r", "Raw", "raw_key", null, null))
        seedEvents(db, "w1")
        db.subAccountCandidates().insertAll(
            listOf(SubAccountCandidateRow("p", "m/44'/309'/1'/0/0", 1, "0xargs1", createdAt = 1L))
        )
        val contact = ContactRow(
            id = "1", walletId = "w1", name = "alice", address = "ckt1alice", network = "TESTNET",
            notes = null, tags = null, createdAt = 1L, updatedAt = 2L, lastUsedAt = null, useCount = 0,
        )
        db.contacts().insert(contact)
        db.contacts().insert(contact.copy(id = "2", walletId = null, address = "ckt1bob"))
    }

    /** Row count of every app table, read straight from SQLite. */
    private fun rowCounts(): Map<String, Long> {
        val connection = BundledSQLiteDriver().open(path)
        try {
            val tables = mutableListOf<String>()
            query(connection, "SELECT name FROM sqlite_master WHERE type = 'table'") { tables += it.getText(0) }
            return tables
                .filterNot { it.startsWith("sqlite_") || it == "room_master_table" || it == "android_metadata" }
                .associateWith { table ->
                    var count = 0L
                    query(connection, "SELECT COUNT(*) FROM `$table`") { count = it.getLong(0) }
                    count
                }
        } finally {
            connection.close()
        }
    }

    private fun query(connection: SQLiteConnection, sql: String, row: (androidx.sqlite.SQLiteStatement) -> Unit) {
        val statement = connection.prepare(sql)
        try {
            while (statement.step()) row(statement)
        } finally {
            statement.close()
        }
    }
}

package com.rjnr.pocketnode.data.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.rjnr.pocketnode.data.events.WatchedWallet
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The two files that both say `user_version = 3`, and the v4 file, each opened by this build (v6).
 *
 * Public main's iOS build has shipped a v3 made of the v2 tables plus the history archive tables
 * since 2026-12-06, with none of the wallet, DAO, contact or cache tables this branch's v3 added.
 * An auto-migration cannot serve both files (Room would find tables missing and refuse to open the
 * database), so 3->4 and 4->5 are manual and idempotent. Each test writes a real file from the
 * exported schema JSON (`room_master_table` identity hash included), seeds the rows a user would
 * have, opens it through [createIosPocketNodeCoreDatabase], and asserts the database opens, every
 * seeded row survived and every v6 table is usable. The walk ends at 5 -> 6, which folds each
 * `sync_progress` row into `sync_start` (the lower of the start and a nonzero saved point) and drops
 * `sync_progress`.
 */
class CoreDatabaseV3VariantsIosTest {

    private val path = NSTemporaryDirectory() + "core-v3-variants-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `a public main v3 file opens and keeps its rows and gains the wallet and dao and event tables`() = runTest {
        writeFile(PUBLIC_MAIN_V3, PUBLIC_MAIN_V3_HASH, version = 3) { c ->
            seedSharedRows(c)
            c.execSQL("INSERT INTO history_archive VALUES ('w1', 'TESTNET', '0xarch', '0x5', 99, '-5', 'OUT', '1000')")
        }

        val db = createIosPocketNodeCoreDatabase(path)
        try {
            assertSharedRowsSurvived(db)
            assertEquals(emptyList(), db.wallets().getAll(), "the wallets table exists and starts empty")
            assertEquals(0, db.contacts().count())
            assertEquals(emptyList(), db.daoCells().getActiveByNetwork("TESTNET"))
            assertEventStoreWorks(db)
        } finally {
            db.close()
        }
        withRawConnection { c ->
            assertEquals(1L, count(c, "history_archive"), "the archive row from the public main file is untouched")
            assertEquals(6L, scalar(c, "PRAGMA user_version"))
            assertProgressDropped(c)
        }
    }

    @Test
    fun `a v4 file from this branch keeps its rows and gains the archive tables`() = runTest {
        writeFile(M4_V4, M4_V4_HASH, version = 4) { c ->
            seedSharedRows(c)
            c.execSQL("INSERT INTO contacts VALUES ('c1', 'w1', 'alice', 'ckt1alice', 'TESTNET', NULL, NULL, 1, 2, NULL, 0)")
            c.execSQL("INSERT INTO event_watch VALUES ('w1', 'TESTNET', '0xargs', 500, 501, 0, 10)")
        }

        val db = createIosPocketNodeCoreDatabase(path)
        try {
            assertSharedRowsSurvived(db)
            assertEquals(1, db.contacts().count())
            assertEquals(1, db.chainEvents().getActiveWatches("TESTNET").size, "the v4 event watch survived")
        } finally {
            db.close()
        }
        withRawConnection { c ->
            assertEquals(0L, count(c, "history_archive"), "the archive tables exist and start empty")
            assertEquals(0L, count(c, "history_recovery_jobs"))
            assertEquals(6L, scalar(c, "PRAGMA user_version"))
            assertProgressDropped(c)
        }
    }

    private fun seedSharedRows(c: SQLiteConnection) {
        c.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 2000, 1726000000000)")
        c.execSQL("INSERT INTO sync_progress VALUES ('w2', 'TESTNET', 0, 0, 1726000000001)")
        c.execSQL("INSERT INTO sync_progress VALUES ('w3', 'TESTNET', 5000, 3000, 1726000000002)")
        c.execSQL("INSERT INTO balance_cache VALUES ('w1', 'TESTNET', 'ckt1w1', '0x174876e800', '1000', '0x10', 5)")
        c.execSQL(
            "INSERT INTO transactions VALUES ('0xtx', '0x1', '0xbh', 1, '1', 'IN', '0', 1, NULL, 'TESTNET', 'CONFIRMED', 0, 1, 'w1', NULL)"
        )
    }

    private suspend fun assertSharedRowsSurvived(db: PocketNodeCoreDatabase) {
        assertEquals(
            SyncStartRow("w1", "TESTNET", 1_000L, 1_726_000_000_000L),
            db.syncStart().get("w1", "TESTNET"),
            "w1 keeps its start: the saved point above it is not a start",
        )
        assertEquals(SyncStartRow("w2", "TESTNET", 0L, 1_726_000_000_001L), db.syncStart().get("w2", "TESTNET"))
        assertEquals(
            SyncStartRow("w3", "TESTNET", 3_000L, 1_726_000_000_002L),
            db.syncStart().get("w3", "TESTNET"),
            "w3 resumes from its lower saved point",
        )
        val balance = assertNotNull(db.balanceCache().getByWalletAndNetwork("w1", "TESTNET"), "the balance survived")
        assertEquals("0x174876e800", balance.capacity)
        assertNotNull(RoomKmpTransactionStore(db.transactions()).getByHash("0xtx", "TESTNET"), "the transaction survived")
    }

    private fun assertProgressDropped(c: SQLiteConnection) {
        assertEquals(
            0L,
            scalar(c, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'sync_progress'"),
            "sync_progress is gone",
        )
        assertEquals(3L, count(c, "sync_start"))
    }

    private suspend fun assertEventStoreWorks(db: PocketNodeCoreDatabase) {
        val store = RoomKmpChainEventStore(db.chainEvents())
        store.upsertWatch(listOf(WatchedWallet("w1", "0xargs")), "TESTNET", 10L)
        assertTrue(store.setBaselineIfUnset("w1", "TESTNET", 500L, emptyList(), 11L))
        assertEquals(500L, store.activeWatches("TESTNET").single().baselineBlock)
    }

    private fun writeFile(statements: List<String>, identityHash: String, version: Int, seed: (SQLiteConnection) -> Unit) {
        val connection = BundledSQLiteDriver().open(path)
        try {
            for (statement in statements) connection.execSQL(statement)
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            connection.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$identityHash')")
            seed(connection)
            connection.execSQL("PRAGMA user_version = $version")
        } finally {
            connection.close()
        }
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

    private fun count(c: SQLiteConnection, table: String): Long = scalar(c, "SELECT COUNT(*) FROM $table")

    private companion object {
        /** `PocketNodeCoreDatabase/3.json` as public main (f070efe9) exports it. */
        const val PUBLIC_MAIN_V3_HASH = "581b46293d45fdc0a8047ba335a5e17f"

        /** `PocketNodeCoreDatabase/4.json` from this branch. */
        const val M4_V4_HASH = "d07e28a7cd89ae1ae24b5617875d0af3"

        val PUBLIC_MAIN_V3 = listOf(
        "CREATE TABLE IF NOT EXISTS `history_archive` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `txHash` TEXT NOT NULL, `blockNumberHint` TEXT, `timestampHint` INTEGER, `balanceChangeHint` TEXT, `directionHint` TEXT, `feeHint` TEXT, PRIMARY KEY(`walletId`, `network`, `txHash`))",
        "CREATE TABLE IF NOT EXISTS `dao_history_archive` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `txHash` TEXT NOT NULL, `outputIndex` TEXT NOT NULL, `depositBlockHint` INTEGER, `withdrawBlockHint` INTEGER, `capacityHint` INTEGER, `statusHint` TEXT, PRIMARY KEY(`walletId`, `network`, `txHash`, `outputIndex`))",
        "CREATE TABLE IF NOT EXISTS `history_recovery_jobs` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `generation` TEXT NOT NULL, `startBlock` INTEGER NOT NULL, `previousLightStart` INTEGER, `previousSavedBlock` INTEGER, `targetBlock` INTEGER, `scriptJson` TEXT, `status` TEXT NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `history_recovery_epochs` (`network` TEXT NOT NULL, `generation` TEXT NOT NULL, PRIMARY KEY(`network`))",
        "CREATE TABLE IF NOT EXISTS `history_script_recovery_jobs` (`parentWalletId` TEXT NOT NULL, `network` TEXT NOT NULL, `scriptJson` TEXT NOT NULL, `generation` TEXT NOT NULL, `targetBlock` INTEGER, `status` TEXT NOT NULL, PRIMARY KEY(`parentWalletId`, `network`, `scriptJson`))",
        "CREATE TABLE IF NOT EXISTS `sync_progress` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `lightStartBlockNumber` INTEGER NOT NULL, `localSavedBlockNumber` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `transactions` (`txHash` TEXT NOT NULL, `blockNumber` TEXT NOT NULL, `blockHash` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `balanceChange` TEXT NOT NULL, `direction` TEXT NOT NULL, `fee` TEXT NOT NULL, `confirmations` INTEGER NOT NULL, `blockTimestampHex` TEXT, `network` TEXT NOT NULL, `status` TEXT NOT NULL, `isLocal` INTEGER NOT NULL, `cachedAt` INTEGER NOT NULL, `walletId` TEXT NOT NULL DEFAULT '', `fee_shannons` INTEGER, PRIMARY KEY(`txHash`, `network`))",
        "CREATE INDEX IF NOT EXISTS `idx_tx_wallet_network_time` ON `transactions` (`walletId` ASC, `network` ASC, `timestamp` DESC)",
        "CREATE TABLE IF NOT EXISTS `pending_broadcasts` (`txHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `signedTxJson` TEXT NOT NULL, `reservedInputs` TEXT NOT NULL, `state` TEXT NOT NULL, `submittedAtTipBlock` INTEGER NOT NULL, `nullCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `lastCheckedAt` INTEGER NOT NULL, PRIMARY KEY(`txHash`))",
        "CREATE INDEX IF NOT EXISTS `idx_pb_wallet_net_state` ON `pending_broadcasts` (`walletId`, `network`, `state`)",
        "CREATE TABLE IF NOT EXISTS `balance_cache` (`walletId` TEXT NOT NULL DEFAULT '', `network` TEXT NOT NULL, `address` TEXT NOT NULL, `capacity` TEXT NOT NULL, `capacityCkb` TEXT NOT NULL, `blockNumber` TEXT NOT NULL, `cachedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        )

        val M4_V4 = listOf(
        "CREATE TABLE IF NOT EXISTS `sync_progress` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `lightStartBlockNumber` INTEGER NOT NULL, `localSavedBlockNumber` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `transactions` (`txHash` TEXT NOT NULL, `blockNumber` TEXT NOT NULL, `blockHash` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `balanceChange` TEXT NOT NULL, `direction` TEXT NOT NULL, `fee` TEXT NOT NULL, `confirmations` INTEGER NOT NULL, `blockTimestampHex` TEXT, `network` TEXT NOT NULL, `status` TEXT NOT NULL, `isLocal` INTEGER NOT NULL, `cachedAt` INTEGER NOT NULL, `walletId` TEXT NOT NULL DEFAULT '', `fee_shannons` INTEGER, PRIMARY KEY(`txHash`, `network`))",
        "CREATE INDEX IF NOT EXISTS `idx_tx_wallet_network_time` ON `transactions` (`walletId` ASC, `network` ASC, `timestamp` DESC)",
        "CREATE TABLE IF NOT EXISTS `pending_broadcasts` (`txHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `signedTxJson` TEXT NOT NULL, `reservedInputs` TEXT NOT NULL, `state` TEXT NOT NULL, `submittedAtTipBlock` INTEGER NOT NULL, `nullCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `lastCheckedAt` INTEGER NOT NULL, PRIMARY KEY(`txHash`))",
        "CREATE INDEX IF NOT EXISTS `idx_pb_wallet_net_state` ON `pending_broadcasts` (`walletId`, `network`, `state`)",
        "CREATE TABLE IF NOT EXISTS `balance_cache` (`walletId` TEXT NOT NULL DEFAULT '', `network` TEXT NOT NULL, `address` TEXT NOT NULL, `capacity` TEXT NOT NULL, `capacityCkb` TEXT NOT NULL, `blockNumber` TEXT NOT NULL, `cachedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `dao_cells` (`txHash` TEXT NOT NULL, `index` TEXT NOT NULL, `capacity` INTEGER NOT NULL, `status` TEXT NOT NULL, `depositBlockNumber` INTEGER NOT NULL, `depositBlockHash` TEXT NOT NULL, `depositEpochHex` TEXT, `withdrawBlockNumber` INTEGER, `withdrawBlockHash` TEXT, `withdrawEpochHex` TEXT, `compensation` INTEGER NOT NULL, `unlockEpochHex` TEXT, `depositTimestamp` INTEGER NOT NULL, `network` TEXT NOT NULL, `lastUpdatedAt` INTEGER NOT NULL, `walletId` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`txHash`, `index`))",
        "CREATE INDEX IF NOT EXISTS `idx_dao_wallet_network` ON `dao_cells` (`walletId`, `network`)",
        "CREATE TABLE IF NOT EXISTS `header_cache` (`blockHash` TEXT NOT NULL, `number` TEXT NOT NULL, `epoch` TEXT NOT NULL, `timestamp` TEXT NOT NULL, `dao` TEXT NOT NULL, `network` TEXT NOT NULL, `cachedAt` INTEGER NOT NULL, PRIMARY KEY(`blockHash`))",
        "CREATE INDEX IF NOT EXISTS `idx_header_network_number` ON `header_cache` (`network`, `number`)",
        "CREATE TABLE IF NOT EXISTS `pending_dao_unlocks` (`withdrawingTxHash` TEXT NOT NULL, `withdrawingIndex` TEXT NOT NULL, `unlockTxHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`withdrawingTxHash`, `withdrawingIndex`))",
        "CREATE INDEX IF NOT EXISTS `idx_pending_unlock_wallet_network` ON `pending_dao_unlocks` (`walletId`, `network`)",
        "CREATE TABLE IF NOT EXISTS `pending_dao_withdraws` (`depositTxHash` TEXT NOT NULL, `depositIndex` TEXT NOT NULL, `withdrawTxHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`depositTxHash`, `depositIndex`))",
        "CREATE INDEX IF NOT EXISTS `idx_pending_withdraw_wallet_network` ON `pending_dao_withdraws` (`walletId`, `network`)",
        "CREATE TABLE IF NOT EXISTS `wallets` (`walletId` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `derivationPath` TEXT, `parentWalletId` TEXT, `accountIndex` INTEGER NOT NULL, `mainnetAddress` TEXT NOT NULL, `testnetAddress` TEXT NOT NULL, `isActive` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `lastActiveAt` INTEGER NOT NULL, `colorIndex` INTEGER NOT NULL, PRIMARY KEY(`walletId`))",
        "CREATE TABLE IF NOT EXISTS `sub_account_candidates` (`parentWalletId` TEXT NOT NULL, `derivationPath` TEXT NOT NULL, `accountIndex` INTEGER NOT NULL, `scriptArgs` TEXT NOT NULL, `state` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `registeredFromBlock` INTEGER NOT NULL, PRIMARY KEY(`parentWalletId`, `derivationPath`))",
        "CREATE TABLE IF NOT EXISTS `contacts` (`id` TEXT NOT NULL, `walletId` TEXT, `name` TEXT NOT NULL, `address` TEXT NOT NULL, `network` TEXT NOT NULL, `notes` TEXT, `tags` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastUsedAt` INTEGER DEFAULT NULL, `useCount` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `idx_contacts_address` ON `contacts` (`address`)",
        "CREATE INDEX IF NOT EXISTS `idx_contacts_walletId` ON `contacts` (`walletId`)",
        "CREATE TABLE IF NOT EXISTS `event_watch` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `lockArgs` TEXT NOT NULL, `baselineBlock` INTEGER, `scannedBlock` INTEGER NOT NULL, `retired` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `event_claims` (`claimKey` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `kind` TEXT NOT NULL, `blockNumber` INTEGER NOT NULL, `claimedAt` INTEGER NOT NULL, PRIMARY KEY(`claimKey`))",
        "CREATE INDEX IF NOT EXISTS `idx_event_claims_wallet_network` ON `event_claims` (`walletId`, `network`)",
        )
    }
}

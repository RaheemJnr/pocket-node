package com.rjnr.pocketnode.data.storage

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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The v3 to v4 migration, against a real v3 file.
 *
 * It is a hand-written migration (`CORE_MIGRATION_3_4` in `CoreDatabaseMigrations.kt`), not an
 * auto-migration: this branch's v3 and public main's v3 are different files, and a generated
 * migration cannot serve both. This test covers the ios/m4 v3 file. v4 adds `event_watch` and `event_claims` and changes nothing else. What this
 * proves: a device on the v3 build opens the upgraded database with every row it already had
 * (a checkpoint, a DAO cell, a contact), and the two new tables are usable at once, through
 * the real store and its real SQL.
 *
 * The v3 file is written by hand: the statements are `schemas/...PocketNodeCoreDatabase/3.json`
 * verbatim, `room_master_table` identity hash included, which is exactly what Room validates
 * the old file against.
 */
class CoreDatabaseMigration3To4Test {

    private val path = NSTemporaryDirectory() + "m4-migration-3to4-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `a v3 file keeps its rows and gains two usable event tables`() = runTest {
        writeVersion3Database()

        val db = createIosPocketNodeCoreDatabase(path)
        try {
            assertNotNull(db.syncStart().get("w1", "TESTNET"), "the v3 checkpoint survived as a start")
            assertEquals(listOf("0xdao"), db.daoCells().getActiveByNetwork("TESTNET").map { it.txHash })
            assertEquals(1, db.contacts().count())

            assertEquals(emptyList(), db.chainEvents().getActiveWatches("TESTNET"), "the new tables start empty")
            val store = RoomKmpChainEventStore(db.chainEvents())
            store.upsertWatch(listOf(WatchedWallet("w1", "0xargs")), "TESTNET", 10L)
            assertTrue(store.setBaselineIfUnset("w1", "TESTNET", 500L, emptyList(), 11L))
            val landed = store.commitScan(
                "w1", "TESTNET", listOf(EventClaimRow("rx:TESTNET:w1:0xtx", "w1", "TESTNET", "rx", 501L, 12L)), 501L, 12L,
            )
            assertEquals(1, landed.size)
            val row = store.activeWatches("TESTNET").single()
            assertEquals(500L, row.baselineBlock)
            assertEquals(501L, row.scannedBlock)
            assertNull(store.claims("w1", "MAINNET").firstOrNull())
        } finally {
            db.close()
        }
    }

    private fun writeVersion3Database() {
        val connection = BundledSQLiteDriver().open(path)
        try {
            for (statement in V3_STATEMENTS) connection.execSQL(statement)
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            connection.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$VERSION_3_IDENTITY_HASH')")
            connection.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 2000, 1726000000000)")
            connection.execSQL(
                "INSERT INTO dao_cells VALUES ('0xdao', '0x0', 10200000000, 'DEPOSITED', 100, '0xdb', '0xe1', " +
                    "NULL, NULL, NULL, 0, NULL, 7, 'TESTNET', 9, 'w1')"
            )
            connection.execSQL(
                "INSERT INTO contacts VALUES ('c1', 'w1', 'alice', 'ckt1alice', 'TESTNET', NULL, NULL, 1, 2, NULL, 0)"
            )
            connection.execSQL("PRAGMA user_version = 3")
        } finally {
            connection.close()
        }
    }

    private companion object {
        /** `schemas/com.rjnr.pocketnode.data.storage.PocketNodeCoreDatabase/3.json`. */
        const val VERSION_3_IDENTITY_HASH = "5592c1bd28c2486f4a8c6647db79b80d"

        val V3_STATEMENTS = listOf(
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
        )
    }
}

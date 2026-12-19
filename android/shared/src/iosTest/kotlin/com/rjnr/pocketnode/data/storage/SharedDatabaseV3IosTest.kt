package com.rjnr.pocketnode.data.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The v3 additions, against a real database on the simulator: the 2 to 3 and 1 to 3
 * auto-migrations over hand-written older files, then one round trip per new table that
 * reads back every column and exercises the non-trivial queries.
 */
class SharedDatabaseV3IosTest {

    private val path = NSTemporaryDirectory() + "m4-v3-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    // -- migrations ---------------------------------------------------------

    @Test
    fun `a v2 file keeps its rows and gains seven empty tables`() = runTest {
        writeVersion2Database()

        val db = createIosPocketNodeCoreDatabase(path)
        try {
            assertNotNull(db.syncProgress().get("w1", "TESTNET"))
            assertNotNull(db.transactions().getByHash("0xaa", "TESTNET"))
            assertEquals(1, db.pendingBroadcasts().getActive("w1", "TESTNET").size)
            assertNotNull(db.balanceCache().getByWalletAndNetwork("w1", "TESTNET"))
            assertSevenNewTablesEmpty(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a v1 file migrates straight to v3`() = runTest {
        writeVersion1Database()

        val db = createIosPocketNodeCoreDatabase(path)
        try {
            assertNotNull(db.syncProgress().get("w1", "TESTNET"))
            assertSevenNewTablesEmpty(db)
        } finally {
            db.close()
        }
    }

    private suspend fun assertSevenNewTablesEmpty(db: PocketNodeCoreDatabase) {
        assertEquals(0, db.daoCells().getActiveByNetwork("TESTNET").size)
        assertEquals(0, db.daoCells().getCompletedByNetwork("TESTNET").size)
        assertEquals(0, db.headerCache().getByNetwork("TESTNET").size)
        assertEquals(0, db.pendingDaoUnlocks().getByWalletAndNetwork("w1", "TESTNET").size)
        assertEquals(0, db.pendingDaoWithdraws().getByWalletAndNetwork("w1", "TESTNET").size)
        assertEquals(0, db.wallets().count())
        assertEquals(0, db.subAccountCandidates().getByState("PENDING").size)
        assertEquals(0, db.contacts().count())
    }

    // -- round trips --------------------------------------------------------

    @Test
    fun `dao cells round trip and wallet and status queries`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val dao = db.daoCells()
            val full = DaoCellRow(
                txHash = "0xa", index = "0x0", capacity = 10_200_000_000L, status = "WITHDRAWING",
                depositBlockNumber = 100L, depositBlockHash = "0xdb", depositEpochHex = "0xe1",
                withdrawBlockNumber = 200L, withdrawBlockHash = "0xwb", withdrawEpochHex = "0xe2",
                compensation = 5L, unlockEpochHex = "0xe3", depositTimestamp = 7L,
                network = "TESTNET", lastUpdatedAt = 9L, walletId = "w1",
            )
            val done = full.copy(txHash = "0xb", status = "COMPLETED")
            val other = full.copy(txHash = "0xc", walletId = "w2")
            dao.upsertAll(listOf(full, done, other))

            assertEquals(full, dao.getByOutPoint("0xa", "0x0"))
            assertEquals(setOf("0xa"), dao.getActiveByWalletAndNetwork("w1", "TESTNET").map { it.txHash }.toSet())
            assertEquals(setOf("0xb"), dao.getCompletedByWalletAndNetwork("w1", "TESTNET").map { it.txHash }.toSet())
            assertEquals(2, dao.getActiveByNetwork("TESTNET").size)

            dao.updateStatus("0xa", "0x0", "UNLOCKABLE", 99L)
            assertEquals("UNLOCKABLE", dao.getByOutPoint("0xa", "0x0")?.status)
            assertEquals(99L, dao.getByOutPoint("0xa", "0x0")?.lastUpdatedAt)

            assertEquals(1, dao.updateCompensation("0xa", "0x0", "TESTNET", "w1", 77L))
            assertEquals(0, dao.updateCompensation("0xb", "0x0", "TESTNET", "w1", 77L), "COMPLETED rows are skipped")

            dao.deleteByWalletAndNetwork("w1", "TESTNET")
            assertEquals(listOf("0xc"), dao.getActiveByNetwork("TESTNET").map { it.txHash })
        } finally {
            db.close()
        }
    }

    @Test
    fun `header cache round trip`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val dao = db.headerCache()
            val row = HeaderCacheRow("0xh", "0x10", "0xep", "0x5", "0xdao", "TESTNET", 3L)
            dao.upsert(row)
            dao.upsert(row.copy(blockHash = "0xi", network = "MAINNET"))
            assertEquals(row, dao.getByBlockHash("0xh"))
            assertEquals(listOf("0xh"), dao.getByNetwork("TESTNET").map { it.blockHash })
            dao.deleteByNetwork("TESTNET")
            assertNull(dao.getByBlockHash("0xh"))
            assertNotNull(dao.getByBlockHash("0xi"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `pending dao unlocks and withdraws round trip`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val unlocks = db.pendingDaoUnlocks()
            val unlock = PendingDaoUnlockRow("0xw", "0x1", "0xu", "w1", "TESTNET", 4L)
            unlocks.upsert(unlock)
            assertEquals(listOf(unlock), unlocks.getByWalletAndNetwork("w1", "TESTNET"))
            assertEquals(0, unlocks.getByWalletAndNetwork("w2", "TESTNET").size)
            unlocks.deleteByWithdrawingCell("0xw", "0x1")
            assertEquals(0, unlocks.getByWalletAndNetwork("w1", "TESTNET").size)

            val withdraws = db.pendingDaoWithdraws()
            val withdraw = PendingDaoWithdrawRow("0xd", "0x2", "0xwt", "w1", "TESTNET", 5L)
            withdraws.upsert(withdraw)
            assertEquals(listOf(withdraw), withdraws.getByWalletAndNetwork("w1", "TESTNET"))
            withdraws.deleteByWalletAndNetwork("w1", "TESTNET")
            assertEquals(0, withdraws.getByWalletAndNetwork("w1", "TESTNET").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `wallets round trip active and sub account queries`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val dao = db.wallets()
            val parent = WalletRow(
                walletId = "p", name = "Main", type = "mnemonic", derivationPath = "m/44'/309'/0'/0/0",
                parentWalletId = null, accountIndex = 0, mainnetAddress = "ckb1x", testnetAddress = "ckt1x",
                isActive = true, createdAt = 1L, lastActiveAt = 2L, colorIndex = 3,
            )
            val child = parent.copy(walletId = "c", name = "Sub", parentWalletId = "p", accountIndex = 1, isActive = false, createdAt = 2L)
            val raw = WalletRow("r", "Raw", "raw_key", null, null)
            dao.insert(parent)
            dao.insert(child)
            dao.insert(raw)

            assertEquals(parent, dao.getById("p"))
            assertEquals(raw, dao.getById("r"))
            assertEquals(parent, dao.getActive())
            assertEquals(listOf("r", "p", "c"), dao.getAll().map { it.walletId })
            assertEquals(listOf("c"), dao.getSubAccountsList("p").map { it.walletId })
            assertEquals(listOf("c"), dao.getSubAccounts("p").first().map { it.walletId })

            dao.deactivateAll()
            dao.activate("c")
            assertEquals("c", dao.getActive()?.walletId)
            assertEquals("c", dao.getActiveWallet().first()?.walletId)

            dao.rename("c", "Renamed")
            dao.updateLastActiveAt("c", 50L)
            assertEquals("Renamed", dao.getById("c")?.name)
            assertEquals(50L, dao.getById("c")?.lastActiveAt)

            dao.delete("r")
            assertEquals(2, dao.count())
        } finally {
            db.close()
        }
    }

    @Test
    fun `sub account candidates round trip and state queries`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val dao = db.subAccountCandidates()
            val a = SubAccountCandidateRow("p", "m/44'/309'/1'/0/0", 1, "0xargs1", createdAt = 1L)
            val chain = SubAccountCandidateRow(
                "p", "m/44'/309'/0'/0/3", 0, "0xargs2", SubAccountCandidateRecord.STATE_EMPTY, 2L, 10L,
            )
            dao.insertAll(listOf(a, chain))
            assertEquals(listOf("m/44'/309'/0'/0/3", "m/44'/309'/1'/0/0"), dao.getForParent("p").map { it.derivationPath })
            assertEquals(chain, dao.getByState("EMPTY").single())
            assertEquals(setOf("0xargs1", "0xargs2"), dao.getAllScriptArgs().toSet())

            dao.insertAll(listOf(a.copy(state = "FOUND")))
            assertEquals("PENDING", dao.getByState("PENDING").single().state, "IGNORE keeps the existing row")

            dao.updateState("p", a.derivationPath, "FOUND")
            assertEquals(listOf(a.derivationPath), dao.observeByState("FOUND").first().map { it.derivationPath })

            dao.updateRegisteredFrom("p", chain.derivationPath, 5L)
            assertEquals(5L, dao.getByState("EMPTY").single().registeredFromBlock)
            dao.updateRegisteredFrom("p", chain.derivationPath, 8L)
            assertEquals(5L, dao.getByState("EMPTY").single().registeredFromBlock, "keeps the lowest block")

            assertEquals(1, dao.reArmEmptyChainSlots("p"))
            assertEquals(0, dao.getByState("EMPTY").size)

            dao.deleteForParent("p")
            assertEquals(0, dao.getForParent("p").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `contacts round trip scoping search and usage`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val dao = db.contacts()
            val scoped = ContactRow(
                id = "1", walletId = "w1", name = "alice", address = "ckt1alice", network = "TESTNET",
                notes = "n", tags = "t", createdAt = 1L, updatedAt = 2L, lastUsedAt = null, useCount = 0,
            )
            val global = scoped.copy(id = "2", walletId = null, name = "Bob", address = "ckt1bob", notes = null, tags = null)
            val foreign = scoped.copy(id = "3", walletId = "w2", name = "carol", address = "ckt1carol")
            dao.insert(scoped)
            dao.insert(global)
            dao.insert(foreign)

            assertEquals(scoped, dao.getById("1"))
            assertEquals(global, dao.getByAddress("ckt1bob"))
            assertEquals(listOf("alice", "Bob"), dao.observeAll("w1").first().map { it.name })
            assertEquals(listOf("alice"), dao.search("w1", "%ali%").map { it.name })
            assertEquals(listOf("Bob"), dao.search("w1", "%1bob%").map { it.name })

            assertFailsWith<Exception> { dao.insert(scoped) }

            dao.markUsed("1", 100L)
            dao.markUsed("1", 200L)
            assertEquals(2, dao.getById("1")?.useCount)
            assertEquals(200L, dao.getById("1")?.lastUsedAt)
            assertEquals(listOf("1"), dao.recentlyUsed("w1").map { it.id })
            assertEquals("alice", dao.search("w1", "%1%").first().name, "most recently used sorts first")

            dao.update(scoped.copy(name = "Alice B"))
            assertEquals("Alice B", dao.getById("1")?.name)
            dao.delete(global)
            assertTrue(dao.getById("2") == null)
            assertEquals(2, dao.count())
        } finally {
            db.close()
        }
    }

    // -- hand-written older files ------------------------------------------

    private fun writeVersion1Database() {
        val connection = BundledSQLiteDriver().open(path)
        try {
            connection.execSQL(SYNC_PROGRESS_SQL)
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            connection.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$VERSION_1_IDENTITY_HASH')")
            connection.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 2000, 1726000000000)")
            connection.execSQL("PRAGMA user_version = 1")
        } finally {
            connection.close()
        }
    }

    private fun writeVersion2Database() {
        val connection = BundledSQLiteDriver().open(path)
        try {
            connection.execSQL(SYNC_PROGRESS_SQL)
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `transactions` (`txHash` TEXT NOT NULL, `blockNumber` TEXT NOT NULL, " +
                    "`blockHash` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `balanceChange` TEXT NOT NULL, " +
                    "`direction` TEXT NOT NULL, `fee` TEXT NOT NULL, `confirmations` INTEGER NOT NULL, " +
                    "`blockTimestampHex` TEXT, `network` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                    "`isLocal` INTEGER NOT NULL, `cachedAt` INTEGER NOT NULL, `walletId` TEXT NOT NULL DEFAULT '', " +
                    "`fee_shannons` INTEGER, PRIMARY KEY(`txHash`, `network`))"
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_tx_wallet_network_time` ON `transactions` " +
                    "(`walletId` ASC, `network` ASC, `timestamp` DESC)"
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `pending_broadcasts` (`txHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, " +
                    "`network` TEXT NOT NULL, `signedTxJson` TEXT NOT NULL, `reservedInputs` TEXT NOT NULL, " +
                    "`state` TEXT NOT NULL, `submittedAtTipBlock` INTEGER NOT NULL, `nullCount` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, `lastCheckedAt` INTEGER NOT NULL, PRIMARY KEY(`txHash`))"
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_pb_wallet_net_state` ON `pending_broadcasts` " +
                    "(`walletId`, `network`, `state`)"
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `balance_cache` (`walletId` TEXT NOT NULL DEFAULT '', " +
                    "`network` TEXT NOT NULL, `address` TEXT NOT NULL, `capacity` TEXT NOT NULL, " +
                    "`capacityCkb` TEXT NOT NULL, `blockNumber` TEXT NOT NULL, `cachedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`walletId`, `network`))"
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            connection.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$VERSION_2_IDENTITY_HASH')")
            connection.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 2000, 1726000000000)")
            connection.execSQL(
                "INSERT INTO transactions VALUES ('0xaa', '0x1', '0xbh', 1, '0x0', 'out', '0x0', 3, NULL, " +
                    "'TESTNET', 'CONFIRMED', 0, 1, 'w1', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pending_broadcasts VALUES ('0xbb', 'w1', 'TESTNET', '{}', '[]', 'BROADCASTING', 1, 0, 1, 1)"
            )
            connection.execSQL("INSERT INTO balance_cache VALUES ('w1', 'TESTNET', 'ckt1x', '0x1', '1', '0x2', 1)")
            connection.execSQL("PRAGMA user_version = 2")
        } finally {
            connection.close()
        }
    }

    private companion object {
        const val SYNC_PROGRESS_SQL =
            "CREATE TABLE IF NOT EXISTS `sync_progress` (`walletId` TEXT NOT NULL, " +
                "`network` TEXT NOT NULL, `lightStartBlockNumber` INTEGER NOT NULL, " +
                "`localSavedBlockNumber` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`walletId`, `network`))"

        /** `schemas/com.rjnr.pocketnode.data.storage.PocketNodeCoreDatabase/1.json`. */
        const val VERSION_1_IDENTITY_HASH = "57ec7c6cc6d526c6c9dd53222857e7e8"

        /** `schemas/com.rjnr.pocketnode.data.storage.PocketNodeCoreDatabase/2.json`. */
        const val VERSION_2_IDENTITY_HASH = "2e6dd568a3a3c20f6e31c521885b8efe"
    }
}

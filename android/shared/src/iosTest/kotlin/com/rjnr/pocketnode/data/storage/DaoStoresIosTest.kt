package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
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

/**
 * The Room KMP bindings of the DAO storage seams, against a real database on the
 * simulator. Each query is checked for the behaviour the Android DAO has: REPLACE on
 * the key, `COMPLETED` excluded from the active read, a compensation write that skips
 * a `COMPLETED` row, and deletes scoped the way their names say.
 */
class DaoStoresIosTest {

    private val path = NSTemporaryDirectory() + "m4-dao-stores-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    private fun cell(
        txHash: String,
        status: String = "DEPOSITED",
        walletId: String = "w1",
        network: String = "TESTNET",
    ) = DaoCellRow(
        txHash = txHash, index = "0x0", capacity = 10_200_000_000L, status = status,
        depositBlockNumber = 100L, depositBlockHash = "0xdb", depositEpochHex = "0xe1",
        withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
        compensation = 5L, unlockEpochHex = null, depositTimestamp = 7L,
        network = network, lastUpdatedAt = 9L, walletId = walletId,
    )

    @Test
    fun `dao cell store round trips and answers the Android queries`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val store = RoomKmpDaoCellStore(db.daoCells())
            val active = cell("0xa").copy(
                withdrawBlockNumber = 200L, withdrawBlockHash = "0xwb",
                withdrawEpochHex = "0xe2", unlockEpochHex = "0xe3",
            )
            val completed = cell("0xb", status = "COMPLETED")
            val otherWallet = cell("0xc", walletId = "w2")
            val otherNetwork = cell("0xd", network = "MAINNET")
            store.upsertAll(listOf(active, completed, otherWallet, otherNetwork))

            assertEquals(active, store.getByOutPoint("0xa", "0x0"))
            assertEquals(listOf("0xa"), store.getActiveByWalletAndNetwork("w1", "TESTNET").map { it.txHash })
            assertEquals(listOf("0xb"), store.getCompletedByWalletAndNetwork("w1", "TESTNET").map { it.txHash })

            // REPLACE on the key, the way the Android upsert does.
            store.upsert(active.copy(capacity = 1L))
            assertEquals(1L, store.getByOutPoint("0xa", "0x0")?.capacity)

            store.updateStatus("0xa", "0x0", "UNLOCKABLE", updatedAt = 99L)
            val updated = assertNotNull(store.getByOutPoint("0xa", "0x0"))
            assertEquals("UNLOCKABLE", updated.status)
            assertEquals(99L, updated.lastUpdatedAt)

            assertEquals(1, store.updateCompensation("0xa", "0x0", "TESTNET", "w1", 77L))
            assertEquals(77L, store.getByOutPoint("0xa", "0x0")?.compensation)
            assertEquals(0, store.updateCompensation("0xb", "0x0", "TESTNET", "w1", 77L), "COMPLETED rows are skipped")
            assertEquals(0, store.updateCompensation("0xa", "0x0", "TESTNET", "w2", 77L), "scoped to the wallet")

            store.deleteByNetwork("TESTNET")
            assertNull(store.getByOutPoint("0xa", "0x0"))
            assertNull(store.getByOutPoint("0xc", "0x0"))
            assertNotNull(store.getByOutPoint("0xd", "0x0"))

            store.deleteAll()
            assertNull(store.getByOutPoint("0xd", "0x0"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `pending unlock store round trips and deletes by cell and network and all`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val store = RoomKmpPendingDaoUnlockStore(db.pendingDaoUnlocks())
            val a = PendingDaoUnlockRow("0xw1", "0x0", "0xu1", "w1", "TESTNET", 4L)
            val b = PendingDaoUnlockRow("0xw2", "0x1", "0xu2", "w1", "TESTNET", 5L)
            val mainnet = PendingDaoUnlockRow("0xw3", "0x0", "0xu3", "w1", "MAINNET", 6L)
            listOf(a, b, mainnet).forEach { store.upsert(it) }
            store.upsert(a.copy(unlockTxHash = "0xu1b"))

            assertEquals(
                setOf(a.copy(unlockTxHash = "0xu1b"), b),
                store.getByWalletAndNetwork("w1", "TESTNET").toSet(),
            )

            store.deleteByWithdrawingCell("0xw1", "0x0")
            assertEquals(listOf(b), store.getByWalletAndNetwork("w1", "TESTNET"))

            store.deleteByNetwork("TESTNET")
            assertEquals(0, store.getByWalletAndNetwork("w1", "TESTNET").size)
            assertEquals(listOf(mainnet), store.getByWalletAndNetwork("w1", "MAINNET"))

            store.deleteAll()
            assertEquals(0, store.getByWalletAndNetwork("w1", "MAINNET").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `pending withdraw store round trips and deletes by deposit and network and all`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val store = RoomKmpPendingDaoWithdrawStore(db.pendingDaoWithdraws())
            val a = PendingDaoWithdrawRow("0xd1", "0x0", "0xw1", "w1", "TESTNET", 4L)
            val b = PendingDaoWithdrawRow("0xd2", "0x1", "0xw2", "w1", "TESTNET", 5L)
            val mainnet = PendingDaoWithdrawRow("0xd3", "0x0", "0xw3", "w1", "MAINNET", 6L)
            listOf(a, b, mainnet).forEach { store.upsert(it) }
            store.upsert(a.copy(withdrawTxHash = "0xw1b"))

            assertEquals(
                setOf(a.copy(withdrawTxHash = "0xw1b"), b),
                store.getByWalletAndNetwork("w1", "TESTNET").toSet(),
            )

            store.deleteByDeposit("0xd1", "0x0")
            assertEquals(listOf(b), store.getByWalletAndNetwork("w1", "TESTNET"))

            store.deleteByNetwork("TESTNET")
            assertEquals(0, store.getByWalletAndNetwork("w1", "TESTNET").size)
            assertEquals(listOf(mainnet), store.getByWalletAndNetwork("w1", "MAINNET"))

            store.deleteAll()
            assertEquals(0, store.getByWalletAndNetwork("w1", "MAINNET").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `header cache keeps the five stored fields and stamps the clock`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val cache = RoomKmpHeaderCache(db.headerCache(), clock = { 1234L })
            val header = JniHeaderView(
                hash = "0xh", number = "0x100", epoch = "0x7080291000032", timestamp = "0x18c8d0a7a00",
                parentHash = "0xp", transactionsRoot = "0xt", proposalsHash = "0xpr",
                extraHash = "0xe", dao = "0x40b4d9a3ddc9e730", nonce = "0x0",
            )
            cache.put(header, "TESTNET")
            cache.put(header.copy(hash = "0xm"), "MAINNET")

            // What the Android HeaderCacheEntity round trip answers: the five
            // stored fields, empty strings for the rest.
            assertEquals(
                header.copy(parentHash = "", transactionsRoot = "", proposalsHash = "", extraHash = "", nonce = ""),
                cache.get("0xh"),
            )
            assertEquals(1234L, db.headerCache().getByBlockHash("0xh")?.cachedAt)
            assertEquals("TESTNET", db.headerCache().getByBlockHash("0xh")?.network)
            assertNull(cache.get("0xmissing"))

            cache.deleteByNetwork("TESTNET")
            assertNull(cache.get("0xh"))
            assertNotNull(cache.get("0xm"))

            cache.deleteAll()
            assertNull(cache.get("0xm"))
        } finally {
            db.close()
        }
    }
}

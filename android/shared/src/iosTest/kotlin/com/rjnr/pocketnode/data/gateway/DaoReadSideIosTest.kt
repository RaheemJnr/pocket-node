package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.DEPOSIT_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.FIXED_COMPENSATION
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.NOW_MS
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositBlockHash
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.json
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.walletScript
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.storage.PocketNodeCoreDatabase
import com.rjnr.pocketnode.data.storage.RoomKmpDaoCellStore
import com.rjnr.pocketnode.data.storage.RoomKmpHeaderCache
import com.rjnr.pocketnode.data.storage.RoomKmpPendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.RoomKmpPendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.createIosPocketNodeCoreDatabase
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
 * The shared DAO read side over the Room KMP stores, the binding iOS ships.
 *
 * The behaviour itself is covered on fakes by `DaoReadSideTest` in commonTest, which
 * runs on the JVM host too. This suite checks only what needs the real database: the
 * header and the write-through row land in the shared tables and read back.
 */
class DaoReadSideIosTest {

    private val path = NSTemporaryDirectory() + "m4-dao-read-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    private class ReadSide(val syncManager: DaoSyncManager, val reader: DaoDepositReader)

    private fun readSide(db: PocketNodeCoreDatabase, api: LightClientApi): ReadSide {
        val clock = { NOW_MS }
        val syncManager = DaoSyncManager(
            RoomKmpDaoCellStore(db.daoCells()),
            RoomKmpHeaderCache(db.headerCache(), clock),
            RoomKmpPendingDaoUnlockStore(db.pendingDaoUnlocks()),
            RoomKmpPendingDaoWithdrawStore(db.pendingDaoWithdraws()),
            NoopLogger,
            FakeChainCacheGate(),
            clock,
        )
        val resolver = DaoHeaderResolver(json, syncManager, api, NoopLogger)
        return ReadSide(syncManager, DaoDepositReader(json, resolver, api, NoopLogger, NoDaoRecovery, daoTestLedger(api), clock))
    }

    @Test
    fun `a deposit read persists its header in the shared header_cache table`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val api = ScriptedDaoLightClient(cellsPage = cellsJson(depositedCell()))
            val side = readSide(db, api)

            val deposit = side.reader.list(walletScript, currentEpoch = null, network = NetworkType.TESTNET).single()
            assertEquals(FIXED_COMPENSATION, deposit.compensation)

            val stored = assertNotNull(db.headerCache().getByBlockHash(depositBlockHash))
            assertEquals(DEPOSIT_DAO, stored.dao)
            assertEquals("TESTNET", stored.network)
            assertEquals(NOW_MS, stored.cachedAt)

            val headerReads = api.callsTo("getHeader").size
            side.reader.list(walletScript, currentEpoch = null, network = NetworkType.TESTNET)
            assertEquals(headerReads, api.callsTo("getHeader").size, "the second read answers from the table")
        } finally {
            db.close()
        }
    }

    @Test
    fun `the write-through row round trips through the shared dao_cells table`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val api = ScriptedDaoLightClient(cellsPage = cellsJson(depositedCell()))
            val side = readSide(db, api)
            val live = side.reader.list(walletScript, currentEpoch = null, network = NetworkType.TESTNET)

            side.syncManager.upsertDaoCells(live.map { it.toDaoCellRow("TESTNET", "w1", nowMs = 42L) })
            val row = side.syncManager.getActiveDeposits("TESTNET", "w1").single()
            assertEquals(row, db.daoCells().getByOutPoint(row.txHash, row.index))
            assertEquals(FIXED_COMPENSATION, row.compensation)

            side.syncManager.updateStatus(row.txHash, row.index, DaoCellStatus.COMPLETED.name)
            assertEquals(0, side.syncManager.getActiveDeposits("TESTNET", "w1").size)
            assertEquals(NOW_MS, db.daoCells().getByOutPoint(row.txHash, row.index)?.lastUpdatedAt)

            side.syncManager.clearAll()
            assertNull(db.headerCache().getByBlockHash(depositBlockHash))
            assertNull(db.daoCells().getByOutPoint(row.txHash, row.index))
        } finally {
            db.close()
        }
    }
}

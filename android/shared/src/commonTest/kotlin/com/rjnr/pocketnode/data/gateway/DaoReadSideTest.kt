package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.CAPACITY
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.DEPOSIT_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.FIXED_COMPENSATION
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.MaxWithdrawCall
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.NOW_MS
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.TIP_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.WITHDRAW_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.committedTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositBlockHash
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.headersByHash
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.json
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.walletScript
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawBlockHash
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawingCell
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.storage.DaoCellRow
import com.rjnr.pocketnode.data.storage.FakeDaoCellStore
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakePendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockRow
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawRow
import com.rjnr.pocketnode.data.gateway.models.JniCell
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared DAO read side on in-memory stores: [DaoSyncManager], [DaoHeaderResolver]
 * and [DaoDepositReader] over the fake stores and a scripted light client.
 *
 * Platform-neutral on purpose, so it runs on the JVM host (the suite Android CI runs)
 * as well as the simulator. The Room KMP specifics live in `DaoReadSideIosTest`.
 */
class DaoReadSideTest {

    private class Side(
        val daoCells: FakeDaoCellStore = FakeDaoCellStore(),
        val headers: FakeHeaderCache = FakeHeaderCache(),
        val unlocks: FakePendingDaoUnlockStore = FakePendingDaoUnlockStore(),
        val withdraws: FakePendingDaoWithdrawStore = FakePendingDaoWithdrawStore(),
    ) {
        val syncManager = DaoSyncManager(daoCells, headers, unlocks, withdraws, NoopLogger, FakeChainCacheGate()) { NOW_MS }

        fun resolver(api: LightClientApi) = DaoHeaderResolver(json, syncManager, api, NoopLogger)

        fun reader(api: LightClientApi) = DaoDepositReader(json, resolver(api), api, NoopLogger, NoDaoRecovery, daoTestLedger(api), clock = { NOW_MS })
    }

    // -- DaoDepositReader --------------------------------------------------------

    @Test
    fun `a deposited cell reads its compensation against the tip`() = runTest {
        val api = ScriptedDaoLightClient(cellsPage = cellsJson(depositedCell()))
        val side = Side()

        val deposit = side.reader(api).list(walletScript, currentEpoch = null, network = NetworkType.TESTNET).single()

        assertEquals(OutPoint(depositTx, "0x0"), deposit.outPoint)
        assertEquals(CAPACITY, deposit.capacity)
        assertEquals(DaoCellStatus.DEPOSITED, deposit.status)
        assertEquals(depositBlockHash, deposit.depositBlockHash)
        assertEquals(FIXED_COMPENSATION, deposit.compensation)
        assertEquals(
            listOf(MaxWithdrawCall(DEPOSIT_DAO, TIP_DAO, DaoConstants.DEPOSIT_OCCUPIED_SHANNONS)),
            api.maxWithdrawCalls,
        )
    }

    @Test
    fun `a withdrawing cell reads its compensation to the withdraw block`() = runTest {
        val api = ScriptedDaoLightClient(cellsPage = cellsJson(withdrawingCell()))
        val side = Side()

        val deposit = side.reader(api).list(walletScript, currentEpoch = null, network = NetworkType.TESTNET).single()

        assertEquals(FIXED_COMPENSATION, deposit.compensation)
        assertEquals(100L, deposit.depositBlockNumber)
        assertEquals(200L, deposit.withdrawBlockNumber)
        assertEquals(withdrawBlockHash, deposit.withdrawBlockHash)
        assertEquals(depositBlockHash, deposit.depositBlockHash)
        assertEquals(
            listOf(MaxWithdrawCall(DEPOSIT_DAO, WITHDRAW_DAO, DaoConstants.DEPOSIT_OCCUPIED_SHANNONS)),
            api.maxWithdrawCalls,
        )
    }

    @Test
    fun `a cached row is recomputed from cached headers alone`() = runTest {
        val api = ScriptedDaoLightClient(cellsPage = cellsJson(depositedCell()))
        val side = Side()
        val live = side.reader(api).list(walletScript, currentEpoch = null, network = NetworkType.TESTNET)
        side.syncManager.upsertDaoCells(live.map { it.toDaoCellRow("TESTNET", "w1", nowMs = 42L) })
        val row = side.syncManager.getActiveDeposits("TESTNET", "w1").single()

        val fresh = side.reader(api).recomputeCachedCompensation(row) { hash ->
            side.syncManager.getCachedHeader(hash)?.dao
        }

        assertEquals(FIXED_COMPENSATION, fresh)
    }

    // -- DaoHeaderResolver -------------------------------------------------------

    @Test
    fun `a header comes from the local light client and is cached for the next read`() = runTest {
        val api = ScriptedDaoLightClient(cellsPage = cellsJson())
        val side = Side()
        val resolver = side.resolver(api)

        val header = resolver.getOrFetchHeader(depositBlockHash, NetworkType.TESTNET)

        assertEquals(headersByHash.getValue(depositBlockHash), header)
        assertEquals(listOf(depositBlockHash), api.callsTo("getHeader").map { it.args.single() })
        assertEquals(0, api.callsTo("fetchHeader").size, "a local hit never asks the peers")
        assertEquals(listOf("TESTNET"), side.headers.writtenNetworks)

        assertEquals(DEPOSIT_DAO, resolver.getOrFetchHeader(depositBlockHash, NetworkType.TESTNET)?.dao)
        assertEquals(1, api.callsTo("getHeader").size, "the second read answers from the cache")
    }

    @Test
    fun `a header the node does not hold is fetched from peers and cached`() = runTest {
        val api = ScriptedDaoLightClient(
            cellsPage = cellsJson(),
            localHeaders = emptyMap(),
            peerHeaders = headersByHash,
        )
        val side = Side()

        val header = side.resolver(api).getOrFetchHeader(withdrawBlockHash, NetworkType.MAINNET)

        assertEquals(headersByHash.getValue(withdrawBlockHash), header)
        assertEquals(1, api.callsTo("getHeader").size)
        assertEquals(1, api.callsTo("fetchHeader").size)
        assertEquals(WITHDRAW_DAO, side.syncManager.getCachedHeader(withdrawBlockHash)?.dao)
        assertEquals(listOf("MAINNET"), side.headers.writtenNetworks)
    }

    @Test
    fun `a cached header whose network is unknown is refused and never accepted by omission`() = runTest {
        val side = Side()
        // Seeded straight into the map: no write recorded the network it belongs to.
        side.headers.headers[withdrawBlockHash] = headersByHash.getValue(withdrawBlockHash)

        assertNull(side.syncManager.getCachedHeader(withdrawBlockHash))

        side.syncManager.cacheHeader(headersByHash.getValue(withdrawBlockHash), "MAINNET")
        assertNotNull(side.syncManager.getCachedHeader(withdrawBlockHash), "a header written under a verified network reads back")
    }

    @Test
    fun `an unknown header is not cached`() = runTest {
        val api = ScriptedDaoLightClient(cellsPage = cellsJson(), localHeaders = emptyMap())
        val side = Side()

        assertNull(side.resolver(api).getOrFetchHeader(withdrawBlockHash, NetworkType.TESTNET))
        assertEquals(1, api.callsTo("fetchHeader").size, "not_found is not retried")
        assertTrue(side.headers.headers.isEmpty())
    }

    @Test
    fun `a block hash comes from the local transaction before the peers`() = runTest {
        val api = ScriptedDaoLightClient(cellsPage = cellsJson())

        assertEquals(depositBlockHash, Side().resolver(api).getBlockHashForCell(depositTx))
        assertEquals(0, api.callsTo("fetchTransaction").size)
    }

    @Test
    fun `a block hash falls back to a peer fetch`() = runTest {
        val api = ScriptedDaoLightClient(
            cellsPage = cellsJson(),
            localTransactions = emptyMap(),
            peerTransactions = mapOf(depositTx to committedTx(depositTx, depositBlockHash)),
        )

        assertEquals(depositBlockHash, Side().resolver(api).getBlockHashForCell(depositTx))
        assertEquals(1, api.callsTo("getTransaction").size)
        assertEquals(1, api.callsTo("fetchTransaction").size)
    }

    // -- DaoSyncManager ----------------------------------------------------------

    @Test
    fun `updateStatus stamps the row with the clock`() = runTest {
        val side = Side()
        side.syncManager.insertPendingDeposit("0xtx", 10_200_000_000L, "TESTNET", walletId = "w1")

        side.syncManager.updateStatus("0xtx", "0x0", DaoCellStatus.COMPLETED.name)

        val row = assertNotNull(side.syncManager.getByOutPoint("0xtx", "0x0"))
        assertEquals("COMPLETED", row.status)
        assertEquals(NOW_MS, row.lastUpdatedAt)
        assertEquals(0, side.syncManager.getActiveDeposits("TESTNET", "w1").size)
        assertEquals(1, side.syncManager.getCompletedDeposits("TESTNET", "w1").size)
    }

    @Test
    fun `insertPendingDeposit writes a DEPOSITING row stamped with the clock`() = runTest {
        val side = Side()

        side.syncManager.insertPendingDeposit("0xtx", 10_200_000_000L, "TESTNET", walletId = "w1")

        assertEquals(
            DaoCellRow(
                txHash = "0xtx", index = "0x0", capacity = 10_200_000_000L, status = "DEPOSITING",
                depositBlockNumber = 0L, depositBlockHash = "", depositEpochHex = null,
                withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
                compensation = 0L, unlockEpochHex = null, depositTimestamp = NOW_MS,
                network = "TESTNET", lastUpdatedAt = NOW_MS, walletId = "w1",
            ),
            side.syncManager.getByOutPoint("0xtx", "0x0"),
        )
    }

    @Test
    fun `the compensation-only write rewrites only an active row of the same wallet`() = runTest {
        val side = Side()
        side.syncManager.insertPendingDeposit("0xtx", 1L, "TESTNET", walletId = "w1")
        val row = assertNotNull(side.syncManager.getByOutPoint("0xtx", "0x0"))

        side.daoCells.updateCompensation(row.txHash, row.index, row.network, row.walletId, 77L)
        assertEquals(77L, side.syncManager.getByOutPoint("0xtx", "0x0")?.compensation)

        side.daoCells.updateCompensation(row.txHash, row.index, row.network, "w2", 88L)
        assertEquals(77L, side.syncManager.getByOutPoint("0xtx", "0x0")?.compensation)
    }

    @Test
    fun `clearForNetwork clears all four caches for that network only`() = runTest {
        val side = Side()
        side.syncManager.cacheHeader(headersByHash.getValue(depositBlockHash), "TESTNET")
        side.syncManager.cacheHeader(headersByHash.getValue(withdrawBlockHash), "MAINNET")
        side.syncManager.insertPendingDeposit("0xt", 1L, "TESTNET", walletId = "w1")
        side.syncManager.insertPendingDeposit("0xm", 1L, "MAINNET", walletId = "w1")
        side.unlocks.upsert(PendingDaoUnlockRow("0xa", "0x0", "0xu", "w1", "TESTNET", 1L))
        side.withdraws.upsert(PendingDaoWithdrawRow("0xb", "0x0", "0xw", "w1", "TESTNET", 1L))

        side.syncManager.clearForNetwork("TESTNET")

        assertNull(side.syncManager.getCachedHeader(depositBlockHash))
        assertNotNull(side.syncManager.getCachedHeader(withdrawBlockHash))
        assertNull(side.syncManager.getByOutPoint("0xt", "0x0"))
        assertNotNull(side.syncManager.getByOutPoint("0xm", "0x0"))
        assertTrue(side.unlocks.rows.isEmpty())
        assertTrue(side.withdraws.rows.isEmpty())

        side.syncManager.clearAll()
        assertNull(side.syncManager.getCachedHeader(withdrawBlockHash))
        assertNull(side.syncManager.getByOutPoint("0xm", "0x0"))
    }

    @Test
    fun `read failures degrade to empty answers`() = runTest {
        val side = Side()
        side.daoCells.failReads = true
        side.headers.failReads = true

        assertNull(side.syncManager.getCachedHeader(depositBlockHash))
        assertEquals(emptyList<DaoCellRow>(), side.syncManager.getActiveDeposits("TESTNET", "w1"))
        assertEquals(emptyList<DaoCellRow>(), side.syncManager.getCompletedDeposits("TESTNET", "w1"))
        assertNull(side.syncManager.getByOutPoint("0xtx", "0x0"))
    }

    @Test
    fun `a blank wallet id is rejected`() = runTest {
        val side = Side()
        assertFailsWith<IllegalArgumentException> { side.syncManager.getActiveDeposits("TESTNET", "") }
        assertFailsWith<IllegalArgumentException> { side.syncManager.getCompletedDeposits("TESTNET", "") }
        assertFailsWith<IllegalArgumentException> {
            side.syncManager.insertPendingDeposit("0xtx", 1L, "TESTNET", walletId = "")
        }
    }

    // -- DaoGateway read hardening: nothing is retired on an unknown read ----------

    private val depositKey = depositTx to "0x0"

    private fun pageOf(nextCursor: String?, vararg cells: JniCell): String =
        json.encodeToString(JniPagination(objects = cells.toList(), lastCursor = nextCursor))

    /**
     * A harness whose dao_cells already caches the deposit (one good refresh)
     * and whose withdraw marker for it is on file, with the write log cleared,
     * so a later failed read can be checked for zero writes.
     */
    private suspend fun TestScope.cachedDepositWithMarker(
        maxPages: Int = DaoDepositReader.MAX_PAGES,
    ): Triple<DaoSendHarness, FakeDaoCellStore, FakePendingDaoWithdrawStore> {
        val cells = FakeDaoCellStore()
        val withdraws = FakePendingDaoWithdrawStore()
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell()))
        val h = DaoSendHarness(api = api, daoCells = cells, withdraws = withdraws, maxPages = maxPages)
        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        assertEquals(DaoCellStatus.DEPOSITED.name, cells.rows[depositKey]?.status)
        withdraws.upsert(PendingDaoWithdrawRow(depositTx, "0x0", "0x" + "77".repeat(32), DaoSendFixture.WALLET, "TESTNET", 1L))
        cells.writes.clear()
        return Triple(h, cells, withdraws)
    }

    private fun assertNothingRetired(cells: FakeDaoCellStore, withdraws: FakePendingDaoWithdrawStore) {
        assertEquals(emptyList<String>(), cells.writes, "a failed or partial read writes nothing to dao_cells")
        assertEquals(DaoCellStatus.DEPOSITED.name, cells.rows[depositKey]?.status)
        assertEquals(1, withdraws.rows.size, "the withdraw marker is still on file")
    }

    @Test
    fun `an unreadable first cells page fails the refresh and retires nothing`() = runTest {
        val (h, cells, withdraws) = cachedDepositWithMarker()
        h.api.cellPages = mapOf(null to null)

        val result = h.gateway.getDaoDeposits(h.ctx(backgroundScope))

        assertTrue(result.exceptionOrNull() is DaoReadIncompleteException, "got ${result.exceptionOrNull()}")
        assertNothingRetired(cells, withdraws)
    }

    @Test
    fun `an unreadable later cells page fails the refresh and retires nothing`() = runTest {
        val (h, cells, withdraws) = cachedDepositWithMarker()
        h.api.cellPages = mapOf(null to pageOf("c1"), "c1" to null)

        val result = h.gateway.getDaoDeposits(h.ctx(backgroundScope))

        assertEquals("cells page 2 unreadable", result.exceptionOrNull()?.message)
        assertNothingRetired(cells, withdraws)
    }

    @Test
    fun `an unreadable transactions page mid-walk fails the refresh and retires nothing`() = runTest {
        val (h, cells, withdraws) = cachedDepositWithMarker()
        h.api.cellsOverride = cellsJson()
        h.api.transactionPages = mapOf(
            null to json.encodeToString(JniPagination<JniTxWithCell>(objects = emptyList(), lastCursor = "t1")),
            "t1" to null,
        )

        val result = h.gateway.getDaoDeposits(h.ctx(backgroundScope))

        assertEquals("transactions page 2 unreadable", result.exceptionOrNull()?.message)
        assertNothingRetired(cells, withdraws)
    }

    @Test
    fun `a walk cut short by the page cap lists absent rows as awaiting index and retires nothing`() = runTest {
        val (h, cells, withdraws) = cachedDepositWithMarker(maxPages = 1)
        // The first page is empty and says there is more; the cap stops there.
        h.api.cellPages = mapOf(null to pageOf("c1"), "c1" to cellsJson(depositedCell()))
        h.api.calls.clear()

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        val row = deposits.single { it.outPoint == OutPoint(depositTx, "0x0") }
        assertTrue(row.awaitingIndex)
        assertTrue(!row.outsideSyncWindow)
        assertEquals(1, h.api.callsTo("getCells").size, "the cap stopped the walk")
        assertNothingRetired(cells, withdraws)
    }

    @Test
    fun `scan reports an incomplete walk without throwing`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson())
        api.cellPages = mapOf(null to pageOf("c1", depositedCell()), "c1" to cellsJson())
        val side = Side()
        val reader = DaoDepositReader(json, side.resolver(api), api, NoopLogger, NoDaoRecovery, daoTestLedger(api), { NOW_MS }, maxPages = 1)

        val scan = reader.scan(walletScript, currentEpoch = null, network = NetworkType.TESTNET)

        assertEquals(false, scan.complete)
        assertEquals(1, scan.deposits.size, "what was read is still returned")
        api.cellPages = mapOf(null to cellsJson(depositedCell()))
        assertEquals(true, reader.scan(walletScript, currentEpoch = null, network = NetworkType.TESTNET).complete)
    }

    @Test
    fun `an unknown sync head keeps absent rows listed and a known head makes them outside-window`() = runTest {
        val (h, cells, withdraws) = cachedDepositWithMarker()
        withdraws.rows.clear()
        h.api.cellsOverride = cellsJson()
        h.syncHead = 0L

        val unknown = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        val held = unknown.single { it.outPoint == OutPoint(depositTx, "0x0") }
        assertTrue(held.awaitingIndex)
        assertTrue(!held.outsideSyncWindow)
        assertEquals(DaoCellStatus.DEPOSITED.name, cells.rows[depositKey]?.status, "not COMPLETED")
        assertTrue("updateStatus" !in cells.writes)

        h.syncHead = DaoSendFixture.SYNC_HEAD
        val known = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        val older = known.single { it.outPoint == OutPoint(depositTx, "0x0") }
        assertTrue(older.outsideSyncWindow)
        assertTrue(!older.awaitingIndex)
        val target = h.gateway.rescanForOlderDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        assertEquals(0L, target, "block 100 minus 100, clamped")
        assertEquals(listOf("0x0"), h.setScriptsCalls.single().blockNumbers)
    }

    @Test
    fun `a deep rescan rewind keeps deposits listed until the head reaches them again`() = runTest {
        val (h, cells, withdraws) = cachedDepositWithMarker()
        withdraws.rows.clear()
        // The rescan moved the head below the deposit's block, and the light
        // client has not re-indexed the cell yet.
        h.api.cellsOverride = cellsJson()
        h.syncHead = 50L

        val during = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        val held = during.single { it.outPoint == OutPoint(depositTx, "0x0") }
        assertTrue(held.awaitingIndex)
        assertEquals(0, during.count { it.outsideSyncWindow }, "no second deep-rescan prompt")
        assertTrue(during.none { it.status == DaoCellStatus.COMPLETED })
        assertEquals(DaoCellStatus.DEPOSITED.name, cells.rows[depositKey]?.status)

        // Re-indexed: the cell scans live again.
        h.api.cellsOverride = cellsJson(depositedCell())
        h.syncHead = DaoSendFixture.SYNC_HEAD
        val after = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        val live = after.single { it.outPoint == OutPoint(depositTx, "0x0") }
        assertEquals(DaoCellStatus.DEPOSITED, live.status)
        assertTrue(!live.awaitingIndex)
    }
}

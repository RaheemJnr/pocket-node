package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.json
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawingCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.KEY
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.NETWORK
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.WALLET
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.feeCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.unlockTx
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.send.SendContext
import com.rjnr.pocketnode.data.storage.DaoCellRow
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.FakeDaoCellStore
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockRow
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawRow
import com.rjnr.pocketnode.data.storage.TransactionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DaoFeed], the Swift-facing DAO surface, over the same harness the gateway
 * send suite uses: a real gateway, a real send pipeline and signer, fake stores.
 */
class DaoFeedTest {

    private val withdraws = FakePendingDaoWithdrawStore()
    private val unlocks = FakePendingDaoUnlockStore()
    private val transactions = FakeTransactionStore()
    private val cells = FakeDaoCellStore()
    private val broadcasts = FakePendingBroadcastStore()

    private val depositOutPoint = OutPoint(depositTx, "0x0")
    private val withdrawingOutPoint = OutPoint(withdrawTx, "0x0")

    private fun harness(api: BroadcastingDaoLightClient) = DaoSendHarness(
        api = api,
        withdraws = withdraws,
        unlocks = unlocks,
        transactions = transactions,
        daoCells = cells,
        pendingBroadcasts = broadcasts,
    )

    private fun feed(
        h: DaoSendHarness,
        daoCells: DaoCellStore = cells,
        transactionStore: TransactionStore = transactions,
        pendingBroadcasts: PendingBroadcastStore = broadcasts,
        queryContext: CoroutineContext = EmptyCoroutineContext,
    ) = DaoFeed(
        gateway = h.gateway,
        daoCells = daoCells,
        pendingDaoWithdraws = withdraws,
        pendingDaoUnlocks = unlocks,
        pendingBroadcasts = pendingBroadcasts,
        transactionStore = transactionStore,
        ledger = h.ledger,
        coordinator = h.coordinator,
        transactionBuilder = h.builder,
        json = json,
        chainCacheGate = h.chainCacheGate,
        // The read side's clock: it is what stamps a pending deposit's row.
        clock = Clock { DaoReadFixture.NOW_MS },
        queryContext = queryContext,
    )

    private fun target(scope: CoroutineScope, walletId: String = WALLET) = DaoTarget(
        sendContext = SendContext(
            network = NetworkType.TESTNET,
            walletId = walletId,
            activeScript = DaoSendFixture.script,
            isSyncing = { false },
            scope = scope,
        ),
        address = DaoSendFixture.address,
    )

    /** Make the ledger read the script's sync head as [head]. */
    private fun BroadcastingDaoLightClient.reportsHead(head: Long) {
        enqueue(
            "getScripts",
            json.encodeToString(
                listOf(JniScriptStatus(script = DaoSendFixture.script, blockNumber = "0x" + head.toString(16))),
            ),
        )
    }

    private fun reservation(txHash: String, vararg inputs: OutPoint, walletId: String = WALLET) =
        PendingBroadcastRecord(
            txHash = txHash,
            state = PendingBroadcastRecord.STATE_BROADCAST,
            reservedInputs = json.encodeToString(inputs.toList()),
            signedTxJson = "{}",
            walletId = walletId,
            network = NETWORK,
            submittedAtTipBlock = 0L,
            nullCount = 0,
            createdAt = 0L,
            lastCheckedAt = 0L,
        )

    // -- conflict ------------------------------------------------------------------

    @Test
    fun `an outpoint an active broadcast reserved is a conflict whatever its index spelling`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson()))
        val spent = OutPoint(depositTx, "0x1")
        broadcasts.seed(reservation("0x" + "99".repeat(32), spent))

        val conflict = assertNotNull(feed(h).conflict(target(backgroundScope), OutPoint(depositTx.uppercase().replace("0X", "0x"), "1")))

        assertEquals(DaoConflict.Kind.RESERVED, conflict.kind)
        assertEquals(DaoConflict.RESERVED_MESSAGE, conflict.message)
        assertNull(feed(h).conflict(target(backgroundScope, walletId = "another-wallet"), spent))
    }

    @Test
    fun `the markers and a retired row are conflicts with the gateway's own words`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson()))
        val f = feed(h)
        val t = target(backgroundScope)
        withdraws.upsert(PendingDaoWithdrawRow(depositTx, "0x0", "0x" + "77".repeat(32), WALLET, NETWORK, 1L))
        unlocks.upsert(PendingDaoUnlockRow(withdrawTx, "0x0", unlockTx, WALLET, NETWORK, 1L))
        val retired = "0x" + "ee".repeat(32)
        cells.upsert(cachedRow(retired, status = DaoCellStatus.COMPLETED))

        val withdraw = assertNotNull(f.conflict(t, depositOutPoint))
        val unlock = assertNotNull(f.conflict(t, withdrawingOutPoint))
        val done = assertNotNull(f.conflict(t, OutPoint(retired, "0x0")))

        assertEquals(DaoConflict.Kind.WITHDRAW_MARKER, withdraw.kind)
        assertEquals(DaoGateway.ALREADY_WITHDRAWING_MESSAGE, withdraw.message)
        assertEquals(DaoConflict.Kind.UNLOCK_MARKER, unlock.kind)
        assertEquals(DaoGateway.alreadyUnlockingMessage(unlockTx), unlock.message)
        assertEquals(DaoConflict.Kind.ALREADY_UNLOCKED, done.kind)
        assertEquals(DaoGateway.ALREADY_UNLOCKED_MESSAGE, done.message)
        assertNull(f.conflict(t, OutPoint("0x" + "12".repeat(32), "0x0")))
    }

    @Test
    fun `conflict fails closed when a store cannot be read`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson()))
        cells.failReads = true
        assertFailsWith<IllegalStateException> { feed(h).conflict(target(backgroundScope), depositOutPoint) }

        cells.failReads = false
        val failing = object : PendingBroadcastStore by broadcasts {
            override suspend fun getActive(walletId: String, network: String): List<PendingBroadcastRecord> =
                throw IllegalStateException("pending_broadcasts read failed")
        }
        assertFailsWith<IllegalStateException> {
            feed(h, pendingBroadcasts = failing).conflict(target(backgroundScope), depositOutPoint)
        }
        assertFailsWith<IllegalStateException> {
            feed(h, pendingBroadcasts = failing).snapshot(target(backgroundScope))
        }
    }

    // -- operations ----------------------------------------------------------------

    @Test
    fun `two concurrent withdraws of one outpoint broadcast exactly once`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        val f = feed(h)
        val t = target(backgroundScope)

        val first = async { runCatching { f.withdraw(t, depositOutPoint, KEY) } }
        val second = async { runCatching { f.withdraw(t, depositOutPoint, KEY) } }
        val results = listOf(first.await(), second.await())

        assertEquals(1, api.broadcasts.size)
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(DaoGateway.ALREADY_WITHDRAWING_MESSAGE, results.single { it.isFailure }.exceptionOrNull()?.message)
    }

    @Test
    fun `operations answer from the target and never ask for or zero a key`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        val key = KEY
        val t = target(backgroundScope, walletId = "pinned-wallet")

        val hash = feed(h).withdraw(t, depositOutPoint, key)

        // The marker is filed under the target's wallet, not the harness's.
        assertEquals("pinned-wallet", withdraws.rows.values.single().walletId)
        assertEquals(hash, withdraws.rows.values.single().withdrawTxHash)
        assertTrue(key.any { it != 0.toByte() }, "the caller owns the key; the feed must not zero it")
        assertTrue(h.issuedKeys.isEmpty(), "the gateway never asked a supplier for a key")
        assertTrue(broadcasts.byHash.containsKey(hash), "reserved in the shared broadcast table")
    }

    @Test
    fun `an unlock goes through with a blank public key`() = runTest {
        // The feed's WalletInfo carries no public key; the gateway reads only the script.
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)

        val hash = feed(h).unlock(target(backgroundScope), withdrawingOutPoint, KEY)

        assertEquals(hash, unlocks.rows.values.single().unlockTxHash)
        assertEquals(1, api.broadcasts.size)
    }

    @Test
    fun `an unlock refused by an in-lock conflict never broadcasts`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        broadcasts.seed(reservation("0x" + "98".repeat(32), withdrawingOutPoint))

        val error = assertFailsWith<Exception> { feed(h).unlock(target(backgroundScope), withdrawingOutPoint, KEY) }

        assertEquals(DaoConflict.RESERVED_MESSAGE, error.message)
        assertTrue(api.broadcasts.isEmpty())
    }

    // -- snapshot and local reads ------------------------------------------------------

    @Test
    fun `every call runs on the injected query context`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        val recordingCells = RecordingCells(cells)
        val recordingTx = RecordingTransactions(transactions)
        val recordingBroadcasts = RecordingBroadcasts(broadcasts)
        val f = feed(h, recordingCells, recordingTx, recordingBroadcasts, queryContext = QueryMarker())
        val t = target(backgroundScope)

        f.snapshot(t)
        f.localDeposits(t)
        f.conflict(t, depositOutPoint)
        f.transactionStatus("0x" + "01".repeat(32))

        val all = recordingCells.onQueryContext + recordingTx.onQueryContext + recordingBroadcasts.onQueryContext
        assertTrue(all.size >= 6, "every store read was observed: $all")
        assertTrue(all.all { it }, "a store was read off the query context: $all")
    }

    @Test
    fun `local deposits write nothing and leave out pending deposits`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson()))
        cells.upsert(cachedRow(depositTx))
        cells.upsert(cachedRow("0x" + "dd".repeat(32), status = DaoCellStatus.DEPOSITING))
        cells.writes.clear()

        val local = feed(h).localDeposits(target(backgroundScope))

        assertEquals(listOf(depositOutPoint), local.map { it.outPoint })
        assertEquals(emptyList<String>(), cells.writes)
        assertTrue(h.api.callsTo("getCells").isEmpty(), "no light-client read")
    }

    @Test
    fun `local deposits are empty until the cache is verified and the refresh fails closed`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson(depositedCell())))
        cells.upsert(cachedRow(depositTx))
        h.chainCacheGate.ready = { false }

        assertTrue(feed(h).localDeposits(target(backgroundScope)).isEmpty(), "cached claims wait for the handoff")
        assertTrue(h.gateway.getDaoDeposits(h.ctx(backgroundScope)).isFailure, "a refresh needs a verified cache")
        assertTrue(h.chainCacheGate.commits.isEmpty(), "nothing was committed")

        h.chainCacheGate.ready = { true }
        assertEquals(listOf(depositOutPoint), feed(h).localDeposits(target(backgroundScope)).map { it.outPoint })
    }

    @Test
    fun `saved deposits list this wallet records before verification marked unverified and write nothing`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson()))
        cells.upsert(cachedRow(depositTx))
        cells.upsert(cachedRow("0x" + "dd".repeat(32), status = DaoCellStatus.DEPOSITING))
        cells.upsert(cachedRow("0x" + "ee".repeat(32)).copy(walletId = "wallet-2"))
        cells.writes.clear()
        h.chainCacheGate.ready = { false }

        val saved = feed(h).savedDeposits(target(backgroundScope))

        assertEquals(listOf(depositOutPoint), saved.map { it.outPoint }, "this wallet only, no pending deposit")
        assertTrue(saved.all { it.savedUnverified })
        assertTrue(saved.none { it.outsideSyncWindow && it.awaitingIndex })
        assertTrue(feed(h).localDeposits(target(backgroundScope)).isEmpty(), "the decision read still waits for the gate")
        assertEquals(emptyList<String>(), cells.writes)
        assertTrue(h.api.callsTo("getCells").isEmpty(), "no light-client read")
        assertTrue(h.gateway.getDaoDeposits(h.ctx(backgroundScope)).isFailure, "the gate is not relaxed")
    }

    @Test
    fun `a verified refresh never marks a position saved-unverified`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell())))

        val snapshot = feed(h).snapshot(target(backgroundScope))

        assertTrue(snapshot.deposits.none { it.savedUnverified })
        assertTrue(feed(h).localDeposits(target(backgroundScope)).none { it.savedUnverified })
    }

    @Test
    fun `a refresh superseded by a close commits nothing`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell()))
        val h = harness(api)
        api.cellPagesHook = { h.chainCacheGate.close() }
        cells.writes.clear()

        assertTrue(h.gateway.getDaoDeposits(h.ctx(backgroundScope)).isFailure)
        assertEquals(emptyList<String>(), cells.writes, "no write-through from a superseded read")
    }

    @Test
    fun `a pending deposit outlives the feed and hides once its transaction fails`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(feeCell()))
        val h = harness(api)
        val t = target(backgroundScope)

        val hash = feed(h).deposit(t, 200_00000000L, KEY)

        // A new feed over the same stores: the banner comes from the database.
        val after = feed(h).snapshot(t)
        val pending = after.pendingDeposits.single()
        assertEquals(hash, pending.txHash)
        assertEquals(200_00000000L, pending.amountShannons)
        assertTrue(after.scanComplete)

        transactions.updateTransactionStatus(hash, "FAILED")
        assertTrue(feed(h).snapshot(t).pendingDeposits.isEmpty())
        assertEquals(DaoCellStatus.DEPOSITING.name, cells.rows[hash to "0x0"]?.status, "hidden, not deleted")
    }

    @Test
    fun `a snapshot lists the reserved outpoints of the wallet's active broadcasts`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson(depositedCell())))
        broadcasts.seed(reservation("0x" + "97".repeat(32), OutPoint(depositTx.uppercase().replace("0X", "0x"), "0x0")))

        val snapshot = feed(h).snapshot(target(backgroundScope))

        assertEquals(setOf(normalizedOutPointKey(depositTx, "0")), snapshot.reservedOutPointKeys)
    }

    // -- deep rescan -----------------------------------------------------------------

    @Test
    fun `the deep rescan rewinds through the coordinator for the target's network`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell()))
        val h = harness(api)
        val f = feed(h)
        val t = target(backgroundScope)
        api.reportsHead(DaoSendFixture.SYNC_HEAD)
        f.snapshot(t)
        // Now outside the window: the cell is no longer listed live.
        api.cellsOverride = cellsJson()
        f.snapshot(t)
        api.enqueueFlag("setScripts", true)

        val target = f.rescanForOlderDeposits(t)

        assertEquals(0L, target)
        val call = api.callsTo("setScripts").single()
        assertEquals(SyncCoordinator.CMD_SET_SCRIPTS_PARTIAL, call.args[1])
        // Not clamped to the current head: the rewind was allowed.
        val sent = json.decodeFromString<List<JniScriptStatus>>(call.args[0] as String)
        assertEquals(listOf("0x0"), sent.map { it.blockNumber })
        assertEquals(0L, h.progressStore.rows[WALLET to NETWORK]?.lightStartBlockNumber)
    }

    // -- helpers -----------------------------------------------------------------------

    private fun cachedRow(txHash: String, status: DaoCellStatus = DaoCellStatus.DEPOSITED) = DaoCellRow(
        txHash = txHash, index = "0x0", capacity = DaoReadFixture.CAPACITY, status = status.name,
        depositBlockNumber = 100L, depositBlockHash = "", depositEpochHex = null,
        withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
        compensation = 0L, unlockEpochHex = null, depositTimestamp = DaoReadFixture.NOW_MS,
        network = NETWORK, lastUpdatedAt = 0L, walletId = WALLET,
    )

    private class QueryMarker : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<QueryMarker>
    }

    private class RecordingCells(private val inner: DaoCellStore) : DaoCellStore by inner {
        val onQueryContext = mutableListOf<Boolean>()

        override suspend fun getActiveByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> {
            onQueryContext += currentCoroutineContext()[QueryMarker] != null
            return inner.getActiveByWalletAndNetwork(walletId, network)
        }

        override suspend fun getCompletedByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> {
            onQueryContext += currentCoroutineContext()[QueryMarker] != null
            return inner.getCompletedByWalletAndNetwork(walletId, network)
        }
    }

    private class RecordingTransactions(private val inner: TransactionStore) : TransactionStore by inner {
        val onQueryContext = mutableListOf<Boolean>()

        override suspend fun getStatus(txHash: String): String? {
            onQueryContext += currentCoroutineContext()[QueryMarker] != null
            return inner.getStatus(txHash)
        }
    }

    private class RecordingBroadcasts(private val inner: PendingBroadcastStore) : PendingBroadcastStore by inner {
        val onQueryContext = mutableListOf<Boolean>()

        override suspend fun getActive(walletId: String, network: String): List<PendingBroadcastRecord> {
            onQueryContext += currentCoroutineContext()[QueryMarker] != null
            return inner.getActive(walletId, network)
        }
    }
}

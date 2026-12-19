package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.DaoReadFixture.CAPACITY
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.DEPOSIT_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.FIXED_COMPENSATION
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.MaxWithdrawCall
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.WITHDRAW_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawingCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.DEPOSIT_EPOCH
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.GATEWAY_NOW_MS
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.KEY
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.NETWORK
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.WALLET
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.WITHDRAW_EPOCH
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.feeCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.unlockTx
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.storage.FakeDaoCellStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockRow
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawRow
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared DAO send side on in-memory stores: deposit, phase-1 withdraw and
 * phase-2 unlock through [DaoGateway], a real [com.rjnr.pocketnode.data.send.SendPipeline]
 * and a real signer, over a scripted light client.
 *
 * What these pin is the pending-marker bookkeeping and the unlock claim, which are
 * the parts that must not drift when the code moves: which operation writes which
 * marker and with what time, when a second unlock of the same cell is refused, when
 * a marker is retired against when the position is handed back, and that the two
 * DAO calculations get exactly the figures the gateway read.
 *
 * Platform-neutral on purpose, so it runs on the JVM host (the suite Android CI
 * runs) as well as the simulator. The Room KMP round trip lives in `DaoSendIosTest`.
 */
class DaoGatewaySendTest {

    private val withdraws = FakePendingDaoWithdrawStore()
    private val unlocks = FakePendingDaoUnlockStore()
    private val transactions = FakeTransactionStore()
    private val daoCells = FakeDaoCellStore()

    private fun harness(api: BroadcastingDaoLightClient) = DaoSendHarness(
        api = api,
        withdraws = withdraws,
        unlocks = unlocks,
        transactions = transactions,
        daoCells = daoCells,
    )

    private val depositOutPoint = OutPoint(depositTx, "0x0")
    private val withdrawingOutPoint = OutPoint(withdrawTx, "0x0")

    // -- deposit -------------------------------------------------------------------

    @Test
    fun `a deposit broadcasts and writes nothing to either pending table`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(feeCell()))
        val h = harness(api)

        val hash = h.gateway.depositToDao(h.ctx(backgroundScope), 200_00000000L).getOrThrow()

        assertEquals(1, api.broadcasts.size)
        assertTrue(withdraws.rows.isEmpty(), "a deposit is not a withdraw")
        assertTrue(unlocks.rows.isEmpty(), "a deposit is not an unlock")
        // It is tracked as a DEPOSITING dao_cells row instead.
        val row = assertNotNull(daoCells.rows[hash to "0x0"])
        assertEquals(DaoCellStatus.DEPOSITING.name, row.status)
        assertTrue(h.issuedKeys.single().all { it == 0.toByte() }, "the signing key is zeroed after use")
    }

    // -- phase-1 withdraw ------------------------------------------------------------

    @Test
    fun `a withdraw writes one pending-withdraw marker stamped with the gateway clock`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)

        val hash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()

        assertEquals(1, api.broadcasts.size)
        assertEquals(
            PendingDaoWithdrawRow(
                depositTxHash = depositTx,
                depositIndex = "0x0",
                withdrawTxHash = hash,
                walletId = WALLET,
                network = NETWORK,
                createdAt = GATEWAY_NOW_MS,
            ),
            withdraws.rows.values.single(),
        )
        assertTrue(unlocks.rows.isEmpty())
        assertEquals(listOf(depositOutPoint), h.gateway.getInFlightWithdrawOutPoints(h.ctx(backgroundScope)))
    }

    @Test
    fun `an in-flight withdraw paints its deposit WITHDRAWING and keeps the marker`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertEquals(DaoCellStatus.WITHDRAWING, deposits.single { it.outPoint == depositOutPoint }.status)
        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `a withdraw whose transaction failed is cleared and the deposit is offered again`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        val hash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()
        transactions.updateTransactionStatus(hash, "FAILED")

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertEquals(DaoCellStatus.DEPOSITED, deposits.single { it.outPoint == depositOutPoint }.status)
        assertTrue(withdraws.rows.isEmpty())
    }

    @Test
    fun `a withdraw marker whose deposit a live withdrawing cell consumed is retired as confirmed`() = runTest {
        // No prior scan, so no cached deposit row can resurface it: the live
        // list holds only the withdrawing cell the withdraw created, and that
        // cell's phase-1 transaction spent the deposit.
        val api = BroadcastingDaoLightClient(
            cellsJson(withdrawingCell()),
            localTransactions = DaoReadFixture.localTransactionsWithConsumingWithdraw,
        )
        val h = harness(api)
        val withdrawHash = "0x" + "77".repeat(32)
        withdraws.upsert(
            PendingDaoWithdrawRow(depositTx, "0x0", withdrawHash, WALLET, NETWORK, createdAt = GATEWAY_NOW_MS),
        )
        transactions.statuses[withdrawHash] = "PENDING"

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertTrue(withdraws.rows.isEmpty())
        assertTrue(deposits.none { it.status == DaoCellStatus.WITHDRAWING })
        assertTrue(h.gateway.getInFlightWithdrawOutPoints(h.ctx(backgroundScope)).isEmpty())
    }

    @Test
    fun `a withdraw marker whose deposit is merely absent is kept`() = runTest {
        // Absent with nothing to say why: no live withdrawing cell consumed
        // it and the transaction is still pending. That is also what a short
        // or rewound read looks like, so the marker must stay.
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        val withdrawHash = "0x" + "77".repeat(32)
        withdraws.upsert(
            PendingDaoWithdrawRow(depositTx, "0x0", withdrawHash, WALLET, NETWORK, createdAt = GATEWAY_NOW_MS),
        )
        transactions.statuses[withdrawHash] = "PENDING"

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertEquals(1, withdraws.rows.size)
        assertTrue(deposits.none { it.status == DaoCellStatus.WITHDRAWING }, "nothing listed to paint")
        assertEquals(listOf(depositOutPoint), h.gateway.getInFlightWithdrawOutPoints(h.ctx(backgroundScope)))
    }

    @Test
    fun `a withdraw is retired as confirmed once its transaction confirms`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        val hash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()
        // The deposit is spent and, with no cached row behind it, gone entirely.
        daoCells.rows.clear()
        api.cellsOverride = cellsJson(feeCell())
        transactions.updateTransactionStatus(hash, "CONFIRMED")
        // A CONFIRMED status is inclusion only with the block it landed in.
        transactions.inclusions[hash] = includedIn(hash)

        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertTrue(withdraws.rows.isEmpty())
        assertTrue(h.gateway.getInFlightWithdrawOutPoints(h.ctx(backgroundScope)).isEmpty())
    }

    @Test
    fun `a withdraw whose deposit vanished while its transaction is pending keeps its marker`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()
        daoCells.rows.clear()
        api.cellsOverride = cellsJson(feeCell())

        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertEquals(1, withdraws.rows.size)
    }

    // -- withdraw guards -----------------------------------------------------------

    @Test
    fun `a second withdraw of a deposit already withdrawing is refused before any broadcast`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = harness(api)
        h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()

        val second = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY)

        assertEquals(DaoGateway.ALREADY_WITHDRAWING_MESSAGE, second.exceptionOrNull()?.message)
        assertEquals(1, api.broadcasts.size, "no second transaction may be built")
    }

    @Test
    fun `a withdraw of a withdrawing cell is refused`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell(), feeCell()))
        val h = harness(api)

        val result = h.gateway.withdrawFromDao(h.ctx(backgroundScope), withdrawingOutPoint, KEY)

        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.startsWith("Deposit is not withdrawable (status: "), message)
        assertTrue(api.broadcasts.isEmpty())
    }

    @Test
    fun `withdraw and unlock refuse a deposit still awaiting the index`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), withdrawingCell(), feeCell()))
        val h = harness(api)
        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        // A rewind below both cells' blocks; neither is re-indexed yet.
        api.cellsOverride = cellsJson(feeCell())
        h.syncHead = 50L

        val listed = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        assertTrue(listed.single { it.outPoint == depositOutPoint }.awaitingIndex)
        assertTrue(listed.single { it.outPoint == withdrawingOutPoint }.awaitingIndex)

        val withdraw = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY)
        val unlock = h.gateway.unlockDao(h.ctx(backgroundScope), withdrawingOutPoint, KEY)

        assertEquals(DaoGateway.AWAITING_INDEX_MESSAGE, withdraw.exceptionOrNull()?.message)
        assertEquals(DaoGateway.AWAITING_INDEX_MESSAGE, unlock.exceptionOrNull()?.message)
        assertTrue(api.broadcasts.isEmpty())
    }

    @Test
    fun `a withdraw whose marker cannot be written still reports the broadcast`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell()))
        val h = DaoSendHarness(api = api, withdraws = FailingWithdrawMarkers(), transactions = transactions)

        val result = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY)

        assertEquals(1, api.broadcasts.size)
        assertEquals(transactions.pendingInserts.single().txHash, result.getOrNull())
    }

    @Test
    fun `the ctx withdraw zeroes the signing key it was handed`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell())))

        h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint).getOrThrow()

        assertTrue(h.issuedKeys.single().all { it == 0.toByte() })
    }

    // -- phase-2 unlock ----------------------------------------------------------------

    @Test
    fun `an unlock writes one pending-unlock marker and nothing else`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)

        val hash = h.gateway.unlockDao(h.ctx(backgroundScope), withdrawingOutPoint, KEY).getOrThrow()

        assertEquals(1, api.broadcasts.size)
        assertEquals(
            PendingDaoUnlockRow(
                withdrawingTxHash = withdrawTx,
                withdrawingIndex = "0x0",
                unlockTxHash = hash,
                walletId = WALLET,
                network = NETWORK,
                createdAt = GATEWAY_NOW_MS,
            ),
            unlocks.rows.values.single(),
        )
        assertTrue(withdraws.rows.isEmpty())
    }

    @Test
    fun `the unlock hands the bridge exactly the headers and capacity it read`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        val ctx = h.ctx(backgroundScope)
        // The deposit list makes the same two calls with the same arguments, so
        // measure what one refresh costs and require the unlock to add exactly
        // one more of each: the gateway's own, which a gateway that stopped
        // asking the bridge would not make.
        h.gateway.getDaoDeposits(ctx).getOrThrow()
        val maxBefore = api.maxWithdrawCalls.size
        val epochBefore = api.callsTo("calculateUnlockEpoch").size
        h.gateway.getDaoDeposits(ctx).getOrThrow()
        val maxPerRefresh = api.maxWithdrawCalls.size - maxBefore
        val epochPerRefresh = api.callsTo("calculateUnlockEpoch").size - epochBefore
        val maxStart = api.maxWithdrawCalls.size
        val epochStart = api.callsTo("calculateUnlockEpoch").size

        h.gateway.unlockDao(ctx, withdrawingOutPoint, KEY).getOrThrow()

        assertEquals(maxPerRefresh + 1, api.maxWithdrawCalls.size - maxStart, "the gateway asks the bridge itself")
        assertEquals(epochPerRefresh + 1, api.callsTo("calculateUnlockEpoch").size - epochStart)
        // The gateway's own calls come after the deposit list's: the last of each.
        assertEquals(CAPACITY, api.maxWithdrawCapacities.last())
        assertEquals(
            MaxWithdrawCall(DEPOSIT_DAO, WITHDRAW_DAO, DaoConstants.DEPOSIT_OCCUPIED_SHANNONS),
            api.maxWithdrawCalls.last(),
        )
        assertEquals(
            listOf<Any?>(DEPOSIT_EPOCH, WITHDRAW_EPOCH),
            api.callsTo("calculateUnlockEpoch").last().args,
        )
        val tx = api.broadcasts.single()
        // The since the bridge answered, unchanged.
        assertEquals("0x20000000000000", tx.cellInputs.single().since)
        // Output plus the recorded fee is the max-withdraw the bridge answered for
        // THIS deposit's capacity: deposit plus the fixed compensation.
        val outputs = tx.cellOutputs.sumOf { it.capacity.removePrefix("0x").toLong(16) }
        val fee = assertNotNull(transactions.pendingInserts.single().feeShannons)
        assertEquals(CAPACITY + FIXED_COMPENSATION, outputs + fee)
    }

    @Test
    fun `a second unlock of the same cell while the first is pending is refused`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        val first = h.gateway.unlockDao(h.ctx(backgroundScope), withdrawingOutPoint, KEY).getOrThrow()

        val second = h.gateway.unlockDao(h.ctx(backgroundScope), withdrawingOutPoint, KEY)

        assertEquals(
            DaoGateway.alreadyUnlockingMessage(first),
            second.exceptionOrNull()?.message,
        )
        assertEquals(1, api.broadcasts.size, "no second transaction may be built")
        assertEquals(1, unlocks.rows.size)

        val preflight = h.gateway.unlockPreflight(h.ctx(backgroundScope), withdrawingOutPoint)
        assertEquals(DaoGateway.alreadyUnlockingMessage(first), preflight.exceptionOrNull()?.message)
    }

    @Test
    fun `an unlock whose marker cannot be written still reports the broadcast`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = DaoSendHarness(api = api, unlocks = FailingUnlockMarkers(), transactions = transactions)

        val result = h.gateway.unlockDao(h.ctx(backgroundScope), withdrawingOutPoint, KEY)

        assertEquals(1, api.broadcasts.size)
        assertEquals(transactions.pendingInserts.single().txHash, result.getOrNull())
    }

    @Test
    fun `the ctx unlock zeroes the signing key it was handed`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson(withdrawingCell())))

        h.gateway.unlockDao(h.ctx(backgroundScope), withdrawingOutPoint).getOrThrow()

        assertTrue(h.issuedKeys.single().all { it == 0.toByte() })
    }

    @Test
    fun `preflight lets an unclaimed position through`() = runTest {
        val h = harness(BroadcastingDaoLightClient(cellsJson(withdrawingCell())))

        assertTrue(h.gateway.unlockPreflight(h.ctx(backgroundScope), withdrawingOutPoint).isSuccess)
    }

    // -- unlock marker resolution --------------------------------------------------------

    /**
     * Cache the withdrawing row with a live scan, file an aged marker for it, then
     * refresh with the cell gone and [chain] answering for the unlock transaction.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.resolveAgedMarker(
        ageMs: Long = DAO_UNLOCK_MARKER_GRACE_MS + 1,
        chain: suspend (String) -> Result<TransactionStatusResponse>,
    ): Pair<DaoSendHarness, List<com.rjnr.pocketnode.data.gateway.models.DaoDeposit>> {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        assertEquals(DaoCellStatus.UNLOCKABLE.name, daoCells.rows[withdrawTx to "0x0"]?.status)
        unlocks.upsert(
            PendingDaoUnlockRow(
                withdrawingTxHash = withdrawTx,
                withdrawingIndex = "0x0",
                unlockTxHash = unlockTx,
                walletId = WALLET,
                network = NETWORK,
                createdAt = GATEWAY_NOW_MS - ageMs,
            )
        )
        api.cellsOverride = cellsJson()
        h.chainStatus = chain

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        assertEquals(listOf(unlockTx), h.chainQueries, "an aged, unscored marker is taken to the chain")
        return h to deposits
    }

    private fun status(value: String) = TransactionStatusResponse(txHash = unlockTx, status = value, confirmations = 0)

    @Test
    fun `a marker is retired only when the chain says the unlock committed`() = runTest {
        val (_, deposits) = resolveAgedMarker { Result.success(status("committed")) }

        assertEquals(DaoCellStatus.COMPLETED.name, daoCells.rows[withdrawTx to "0x0"]?.status)
        assertTrue(unlocks.rows.isEmpty())
        assertTrue(deposits.none { it.outPoint == withdrawingOutPoint })
    }

    @Test
    fun `a marker aged exactly the grace period is taken to the chain`() = runTest {
        val (_, deposits) = resolveAgedMarker(ageMs = DAO_UNLOCK_MARKER_GRACE_MS) {
            Result.success(status("committed"))
        }

        assertEquals(DaoCellStatus.COMPLETED.name, daoCells.rows[withdrawTx to "0x0"]?.status)
        assertTrue(deposits.none { it.outPoint == withdrawingOutPoint })
    }

    @Test
    fun `a marker the chain cannot answer for is kept and never retired`() = runTest {
        val (_, deposits) = resolveAgedMarker { Result.failure(Exception("node unavailable")) }

        assertKept(deposits)
    }

    @Test
    fun `a marker whose status lookup throws is kept and never retired`() = runTest {
        val (_, deposits) = resolveAgedMarker { throw IllegalStateException("bridge unreachable") }

        assertKept(deposits)
    }

    @Test
    fun `a marker the chain rejected is restored and never retired`() = runTest {
        val (_, deposits) = resolveAgedMarker { Result.success(status("rejected")) }

        assertRestored(deposits)
    }

    @Test
    fun `a marker whose status the chain reports as unknown is kept and never retired`() = runTest {
        val (_, deposits) = resolveAgedMarker { Result.success(status("unknown")) }

        assertKept(deposits)
    }

    /**
     * No answer is not evidence either way (public main's verification-epoch
     * rule): the marker stays, the position keeps reading "Confirming", and
     * nothing is retired or handed back.
     */
    private fun assertKept(deposits: List<com.rjnr.pocketnode.data.gateway.models.DaoDeposit>) {
        assertEquals(DaoCellStatus.UNLOCKABLE.name, daoCells.rows[withdrawTx to "0x0"]?.status)
        assertEquals(1, unlocks.rows.size, "an unavailable node is not evidence to erase the marker")
        assertEquals(DaoCellStatus.UNLOCKING, deposits.single { it.outPoint == withdrawingOutPoint }.status)
    }

    /** A cached row with a verified block association, indexed after the handoff. */
    private fun includedIn(hash: String) = com.rjnr.pocketnode.data.storage.CachedInclusion(
        status = "CONFIRMED", confirmations = 3, blockHash = "0x" + "b7".repeat(32),
        blockNumber = "0x12c", network = NETWORK,
    )

    private fun assertRestored(deposits: List<com.rjnr.pocketnode.data.gateway.models.DaoDeposit>) {
        assertEquals(DaoCellStatus.UNLOCKABLE.name, daoCells.rows[withdrawTx to "0x0"]?.status)
        assertTrue(unlocks.rows.isEmpty(), "the position is handed back, so the marker goes")
        val restored = deposits.single { it.outPoint == withdrawingOutPoint }
        assertTrue(restored.outsideSyncWindow, "the cached row is the only record of it, outside the window")
    }

    @Test
    fun `a young marker is held in flight and never taken to the chain`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        unlocks.upsert(
            PendingDaoUnlockRow(withdrawTx, "0x0", unlockTx, WALLET, NETWORK, createdAt = GATEWAY_NOW_MS),
        )
        api.cellsOverride = cellsJson()

        val deposits = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertTrue(h.chainQueries.isEmpty())
        assertEquals(DaoCellStatus.UNLOCKING, deposits.single { it.outPoint == withdrawingOutPoint }.status)
        assertEquals(1, unlocks.rows.size)
        assertEquals(DaoCellStatus.UNLOCKABLE.name, daoCells.rows[withdrawTx to "0x0"]?.status)
    }

    @Test
    fun `a locally confirmed unlock retires its marker without asking the chain`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
        unlocks.upsert(
            PendingDaoUnlockRow(withdrawTx, "0x0", unlockTx, WALLET, NETWORK, createdAt = GATEWAY_NOW_MS),
        )
        transactions.statuses[unlockTx] = "CONFIRMED"
        transactions.inclusions[unlockTx] = includedIn(unlockTx)
        api.cellsOverride = cellsJson()

        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

        assertTrue(h.chainQueries.isEmpty())
        assertTrue(unlocks.rows.isEmpty())
        assertEquals(DaoCellStatus.COMPLETED.name, daoCells.rows[withdrawTx to "0x0"]?.status)
    }

    // -- cancellation --------------------------------------------------------------------

    @Test
    fun `a cancelled deposit read is rethrown and not folded into a failed result`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(depositedCell()))
        val h = harness(api)
        api.cancelCellReads = true

        assertFailsWith<CancellationException> {
            h.gateway.getDaoDeposits(h.ctx(backgroundScope))
        }
    }
}

/** A pending-withdraw table whose marker write fails after the broadcast. */
private class FailingWithdrawMarkers(
    private val inner: FakePendingDaoWithdrawStore = FakePendingDaoWithdrawStore(),
) : PendingDaoWithdrawStore by inner {
    override suspend fun upsert(row: PendingDaoWithdrawRow) = throw IllegalStateException("disk full")
}

/** A pending-unlock table whose marker write fails after the broadcast. */
private class FailingUnlockMarkers(
    private val inner: FakePendingDaoUnlockStore = FakePendingDaoUnlockStore(),
) : PendingDaoUnlockStore by inner {
    override suspend fun upsert(row: PendingDaoUnlockRow) = throw IllegalStateException("disk full")
}

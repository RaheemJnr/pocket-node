package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawingCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.GATEWAY_NOW_MS
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.KEY
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.NETWORK
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.WALLET
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.feeCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.unlockTx
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.storage.FakeDaoCellStore
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockRow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A DAO withdraw or unlock whose transaction left the pool hands its position
 * back, DAO-locally: the marker goes, the Activity row is never rewritten, and
 * nothing is handed back without every one of the conditions in
 * [daoDroppedTxHandback]. The evidence is counted per node run, after the
 * light client has synced past the broadcast.
 */
class DaoHandbackTest {

    private val withdraws = FakePendingDaoWithdrawStore()
    private val unlocks = FakePendingDaoUnlockStore()
    private val transactions = FakeTransactionStore()
    private val daoCells = FakeDaoCellStore()
    private val broadcasts = FakePendingBroadcastStore()
    private val hooked = HookedBroadcasts(broadcasts)
    private var now = GATEWAY_NOW_MS

    private val depositOutPoint = OutPoint(depositTx, "0x0")
    private val withdrawingOutPoint = OutPoint(withdrawTx, "0x0")

    /** The broadcast's submit tip in every test unless it says otherwise: well behind the fixture's sync head. */
    private val submitTip = DaoSendFixture.SYNC_HEAD - 5_000L

    /**
     * Passes every call through; once [armed], the SECOND `getActive` after arming
     * runs [onSecond] first. The first is the handback decision's read, the second
     * is the gated commit's re-check, so [onSecond] plays the watchdog moving the
     * row between the two.
     */
    private class HookedBroadcasts(private val inner: FakePendingBroadcastStore) : PendingBroadcastStore by inner {
        var armed = false
        var onSecond: suspend () -> Unit = {}
        private var calls = 0

        override suspend fun getActive(walletId: String, network: String): List<PendingBroadcastRecord> {
            if (armed) {
                calls += 1
                if (calls == 2) onSecond()
            }
            return inner.getActive(walletId, network)
        }

        fun arm(action: suspend () -> Unit) {
            calls = 0
            onSecond = action
            armed = true
        }
    }

    private fun harness(api: BroadcastingDaoLightClient) = DaoSendHarness(
        api = api,
        withdraws = withdraws,
        unlocks = unlocks,
        transactions = transactions,
        daoCells = daoCells,
        pendingBroadcasts = hooked,
        clock = Clock { now },
    )

    private fun unknown(hash: String) = Result.success(TransactionStatusResponse(txHash = hash, status = "unknown"))

    private fun answering(status: String): suspend (String) -> Result<TransactionStatusResponse> =
        { hash -> Result.success(TransactionStatusResponse(txHash = hash, status = status)) }

    private val notFound: suspend (String) -> Result<TransactionStatusResponse> = { unknown(it) }

    private fun editRow(hash: String, edit: (PendingBroadcastRecord) -> PendingBroadcastRecord) {
        val row = assertNotNull(broadcasts.byHash[hash], "the send pipeline files a watchdog row")
        broadcasts.byHash[hash] = edit(row)
    }

    /** A withdraw broadcast at the start of the test, then [ageMs] later with the node answering [chain]. */
    private suspend fun TestScope.droppedWithdraw(
        ageMs: Long = DAO_HANDBACK_MIN_AGE_MS,
        tip: Long = submitTip,
        chain: suspend (String) -> Result<TransactionStatusResponse> = notFound,
        cells: String = cellsJson(depositedCell(), feeCell()),
        localTransactions: Map<String, String> = DaoReadFixture.localTransactions,
    ): Triple<DaoSendHarness, BroadcastingDaoLightClient, String> {
        val api = BroadcastingDaoLightClient(cells, localTransactions = localTransactions)
        val h = harness(api)
        val hash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()
        editRow(hash) { it.copy(submittedAtTipBlock = tip) }
        now += ageMs
        h.chainStatus = chain
        return Triple(h, api, hash)
    }

    private suspend fun TestScope.refresh(h: DaoSendHarness): List<DaoDeposit> =
        h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()

    private suspend fun TestScope.refreshWithdraw(h: DaoSendHarness): DaoDeposit =
        refresh(h).single { it.outPoint == depositOutPoint }

    /** [times] refreshes; the position as the last one listed it. */
    private suspend fun TestScope.refreshTimes(h: DaoSendHarness, times: Int): DaoDeposit {
        var last: DaoDeposit? = null
        repeat(times) { last = refreshWithdraw(h) }
        return assertNotNull(last)
    }

    private val needed = DAO_HANDBACK_MIN_NOT_FOUND

    // -- withdraw ------------------------------------------------------------------

    @Test
    fun `a withdraw the node no longer knows is handed back after the age and enough answers in this run`() = runTest {
        val (h, _, hash) = droppedWithdraw()

        val before = refreshTimes(h, needed - 1)
        assertEquals(DaoCellStatus.WITHDRAWING, before.status, "one answer short")
        val deposit = refreshWithdraw(h)

        assertEquals(DaoCellStatus.DEPOSITED, deposit.status)
        assertTrue(deposit.earlierTxNotConfirmed, "the position says the earlier transaction was not confirmed")
        assertTrue(withdraws.rows.isEmpty(), "the marker is gone")
        assertEquals("PENDING", transactions.statuses[hash], "the Activity row is never rewritten")
        assertTrue(transactions.statusWrites.none { it.first == hash && it.second == "FAILED" })
        assertTrue(broadcasts.byHash[hash] == null, "the dropped transaction's fee-cell reservation is released")
    }

    @Test
    fun `a withdraw is refused before the handback and allowed after it`() = runTest {
        val (h, api, _) = droppedWithdraw()
        // needed - 2 refreshes, then the refused attempt's own refresh is answer number needed - 1.
        refreshTimes(h, needed - 2)
        val before = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY)
        assertEquals(DaoGateway.ALREADY_WITHDRAWING_MESSAGE, before.exceptionOrNull()?.message)
        assertEquals(1, api.broadcasts.size)

        assertEquals(DaoCellStatus.DEPOSITED, refreshWithdraw(h).status, "the Nth answer hands it back")
        val retry = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY)

        assertTrue(retry.isSuccess, "withdraw after the handback: ${retry.exceptionOrNull()}")
        assertEquals(2, api.broadcasts.size, "the retry is a second transaction on the same deposit")
        assertEquals(1, withdraws.rows.size)
        val after = refreshWithdraw(h)
        assertEquals(DaoCellStatus.WITHDRAWING, after.status)
        assertFalse(after.earlierTxNotConfirmed, "the line goes once the position is withdrawing again")
    }

    @Test
    fun `an answer count carried over from before this run does not count`() = runTest {
        val (h, _, hash) = droppedWithdraw()
        editRow(hash) { it.copy(nullCount = 99) }

        val deposit = refreshWithdraw(h)

        assertEquals(DaoCellStatus.WITHDRAWING, deposit.status, "a persisted count is not this run's evidence")
        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `no handback under the age however many answers there are`() = runTest {
        val (h, _, _) = droppedWithdraw(ageMs = DAO_HANDBACK_MIN_AGE_MS - 1)

        val deposit = refreshTimes(h, needed + 2)

        assertEquals(DaoCellStatus.WITHDRAWING, deposit.status)
        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `an exception resets the run count`() = runTest {
        val (h, _, _) = droppedWithdraw()
        refreshTimes(h, needed - 1)
        h.chainStatus = { throw IllegalStateException("bridge unreachable") }
        assertEquals(DaoCellStatus.WITHDRAWING, refreshWithdraw(h).status)
        h.chainStatus = notFound

        val still = refreshTimes(h, needed - 1)

        assertEquals(DaoCellStatus.WITHDRAWING, still.status, "the count started over after the exception")
        assertEquals(DaoCellStatus.DEPOSITED, refreshWithdraw(h).status)
    }

    @Test
    fun `an unreachable node resets the run count and never hands back`() = runTest {
        val (h, _, _) = droppedWithdraw()
        refreshTimes(h, needed - 1)
        h.chainStatus = { Result.failure(Exception("node unavailable")) }
        repeat(needed + 2) { assertEquals(DaoCellStatus.WITHDRAWING, refreshWithdraw(h).status) }
        h.chainStatus = notFound

        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed - 1).status)
        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `an answer that the transaction is in the pool resets the run count`() = runTest {
        for (status in listOf("pending", "proposed")) {
            val (h, _, _) = droppedWithdraw()
            refreshTimes(h, needed - 1)
            h.chainStatus = answering(status)
            assertEquals(DaoCellStatus.WITHDRAWING, refreshWithdraw(h).status, status)
            h.chainStatus = notFound

            assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed - 1).status, status)
            assertEquals(1, withdraws.rows.size, status)
            withdraws.rows.clear()
            broadcasts.byHash.clear()
            daoCells.rows.clear()
        }
    }

    @Test
    fun `no handback when the answer is about a different transaction`() = runTest {
        val (h, _, _) = droppedWithdraw(chain = { unknown("0x" + "99".repeat(32)) })

        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed + 1).status)
    }

    @Test
    fun `a client still behind the broadcast hands nothing back and one past it does`() = runTest {
        // The review's lag scenario: the client is thousands of blocks behind the submit
        // tip, lost its pool, says unknown, and still lists the spent deposit as live.
        val tip = DaoSendFixture.SYNC_HEAD + 5_000L
        val (h, _, _) = droppedWithdraw(tip = tip)

        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed + 3).status, "behind the submit tip")
        assertEquals(1, withdraws.rows.size)

        h.syncHead = tip + DAO_HANDBACK_SYNC_MARGIN_BLOCKS - 1
        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed + 1).status, "one block short of the margin")

        h.syncHead = tip + DAO_HANDBACK_SYNC_MARGIN_BLOCKS
        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed - 1).status, "the count starts at the sync point")
        assertEquals(DaoCellStatus.DEPOSITED, refreshWithdraw(h).status, "past the margin and really absent")
        assertTrue(withdraws.rows.isEmpty())
    }

    @Test
    fun `answers given while the client was behind do not carry over once it catches up`() = runTest {
        val tip = DaoSendFixture.SYNC_HEAD + 5_000L
        val (h, _, _) = droppedWithdraw(tip = tip)
        refreshTimes(h, needed + 2)

        h.syncHead = tip + DAO_HANDBACK_SYNC_MARGIN_BLOCKS
        val first = refreshWithdraw(h)

        assertEquals(DaoCellStatus.WITHDRAWING, first.status, "the first answer after the sync point is only the first")
    }

    @Test
    fun `an unknown submit tip proves nothing`() = runTest {
        val (h, _, _) = droppedWithdraw(tip = 0L)

        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed + 2).status)
    }

    @Test
    fun `a quarantined earlier confirmation blocks the handback`() = runTest {
        val (h, _, hash) = droppedWithdraw()
        transactions.statuses[hash] = "UNVERIFIED"

        assertEquals(DaoCellStatus.WITHDRAWING, refreshTimes(h, needed + 2).status)
        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `no handback when the cache gate is not ready`() = runTest {
        val (h, _, _) = droppedWithdraw()
        h.chainCacheGate.ready = { false }

        val result = h.gateway.getDaoDeposits(h.ctx(backgroundScope))

        assertTrue(result.isFailure, "an unverified cache is not read at all")
        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `a gate that closes during the lookup hands nothing back`() = runTest {
        val (h, _, _) = droppedWithdraw()
        refreshTimes(h, needed - 1)
        h.chainStatus = { hash ->
            h.chainCacheGate.close()
            unknown(hash)
        }

        val result = h.gateway.getDaoDeposits(h.ctx(backgroundScope))

        assertTrue(result.isFailure)
        assertEquals(1, withdraws.rows.size, "the marker survives")
        assertTrue(broadcasts.byHash.isNotEmpty(), "and so does the watchdog row")
    }

    @Test
    fun `no handback for a deposit the live scan does not list`() = runTest {
        val (h, api, _) = droppedWithdraw()
        daoCells.rows.clear()
        api.cellsOverride = cellsJson(feeCell())

        repeat(needed + 1) { refresh(h) }

        assertEquals(1, withdraws.rows.size)
    }

    @Test
    fun `a commit that finds the broadcast row moved on declines the handback and keeps the marker`() = runTest {
        val (h, _, hash) = droppedWithdraw()
        refreshTimes(h, needed - 1)
        // The watchdog sees the transaction confirm between the decision and the commit.
        hooked.arm { broadcasts.byHash.remove(hash) }

        val deposit = refreshWithdraw(h)

        assertEquals(1, withdraws.rows.size, "the marker was not cleared")
        assertEquals(DaoCellStatus.WITHDRAWING, deposit.status, "and the position is not offered again")
        assertFalse(deposit.earlierTxNotConfirmed)
        hooked.armed = false
        assertEquals(DaoCellStatus.WITHDRAWING, refreshWithdraw(h).status, "no stale line on the next refresh")
    }

    @Test
    fun `a handback whose commit does not complete leaves no handed-back line`() = runTest {
        val (h, _, _) = droppedWithdraw()
        refreshTimes(h, needed - 1)
        // The gate closes while the commit's mutations run: the refresh fails after them.
        hooked.arm { h.chainCacheGate.close() }

        assertTrue(h.gateway.getDaoDeposits(h.ctx(backgroundScope)).isFailure)
        hooked.armed = false

        val deposit = refreshWithdraw(h)
        assertEquals(DaoCellStatus.DEPOSITED, deposit.status)
        assertFalse(deposit.earlierTxNotConfirmed, "the line is set only after a commit that succeeded")
    }

    @Test
    fun `an old transaction that lands after the handback retires the position through the spend path`() = runTest {
        val (h, api, _) = droppedWithdraw(
            localTransactions = DaoReadFixture.localTransactionsWithConsumingWithdraw,
        )
        refreshTimes(h, needed)

        // The old transaction commits: the deposit is spent into a withdrawing cell.
        api.cellsOverride = cellsJson(withdrawingCell(), feeCell())
        val after = refresh(h)

        assertTrue(after.none { it.status == DaoCellStatus.DEPOSITED && it.outPoint == depositOutPoint })
        assertTrue(after.none { it.earlierTxNotConfirmed }, "no stale line on a position that moved on")
        assertEquals(DaoCellStatus.COMPLETED.name, daoCells.rows[depositTx to "0x0"]?.status)
        assertTrue(withdraws.rows.isEmpty())
    }

    @Test
    fun `a retry whose deposit a different committed transaction spent is released and its Activity row failed`() = runTest {
        val (h, api, firstHash) = droppedWithdraw(
            localTransactions = DaoReadFixture.localTransactionsWithConsumingWithdraw,
        )
        refreshTimes(h, needed)
        assertEquals(DaoCellStatus.DEPOSITED, refreshWithdraw(h).status)
        // The fee cell the first transaction spent is no longer offered, so the retry is a
        // different transaction (a rebuilt identical one would hash the same).
        val otherFee = feeCell().copy(outPoint = OutPoint("0x" + "fd".repeat(32), "0x0"))
        api.cellsOverride = cellsJson(depositedCell(), otherFee)
        val retryHash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()
        assertTrue(retryHash != firstHash)
        assertNotNull(broadcasts.byHash[retryHash])
        assertEquals("PENDING", transactions.statuses[retryHash])

        // The first transaction was alive after all: its withdrawing cell is live and
        // consumed the deposit. The retry can never commit.
        api.cellsOverride = cellsJson(withdrawingCell(), otherFee)
        h.chainStatus = notFound
        refresh(h)

        assertTrue(withdraws.rows.isEmpty())
        assertNull(broadcasts.byHash[retryHash], "the dead retry no longer holds reserved inputs")
        assertEquals("FAILED", transactions.statuses[retryHash], "and its Activity row is failed")
    }

    @Test
    fun `a withdraw that landed by itself is never failed`() = runTest {
        val api = BroadcastingDaoLightClient(
            cellsJson(depositedCell(), feeCell()),
            localTransactions = DaoReadFixture.localTransactionsWithConsumingWithdraw,
        )
        val h = harness(api)
        val hash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()
        // A marker for the withdrawing cell's own transaction: it landed itself.
        withdraws.rows.clear()
        withdraws.upsert(
            com.rjnr.pocketnode.data.storage.PendingDaoWithdrawRow(depositTx, "0x0", withdrawTx, WALLET, NETWORK, createdAt = now),
        )
        transactions.statuses[withdrawTx] = "PENDING"
        api.cellsOverride = cellsJson(withdrawingCell(), feeCell())

        refresh(h)

        assertEquals("PENDING", transactions.statuses[withdrawTx])
        assertTrue(transactions.statusWrites.none { it.second == "FAILED" })
        assertNotNull(hash)
    }

    // -- unlock --------------------------------------------------------------------

    private fun broadcastRow(hash: String, tip: Long = submitTip) = PendingBroadcastRecord(
        txHash = hash,
        state = "BROADCAST",
        reservedInputs = "[]",
        signedTxJson = "{}",
        walletId = WALLET,
        network = NETWORK,
        submittedAtTipBlock = tip,
        nullCount = 0,
        createdAt = now,
        lastCheckedAt = now,
    )

    private suspend fun TestScope.droppedUnlock(
        ageMs: Long = DAO_HANDBACK_MIN_AGE_MS,
        tip: Long = submitTip,
        chain: suspend (String) -> Result<TransactionStatusResponse> = notFound,
    ): DaoSendHarness {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        refresh(h)
        unlocks.upsert(PendingDaoUnlockRow(withdrawTx, "0x0", unlockTx, WALLET, NETWORK, createdAt = now - ageMs))
        broadcasts.seed(broadcastRow(unlockTx, tip))
        h.chainStatus = chain
        return h
    }

    private suspend fun TestScope.refreshUnlock(h: DaoSendHarness): DaoDeposit =
        refresh(h).single { it.outPoint == withdrawingOutPoint }

    @Test
    fun `an unlock the node no longer knows is handed back after enough answers in this run`() = runTest {
        val h = droppedUnlock()
        repeat(needed - 1) { assertEquals(DaoCellStatus.UNLOCKING, refreshUnlock(h).status) }

        val cell = refreshUnlock(h)

        assertEquals(DaoCellStatus.UNLOCKABLE, cell.status)
        assertTrue(cell.earlierTxNotConfirmed)
        assertTrue(unlocks.rows.isEmpty())
        assertTrue(broadcasts.byHash[unlockTx] == null)
        assertEquals(DaoCellStatus.UNLOCKABLE.name, daoCells.rows[withdrawTx to "0x0"]?.status)
    }

    @Test
    fun `an unlock is not handed back under the age or without an answer or while the client is behind`() = runTest {
        for (case in 0 until 5) {
            unlocks.rows.clear()
            broadcasts.byHash.clear()
            val h = when (case) {
                0 -> droppedUnlock(ageMs = DAO_HANDBACK_MIN_AGE_MS - 1)
                1 -> droppedUnlock { Result.failure(Exception("node unavailable")) }
                2 -> droppedUnlock { throw IllegalStateException("bridge unreachable") }
                3 -> droppedUnlock(chain = answering("pending"))
                else -> droppedUnlock(tip = DaoSendFixture.SYNC_HEAD + 5_000L)
            }

            repeat(needed + 2) {
                val cell = refreshUnlock(h)
                assertEquals(DaoCellStatus.UNLOCKING, cell.status, "case $case")
                assertFalse(cell.earlierTxNotConfirmed, "case $case")
            }
            assertEquals(1, unlocks.rows.size, "case $case")
        }
    }

    @Test
    fun `a quarantined unlock confirmation blocks the handback`() = runTest {
        val h = droppedUnlock()
        transactions.statuses[unlockTx] = "UNVERIFIED"

        repeat(needed + 2) { assertEquals(DaoCellStatus.UNLOCKING, refreshUnlock(h).status) }
        assertEquals(1, unlocks.rows.size)
    }

    @Test
    fun `an unlock commit that finds the broadcast row moved on declines the handback`() = runTest {
        val h = droppedUnlock()
        repeat(needed - 1) { refreshUnlock(h) }
        hooked.arm { broadcasts.byHash.remove(unlockTx) }

        val cell = refreshUnlock(h)

        assertEquals(1, unlocks.rows.size, "the marker was not cleared")
        assertEquals(DaoCellStatus.UNLOCKING, cell.status)
        assertFalse(cell.earlierTxNotConfirmed)
    }

    @Test
    fun `an unlock whose position is not in the live scan is not handed back`() = runTest {
        val api = BroadcastingDaoLightClient(cellsJson(withdrawingCell()))
        val h = harness(api)
        refresh(h)
        unlocks.upsert(PendingDaoUnlockRow(withdrawTx, "0x0", unlockTx, WALLET, NETWORK, createdAt = now - DAO_HANDBACK_MIN_AGE_MS))
        broadcasts.seed(broadcastRow(unlockTx))
        h.chainStatus = notFound
        api.cellsOverride = cellsJson()

        repeat(needed + 1) { refresh(h) }

        assertEquals(1, unlocks.rows.size)
    }

    // -- the pure rule -------------------------------------------------------------

    private fun rule(
        age: Long = DAO_HANDBACK_MIN_AGE_MS,
        notFound: Boolean = true,
        count: Int = DAO_HANDBACK_MIN_NOT_FOUND,
        head: Long = 1_000L + DAO_HANDBACK_SYNC_MARGIN_BLOCKS,
        tip: Long = 1_000L,
        live: Boolean = true,
        gate: Boolean = true,
    ) = daoDroppedTxHandback(age, notFound, count, head, tip, live, gate)

    @Test
    fun `the rule needs every condition`() {
        assertTrue(rule())
        assertFalse(rule(age = DAO_HANDBACK_MIN_AGE_MS - 1))
        assertFalse(rule(notFound = false))
        assertFalse(rule(count = DAO_HANDBACK_MIN_NOT_FOUND - 1))
        assertFalse(rule(head = 1_000L + DAO_HANDBACK_SYNC_MARGIN_BLOCKS - 1))
        assertFalse(rule(head = 0L))
        assertFalse(rule(tip = 0L))
        assertFalse(rule(live = false))
        assertFalse(rule(gate = false))
    }

    @Test
    fun `the age is at least two hours and the margin at least a hundred blocks`() {
        assertTrue(DAO_HANDBACK_MIN_AGE_MS >= 2 * 60 * 60 * 1000L)
        assertTrue(DAO_HANDBACK_MIN_AGE_MS >= DAO_UNLOCK_MARKER_GRACE_MS)
        assertTrue(DAO_HANDBACK_SYNC_MARGIN_BLOCKS >= 100L)
    }
}

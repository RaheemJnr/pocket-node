package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test

/**
 * The per-row decision behind the #332 / #434 / #529 merge: what happens to a
 * cached DAO row the live scan no longer returns.
 */
class DaoCellRetirementTest {

    private val windowStart = 10_000L

    private fun fate(
        status: DaoCellStatus = DaoCellStatus.UNLOCKABLE,
        depositBlockNumber: Long = 500L,
        cellBlockNumber: Long = depositBlockNumber,
        windowStart: Long = this.windowStart,
        scanComplete: Boolean = true,
        consumedByLiveWithdraw: Boolean = false,
        unlockState: DaoUnlockMarkerState? = null,
    ) = resolveCachedDaoCell(
        cachedStatus = status.name,
        depositBlockNumber = depositBlockNumber,
        cellBlockNumber = cellBlockNumber,
        windowStart = windowStart,
        scanComplete = scanComplete,
        consumedByLiveWithdraw = consumedByLiveWithdraw,
        unlockState = unlockState,
    )

    @Test
    fun `a confirmed unlock retires the row even though its deposit predates the window`() {
        // The withdrawing row carries the ORIGINAL deposit block, so it always
        // looks "before the window" once the sync head has moved past it. The
        // confirmed unlock has to win, or the claimed position renders forever.
        assertEquals(
            CachedDaoCellFate.RETIRE,
            fate(unlockState = DaoUnlockMarkerState.CONFIRMED),
        )
    }

    @Test
    fun `an unlock still in flight holds the row rather than retiring it`() {
        assertEquals(
            CachedDaoCellFate.UNLOCK_IN_FLIGHT,
            fate(unlockState = DaoUnlockMarkerState.IN_FLIGHT),
        )
    }

    @Test
    fun `a failed unlock is as if none had been attempted`() {
        // Nothing was spent, so the row is classified by the window rules and
        // stays visible for a retry.
        assertEquals(
            CachedDaoCellFate.OUTSIDE_WINDOW,
            fate(unlockState = DaoUnlockMarkerState.FAILED),
        )
    }

    @Test
    fun `an old deposit with no spend signal stays visible as outside-window`() {
        assertEquals(CachedDaoCellFate.OUTSIDE_WINDOW, fate(status = DaoCellStatus.DEPOSITED))
    }

    @Test
    fun `a cell consumed by a live withdraw is retired`() {
        assertEquals(
            CachedDaoCellFate.RETIRE,
            fate(status = DaoCellStatus.DEPOSITED, consumedByLiveWithdraw = true),
        )
    }

    @Test
    fun `the structural spend signals retire even with the head unknown or the scan incomplete`() {
        assertEquals(
            CachedDaoCellFate.RETIRE,
            fate(status = DaoCellStatus.DEPOSITED, consumedByLiveWithdraw = true, windowStart = 0L),
        )
        assertEquals(
            CachedDaoCellFate.RETIRE,
            fate(unlockState = DaoUnlockMarkerState.CONFIRMED, windowStart = 0L, scanComplete = false),
        )
    }

    @Test
    fun `a cell the head has not reached yet is never retired`() {
        // Inside the window yet absent: a deep rescan rewound the head below
        // it, or the light client started from a fresh store. Absence here is
        // "not indexed yet", which used to be written COMPLETED.
        assertEquals(
            CachedDaoCellFate.NOT_YET_INDEXED,
            fate(status = DaoCellStatus.DEPOSITED, depositBlockNumber = windowStart + 5),
        )
        assertEquals(
            CachedDaoCellFate.NOT_YET_INDEXED,
            fate(status = DaoCellStatus.DEPOSITED, depositBlockNumber = windowStart),
        )
    }

    @Test
    fun `a withdrawing row is placed by its withdraw block and not its deposit block`() {
        // Deposit long before the head, withdraw after it: the withdrawing
        // cell itself was made in a block the head has not reached.
        assertEquals(
            CachedDaoCellFate.NOT_YET_INDEXED,
            fate(status = DaoCellStatus.LOCKED, depositBlockNumber = 500L, cellBlockNumber = windowStart + 1),
        )
        assertEquals(
            CachedDaoCellFate.OUTSIDE_WINDOW,
            fate(status = DaoCellStatus.LOCKED, depositBlockNumber = 500L, cellBlockNumber = windowStart - 1),
        )
    }

    @Test
    fun `an incomplete scan keeps every absent row listed`() {
        assertEquals(
            CachedDaoCellFate.NOT_YET_INDEXED,
            fate(status = DaoCellStatus.DEPOSITED, scanComplete = false),
        )
        assertEquals(
            CachedDaoCellFate.NOT_YET_INDEXED,
            fate(status = DaoCellStatus.DEPOSITED, depositBlockNumber = windowStart + 5, scanComplete = false),
        )
    }

    @Test
    fun `an unknown window start keeps the row listed rather than retiring it`() {
        assertEquals(
            CachedDaoCellFate.NOT_YET_INDEXED,
            fate(status = DaoCellStatus.DEPOSITED, windowStart = 0L),
        )
    }

    @Test
    fun `a malformed row with no deposit block is hidden and never retired`() {
        assertEquals(
            CachedDaoCellFate.IGNORE,
            fate(status = DaoCellStatus.DEPOSITED, depositBlockNumber = 0L),
        )
    }

    @Test
    fun `a DEPOSITING row is left alone`() {
        assertEquals(
            CachedDaoCellFate.IGNORE,
            fate(status = DaoCellStatus.DEPOSITING, depositBlockNumber = 0L),
        )
    }

    @Test
    fun `a DEPOSITING row is left alone even with a spend signal`() {
        assertEquals(
            CachedDaoCellFate.IGNORE,
            fate(
                status = DaoCellStatus.DEPOSITING,
                depositBlockNumber = 0L,
                unlockState = DaoUnlockMarkerState.CONFIRMED,
            ),
        )
    }

    @Test
    fun `no combination without a spend signal retires a row`() {
        for (status in DaoCellStatus.entries) for (head in listOf(0L, 1L, 500L, windowStart))
            for (deposit in listOf(0L, 1L, 499L, 500L, windowStart, windowStart + 1))
                for (complete in listOf(true, false))
                    for (unlock in listOf(null, DaoUnlockMarkerState.IN_FLIGHT, DaoUnlockMarkerState.FAILED)) {
                        val f = fate(
                            status = status,
                            depositBlockNumber = deposit,
                            windowStart = head,
                            scanComplete = complete,
                            unlockState = unlock,
                        )
                        assertTrue(
                            f != CachedDaoCellFate.RETIRE,
                            "retired $status deposit=$deposit head=$head complete=$complete unlock=$unlock",
                        )
                    }
    }

    // --- marker state machine (#529) ---

    private val unknown = DaoUnlockChainVerdict.UNKNOWN

    @Test
    fun `cache confirmation requires verified block association`() {
        assertEquals(
            DaoUnlockMarkerState.CONFIRMED,
            daoUnlockMarkerState("CONFIRMED", markerAgeMs = 0L, chainVerdict = unknown, cacheInclusionVerified = true),
        )
        assertEquals(
            DaoUnlockMarkerState.FAILED,
            daoUnlockMarkerState("FAILED", markerAgeMs = 0L, chainVerdict = unknown),
        )
    }

    @Test
    fun `an unscored marker inside the grace period is still in flight`() {
        assertEquals(
            DaoUnlockMarkerState.IN_FLIGHT,
            daoUnlockMarkerState(null, markerAgeMs = 60_000L, chainVerdict = unknown),
        )
        assertEquals(
            DaoUnlockMarkerState.CONFIRMED,
            daoUnlockMarkerState(
                "PENDING",
                markerAgeMs = 60_000L,
                chainVerdict = DaoUnlockChainVerdict.COMMITTED,
            ),
            message = "a verified live inclusion is authoritative",
        )
    }

    @Test
    fun `past the grace period the chain decides`() {
        val aged = DAO_UNLOCK_MARKER_GRACE_MS + 1
        assertEquals(
            DaoUnlockMarkerState.CONFIRMED,
            daoUnlockMarkerState("PENDING", aged, DaoUnlockChainVerdict.COMMITTED),
        )
        assertEquals(
            DaoUnlockMarkerState.FAILED,
            daoUnlockMarkerState("PENDING", aged, DaoUnlockChainVerdict.REJECTED),
        )
        assertEquals(
            DaoUnlockMarkerState.IN_FLIGHT,
            daoUnlockMarkerState("PENDING", aged, DaoUnlockChainVerdict.IN_POOL),
            message = "still in the pool, so it may yet land",
        )
    }

    @Test
    fun `no answer from the chain never counts as a spend`() {
        val aged = DAO_UNLOCK_MARKER_GRACE_MS + 1
        assertEquals(
            DaoUnlockMarkerState.UNKNOWN,
            daoUnlockMarkerState("PENDING", aged, unknown),
            message = "the node was unreachable; retain the marker without claiming failure",
        )
        assertEquals(
            DaoUnlockMarkerState.UNKNOWN,
            daoUnlockMarkerState(null, aged, unknown),
            message = "no local row at all says nothing about the chain",
        )
    }

    @Test
    fun `an in-pool answer is not believed forever`() {
        assertEquals(
            DaoUnlockMarkerState.FAILED,
            daoUnlockMarkerState(
                "PENDING",
                markerAgeMs = DAO_UNLOCK_MARKER_TTL_MS + 1,
                chainVerdict = DaoUnlockChainVerdict.IN_POOL,
            ),
            message = "a day in the pool is a stale local mempool entry, not a pending spend",
        )
    }

    // --- marker resolution (#529) ---

    @Test
    fun `nothing is retired while the cell is still listed`() {
        // The write-through rewrites that row from the live scan every
        // refresh, so a retirement there would be undone a moment later.
        assertEquals(
            PendingUnlockResolution.OVERLAY,
            resolvePendingUnlock(true, DaoUnlockMarkerState.CONFIRMED),
        )
        assertEquals(
            PendingUnlockResolution.OVERLAY,
            resolvePendingUnlock(true, DaoUnlockMarkerState.IN_FLIGHT),
        )
    }

    @Test
    fun `a gone cell with a confirmed unlock is retired`() {
        assertEquals(
            PendingUnlockResolution.RETIRE,
            resolvePendingUnlock(false, DaoUnlockMarkerState.CONFIRMED),
        )
    }

    @Test
    fun `a gone cell with an unresolved unlock keeps its marker`() {
        assertEquals(
            PendingUnlockResolution.OVERLAY,
            resolvePendingUnlock(false, DaoUnlockMarkerState.IN_FLIGHT),
        )
    }

    @Test
    fun `a failed unlock restores the position either way`() {
        assertEquals(
            PendingUnlockResolution.RESTORE,
            resolvePendingUnlock(true, DaoUnlockMarkerState.FAILED),
        )
        assertEquals(
            PendingUnlockResolution.RESTORE,
            resolvePendingUnlock(false, DaoUnlockMarkerState.FAILED),
        )
    }
    @Test fun `quarantined and status-only confirmations survive unavailable chain until inclusion`() {
        val aged = DAO_UNLOCK_MARKER_TTL_MS + 1
        for (status in listOf("UNVERIFIED", "CONFIRMED")) {
            val unresolved = daoUnlockMarkerState(status, aged, DaoUnlockChainVerdict.UNKNOWN)
            assertEquals(DaoUnlockMarkerState.UNKNOWN, unresolved)
            assertEquals(PendingUnlockResolution.OVERLAY, resolvePendingUnlock(false, unresolved))
            assertEquals(DaoUnlockMarkerState.CONFIRMED,
                daoUnlockMarkerState(status, aged, DaoUnlockChainVerdict.COMMITTED))
            assertEquals(DaoUnlockMarkerState.FAILED,
                daoUnlockMarkerState(status, aged, DaoUnlockChainVerdict.REJECTED))
        }
    }

}

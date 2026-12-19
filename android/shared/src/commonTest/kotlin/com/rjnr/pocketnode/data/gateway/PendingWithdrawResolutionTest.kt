package com.rjnr.pocketnode.data.gateway

import kotlin.test.assertEquals
import kotlin.test.Test

/**
 * #347: decides what to do with a persisted in-flight DAO withdraw marker on
 * each DAO refresh, from three observable facts: whether the deposit cell is
 * still DEPOSITED in the refreshed list, whether a live withdrawing cell
 * consumed it (structural proof the withdraw landed), and the withdraw tx's
 * status in the local transactions cache (maintained by BroadcastWatchdog).
 */
class PendingWithdrawResolutionTest {

    private fun resolve(stillDeposited: Boolean, consumed: Boolean = false, status: String?) =
        resolvePendingWithdraw(
            depositStillDeposited = stillDeposited,
            consumedByLiveWithdraw = consumed,
            withdrawTxStatus = status,
        )

    @Test
    fun `an absent deposit with no proof keeps the marker`() {
        // The deposit can be absent because the read was short or the head
        // was rewound, not only because it was withdrawn. Clearing here would
        // re-offer a withdraw that is already in flight.
        assertEquals(PendingWithdrawResolution.KEEP, resolve(stillDeposited = false, status = null))
        assertEquals(PendingWithdrawResolution.KEEP, resolve(stillDeposited = false, status = "PENDING"))
    }

    @Test
    fun `an absent deposit consumed by a live withdrawing cell is cleared as confirmed`() {
        assertEquals(
            PendingWithdrawResolution.CLEAR_CONFIRMED,
            resolve(stillDeposited = false, consumed = true, status = "PENDING"),
        )
        assertEquals(
            PendingWithdrawResolution.CLEAR_CONFIRMED,
            resolve(stillDeposited = false, consumed = true, status = null),
        )
    }

    @Test
    fun `an absent deposit whose withdraw confirmed is cleared as confirmed`() {
        // A CONFIRMED string alone is not inclusion: it needs a block
        // association populated after the verification handoff.
        assertEquals(
            PendingWithdrawResolution.CLEAR_CONFIRMED,
            resolvePendingWithdraw(false, false, "CONFIRMED", cacheInclusionVerified = true),
        )
        assertEquals(PendingWithdrawResolution.KEEP, resolve(stillDeposited = false, status = "CONFIRMED"))
    }

    @Test
    fun `an absent deposit whose withdraw failed is cleared as failed`() {
        assertEquals(PendingWithdrawResolution.CLEAR_FAILED, resolve(stillDeposited = false, status = "FAILED"))
    }

    @Test
    fun `deposit present and tx failed - clear so user can retry`() {
        assertEquals(PendingWithdrawResolution.CLEAR_FAILED, resolve(stillDeposited = true, status = "FAILED"))
    }

    @Test
    fun `deposit present and tx pending - keep overlay`() {
        assertEquals(PendingWithdrawResolution.OVERLAY, resolve(stillDeposited = true, status = "PENDING"))
    }

    @Test
    fun `deposit present and tx confirmed but not yet indexed - keep overlay`() {
        // Tx committed on-chain but the light client hasn't scanned the spend
        // yet; keep showing "Confirming" until the cell actually disappears.
        assertEquals(PendingWithdrawResolution.OVERLAY, resolve(stillDeposited = true, status = "CONFIRMED"))
    }

    @Test
    fun `deposit present and tx status unknown - keep overlay`() {
        assertEquals(PendingWithdrawResolution.OVERLAY, resolve(stillDeposited = true, status = null))
    }

    // Ported from public main's app PendingWithdrawResolutionTest. Main
    // answers OVERLAY for an absent deposit with no proof; the shared rule
    // answers KEEP, which the gateway treats the same way (no overlay is
    // painted for a deposit that is not listed, and the marker is kept).

    @Test
    fun `empty post-epoch scan does not confirm pending unknown or quarantined intent`() {
        for (status in listOf(null, "PENDING", "UNVERIFIED", "CONFIRMED")) {
            assertEquals(PendingWithdrawResolution.KEEP, resolvePendingWithdraw(false, false, status))
        }
    }

    @Test
    fun `later verified inclusion clears an absent deposit marker`() {
        assertEquals(PendingWithdrawResolution.CLEAR_CONFIRMED,
            resolvePendingWithdraw(false, false, "UNVERIFIED", DaoUnlockChainVerdict.COMMITTED))
        assertEquals(PendingWithdrawResolution.CLEAR_CONFIRMED,
            resolvePendingWithdraw(false, false, "CONFIRMED", cacheInclusionVerified = true))
    }

    @Test
    fun `confirmed inclusion waits for live deposit scan to catch up`() {
        assertEquals(PendingWithdrawResolution.OVERLAY,
            resolvePendingWithdraw(true, false, "CONFIRMED", DaoUnlockChainVerdict.COMMITTED))
    }

    @Test
    fun `explicit rejection or local failure clears marker for retry`() {
        assertEquals(PendingWithdrawResolution.CLEAR_FAILED,
            resolvePendingWithdraw(false, false, "UNVERIFIED", DaoUnlockChainVerdict.REJECTED))
        assertEquals(PendingWithdrawResolution.CLEAR_FAILED, resolvePendingWithdraw(true, false, "FAILED"))
    }

    @Test
    fun `present deposit with unresolved intent keeps overlay`() {
        assertEquals(PendingWithdrawResolution.OVERLAY, resolvePendingWithdraw(true, false, null))
        assertEquals(PendingWithdrawResolution.OVERLAY, resolvePendingWithdraw(true, false, "PENDING"))
    }
}

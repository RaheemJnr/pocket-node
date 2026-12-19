package com.rjnr.pocketnode.data.gateway

/** Outcome of reconciling a persisted in-flight DAO withdraw marker (#347). */
enum class PendingWithdrawResolution {
    /** Keep the marker; overlay the deposit's status as WITHDRAWING ("Confirming..."). */
    OVERLAY,

    /** Withdraw committed (deposit cell consumed): retire the marker. */
    CLEAR_CONFIRMED,

    /** Withdraw failed: retire the marker so the deposit is withdrawable again. */
    CLEAR_FAILED,

    /**
     * The deposit is not in the list and nothing proves why: keep the marker,
     * paint nothing. It only ever guards an outpoint that is not listed.
     */
    KEEP,
}

/**
 * Decide a pending withdraw marker's fate from these facts:
 *  - [depositStillDeposited]: is the deposit cell still DEPOSITED in the
 *    list the refresh built (live scan plus cached rows)?
 *  - [consumedByLiveWithdraw]: is the deposit an input of a live withdrawing
 *    cell's phase-1 transaction? That is structural proof the withdraw landed.
 *  - [withdrawTxStatus]: the withdraw tx's status in the local cache
 *    ("PENDING"/"CONFIRMED"/"FAILED"/"UNVERIFIED"/null), maintained by
 *    BroadcastWatchdog and quarantined by the verification-epoch handoff.
 *  - [chainVerdict]: what the chain said when asked, UNKNOWN when it was not.
 *  - [cacheInclusionVerified]: the cached row carries a block association
 *    populated after the epoch handoff. A CONFIRMED string alone is not one.
 *
 * A FAILED tx or a rejection is the authoritative failure signal. The marker
 * is cleared as confirmed only on proof: the live withdrawing cell that
 * consumed the deposit, a committed chain verdict, or a CONFIRMED status with
 * a verified block association. An absent deposit alone never clears it, and
 * neither does an empty scan after a revalidation or a shallow horizon:
 * clearing then would re-offer a withdraw that is already in flight.
 *
 * [droppedHandback] (see [daoDroppedTxHandback]) releases a still-live deposit
 * whose transaction left the pool, so it can be withdrawn again.
 */
fun resolvePendingWithdraw(
    depositStillDeposited: Boolean,
    consumedByLiveWithdraw: Boolean,
    withdrawTxStatus: String?,
    chainVerdict: DaoUnlockChainVerdict = DaoUnlockChainVerdict.UNKNOWN,
    cacheInclusionVerified: Boolean = false,
    droppedHandback: Boolean = false,
): PendingWithdrawResolution {
    val failed = withdrawTxStatus == "FAILED" || chainVerdict == DaoUnlockChainVerdict.REJECTED ||
        // Already decided by [daoDroppedTxHandback]: the deposit is live and
        // unspent, so the marker only stands in the way of a retry. Never a
        // verdict on the transaction itself.
        (droppedHandback && depositStillDeposited)
    return when {
        depositStillDeposited && failed -> PendingWithdrawResolution.CLEAR_FAILED
        depositStillDeposited -> PendingWithdrawResolution.OVERLAY
        consumedByLiveWithdraw -> PendingWithdrawResolution.CLEAR_CONFIRMED
        failed -> PendingWithdrawResolution.CLEAR_FAILED
        chainVerdict == DaoUnlockChainVerdict.COMMITTED ||
            (withdrawTxStatus == "CONFIRMED" && cacheInclusionVerified) -> PendingWithdrawResolution.CLEAR_CONFIRMED
        else -> PendingWithdrawResolution.KEEP
    }
}

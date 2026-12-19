package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus

/** What to do with a cached dao_cells row the live scan no longer returns. */
enum class CachedDaoCellFate {
    /** Not a windowing/spend decision at all, leave the row exactly as it is. */
    IGNORE,

    /**
     * The cell was spent, on structural proof only (a live withdraw consumed
     * it, or its unlock is confirmed): mark the row COMPLETED so it never
     * renders again.
     */
    RETIRE,

    /**
     * An unlock for this cell is broadcast but not yet terminal. Show the
     * cached row so the position stays visible and confirming, and retire
     * nothing until the transaction resolves (#529).
     */
    UNLOCK_IN_FLIGHT,

    /**
     * The cell predates the script's sync window, so the light client cannot
     * see it: append it to the list flagged `outsideSyncWindow` (#332).
     */
    OUTSIDE_WINDOW,

    /**
     * The read cannot say anything about this cell yet: the scan was
     * incomplete, the sync head is unknown, or the head has not reached the
     * block that created the cell (a deep rescan rewound it, or the light
     * client started from a fresh store). Keep showing the cached row,
     * read-only, flagged `awaitingIndex`, and write nothing.
     */
    NOT_YET_INDEXED,
}

/** How far along a persisted phase-2 unlock marker is (#529). */
enum class DaoUnlockMarkerState {
    /** Chain evidence is unavailable or quarantined; keep the local marker. */
    UNKNOWN,

    /** Broadcast, not yet resolved either way. The marker must be kept. */
    IN_FLIGHT,

    /** The unlock is on chain: its cell is spent for good. */
    CONFIRMED,

    /** The unlock will never land: the cell is still the user's to claim. */
    FAILED,
}

/** What the chain itself says about an unlock transaction (#529). */
enum class DaoUnlockChainVerdict {
    /** On chain. The withdrawing cell is spent for good. */
    COMMITTED,

    /** The node rejected it. It will never land. */
    REJECTED,

    /** Still in the pool, so it may yet land. */
    IN_POOL,

    /**
     * No answer: unknown to the node, the lookup failed, or the node is not
     * synced enough to say. Never treated as a spend.
     */
    UNKNOWN,
}

/**
 * How long an unresolved marker is trusted before the chain is consulted
 * about it (#529). Every local path that scores a transaction
 * (BroadcastWatchdog, the activity walk, StartupReconciler) resolves within
 * minutes of the app running, so a marker still unscored after this has been
 * missed rather than delayed.
 */
const val DAO_UNLOCK_MARKER_GRACE_MS: Long = 2 * 60 * 60 * 1000L

/**
 * The outer bound on believing a transaction that the chain still reports as
 * merely in the pool. CKB proposes and commits in minutes; a day later an
 * in-pool answer is a stale local mempool entry, not a pending spend.
 */
const val DAO_UNLOCK_MARKER_TTL_MS: Long = 24 * 60 * 60 * 1000L

/**
 * How old a withdraw or unlock marker must be before a transaction the node no
 * longer knows can be treated as dropped. Two hours is roughly 700 blocks
 * (CKB targets about ten seconds each), against the 25-block timeout
 * (a few minutes) public main's watchdog used before it stopped failing
 * transactions on absence alone. It equals [DAO_UNLOCK_MARKER_GRACE_MS] so
 * the one chain lookup the unlock path already makes for an aged marker also
 * serves the handback. Age alone is wall clock and is never enough: see
 * [DAO_HANDBACK_SYNC_MARGIN_BLOCKS].
 */
const val DAO_HANDBACK_MIN_AGE_MS: Long = DAO_UNLOCK_MARKER_GRACE_MS

/**
 * Consecutive "not found" answers, counted in the current node run and only
 * after the light client has synced past the broadcast, before a handback.
 * Three at the DAO screen's poll cadence means the node kept saying so across
 * separate refreshes, not once. Never taken from the persisted watchdog count,
 * which survives restarts and exceptions.
 */
const val DAO_HANDBACK_MIN_NOT_FOUND: Int = 3

/**
 * How far past the broadcast's submit tip the light client's sync head for the
 * wallet's scripts must be before "unknown" means anything. A client that is
 * behind, or that lost its in-memory pool across a restart, answers unknown
 * for a transaction that did commit and still lists the spent deposit as
 * live; that is exactly the lag public main's rule (reconcile only from
 * terminal evidence) protects.
 */
const val DAO_HANDBACK_SYNC_MARGIN_BLOCKS: Long = 100L

/** Whether the sync head is far enough past the broadcast's submit tip. Both must be known. */
fun daoSyncedPastSubmit(syncHead: Long, submittedAtTipBlock: Long): Boolean =
    submittedAtTipBlock > 0 && syncHead > 0 && syncHead >= submittedAtTipBlock + DAO_HANDBACK_SYNC_MARGIN_BLOCKS

/**
 * Whether a DAO withdraw or unlock whose transaction left the pool hands its
 * position back so the user can retry.
 *
 * This is DAO-local. It never marks the transaction failed and never touches
 * the Activity row, so public main's rule (a missing transaction keeps its
 * retry state, only terminal evidence settles a broadcast) is untouched. It is
 * safe because a retry spends the very same deposit or withdrawing cell as the
 * old transaction, so at most one of the two can ever commit; if the old one
 * lands later the ordinary retirement path sees the cell spent.
 *
 * All of these must hold:
 *  - the marker is at least [DAO_HANDBACK_MIN_AGE_MS] old;
 *  - the node was reachable and answered "unknown" for the transaction on this
 *    check ([nodeAnsweredNotFound]; an unreachable node or an exception is not
 *    an answer, and pending or proposed is a different answer);
 *  - that answer was given at least [DAO_HANDBACK_MIN_NOT_FOUND] times in a
 *    row in this node run ([notFoundThisRun]), counted only while the sync
 *    head was past the broadcast;
 *  - the light client's [syncHead] is at least
 *    [DAO_HANDBACK_SYNC_MARGIN_BLOCKS] past [submittedAtTipBlock];
 *  - the cell is still live and unspent in the current verified scan
 *    ([cellLiveInVerifiedScan]);
 *  - the verification gate is ready ([gateReady]).
 */
fun daoDroppedTxHandback(
    markerAgeMs: Long,
    nodeAnsweredNotFound: Boolean,
    notFoundThisRun: Int,
    syncHead: Long,
    submittedAtTipBlock: Long,
    cellLiveInVerifiedScan: Boolean,
    gateReady: Boolean,
): Boolean =
    markerAgeMs >= DAO_HANDBACK_MIN_AGE_MS &&
        nodeAnsweredNotFound &&
        notFoundThisRun >= DAO_HANDBACK_MIN_NOT_FOUND &&
        daoSyncedPastSubmit(syncHead, submittedAtTipBlock) &&
        cellLiveInVerifiedScan &&
        gateReady

/**
 * Cache status strings are not inclusion proofs. Canonical cache association
 * or a live verified inclusion is required for CONFIRMED. Revalidation and
 * unavailable lookups retain local intent without claiming success/failure.
 */
fun daoUnlockMarkerState(
    unlockTxStatus: String?,
    markerAgeMs: Long,
    chainVerdict: DaoUnlockChainVerdict,
    cacheInclusionVerified: Boolean = false,
    droppedHandback: Boolean = false,
): DaoUnlockMarkerState = when {
    unlockTxStatus == "CONFIRMED" && cacheInclusionVerified -> DaoUnlockMarkerState.CONFIRMED
    unlockTxStatus == "FAILED" -> DaoUnlockMarkerState.FAILED
    chainVerdict == DaoUnlockChainVerdict.COMMITTED -> DaoUnlockMarkerState.CONFIRMED
    chainVerdict == DaoUnlockChainVerdict.REJECTED -> DaoUnlockMarkerState.FAILED
    // Already decided by [daoDroppedTxHandback]; the cell is live and unspent.
    droppedHandback -> DaoUnlockMarkerState.FAILED
    unlockTxStatus == "UNVERIFIED" || unlockTxStatus == "CONFIRMED" -> DaoUnlockMarkerState.UNKNOWN
    markerAgeMs < DAO_UNLOCK_MARKER_GRACE_MS -> DaoUnlockMarkerState.IN_FLIGHT
    chainVerdict == DaoUnlockChainVerdict.UNKNOWN -> DaoUnlockMarkerState.UNKNOWN
    chainVerdict == DaoUnlockChainVerdict.IN_POOL &&
        markerAgeMs < DAO_UNLOCK_MARKER_TTL_MS -> DaoUnlockMarkerState.IN_FLIGHT
    else -> DaoUnlockMarkerState.FAILED
}

/** What the DAO refresh does with one unlock marker (#529). */
enum class PendingUnlockResolution {
    /** Keep the marker; paint the cell UNLOCKING ("Confirming…"). */
    OVERLAY,

    /** Unlock landed: retire the cached row COMPLETED and drop the marker. */
    RETIRE,

    /** Unlock will not land: hand the cell back as UNLOCKABLE and drop the marker. */
    RESTORE,
}

/**
 * Decide a marker's fate from its state and whether its cell is still in the
 * live scan.
 *
 * Nothing is retired while the cell is still listed: the write-through
 * rewrites that row from the live scan on every refresh, so a retirement
 * there would be undone a moment later. Retirement waits for the cell to be
 * gone AND the transaction to have landed.
 */
fun resolvePendingUnlock(
    withdrawingCellStillLive: Boolean,
    state: DaoUnlockMarkerState,
): PendingUnlockResolution = when {
    state == DaoUnlockMarkerState.FAILED -> PendingUnlockResolution.RESTORE
    withdrawingCellStillLive -> PendingUnlockResolution.OVERLAY
    state == DaoUnlockMarkerState.CONFIRMED -> PendingUnlockResolution.RETIRE
    else -> PendingUnlockResolution.OVERLAY
}

/**
 * Decide the fate of one cached DAO row that is absent from the live scan.
 *
 * Absence has several very different causes and they must not be confused:
 * the cell was spent (retire it), an unlock for it is still in flight (hold
 * it, confirming), the cell is older than the window the light client
 * indexes (keep showing it, offer a deep rescan), or the read simply cannot
 * see it yet (keep showing it, read-only). The caller only invokes this for
 * rows already known to be absent.
 *
 * Nothing is retired without a structural spend signal: a live withdrawing
 * cell that consumed this one, or a confirmed unlock. An unknown sync head,
 * an incomplete scan or a head that went backwards are not evidence of a
 * spend, so they keep the row instead of writing it COMPLETED.
 *
 * @param cachedStatus the row's persisted [DaoCellStatus] name.
 * @param depositBlockNumber the ORIGINAL deposit's block (a withdrawing
 *   cell's row carries the deposit block, not the withdraw block).
 * @param cellBlockNumber the block that created the cell itself: the
 *   withdraw block for a withdrawing cell, the deposit block otherwise.
 * @param windowStart the script's current sync head, not its registration
 *   start, which is why a just-spent recent cell also looks "before the
 *   window" and needs the spend signals below to be decided first (#434).
 *   Zero means the head could not be read.
 * @param scanComplete false when the live walk stopped at its page cap, so
 *   absence from it proves nothing.
 * @param consumedByLiveWithdraw the row's outpoint is an input of a live
 *   withdrawing cell's phase-1 transaction: phase 1 spent it (#434).
 * @param unlockState the phase-2 marker for this cell, or null if there is
 *   none. A FAILED marker deliberately falls through to the rules below: the
 *   cell was not spent, so it is classified exactly as if no unlock had ever
 *   been attempted (#529).
 */
fun resolveCachedDaoCell(
    cachedStatus: String,
    depositBlockNumber: Long,
    cellBlockNumber: Long,
    windowStart: Long,
    scanComplete: Boolean,
    consumedByLiveWithdraw: Boolean,
    unlockState: DaoUnlockMarkerState?,
): CachedDaoCellFate = when {
    // DEPOSITING rows are optimistic pre-confirmation inserts with
    // blockNumber 0, not windowing victims; leave them alone.
    cachedStatus == DaoCellStatus.DEPOSITING.name -> CachedDaoCellFate.IGNORE
    consumedByLiveWithdraw -> CachedDaoCellFate.RETIRE
    unlockState == DaoUnlockMarkerState.CONFIRMED -> CachedDaoCellFate.RETIRE
    unlockState == DaoUnlockMarkerState.IN_FLIGHT || unlockState == DaoUnlockMarkerState.UNKNOWN -> CachedDaoCellFate.UNLOCK_IN_FLIGHT
    // From here on there is no spend signal, so nothing below retires.
    !scanComplete -> CachedDaoCellFate.NOT_YET_INDEXED
    // The head could not be read: no way to tell "older than the window"
    // from "not reached yet".
    windowStart <= 0 -> CachedDaoCellFate.NOT_YET_INDEXED
    // A malformed row: hidden, never retired.
    depositBlockNumber <= 0 -> CachedDaoCellFate.IGNORE
    // The head has not reached the block that made this cell (a rewind, or
    // a fresh light-client store): it will be indexed again.
    cellBlockNumber >= windowStart -> CachedDaoCellFate.NOT_YET_INDEXED
    depositBlockNumber < windowStart -> CachedDaoCellFate.OUTSIDE_WINDOW
    else -> CachedDaoCellFate.NOT_YET_INDEXED
}

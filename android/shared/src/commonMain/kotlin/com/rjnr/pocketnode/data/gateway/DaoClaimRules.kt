package com.rjnr.pocketnode.data.gateway

/**
 * Pure decisions the iOS DAO screen makes about its own bookkeeping: whether a
 * pending deposit still deserves its "Confirming..." banner, and how long the
 * screen's in-memory claim on a position may outlive the broadcast.
 *
 * They live in the data layer rather than beside the screen so both
 * platforms can share them and the code map keeps the view model free of UI
 * edges. Nothing here reads a store or deletes anything.
 */

/**
 * Outpoint key with the index normalized so a match across the live scan, the
 * dao_cells cache, the pending markers and the broadcast reservations is
 * reliable whatever spelling each recorded. The index is read as hex with or
 * without its `0x` prefix, exactly as the DAO gateway has always compared
 * outpoints; an index that does not parse is kept as written.
 */
fun normalizedOutPointKey(txHash: String, index: String): String =
    "${txHash.lowercase()}:${index.removePrefix("0x").toLongOrNull(16) ?: index}"

/** Whether a broadcast-but-unconfirmed deposit is shown as "Confirming...". */
enum class PendingDepositState { SHOW, HIDE }

/**
 * How long a pending deposit's banner is believed. CKB commits in minutes, so a
 * deposit a day old that never scanned live is not going to.
 */
const val PENDING_DEPOSIT_BANNER_TTL_MS: Long = 24 * 60 * 60 * 1000L

/**
 * Whether one DEPOSITING `dao_cells` row is shown.
 *
 * Hidden once its transaction FAILED, once the live scan lists a cell from the
 * same transaction (the confirmed deposit replaces it), or once it is older
 * than [PENDING_DEPOSIT_BANNER_TTL_MS]. Hiding deletes nothing: the row just
 * stops rendering.
 */
fun pendingDepositState(txStatus: String?, ageMs: Long, liveHasTx: Boolean): PendingDepositState = when {
    txStatus == "FAILED" -> PendingDepositState.HIDE
    liveHasTx -> PendingDepositState.HIDE
    ageMs > PENDING_DEPOSIT_BANNER_TTL_MS -> PendingDepositState.HIDE
    else -> PendingDepositState.SHOW
}

/** Whether the screen keeps holding a position it just withdrew or unlocked. */
enum class ClaimFate { HOLD, RELEASE }

/** The longest the screen's own claim on a position may outlive its broadcast. */
const val DAO_CLAIM_HOLD_MS: Long = 30 * 60 * 1000L

/**
 * The fate of one in-memory claim the iOS screen holds on a position after its
 * withdraw or unlock was broadcast.
 *
 * The claim only covers the gap between the broadcast returning and a
 * persisted guard (the pending marker, or the broadcast's input reservation)
 * becoming visible to the screen. It is released as soon as anything else
 * guards the position, the transaction is terminal, the list shows the
 * position moved on, or [DAO_CLAIM_HOLD_MS] has passed, so a bug here can never
 * block a position for longer than that.
 */
fun daoClaimFate(
    txStatus: String?,
    persistedGuardPresent: Boolean,
    listCleared: Boolean,
    ageMs: Long,
): ClaimFate = when {
    txStatus == "FAILED" || txStatus == "CONFIRMED" -> ClaimFate.RELEASE
    persistedGuardPresent -> ClaimFate.RELEASE
    listCleared -> ClaimFate.RELEASE
    ageMs > DAO_CLAIM_HOLD_MS -> ClaimFate.RELEASE
    else -> ClaimFate.HOLD
}

package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.data.storage.EventClaimRow
import com.rjnr.pocketnode.data.storage.EventWatchRow

/** A wallet to watch: its id and the lock args of its primary script (`0x` + 40 hex). */
data class WatchedWallet(val walletId: String, val lockArgs: String)

/**
 * The one spelling of lock args the event tables use: trimmed, lowercase, `0x` prefixed. Every store
 * applies it on the way in, so a caller that spells the same args differently cannot reset a row.
 */
fun normalizeLockArgs(args: String): String {
    val t = args.trim().lowercase()
    return if (t.startsWith("0x")) t else "0x$t"
}

/**
 * Persistence for the background event detector: which wallets are watched, how far each has been
 * scanned, and which events have already been claimed.
 *
 * Every implementation keeps these guarantees, which [ChainEventDetector] builds on:
 *
 * - [upsertWatch] never touches an existing row's baseline or watermark, and never brings a retired
 *   row back. The one exception is a live row whose lock args changed: it starts over with no
 *   baseline. Lock args are compared in their [normalizeLockArgs] spelling.
 * - [unretire] is the only way back for a retired row, and the row starts over with no baseline.
 * - [setBaselineIfUnset] writes the baseline, the watermark and the given claims in one
 *   transaction, and only while the baseline is null and the row is not retired.
 * - [commitScan] lands the claims and raises the watermark in one transaction, answers only the
 *   claims whose key was new (INSERT OR IGNORE), and writes nothing for a missing or retired row.
 *   The watermark only ever moves up.
 * - [pruneReceiptClaims] deletes receipt claims only; a DAO claim is per cell and is never aged out.
 *
 * `network` is `NetworkType.name` (`MAINNET` or `TESTNET`), the same value every other table uses.
 */
interface ChainEventStore {

    /** Insert or refresh a watch row for each of [wallets] on [network]. */
    suspend fun upsertWatch(wallets: List<WatchedWallet>, network: String, nowMs: Long)

    /** Mark [walletId] retired on every network in this store. */
    suspend fun retire(walletId: String, nowMs: Long)

    /** Bring a retired [walletId] back on every network in this store, with no baseline. */
    suspend fun unretire(walletId: String, nowMs: Long)

    /** Watch rows on [network] that are not retired. */
    suspend fun activeWatches(network: String): List<EventWatchRow>

    /**
     * True when this call set the baseline (the row had none). [claims] land in the same transaction,
     * and only when the baseline was set.
     */
    suspend fun setBaselineIfUnset(
        walletId: String,
        network: String,
        block: Long,
        claims: List<EventClaimRow>,
        nowMs: Long,
    ): Boolean

    /**
     * Land [claims] and raise the watermark to [scannedBlock] (null leaves it), atomically. Answers
     * the claims that were new.
     */
    suspend fun commitScan(
        walletId: String,
        network: String,
        claims: List<EventClaimRow>,
        scannedBlock: Long?,
        nowMs: Long,
    ): List<EventClaimRow>

    /** Delete receipt claims claimed before [cutoffMs]. */
    suspend fun pruneReceiptClaims(cutoffMs: Long): Int

    /** Every claim for one wallet on one network. */
    suspend fun claims(walletId: String, network: String): List<EventClaimRow>
}

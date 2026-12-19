package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.storage.SubAccountCandidateRecord
import com.rjnr.pocketnode.data.storage.SubAccountCandidateStore

/**
 * Probe for "does this lock script have any on-chain history?". Same
 * fun-interface seam idiom as BroadcastWatchdog's TransactionStatusGateway:
 * production wires nativeGetTransactions(limit=1); tests fake it. Returns
 * null when the light client can't answer right now (indeterminate: the
 * reconciler retries on a later pass rather than mis-classifying).
 */
fun interface SubAccountActivityProbe {
    suspend fun hasActivity(scriptArgs: String): Boolean?
}

/**
 * Resolves PENDING sub-account candidates (#82 phase 2).
 *
 * A candidate's activity can only be judged once the light client has
 * scanned its script over the sync window. Each pass:
 *
 *  - PENDING + probe sees history            -> FOUND (offer restore)
 *  - PENDING + no history + scanned near tip -> EMPTY (retire)
 *  - script not registered / probe null      -> stays PENDING, retry later
 *
 * EMPTY requires the scanned block within [NEAR_TIP_MARGIN] of the tip:
 * declaring "no history" mid-scan would permanently hide a real
 * sub-account whose transactions live in the unscanned remainder.
 */
class SubAccountReconciler(
    private val candidates: SubAccountCandidateStore,
    private val logger: Logger,
    private val probe: SubAccountActivityProbe,
    private val clock: Clock = SystemClock,
) {

    /** When the last throttled pass started; null until the first one. */
    private var lastRunAt: Long? = null

    /**
     * Throttled entry point for the sync poll. [scannedByArgs] is the
     * per-script scanned height from nativeGetScripts; [tipHeight] the
     * current chain tip (0 = unknown, EMPTY never declared).
     */
    suspend fun reconcile(scannedByArgs: Map<String, Long>, tipHeight: Long, recoveryByCandidate: Map<Pair<String, String>, Boolean> = emptyMap()) {
        val now = clock.nowMs()
        val last = lastRunAt
        if (last != null && now - last < RUN_INTERVAL_MS) return
        lastRunAt = now
        reconcileNow(scannedByArgs, tipHeight, recoveryByCandidate)
    }

    /** Un-throttled core, direct target for unit tests. */
    suspend fun reconcileNow(scannedByArgs: Map<String, Long>, tipHeight: Long, recoveryByCandidate: Map<Pair<String, String>, Boolean> = emptyMap()) {
        val pending = candidates.getByState(SubAccountCandidateRecord.STATE_PENDING)
        if (pending.isEmpty()) return

        pending.forEach { candidate ->
            val scanned = scannedByArgs[candidate.scriptArgs] ?: return@forEach
            val active = probe.hasActivity(candidate.scriptArgs) ?: return@forEach
            when {
                active -> {
                    logger.i(
                        TAG,
                        "Candidate found: parent=${candidate.parentWalletId} " +
                            "path=${candidate.derivationPath} has on-chain history"
                    )
                    candidates.updateState(
                        candidate.parentWalletId,
                        candidate.derivationPath,
                        SubAccountCandidateRecord.STATE_FOUND,
                    )
                }
                recoveryByCandidate[candidate.parentWalletId to candidate.scriptArgs] == true ||
                    (recoveryByCandidate[candidate.parentWalletId to candidate.scriptArgs] == null && tipHeight > 0 && scanned >= tipHeight - NEAR_TIP_MARGIN &&
                    candidate.registeredFromBlock > 0 &&
                    scanned - candidate.registeredFromBlock >= MIN_COVERED_BLOCKS) -> {
                    candidates.updateState(
                        candidate.parentWalletId,
                        candidate.derivationPath,
                        SubAccountCandidateRecord.STATE_EMPTY,
                    )
                }
                // else: still scanning (or the scan never covered real
                // history), leave PENDING.
            }
        }
    }

    companion object {
        private const val TAG = "SubAccountReconciler"

        /** Scanned-to-within-this-many-blocks of tip counts as "scan complete". */
        const val NEAR_TIP_MARGIN = 1_000L

        /**
         * EMPTY additionally requires the scan to have actually COVERED this
         * much chain. Candidates first registered at the tip (the parent had
         * no sync window yet at import / network switch) report scanned≈tip
         * immediately while having examined zero history, the first
         * reconcile pass retired all of them as EMPTY seconds after import
         * (device-test 2026-07). Imports default to the RECENT window
         * (~200k blocks), so 50k means at least a quarter of that window was
         * really examined before "no history" is believed.
         */
        const val MIN_COVERED_BLOCKS = 50_000L

        /** One pass per interval, the sync poll fires every few seconds. */
        const val RUN_INTERVAL_MS = 30_000L
    }
}

/**
 * Where a restored (discovered) account's sync progress starts.
 *
 * A candidate becomes FOUND on its first matching transaction, while its own
 * scan cursor can still be far below the parent's saved height: candidates
 * register from a deep scan start, the parent resumes near the tip. Copying
 * the parent's height would leave the blocks between the two never scanned
 * for the account's script, so the start is the LOWER of the two.
 */
object DiscoveredProgress {

    /**
     * @param parentSaved the parent's saved block, or null with no progress row.
     * @param cursor the candidate script's live scan cursor from the light
     *   client, or null when it is not registered or the node cannot say.
     * @param registeredFromBlock the lowest block the candidate was ever
     *   registered from (0 = never).
     * @return the block to start the account at, or null to copy no progress
     *   (the account then registers from its copied sync mode's start): with
     *   no parent row, or when neither the cursor nor a registration start is
     *   known.
     */
    fun childStart(parentSaved: Long?, cursor: Long?, registeredFromBlock: Long): Long? {
        if (parentSaved == null) return null
        val own = cursor?.takeIf { it > 0 } ?: registeredFromBlock.takeIf { it > 0 } ?: return null
        return minOf(parentSaved, own)
    }
}

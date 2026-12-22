package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The block a resuming wallet registers from, from the light client's sync
 * record when the record is proven (sync diet step 3c).
 *
 * The saved point (`sync_progress.localSavedBlockNumber`) only ever rises. A
 * rewind that deletes rows (a rescue rescan, an older-deposit DAO rescan,
 * history recovery, a reorg) moves the light client's cursor and record down
 * but leaves the saved point high, and for a wallet with no cell rows the
 * light client accepts the higher start: the blocks in between would never be
 * scanned. The record's `synced_to` drops with such a rewind, so it is safe.
 *
 * A record is proven when the wallet's lock entry is in a fresh read and both
 * its floor and `synced_to` are known. Then the start is the lower of
 * `synced_to` and the script's current cursor (`get_scripts`), or `synced_to`
 * alone when the script has no cursor reading. Never the higher: a record kept
 * above the cursor means the rescan really is at the cursor; a cursor above
 * the record leaves blocks the record does not cover. Anything else (no read,
 * an RPC error, an old native library, the script missing, a null floor or
 * `synced_to`, a start of 0) keeps the start the app used before, and logs why once per
 * wallet and reason for the life of the process. Lines carry the wallet's
 * internal id only, never a script or address.
 *
 * Callers pass one read per registration pass ([SyncStateReader.read], not
 * the [SyncStateCache]): registration runs at launch before any cached read.
 */
class RegistrationStarts(private val logger: Logger) {

    @OptIn(ExperimentalAtomicApi::class)
    private val loggedFallbacks = AtomicReference(emptySet<String>())

    /**
     * The start the wallet [walletId], whose lock args are [scriptArgs],
     * registers from. [read] is this pass's `get_sync_state` answer (null when
     * none was made), [cursor] the script's `get_scripts` block (null when not
     * listed), [saved] its saved point (for the log line) and [today] the start
     * the app would use without the record.
     */
    fun start(
        walletId: String,
        scriptArgs: String,
        read: SyncStateResult?,
        cursor: Long?,
        saved: Long,
        today: Long,
    ): Long {
        val syncedTo = provenSyncedTo(walletId, scriptArgs, read) ?: return today
        val used = if (cursor != null) minOf(syncedTo, cursor) else syncedTo
        if (used <= 0L) {
            // Both registration paths read a start of 0 as "no saved point"
            // and replace it with the mode start, which can be near the tip.
            // Falling back keeps exactly the start the app used before.
            logFallbackOnce(walletId, REASON_START_ZERO)
            return today
        }
        if (used != today) {
            logger.i(
                TAG,
                "registration start wallet=$walletId record=$syncedTo cursor=${cursor ?: "none"} " +
                    "saved=$saved used=$used",
            )
        }
        return used
    }

    /**
     * How far the wallet [walletId] has synced, for the BALANCED lag filter:
     * the proven record's `synced_to`, else [today].
     */
    fun progress(walletId: String, scriptArgs: String?, read: SyncStateResult?, today: Long): Long {
        if (scriptArgs == null) return today
        return provenSyncedTo(walletId, scriptArgs, read) ?: today
    }

    /** `synced_to` of the wallet's proven record, or null (after logging why) when there is none. */
    private fun provenSyncedTo(walletId: String, scriptArgs: String, read: SyncStateResult?): Long? {
        val reason = when (read) {
            null -> REASON_UNAVAILABLE
            is SyncStateResult.RpcError ->
                if (read.code == SyncStateParser.METHOD_NOT_FOUND) REASON_METHOD_MISSING else REASON_RPC_ERROR
            is SyncStateResult.Unavailable -> REASON_UNAVAILABLE
            is SyncStateResult.Ok -> {
                val record = read.state.lockRecord(scriptArgs)
                when {
                    record == null -> REASON_SCRIPT_MISSING
                    record.floor == null -> REASON_FLOOR_NULL
                    record.syncedTo == null -> REASON_SYNCED_TO_NULL
                    else -> return record.syncedTo
                }
            }
        }
        logFallbackOnce(walletId, reason)
        return null
    }

    @OptIn(ExperimentalAtomicApi::class)
    private fun logFallbackOnce(walletId: String, reason: String) {
        val key = "$walletId|$reason"
        while (true) {
            val current = loggedFallbacks.load()
            if (key in current) return
            if (loggedFallbacks.compareAndSet(current, current + key)) break
        }
        logger.i(TAG, "registration start fallback wallet=$walletId reason=$reason")
    }

    companion object {
        private const val TAG = "RegistrationStarts"
        const val REASON_RPC_ERROR = "rpc_error"
        const val REASON_METHOD_MISSING = "method_missing"
        const val REASON_UNAVAILABLE = "unavailable"
        const val REASON_SCRIPT_MISSING = "script_missing"
        const val REASON_FLOOR_NULL = "floor_null"
        const val REASON_SYNCED_TO_NULL = "synced_to_null"
        const val REASON_START_ZERO = "start_zero"
    }
}

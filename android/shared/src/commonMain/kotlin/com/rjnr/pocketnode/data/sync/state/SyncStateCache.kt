package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.gateway.models.Script
import kotlin.concurrent.Volatile

/**
 * The last `get_sync_state` answer that read cleanly, and when it was read
 * (sync diet step 3a).
 *
 * [SyncStateShadowCheck] records every read it makes here: a successful one
 * replaces [latest]; a failed one leaves [latest] as it was and only records
 * why ([lastFailure]), so a passing RPC error never takes away a record that
 * was already read. One instance per process, which is also one network: a
 * network switch restarts the process.
 *
 * Plain values behind `@Volatile` references, replaced wholesale, so a reader
 * on any thread sees one whole read, never half of two.
 */
class SyncStateCache {

    /** One clean read: [state] as the light client answered it at [readAtMs]. */
    class Entry(val state: SyncState, val readAtMs: Long)

    @Volatile
    private var entry: Entry? = null

    @Volatile
    private var failure: String? = null

    /** The last clean read, or null before the first one. */
    val latest: Entry? get() = entry

    /**
     * Why the last read failed, when the last read failed: a short label
     * ([FAILURE_METHOD_MISSING], [FAILURE_RPC_ERROR], [FAILURE_UNAVAILABLE]),
     * never input text. Null once a read succeeds again.
     */
    val lastFailure: String? get() = failure

    fun recordSuccess(state: SyncState, readAtMs: Long) {
        entry = Entry(state, readAtMs)
        failure = null
    }

    fun recordFailure(reason: String) {
        failure = reason
    }

    /**
     * The record for the wallet's secp256k1-blake160 lock with [scriptArgs]
     * (case-insensitive; same code hash and hash type, as the shadow check keys it) in
     * the last clean read, or null when there is no read or the script is not
     * in it.
     */
    fun lockRecord(scriptArgs: String): ScriptSyncState? =
        entry?.state?.scripts?.firstOrNull {
            it.scriptType == "lock" &&
                it.codeHash.equals(Script.SECP256K1_CODE_HASH, ignoreCase = true) &&
                it.hashType == "type" &&
                it.args.equals(scriptArgs, ignoreCase = true)
        }

    companion object {
        /** The native library has no `get_sync_state` (-32601). */
        const val FAILURE_METHOD_MISSING = "method_missing"
        const val FAILURE_RPC_ERROR = "rpc_error"
        const val FAILURE_UNAVAILABLE = "unavailable"
    }
}

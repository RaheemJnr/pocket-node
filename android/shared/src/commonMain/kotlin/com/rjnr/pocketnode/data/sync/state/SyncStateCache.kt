package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.gateway.models.Script
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
 * A registration that sets a wallet's start exactly (the user chose a new
 * start) can make the light client reseed that wallet's record, so the
 * registration calls [invalidate]: the cached read is dropped and the
 * generation moves on. A read that started before the invalidation passes
 * the generation it saw to [recordSuccess] or [recordFailure], which then
 * publish nothing, so an in-flight read can never bring the superseded
 * record back.
 *
 * One immutable snapshot behind an atomic reference, replaced wholesale, so a
 * reader on any thread sees one whole read, never half of two.
 */
@OptIn(ExperimentalAtomicApi::class)
class SyncStateCache {

    /** One clean read: [state] as the light client answered it at [readAtMs]. */
    class Entry(val state: SyncState, val readAtMs: Long)

    private class Snapshot(val generation: Long, val entry: Entry?, val failure: String?)

    private val snapshot = AtomicReference(Snapshot(0L, null, null))

    /** The last clean read, or null before the first one or since [invalidate]. */
    val latest: Entry? get() = snapshot.load().entry

    /**
     * Why the last read failed, when the last read failed: a short label
     * ([FAILURE_METHOD_MISSING], [FAILURE_RPC_ERROR], [FAILURE_UNAVAILABLE]),
     * never input text. Null once a read succeeds again, and after [invalidate].
     */
    val lastFailure: String? get() = snapshot.load().failure

    /** Read this before starting a read and pass it to [recordSuccess] or [recordFailure]. */
    val generation: Long get() = snapshot.load().generation

    /** Publishes a clean read; false when [invalidate] ran since [generation] was taken. */
    fun recordSuccess(state: SyncState, readAtMs: Long, generation: Long = this.generation): Boolean =
        publish(generation) { Snapshot(it.generation, Entry(state, readAtMs), null) }

    /** Records why a read failed, keeping the last clean read; false when superseded. */
    fun recordFailure(reason: String, generation: Long = this.generation): Boolean =
        publish(generation) { Snapshot(it.generation, it.entry, reason) }

    /**
     * Drops the cached read and starts a new generation, so every reader
     * falls back to the saved light start until the next clean read.
     */
    fun invalidate() {
        while (true) {
            val current = snapshot.load()
            if (snapshot.compareAndSet(current, Snapshot(current.generation + 1, null, null))) return
        }
    }

    private inline fun publish(generation: Long, next: (Snapshot) -> Snapshot): Boolean {
        while (true) {
            val current = snapshot.load()
            if (current.generation != generation) return false
            if (snapshot.compareAndSet(current, next(current))) return true
        }
    }

    /**
     * The record for the wallet's secp256k1-blake160 lock with [scriptArgs]
     * (case-insensitive; same code hash and hash type, as the shadow check keys it) in
     * the last clean read, or null when there is no read or the script is not
     * in it.
     */
    fun lockRecord(scriptArgs: String): ScriptSyncState? = latest?.state?.lockRecord(scriptArgs)

    companion object {
        /** The native library has no `get_sync_state` (-32601). */
        const val FAILURE_METHOD_MISSING = "method_missing"
        const val FAILURE_RPC_ERROR = "rpc_error"
        const val FAILURE_UNAVAILABLE = "unavailable"
    }
}

/**
 * The record for the wallet's secp256k1-blake160 lock with [scriptArgs] in this
 * read: script type lock, the secp256k1 code hash (any case), hash type `type`
 * and the args (any case). Null when the script is not in it. The one matcher
 * every reader of the record keys a wallet by.
 */
fun SyncState.lockRecord(scriptArgs: String): ScriptSyncState? =
    scripts.firstOrNull {
        it.scriptType == "lock" &&
            it.codeHash.equals(Script.SECP256K1_CODE_HASH, ignoreCase = true) &&
            it.hashType == "type" &&
            it.args.equals(scriptArgs, ignoreCase = true)
    }

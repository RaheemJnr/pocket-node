package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a wallet's sync really starts, from the light client's sync record
 * when it has one (sync diet step 3a).
 *
 * The start choice (see [com.rjnr.pocketnode.data.storage.SyncStartStore]) used
 * to be rewritten on every registration to the block that session resumed
 * from, so it drifted up towards the tip. The record's floor stays at the true
 * start. Convention (storage/sync_record.rs): a floor of X means the blocks
 * above X were scanned, so coverage begins at X + 1 ([ScriptSyncState.coveredFrom]).
 *
 * The record is trusted alone when it is known. Its legacy seeding is tested
 * (light-client tests/storage/legacy_seed.rs), and taking the lower of it and
 * the start choice would overclaim coverage while a rescan the user asked for
 * is running: the start choice is then lower than what the record has scanned
 * so far. Only when the record is unknown does the answer fall back to the
 * start choice.
 *
 * The record is read from [cache] ([SyncStateCache], filled by
 * [SyncStateShadowCheck]); nothing here calls the light client. An unknown
 * record (no clean read yet, an old native library, an RPC error, the script
 * missing, or no floor) falls back to the start choice and logs it, once per
 * wallet and use for the life of the process. Lines carry the wallet's
 * internal id only, never a script or address.
 */
class SyncRecordStarts(
    private val cache: SyncStateCache,
    private val logger: Logger,
) {

    /** What a start is for: the progress percentage, or a restore hint's coverage. */
    enum class Use(val label: String) {
        BASELINE("baseline"),
        COVERAGE("coverage"),
    }

    @OptIn(ExperimentalAtomicApi::class)
    private val loggedFallbacks = AtomicReference(emptySet<String>())

    /**
     * The block the progress percentage of the wallet [walletId], whose lock
     * args are [scriptArgs] (null when unknown), is measured from.
     */
    fun baselineStart(walletId: String, scriptArgs: String?, lightStart: Long?): Long? =
        start(walletId, scriptArgs, lightStart, Use.BASELINE)

    /** The first block a restore hint may claim the wallet [walletId] was scanned from. */
    fun coverageStart(walletId: String, scriptArgs: String?, lightStart: Long?): Long? =
        start(walletId, scriptArgs, lightStart, Use.COVERAGE)

    fun start(walletId: String, scriptArgs: String?, lightStart: Long?, use: Use): Long? {
        val record = scriptArgs?.let { cache.lockRecord(it) }
        val coveredFrom = record?.coveredFrom
        if (coveredFrom != null) {
            return coveredFrom
        }
        val reason = when {
            scriptArgs == null -> "no_script"
            cache.latest == null -> cache.lastFailure ?: "no_read_yet"
            record == null -> "script_missing"
            else -> "floor_null"
        }
        logFallbackOnce(walletId, use, reason)
        return lightStart
    }

    @OptIn(ExperimentalAtomicApi::class)
    private fun logFallbackOnce(walletId: String, use: Use, reason: String) {
        val key = "$walletId|${use.label}"
        while (true) {
            val current = loggedFallbacks.load()
            if (key in current) return
            if (loggedFallbacks.compareAndSet(current, current + key)) break
        }
        logger.i(TAG, "sync record fallback wallet=$walletId use=${use.label} reason=$reason")
    }

    companion object {
        private const val TAG = "SyncRecordStarts"
    }
}

package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.sync.CatchUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * What the shadow check needs from the platform's poll source to match the
 * light client's records to wallets. A snapshot, taken once per check.
 *
 * [walletIdForArgs] answers the wallet that registered a primary lock script
 * with these args, or null (a gap-limit candidate, another script, or a wallet
 * no longer in the list). Both platforms answer it from
 * `SyncCoordinator.getWalletIdForScript`, the map the progress fan-out uses.
 *
 * [progress] is every `sync_progress` row for the active network.
 */
class SyncStateCheckInputs(
    val walletIdForArgs: (String) -> String?,
    val progress: List<SyncProgressRecord>,
)

/**
 * Compares the light client's sync record (`get_sync_state`) with the values
 * the app uses today, per wallet, and logs where they disagree (sync diet
 * step 2b). Logs only: nothing the user sees, no balance, progress or send
 * decision reads from here.
 *
 * Per wallet's primary lock script it compares:
 *  - `synced_to` with the light client cursor (`get_scripts` block number)
 *    and the app's saved block (`sync_progress.localSavedBlockNumber`):
 *    [RECORD_AHEAD] when the record claims more than the cursor,
 *    [RECORD_MISSING] when there is no record but the app has a block,
 *    [RECORD_BEHIND] when it trails the larger of the two by more than
 *    [BEHIND_WINDOW] blocks;
 *  - `floor` with `sync_progress.lightStartBlockNumber`: [FLOOR_MISMATCH];
 *  - `ready_for_send` with the shared caught-up rule ([CatchUp]: fresh tip
 *    and the cursor within 10 blocks of it): [READY_DISAGREES], with the side
 *    that said ready.
 * It also logs each Rust divergence counter that went up since the last check.
 *
 * Matching is by the primary lock script only: gap-limit candidates register
 * with no wallet id, so [SyncStateCheckInputs.walletIdForArgs] does not map
 * them, and they are skipped.
 *
 * Logging: one line per wallet per kind when it appears or its side changes,
 * one when it clears, and nothing while it holds. A summary at most once an
 * hour. Lines carry the wallet's internal id and the first 8 hex characters of
 * the script hash, never an address, args or a balance.
 *
 * [check] never throws (except cancellation): every failure is logged once per
 * distinct cause and the check goes quiet until it changes.
 *
 * Not thread-safe; [com.rjnr.pocketnode.data.gateway.SyncPoller] runs one
 * check at a time.
 */
class SyncStateShadowCheck(
    private val reader: SyncStateReader,
    private val api: LightClientApi,
    private val json: Json,
    private val logger: Logger,
    private val clock: Clock,
    private val queryContext: CoroutineContext = Dispatchers.Default,
) {

    /** Active disagreements: wallet id to (kind to the side or detail that keys a change). */
    private val active = mutableMapOf<String, MutableMap<String, String>>()
    private var divergences: Map<String, Long> = emptyMap()
    private var lastFailure: String? = null
    private var lastSummaryMs: Long? = null
    private var checks = 0L
    private var lastCompared = 0

    /** Whether the check has turned itself off for this process (old native library). */
    val isDisabled: Boolean get() = reader.isDisabled

    /**
     * One comparison. [inputs] is read first, so a source with nothing to
     * offer costs no bridge call; the node must be running (status 1).
     */
    suspend fun check(inputs: suspend () -> SyncStateCheckInputs?) {
        try {
            if (reader.isDisabled) return
            val given = inputs() ?: return
            val running = withContext(queryContext) { api.status() } == STATUS_RUNNING
            if (!running) return
            // The record first, then the cursor: the cursor only moves up
            // between the two reads, so a record that reads ahead of it is
            // really ahead, not a read-order artefact.
            when (val result = reader.read()) {
                is SyncStateResult.Ok -> {
                    val (scriptsJson, tipJson) = withContext(queryContext) {
                        api.getScripts() to api.getTipHeader()
                    }
                    compare(result.state, given, parseScripts(scriptsJson), parseTip(tipJson))
                    lastFailure = null
                }
                // -32601: the reader has turned itself off and logged it once.
                is SyncStateResult.RpcError -> if (result.code != SyncStateParser.METHOD_NOT_FOUND) {
                    failed("rpc error ${result.code}")
                }
                is SyncStateResult.Unavailable -> failed("unavailable: ${result.reason}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failed("check threw ${e::class.simpleName}")
        }
    }

    private fun failed(cause: String) {
        if (cause == lastFailure) return
        lastFailure = cause
        logger.w(TAG, "sync state check skipped: $cause")
    }

    private fun compare(
        state: SyncState,
        inputs: SyncStateCheckInputs,
        cursors: List<JniScriptStatus>?,
        tip: Pair<Long, Long>?,
    ) {
        checks++
        val now = clock.nowMs()
        val rows = inputs.progress.associateBy { it.walletId }
        val tipFresh = tip != null && CatchUp.isTipFresh(now, tip.second)

        // Every lock script either side knows, keyed by the full script.
        val records = state.scripts.filter { it.scriptType == "lock" }
            .associateBy { key(it.codeHash, it.hashType, it.args) }
        val cursorBlocks = cursors.orEmpty().filter { it.scriptType == "lock" }
            .associate { key(it.script.codeHash, it.script.hashType, it.script.args) to it }
        val seen = mutableSetOf<String>()
        for (scriptKey in records.keys + cursorBlocks.keys) {
            val record = records[scriptKey]
            val status = cursorBlocks[scriptKey]
            val codeHash = record?.codeHash ?: status!!.script.codeHash
            val hashType = record?.hashType ?: status!!.script.hashType
            val args = record?.args ?: status!!.script.args
            val walletId = inputs.walletIdForArgs(args)?.takeIf { it.isNotEmpty() } ?: continue
            if (!seen.add(walletId)) continue
            val prefix = scriptHashPrefix(codeHash, hashType, args) ?: "?"
            val cursor = status?.blockNumber?.let { SyncStateParser.parseHexText(it) }
            val row = rows[walletId]
            val saved = row?.localSavedBlockNumber?.takeIf { it > 0 }
            val appReady = if (tip != null && cursor != null) tipFresh && CatchUp.isScriptCaughtUp(tip.first, cursor) else null
            val found = disagreements(record, cursor, saved, row, appReady)
            report(walletId, prefix, found, record, cursor, saved, row, appReady)
        }
        // Wallets not compared this time (unregistered, or gone) drop their state quietly.
        active.keys.retainAll(seen)
        lastCompared = seen.size

        for ((kind, count) in state.divergences) {
            val before = divergences[kind] ?: 0L
            if (count > before) logger.i(TAG, "sync state divergence $kind=$count (+${count - before})")
        }
        divergences = state.divergences

        val last = lastSummaryMs
        if (last == null || now - last >= SUMMARY_INTERVAL_MS) {
            lastSummaryMs = now
            val byKind = active.values.flatMap { it.keys }.groupingBy { it }.eachCount().sorted()
            logger.i(
                TAG,
                "sync state summary checks=$checks wallets=$lastCompared disagreements=$byKind " +
                    "divergences=${divergences.sorted()}",
            )
        }
    }

    /** Kind to the detail whose change is worth a new line. */
    private fun disagreements(
        record: ScriptSyncState?,
        cursor: Long?,
        saved: Long?,
        row: SyncProgressRecord?,
        appReady: Boolean?,
    ): Map<String, String> {
        val found = mutableMapOf<String, String>()
        val syncedTo = record?.syncedTo
        if (syncedTo == null) {
            if ((cursor ?: 0L) > 0L || saved != null) found[RECORD_MISSING] = ""
        } else {
            if (cursor != null && syncedTo > cursor) found[RECORD_AHEAD] = ""
            val reference = maxOf(cursor ?: 0L, saved ?: 0L)
            if (reference - syncedTo > BEHIND_WINDOW) found[RECORD_BEHIND] = ""
        }
        val floor = record?.floor
        if (floor != null && row != null && floor != row.lightStartBlockNumber) found[FLOOR_MISMATCH] = ""
        val ready = record?.readyForSend
        if (ready != null && appReady != null && ready != appReady) {
            found[READY_DISAGREES] = if (ready) "record_ready" else "app_ready"
        }
        return found
    }

    private fun report(
        walletId: String,
        prefix: String,
        found: Map<String, String>,
        record: ScriptSyncState?,
        cursor: Long?,
        saved: Long?,
        row: SyncProgressRecord?,
        appReady: Boolean?,
    ) {
        val previous = active.getOrPut(walletId) { mutableMapOf() }
        for ((kind, detail) in found) {
            if (previous[kind] == detail) continue
            previous[kind] = detail
            val side = if (detail.isEmpty()) "" else " ready=$detail"
            logger.i(
                TAG,
                "sync state disagrees wallet=$walletId script=$prefix kind=$kind$side " +
                    "synced_to=${record?.syncedTo} cursor=$cursor saved=$saved floor=${record?.floor} " +
                    "light_start=${row?.lightStartBlockNumber} record_ready=${record?.readyForSend} app_ready=$appReady",
            )
        }
        val cleared = previous.keys.filter { it !in found }
        for (kind in cleared) {
            previous.remove(kind)
            logger.i(TAG, "sync state agrees again wallet=$walletId script=$prefix kind=$kind")
        }
    }

    private fun <V> Map<String, V>.sorted(): String =
        entries.sortedBy { it.key }.joinToString(",", "{", "}") { "${it.key}=${it.value}" }

    private fun key(codeHash: String, hashType: String, args: String) =
        "${codeHash.lowercase()}|$hashType|${args.lowercase()}"

    private fun parseScripts(raw: String?): List<JniScriptStatus>? = raw?.let {
        try {
            json.decodeFromString<List<JniScriptStatus>>(it)
        } catch (e: Exception) {
            null
        }
    }

    /** Tip number and header timestamp (ms), or null. */
    private fun parseTip(raw: String?): Pair<Long, Long>? = raw?.let {
        try {
            val header = json.decodeFromString<JniHeaderView>(it)
            val number = SyncStateParser.parseHexText(header.number) ?: return null
            val timestamp = SyncStateParser.parseHexText(header.timestamp) ?: return null
            number to timestamp
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "SyncStateCheck"
        private const val STATUS_RUNNING = 1

        const val RECORD_AHEAD = "record_ahead"
        const val RECORD_MISSING = "record_missing"
        const val RECORD_BEHIND = "record_behind"
        const val FLOOR_MISMATCH = "floor_mismatch"
        const val READY_DISAGREES = "ready_disagrees"

        /** How far the record may trail the app's block before it is worth a line. */
        const val BEHIND_WINDOW = 1_000L

        /** At most one summary line an hour. */
        const val SUMMARY_INTERVAL_MS = 60 * 60 * 1_000L
    }
}

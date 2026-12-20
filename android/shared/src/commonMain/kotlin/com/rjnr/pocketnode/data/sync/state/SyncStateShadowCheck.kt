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
 * Inputs per wallet's primary lock script: the record (`synced_to`, `floor`,
 * `ready_for_send`), the light client cursor (`get_scripts` block number), the
 * app's saved block (`sync_progress.localSavedBlockNumber`, ignored when 0) and
 * light start (`sync_progress.lightStartBlockNumber`). The labels:
 *  - [RECORD_AHEAD]: `synced_to` is above the cursor. The record is read before
 *    the cursor and the cursor normally only moves up, but a registration
 *    rewind moves it down, so a check that lands during a re-registration can
 *    see this with nothing wrong. Logged only after [AHEAD_CHECKS]
 *    consecutive checks.
 *  - [RECORD_MISSING]: `synced_to` is null (no record the light client can
 *    prove, or the script is not in the record list) while the cursor is above
 *    0 or the app has a saved block.
 *  - [RECORD_BEHIND]: `synced_to` is more than [BEHIND_WINDOW] blocks below
 *    max(cursor, saved block). The saved block is the highest cursor the app
 *    has seen, so this also fires after a rewind the record followed.
 *  - [FLOOR_MISMATCH]: `floor` differs from the light start. Expected where
 *    the light client clamped a requested start or kept an earlier one and
 *    the app still holds the start it asked for.
 *  - [READY_DISAGREES]: `ready_for_send` differs from the shared caught-up rule
 *    ([CatchUp]: tip header within 10 minutes of now and the cursor within 10
 *    blocks of the tip); the line says which side said ready. The two rules
 *    differ near the tip by design (Rust also waits for matched blocks, the
 *    app rule also needs a fresh tip), so it is logged only after
 *    [READY_CHECKS] consecutive checks, and every change of the comparison is
 *    counted in the summary as `ready_flips` instead of logged.
 * It also logs each Rust divergence counter that went up since the last check.
 *
 * Matching is by the primary lock script only: gap-limit candidates register
 * with no wallet id, so [SyncStateCheckInputs.walletIdForArgs] does not map
 * them, and they are skipped.
 *
 * Logging: one line per wallet per kind when it is confirmed or its side
 * changes, one when it clears, and nothing while it holds. A summary at most
 * once an hour, with counts and the `get_sync_state` call time in ms
 * (min/max/last) since the previous summary, which shows the Rust hold time.
 * Lines carry the wallet's internal id only, never a script, script hash,
 * address, args or balance.
 *
 * [check] never throws (except cancellation). A failure is logged when its
 * cause differs from the last one logged, or an hour after the same cause.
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

    /** A disagreement seen on [count] consecutive checks with the same [detail]. */
    private class Streak(val detail: String, val count: Int)

    /** Per wallet: the streak of each kind seen on the last check. */
    private val pending = mutableMapOf<String, MutableMap<String, Streak>>()

    /** Per wallet: the kinds logged as disagreeing, with their detail. */
    private val logged = mutableMapOf<String, MutableMap<String, String>>()

    /** Per wallet: the last known ready comparison ("agree", "record_ready" or "app_ready"). */
    private val readyComparison = mutableMapOf<String, String>()

    private var divergences: Map<String, Long> = emptyMap()
    private var lastFailure: String? = null
    private var lastFailureMs = 0L
    private var lastSummaryMs: Long? = null
    private var checks = 0L
    private var lastCompared = 0

    // Since the last summary.
    private var readyFlips = 0
    private var rpcMinMs: Long? = null
    private var rpcMaxMs: Long? = null
    private var rpcLastMs: Long? = null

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
            // The record first, then the cursor; see RECORD_AHEAD for when the
            // cursor can still move down in between.
            val startMs = clock.nowMs()
            val result = reader.read()
            recordRpcTime(clock.nowMs() - startMs)
            when (result) {
                is SyncStateResult.Ok -> {
                    val (scriptsJson, tipJson) = withContext(queryContext) {
                        api.getScripts() to api.getTipHeader()
                    }
                    compare(result.state, given, parseScripts(scriptsJson), parseTip(tipJson))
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

    private fun recordRpcTime(ms: Long) {
        val took = ms.coerceAtLeast(0L)
        rpcLastMs = took
        rpcMinMs = minOf(rpcMinMs ?: took, took)
        rpcMaxMs = maxOf(rpcMaxMs ?: took, took)
    }

    private fun failed(cause: String) {
        val now = clock.nowMs()
        if (cause == lastFailure && now - lastFailureMs in 0 until FAILURE_REPEAT_MS) return
        lastFailure = cause
        lastFailureMs = now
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
            val args = record?.args ?: status!!.script.args
            val walletId = inputs.walletIdForArgs(args)?.takeIf { it.isNotEmpty() } ?: continue
            if (!seen.add(walletId)) continue
            val cursor = status?.blockNumber?.let { SyncStateParser.parseHexText(it) }
            val row = rows[walletId]
            val saved = row?.localSavedBlockNumber?.takeIf { it > 0 }
            val appReady = if (tip != null && cursor != null) tipFresh && CatchUp.isScriptCaughtUp(tip.first, cursor) else null
            countReadyFlip(walletId, record?.readyForSend, appReady)
            val found = disagreements(record, cursor, saved, row, appReady)
            report(walletId, found, record, cursor, saved, row, appReady)
        }
        // Wallets not compared this time (unregistered, or gone) drop their state quietly.
        pending.keys.retainAll(seen)
        logged.keys.retainAll(seen)
        readyComparison.keys.retainAll(seen)
        lastCompared = seen.size

        for ((kind, count) in state.divergences) {
            val before = divergences[kind] ?: 0L
            if (count > before) logger.i(TAG, "sync state divergence $kind=$count (+${count - before})")
        }
        divergences = state.divergences

        val last = lastSummaryMs
        if (last == null || now - last >= SUMMARY_INTERVAL_MS || now < last) {
            lastSummaryMs = now
            val byKind = logged.values.flatMap { it.keys }.groupingBy { it }.eachCount().sorted()
            logger.i(
                TAG,
                "sync state summary checks=$checks wallets=$lastCompared disagreements=$byKind " +
                    "ready_flips=$readyFlips rpc_ms=${rpcMinMs ?: "-"}/${rpcMaxMs ?: "-"}/${rpcLastMs ?: "-"} " +
                    "divergences=${divergences.sorted()}",
            )
            readyFlips = 0
            rpcMinMs = null
            rpcMaxMs = null
        }
    }

    /** Count a change of the ready comparison between two known states. */
    private fun countReadyFlip(walletId: String, recordReady: Boolean?, appReady: Boolean?) {
        if (recordReady == null || appReady == null) return
        val current = when {
            recordReady == appReady -> "agree"
            recordReady -> "record_ready"
            else -> "app_ready"
        }
        val before = readyComparison.put(walletId, current)
        if (before != null && before != current) readyFlips++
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
        found: Map<String, String>,
        record: ScriptSyncState?,
        cursor: Long?,
        saved: Long?,
        row: SyncProgressRecord?,
        appReady: Boolean?,
    ) {
        val streaks = pending.getOrPut(walletId) { mutableMapOf() }
        val shown = logged.getOrPut(walletId) { mutableMapOf() }
        for ((kind, detail) in found) {
            val before = streaks[kind]
            val count = if (before != null && before.detail == detail) before.count + 1 else 1
            streaks[kind] = Streak(detail, count)
            if (count < checksBeforeLogging(kind) || shown[kind] == detail) continue
            shown[kind] = detail
            val side = if (detail.isEmpty()) "" else " ready=$detail"
            logger.i(
                TAG,
                "sync state disagrees wallet=$walletId kind=$kind$side " +
                    "synced_to=${record?.syncedTo} cursor=$cursor saved=$saved floor=${record?.floor} " +
                    "light_start=${row?.lightStartBlockNumber} record_ready=${record?.readyForSend} app_ready=$appReady",
            )
        }
        streaks.keys.retainAll(found.keys)
        val cleared = shown.keys.filter { it !in found }
        for (kind in cleared) {
            shown.remove(kind)
            logger.i(TAG, "sync state agrees again wallet=$walletId kind=$kind")
        }
    }

    private fun checksBeforeLogging(kind: String): Int = when (kind) {
        READY_DISAGREES -> READY_CHECKS
        RECORD_AHEAD -> AHEAD_CHECKS
        else -> 1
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

        /** Consecutive checks a ready disagreement must hold before it is logged. */
        const val READY_CHECKS = 3

        /** Consecutive checks a record ahead of the cursor must hold before it is logged. */
        const val AHEAD_CHECKS = 2

        /** At most one summary line an hour. */
        const val SUMMARY_INTERVAL_MS = 60 * 60 * 1_000L

        /** The same failure is logged again at most once an hour. */
        const val FAILURE_REPEAT_MS = 60 * 60 * 1_000L
    }
}

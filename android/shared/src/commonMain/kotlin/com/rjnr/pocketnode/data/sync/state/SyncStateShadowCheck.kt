package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncStartStore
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
 * step 2b). It fills the [SyncStateCache] and, when a wallet's proven record
 * floor is below its start choice, lowers that choice (see
 * [lowerStartChoice], sync diet step 4). Nothing else it does changes state:
 * no balance, progress or send decision reads from here.
 *
 * Inputs per wallet's primary lock script, from one `get_sync_state` read
 * (one hold of the light client store, so they describe one state): the
 * record (`synced_to`, `floor`, `ready_for_send`, `tip`) and `legacy_cursor`,
 * the script's cursor (what `get_scripts` reports as its block number). From
 * the app: the saved block (`sync_progress.localSavedBlockNumber`, ignored
 * when 0) and light start (`sync_progress.lightStartBlockNumber`). The only
 * separate reads are the tip header (for its timestamp) and `get_scripts`
 * (only to notice a registered script the record list does not have).
 *
 * Each kind is decided only when its inputs were read; otherwise it keeps its
 * previous state and streak, so a failed or partial read never clears a
 * disagreement or logs "agrees again". The labels:
 *  - [RECORD_AHEAD]: `synced_to` is above `legacy_cursor`. Needs both.
 *    Logged only after [AHEAD_CHECKS] consecutive checks.
 *  - [RECORD_MISSING]: `synced_to` is null while `legacy_cursor` is above 0 or
 *    the app has a saved block, or the script is registered (in `get_scripts`)
 *    but not in the record list. That last case compares two reads, and a
 *    script registered or dropped between them looks the same, so this kind is
 *    logged only after [MISSING_CHECKS] consecutive checks.
 *  - [RECORD_BEHIND]: `synced_to` is more than [BEHIND_WINDOW] blocks below
 *    max(`legacy_cursor`, saved block). Needs both record values. The saved
 *    block is the highest cursor the app has seen, so this also fires after a
 *    rewind the record followed.
 *  - [FLOOR_MISMATCH]: `floor` differs from the light start. Needs both.
 *    Expected where the light client clamped a requested start or kept an
 *    earlier one and the app still holds the start it asked for.
 *  - [READY_DISAGREES]: `ready_for_send` differs from the shared caught-up rule
 *    ([CatchUp]: tip header within 10 minutes of now and `legacy_cursor`
 *    within 10 blocks of the record's `tip`); the line says which side said
 *    ready. Needs `ready_for_send`, `legacy_cursor` and a readable tip header.
 *    The two rules differ near the tip by design (Rust also waits for matched
 *    blocks, the app rule also needs a fresh tip), so it is logged only after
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
    /**
     * Where each read lands for the code that acts on the record (progress
     * baseline, restore hint coverage; see [SyncRecordStarts]): a clean read
     * replaces the cached one, a failed read only records why. Null keeps
     * the check logs-only, as in tests that do not care.
     */
    private val cache: SyncStateCache? = null,
    /**
     * Where a wallet's start choice is lowered to its proven record (see
     * [lowerStartChoice]). Null (the default) lowers nothing.
     */
    private val startStore: SyncStartStore? = null,
) {

    /** Per wallet: the cache generation and lowest floor handled by this process. */
    private val lowered = mutableMapOf<String, Pair<Long, Long>>()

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
            // Taken before the read: a registration that invalidates the
            // cache while this read is in flight makes it publish nothing.
            val generation = cache?.generation ?: 0L
            val startMs = clock.nowMs()
            val result = reader.read()
            recordRpcTime(clock.nowMs() - startMs)
            var published = true
            when (result) {
                is SyncStateResult.Ok ->
                    published = cache?.recordSuccess(result.state, clock.nowMs(), generation) ?: true
                is SyncStateResult.RpcError -> cache?.recordFailure(
                    if (result.code == SyncStateParser.METHOD_NOT_FOUND) {
                        SyncStateCache.FAILURE_METHOD_MISSING
                    } else {
                        SyncStateCache.FAILURE_RPC_ERROR
                    },
                    generation,
                )
                is SyncStateResult.Unavailable -> cache?.recordFailure(SyncStateCache.FAILURE_UNAVAILABLE, generation)
            }
            when (result) {
                is SyncStateResult.Ok -> {
                    val (scriptsJson, tipJson) = withContext(queryContext) {
                        api.getScripts() to api.getTipHeader()
                    }
                    compare(result.state, given, parseScripts(scriptsJson), parseTip(tipJson), published, generation)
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

    private suspend fun compare(
        state: SyncState,
        inputs: SyncStateCheckInputs,
        cursors: List<JniScriptStatus>?,
        tip: Pair<Long, Long>?,
        published: Boolean,
        generation: Long,
    ) {
        checks++
        val now = clock.nowMs()
        val rows = inputs.progress.associateBy { it.walletId }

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
            val row = rows[walletId]
            if (published) lowerStartChoice(walletId, record, row, generation)
            val saved = row?.localSavedBlockNumber?.takeIf { it > 0 }
            val cursor = record?.legacyCursor
            val appReady = if (record != null && tip != null && cursor != null) {
                CatchUp.isTipFresh(now, tip.second) && CatchUp.isScriptCaughtUp(record.tip, cursor)
            } else {
                null
            }
            countReadyFlip(walletId, record?.readyForSend, appReady)
            val decided = decide(record, saved, row, appReady)
            report(walletId, decided, record, saved, row, appReady)
        }
        // Wallets not compared this time (unregistered, or gone) drop their
        // state quietly, but only when the registered list was read: a failed
        // get_scripts read leaves a wallet known only from it undecided.
        if (cursors != null) {
            pending.keys.retainAll(seen)
            logged.keys.retainAll(seen)
            readyComparison.keys.retainAll(seen)
        }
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

    /**
     * Lowers the wallet's start choice to its proven record's floor when the
     * choice sits above it: older builds let the choice drift up to the saved
     * point, and the record's floor is the true start. The start choice means
     * "the lowest block this wallet's history must cover", not the user's
     * latest pick, so a start the user later raises is lowered back to the
     * floor too; that only costs extra scanning after a store set-aside.
     *
     * Never raises it, and writes nothing for an unknown or unproven record
     * (no floor or no `synced_to`). A floor of X means blocks above X were
     * scanned and a registration at X seeds floor X (storage/sync_record.rs),
     * so registering from the lowered choice rescans from the same place.
     * Skipped when the cache moved on since this read began ([generation]): a
     * registration set a start exactly and the read is superseded. Checked
     * right before the write, which comes after the other bridge reads.
     *
     * The current value is read first, so a wallet with no row, or a start
     * already at or below the floor, costs no UPDATE, and a line is logged
     * only when the stored value is about to change. Each wallet is remembered
     * per process with the cache generation and lowest floor handled; a lower
     * floor, or a new generation (a registration may have raised the start),
     * is handled again.
     * A failure is logged and ignored: the read has already been published.
     */
    private suspend fun lowerStartChoice(
        walletId: String,
        record: ScriptSyncState?,
        row: SyncProgressRecord?,
        generation: Long,
    ) {
        val store = startStore ?: return
        val floor = record?.floor ?: return
        if (record.syncedTo == null || row == null) return
        val before = lowered[walletId]
        if (before != null && before.first == generation && floor >= before.second) return
        try {
            if (cache != null && cache.generation != generation) return
            val current = store.get(walletId, row.network)
            if (current == null || current <= floor) {
                lowered[walletId] = generation to floor
                return
            }
            if (cache != null && cache.generation != generation) return
            if (store.lower(walletId, row.network, floor, clock.nowMs()) > 0) {
                lowered[walletId] = generation to floor
                logger.i(TAG, "start choice lowered wallet=$walletId from=$current to=$floor")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(TAG, "start choice not lowered wallet=$walletId: ${e::class.simpleName}")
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

    /**
     * Each kind whose inputs were read: null when it agrees, otherwise the
     * detail whose change is worth a new line. A kind that could not be
     * decided is absent.
     */
    private fun decide(
        record: ScriptSyncState?,
        saved: Long?,
        row: SyncProgressRecord?,
        appReady: Boolean?,
    ): Map<String, String?> {
        val decided = mutableMapOf<String, String?>()
        if (record == null) {
            // Registered (get_scripts) but not in the record list.
            decided[RECORD_MISSING] = ""
            return decided
        }
        val syncedTo = record.syncedTo
        val cursor = record.legacyCursor
        decided[RECORD_MISSING] = if (syncedTo == null && ((cursor ?: 0L) > 0L || saved != null)) "" else null
        if (syncedTo != null && cursor != null) {
            decided[RECORD_AHEAD] = if (syncedTo > cursor) "" else null
            decided[RECORD_BEHIND] = if (maxOf(cursor, saved ?: 0L) - syncedTo > BEHIND_WINDOW) "" else null
        }
        val floor = record.floor
        if (floor != null && row != null) {
            decided[FLOOR_MISMATCH] = if (floor != row.lightStartBlockNumber) "" else null
        }
        val ready = record.readyForSend
        if (ready != null && appReady != null) {
            decided[READY_DISAGREES] = when {
                ready == appReady -> null
                ready -> "record_ready"
                else -> "app_ready"
            }
        }
        return decided
    }

    private fun report(
        walletId: String,
        decided: Map<String, String?>,
        record: ScriptSyncState?,
        saved: Long?,
        row: SyncProgressRecord?,
        appReady: Boolean?,
    ) {
        val streaks = pending.getOrPut(walletId) { mutableMapOf() }
        val shown = logged.getOrPut(walletId) { mutableMapOf() }
        for ((kind, detail) in decided) {
            if (detail == null) {
                // Read and agreeing: the only way a kind clears.
                streaks.remove(kind)
                if (shown.remove(kind) != null) {
                    logger.i(TAG, "sync state agrees again wallet=$walletId kind=$kind")
                }
                continue
            }
            val before = streaks[kind]
            val count = if (before != null && before.detail == detail) before.count + 1 else 1
            streaks[kind] = Streak(detail, count)
            if (count < checksBeforeLogging(kind) || shown[kind] == detail) continue
            shown[kind] = detail
            val side = if (detail.isEmpty()) "" else " ready=$detail"
            logger.i(
                TAG,
                "sync state disagrees wallet=$walletId kind=$kind$side " +
                    "synced_to=${record?.syncedTo} cursor=${record?.legacyCursor} saved=$saved floor=${record?.floor} " +
                    "light_start=${row?.lightStartBlockNumber} record_ready=${record?.readyForSend} app_ready=$appReady",
            )
        }
        // Undecided kinds keep their streak and logged state as they were.
    }

    private fun checksBeforeLogging(kind: String): Int = when (kind) {
        READY_DISAGREES -> READY_CHECKS
        RECORD_AHEAD -> AHEAD_CHECKS
        RECORD_MISSING -> MISSING_CHECKS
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

        /** Consecutive checks a missing record must hold before it is logged. */
        const val MISSING_CHECKS = 2

        /** At most one summary line an hour. */
        const val SUMMARY_INTERVAL_MS = 60 * 60 * 1_000L

        /** The same failure is logged again at most once an hour. */
        const val FAILURE_REPEAT_MS = 60 * 60 * 1_000L
    }
}

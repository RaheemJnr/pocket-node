package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniRemoteNode
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/**
 * A bounded, read-only wait for the light client to catch up with the chain.
 *
 * Background handlers (iOS BGAppRefresh, the Android catch-up worker) and the
 * startup reconciler's ready gate use it to answer one question inside a
 * deadline: is the node on a fresh tip with every watched script within 10
 * blocks of it?
 *
 * It only reads. It never starts, stops, registers scripts or sends: the
 * caller owns the node's lifecycle, and a background handler must not stop a
 * node the next foreground still needs.
 *
 * Each poll reads the tip header once and the registered scripts once, straight
 * off [lightClient], so the tip number and its freshness always come from the
 * same header and a failed (null) scripts read is told apart from an empty one.
 *
 * [queryContext] is where those blocking bridge reads run. iOS keeps the
 * default ([Dispatchers.Default]); a JVM caller that wants the reads on
 * `Dispatchers.IO` passes it explicitly.
 */
class CatchUp(
    private val lightClient: LightClientApi,
    private val json: Json,
    private val logger: Logger,
    private val clock: Clock,
    private val pollMs: Long = 1_000,
    private val queryContext: CoroutineContext = Dispatchers.Default,
) {
    enum class Outcome { CAUGHT_UP, DEADLINE, NODE_NOT_READY, NO_SCRIPTS }

    data class Result(
        val outcome: Outcome,
        val tipFresh: Boolean,
        val tipStart: Long,
        val tipEnd: Long,
        val minScriptStart: Long,
        val minScriptEnd: Long,
        val peersMax: Int,
        val elapsedMs: Long,
    )

    /**
     * Wait until the tip is fresh and every script in [scriptArgs] (null means
     * every registered script) is within 10 blocks of it, or until
     * [deadlineEpochMs] minus a 2 s margin, whichever comes first.
     *
     * A [scriptArgs] entry that is not registered keeps the run from reporting
     * CAUGHT_UP. NO_SCRIPTS is returned only after [EMPTY_READS_FOR_NO_SCRIPTS]
     * consecutive successful reads that matched nothing; a failed (null) read
     * never counts.
     *
     * [nodeReady] is awaited first and bounded by the same deadline; an
     * exception from it (other than cancellation) is NODE_NOT_READY.
     *
     * The deadline is soft. A blocking bridge read cannot be interrupted, so a
     * single read longer than the 2 s margin overruns it. Callers (the iOS
     * handler) keep their own expiry.
     */
    suspend fun run(
        deadlineEpochMs: Long,
        nodeReady: suspend () -> Boolean,
        scriptArgs: Set<String>? = null,
    ): Result {
        val startMs = clock.nowMs()
        var tipFresh = false
        var tipStart = -1L
        var tipEnd = 0L
        var minStart = -1L
        var minEnd = 0L
        var peersMax = 0
        var emptyReads = 0
        var outcome: Outcome? = null

        val budget = deadlineEpochMs - startMs - MARGIN_MS
        withTimeoutOrNull(budget) {
            val ready = try {
                nodeReady()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(TAG, "nodeReady failed: ${e.message}")
                false
            }
            if (!ready) {
                outcome = Outcome.NODE_NOT_READY
                return@withTimeoutOrNull
            }
            while (true) {
                val read = try {
                    withContext(queryContext) {
                        Triple(lightClient.getTipHeader(), lightClient.getScripts(), lightClient.getPeers())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.w(TAG, "Chain read unavailable: ${e.message}")
                    null
                }
                if (read != null) {
                    val (tipJson, scriptsJson, peersJson) = read
                    peersMax = maxOf(peersMax, peerCount(peersJson))
                    val tip = parseTip(tipJson)
                    val scripts = parseScripts(scriptsJson)
                    if (tip != null) {
                        tipFresh = isTipFresh(clock.nowMs(), tip.second)
                        if (tipStart < 0) tipStart = tip.first
                        tipEnd = tip.first
                    }
                    if (scripts != null) {
                        val targets = scripts.filter {
                            it.scriptType == "lock" && (scriptArgs == null || it.script.args in scriptArgs)
                        }
                        if (targets.isEmpty()) {
                            if (++emptyReads >= EMPTY_READS_FOR_NO_SCRIPTS) {
                                outcome = Outcome.NO_SCRIPTS
                                return@withTimeoutOrNull
                            }
                        } else {
                            emptyReads = 0
                            val blocks = targets.map { blockOf(it.blockNumber) }
                            val min = blocks.min()
                            if (minStart < 0) minStart = min
                            minEnd = min
                            val allRegistered = scriptArgs == null ||
                                targets.map { it.script.args }.toSet().containsAll(scriptArgs)
                            if (tip != null && tipFresh && allRegistered &&
                                blocks.all { isScriptCaughtUp(tip.first, it) }
                            ) {
                                outcome = Outcome.CAUGHT_UP
                                return@withTimeoutOrNull
                            }
                        }
                    }
                }
                delay(pollMs)
            }
        }
        return Result(
            outcome = outcome ?: Outcome.DEADLINE,
            tipFresh = tipFresh,
            tipStart = tipStart.coerceAtLeast(0L),
            tipEnd = tipEnd,
            minScriptStart = minStart.coerceAtLeast(0L),
            minScriptEnd = minEnd,
            peersMax = peersMax,
            elapsedMs = (clock.nowMs() - startMs).coerceAtLeast(0L),
        )
    }

    private fun blockOf(hex: String): Long = hex.removePrefix("0x").toLongOrNull(16) ?: 0L

    /** Tip number and header timestamp (ms), or null when unreadable. */
    private fun parseTip(tipJson: String?): Pair<Long, Long>? {
        if (tipJson == null) return null
        return try {
            val h = json.decodeFromString<JniHeaderView>(tipJson)
            val number = h.number.removePrefix("0x").toLongOrNull(16) ?: return null
            val ts = h.timestamp.removePrefix("0x").toLongOrNull(16) ?: return null
            number to ts
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** The registered scripts, or null when the read failed. */
    private fun parseScripts(scriptsJson: String?): List<JniScriptStatus>? {
        if (scriptsJson == null) return null
        return try {
            json.decodeFromString<List<JniScriptStatus>>(scriptsJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun peerCount(peersJson: String?): Int {
        if (peersJson == null) return 0
        return try {
            json.decodeFromString<List<JniRemoteNode>>(peersJson).size
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            0
        }
    }

    companion object {
        /**
         * The one tip-freshness rule: the tip header's timestamp is within 10 minutes of the wall
         * clock, in either direction. The background event detector uses it too, so what "fresh"
         * means cannot drift between the two.
         */
        internal fun isTipFresh(nowMs: Long, tipTimestampMs: Long): Boolean =
            abs(nowMs - tipTimestampMs) <= FRESH_TIP_MS

        /**
         * The one per-script caught-up rule: the script's synced-to block is within 10 blocks
         * of the tip, in either direction. The sync state shadow check compares the light
         * client's `ready_for_send` against it.
         */
        internal fun isScriptCaughtUp(tipNumber: Long, scriptBlock: Long): Boolean =
            abs(tipNumber - scriptBlock) <= WITHIN_BLOCKS

        private const val TAG = "CatchUp"
        private const val MARGIN_MS = 2_000L
        private const val FRESH_TIP_MS = 10 * 60 * 1_000L
        private const val WITHIN_BLOCKS = 10L
        private const val EMPTY_READS_FOR_NO_SCRIPTS = 3
    }
}

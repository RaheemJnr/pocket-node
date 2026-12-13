package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.TipSource
import com.rjnr.pocketnode.data.gateway.models.Transaction
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.send.InFlightSends
import com.rjnr.pocketnode.data.send.SendPipeline
import com.rjnr.pocketnode.data.send.hasSendInclusionFor
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

/**
 * Drives `pending_broadcasts` rows to terminal states via the
 * Neuron-style Monitor pattern (#94) adapted to CKB.
 *
 *   - Primary trigger: light-client tip events ([TipSource.tipFlow]).
 *   - Fallback timer: 15s loop. Defensive — tip events stalling would
 *     otherwise leave rows stuck.
 *   - Both routes call [checkAll], internally idempotent (CAS UPDATEs
 *     guard against tip-event vs fallback-timer races).
 *
 * Foreground-gated: skips checkAll when not at least STARTED.
 * Phase A is foreground-only by design; cold-start recovery
 * (`StartupReconciler`) handles process death.
 *
 * Moved to `commonMain` with the send pipeline. The only Android piece left behind is
 * [LifecycleProvider]'s real implementation, which reads
 * `ProcessLifecycleOwner`; iOS supplies its own from the scene phase.
 */
class BroadcastWatchdog(
    private val pendingBroadcasts: PendingBroadcastStore,
    private val statusGateway: TransactionStatusGateway,
    private val transactions: TransactionStore,
    private val tipSource: TipSource,
    private val lifecycleProvider: LifecycleProvider,
    dispatcher: CoroutineDispatcher,
    private val logger: Logger,
    private val clock: Clock = SystemClock,
    /** Null keeps the pre-rebroadcast behaviour (observe only). */
    val rebroadcaster: TxRebroadcaster? = null,
    /** Null means no conflict proof is ever sought, so a stuck row is only ever resent. */
    val conflictProbe: InputConflictProbe? = null,
    /** Shared with [SendPipeline]: a row it is still submitting is never ours to resend. */
    private val inFlight: InFlightSends = InFlightSends(),
) {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val checkMutex = Mutex()
    private val lastPoll = mutableMapOf<String, Long>()
    // Per-process resend bookkeeping, bounded to active rows like [lastPoll].
    // Rows whose conflict lookup is running outside [checkMutex]. Touched only under it.
    private val probing = mutableSetOf<String>()
    private val uncommittedChecks = mutableMapOf<String, Int>()
    private val resendOwed = mutableSetOf<String>()
    private val jsonParser = Json { ignoreUnknownKeys = true }
    private var tipJob: Job? = null
    private var fallbackJob: Job? = null

    fun start() {
        if (tipJob != null) return  // idempotent
        tipJob = scope.launch {
            tipSource.tipFlow.collect { tip ->
                if (!lifecycleProvider.isAtLeastStarted()) return@collect
                val (walletId, network) = tipSource.activeWalletAndNetworkOrNull() ?: return@collect
                checkAll(currentTip = tip, walletId = walletId, network = network)
            }
        }
        fallbackJob = scope.launch {
            while (true) {
                delay(FALLBACK_INTERVAL_MS)
                if (!lifecycleProvider.isAtLeastStarted()) continue
                try {
                    val tip = tipSource.fetchAndPublishTip()
                    val (walletId, network) = tipSource.activeWalletAndNetworkOrNull()
                        ?: continue
                    checkAll(currentTip = tip, walletId = walletId, network = network)
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) { logger.w(TAG, "fallback checkAll: ${e.message}") }
            }
        }
    }

    fun stop() {
        tipJob?.cancel(); tipJob = null
        fallbackJob?.cancel(); fallbackJob = null
    }

    /** A row the conflict lookup is still running for; its observation is written once the lookup returns. */
    private class ProbeJob(val row: PendingBroadcastRecord, val result: TxFetchResult)

    private fun isCurrent(context: Pair<String, String>) =
        lifecycleProvider.isAtLeastStarted() && tipSource.activeWalletAndNetworkOrNull() == context

    /**
     * One foreground pass. Height never establishes rejection.
     *
     * Reads and writes run under [checkMutex]; the conflict lookup, which can block in the light
     * client for longer than its timeout can interrupt, runs outside it. Once it returns the mutex is
     * taken again and the row is re-read before anything is written, because the row may have
     * confirmed, failed or been resent meanwhile.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun checkAll(currentTip: Long, walletId: String, network: String) {
        val context = walletId to network
        val jobs = mutableListOf<ProbeJob>()
        val resentThisPass = mutableSetOf<String>()
        try {
            checkMutex.withLock { observePass(walletId, network, context, jobs, resentThisPass) }
            val probe = conflictProbe
            if (jobs.isEmpty() || probe == null || !isCurrent(context)) return
            val proofs = coroutineScope {
                jobs.map { job -> async { lookup(probe, job.row) } }.awaitAll()
            }
            checkMutex.withLock { settleProbed(jobs, proofs, walletId, network, context, resentThisPass) }
        } finally {
            if (jobs.isNotEmpty()) withContext(NonCancellable) {
                checkMutex.withLock { jobs.forEach { probing.remove(it.row.txHash) } }
            }
        }
    }

    private suspend fun lookup(probe: InputConflictProbe, row: PendingBroadcastRecord): InputConflict? =
        try { withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { probe.findConflict(row) }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { null }

    private suspend fun observePass(
        walletId: String, network: String, context: Pair<String, String>,
        jobs: MutableList<ProbeJob>, resentThisPass: MutableSet<String>,
    ) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(context)) return
        val rows = try { pendingBroadcasts.getActive(walletId, network)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            logger.w(TAG, "Active broadcasts unavailable: ${e.message}")
            return
        }
        // Bound bookkeeping to currently active rows, not the lifetime history.
        val activeHashes = rows.map { it.txHash }.toSet()
        lastPoll.keys.retainAll(activeHashes)
        uncommittedChecks.keys.retainAll(activeHashes)
        resendOwed.retainAll(activeHashes)
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(context)) return
            // A lookup for this row is still running from an earlier pass.
            if (row.txHash in probing) continue
            val now = clock.nowMs()
            val interval = if (now - row.createdAt >= SLOW_AFTER_MS) SLOW_INTERVAL_MS else FALLBACK_INTERVAL_MS
            val last = lastPoll[row.txHash]
            if (last != null && now >= last && now - last < interval) continue
            lastPoll[row.txHash] = now
            try {
                val result = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { statusGateway.fetch(row.txHash) } ?: TxFetchResult.Exception
                currentCoroutineContext().ensureActive()
                if (!isCurrent(context)) return
                // A row the node does not have, or only holds in its own pool, may never have relayed.
                // Same bytes, same hash, same inputs: resending cannot double spend and needs no key.
                if (result == TxFetchResult.NotFound || result == TxFetchResult.InPool) {
                    if (reviewUncommitted(row, result, walletId, network, resentThisPass, context)) {
                        jobs.add(ProbeJob(row, result))
                        continue
                    }
                }
                if (!isCurrent(context)) return
                write(row, result, null)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                logger.w(TAG, "checkAll: row ${row.txHash} failed: ${e.message}")
            }
        }
    }

    /** Commits what a pass observed about [row], or its conflict proof, to exactly the snapshot it read. */
    private suspend fun write(row: PendingBroadcastRecord, result: TxFetchResult, conflict: InputConflict?) {
        val next = when {
            conflict != null -> "FAILED"
            else -> when (result) {
                is TxFetchResult.OnChain -> "CONFIRMED"
                TxFetchResult.Rejected -> "FAILED"
                TxFetchResult.InPool -> "BROADCAST"
                else -> row.state
            }
        }
        val count = when {
            conflict != null -> 0
            result == TxFetchResult.NotFound -> if (row.nullCount == Int.MAX_VALUE) Int.MAX_VALUE else row.nullCount + 1
            result == TxFetchResult.InPool || result == TxFetchResult.Rejected -> 0
            else -> row.nullCount
        }
        pendingBroadcasts.reconcileObservation(row, next, count, clock.nowMs())
    }

    private suspend fun settleProbed(
        jobs: List<ProbeJob>, proofs: List<InputConflict?>, walletId: String, network: String,
        context: Pair<String, String>, resentThisPass: MutableSet<String>,
    ) {
        for ((i, job) in jobs.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(context)) return
            val row = job.row
            try {
                // The row may have confirmed, failed or moved on while the lookup ran: only a row still
                // in the state this pass read gets a verdict.
                val fresh = pendingBroadcasts.getActive(walletId, network).firstOrNull { it.txHash == row.txHash }
                if (fresh == null || fresh.state != row.state) continue
                val proof = proofs[i]
                if (proof != null) {
                    logger.w(TAG, "Row ${row.txHash} conflicts with committed ${proof.spenderTxHash} at block ${proof.blockNumber}")
                    write(fresh, job.result, proof)
                    continue
                }
                if (row.txHash in resendOwed) resend(fresh, walletId, network, resentThisPass) { isCurrent(context) }
                if (!isCurrent(context)) return
                write(fresh, job.result, null)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                logger.w(TAG, "checkAll: row ${row.txHash} failed: ${e.message}")
            }
        }
    }

    /**
     * Schedules resend for a row the node has not committed. Returns true when the row is due a
     * conflict lookup: the caller runs it outside the mutex and finishes the row afterwards.
     * Nothing here changes the row: refusals, timeouts and a missing peer only log.
     */
    private suspend fun reviewUncommitted(
        row: PendingBroadcastRecord, result: TxFetchResult, walletId: String, network: String,
        resentThisPass: MutableSet<String>, context: Pair<String, String>,
    ): Boolean {
        val count = (uncommittedChecks[row.txHash] ?: 0) + 1
        uncommittedChecks[row.txHash] = count
        // The send pipeline owns a BROADCASTING row it inserted in this process until it moves it to
        // BROADCAST or removes it. Only rows left by a previous process, or already BROADCAST, are ours.
        val owned = row.state == PendingBroadcastRecord.STATE_BROADCASTING && inFlight.isOwned(row.txHash)
        if (owned) return false
        // A pending answer only means "in our own pool": re-relay it later, on the same schedule.
        val atStep = isBackoffStep(count) && (result == TxFetchResult.NotFound || count >= MIN_POOL_ONLY_STEP)
        if (atStep) resendOwed.add(row.txHash)
        if (atStep && conflictProbe != null) {
            probing.add(row.txHash)
            return true
        }
        if (row.txHash in resendOwed) resend(row, walletId, network, resentThisPass) { isCurrent(context) }
        return false
    }

    private suspend fun resend(
        row: PendingBroadcastRecord, walletId: String, network: String,
        resentThisPass: MutableSet<String>, isCurrent: () -> Boolean,
    ) {
        val rb = rebroadcaster ?: return
        val peers = try { rb.connectedPeers() } catch (e: CancellationException) { throw e
        } catch (e: Exception) { 0 }
        if (peers <= 0) return
        // A row that moved on (confirmed, failed, retried) between the read and now is skipped.
        val active = try { pendingBroadcasts.getActive(walletId, network)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { return }
        val fresh = active.firstOrNull { it.txHash == row.txHash }
        if (fresh == null || fresh.state != row.state || !isCurrent()) return
        // A chained row whose parent is Failed cannot commit while the parent stays failed, but a
        // Retry can bring the same parent hash back, and a Failed reason is not proof by itself.
        // So the resend waits (still owed) rather than the row failing; it resumes with the parent.
        if (hasFailedParent(fresh, active, mutableSetOf())) {
            logger.d(TAG, "Resend of ${row.txHash} paused: a parent send is Failed")
            return
        }
        resendOwed.remove(row.txHash)
        resendWithParents(fresh, active, peers, resentThisPass, mutableSetOf())
    }

    private fun parentHashesOf(row: PendingBroadcastRecord): Set<String> = try {
        jsonParser.decodeFromString<Transaction>(row.signedTxJson).cellInputs.map { it.previousOutput.txHash }.toSet()
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) { emptySet() }

    /** True when an ancestor this row spends from is a Failed send. An unreadable store counts as yes: wait. */
    private suspend fun hasFailedParent(
        row: PendingBroadcastRecord, active: List<PendingBroadcastRecord>, path: MutableSet<String>,
    ): Boolean {
        if (!path.add(row.txHash)) return false
        for (hash in parentHashesOf(row)) {
            if (hash == row.txHash) continue
            val activeParent = active.firstOrNull { it.txHash == hash }
            val failed = try {
                if (activeParent != null) hasFailedParent(activeParent, active, path)
                else pendingBroadcasts.getFailedRow(hash) != null
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { true }
            if (failed) return true
        }
        return false
    }

    /** Parents first: a chained child is refused by the light client until its parent output exists. */
    private suspend fun resendWithParents(
        row: PendingBroadcastRecord, active: List<PendingBroadcastRecord>, peers: Int,
        resentThisPass: MutableSet<String>, path: MutableSet<String>,
    ) {
        val rb = rebroadcaster ?: return
        if (row.txHash in resentThisPass || !path.add(row.txHash)) return
        val parentHashes = parentHashesOf(row)
        for (parent in active) {
            if (parent.txHash != row.txHash && parent.txHash in parentHashes) {
                resendWithParents(parent, active, peers, resentThisPass, path)
            }
        }
        resentThisPass.add(row.txHash)
        val outcome = try { rb.resend(row.signedTxJson) } catch (e: CancellationException) { throw e
        } catch (e: Exception) { Result.failure(e) }
        if (outcome.isSuccess) {
            logger.i(TAG, "Resent ${row.txHash} (peers $peers)")
        } else {
            // Refusals are environmental until proven otherwise; they never change the row.
            logger.w(TAG, "Resend of ${row.txHash} refused: ${outcome.exceptionOrNull()?.message.orEmpty().take(MAX_LOGGED_ERROR)}")
        }
    }

    companion object {
        private const val TAG = "BroadcastWatchdog"
        // Kept for legacy failure-reason compatibility; no longer a failure threshold.
        const val NULL_THRESHOLD = 3
        const val FALLBACK_INTERVAL_MS = 15_000L
        const val SLOW_AFTER_MS = 360_000L
        const val SLOW_INTERVAL_MS = 60_000L
        const val LOOKUP_TIMEOUT_MS = 10_000L
        /** Resend on the 1st, 3rd, 6th and 10th uncommitted check of this process, then every 10th. */
        internal fun isBackoffStep(unknownCount: Int): Boolean =
            unknownCount == 1 || unknownCount == 3 || unknownCount == 6 || (unknownCount >= 10 && unknownCount % 10 == 0)
        /** A row that reads pending is only re-relayed from this check on, never right after its send. */
        const val MIN_POOL_ONLY_STEP = 6
        private const val MAX_LOGGED_ERROR = 200
    }
}

sealed class TxFetchResult {
    data class OnChain(val blockHash: String) : TxFetchResult()
    data object Rejected : TxFetchResult()
    data object InPool : TxFetchResult()
    data object NotFound : TxFetchResult()
    data object Exception : TxFetchResult()
}

/**
 * Re-submits an already signed transaction to the light client and reports the peer count.
 * Resend never signs or rebuilds anything.
 */
interface TxRebroadcaster {
    suspend fun connectedPeers(): Int
    /** Success only when the light client accepted the bytes; refusals are failures. */
    suspend fun resend(signedTxJson: String): Result<String>
}

/** [TxRebroadcaster] over the light client bridge. */
class LightClientRebroadcaster(
    private val lightClient: LightClientApi,
    private val queryContext: CoroutineContext,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : TxRebroadcaster {
    override suspend fun connectedPeers(): Int = withContext(queryContext) {
        val raw = lightClient.getPeers() ?: return@withContext 0
        (runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonArray)?.size ?: 0
    }

    override suspend fun resend(signedTxJson: String): Result<String> = withContext(queryContext) {
        try {
            val raw = lightClient.sendTransaction(signedTxJson)
                ?: return@withContext Result.failure(IllegalStateException("native returned null"))
            if (raw.startsWith(SendPipeline.BROADCAST_ERROR_PREFIX)) {
                Result.failure(IllegalStateException(raw.removePrefix(SendPipeline.BROADCAST_ERROR_PREFIX)))
            } else Result.success(raw.trim('"'))
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { Result.failure(e) }
    }
}

/** Indirection over the transaction-status read for testability. */
fun interface TransactionStatusGateway {
    suspend fun fetch(hash: String): TxFetchResult
}

/** Lifecycle-state indirection. The Android impl reads ProcessLifecycleOwner. */
fun interface LifecycleProvider {
    fun isAtLeastStarted(): Boolean
}

/**
 * Real adapter wrapping [LedgerReader.getTransactionStatus]. Maps
 * `TransactionStatusResponse` to the watchdog's narrower [TxFetchResult]
 * vocabulary so the watchdog never has to re-parse bridge JSON.
 */
class LedgerTransactionStatusGateway(
    private val ledger: LedgerReader,
) : TransactionStatusGateway {
    override suspend fun fetch(hash: String): TxFetchResult = try {
        ledger.getTransactionStatus(hash).getOrThrow().toBroadcastObservation(hash)
    } catch (e: CancellationException) { throw e
    } catch (_: Exception) { TxFetchResult.Exception }
}

/** Same inclusion boundary as foreground sends; unknown is not a rejection. */
internal fun TransactionStatusResponse.toBroadcastObservation(hash: String): TxFetchResult = when {
    txHash != hash -> TxFetchResult.Exception
    hasSendInclusionFor(hash) -> TxFetchResult.OnChain(blockHash!!)
    status == "rejected" -> TxFetchResult.Rejected
    status == "unknown" -> TxFetchResult.NotFound
    status == "pending" || status == "proposed" -> TxFetchResult.InPool
    else -> TxFetchResult.Exception
}

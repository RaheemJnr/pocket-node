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
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
    // Rows whose resend waits because a parent send is Failed and not proven dead. Re-evaluated on the resend schedule.
    private val pausedChildren = mutableSetOf<String>()
    private val uncommittedChecks = mutableMapOf<String, Int>()
    private val resendOwed = mutableSetOf<String>()
    private val jsonParser = Json { ignoreUnknownKeys = true }
    // Lookups run under their own parent so [stop] can cancel them without cancelling [scope].
    @Volatile private var lookupParent: Job = SupervisorJob(scope.coroutineContext[Job])
    // Bumped by stop(): a pass or lookup that began before it is never current again, even after start().
    @Volatile private var generation = 0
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
        // Nothing settles, writes or resends for a pass begun before this, even a lookup that cannot be interrupted.
        generation++
        lookupParent.cancel()
        lookupParent = SupervisorJob(scope.coroutineContext[Job])
        tipJob?.cancel(); tipJob = null
        fallbackJob?.cancel(); fallbackJob = null
    }

    /**
     * A row due a lookup outside [checkMutex]: its own input conflict and, when it spends from a
     * Failed send, whether that parent can still commit.
     */
    private class ProbeJob(
        val row: PendingBroadcastRecord, val result: TxFetchResult, val failedParents: List<PendingBroadcastRecord>,
    )

    private sealed class Verdict {
        data class Proof(val conflict: InputConflict, val reason: String) : Verdict()
        /** Every Failed parent is in fact on chain, so the row is not blocked by them. */
        data object ParentsCommitted : Verdict()
        data object NoProof : Verdict()
    }

    /** What one [checkAll] pass is for: the wallet and network it read, and the [generation] it began in. */
    private class PassContext(val walletId: String, val network: String, val generation: Int)

    private fun isCurrent(context: PassContext) =
        context.generation == generation && lifecycleProvider.isAtLeastStarted() &&
            tipSource.activeWalletAndNetworkOrNull() == (context.walletId to context.network)

    /**
     * One foreground pass. Height never establishes rejection.
     *
     * Reads and writes run under [checkMutex]. Lookups, which can block in the light client for
     * longer than their timeout can interrupt, run outside it, each in its own coroutine on the
     * watchdog scope. Each one takes the mutex when it finishes, re-reads its row and applies its
     * own verdict, so a stuck lookup holds up neither the other rows nor the next pass. This call
     * waits for the lookups only up to a bound; a lookup may outlive it and still settle afterwards.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun checkAll(currentTip: Long, walletId: String, network: String) {
        val context = PassContext(walletId, network, generation)
        val jobs = mutableListOf<ProbeJob>()
        val resentThisPass = mutableSetOf<String>()
        val running = try {
            checkMutex.withLock { observePass(walletId, network, context, jobs, resentThisPass) }
            if (jobs.isEmpty()) return
            if (!isCurrent(context)) { releaseProbing(jobs); return }
            val parent = lookupParent
            jobs.map { job -> scope.async(parent, start = CoroutineStart.ATOMIC) { runLookup(job, walletId, network, context, resentThisPass) } }
        } catch (t: Throwable) {
            releaseProbing(jobs)
            throw t
        }
        try {
            withTimeoutOrNull(LOOKUP_TIMEOUT_MS + SETTLE_GRACE_MS) { running.awaitAll() }
        } catch (e: CancellationException) {
            // A lookup cancelled by stop() is not this pass being cancelled.
            currentCoroutineContext().ensureActive()
        } catch (t: Throwable) {
            // A failed lookup must not take the tip collector down: its row is re-evaluated next pass.
            val msg = "checkAll: a lookup failed: ${t.message.orEmpty().take(MAX_LOGGED_ERROR)}"
            if (t is Error) logger.e(TAG, msg) else logger.w(TAG, msg)
        }
    }

    private suspend fun releaseProbing(jobs: List<ProbeJob>) {
        if (jobs.isEmpty()) return
        withContext(NonCancellable) { checkMutex.withLock { jobs.forEach { probing.remove(it.row.txHash) } } }
    }

    private suspend fun runLookup(
        job: ProbeJob, walletId: String, network: String, context: PassContext,
        resentThisPass: MutableSet<String>,
    ) {
        try {
            val verdict = lookup(job)
            checkMutex.withLock { settle(job, verdict, walletId, network, context, resentThisPass) }
        } finally {
            releaseProbing(listOf(job))
        }
    }

    private suspend fun probeOnce(probe: InputConflictProbe, row: PendingBroadcastRecord): InputConflict? =
        try { withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { probe.findConflict(row) }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { null }

    private suspend fun fetchStatus(hash: String): TxFetchResult =
        try { withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { statusGateway.fetch(hash) } ?: TxFetchResult.Exception
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { TxFetchResult.Exception }

    /**
     * Proof comes only from the chain: a conflicting committed spend of the row's own inputs, or, for
     * a row that spends from a Failed send, a committed spend of that send's inputs (it can then never
     * commit, so neither can the row). A Failed parent that is on chain after all is not a blocker.
     */
    private suspend fun lookup(job: ProbeJob): Verdict {
        val probe = conflictProbe
        if (probe != null) {
            probeOnce(probe, job.row)?.let {
                return Verdict.Proof(it, "conflicts with committed ${it.spenderTxHash} at block ${it.blockNumber}")
            }
        }
        if (job.failedParents.isEmpty()) return Verdict.NoProof
        var allCommitted = true
        for (parent in job.failedParents) {
            if (fetchStatus(parent.txHash) is TxFetchResult.OnChain) continue
            allCommitted = false
            val proof = probe?.let { probeOnce(it, parent) } ?: continue
            return Verdict.Proof(
                proof, "parent input spent by another tx (parent ${parent.txHash}, spender ${proof.spenderTxHash} at block ${proof.blockNumber})",
            )
        }
        return if (allCommitted) Verdict.ParentsCommitted else Verdict.NoProof
    }

    private suspend fun observePass(
        walletId: String, network: String, context: PassContext,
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
        pausedChildren.retainAll(activeHashes)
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
                    val job = reviewUncommitted(row, result, rows, walletId, network, resentThisPass, context)
                    if (job != null) {
                        jobs.add(job)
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

    /** Applies one finished lookup. Runs under [checkMutex]; the row is re-read first. */
    private suspend fun settle(
        job: ProbeJob, verdict: Verdict, walletId: String, network: String,
        context: PassContext, resentThisPass: MutableSet<String>,
    ) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(context)) return
        val row = job.row
        try {
            // The row may have confirmed, failed or moved on while the lookup ran: only a row still
            // in the state this pass read gets a verdict.
            val fresh = pendingBroadcasts.getActive(walletId, network).firstOrNull { it.txHash == row.txHash }
            if (fresh == null || fresh.state != row.state) return
            if (verdict is Verdict.Proof) {
                logger.w(TAG, "Row ${row.txHash} can never commit: ${verdict.reason}")
                pausedChildren.remove(row.txHash)
                write(fresh, job.result, verdict.conflict)
                return
            }
            if (job.failedParents.isNotEmpty() && verdict == Verdict.NoProof) {
                // Failed is not proof, and a Retry can bring the same parent back: wait, do not fail.
                pausedChildren.add(row.txHash)
                logger.d(TAG, "Resend of ${row.txHash} paused: a parent send is Failed and not proven dead")
            } else {
                pausedChildren.remove(row.txHash)
                if (row.txHash in resendOwed) resend(fresh, walletId, network, resentThisPass) { isCurrent(context) }
            }
            if (!isCurrent(context)) return
            write(fresh, job.result, null)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            logger.w(TAG, "checkAll: row ${row.txHash} failed: ${e.message}")
        }
    }

    /**
     * Schedules resend for a row the node has not committed. Returns a job when the row is due a
     * lookup: the caller runs it outside the mutex and finishes the row afterwards. A row that spends
     * from a Failed send is only re-evaluated on the resend schedule, not on every check.
     * Nothing here changes the row: refusals, timeouts and a missing peer only log.
     */
    private suspend fun reviewUncommitted(
        row: PendingBroadcastRecord, result: TxFetchResult, active: List<PendingBroadcastRecord>,
        walletId: String, network: String, resentThisPass: MutableSet<String>, context: PassContext,
    ): ProbeJob? {
        val count = (uncommittedChecks[row.txHash] ?: 0) + 1
        uncommittedChecks[row.txHash] = count
        // The send pipeline owns a BROADCASTING row it inserted in this process until it moves it to
        // BROADCAST or removes it. Only rows left by a previous process, or already BROADCAST, are ours.
        val owned = row.state == PendingBroadcastRecord.STATE_BROADCASTING && inFlight.isOwned(row.txHash)
        if (owned) return null
        // A pending answer only means "in our own pool": re-relay it later, on the same schedule.
        val atStep = isBackoffStep(count) && (result == TxFetchResult.NotFound || count >= MIN_POOL_ONLY_STEP)
        if (atStep) resendOwed.add(row.txHash)
        if (atStep) {
            val failedParents = try { failedParentsOf(row, active)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                logger.w(TAG, "Could not read the state of ${row.txHash}'s parent sends, resend waits: ${e.message.orEmpty().take(MAX_LOGGED_ERROR)}")
                pausedChildren.add(row.txHash)
                return null
            }
            if (failedParents.isEmpty()) pausedChildren.remove(row.txHash)
            if (failedParents.isNotEmpty() || conflictProbe != null) {
                probing.add(row.txHash)
                return ProbeJob(row, result, failedParents)
            }
        } else if (row.txHash in pausedChildren) {
            return null
        }
        if (row.txHash in resendOwed) resend(row, walletId, network, resentThisPass) { isCurrent(context) }
        return null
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
        // The pipeline may have claimed the row since it was read: never resend what it is submitting.
        if (inFlight.isOwned(fresh.txHash)) return
        resendOwed.remove(row.txHash)
        resendWithParents(fresh, active, peers, resentThisPass, mutableSetOf())
    }

    private fun parentHashesOf(row: PendingBroadcastRecord): Set<String> = try {
        jsonParser.decodeFromString<Transaction>(row.signedTxJson).cellInputs.map { it.previousOutput.txHash }.toSet()
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) { emptySet() }

    /** The Failed sends this row spends from, directly or through active parents. Store errors propagate. */
    private suspend fun failedParentsOf(
        row: PendingBroadcastRecord, active: List<PendingBroadcastRecord>,
    ): List<PendingBroadcastRecord> {
        val out = mutableListOf<PendingBroadcastRecord>()
        collectFailedParents(row, active, mutableSetOf(), out)
        return out
    }

    private suspend fun collectFailedParents(
        row: PendingBroadcastRecord, active: List<PendingBroadcastRecord>, path: MutableSet<String>,
        out: MutableList<PendingBroadcastRecord>,
    ) {
        if (!path.add(row.txHash)) return
        for (hash in parentHashesOf(row)) {
            if (hash == row.txHash) continue
            val activeParent = active.firstOrNull { it.txHash == hash }
            if (activeParent != null) collectFailedParents(activeParent, active, path, out)
            else pendingBroadcasts.getFailedRow(hash)?.let { failed -> if (out.none { it.txHash == hash }) out.add(failed) }
        }
    }

    /** Parents first: a chained child is refused by the light client until its parent output exists. */
    private suspend fun resendWithParents(
        row: PendingBroadcastRecord, active: List<PendingBroadcastRecord>, peers: Int,
        resentThisPass: MutableSet<String>, path: MutableSet<String>,
    ) {
        val rb = rebroadcaster ?: return
        if (row.txHash in resentThisPass || !path.add(row.txHash)) return
        if (inFlight.isOwned(row.txHash)) return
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
        /**
         * How much longer than a lookup's own timeout a pass waits for it before moving on. This bounds
         * the wait, not the lookup: one that does not return in time keeps running and settles later.
         */
        const val SETTLE_GRACE_MS = 5_000L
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

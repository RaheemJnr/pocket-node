package com.rjnr.pocketnode.data.send

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.UiPreferences
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.OutgoingOutput
import com.rjnr.pocketnode.data.gateway.SingleFlight
import com.rjnr.pocketnode.data.gateway.SpendableReadTimeoutException
import com.rjnr.pocketnode.data.gateway.WalletTooLargeForMaxException
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.computeFeeShannons
import com.rjnr.pocketnode.data.gateway.computeOutgoingShannons
import com.rjnr.pocketnode.data.gateway.pendingTransferDisplay
import com.rjnr.pocketnode.data.gateway.recipientOutgoingShannons
import com.rjnr.pocketnode.data.gateway.retryPendingOverride
import com.rjnr.pocketnode.data.gateway.sendTransactionPendingAmount
import com.rjnr.pocketnode.data.gateway.models.Cell
import com.rjnr.pocketnode.data.gateway.models.CellsResponse
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.Transaction
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.transaction.RecipientOutput
import com.rjnr.pocketnode.data.transaction.Signer
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.transaction.TransferPlan
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The wallet state one send is pinned to, captured before anything is built.
 *
 * The user can switch wallet or network mid-send (rare, but Settings is one
 * tap away), so every piece of sender identity arrives here as a VALUE rather
 * than being re-read live inside the mutex. Two members are deliberately not
 * values:
 *
 *  - [isSyncing] is a supplier, because the post-broadcast re-register reads it
 *    five seconds after the broadcast and has to see the flag as it is then;
 *  - [scope] is the caller's long-lived scope, so that re-register outlives the
 *    send call itself.
 */
data class SendContext(
    val network: NetworkType,
    val walletId: String,
    /** The active wallet's lock script, or null when there is no wallet. */
    val activeScript: Script?,
    val isSyncing: () -> Boolean,
    val scope: CoroutineScope,
)

/** What a send could spend now, and whether an unconfirmed broadcast is holding coins back. */
data class SpendableSummary(val shannons: Long, val hasPending: Boolean)

/**
 * The send path, extracted from `GatewayRepository` into the shared core:
 * preview, build, reserve, broadcast, retry.
 *
 * This is the money path, so the members below are the repository's bodies
 * moved rather than rewritten. The ordering, the mutex boundaries, the row
 * states and the error strings are all load-bearing and all unchanged:
 *
 *  - [sendMutex] covers reservation-filter, build, sign and the
 *    pre-broadcast row inserts, so two concurrent sends (a transfer and a DAO
 *    deposit, say) can never select the same input cells (#115, #320). The
 *    ledger walk that finds the live cells runs BEFORE the lock, shared per
 *    wallet and script; the filter that removes reserved inputs runs under it;
 *  - the broadcast itself happens OUTSIDE the mutex, because serializing a
 *    long-running network call would serialize every send for no benefit;
 *  - [sendTransaction] is idempotent on the pre-inserted hash, which is what
 *    lets [buildReserveAndSend] insert first and broadcast second.
 *
 * ## Session-broadcast set
 *
 * [broadcastedThisSession] holds the hashes broadcast in THIS process. Only
 * those are safe to spend as synthetic change: a synthetic change cell
 * resolves only if its creating transaction is in the light client's
 * in-memory pending pool, which is wiped on every restart. A persisted
 * `pending_broadcasts` row from a prior session is not in the pool, so feeding
 * its change into a new send makes the node fail to resolve the input and
 * reject the transaction locally, surfacing as a "Could not broadcast" error
 * that survives reboots (Alex report).
 *
 * It was a `java.util.Collections.synchronizedSet` on Android; `commonMain`
 * has no such thing, so it is a plain set behind its own small [Mutex]. That
 * mutex is taken only for the two adds after a broadcast and the one read
 * inside [resolveSpendableCells]; it is never held across a suspend point that
 * could reach [sendMutex], so the two cannot deadlock.
 */
class SendPipeline(
    private val lightClient: LightClientApi,
    private val transactionBuilder: TransactionBuilder,
    private val ledger: LedgerReader,
    private val pendingBroadcasts: PendingBroadcastStore,
    private val transactions: TransactionStore,
    private val syncEngine: SyncEngine,
    private val syncCoordinator: SyncCoordinator,
    private val uiPreferences: UiPreferences,
    private val json: Json,
    private val logger: Logger,
    private val inputAuthorizer: InputSubmissionAuthorizer,
    private val clock: Clock = SystemClock,
    private val queryContext: CoroutineContext = Dispatchers.Default,
    /** Shared with the broadcast watchdog so it never resends a row this pipeline is still submitting. */
    private val inFlight: InFlightSends = InFlightSends(),
) {

    private val sendMutex = Mutex()

    /**
     * Reads of the wallet's live cells (the full spent-outpoint and cell walk)
     * run OUTSIDE [sendMutex], one shared walk per (wallet, network, lock
     * script). The walk result does not encode any reservation, so it is safe
     * to compute without the lock: [resolveSpendableCells] applies the
     * reservation / held-input filter to it UNDER the lock, from a fresh read
     * of the pending rows. A preview therefore never plans with an input
     * another send holds, and the lock is held only for that in-memory step.
     */
    private data class CellReadKey(val walletId: String, val network: String, val script: Script, val holdGeneration: Long)

    /** A walk result and the hold generation it was started under. */
    private class Walk(val cells: List<Cell>, val holdGeneration: Long, val complete: Boolean)

    /** Thrown under the lock when the held inputs changed after the walk started; the caller walks again. */
    private class StaleWalkException : Exception("held inputs changed after the cell walk started")

    // Scope of the shared walks. Never cancelled: the pipeline is a process-lifetime singleton (Android @Singleton, iOS AppContainer).
    private val cellReadScope = CoroutineScope(SupervisorJob())
    private val cellReads = SingleFlight<CellReadKey, CellsResponse>(cellReadScope)

    /** Bound on how long Review and MAX wait for the shared walk. Tests shorten it. */
    internal var spendableReadTimeoutMs: Long = SPENDABLE_READ_TIMEOUT_MS

    private val sessionMutex = Mutex()
    private val broadcastedThisSession = mutableSetOf<String>()

    /**
     * #627 round 9 (N1): inputs of broadcasts this pipeline has seen leave the
     * active set without failing, i.e. confirmed. The cell index trails the tip
     * (a script within SCOPED_FILTER_LAG blocks is still served), so a
     * just-confirmed spend's inputs can come back as live cells until the
     * filters reach the block. They stay reserved until a live read no longer
     * returns any of them (the spend is indexed) or [HELD_MAX_BLOCKS] pass.
     * Guarded by [sessionMutex]. In-memory: a restart inside the window falls
     * back to the node rejecting the dead input, as before.
     */
    private class HeldInputs(
        val walletId: String,
        val network: String,
        val inputs: Set<OutPoint>,
        val notedAtTip: Long,
        /** [holdGeneration] value this hold was noted at. Only a walk started at or after it may retire it. */
        val notedGeneration: Long,
    )
    private val heldInputs = mutableMapOf<String, HeldInputs>()

    /**
     * Forget the inputs held for [txHash]. For a caller that deleted the row itself (the DAO
     * handback). A vanished row otherwise reads as "confirmed, not yet indexed" and keeps its
     * inputs reserved. What decides a handback is absence, not proof: the node answered
     * not-found repeatedly, sync is past the submit tip and the marker is old enough. This only
     * frees a reservation, so a wrong call costs a rejected later send, never a Failed mark.
     * Call it after the row delete has committed, not inside the transaction.
     */
    suspend fun releaseHeldInputs(txHash: String) {
        sessionMutex.withLock {
            val held = heldInputs.remove(txHash) ?: return@withLock
            bumpGeneration(held.walletId, held.network)
        }
    }

    /**
     * Per (wallet, network), bumped on every change to that wallet's [heldInputs] (a hold noted, learned or retired). It changes under
     * [sendMutex] (a hold noted, learned or retired) and, for [releaseHeldInputs], under [sessionMutex]
     * alone; it is read under [sessionMutex]. A release only frees inputs, so a bump from it can
     * only make an in-flight walk stale (one more walk), never let a stale walk offer a held input. A walk is stamped with the value it
     * started under and is accepted under the lock only if the value is unchanged: a walk that
     * started before a hold change is never used (the caller walks again), so an older snapshot
     * that still lists a retired hold's inputs can never offer them.
     */
    private val holdGenerations = mutableMapOf<Pair<String, String>, Long>()

    /** The hold generation of one wallet on one network, so a send in another wallet never invalidates this one's walks. Caller holds [sessionMutex]. */
    private fun generationOf(walletId: String, network: String): Long = holdGenerations[walletId to network] ?: 0L

    private fun bumpGeneration(walletId: String, network: String): Long =
        (generationOf(walletId, network) + 1).also { holdGenerations[walletId to network] = it }

    internal suspend fun noteHeldInputs(txHash: String, walletId: String, network: String, reservedJson: String, tip: Long) {
        val inputs = runCatching { json.decodeFromString<List<OutPoint>>(reservedJson).toSet() }.getOrNull() ?: return
        sessionMutex.withLock {
            heldInputs[txHash] = HeldInputs(walletId, network, inputs, tip, bumpGeneration(walletId, network))
        }
    }

    // ========================================
    // Preview
    // ========================================

    /**
     * Fee and change for a transfer, computed from the cells the send would
     * actually select, without signing, reserving or broadcasting anything.
     *
     * The Send review sheet quotes this (#490). Selection is smallest-first,
     * so a fragmented wallet spends many inputs and pays materially more than
     * a 1-input estimate; showing the estimate and then paying the plan is the
     * bug this closes. [prepareAndSend] re-runs the same plan against the cell
     * set it holds the mutex over and refuses to broadcast if the fee moved.
     *
     * Throws whatever the selection throws (no cells, insufficient balance);
     * the caller surfaces it instead of opening the review sheet. Returns the
     * plan rather than a `Result` so it stays stubbable in ViewModel tests —
     * MockK cannot round-trip an inline-class return through a suspend resume.
     */
    @Throws(Throwable::class)
    suspend fun previewTransfer(
        ctx: SendContext,
        fromAddress: String,
        recipients: List<RecipientOutput>,
    ): TransferPlan {
        recipients.forEach { DestinationPolicy.requireRecipient(it, ctx.network) }
        val senderNetwork = ctx.network
        val walletId = ctx.walletId
        return quote(fromAddress, senderNetwork, walletId, bounded = true) { cells ->
            transactionBuilder.planTransfer(recipients, cells)
        }
    }

    /**
     * The DAO deposit's cell selection, fee and change, planned over the same
     * spendable set [buildReserveAndSend] selects from, without signing,
     * reserving or broadcasting anything. Throws what the build would throw
     * (insufficient balance, dust change), so a caller can refuse before it
     * asks for a prompt.
     */
    @Throws(Throwable::class)
    suspend fun previewDaoDeposit(
        ctx: SendContext,
        fromAddress: String,
        amountShannons: Long,
    ): TransferPlan {
        val senderNetwork = ctx.network
        val walletId = ctx.walletId
        return quote(fromAddress, senderNetwork, walletId, bounded = true) { cells ->
            transactionBuilder.planDaoDeposit(amountShannons, cells, ctx.activeScript)
        }
    }

    /**
     * The largest single transfer this wallet can fund right now: the "MAX"
     * pill on the send form.
     *
     * Priced over [resolveSpendableCells], the SAME set [prepareAndSend] will
     * select from, rather than over the raw live cells Android's
     * `setMaxAmount` reads. That is deliberate and is the one behavioural
     * difference between the platforms here: cells reserved by an in-flight
     * broadcast are not spendable, and a MAX computed over them quotes a
     * number the send then refuses. It also means the fee is estimated over
     * the real input count, which on a fragmented wallet is the difference
     * between a MAX that sends and one that fails (#321).
     */
    @Throws(Throwable::class)
    suspend fun maxSendable(ctx: SendContext, fromAddress: String, recipientAddress: String? = null): Long {
        val senderNetwork = ctx.network
        val walletId = ctx.walletId
        return quote(fromAddress, senderNetwork, walletId, bounded = true, requireComplete = true) { cells ->
            transactionBuilder.calculateMaxSendable(cells, recipientAddress)
        }
    }

    /**
     * What the Send form may offer as "Available": the capacity of the cells
     * [resolveSpendableCells] returns, the SAME set a send selects from. Cells
     * reserved by an in-flight broadcast are not in it, so the form never
     * advertises funds a send would then refuse. [SpendableSummary.hasPending]
     * says whether an active pending broadcast exists, so a zero here is only
     * called "waiting for your last send" when there really is one.
     */
    @Throws(Throwable::class)
    suspend fun spendableSummary(ctx: SendContext, fromAddress: String): SpendableSummary {
        val senderNetwork = ctx.network
        val walletId = ctx.walletId
        // Unbounded: the Available refresh waits for the shared walk as long as it runs.
        return quote(fromAddress, senderNetwork, walletId, bounded = false) { cells ->
            SpendableSummary(
                shannons = cells.mapNotNull { it.capacity.removePrefix("0x").toLongOrNull(16) }.sum(),
                hasPending = pendingBroadcasts.getActive(walletId, senderNetwork.name).isNotEmpty(),
            )
        }
    }

    @Throws(Throwable::class)
    suspend fun spendableShannons(ctx: SendContext, fromAddress: String): Long =
        spendableSummary(ctx, fromAddress).shannons

    /**
     * The largest amount to [recipientAddress] that still leaves change of at
     * least one minimal cell, over the same cells a send selects from. 0 when
     * none exists. See [TransactionBuilder.maxAmountKeepingChange].
     */
    @Throws(Throwable::class)
    suspend fun maxAmountKeepingChange(ctx: SendContext, fromAddress: String, recipientAddress: String): Long {
        val senderNetwork = ctx.network
        val walletId = ctx.walletId
        return quote(fromAddress, senderNetwork, walletId, bounded = true, requireComplete = true) { cells ->
            transactionBuilder.maxAmountKeepingChange(cells, recipientAddress)
        }
    }

    // ========================================
    // Send
    // ========================================

    /**
     * Plain secp256k1 transfer. [fromAddress] is the authoritative sender
     * identity (captured by the caller before this call) and is trusted over
     * live repository globals.
     */
    suspend fun prepareAndSend(
        ctx: SendContext,
        fromAddress: String,
        toAddress: String,
        amountShannons: Long,
        signer: Signer,
        /** Fee the user confirmed on the review sheet; the send aborts if the build no longer matches it (#490). */
        expectedFeeShannons: Long? = null,
        /** Synchronous last-use notification; never retained. Borrowed signers are untouched by default. */
        onSigned: () -> Unit = {},
    ): Result<String> = runCatching {
        val recipients = listOf(RecipientOutput(toAddress, amountShannons))
        recipients.forEach { DestinationPolicy.requireRecipient(it, ctx.network) }
        buildReserveAndSend(ctx, fromAddress) { cells, net ->
            verifyExpectedFee(recipients, cells, expectedFeeShannons)
            val prepared = transactionBuilder.prepareMultiTransfer(fromAddress, recipients, cells, net)
            val fee = expectedFeeShannons ?: transactionBuilder.planTransfer(recipients, cells).feeShannons
            ReviewedTransfer(ctx.walletId, fromAddress, net, recipients, fee, 0).validatePrepared(prepared)
            transactionBuilder.signTransaction(prepared.transaction, signer, prepared.selectedCells.size).also { onSigned() }
        }
    }

    /** Exact preview for sequential batches, using normal assembly and every sender-owned output. */
    @Throws(Throwable::class)
    suspend fun previewBatches(ctx: SendContext, fromAddress: String, batches: List<List<RecipientOutput>>): List<Long> {
        batches.flatten().forEach { DestinationPolicy.requireRecipient(it, ctx.network) }
        return quote(fromAddress, ctx.network, ctx.walletId, bounded = true) { resolved ->
            var cells = resolved
            val sender = requireNotNull(AddressUtils.parseAddress(fromAddress))
            batches.map { recipients ->
                val prepared = transactionBuilder.prepareMultiTransfer(fromAddress, recipients, cells, ctx.network)
                val tx = prepared.transaction
                val fee = prepared.selectedCells.sumOf { it.capacityAsLong() } - tx.cellOutputs.sumOf { it.capacity.removePrefix("0x").toLong(16) }
                val spent = prepared.selectedCells.map { it.outPoint }.toSet()
                val txHash = transactionBuilder.computeTxHash(tx)
                cells = cells.filterNot { it.outPoint in spent } + tx.cellOutputs.mapIndexedNotNull { outputIndex, output ->
                    if (output.lock != sender) null else Cell(
                        OutPoint(txHash, "0x${outputIndex.toString(16)}"), output.capacity, "0x0", output.lock, output.type, tx.outputsData[outputIndex])
                }
                fee
            }
        }
    }

    /** Reviewed Android/iOS path. Source and draft validity are rechecked after all suspending reads. */
    @Throws(Throwable::class)
    suspend fun sendReviewed(
        ctx: SendContext,
        review: ReviewedTransfer,
        signer: Signer,
        isCurrent: () -> Boolean,
        onSigned: () -> Unit = {},
    ): String {
        val hash = buildReserveAndSend(ctx, review.fromAddress) { cells, net ->
            require(isCurrent() && ctx.walletId == review.walletId && net == review.network && ctx.activeScript == review.sourceScript) {
                "Send source or review changed. Review the payment again."
            }
            val prepared = transactionBuilder.prepareMultiTransfer(review.fromAddress, review.recipients, cells, net)
            review.validatePrepared(prepared)
            require(isCurrent()) { "Send source or review changed. Review the payment again." }
            transactionBuilder.signTransaction(prepared.transaction, signer, prepared.selectedCells.size).also { onSigned() }
        }
        if (review.isBulk) uiPreferences.addBulkTxHash(hash)
        return hash
    }

    /**
     * [prepareAndSend] for a caller that cannot read a Kotlin `Result`.
     *
     * Kotlin/Native exports `Result<T>` as an opaque `Any?` with no way to
     * unwrap it, so every Swift entry point on this class answers a plain
     * value and throws instead. The same arrangement `ActivityFeed` uses for
     * the read path. Nothing else differs: the work, the ordering and the
     * mutex are [prepareAndSend]'s.
     */
    @Throws(Throwable::class)
    suspend fun prepareAndSendOrThrow(
        ctx: SendContext,
        fromAddress: String,
        toAddress: String,
        amountShannons: Long,
        signer: Signer,
        expectedFeeShannons: Long?,
    ): String = prepareAndSend(
        ctx = ctx,
        fromAddress = fromAddress,
        toAddress = toAddress,
        amountShannons = amountShannons,
        signer = signer,
        expectedFeeShannons = expectedFeeShannons,
    ).getOrThrow()

    /** [retryBroadcast] for a caller that cannot read a Kotlin `Result`. */
    @Throws(Throwable::class)
    suspend fun retryBroadcastOrThrow(ctx: SendContext, txHash: String): String =
        retryBroadcast(ctx, txHash).getOrThrow()

    suspend fun prepareAndSendBulk(
        ctx: SendContext,
        fromAddress: String,
        recipients: List<RecipientOutput>,
        signer: Signer,
    ): Result<String> = runCatching {
        val frozenRecipients = recipients.map { it.copy() }
        frozenRecipients.forEach { DestinationPolicy.requireRecipient(it, ctx.network) }
        val txHash = buildReserveAndSend(ctx, fromAddress) { cells, net ->
            val prepared = transactionBuilder.prepareMultiTransfer(fromAddress, frozenRecipients, cells, net)
            val fee = transactionBuilder.planTransfer(frozenRecipients, cells).feeShannons
            ReviewedTransfer(ctx.walletId, fromAddress, net, frozenRecipients, fee, 0, true).validatePrepared(prepared)
            transactionBuilder.signTransaction(prepared.transaction, signer, prepared.selectedCells.size)
        }
        // Remember this batch's hash so the activity list can badge it "Bulk".
        uiPreferences.addBulkTxHash(txHash)
        txHash
    }

    /**
     * Retries a FAILED `pending_broadcasts` row by re-broadcasting its
     * ORIGINAL signed bytes (#316).
     *
     * The previous flow decoded a recipient/amount and prefilled a fresh
     * send, which re-ran cell selection. Two ways that lost funds:
     *
     *  1. Double-pay. A FAILED state is a *heuristic* (still in-pool past the
     *     commit window, or fetch returned unknown N times) — not proof the
     *     network rejected the tx. The original could still be alive in a
     *     remote mempool. If the prefilled retry selected *different* inputs
     *     and the original later committed, the recipient was paid twice.
     *  2. Wrong recipient. The prefill guessed the recipient via a
     *     "smallest-capacity output" heuristic, which is the sender's own
     *     change whenever change < amount — the retry then paid the sender.
     *
     * Re-broadcasting the identical signed tx reuses the exact same inputs, so
     * the original and the retry conflict and at most one can ever commit — no
     * double-pay possible — and the recipient is whatever the original tx
     * already encodes, with no heuristic. Preserve the FAILED row and activity
     * through every authorization boundary; only accepted submission may CAS
     * the broadcast row back to BROADCAST. Concurrent terminal progress wins.
     *
     * Public #538 review: [sendTransaction]'s own insert always shows "out"
     * and the recipient amount, which is wrong for a "self" row (a
     * self-transfer or a gap-limit sweep): that reads as "Sent 0 CKB" (or the
     * wrong amount) again until the confirmed row takes over. The cached
     * row and its direction/fee remain intact through retry, including refusal.
     * History reconciliation owns their eventual update.
     */
    suspend fun retryBroadcast(ctx: SendContext, txHash: String): Result<String> = runCatching {
        val row = pendingBroadcasts.getFailedRow(txHash)
            ?: error("This transaction is too old to retry automatically. Please send a new one.")
        val tx = json.decodeFromString<Transaction>(row.signedTxJson)
        val cached = try {
            transactions.cachedDirectionAndFee(txHash, row.network)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "retryBroadcast: cached row lookup failed for $txHash: ${e.message}")
            null
        }
        require(row.walletId == ctx.walletId && row.network == ctx.network.name) { "Wallet changed before retry" }
        val override = retryPendingOverride(cached?.first, cached?.second)
        submit(ctx, tx, pendingDirection = override?.first ?: "out", pendingFeeShannons = override?.second,
            retryRecord = row).getOrThrow()
    }

    suspend fun sendTransaction(
        ctx: SendContext,
        transaction: Transaction,
        /**
         * When non-null, abort if the active wallet is no longer this one —
         * a transaction signed for wallet A must never persist its pending
         * row under wallet B's id/network (#382 Tier 3 review).
         */
        expectedWalletId: String? = null,
        /**
         * Fee this send is known to pay, recorded on the pending activity row
         * so the detail sheet's "Network fee" has a value from the moment of
         * broadcast (#497). Callers that reach this path directly (DAO unlock)
         * must pass it: unlike a transfer, their fee cannot be recovered from
         * the confirmed transaction.
         */
        pendingFeeShannons: Long? = null,
        /**
         * Pending activity-row override (public #538 review, mirroring
         * [buildReserveAndSend]'s own parameter of the same name). "out" (the
         * default) keeps the recipient-amount insert below. "self" is for a
         * transaction whose every output lands on this wallet's own script (a
         * gap-limit sweep, or a retried self-transfer): the recipient amount
         * would otherwise read 0 (nothing is "not ours"), so
         * [pendingFeeShannons] is shown instead.
         */
        pendingDirection: String = "out",
        requireCurrentSelection: suspend () -> Unit = {},
    ): Result<String> = submit(ctx, transaction, expectedWalletId, pendingFeeShannons, pendingDirection,
        requireCurrentSelection = requireCurrentSelection)

    /**
     * Claims the hash BEFORE the row is visible, so no watchdog pass can see an unowned BROADCASTING row
     * this pipeline is about to submit. The claim is released again if the row was not inserted.
     */
    private suspend fun insertClaimed(record: PendingBroadcastRecord) {
        inFlight.claim(record.txHash)
        val inserted = try { pendingBroadcasts.insertFresh(record) } catch (e: Throwable) {
            inFlight.release(record.txHash)
            throw e
        }
        if (!inserted) {
            inFlight.release(record.txHash)
            error("Submission state changed")
        }
    }

    private suspend fun submit(
        ctx: SendContext, transaction: Transaction, expectedWalletId: String? = null,
        pendingFeeShannons: Long? = null, pendingDirection: String = "out",
        retryRecord: PendingBroadcastRecord? = null,
        freshRecord: PendingBroadcastRecord? = null,
        requireCurrentSelection: suspend () -> Unit = {},
    ): Result<String> {
        var owned = freshRecord
        var bridgeEntered = false
        val result = runCatching {
        val authorization = inputAuthorizer.authorize(ctx, transaction)
        authorization.requireCurrent()
        requireCurrentSelection()
        logger.d(TAG, "📤 sendTransaction: building JSON")
        logger.d(TAG, "  Inputs: ${transaction.cellInputs.size}, Outputs: ${transaction.cellOutputs.size}")

        // Pre-flight checks (defense-in-depth, TransactionBuilder also validates)
        require(transaction.cellInputs.isNotEmpty()) { "Transaction has no inputs" }
        require(transaction.cellOutputs.isNotEmpty()) { "Transaction has no outputs" }
        for (output in transaction.cellOutputs) {
            val capacity = requireNotNull(output.capacity.removePrefix("0x").toLongOrNull(16)) {
                "Malformed output capacity '${output.capacity}' in transaction"
            }
            require(capacity >= TransactionBuilder.MIN_CELL_CAPACITY) {
                "Output capacity $capacity shannons is below the minimum ${TransactionBuilder.MIN_CELL_CAPACITY} shannons (61 CKB)"
            }
        }

        // Snapshot at entry — pin to whichever wallet/network the user was on.
        val walletId = ctx.walletId
        if (expectedWalletId != null && walletId != expectedWalletId) {
            throw Exception("Wallet changed before broadcast; transaction not sent")
        }
        val network = ctx.network.name
        val tipNumber = currentTipNumberOrZero()
        publishTip(tipNumber)
        val txJson = retryRecord?.signedTxJson ?: json.encodeToString(transaction)
        val txHash = retryRecord?.txHash ?: transactionBuilder.computeTxHash(transaction)
        val reservedJson = json.encodeToString(
            transaction.cellInputs.map { it.previousOutput }
        )

        // Outgoing amount for the activity row. This path (DAO unlock,
        // failed-send retry) has no input capacities, so it sums the outputs
        // NOT locked to us — the recipient amount. The old code used
        // min(all outputs), which returned the CHANGE output whenever
        // change < amount sent (same bug as buildReserveAndSend; see #350).
        // Transfers via buildReserveAndSend insert their own (more precise)
        // net-debit row first and skip the insert below, so this only drives
        // standalone sends. A self-only tx (DAO unlock) sums to 0 and is
        // reclassified by the synced row.
        val ourLock = ctx.activeScript
        val outgoingOutputs = transaction.cellOutputs.map { output ->
            OutgoingOutput(
                capacityShannons = output.capacity.removePrefix("0x").toLongOrNull(16) ?: 0L,
                isOurs = ourLock != null && output.lock == ourLock,
                isTyped = output.type != null,
            )
        }
        // Positive hex per existing convention; `direction` carries the sign.
        // See sendTransactionPendingAmount's KDoc: for "self" (every output is
        // ours, so recipientOutgoingShannons reads 0) the fee is shown
        // instead, same as the confirmed row.
        val recipientAmount = recipientOutgoingShannons(outgoingOutputs)
        val balanceChangeHex =
            "0x${sendTransactionPendingAmount(pendingDirection, pendingFeeShannons, recipientAmount).toString(16)}"
        val now = clock.nowMs()

        logger.d(TAG, "📤 sendTransaction: JSON length=${txJson.length}, preHash=$txHash")

        // Critical section: pre-broadcast inserts under sendMutex.
        // Idempotent: skip insert if a row already exists for this hash
        // (prepareAndSend pre-inserts under its own mutex hold).
        sendMutex.withLock {
            authorization.requireCurrent()
            requireCurrentSelection()
            if (retryRecord != null) {
                check(pendingBroadcasts.getFailedRow(txHash) == retryRecord) { "Retry state changed" }
                return@withLock
            }
            val existing = pendingBroadcasts.getActive(walletId, network)
                .firstOrNull { it.txHash == txHash }
            if (existing == null) {
                val record = PendingBroadcastRecord(
                        txHash = txHash,
                        walletId = walletId,
                        network = network,
                        signedTxJson = txJson,
                        reservedInputs = reservedJson,
                        state = "BROADCASTING",
                        submittedAtTipBlock = tipNumber,
                        nullCount = 0,
                        createdAt = now,
                        lastCheckedAt = now
                    )
                // Capture ownership even if cancellation races the committed insert's return.
                withContext(kotlinx.coroutines.NonCancellable) {
                    insertClaimed(record)
                    owned = record
                }
                noteHeldInputs(txHash, walletId, network, reservedJson, tipNumber)
                transactions.insertPendingTransaction(
                    txHash = txHash,
                    network = network,
                    walletId = walletId,
                    balanceChange = balanceChangeHex,
                    direction = pendingDirection,
                    fee = "0x0",
                    feeShannons = pendingFeeShannons
                )
            } else {
                logger.d(TAG, "sendTransaction: row exists (state=${existing.state}) — skipping insert")
            }
        }

        // All persistence/mutex suspensions precede this mandatory input check.
        // On refusal keep exact signed bytes and all prior retry records untouched.
        requireCurrentSelection()
        authorization.requireCurrent()
        currentCoroutineContext().ensureActive()
        // Bridge broadcast — outside the mutex (long-running, no need to serialize).
        val rawResult = try {
            // Marked inside the dispatched block, right before the native call: a cancellation
            // that lands while the dispatch is still queued skips the block, and then nothing
            // was sent, so the unsent cleanup below must still run.
            withContext(queryContext) {
                bridgeEntered = true
                lightClient.sendTransaction(txJson)
            }
        } catch (e: CancellationException) {
            // The bridge may already have accepted the signed transaction. Preserve its exact
            // pending bytes and reservations for reconciliation/retry; never claim it was unsent.
            throw e
        } catch (e: Exception) {
            if (retryRecord == null) {
                pendingBroadcasts.delete(txHash)
                transactions.deleteTransaction(txHash)
            }
            throw e
        }

        if (rawResult == null) {
            if (retryRecord == null) {
                pendingBroadcasts.delete(txHash)
                transactions.deleteTransaction(txHash)
            }
            throw Exception("Send failed - native returned null")
        }

        // The bridge now returns the real rejection reason with a sentinel prefix
        // instead of null, so we can surface WHY a broadcast was rejected (e.g.
        // an unresolvable input from a stale pending tx) rather than blaming the
        // network. Clean up the row we inserted, same as the null path.
        if (rawResult.startsWith(BROADCAST_ERROR_PREFIX)) {
            val reason = rawResult.removePrefix(BROADCAST_ERROR_PREFIX)
            if (retryRecord == null) {
                pendingBroadcasts.delete(txHash)
                transactions.deleteTransaction(txHash)
            }
            throw Exception("Broadcast rejected: $reason")
        }

        val returnedHash = rawResult.trim('"')
        // Broadcast accepted → the tx is now in the light client's in-memory
        // pending pool this session, so its change is safe to spend as synthetic
        // change until it confirms. Record both key variants (pre-hash and the
        // returned hash) since the pending_broadcasts row may be keyed by either.
        sessionMutex.withLock {
            broadcastedThisSession.add(txHash)
            broadcastedThisSession.add(returnedHash)
        }
        if (returnedHash.lowercase() != txHash.lowercase()) {
            // Step 0 verified equality on testnet; this branch should be unreachable.
            // If it fires in production, the tx WAS broadcast under returnedHash but
            // our pre-broadcast hash derivation disagrees. Re-key both rows so cleanup
            // paths align with what the network sees.
            logger.e(TAG, "❌ Hash mismatch! pre=$txHash returned=$returnedHash — re-keying rows")
            pendingBroadcasts.delete(txHash)
            transactions.deleteTransaction(txHash)
            pendingBroadcasts.insert(
                PendingBroadcastRecord(
                    txHash = returnedHash,
                    walletId = walletId,
                    network = network,
                    signedTxJson = txJson,
                    reservedInputs = reservedJson,
                    state = "BROADCAST",
                    submittedAtTipBlock = tipNumber,
                    nullCount = 0,
                    createdAt = now,
                    lastCheckedAt = clock.nowMs()
                )
            )
            transactions.insertPendingTransaction(
                txHash = returnedHash,
                network = network,
                walletId = walletId,
                balanceChange = balanceChangeHex,
                direction = pendingDirection,
                fee = "0x0",
                feeShannons = pendingFeeShannons
            )
        } else {
            val ok = if (retryRecord != null) pendingBroadcasts.rearmAcceptedRetry(
                txHash, retryRecord.lastCheckedAt, currentTipNumberOrZero().takeIf { it > 0 } ?: tipNumber, clock.nowMs()
            ) else pendingBroadcasts.compareAndUpdateState(
                hash = txHash,
                expected = "BROADCASTING",
                next = "BROADCAST",
                now = clock.nowMs()
            )
            if (ok != 1) {
                logger.w(TAG, "Accepted broadcast did not replace concurrently advanced pending state")
            }
        }

        logger.d(TAG, "✅ sendTransaction: returnedHash=$returnedHash")

        // After sending, nudge the light client to rescan from a few blocks back
        // so it picks up the new change output when the tx confirms. Capture the
        // sender's wallet info up front — if the user switches wallets during the
        // 5s delay, we must still re-register the script that actually sent.
        val senderScript = ctx.activeScript
        val senderWalletId = ctx.walletId
        ctx.scope.launch {
            try {
                delay(5000) // Wait a bit for tx to propagate
                // #332: on a still-catching-up wallet, re-registering at
                // tip-10 JUMPS the script forward over unscanned history —
                // silent balance/history loss. The ongoing scan will find the
                // change output anyway; only fast-path when already synced.
                if (ctx.isSyncing()) {
                    logger.d(TAG, "Skipping post-send partial re-register: wallet still catching up")
                    return@launch
                }
                val tipStr = withContext(queryContext) { lightClient.getTipHeader() }
                if (tipStr != null && senderScript != null) {
                    val tip = json.decodeFromString<JniHeaderView>(tipStr)
                    val tipHeight = tip.number.removePrefix("0x").toLongOrNull(16) ?: 0L
                    val rescanFrom = (tipHeight - 10).coerceAtLeast(0L)
                    logger.d(TAG, "🔄 Partial re-register from block $rescanFrom to catch change output")

                    val blockNumberHex = "0x${rescanFrom.toString(16)}"
                    // Only register lock script (not DAO type) with PARTIAL mode
                    val scriptStatuses = listOf(
                        JniScriptStatus(
                            script = senderScript,
                            scriptType = "lock",
                            blockNumber = blockNumberHex
                        )
                    )
                    // ctx.network is the send's snapshot, deliberately, and not
                    // the repository's live `currentNetwork` this used to read.
                    // A network switch persists the new choice and only then
                    // kills the process, so a live read inside this 5s window
                    // could answer the NEW network and record the sender's
                    // script against it, leaving a filter registration on a
                    // chain the wallet never sent on.
                    syncCoordinator.setScriptsAndRecord(
                        scriptStatuses,
                        listOf(senderWalletId),
                        SyncCoordinator.CMD_SET_SCRIPTS_PARTIAL,
                        ctx.network,
                    )
                }
            } catch (e: Exception) {
                logger.e(TAG, "Failed to re-register script after send: ${e.message}")
            }
        }

        returnedHash
        }.onFailure { failure ->
            if (!bridgeEntered) owned?.let { record ->
                try {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        pendingBroadcasts.failKnownUnsent(record, clock.nowMs())
                    }
                } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
        }
        // The watchdog may take the row over only once the pipeline is done with it (or has failed it).
        owned?.let { withContext(kotlinx.coroutines.NonCancellable) { inFlight.release(it.txHash) } }
        return result
    }

    /**
     * Single mutex-guarded prepare-and-send shared by plain transfers and DAO
     * operations (#115, #320). Reads the live cells first (a shared walk outside
     * the lock), then runs the reservation filter, build,
     * sign, and pre-broadcast persistence all inside [sendMutex] — closing the
     * read-filter-insert race that would otherwise let two concurrent sends
     * (e.g. a transfer and a DAO deposit) pick the same input cells and produce
     * conflicting transactions.
     *
     * [build] receives the reservation-filtered spendable cells (live cells
     * minus inputs reserved by in-flight broadcasts, plus synthesized
     * change-outputs of pending sends) and the snapshot network, and returns
     * the signed transaction.
     *
     * The broadcast happens AFTER the mutex is released — locking that would
     * needlessly serialize all sends. [sendTransaction] is idempotent on the
     * pre-inserted hash, so it skips the duplicate insert and just performs the
     * broadcast + post-broadcast CAS.
     */
    suspend fun buildReserveAndSend(
        ctx: SendContext,
        fromAddress: String,
        // Pending activity-row overrides for DAO ops (#433). A plain transfer
        // leaves these null and the row is a generic "out" whose balanceChange
        // is the computed net debit. A DAO withdraw/deposit passes its true
        // direction + amount so the pending row reads "Dao Withdraw 250 CKB"
        // instead of surfacing the tiny fee as a "-0.001 Sent". Fee is stored
        // separately so the detail view's fee line is populated.
        pendingDirection: String = "out",
        pendingAmountShannons: Long? = null,
        pendingFeeShannons: Long? = null,
        build: (availableCells: List<Cell>, network: NetworkType) -> Transaction
    ): String {
        // Snapshot every piece of sender state at function entry. The user can
        // switch wallet/network mid-send (rare, but possible — Settings is one
        // tap away); we must not let live reads inside the mutex retarget the
        // send to the new wallet while we persist rows under the old walletId.
        val senderNetwork = ctx.network
        val walletId = ctx.walletId
        val network = senderNetwork.name
        val tipNumber = currentTipNumberOrZero()
        publishTip(tipNumber)

        // Submit-path decision: walk the ledger OUTSIDE the lock (joining a walk
        // already in flight, never paying twice), then re-validate UNDER the lock.
        // The walk carries no reservation, and resolveSpendableCells re-reads the
        // pending rows and held inputs under the lock, so an input reserved by
        // another send between this walk and the lock is filtered out before
        // selection. The walk is also stamped with the held-input generation it
        // started under, and is refused under the lock if a hold changed since
        // (a hold noted or retired): onFreshWalk then walks again. So the walk
        // used here never predates the holds it is filtered with. A walk can
        // still miss a newly confirmed cell, which at worst fails the fee
        // equality check and asks the user to review again.
        var owned: PendingBroadcastRecord? = null
        val signedTx = onFreshWalk({ readLiveCells(fromAddress, senderNetwork, walletId) }) { live -> try { sendMutex.withLock {
            val filtered = resolveSpendableCells(live, fromAddress, senderNetwork, walletId, network)
            currentCoroutineContext().ensureActive()

            val signed = build(filtered, senderNetwork)

            val txHash = transactionBuilder.computeTxHash(signed)
            val txJson = json.encodeToString(signed)
            val reservedJson = json.encodeToString(signed.cellInputs.map { it.previousOutput })
            val now = clock.nowMs()

            // Outgoing amount for activity-row balanceChange. Stored as POSITIVE
            // hex per existing convention; `direction = "out"` carries the sign
            // for the UI.
            //
            // Net debit = Σ(our input capacities) − Σ(our plain-change outputs),
            // matching the confirmed-row formula. The old code used
            // min(all outputs), which returned the CHANGE output whenever
            // change < amount sent — a 150,000 CKB send displayed as
            // "-17,950.29" until the light client synced and corrected it
            // (Alex, Telegram). A typed self-output (DAO deposit cell) is
            // capacity leaving spendable, so it is not counted as change.
            val inputCapacities = signed.cellInputs.mapNotNull { input ->
                filtered.find { it.outPoint == input.previousOutput }
                    ?.capacity?.removePrefix("0x")?.toLongOrNull(16)
            }
            val outgoingOutputs = signed.cellOutputs.map { output ->
                val isOurs = runCatching {
                    AddressUtils.encode(output.lock, senderNetwork)
                }.getOrNull() == fromAddress
                OutgoingOutput(
                    capacityShannons = output.capacity.removePrefix("0x").toLongOrNull(16) ?: 0L,
                    isOurs = isOurs,
                    isTyped = output.type != null,
                )
            }
            val outgoingAmount = computeOutgoingShannons(inputCapacities, outgoingOutputs)
            val balanceChangeHex = "0x${outgoingAmount.toString(16)}"

            // Planned fee for the pending activity row (#497). DAO ops pass
            // theirs in; a plain transfer derives it from the same inputs and
            // outputs already resolved above — Σ(inputs) − Σ(all outputs),
            // change included. `mapNotNull` above drops any input not in the
            // reserved set, and computeFeeShannons refuses to score a partial
            // set, so a dropped input yields null ("Pending") not a wrong fee.
            val plannedFeeShannons = pendingFeeShannons ?: computeFeeShannons(
                resolvedInputs = inputCapacities,
                declaredInputCount = signed.cellInputs.size,
                // Parsed strictly, not through outgoingOutputs' display-oriented
                // `?: 0L`: an unparseable output would otherwise inflate the fee
                // by that output's whole capacity.
                outputCapacities = signed.cellOutputs.map {
                    it.capacity.removePrefix("0x").toLongOrNull(16)
                },
            )

            // Public #538 review: `outgoingOutputs`'s `isOurs` above only
            // compares equality with `fromAddress`, so a self-send to a
            // DERIVED candidate address (a different string, still this
            // wallet's own script) reads its own output as a real recipient,
            // not change: outgoingAmount then includes the full amount sent
            // plus the fee, not just the fee, until the confirmed row takes
            // over. pendingTransferDisplay reuses the same
            // isSelfTransferSignature check the confirmed row uses, so the
            // pending row agrees with what it will show. Only applies to a
            // plain transfer's default pendingDirection ("out"); a DAO op's
            // caller already overrides pendingDirection, so it is left alone.
            val pendingSelfDisplay = if (pendingDirection == "out") {
                runCatching { WalletDerivation.lockScriptFromAddress(fromAddress) }.getOrNull()?.args?.let { mainArgs ->
                    pendingTransferDisplay(
                        outputs = signed.cellOutputs,
                        selfWalletLockArgs = ledger.selfWalletLockArgsFor(mainArgs, walletId, senderNetwork),
                        plannedFeeShannons = plannedFeeShannons,
                        outgoingAmountShannons = outgoingAmount,
                        mainScriptArgs = mainArgs,
                    )
                }
            } else {
                null
            }

            val record = PendingBroadcastRecord(
                    txHash = txHash,
                    walletId = walletId,
                    network = network,
                    signedTxJson = txJson,
                    reservedInputs = reservedJson,
                    state = "BROADCASTING",
                    submittedAtTipBlock = tipNumber,
                    nullCount = 0,
                    createdAt = now,
                    lastCheckedAt = now
                )
            withContext(kotlinx.coroutines.NonCancellable) {
                insertClaimed(record)
                owned = record
            }
            noteHeldInputs(txHash, walletId, network, reservedJson, tipNumber)
            transactions.insertPendingTransaction(
                txHash = txHash,
                network = network,
                walletId = walletId,
                balanceChange = when {
                    pendingAmountShannons != null -> "0x${pendingAmountShannons.toString(16)}"
                    pendingSelfDisplay != null -> "0x${pendingSelfDisplay.amountShannons.toString(16)}"
                    else -> balanceChangeHex
                },
                direction = pendingSelfDisplay?.direction ?: pendingDirection,
                fee = pendingFeeShannons?.let { "0x${it.toString(16)}" } ?: "0x0",
                feeShannons = plannedFeeShannons
            )
            signed
        } } catch (failure: Throwable) {
            owned?.let { record ->
                try { withContext(kotlinx.coroutines.NonCancellable) { pendingBroadcasts.failKnownUnsent(record, clock.nowMs()) } }
                catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                withContext(kotlinx.coroutines.NonCancellable) { inFlight.release(record.txHash) }
            }
            throw failure
        } }

        // sendTransaction owns the broadcast + post-broadcast CAS.
        // Its insert path is idempotent: it sees the row we just inserted
        // and skips re-insertion, then performs broadcast + state CAS.
        return submit(ctx, signedTx, freshRecord = owned).getOrThrow()
    }

    // ========================================
    // Internals
    // ========================================

    /**
     * The cells a send may spend right now: live regular cells minus the ones
     * in-flight broadcasts have reserved, plus the change those broadcasts are
     * about to create.
     *
     * Extracted from [buildReserveAndSend] so [previewTransfer] plans against
     * exactly the same set the build will select from — a preview against a
     * different cell set would quote a fee the send does not pay (#490).
     * Callers hold [sendMutex]; [liveCells] was read outside it by [readLiveCells].
     */
    private suspend fun resolveSpendableCells(
        walk: Walk,
        fromAddress: String,
        senderNetwork: NetworkType,
        walletId: String,
        network: String,
    ): List<Cell> {
        // getCells(fromAddress) decodes the address to a script — honors the
        // snapshot rather than reading the active wallet live. It already
        // requires observed-empty untyped cells at that source lock.
        val senderScript = requireNotNull(AddressUtils.parseAddress(fromAddress)) { "Invalid sender address" }
        // Holds change under sendMutex, which the caller holds, or by releaseHeldInputs under sessionMutex, which
        // this read takes. A release only makes a stale walk more conservative, so this check cannot offer a held input.
        if (sessionMutex.withLock { generationOf(walletId, network) } != walk.holdGeneration) throw StaleWalkException()
        val liveCells = walk.cells
        val pending = pendingBroadcasts.getActive(walletId, network)
        val activeReserved: Set<OutPoint> = pending
            .flatMap { json.decodeFromString<List<OutPoint>>(it.reservedInputs) }
            .toSet()
        val reserved: Set<OutPoint> = activeReserved + confirmedHeldInputs(pending, liveCells, walk.holdGeneration, walletId, network)
        val liveFiltered = liveCells.filter { it.outPoint !in reserved }

        // Synthesize predicted change-output cells from in-flight broadcasts.
        // Without this, rapid sequential sends exhaust live cells before the
        // light client has synced the change outputs of prior sends — the
        // observed "Not enough funds available" failure mode.
        // We include each output of every active pending tx whose lock script
        // matches the sender's lock (= change output going back to us).
        // If a pending tx ultimately FAILs, downstream txs that consumed its
        // synthetic change will also fail and the watchdog times them out.
        //
        // ONLY session-broadcast rows: a synthetic input resolves only if
        // its creating tx is in the light client's in-memory pending pool,
        // which is wiped on restart. Persisted rows from a prior session are
        // not in the pool, so their change would be unresolvable and reject
        // every send after a reboot (Alex report). The reservation filter
        // above still uses ALL pending rows so reserved inputs are never
        // double-spent.
        val session = sessionMutex.withLock { broadcastedThisSession.toSet() }
        val pendingChange: List<Cell> = pending
            .filter { it.txHash in session }
            .flatMap { row ->
                val pendingTx = try {
                    json.decodeFromString<Transaction>(row.signedTxJson)
                } catch (e: Exception) {
                    return@flatMap emptyList<Cell>()
                }
                pendingTx.cellOutputs.mapIndexedNotNull { idx, output ->
                    val outAddr = try {
                        AddressUtils.encode(output.lock, senderNetwork)
                    } catch (e: Exception) {
                        return@mapIndexedNotNull null
                    }
                    if (outAddr != fromAddress) return@mapIndexedNotNull null
                    Cell(
                        outPoint = OutPoint(row.txHash, "0x${idx.toString(16)}"),
                        capacity = output.capacity,
                        blockNumber = "0x0", // synthetic — not on chain yet
                        lock = output.lock,
                        type = output.type,
                        data = pendingTx.outputsData.getOrNull(idx) ?: ""
                    )
                }
            }
        // Dedup by outpoint, preferring the real (on-chain) cell: once a
        // pending tx confirms, its change appears in both liveFiltered and
        // pendingChange for the brief window before the watchdog clears the
        // row. Selecting the same outpoint twice would build a tx with a
        // duplicate input and fail. liveFiltered is first, so distinctBy
        // keeps the real cell.
        val filtered = (liveFiltered + pendingChange)
            .filter { it.outPoint !in reserved && it.isPlainCapacity(senderScript) }
            .distinctBy { "${it.outPoint.txHash}:${it.outPoint.index}" }
        logger.d(
            TAG,
            "resolveSpendableCells: ${liveCells.size} live, ${reserved.size} reserved, " +
                "${pendingChange.size} synthetic-change, ${filtered.size} available"
        )
        return filtered
    }

    /**
     * Inputs of this wallet's confirmed-but-not-yet-indexed broadcasts (N1).
     * Also learns the inputs of rows that are active now, so a row confirmed by
     * the watchdog later is still held.
     */
    private suspend fun confirmedHeldInputs(
        active: List<PendingBroadcastRecord>,
        liveCells: List<Cell>,
        walkGeneration: Long,
        walletId: String,
        network: String,
    ): Set<OutPoint> {
        val live = liveCells.mapTo(HashSet()) { it.outPoint }
        val activeHashes = active.mapTo(HashSet()) { it.txHash }
        return sessionMutex.withLock {
            for (row in active) {
                val inputs = runCatching { json.decodeFromString<List<OutPoint>>(row.reservedInputs).toSet() }.getOrNull() ?: continue
                if (row.txHash !in heldInputs) {
                    heldInputs[row.txHash] = HeldInputs(walletId, network, inputs, row.submittedAtTipBlock, bumpGeneration(walletId, network))
                }
            }
            // Read the tip only when something is held, so an ordinary send is unchanged.
            var tip: Long? = null
            val held = mutableSetOf<OutPoint>()
            val iterator = heldInputs.entries.iterator()
            while (iterator.hasNext()) {
                val (hash, entry) = iterator.next()
                if (entry.walletId != walletId || entry.network != network || hash in activeHashes) continue
                val now = tip ?: currentTipNumberOrZero().also { tip = it }
                val expired = now > 0L && now - entry.notedAtTip > HELD_MAX_BLOCKS
                // A failed attempt releases its inputs at once; a vanished row confirmed.
                // A hold is retired on the evidence of a walk only if that walk started after the hold was noted.
                val walkIsNewer = walkGeneration >= entry.notedGeneration
                if (expired || (walkIsNewer && entry.inputs.none { it in live }) || pendingBroadcasts.getFailedRow(hash) != null) {
                    iterator.remove()
                    // Publish at once, before the next suspension (tip or failed-row lookup): if this quote is
                    // cancelled or a lookup throws, older walks must already be refused.
                    bumpGeneration(walletId, network)
                } else {
                    held += entry.inputs
                }
            }
            held
        }
    }

    /**
     * Guards a confirmed send against a fee that moved between the review and
     * the broadcast (a cell confirmed, a pending tx resolved). Refusing is the
     * safe branch: the user re-opens the sheet and confirms the new number
     * rather than silently paying a fee they never saw.
     */
    private fun verifyExpectedFee(
        recipients: List<RecipientOutput>,
        availableCells: List<Cell>,
        expectedFeeShannons: Long?,
    ) {
        if (expectedFeeShannons == null) return
        val actualFee = transactionBuilder.planTransfer(recipients, availableCells).feeShannons
        if (actualFee != expectedFeeShannons) {
            throw IllegalStateException(
                "Fee changed since you reviewed this transaction " +
                    "(expected $expectedFeeShannons, actual $actualFee shannons). " +
                    "Nothing was sent, please review and confirm again."
            )
        }
    }

    /**
     * The wallet's live cells, one shared walk per (wallet, network, script).
     * Concurrent callers join the walk in flight; a caller giving up (timeout,
     * cancellation) does not cancel it for the others. A lost page mid-walk
     * throws [PartialLedgerReadException] to every waiter.
     */
    private suspend fun readLiveCells(fromAddress: String, network: NetworkType, walletId: String): Walk {
        val script = requireNotNull(AddressUtils.parseAddress(fromAddress)) { "Invalid sender address" }
        // Walks are shared only between callers that saw the same hold generation.
        val generation = sessionMutex.withLock { generationOf(walletId, network.name) }
        // The walk runs on the pipeline's query dispatcher, or the first caller's when none was given.
        val within = queryContext[ContinuationInterceptor]
            ?: currentCoroutineContext()[ContinuationInterceptor]
            ?: EmptyCoroutineContext
        val read = cellReads.runWithin(CellReadKey(walletId, network.name, script, generation), within) {
            getCells(fromAddress).getOrThrow()
        }
        return Walk(read.items, generation, read.complete)
    }

    /**
     * Runs [body] over a walk that is current with the held inputs; if a hold changed after the
     * walk started, walks again (a few times, then a transient "try again").
     */
    private suspend fun <T> onFreshWalk(read: suspend () -> Walk, body: suspend (Walk) -> T): T {
        repeat(STALE_WALK_RETRIES) {
            try {
                return body(read())
            } catch (_: StaleWalkException) {
                // fall through to a new walk
            }
        }
        throw SpendableReadTimeoutException()
    }

    /** A read-only quote: walk outside the lock, then filter reservations and run [use] under it. */
    private suspend fun <T : Any> quote(
        fromAddress: String,
        network: NetworkType,
        walletId: String,
        bounded: Boolean,
        /** MAX-style quotes mean "all eligible inputs": refuse when the walk stopped at its page cap. */
        requireComplete: Boolean = false,
        use: suspend (List<Cell>) -> T,
    ): T {
        val run: suspend () -> T = {
            onFreshWalk({ readLiveCells(fromAddress, network, walletId) }) { walk ->
                sendMutex.withLock {
                    val cells = resolveSpendableCells(walk, fromAddress, network, walletId, network.name)
                    if (requireComplete && !walk.complete) throw WalletTooLargeForMaxException()
                    use(cells)
                }
            }
        }
        // One deadline for the whole quote (walks, stale retries, lock wait), not per walk. The shared walk is not
        // cancelled: it belongs to the pipeline scope and other waiters keep it.
        return if (bounded) withTimeoutOrNull(spendableReadTimeoutMs) { run() } ?: throw SpendableReadTimeoutException() else run()
    }

    /** Live spendable cells for an explicit sender address, as the repository read them. */
    private suspend fun getCells(address: String): Result<CellsResponse> = runCatching {
        val script = AddressUtils.parseAddress(address)
            ?: throw Exception("Invalid address: $address")
        ledger.getCells(script, 100, null).getOrThrow()
    }

    /**
     * Parsed tip block number, or 0L if the light client hasn't reported a
     * header yet (cold start) or the header failed to decode (transient bridge
     * error). Hops to [queryContext] because `LightClientReadOnly`, which this
     * replaces, forced `Dispatchers.IO` for the blocking bridge call.
     */
    private suspend fun currentTipNumberOrZero(): Long = withContext(queryContext) {
        try {
            val tipStr = lightClient.getTipHeader() ?: return@withContext 0L
            val tip = json.decodeFromString<JniHeaderView>(tipStr)
            tip.number.removePrefix("0x").toLong(16)
        } catch (e: Exception) {
            logger.w(TAG, "currentTipNumberOrZero failed: ${e.message}")
            0L
        }
    }

    private fun publishTip(n: Long) = syncEngine.publishTip(n)

    companion object {
        /**
         * The send path logged under "GatewayRepository" before the extraction.
         * The message texts are unchanged, so a logcat filter on the text still
         * matches; a filter on the tag has to be pointed here.
         */
        private const val TAG = "SendPipeline"

        /** A held input is dropped after this many blocks whatever the index says (> SCOPED_FILTER_LAG). */
        internal const val HELD_MAX_BLOCKS = 200L

        /** How long Review and MAX wait for the shared cell walk before answering "try again". */
        internal const val SPENDABLE_READ_TIMEOUT_MS = 25_000L

        /** How many times a read walks again after a held input changed under it. */
        private const val STALE_WALK_RETRIES = 3

        // Matches SEND_ERROR_PREFIX in the Rust bridge (query.rs): a rejected
        // broadcast answers "__SEND_ERROR__:<reason>" instead of null.
        const val BROADCAST_ERROR_PREFIX = "__SEND_ERROR__:"
    }
}

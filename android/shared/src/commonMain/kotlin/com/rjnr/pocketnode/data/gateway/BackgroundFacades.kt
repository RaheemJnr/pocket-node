package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.sync.CatchUp
import com.rjnr.pocketnode.data.storage.TransactionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.coroutines.CoroutineContext

/*
 * Thin wrappers that give the iOS app calls it can make from Swift. They add no behaviour of their
 * own: a Swift caller cannot pass a Kotlin suspend lambda, build a `kotlin.Result` or create a
 * `CoroutineScope`, and these classes do those parts.
 */

/**
 * [CatchUp.run] for a caller that has already brought the node up (the iOS background handler waits
 * for it in Swift first), so the readiness step is a constant `true`.
 */
class ReadyNodeCatchUp(private val catchUp: CatchUp) {
    suspend fun run(deadlineEpochMs: Long): CatchUp.Result =
        catchUp.run(deadlineEpochMs, nodeReady = { true })
}

/** A [TransactionStatusSource] over [LedgerReader], for the startup reconciler. */
class LedgerStatusSource(private val ledger: LedgerReader) : TransactionStatusSource {
    override suspend fun fetch(hash: String): Result<TransactionStatusResponse> =
        ledger.getTransactionStatus(hash)
}

/** Which wallet and network the app is on right now. Read from the reconciler's own thread. */
interface ReconcileContext {
    fun activeWalletId(): String?
    fun networkName(): String
}

/**
 * Starts [StartupReconciler.reconcile] on a scope of its own, with the ready gate wired: the first
 * pass runs as soon as [catchUp] reports the node on a fresh tip with every script within 10 blocks,
 * waiting at most the reconciler's own 90 s, and falls back to its 15 s wait otherwise.
 *
 * The caller has already brought the node up, so the gate's readiness step is a constant `true`.
 */
class StartupReconcileLauncher(
    private val reconciler: StartupReconciler,
    private val transactions: TransactionStore,
    private val statusSource: TransactionStatusSource,
    private val catchUp: CatchUp,
    private val clock: Clock,
    private val scopeContext: CoroutineContext = Dispatchers.Default,
) {
    /** The scope of the latest [launch]. A new launch cancels the previous one's loop. */
    private var scope: CoroutineScope? = null

    /**
     * Starts the reconcile for [walletId], cancelling the previous launch's loop first, so rapid
     * wallet switches never stack pollers. Does nothing, and polls nothing, when the wallet has no
     * orphan pending rows (almost always): the reconciler would stop after its first pass anyway,
     * and the catch-up gate it waits on costs a poll every few seconds.
     *
     * [catchUp] should be built with a slow poll (5 s): it is a gate, not a progress display.
     */
    suspend fun launch(walletId: String, networkName: String, context: ReconcileContext) {
        scope?.cancel()
        scope = null
        val orphans = try {
            transactions.getOrphanPendingHashes(walletId, networkName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (orphans.isEmpty()) return
        val scope = CoroutineScope(SupervisorJob() + scopeContext)
        this.scope = scope
        reconciler.reconcile(
            walletId = walletId,
            networkName = networkName,
            scope = scope,
            currentContext = { context.activeWalletId()?.let { it to context.networkName() } },
            readyGate = {
                catchUp.run(clock.nowMs() + GATE_BUDGET_MS, nodeReady = { true }).outcome ==
                    CatchUp.Outcome.CAUGHT_UP
            },
            statusSource = statusSource,
        )
    }

    fun close() {
        scope?.cancel()
    }

    private companion object {
        /** Under the reconciler's own 90 s gate timeout. */
        const val GATE_BUDGET_MS = 60_000L
    }
}

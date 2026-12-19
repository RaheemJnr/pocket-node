package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.sync.TxFetchResult
import com.rjnr.pocketnode.data.sync.toBroadcastObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

fun interface TransactionStatusSource {
    suspend fun fetch(hash: String): Result<TransactionStatusResponse>
}

/** Bounded, read-only cold-start recovery. Unavailable/absent transactions remain pending. */
class StartupReconciler(
    private val pendingBroadcasts: PendingBroadcastStore,
    private val transactions: TransactionStore,
    private val logger: Logger,
    private val clock: Clock = SystemClock,
) {
    /**
     * Schedule the four passes on [scope].
     *
     * [readyGate], when given, replaces the fixed 15 s first wait: the first
     * pass runs as soon as the gate returns true, waiting at most 90 s for it,
     * and falls back to the 15 s wait, counted from when the gate started, when the
     * gate says false, throws or times out. Later passes keep 30/60/120 s. Null keeps the original timing.
     * [readyGate] sits before [statusSource] so existing trailing-lambda call
     * sites keep compiling unchanged.
     */
    suspend fun reconcile(
        walletId: String,
        networkName: String,
        scope: CoroutineScope,
        currentContext: () -> Pair<String, String>?,
        readyGate: (suspend () -> Boolean)? = null,
        statusSource: TransactionStatusSource,
    ) {
        val context = walletId to networkName
        scope.launch {
            // Four finite passes allow a lagging client to catch up within this process.
            // The watchdog owns rows with a pending_broadcasts record; neither path resends.
            for ((index, wait) in listOf(15_000L, 30_000L, 60_000L, 120_000L).withIndex()) {
                if (index == 0 && readyGate != null) {
                    val gateStart = clock.nowMs()
                    val ready = try {
                        withTimeoutOrNull(GATE_TIMEOUT_MS) { readyGate() } == true
                    } catch (e: CancellationException) {
                        // A cancellation the gate raised itself (an inner timeout) is a
                        // "not ready"; only our own cancellation stops the passes.
                        if (!currentCoroutineContext().isActive) throw e
                        logger.w(TAG, "Ready gate cancelled itself: ${e.message}")
                        false
                    } catch (e: Exception) {
                        logger.w(TAG, "Ready gate unavailable: ${e.message}")
                        false
                    }
                    // The 15 s grace counts from the start of the gate, not from its end.
                    if (!ready) delay((wait - (clock.nowMs() - gateStart)).coerceAtLeast(0L))
                } else {
                    delay(wait)
                }
                currentCoroutineContext().ensureActive()
                if (currentContext() != context) return@launch
                if (!pass(walletId, networkName, { currentContext() == context }, statusSource)) return@launch
            }
        }
    }

    /**
     * One read-only pass for a background handler, stopped at [deadlineEpochMs].
     * Rows the pass did not reach stay pending, exactly as on a transient failure.
     * Returns true when the pass finished, false when the deadline cut it short.
     */
    suspend fun reconcileOnce(
        walletId: String,
        networkName: String,
        statusSource: TransactionStatusSource,
        deadlineEpochMs: Long,
    ): Boolean =
        withTimeoutOrNull(deadlineEpochMs - clock.nowMs()) {
            pass(walletId, networkName, { true }, statusSource)
            true
        } ?: false

    /** Returns false when the caller should stop (nothing left, or the context moved on). */
    private suspend fun pass(
        walletId: String,
        networkName: String,
        stillCurrent: () -> Boolean,
        statusSource: TransactionStatusSource,
    ): Boolean {
        val hashes = try {
            transactions.getOrphanPendingHashes(walletId, networkName)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            logger.w(TAG, "Orphan lookup unavailable: ${e.message}")
            return true
        }
        if (hashes.isEmpty()) return false
        for (hash in hashes) {
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return false
            try {
                val response = withTimeoutOrNull(10_000L) { statusSource.fetch(hash).getOrThrow() }
                currentCoroutineContext().ensureActive()
                if (!stillCurrent()) return false
                val status = when (response?.toBroadcastObservation(hash)) {
                    is TxFetchResult.OnChain -> "CONFIRMED"
                    TxFetchResult.Rejected -> "FAILED"
                    else -> null
                }
                if (status != null) transactions.reconcileOrphan(hash, walletId, networkName, status)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { logger.w(TAG, "Orphan observation unavailable: ${e.message}") }
        }
        return true
    }

    companion object {
        private const val TAG = "StartupReconciler"
        private const val GATE_TIMEOUT_MS = 90_000L
    }
}

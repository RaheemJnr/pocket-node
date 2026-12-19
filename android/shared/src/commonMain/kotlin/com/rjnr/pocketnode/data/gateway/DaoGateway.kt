package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.crypto.toHexStringNoPrefix
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.*
import com.rjnr.pocketnode.data.send.SendContext
import com.rjnr.pocketnode.data.send.SendPipeline
import com.rjnr.pocketnode.data.storage.DaoCellRow
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.HeaderCache
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockRow
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawRow
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.storage.hasVerifiedBlockAssociation
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.wallet.WalletInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The chain-dependent writes of one DAO refresh, staged while it reads and
 * applied together in one [ChainCacheGate.commitIfCurrent].
 */
private typealias DaoMutations = MutableList<suspend () -> Unit>

/**
 * The Nervos DAO surface, extracted from [GatewayRepository] (#460).
 *
 * Everything the DAO screen drives lives here: listing deposits (live scan,
 * cached-row merge, pending-withdraw overlay), the deeper rescan for deposits
 * that predate the sync window, and the three chain operations (deposit,
 * phase-1 withdraw, phase-2 unlock) with their V2 key-supplied overloads.
 *
 * These are the repository's bodies MOVED, not rewritten. The ordering, the
 * pending-row bookkeeping, the reservation-filter routing and the error
 * strings are load-bearing and all unchanged. [GatewayRepository] keeps a
 * one-line forward per public member, so ViewModels see the same API.
 *
 * The repository state a DAO call needs (active wallet, network, address,
 * signing key, the script-registration and send seams) arrives as
 * [DaoContext]. Its members are suppliers rather than snapshots on purpose:
 * each one is read at exactly the point the original code read it, so a
 * wallet switch mid-operation is observed the same way it was before.
 *
 * Storage goes through the shared seams: the two pending-marker tables via
 * [PendingDaoWithdrawStore] and [PendingDaoUnlockStore], and the cached
 * transaction status via [TransactionStore.getStatus]. The two DAO
 * calculations go through [LightClientApi], and wall-clock reads through
 * [clock].
 *
 * A refresh reads under one [verificationCacheGate] ticket and stages every
 * chain-dependent write (header cache, `dao_cells`, marker deletes) as a
 * mutation, applied in one [ChainCacheGate.commitIfCurrent], so a read that a
 * network switch or a verification-epoch cleanup superseded can neither
 * retire local intent nor repopulate a cache. Those staged writes go to
 * [daoCells] and [headerCache] directly: inside the commit a failure must
 * roll the batch back, not be swallowed. [recovery] projects every published
 * position through the withdrawal-recovery guards (none on iOS).
 */
class DaoGateway(
    private val pendingDaoWithdraws: PendingDaoWithdrawStore,
    private val pendingDaoUnlocks: PendingDaoUnlockStore,
    private val transactionStore: TransactionStore,
    private val daoSyncManager: DaoSyncManager,
    private val daoDepositReader: DaoDepositReader,
    private val daoHeaderResolver: DaoHeaderResolver,
    private val lightClient: LightClientReadOnly,
    private val lightClientApi: LightClientApi,
    private val transactionBuilder: TransactionBuilder,
    private val sendPipeline: SendPipeline,
    private val logger: Logger,
    private val daoCells: DaoCellStore,
    private val headerCache: HeaderCache,
    private val verificationCacheGate: ChainCacheGate,
    private val recovery: DaoRecoveryView,
    /**
     * The broadcast watchdog's table. Read for the broadcast's submit tip and
     * liveness, and (on a handback, or when a retry is proven dead) the row is
     * released. Its persisted `nullCount` is deliberately NOT used: the
     * "not found" evidence [daoDroppedTxHandback] needs is counted per node
     * run, after the light client has synced past the submit tip.
     */
    private val pendingBroadcasts: PendingBroadcastStore,
    private val clock: Clock = SystemClock,
) {

    /**
     * Positions handed back this process, keyed by network, wallet and
     * normalized outpoint. In memory only: the line it drives is a hint, and
     * the handback itself (the cleared marker) is what is persisted.
     */
    private val handedBack = mutableSetOf<String>()
    private val handedBackLock = Mutex()

    private fun handedBackKey(network: String, walletId: String, outPointKey: String) =
        "$network|$walletId|$outPointKey"

    /**
     * Consecutive "node answered unknown" counts for a marker's transaction in
     * THIS process, counted only once the light client's sync head is past the
     * broadcast's submit tip plus [DAO_HANDBACK_SYNC_MARGIN_BLOCKS]. Any other
     * answer (in the pool, an exception, unreachable) or a sync head that is
     * not there yet resets it to zero. Guarded by [handedBackLock].
     */
    private val runNotFound = mutableMapOf<String, Int>()

    /** What one refresh's gated commit actually did to handed-back positions. */
    private class HandbackOutcome {
        /** Handbacks the commit performed (keys), set only if the commit succeeded. */
        val performed = mutableSetOf<String>()

        /** Handbacks the commit declined because the broadcast row changed. */
        val aborted = mutableSetOf<String>()

        /**
         * Transactions whose broadcast rows the commit deleted. Their held inputs are released
         * after the commit, not inside it: releasing takes the pipeline's session mutex, which a
         * reader holds while it reads the database, and a database with a single connection
         * (a low-RAM device runs without WAL) would deadlock a writer waiting on that mutex.
         */
        val released = mutableListOf<String>()
    }

    /** True while the broadcast row for [txHash] still exists and is neither on chain nor failed. */
    private suspend fun broadcastStillActive(ctx: DaoContext, txHash: String): Boolean =
        pendingBroadcasts.getActive(ctx.walletId(), ctx.network().name)
            .any {
                it.txHash.equals(txHash, ignoreCase = true) &&
                    (it.state == PendingBroadcastRecord.STATE_BROADCASTING ||
                        it.state == PendingBroadcastRecord.STATE_BROADCAST)
            }


    private suspend fun clearHandedBack(key: String) = handedBackLock.withLock { handedBack.remove(key) }

    /**
     * The repository-owned state and seams one DAO call reads. Supplied per
     * call by `GatewayRepository.daoContext()`.
     */
    class DaoContext(
        val network: () -> NetworkType,
        val walletId: () -> String,
        val walletInfo: () -> WalletInfo?,
        val currentAddress: () -> String?,
        /** The active script's current sync head, via `LedgerReader`. */
        val existingScriptBlock: () -> Long,
        val privateKey: suspend () -> ByteArray,
        /** Sender snapshot for one [SendPipeline] call, same as the transfer path. */
        val sendContext: () -> SendContext,
        /**
         * Chain status of one transaction, via `LedgerReader`. Consulted only
         * to settle an unlock marker the local cache never scored (#529), so
         * it costs nothing on an ordinary refresh.
         */
        val transactionStatus: suspend (String) -> Result<TransactionStatusResponse>,
        /** statuses, walletIds, cmd, allowRewind -> accepted. */
        val setScriptsAndRecord: suspend (List<JniScriptStatus>, List<String>, Int, Boolean) -> Boolean,
    )

    // Cache-first header read; the resolver itself is network-agnostic, the
    // network arg is supplied here (#106 phase 2).
    private suspend fun getOrFetchHeader(ctx: DaoContext, blockHash: String): JniHeaderView? =
        daoHeaderResolver.getOrFetchHeader(blockHash, ctx.network())

    suspend fun getDaoDeposits(ctx: DaoContext): Result<List<DaoDeposit>> =
        getDaoDepositsScan(ctx).map { it.deposits }

    /**
     * [getDaoDeposits] plus whether the live walk read every page. The iOS
     * screen tells the user when it did not; Android only needs the list.
     */
    suspend fun getDaoDepositsScan(ctx: DaoContext): Result<DaoScan> = runCatching {
        val network = ctx.network()
        val ticket = verificationCacheGate.requireReadyRevision(network.name)
        val walletId = ctx.walletId()
        val info = ctx.walletInfo() ?: throw Exception("No wallet")
        val windowStart = ctx.existingScriptBlock()
        // One refresh decides against one wallet, network and window, even if
        // the live suppliers move while it reads.
        val snapshot = DaoContext(
            network = { network }, walletId = { walletId }, walletInfo = { info },
            currentAddress = ctx.currentAddress, existingScriptBlock = { windowStart },
            privateKey = ctx.privateKey, sendContext = ctx.sendContext,
            transactionStatus = ctx.transactionStatus, setScriptsAndRecord = ctx.setScriptsAndRecord,
        )
        val mutations: DaoMutations = mutableListOf()
        val currentEpoch = lightClient.getCurrentEpoch().getOrNull()
        val headers = mutableListOf<JniHeaderView>()
        // A page the light client could not answer throws here, before
        // anything is written or retired: a short list must never be read as
        // spent deposits.
        val scan = daoDepositReader.scan(info.script, currentEpoch, network, headers)
        for (header in headers) {
            mutations.add { headerCache.put(header, network.name) }
        }
        // #357: drop a spent deposit's stale DEPOSITED entry that the light
        // client still lists alongside its new withdrawing cell, before the
        // pending-withdraw overlay would paint it a duplicate "Confirming…".
        val deduped = dedupeWithdrawnDeposits(scan.deposits)
        // #434: outpoints consumed by a live withdrawing cell's phase-1 tx,
        // normalized. Read once: both the merge (retirement) and the withdraw
        // overlay (marker clearing) take it as their structural proof of a
        // phase-1 spend.
        val consumedByLive = deduped.flatMap { it.consumedDepositOutPoints }
            .map { normalizedOutPointKey(it.txHash, it.index) }
            .toSet()
        // The transaction that consumed each deposit (the live withdrawing
        // cell's own tx), so a retry whose input a DIFFERENT committed
        // transaction spent can be recognized as dead.
        val consumedByTx = deduped.flatMap { d ->
            d.consumedDepositOutPoints.map { normalizedOutPointKey(it.txHash, it.index) to d.outPoint.txHash }
        }.toMap()
        val outcome = HandbackOutcome()
        // #529: read the phase-2 markers ONCE, before anything consumes them.
        // The merge needs them to decide whether an absent cell was spent, and
        // the overlay deletes the markers it resolves, so the overlay must not
        // run first or the merge would see no marker on the very poll where
        // the unlock resolves.
        val pendingUnlocks = readPendingUnlocks(snapshot, deduped)
        val merged = mergeWithCachedDaoDeposits(
            snapshot, deduped, pendingUnlocks, scan.complete, consumedByLive, mutations, currentEpoch,
        )
        val mergedResult = applyPendingUnlockOverlay(
            snapshot,
            applyPendingWithdrawOverlay(snapshot, merged, consumedByLive, consumedByTx, mutations, outcome),
            pendingUnlocks,
            mutations,
            outcome,
        )
        val result = mergedResult.map { recovery.project(network, walletId, it) }
        // All chain-dependent writes are staged. No old read can retire local
        // intent or repopulate caches after close/epoch cleanup supersedes it.
        verificationCacheGate.commitIfCurrent(network.name, ticket) {
            for (mutation in mutations) mutation()
        }
        verificationCacheGate.requireCurrent(network.name, ticket)
        check(ctx.network() == network && ctx.walletId() == walletId) { "Wallet changed" }
        // The rows are gone for good now: free the reservations that stood in for them.
        for (txHash in outcome.released) sendPipeline.releaseHeldInputs(txHash)
        val invalidation = recovery.invalidation.value
        // The commit succeeded: only now does the in-memory line exist, and the
        // run counters of the transactions it released are spent.
        val flagged = handedBackLock.withLock {
            handedBack.addAll(outcome.performed)
            handedBack.toSet()
        }
        val published = result.map { recovery.project(network, walletId, it) }.map {
            val actionable = it.status == DaoCellStatus.DEPOSITED || it.status == DaoCellStatus.UNLOCKABLE
            val key = handedBackKey(network.name, walletId, normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index))
            when {
                // A handback the commit declined: the position still has its
                // transaction in flight, so it must not be offered again.
                actionable && key in outcome.aborted -> it.copy(
                    status = if (it.status == DaoCellStatus.DEPOSITED) DaoCellStatus.WITHDRAWING else DaoCellStatus.UNLOCKING,
                )
                actionable && key in flagged -> it.copy(earlierTxNotConfirmed = true)
                else -> it
            }
        }
        check(recovery.invalidation.value == invalidation) { "Withdrawal verification changed" }
        verificationCacheGate.requireCurrent(network.name, ticket)
        check(ctx.network() == network && ctx.walletId() == walletId) { "Wallet changed" }
        DaoScan(deposits = published, complete = scan.complete)
    }.onFailure { if (it is CancellationException) throw it }

    /**
     * #347: overlay in-flight phase-1 withdraws onto the deposit list. The
     * deposit cell scans as DEPOSITED until the withdraw commits and is
     * indexed, so without this a just-withdrawn deposit looks withdrawable
     * again (double-withdraw) and the only "withdrawing" signal — the
     * in-memory banner — is lost on restart. The persisted marker carries the
     * state across process death; [resolvePendingWithdraw] decides per marker
     * whether to overlay WITHDRAWING, retire it (committed / failed), or keep
     * it untouched when the deposit is absent with no proof of why.
     */
    private suspend fun applyPendingWithdrawOverlay(
        ctx: DaoContext,
        deposits: List<DaoDeposit>,
        consumedByLive: Set<String>,
        consumedByTx: Map<String, String>,
        mutations: DaoMutations,
        outcome: HandbackOutcome,
    ): List<DaoDeposit> {
        val walletId = ctx.walletId()
        if (walletId.isEmpty()) return deposits
        val network = ctx.network().name
        val pending = runCatching { pendingDaoWithdraws.getByWalletAndNetwork(walletId, network) }
            .getOrDefault(emptyList())
        if (pending.isEmpty()) return deposits

        val depositedKeys = deposits
            .filter { it.status == DaoCellStatus.DEPOSITED }
            .map { normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) }
            .toSet()

        val overlayKeys = mutableSetOf<String>()
        for (p in pending) {
            val k = normalizedOutPointKey(p.depositTxHash, p.depositIndex)
            val stillDeposited = k in depositedKeys
            val cached = runCatching {
                transactionStore.cachedInclusion(p.withdrawTxHash)
            }.getOrNull()
            val inclusionVerified = cached.hasVerifiedBlockAssociation(network)
            val chainStatus = if (!inclusionVerified && cached?.status != "FAILED") {
                chainStatusFor(ctx, p.withdrawTxHash)
            } else null
            val verdict = verdictOf(chainStatus)
            val liveDeposit = deposits.firstOrNull {
                it.status == DaoCellStatus.DEPOSITED &&
                    normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) == k
            }?.takeIf { !it.awaitingIndex && !it.outsideSyncWindow }
            val handBack = stillDeposited && k !in consumedByLive &&
                shouldHandBack(
                    ctx = ctx,
                    txHash = p.withdrawTxHash,
                    markerAgeMs = (clock.nowMs() - p.createdAt).coerceAtLeast(0L),
                    chainStatus = chainStatus,
                    cellLive = liveDeposit != null,
                    cacheStatus = cached?.status,
                )
            val resolution = resolvePendingWithdraw(
                stillDeposited, k in consumedByLive, cached?.status, verdict, inclusionVerified,
                droppedHandback = handBack,
            )
            if (handBack && resolution == PendingWithdrawResolution.CLEAR_FAILED) {
                val key = handedBackKey(network, walletId, k)
                // The dropped transaction still reserves its fee cell, which
                // would leave a one-cell wallet unable to retry. Releasing the
                // watchdog row touches no Activity status. The decision was
                // taken from reads made before this commit, so the commit
                // re-reads the row and declines (leaving the marker) if the
                // watchdog moved it on in the meantime.
                mutations.add {
                    if (broadcastStillActive(ctx, p.withdrawTxHash)) {
                        pendingDaoWithdraws.deleteByDeposit(p.depositTxHash, p.depositIndex)
                        pendingBroadcasts.delete(p.withdrawTxHash)
                        outcome.released.add(p.withdrawTxHash)
                        outcome.performed.add(key)
                    } else {
                        outcome.aborted.add(key)
                    }
                }
            } else when (resolution) {
                PendingWithdrawResolution.OVERLAY -> overlayKeys.add(k)
                PendingWithdrawResolution.CLEAR_CONFIRMED,
                PendingWithdrawResolution.CLEAR_FAILED -> {
                    mutations.add { pendingDaoWithdraws.deleteByDeposit(p.depositTxHash, p.depositIndex) }
                    // A retry whose deposit a DIFFERENT, committed and verified
                    // transaction spent is dead: terminal evidence (the live
                    // withdrawing cell that consumed the deposit), never
                    // absence. Release its reservation and fail its Activity
                    // row so neither stays pending forever.
                    val consumer = consumedByTx[k]
                    if (resolution == PendingWithdrawResolution.CLEAR_CONFIRMED && k in consumedByLive &&
                        consumer != null && !consumer.equals(p.withdrawTxHash, ignoreCase = true) &&
                        cached?.status == "PENDING"
                    ) {
                        mutations.add {
                            pendingBroadcasts.delete(p.withdrawTxHash)
                            outcome.released.add(p.withdrawTxHash)
                            transactionStore.updateTransactionStatus(p.withdrawTxHash, "FAILED")
                        }
                    }
                }
                PendingWithdrawResolution.KEEP -> Unit
            }
        }
        if (overlayKeys.isEmpty()) return deposits
        return deposits.map {
            if (normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) in overlayKeys) {
                it.copy(status = DaoCellStatus.WITHDRAWING)
            } else it
        }
    }

    /**
     * One persisted phase-2 marker plus the unlock transaction's locally
     * cached status, read together so the merge and the overlay decide on
     * exactly the same facts within one [getDaoDeposits] call (#529).
     */
    private class PendingUnlock(
        val entity: PendingDaoUnlockRow,
        val state: DaoUnlockMarkerState,
        val stillLive: Boolean,
        /** The unlock was dropped from the pool; see [daoDroppedTxHandback]. */
        val handedBack: Boolean = false,
    ) {
        val cellKey: String = normalizedOutPointKey(entity.withdrawingTxHash, entity.withdrawingIndex)
    }

    /**
     * Every cached DAO row of the active wallet, active and completed alike,
     * indexed by normalized outpoint and carrying the exact (txHash, index)
     * strings it is stored under, which is what a status write must name.
     */
    private suspend fun cachedRowKeys(ctx: DaoContext): Map<String, Pair<String, String>> {
        val walletId = ctx.walletId().takeIf { it.isNotEmpty() } ?: return emptyMap()
        val network = ctx.network().name
        val rows = runCatching {
            daoSyncManager.getActiveDeposits(network, walletId) +
                daoSyncManager.getCompletedDeposits(network, walletId)
        }.getOrDefault(emptyList())
        return rows.associate {
            normalizedOutPointKey(it.txHash, it.index) to (it.txHash to it.index)
        }
    }

    /**
     * What the chain says about an unlock transaction, or
     * [DaoUnlockChainVerdict.UNKNOWN] when it will not say (#529). Every
     * failure mode collapses to UNKNOWN on purpose: the caller must never
     * read "could not tell" as "spent".
     */
    private suspend fun chainVerdictFor(ctx: DaoContext, txHash: String): DaoUnlockChainVerdict =
        verdictOf(chainStatusFor(ctx, txHash))

    /**
     * The node's answer for [txHash], or null when it gave none: a failed
     * lookup, an exception, or an answer about a different transaction. A
     * cancellation is rethrown.
     */
    private suspend fun chainStatusFor(ctx: DaoContext, txHash: String): TransactionStatusResponse? {
        val status = try {
            ctx.transactionStatus(txHash).getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return status
    }

    private fun verdictOf(status: TransactionStatusResponse?): DaoUnlockChainVerdict = when {
        status == null -> DaoUnlockChainVerdict.UNKNOWN
        status.status == "committed" -> DaoUnlockChainVerdict.COMMITTED
        status.status == "rejected" -> DaoUnlockChainVerdict.REJECTED
        status.isPending() -> DaoUnlockChainVerdict.IN_POOL
        else -> DaoUnlockChainVerdict.UNKNOWN
    }

    /**
     * Gather the facts [daoDroppedTxHandback] needs and ask it. [chainStatus]
     * is the lookup the caller already made for this refresh, so no second
     * node call is spent.
     *
     * Evidence is counted per node run, after the light client has synced past
     * the broadcast's submit tip: a client that is behind, or that lost its
     * pool across a restart, answers "unknown" for a transaction that did
     * commit, so those answers must not count. Anything that is not a clean
     * "unknown" from a caught-up client (in the pool, an exception, no answer,
     * a cached status other than PENDING, no live cell, no watchdog row)
     * resets the run count to zero.
     */
    private suspend fun shouldHandBack(
        ctx: DaoContext,
        txHash: String,
        markerAgeMs: Long,
        chainStatus: TransactionStatusResponse?,
        cellLive: Boolean,
        cacheStatus: String?,
    ): Boolean {
        val key = txHash.lowercase()
        suspend fun reset(): Boolean {
            handedBackLock.withLock { runNotFound.remove(key) }
            return false
        }
        // UNVERIFIED (a quarantined earlier confirmation) or CONFIRMED is
        // positive evidence the transaction landed: wait.
        if (cacheStatus != null && cacheStatus != "PENDING") return reset()
        if (!cellLive || chainStatus == null) return reset()
        val network = ctx.network().name
        val row = try {
            pendingBroadcasts.getActive(ctx.walletId(), network)
                .firstOrNull { it.txHash.equals(txHash, ignoreCase = true) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return reset()
        val syncHead = ctx.existingScriptBlock()
        val answeredNotFound = chainStatus.isUnknown() && chainStatus.txHash.equals(txHash, ignoreCase = true)
        val synced = daoSyncedPastSubmit(syncHead, row.submittedAtTipBlock)
        if (!answeredNotFound || !synced) return reset()
        val count = handedBackLock.withLock {
            val next = (runNotFound[key] ?: 0) + 1
            runNotFound[key] = next
            next
        }
        return daoDroppedTxHandback(
            markerAgeMs = markerAgeMs,
            nodeAnsweredNotFound = answeredNotFound,
            notFoundThisRun = count,
            syncHead = syncHead,
            submittedAtTipBlock = row.submittedAtTipBlock,
            cellLiveInVerifiedScan = cellLive,
            gateReady = verificationCacheGate.isReady(network),
        )
    }

    /**
     * Every phase-2 marker for the active wallet, resolved against the
     * transaction cache, the marker's age and [liveDeposits] (the scan the
     * refresh is working from, before any cached rows are merged in).
     */
    private suspend fun readPendingUnlocks(
        ctx: DaoContext,
        liveDeposits: List<DaoDeposit>,
    ): List<PendingUnlock> {
        val walletId = ctx.walletId()
        if (walletId.isEmpty()) return emptyList()
        val rows = runCatching {
            pendingDaoUnlocks.getByWalletAndNetwork(walletId, ctx.network().name)
        }.getOrDefault(emptyList())
        if (rows.isEmpty()) return emptyList()
        val liveKeys = liveDeposits
            .map { normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) }
            .toSet()
        val now = clock.nowMs()
        return rows.map { row ->
            val cached = runCatching {
                transactionStore.cachedInclusion(row.unlockTxHash)
            }.getOrNull()
            val status = cached?.status
            val inclusionVerified = cached.hasVerifiedBlockAssociation(ctx.network().name)
            val ageMs = (now - row.createdAt).coerceAtLeast(0L)
            // Quarantined or status-only confirmations need fresh inclusion.
            // An unavailable node is not evidence to erase a local marker.
            val chainStatus = if (
                (ageMs >= DAO_UNLOCK_MARKER_GRACE_MS || status == "UNVERIFIED" || status == "CONFIRMED") &&
                !inclusionVerified && status != "FAILED"
            ) {
                chainStatusFor(ctx, row.unlockTxHash)
            } else {
                null
            }
            val verdict = verdictOf(chainStatus)
            val live = normalizedOutPointKey(row.withdrawingTxHash, row.withdrawingIndex) in liveKeys
            val handBack = shouldHandBack(
                ctx = ctx,
                txHash = row.unlockTxHash,
                markerAgeMs = ageMs,
                chainStatus = chainStatus,
                cellLive = live,
                cacheStatus = status,
            )
            PendingUnlock(
                entity = row,
                state = daoUnlockMarkerState(
                    unlockTxStatus = status,
                    markerAgeMs = ageMs,
                    chainVerdict = verdict,
                    cacheInclusionVerified = inclusionVerified,
                    droppedHandback = handBack,
                ),
                stillLive = live,
                handedBack = handBack,
            )
        }
    }

    /**
     * #529: overlay in-flight phase-2 unlocks onto the deposit list.
     *
     * The withdrawing cell keeps scanning UNLOCKABLE from the moment the
     * unlock is broadcast until the light client indexes the spend, minutes
     * during which the card offered "Unlock" again and accepted a second tap
     * that could only ever fail. This paints the cell UNLOCKING for that
     * window, from a persisted marker so a relaunch mid-unlock still shows a
     * spinner instead of a live Unlock button.
     *
     * A marker is deleted only once its transaction is terminal, so a later
     * failure can still hand the position back. On success the cached row is
     * marked COMPLETED at the same time; on failure it is restored to
     * UNLOCKABLE, which matters for a deposit the light client cannot see:
     * the cached row is then the only record that it exists at all.
     */
    private suspend fun applyPendingUnlockOverlay(
        ctx: DaoContext,
        deposits: List<DaoDeposit>,
        pendingUnlocks: List<PendingUnlock>,
        mutations: DaoMutations,
        outcome: HandbackOutcome,
    ): List<DaoDeposit> {
        if (pendingUnlocks.isEmpty()) return deposits
        // dao_cells is keyed by the exact strings the row was written with, so
        // the status write has to name the row's OWN spelling of the index.
        // Using the marker's would silently update zero rows while the marker
        // itself was deleted, losing the verdict entirely.
        val cachedKeys = cachedRowKeys(ctx)

        suspend fun retire(p: PendingUnlock, status: DaoCellStatus) {
            val row = cachedKeys[p.cellKey]
            daoCells.updateStatus(
                row?.first ?: p.entity.withdrawingTxHash,
                row?.second ?: p.entity.withdrawingIndex,
                status.name,
                clock.nowMs(),
            )
            pendingDaoUnlocks.deleteByWithdrawingCell(
                p.entity.withdrawingTxHash,
                p.entity.withdrawingIndex,
            )
        }

        fun retireMarker(p: PendingUnlock, status: DaoCellStatus) {
            mutations.add { retire(p, status) }
        }

        val overlayKeys = mutableSetOf<String>()
        for (p in pendingUnlocks) {
            when (resolvePendingUnlock(p.stillLive, p.state)) {
                PendingUnlockResolution.OVERLAY -> overlayKeys.add(p.cellKey)
                PendingUnlockResolution.RETIRE -> retireMarker(p, DaoCellStatus.COMPLETED)
                // The cell is the user's again. UNLOCKABLE is the state it was
                // in when they tapped: a withdrawing cell whose lock period is
                // over does not go back.
                PendingUnlockResolution.RESTORE -> {
                    if (p.handedBack) {
                        val key = handedBackKey(ctx.network().name, ctx.walletId(), p.cellKey)
                        // Re-checked inside the commit, as for a withdraw.
                        mutations.add {
                            if (broadcastStillActive(ctx, p.entity.unlockTxHash)) {
                                retire(p, DaoCellStatus.UNLOCKABLE)
                                pendingBroadcasts.delete(p.entity.unlockTxHash)
                                outcome.released.add(p.entity.unlockTxHash)
                                outcome.performed.add(key)
                            } else {
                                outcome.aborted.add(key)
                            }
                        }
                    } else {
                        retireMarker(p, DaoCellStatus.UNLOCKABLE)
                    }
                }
            }
        }
        if (overlayKeys.isEmpty()) return deposits
        return deposits.map {
            if (normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) in overlayKeys) {
                it.copy(status = DaoCellStatus.UNLOCKING)
            } else it
        }
    }

    /**
     * Deposit outpoints with an in-flight withdraw (#347) — used by the DAO
     * screen to rehydrate the "Withdrawing from DAO…" banner after restart.
     */
    suspend fun getInFlightWithdrawOutPoints(ctx: DaoContext): List<OutPoint> {
        val walletId = ctx.walletId().takeIf { it.isNotEmpty() } ?: return emptyList()
        return runCatching {
            pendingDaoWithdraws
                .getByWalletAndNetwork(walletId, ctx.network().name)
                .map { OutPoint(it.depositTxHash, it.depositIndex) }
        }.getOrDefault(emptyList())
    }

    /**
     * #332 windowing recovery. The light client only indexes cells created
     * AFTER the script's registered start block, so a DAO deposit older than
     * the chosen sync window silently vanishes from both the deposit list and
     * the balance. Mitigation:
     *  1. write-through: every live scan persists its deposits to dao_cells;
     *  2. reconcile: a cached active deposit the live scan no longer returns
     *     is marked COMPLETED only on structural proof of the spend (a live
     *     withdraw consumed it, or its unlock confirmed);
     *  3. merge: cached active deposits from BEFORE the window are appended,
     *     flagged [DaoDeposit.outsideSyncWindow] so the UI can offer the
     *     deeper-rescan recovery instead of pretending they don't exist;
     *  4. hold: cached rows the read cannot see yet (incomplete scan, unknown
     *     head, or a head that has not reached them) are appended flagged
     *     [DaoDeposit.awaitingIndex], listed and read-only, never retired.
     */
    private suspend fun mergeWithCachedDaoDeposits(
        ctx: DaoContext,
        live: List<DaoDeposit>,
        pendingUnlocks: List<PendingUnlock>,
        scanComplete: Boolean,
        consumedByLive: Set<String>,
        mutations: DaoMutations,
        currentEpoch: EpochInfo?,
    ): List<DaoDeposit> {
        val walletId = ctx.walletId()
        if (walletId.isEmpty()) return live
        val network = ctx.network().name
        val nowMs = clock.nowMs()

        // An unreadable association is not an empty history.
        val cached = daoSyncManager.requireActiveDepositHistory(network, walletId)
        val cachedByKey = cached.groupBy { normalizedOutPointKey(it.txHash, it.index) }
        // Older write-through could store both 0x0 and 0x00. Neither alias
        // may hide a conflicting historical association belonging to the same cell.
        val historicalHashesByKey = cachedByKey.mapValues { (_, rows) ->
            rows.mapNotNull { it.withdrawBlockHash?.lowercase() }.toSet()
        }
        // Write-through, staged: every live scan persists its deposits to
        // dao_cells. A live scan uses the same joined height map as cached
        // revalidation, so it must not erase a historical contradiction on the
        // next refresh.
        val checkedLive = live.map { position ->
            val key = normalizedOutPointKey(position.outPoint.txHash, position.outPoint.index)
            val priors = cachedByKey[key].orEmpty()
            val historicalHashes = historicalHashesByKey[key].orEmpty()
            val fresh = position.toDaoCellRow(network, walletId, nowMs)
            val hasGuard = recovery.guards(ctx.network(), position.outPoint).isNotEmpty()
            val guardValid = !hasGuard || recovery.validateGuard(ctx.network(), position.outPoint, walletId) != null
            fun checkedFor(row: DaoCellRow) =
                if (!guardValid) row.withoutWithdrawalEvidence()
                else if (row.withdrawBlockNumber != null) row.withWithdrawalEvidence(fresh, historicalHashes) else fresh
            // The display base may use either alias, but acceptance always
            // checks the full group's history, even when this alias has no hash.
            val checked = checkedFor(priors.firstOrNull() ?: fresh)
            mutations.add {
                for (prior in priors.ifEmpty { listOf(fresh) }) {
                    val current = daoCells.getByOutPoint(prior.txHash, prior.index)
                    if (current == null) {
                        daoCells.upsert(checkedFor(prior).copy(txHash = prior.txHash, index = prior.index))
                    } else if (current.status != DaoCellStatus.COMPLETED.name &&
                        current.network == network && current.walletId == walletId) {
                        // Fresh scans may use a different spelling of the same normalized outpoint.
                        val updated = checkedFor(current).copy(txHash = current.txHash, index = current.index)
                        daoCells.upsert(updated.copy(status = if (current.status != prior.status) {
                            current.status
                        } else updated.status))
                    }
                }
            }
            if (checked == fresh) position else {
                val proof = checked.toCachedDeposit(recovery)
                position.copy(status = proof.status, depositBlockNumber = proof.depositBlockNumber,
                    depositBlockHash = proof.depositBlockHash, depositEpoch = proof.depositEpoch,
                    depositTimestamp = proof.depositTimestamp, withdrawBlockHash = proof.withdrawBlockHash,
                    withdrawEpoch = proof.withdrawEpoch, compensation = proof.compensation,
                    unlockEpoch = proof.unlockEpoch,
                    lockRemainingHours = if (proof.unlockEpoch != null) position.lockRemainingHours else null,
                    apc = if (proof.depositEpoch != null) position.apc else 0.0)
            }
        }

        val windowStart = ctx.existingScriptBlock()
        // Normalized, like every other outpoint comparison here: a raw compare
        // let one cell count as live AND absent when the cached row and the
        // scan spelled the index differently, which appended a duplicate card
        // for it further down.
        val liveKeys = live
            .map { normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) }
            .toSet()

        // #434: [consumedByLive] holds the outpoints consumed by a live
        // withdrawing cell's phase-1 tx. A cached deposit whose outpoint is
        // there was spent by a withdraw and MUST be retired, never resurfaced
        // as an outside-window entry. ctx.existingScriptBlock() returns the
        // script's current sync head, not its registration start, so a
        // just-spent recent deposit (block now behind the head) would
        // otherwise fall into the `< windowStart` branch, reappear under "made
        // before this wallet's sync window", and double the DAO total right
        // after a withdraw confirms.

        // #529: the phase-2 counterpart of `consumedByLive`. An unlock's output
        // is a plain CKB cell, never a DAO cell, so NOTHING in the live scan
        // points back at the withdrawing cell it spent: the only record that
        // the spend happened is the marker this wallet wrote when it broadcast
        // the unlock. Without it the withdrawing row's cached deposit block
        // (the ORIGINAL deposit, always far behind the sync head) sent it
        // straight into the outside-window branch, where it kept rendering an
        // "Unlock" button for a cell that no longer exists.
        val unlockStates = pendingUnlocks.associate { it.cellKey to it.state }

        val outsideWindow = mutableListOf<DaoDeposit>()
        val confirming = mutableListOf<DaoDeposit>()
        val awaiting = mutableListOf<DaoDeposit>()
        for (entity in cached) {
            val normKey = normalizedOutPointKey(entity.txHash, entity.index)
            if (normKey in liveKeys) continue
            val historical = historicalHashesByKey[normKey].orEmpty()
            when (
                resolveCachedDaoCell(
                    cachedStatus = entity.status,
                    depositBlockNumber = entity.depositBlockNumber,
                    cellBlockNumber = entity.withdrawBlockNumber ?: entity.depositBlockNumber,
                    windowStart = windowStart,
                    scanComplete = scanComplete,
                    consumedByLiveWithdraw = normKey in consumedByLive,
                    unlockState = unlockStates[normKey],
                )
            ) {
                CachedDaoCellFate.IGNORE -> Unit
                CachedDaoCellFate.RETIRE -> mutations.add {
                    daoCells.updateStatus(entity.txHash, entity.index, DaoCellStatus.COMPLETED.name, clock.nowMs())
                }
                // Still confirming: keep the position on screen so it reads
                // "Confirming…" (the overlay paints it) rather than vanishing
                // or, worse, reappearing as an unlockable outside-window row
                // for the minutes between broadcast and the tx being scored.
                CachedDaoCellFate.UNLOCK_IN_FLIGHT ->
                    confirming += withFreshCompensation(entity, mutations, currentEpoch, historical).toCachedDeposit(recovery)
                CachedDaoCellFate.OUTSIDE_WINDOW ->
                    outsideWindow += withFreshCompensation(entity, mutations, currentEpoch, historical).toOutsideWindowDeposit(recovery)
                // The read cannot see it yet, which proves nothing: keep it
                // listed and read-only until the light client indexes it.
                CachedDaoCellFate.NOT_YET_INDEXED ->
                    awaiting += withFreshCompensation(entity, mutations, currentEpoch, historical).toAwaitingIndexDeposit(recovery)
            }
        }
        if (outsideWindow.isNotEmpty()) {
            logger.i(TAG, "DAO merge: ${outsideWindow.size} cached deposit(s) predate sync window (start=$windowStart)")
        }
        if (awaiting.isNotEmpty()) {
            logger.i(
                TAG,
                "DAO merge: ${awaiting.size} cached deposit(s) not indexed yet " +
                    "(start=$windowStart, complete=$scanComplete)",
            )
        }
        // Every alias above has been validated and staged. Deduplicate only
        // presentation, so aliases cannot double the position's displayed capacity.
        // Unknown evidence wins over an actionable alias; pending markers are
        // applied after this merge and still paint the single position confirming.
        return (checkedLive + confirming + outsideWindow + awaiting)
            .groupBy { normalizedOutPointKey(it.outPoint.txHash, it.outPoint.index) }
            .values.map { aliases ->
                aliases.minWith(compareBy<DaoDeposit> { position ->
                    when {
                        position.withdrawBlockNumber != null &&
                            (position.depositBlockHash.isEmpty() || position.depositEpoch == null ||
                                position.withdrawBlockHash == null || position.withdrawEpoch == null ||
                                position.unlockEpoch == null) -> 0
                        position.status in setOf(DaoCellStatus.DEPOSITING, DaoCellStatus.WITHDRAWING,
                            DaoCellStatus.UNLOCKING) -> 1
                        else -> 2
                    }
                }.thenBy { it.outPoint.index })
            }
    }

    /**
     * Revalidate cached-only withdrawing metadata from phase-one/canonical
     * evidence before refreshing compensation. Missing proof clears unproven
     * deposit claims; deposited rows retain the cache-only compensation path.
     * Native reads finish before mutations run in the revision-bound commit.
     *
     * #550: a cached-only row the scan no longer returns would otherwise keep
     * whatever compensation was stored, including amounts from before the
     * occupied-capacity fix, so it is recomputed from cached headers.
     *
     * Metadata writes copy the current row, preserve concurrent status changes
     * and skip COMPLETED rows. The compensation-only update likewise cannot
     * resurrect a position retired while its evidence was being read.
     */
    private suspend fun withFreshCompensation(
        entity: DaoCellRow,
        mutations: DaoMutations,
        currentEpoch: EpochInfo?,
        historicalHashes: Set<String>,
    ): DaoCellRow {
        val resolved = daoDepositReader.revalidateCachedWithdrawing(entity, currentEpoch, NetworkType.valueOf(entity.network))
        val checked = if (entity.withdrawBlockNumber != null) {
            entity.withWithdrawalEvidence(resolved, historicalHashes)
        } else resolved
        if (checked != entity) {
            mutations.add {
                val current = daoCells.getByOutPoint(entity.txHash, entity.index)
                if (current != null && current.status != DaoCellStatus.COMPLETED.name &&
                    current.network == entity.network && current.walletId == entity.walletId) {
                    // Preserve concurrent retirement/local status transitions;
                    // never replace the entire stale snapshot read above.
                    val metadata = if (current.withdrawBlockNumber != null) {
                        current.withWithdrawalEvidence(checked, historicalHashes)
                    } else current
                    daoCells.upsert(metadata.copy(
                        status = if (current.status == entity.status) metadata.status else current.status))
                }
            }
        }
        val fresh = try {
            daoDepositReader.recomputeCachedCompensation(checked) { hash ->
                daoSyncManager.getCachedHeader(hash)?.dao
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "DAO compensation recompute failed: ${e.message}")
            null
        } ?: return checked
        if (fresh == checked.compensation) return checked
        mutations.add {
            val current = daoCells.getByOutPoint(entity.txHash, entity.index)
            if (current != null && current.depositBlockHash == checked.depositBlockHash &&
                current.withdrawBlockHash == checked.withdrawBlockHash &&
                current.withdrawEpochHex == checked.withdrawEpochHex) {
                daoCells.updateCompensation(entity.txHash, entity.index, entity.network, entity.walletId, fresh)
            }
        }
        return checked.copy(compensation = fresh)
    }

    /**
     * User-confirmed deeper rescan to re-index DAO deposits that predate the
     * current sync window (#332). Rewinds the wallet's lock script to just
     * before the oldest cached out-of-window deposit. Multi-hour cost on
     * mainnet — callers must gate behind an explicit confirmation dialog.
     * Returns the rewind target block.
     */
    suspend fun rescanForOlderDaoDeposits(ctx: DaoContext): Result<Long> = runCatching {
        val info = ctx.walletInfo() ?: throw Exception("No wallet")
        val walletId = ctx.walletId().takeIf { it.isNotEmpty() } ?: throw Exception("No active wallet")
        val windowStart = ctx.existingScriptBlock()
        val oldest = daoSyncManager.getActiveDeposits(ctx.network().name, walletId)
            .filter { it.status != DaoCellStatus.DEPOSITING.name }
            .filter { windowStart > 0 && it.depositBlockNumber in 1 until windowStart }
            .minOfOrNull { it.depositBlockNumber }
            ?: throw Exception("No deposits older than the current sync window")
        val target = (oldest - 100).coerceAtLeast(0L)
        val ok = ctx.setScriptsAndRecord(
            listOf(
                JniScriptStatus(
                    script = info.script,
                    scriptType = "lock",
                    blockNumber = "0x${target.toString(16)}"
                )
            ),
            listOf(walletId),
            SyncCoordinator.CMD_SET_SCRIPTS_PARTIAL,
            true, // allowRewind: explicitly user-initiated rewind
        )
        if (!ok) throw Exception("Light client refused script registration")
        logger.i(TAG, "DAO deep rescan: rewound script to block $target (oldest cached deposit at $oldest)")
        target
    }


    suspend fun depositToDao(ctx: DaoContext, amountShannons: Long): Result<String> =
        ctx.privateKey().let { key ->
            try {
                depositToDao(ctx, amountShannons, privateKey = key)
            } finally {
                key.fill(0) // transient signing key — zero after use (#321)
            }
        }

    /**
     * V2-aware overload: caller supplies the private key already
     * unlocked via BiometricPrompt CryptoObject. Used by [DaoViewModel]
     * when the active wallet is on `kdfVersion=2` and requires explicit
     * user authentication per signing operation (#213 sub-PR 5).
     */
    suspend fun depositToDao(
        ctx: DaoContext,
        amountShannons: Long,
        privateKey: ByteArray,
    ): Result<String> = runCatching {
        val info = ctx.walletInfo() ?: throw Exception("No wallet")
        val address = ctx.currentAddress() ?: throw Exception("No address")

        require(amountShannons >= DaoConstants.MIN_DEPOSIT_SHANNONS) {
            "Minimum deposit is ${DaoConstants.MIN_DEPOSIT_SHANNONS / 100_000_000} CKB"
        }

        // Route through the shared mutex + reservation filter (#320) so a deposit
        // can't select inputs already reserved by an in-flight transfer.
        val txHash = sendPipeline.buildReserveAndSend(
            ctx = ctx.sendContext(),
            fromAddress = address,
            // #433: pending deposit reads "Dao Deposit <amount> CKB" (matching the
            // confirmed row) rather than a generic "Sent" carrying amount + fee.
            pendingDirection = "dao_deposit",
            pendingAmountShannons = amountShannons,
            // The builder prices the deposit from the tx it actually builds, so
            // the pending row quotes the same estimator for the common
            // one-input shape instead of the DEFAULT_FEE reservation, which
            // over-reported the fee 100x until the confirmed row replaced it
            // (#490). Corrected by the confirmed record either way.
            pendingFeeShannons = transactionBuilder.estimateTransferFee(
                inputCount = 1,
                outputCount = 2,
            ),
        ) { availableCells, net ->
            transactionBuilder.buildDaoDeposit(
                amountShannons = amountShannons,
                availableCells = availableCells,
                senderScript = info.script,
                privateKey = privateKey,
                network = net
            )
        }
        logger.d(TAG, "DAO deposit sent: $txHash")

        // Track pending deposit in Room so UI shows it before JNI confirms
        daoSyncManager.insertPendingDeposit(txHash, amountShannons, ctx.network().name, walletId = ctx.walletId())

        txHash
    }

    suspend fun withdrawFromDao(ctx: DaoContext, depositOutPoint: OutPoint): Result<String> =
        ctx.privateKey().let { key ->
            try {
                withdrawFromDao(ctx, depositOutPoint, privateKey = key)
            } finally {
                key.fill(0) // transient signing key — zero after use (#321)
            }
        }

    /** V2-aware overload — see [depositToDao]. */
    suspend fun withdrawFromDao(
        ctx: DaoContext,
        depositOutPoint: OutPoint,
        privateKey: ByteArray,
    ): Result<String> = runCatching {
        val info = ctx.walletInfo() ?: throw Exception("No wallet")
        val address = ctx.currentAddress() ?: throw Exception("No address")

        // Find the deposit cell
        val deposits = getDaoDeposits(ctx).getOrThrow()
        val deposit = deposits.find { it.outPoint == depositOutPoint }
            ?: throw Exception("Deposit not found")

        // A row the pending-withdraw marker paints WITHDRAWING still has its
        // deposit cell on chain until the first withdraw commits, so without
        // this a second tap would build a second withdraw of the same cell.
        if (deposit.status == DaoCellStatus.WITHDRAWING) throw Exception(ALREADY_WITHDRAWING_MESSAGE)
        if (deposit.awaitingIndex) throw Exception(AWAITING_INDEX_MESSAGE)
        require(deposit.status == DaoCellStatus.DEPOSITED) {
            "Deposit is not withdrawable (status: ${deposit.status})"
        }

        require(deposit.depositBlockHash.isNotBlank()) {
            "Deposit block hash unavailable. Please retry after sync."
        }

        // Build a Cell from the deposit for the transaction builder. The
        // deposit cell itself is a DAO (typed) cell and is NOT in getCells'
        // output, so it isn't subject to the regular-cell reservation filter.
        val depositCell = Cell(
            outPoint = deposit.outPoint,
            capacity = "0x${deposit.capacity.toString(16)}",
            blockNumber = "0x${deposit.depositBlockNumber.toString(16)}",
            lock = info.script,
            type = DaoConstants.DAO_TYPE_SCRIPT,
            data = "0x" + DaoConstants.DAO_DEPOSIT_DATA.toHexStringNoPrefix()
        )

        // Route through the shared mutex + reservation filter (#320). DAO Phase 1
        // preserves the deposit capacity exactly, so a regular fee input cell is
        // mandatory (#119) — `availableCells` is the reservation-filtered regular
        // CKB set, ensuring the fee cell isn't one an in-flight transfer reserved.
        val txHash = sendPipeline.buildReserveAndSend(
            ctx = ctx.sendContext(),
            fromAddress = address,
            // #433: show the pending withdraw as "Dao Withdraw <deposit> CKB"
            // with the fee on its own line, not as a "-0.001 Sent". Phase-1
            // preserves the deposit capacity exactly, so the fee is whatever
            // the fee cell pays: the same dynamic estimate the builder uses,
            // for the common deposit-plus-one-fee-cell shape (#490).
            pendingDirection = "dao_withdraw",
            pendingAmountShannons = deposit.capacity,
            pendingFeeShannons = transactionBuilder.estimateTransferFee(
                inputCount = 2,
                outputCount = 2,
            ),
        ) { availableCells, net ->
            transactionBuilder.buildDaoWithdraw(
                depositCell = depositCell,
                depositBlockNumber = deposit.depositBlockNumber,
                depositBlockHash = deposit.depositBlockHash,
                senderScript = info.script,
                privateKey = privateKey,
                network = net,
                availableCells = availableCells
            )
        }
        logger.d(TAG, "DAO withdraw (phase 1) sent: $txHash")

        // #347: persist the in-flight withdraw so the deposit renders as
        // WITHDRAWING ("Confirming…") across restart and can't be withdrawn
        // twice. Cleared by applyPendingWithdrawOverlay on commit/failure.
        runCatching {
            pendingDaoWithdraws.upsert(
                PendingDaoWithdrawRow(
                    depositTxHash = depositOutPoint.txHash,
                    depositIndex = depositOutPoint.index,
                    withdrawTxHash = txHash,
                    walletId = ctx.walletId(),
                    network = ctx.network().name,
                    createdAt = clock.nowMs(),
                )
            )
        }.onFailure { logger.w(TAG, "Failed to persist pending withdraw marker: ${it.message}") }
        clearHandedBack(
            handedBackKey(
                ctx.network().name, ctx.walletId(),
                normalizedOutPointKey(depositOutPoint.txHash, depositOutPoint.index),
            ),
        )

        txHash
    }

    suspend fun unlockDao(ctx: DaoContext, withdrawingOutPoint: OutPoint, selected: DaoDeposit? = null): Result<String> =
        ctx.privateKey().let { key ->
            try {
                unlockDao(ctx, withdrawingOutPoint, privateKey = key, selected = selected)
            } finally {
                key.fill(0) // transient signing key — zero after use (#321)
            }
        }

    /**
     * V2-aware overload — see [depositToDao]. [selected] is the position the
     * user reviewed, when the caller has one: its withdrawal association must
     * still match the live one right up to the broadcast.
     */
    suspend fun unlockDao(
        ctx: DaoContext,
        withdrawingOutPoint: OutPoint,
        privateKey: ByteArray,
        selected: DaoDeposit? = null,
    ): Result<String> = runCatching {
        val info = ctx.walletInfo() ?: throw Exception("No wallet")
        val net = ctx.network()
        // The wallet this unlock is signed for, read before the broadcast: a
        // wallet switch while it is in flight must not file the marker under
        // the wallet the user switched to (#529).
        val walletId = ctx.walletId()

        val deposits = getDaoDeposits(ctx).getOrThrow()
        // #529: a cell the unlock already spent is gone from the list. Fail
        // here with a terminal, readable message instead of building a
        // transaction against an outpoint that cannot be spent twice. The
        // caller clears its spinner on failure, so "not found" must never be
        // reachable for a position the user has in fact already claimed.
        val deposit = deposits.find { it.outPoint == withdrawingOutPoint }
            ?: throw Exception(missingWithdrawingCellMessage(ctx, withdrawingOutPoint))

        // Cached only, not yet re-read from the chain: its state may be stale.
        if (deposit.awaitingIndex) throw Exception(AWAITING_INDEX_MESSAGE)

        if (deposit.status == DaoCellStatus.UNLOCKING) {
            throw Exception(
                alreadyUnlockingMessage(unlockClaimState(ctx, withdrawingOutPoint).unlockTxHash)
            )
        }
        require(deposit.status == DaoCellStatus.UNLOCKABLE) {
            "Cell is not unlockable yet (status: ${deposit.status})"
        }

        val lifecycle = verificationCacheGate.lifecycleRevision()
        val originalGuards = recovery.guards(net, withdrawingOutPoint)
        val originalProof = if (originalGuards.isEmpty()) null else
            requireNotNull(recovery.validateGuard(net, withdrawingOutPoint, walletId)) { "Withdrawal details need fresh verification" }
        suspend fun requireSelectionCurrent() {
            check(ctx.walletId() == walletId && ctx.network() == net && ctx.walletInfo()?.script == info.script &&
                verificationCacheGate.lifecycleRevision() == lifecycle && verificationCacheGate.isReady(net.name)) {
                "Wallet or network changed before broadcast"
            }
            check(recovery.guards(net, withdrawingOutPoint) == originalGuards) { "Withdrawal details changed; review this position again" }
            if (originalProof != null) {
                check(selected != null && !selected.outsideSyncWindow && !deposit.outsideSyncWindow &&
                    selected.recoveryReceiptId == originalProof.receipt.receiptId &&
                    recovery.validateGuard(net, withdrawingOutPoint, walletId) == originalProof) {
                    "Withdrawal details changed; review this position again"
                }
            }
            if (selected != null) check(selected.sameWithdrawalAssociation(deposit)) {
                "Withdrawal details changed; review this position again"
            }
            unlockPreflight(ctx, withdrawingOutPoint).getOrThrow()
        }
        requireSelectionCurrent()

        // Use the deposit object's hashes — it is the single source of truth
        val depositBlockHash = deposit.depositBlockHash
        require(depositBlockHash.isNotBlank()) {
            "Deposit block hash unavailable. Please retry after sync."
        }
        val withdrawBlockHash = deposit.withdrawBlockHash
            ?: throw Exception("Withdraw block hash unavailable. Please retry after sync.")

        // Get headers for max withdraw calculation (cache-first)
        val depositHeader = getOrFetchHeader(ctx, depositBlockHash)
            ?: throw Exception("Failed to get deposit header")

        val withdrawHeader = getOrFetchHeader(ctx, withdrawBlockHash)
            ?: throw Exception("Failed to get withdraw header")

        val maxWithdraw = lightClientApi.calculateMaxWithdraw(
            depositHeader.dao,
            withdrawHeader.dao,
            deposit.capacity,
            DaoConstants.DEPOSIT_OCCUPIED_SHANNONS
        )
        if (maxWithdraw < 0) throw Exception("Failed to calculate max withdraw capacity")

        val sinceValue = lightClientApi.calculateUnlockEpoch(
            depositHeader.epoch,
            withdrawHeader.epoch
        ) ?: throw Exception("Failed to calculate unlock epoch")

        val withdrawingCell = Cell(
            outPoint = deposit.outPoint,
            capacity = "0x${deposit.capacity.toString(16)}",
            blockNumber = "0x${(deposit.withdrawBlockNumber ?: throw Exception("No withdraw block")).toString(16)}",
            lock = info.script,
            type = DaoConstants.DAO_TYPE_SCRIPT
        )

        requireSelectionCurrent()
        val tx = transactionBuilder.buildDaoUnlock(
            withdrawingCell = withdrawingCell,
            maxWithdraw = maxWithdraw,
            sinceValue = sinceValue,
            depositBlockHash = depositBlockHash,
            withdrawBlockHash = withdrawBlockHash,
            senderScript = info.script,
            privateKey = privateKey,
            network = net
        )

        // The unlock's fee is knowable exactly here and NOWHERE ELSE (#497).
        // On-chain the tx reads: one input whose declared capacity is the
        // original deposit, one output worth maxWithdraw − fee. Since
        // maxWithdraw = deposit + compensation, inputs − outputs comes out as
        // fee − compensation, i.e. negative, and the confirmed-path formula
        // can never score it. Recovering the compensation from the confirmed
        // transaction would take two header fetches plus a JNI
        // calculateMaxWithdraw per row, and would first have to decode the
        // witness input_type to learn WHICH header dep is the deposit (the
        // order is not load-bearing — see TransactionBuilder.buildDaoUnlock),
        // which we cannot rely on for a tx we did not build. So the planned
        // fee is persisted on the pending row and carried forward by
        // CacheManager; an unlock with no recorded fee hides the row rather
        // than promising a "Pending" that would never resolve.
        val plannedFeeShannons = daoUnlockFeeShannons(
            maxWithdraw = maxWithdraw,
            outputCapacities = tx.cellOutputs.map {
                it.capacity.removePrefix("0x").toLongOrNull(16)
            },
        )

        // Unlock consumes only the withdrawing DAO cell (typed; never returned by
        // getCells, so no transfer can select it) and pays the fee from that
        // cell's own capacity — it selects no regular cells, so the
        // reservation filter doesn't apply. sendTransaction still reserves this
        // input and serializes the pre-broadcast insert under sendMutex (#320).
        val txHash = sendPipeline.sendTransaction(
            ctx = ctx.sendContext(),
            transaction = tx,
            pendingFeeShannons = plannedFeeShannons,
            expectedWalletId = walletId,
            requireCurrentSelection = ::requireSelectionCurrent,
        ).getOrThrow()
        logger.d(TAG, "DAO unlock (phase 2) sent: $txHash")

        // #529: persist the in-flight unlock, the phase-2 twin of the #347
        // withdraw marker. Until the spend is indexed the withdrawing cell
        // still scans UNLOCKABLE, so without this row the card re-offers
        // "Unlock" (and accepts the tap) while this transaction is in flight,
        // and the cached dao_cells row is never retired once it commits.
        runCatching {
            pendingDaoUnlocks.upsert(
                PendingDaoUnlockRow(
                    withdrawingTxHash = withdrawingOutPoint.txHash,
                    withdrawingIndex = withdrawingOutPoint.index,
                    unlockTxHash = txHash,
                    walletId = walletId,
                    network = net.name,
                    createdAt = clock.nowMs(),
                )
            )
        }.onFailure { logger.w(TAG, "Failed to persist pending unlock marker: ${it.message}") }
        clearHandedBack(
            handedBackKey(
                net.name, walletId,
                normalizedOutPointKey(withdrawingOutPoint.txHash, withdrawingOutPoint.index),
            ),
        )

        txHash
    }

    /** What this device's own records say about a withdrawing cell (#529). */
    private enum class UnlockClaim { NONE, IN_FLIGHT, RETIRED }

    /** [UnlockClaim] plus the unlock transaction behind it, when there is one. */
    private class UnlockClaimResult(val claim: UnlockClaim, val unlockTxHash: String? = null)

    /**
     * Whether this position is already claimed or mid-claim, from the two
     * Room reads alone. No chain access, so it is cheap enough to run before
     * asking the user to authenticate.
     *
     * Both lookups normalize the outpoint index, because the spelling the UI
     * hands back (hex vs decimal) need not match the spelling the row was
     * written with, and a mismatch would silently answer "not claimed".
     */
    private suspend fun unlockClaimState(ctx: DaoContext, outPoint: OutPoint): UnlockClaimResult {
        val walletId = ctx.walletId()
        if (walletId.isEmpty()) return UnlockClaimResult(UnlockClaim.NONE)
        val network = ctx.network().name
        val key = normalizedOutPointKey(outPoint.txHash, outPoint.index)
        val marker = runCatching {
            pendingDaoUnlocks.getByWalletAndNetwork(walletId, network)
                .firstOrNull { normalizedOutPointKey(it.withdrawingTxHash, it.withdrawingIndex) == key }
        }.getOrNull()
        if (marker != null) return UnlockClaimResult(UnlockClaim.IN_FLIGHT, marker.unlockTxHash)
        val retired = runCatching {
            daoSyncManager.getCompletedDeposits(network, walletId)
                .any { normalizedOutPointKey(it.txHash, it.index) == key }
        }.getOrDefault(false)
        return UnlockClaimResult(if (retired) UnlockClaim.RETIRED else UnlockClaim.NONE)
    }

    /**
     * Fail an unlock the wallet already knows is pointless BEFORE the caller
     * spends a biometric or PIN prompt on it (#529). Success means only "no
     * local record says this is already claimed": [unlockDao] still does the
     * full check against the live list.
     */
    suspend fun unlockPreflight(ctx: DaoContext, withdrawingOutPoint: OutPoint): Result<Unit> = runCatching {
        val claim = unlockClaimState(ctx, withdrawingOutPoint)
        when (claim.claim) {
            UnlockClaim.RETIRED -> throw Exception(ALREADY_UNLOCKED_MESSAGE)
            UnlockClaim.IN_FLIGHT -> throw Exception(alreadyUnlockingMessage(claim.unlockTxHash))
            UnlockClaim.NONE -> Unit
        }
    }

    /**
     * Fail a deposit the builder would refuse (not enough balance, or change
     * below one whole cell) BEFORE the caller spends a prompt on it. Plans
     * over the same spendable cells [depositToDao] selects from; the build
     * still runs every check again. Returns the planned fee in shannons.
     */
    suspend fun depositPreflight(ctx: DaoContext, amountShannons: Long): Result<Long> = runCatching {
        ctx.walletInfo() ?: throw Exception("No wallet")
        val address = ctx.currentAddress() ?: throw Exception("No address")
        require(amountShannons >= DaoConstants.MIN_DEPOSIT_SHANNONS) {
            "Minimum deposit is ${DaoConstants.MIN_DEPOSIT_SHANNONS / 100_000_000} CKB"
        }
        sendPipeline.previewDaoDeposit(ctx.sendContext(), address, amountShannons).feeShannons
    }

    /**
     * Why the withdrawing cell the user tapped is not in the list: already
     * claimed (its row is retired, or an unlock for it is on record), or
     * genuinely not visible yet.
     */
    private suspend fun missingWithdrawingCellMessage(
        ctx: DaoContext,
        outPoint: OutPoint,
    ): String {
        val claim = unlockClaimState(ctx, outPoint)
        return when (claim.claim) {
            UnlockClaim.RETIRED -> ALREADY_UNLOCKED_MESSAGE
            UnlockClaim.IN_FLIGHT -> alreadyUnlockingMessage(claim.unlockTxHash)
            UnlockClaim.NONE -> "Withdrawing cell not found"
        }
    }


    companion object {
        private const val TAG = "DaoGateway"

        /** Terminal failure for a position whose unlock already went through (#529). */
        const val ALREADY_UNLOCKED_MESSAGE = "This deposit was already unlocked"

        /** Terminal failure for a second tap while the first unlock is in flight (#529). */
        const val ALREADY_UNLOCKING_MESSAGE = "This deposit is already being unlocked"

        /** Refusal of a withdraw while a phase-1 withdraw of the same deposit is in flight. */
        const val ALREADY_WITHDRAWING_MESSAGE = "This deposit is already being withdrawn"

        /** Refusal of an action on a deposit the light client has not re-indexed yet. */
        const val AWAITING_INDEX_MESSAGE =
            "This deposit is still being re-read from the chain. Try again once sync catches up."

        /**
         * The same refusal, naming the transaction the user is waiting on so
         * they can look it up in an explorer rather than only being told to
         * wait. A marker that never resolves blocks the position until the
         * chain settles it, so the hash is the one thing that lets the user
         * find out why.
         */
        fun alreadyUnlockingMessage(unlockTxHash: String?): String =
            if (unlockTxHash.isNullOrBlank()) ALREADY_UNLOCKING_MESSAGE
            else "$ALREADY_UNLOCKING_MESSAGE (tx ${shortenTxHash(unlockTxHash)})"

        /** "0x1234abcd...5678ef90", enough to recognise without filling a snackbar. */
        private fun shortenTxHash(txHash: String): String =
            if (txHash.length <= 22) txHash else "${txHash.take(10)}...${txHash.takeLast(8)}"
    }
}

/** Only immutable reviewed association fields participate; changing proof is a new review. */
private fun DaoDeposit.sameWithdrawalAssociation(other: DaoDeposit): Boolean =
    outPoint == other.outPoint && capacity == other.capacity &&
        depositBlockNumber == other.depositBlockNumber && depositBlockHash == other.depositBlockHash &&
        depositEpoch == other.depositEpoch && withdrawBlockNumber == other.withdrawBlockNumber &&
        withdrawBlockHash == other.withdrawBlockHash && withdrawEpoch == other.withdrawEpoch &&
        unlockEpoch == other.unlockEpoch && recoveryReceiptId == other.recoveryReceiptId

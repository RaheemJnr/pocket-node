package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.events.ChainEventStore
import com.rjnr.pocketnode.data.events.WatchedWallet
import com.rjnr.pocketnode.data.events.normalizeLockArgs

/**
 * [ChainEventStore] over the shared-core Room database. A passthrough to [ChainEventRoomDao],
 * whose two transactional methods hold the store's invariants; failures propagate.
 */
class RoomKmpChainEventStore(
    private val dao: ChainEventRoomDao,
) : ChainEventStore {

    override suspend fun upsertWatch(wallets: List<WatchedWallet>, network: String, nowMs: Long) {
        for (wallet in wallets) dao.upsertWatch(wallet.walletId, network, normalizeLockArgs(wallet.lockArgs), nowMs)
    }

    override suspend fun retire(walletId: String, nowMs: Long) {
        dao.retire(walletId, nowMs)
    }

    override suspend fun unretire(walletId: String, nowMs: Long) {
        dao.unretire(walletId, nowMs)
    }

    override suspend fun activeWatches(network: String): List<EventWatchRow> = dao.getActiveWatches(network)

    override suspend fun setBaselineIfUnset(
        walletId: String,
        network: String,
        block: Long,
        claims: List<EventClaimRow>,
        nowMs: Long,
    ): Boolean = dao.baseline(walletId, network, block, claims, nowMs)

    override suspend fun commitScan(
        walletId: String,
        network: String,
        claims: List<EventClaimRow>,
        scannedBlock: Long?,
        nowMs: Long,
    ): List<EventClaimRow> = dao.commitScan(walletId, network, claims, scannedBlock, nowMs)

    override suspend fun pruneReceiptClaims(cutoffMs: Long): Int = dao.pruneReceiptClaims(cutoffMs)

    override suspend fun claims(walletId: String, network: String): List<EventClaimRow> =
        dao.getClaims(walletId, network)
}

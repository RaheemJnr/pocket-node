package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.database.dao.EventDao
import com.rjnr.pocketnode.data.database.entity.EventClaimEntity
import com.rjnr.pocketnode.data.database.entity.EventWatchEntity
import com.rjnr.pocketnode.data.events.ChainEventStore
import com.rjnr.pocketnode.data.events.WatchedWallet
import com.rjnr.pocketnode.data.events.normalizeLockArgs
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room binding for the shared [ChainEventStore] seam. A field-for-field mapping over [EventDao],
 * whose two transactional methods hold the store's invariants; failures propagate.
 */
@Singleton
class RoomChainEventStore @Inject constructor(
    private val dao: EventDao,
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

    override suspend fun activeWatches(network: String): List<EventWatchRow> =
        dao.getActiveWatches(network).map { it.toRow() }

    override suspend fun setBaselineIfUnset(
        walletId: String,
        network: String,
        block: Long,
        claims: List<EventClaimRow>,
        nowMs: Long,
    ): Boolean = dao.baseline(walletId, network, block, claims.map { it.toEntity() }, nowMs)

    override suspend fun commitScan(
        walletId: String,
        network: String,
        claims: List<EventClaimRow>,
        scannedBlock: Long?,
        nowMs: Long,
    ): List<EventClaimRow> =
        dao.commitScan(walletId, network, claims.map { it.toEntity() }, scannedBlock, nowMs).map { it.toRow() }

    override suspend fun pruneReceiptClaims(cutoffMs: Long): Int = dao.pruneReceiptClaims(cutoffMs)

    override suspend fun claims(walletId: String, network: String): List<EventClaimRow> =
        dao.getClaims(walletId, network).map { it.toRow() }
}

internal fun EventWatchEntity.toRow(): EventWatchRow = EventWatchRow(
    walletId = walletId,
    network = network,
    lockArgs = lockArgs,
    baselineBlock = baselineBlock,
    scannedBlock = scannedBlock,
    retired = retired,
    updatedAt = updatedAt,
)

internal fun EventClaimEntity.toRow(): EventClaimRow = EventClaimRow(
    claimKey = claimKey,
    walletId = walletId,
    network = network,
    kind = kind,
    blockNumber = blockNumber,
    claimedAt = claimedAt,
)

internal fun EventClaimRow.toEntity(): EventClaimEntity = EventClaimEntity(
    claimKey = claimKey,
    walletId = walletId,
    network = network,
    kind = kind,
    blockNumber = blockNumber,
    claimedAt = claimedAt,
)

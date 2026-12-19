package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.database.dao.PendingDaoUnlockDao
import com.rjnr.pocketnode.data.database.entity.PendingDaoUnlockEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room binding for the shared [PendingDaoUnlockStore] seam. A pure field-for-field
 * mapping over [PendingDaoUnlockDao]; failures propagate.
 */
@Singleton
class RoomPendingDaoUnlockStore @Inject constructor(
    private val dao: PendingDaoUnlockDao,
) : PendingDaoUnlockStore {

    override suspend fun upsert(row: PendingDaoUnlockRow) = dao.upsert(row.toEntity())

    override suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoUnlockRow> =
        dao.getByWalletAndNetwork(walletId, network).map { it.toRow() }

    override suspend fun deleteByWithdrawingCell(withdrawingTxHash: String, withdrawingIndex: String) =
        dao.deleteByWithdrawingCell(withdrawingTxHash, withdrawingIndex)

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()
}

internal fun PendingDaoUnlockEntity.toRow(): PendingDaoUnlockRow = PendingDaoUnlockRow(
    withdrawingTxHash = withdrawingTxHash,
    withdrawingIndex = withdrawingIndex,
    unlockTxHash = unlockTxHash,
    walletId = walletId,
    network = network,
    createdAt = createdAt,
)

internal fun PendingDaoUnlockRow.toEntity(): PendingDaoUnlockEntity = PendingDaoUnlockEntity(
    withdrawingTxHash = withdrawingTxHash,
    withdrawingIndex = withdrawingIndex,
    unlockTxHash = unlockTxHash,
    walletId = walletId,
    network = network,
    createdAt = createdAt,
)

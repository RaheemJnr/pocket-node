package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.database.dao.PendingDaoWithdrawDao
import com.rjnr.pocketnode.data.database.entity.PendingDaoWithdrawEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room binding for the shared [PendingDaoWithdrawStore] seam. A pure field-for-field
 * mapping over [PendingDaoWithdrawDao]; failures propagate.
 */
@Singleton
class RoomPendingDaoWithdrawStore @Inject constructor(
    private val dao: PendingDaoWithdrawDao,
) : PendingDaoWithdrawStore {

    override suspend fun upsert(row: PendingDaoWithdrawRow) = dao.upsert(row.toEntity())

    override suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoWithdrawRow> =
        dao.getByWalletAndNetwork(walletId, network).map { it.toRow() }

    override suspend fun deleteByDeposit(depositTxHash: String, depositIndex: String) =
        dao.deleteByDeposit(depositTxHash, depositIndex)

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()
}

internal fun PendingDaoWithdrawEntity.toRow(): PendingDaoWithdrawRow = PendingDaoWithdrawRow(
    depositTxHash = depositTxHash,
    depositIndex = depositIndex,
    withdrawTxHash = withdrawTxHash,
    walletId = walletId,
    network = network,
    createdAt = createdAt,
)

internal fun PendingDaoWithdrawRow.toEntity(): PendingDaoWithdrawEntity = PendingDaoWithdrawEntity(
    depositTxHash = depositTxHash,
    depositIndex = depositIndex,
    withdrawTxHash = withdrawTxHash,
    walletId = walletId,
    network = network,
    createdAt = createdAt,
)

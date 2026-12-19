package com.rjnr.pocketnode.data.storage

/**
 * [DaoCellStore] over the shared-core Room database.
 *
 * A pure passthrough to [DaoCellRoomDao], whose statements are the Android
 * `DaoCellDao`'s, so the iOS table answers every query the way the Android one does.
 * Failures propagate, as the seam documents.
 */
class RoomKmpDaoCellStore(
    private val dao: DaoCellRoomDao,
) : DaoCellStore {

    override suspend fun getActiveByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> =
        dao.getActiveByWalletAndNetwork(walletId, network)

    override suspend fun getCompletedByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> =
        dao.getCompletedByWalletAndNetwork(walletId, network)

    override suspend fun getByOutPoint(txHash: String, index: String): DaoCellRow? =
        dao.getByOutPoint(txHash, index)

    override suspend fun upsert(row: DaoCellRow) = dao.upsert(row)

    override suspend fun upsertAll(rows: List<DaoCellRow>) = dao.upsertAll(rows)

    override suspend fun updateStatus(txHash: String, index: String, status: String, updatedAt: Long) =
        dao.updateStatus(txHash, index, status, updatedAt)

    override suspend fun updateCompensation(
        txHash: String,
        index: String,
        network: String,
        walletId: String,
        compensation: Long,
    ): Int = dao.updateCompensation(txHash, index, network, walletId, compensation)

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()
}

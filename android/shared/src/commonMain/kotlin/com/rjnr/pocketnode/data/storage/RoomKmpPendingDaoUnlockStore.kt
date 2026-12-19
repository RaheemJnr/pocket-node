package com.rjnr.pocketnode.data.storage

/**
 * [PendingDaoUnlockStore] over the shared-core Room database. A pure passthrough to
 * [PendingDaoUnlockRoomDao]; failures propagate.
 */
class RoomKmpPendingDaoUnlockStore(
    private val dao: PendingDaoUnlockRoomDao,
) : PendingDaoUnlockStore {

    override suspend fun upsert(row: PendingDaoUnlockRow) = dao.upsert(row)

    override suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoUnlockRow> =
        dao.getByWalletAndNetwork(walletId, network)

    override suspend fun deleteByWithdrawingCell(withdrawingTxHash: String, withdrawingIndex: String) =
        dao.deleteByWithdrawingCell(withdrawingTxHash, withdrawingIndex)

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()
}

package com.rjnr.pocketnode.data.storage

/**
 * [PendingDaoWithdrawStore] over the shared-core Room database. A pure passthrough to
 * [PendingDaoWithdrawRoomDao]; failures propagate.
 */
class RoomKmpPendingDaoWithdrawStore(
    private val dao: PendingDaoWithdrawRoomDao,
) : PendingDaoWithdrawStore {

    override suspend fun upsert(row: PendingDaoWithdrawRow) = dao.upsert(row)

    override suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoWithdrawRow> =
        dao.getByWalletAndNetwork(walletId, network)

    override suspend fun deleteByDeposit(depositTxHash: String, depositIndex: String) =
        dao.deleteByDeposit(depositTxHash, depositIndex)

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()
}

package com.rjnr.pocketnode.data.storage

/**
 * The `pending_dao_withdraws` markers: one row per phase-1 withdraw this wallet
 * broadcast and has not yet seen resolved, keyed by the deposit cell's outpoint.
 *
 * The statements `DaoSyncManager` and `DaoGateway` run on the table, with the Android
 * `PendingDaoWithdrawDao`'s semantics ([upsert] REPLACEs on the key). Implementations
 * propagate failures; callers catch.
 */
interface PendingDaoWithdrawStore {

    /** Insert or replace one marker. */
    suspend fun upsert(row: PendingDaoWithdrawRow)

    /** Every marker for [walletId] on [network]. */
    suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoWithdrawRow>

    /** Drop the marker for one deposit cell. */
    suspend fun deleteByDeposit(depositTxHash: String, depositIndex: String)

    /** Drop every marker on [network]. */
    suspend fun deleteByNetwork(network: String)

    /** Drop every marker. */
    suspend fun deleteAll()
}

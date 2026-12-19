package com.rjnr.pocketnode.data.storage

/**
 * The `pending_dao_unlocks` markers: one row per phase-2 unlock this wallet broadcast
 * and has not yet seen resolved, keyed by the withdrawing cell's outpoint.
 *
 * The statements `DaoSyncManager` and `DaoGateway` run on the table, with the Android
 * `PendingDaoUnlockDao`'s semantics ([upsert] REPLACEs on the key). Implementations
 * propagate failures; callers catch.
 */
interface PendingDaoUnlockStore {

    /** Insert or replace one marker. */
    suspend fun upsert(row: PendingDaoUnlockRow)

    /** Every marker for [walletId] on [network]. */
    suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoUnlockRow>

    /** Drop the marker for one withdrawing cell. */
    suspend fun deleteByWithdrawingCell(withdrawingTxHash: String, withdrawingIndex: String)

    /** Drop every marker on [network]. */
    suspend fun deleteByNetwork(network: String)

    /** Drop every marker. */
    suspend fun deleteAll()
}

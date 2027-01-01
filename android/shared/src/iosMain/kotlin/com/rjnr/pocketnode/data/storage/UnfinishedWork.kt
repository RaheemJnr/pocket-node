package com.rjnr.pocketnode.data.storage

/** Whether a broadcast or a Nervos DAO step is still waiting, as one network's database records it. */
data class UnfinishedWork(val isWaiting: Boolean)

/**
 * Reads [walletId]'s unfinished work from an open database.
 *
 * Declared as throwing so that a database that cannot be read reaches Swift as an error.
 * The store methods are not, and from Swift such a failure would end the process.
 */
@Throws(Exception::class)
suspend fun readUnfinishedWork(
    database: PocketNodeCoreDatabase,
    walletId: String,
    network: String,
): UnfinishedWork = UnfinishedWork(
    isWaiting = RoomKmpPendingBroadcastStore(database.pendingBroadcasts()).getActive(walletId, network).isNotEmpty() ||
        RoomKmpPendingDaoWithdrawStore(database.pendingDaoWithdraws())
            .getByWalletAndNetwork(walletId, network).isNotEmpty() ||
        RoomKmpPendingDaoUnlockStore(database.pendingDaoUnlocks())
            .getByWalletAndNetwork(walletId, network).isNotEmpty(),
)

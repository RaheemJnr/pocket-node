package com.rjnr.pocketnode.data.storage

import kotlin.coroutines.CoroutineContext

/** What a removal warns about, as one network's database records it. */
data class RemovalHoldings(val daoShannons: Long, val confirmingCount: Int)

/**
 * Reads [walletId]'s holdings from the database at [path], opening and closing it, for the network
 * the app is not running.
 *
 * Declared as throwing so that a database that cannot be opened or read reaches Swift as an error.
 * The store methods are not, and from Swift such a failure would end the process.
 */
@Throws(Exception::class)
suspend fun readRemovalHoldings(
    path: String,
    walletId: String,
    network: String,
    queryContext: CoroutineContext,
): RemovalHoldings {
    val database = createIosPocketNodeCoreDatabase(path, queryContext)
    try {
        return RemovalHoldings(
            daoShannons = RoomKmpDaoCellStore(database.daoCells())
                .getActiveByWalletAndNetwork(walletId, network).sumOf { it.capacity },
            confirmingCount = RoomKmpPendingBroadcastStore(database.pendingBroadcasts())
                .getActive(walletId, network).size,
        )
    } finally {
        database.close()
    }
}

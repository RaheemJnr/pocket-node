package com.rjnr.pocketnode.data.storage

/**
 * Each wallet's start choice: the block its history begins at, kept per
 * (wallet, network). It is the wallet's intent, not where sync got to, and it
 * is the only copy of the start that survives the light client's store being
 * set aside ("New wallet" and "Recent" are tip-relative, so the number cannot
 * be recomputed).
 *
 * It is "the lowest block this wallet's history must cover", not the user's
 * latest pick: a later start the user chooses is lowered back to the proven
 * sync record's floor ([lower]), which only costs extra scanning after the
 * light client's store is set aside.
 *
 * Reads can throw (Room); [Throws] lets Swift catch that instead of ending the
 * process.
 *
 * There is deliberately no delete: removing a wallet's whole row needs a
 * second, independent signal and stays with the erasers.
 *
 * Everything that reads or writes the start as a start goes through this
 * interface and nothing else. Backed by the `sync_start` table in both
 * databases ([RoomKmpSyncStartStore]).
 */
interface SyncStartStore {

    /** The start of [walletId] on [network], or null when it has none recorded. */
    @Throws(Throwable::class)
    suspend fun get(walletId: String, network: String): Long?

    /** Every recorded start on [network], walletId to block. */
    @Throws(Throwable::class)
    suspend fun getAll(network: String): Map<String, Long>

    /**
     * Records [block] as the start when the wallet has none on [network]; an
     * existing start is never overwritten (pair it with [lower] to keep the
     * lower of the two).
     */
    @Throws(Throwable::class)
    suspend fun seed(walletId: String, network: String, block: Long, ts: Long)

    /**
     * Lowers the start to [block] when [block] is lower; never raises it.
     * Returns rows matched: 0 means the wallet has no row.
     */
    @Throws(Throwable::class)
    suspend fun lower(walletId: String, network: String, block: Long, ts: Long): Int

    /** Sets the start to exactly [block] (the user changed it). Returns rows matched: 0 means no row. */
    @Throws(Throwable::class)
    suspend fun setExact(walletId: String, network: String, block: Long, ts: Long): Int
}

/**
 * [SyncStartStore] over `sync_start`, through [SyncStartRoomDao]: the shared
 * database's DAO on iOS, the app's `SyncStartDao` (which extends it) on
 * Android. Each call is one statement, so no read-modify-write race opens
 * between two registrations.
 */
class RoomKmpSyncStartStore(
    private val dao: SyncStartRoomDao,
) : SyncStartStore {

    @Throws(Throwable::class)
    override suspend fun get(walletId: String, network: String): Long? =
        dao.get(walletId, network)?.startBlock

    @Throws(Throwable::class)
    override suspend fun getAll(network: String): Map<String, Long> =
        dao.getAllForNetwork(network).associate { it.walletId to it.startBlock }

    @Throws(Throwable::class)
    override suspend fun seed(walletId: String, network: String, block: Long, ts: Long) =
        dao.seed(walletId, network, block, ts)

    @Throws(Throwable::class)
    override suspend fun lower(walletId: String, network: String, block: Long, ts: Long): Int =
        dao.lower(walletId, network, block, ts)

    @Throws(Throwable::class)
    override suspend fun setExact(walletId: String, network: String, block: Long, ts: Long): Int =
        dao.setExact(walletId, network, block, ts)
}

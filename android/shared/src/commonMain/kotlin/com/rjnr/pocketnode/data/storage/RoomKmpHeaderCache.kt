package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView

/**
 * [HeaderCache] over the shared-core Room database's `header_cache` table.
 *
 * The same mapping the Android `RoomHeaderCache` makes through `HeaderCacheEntity`:
 * five fields are stored (hash, number, epoch, timestamp, dao), a read answers empty
 * strings for the rest, and a write stamps `cachedAt` with [clock]. Unguarded, like
 * the Android binding: callers own the failure tolerance.
 */
class RoomKmpHeaderCache(
    private val dao: HeaderCacheRoomDao,
    private val clock: Clock = SystemClock,
) : HeaderCache {

    override suspend fun get(blockHash: String): JniHeaderView? =
        dao.getByBlockHash(blockHash)?.toJniHeaderView()

    override suspend fun getWithNetwork(blockHash: String): Pair<JniHeaderView, String?>? =
        dao.getByBlockHash(blockHash)?.let { it.toJniHeaderView() to it.network }

    override suspend fun put(header: JniHeaderView, network: String) =
        dao.upsert(
            HeaderCacheRow(
                blockHash = header.hash,
                number = header.number,
                epoch = header.epoch,
                timestamp = header.timestamp,
                dao = header.dao,
                network = network,
                cachedAt = clock.nowMs(),
            )
        )

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()

    private fun HeaderCacheRow.toJniHeaderView(): JniHeaderView = JniHeaderView(
        hash = blockHash,
        number = number,
        epoch = epoch,
        timestamp = timestamp,
        parentHash = "",
        transactionsRoot = "",
        proposalsHash = "",
        extraHash = "",
        dao = dao,
        nonce = "",
    )
}

package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [HeaderCache] held in memory, bounded.
 *
 * The cache exists to stop a history page costing one `get_header` round trip
 * per transaction when the same headers were resolved seconds earlier. Both
 * apps now persist headers in a `header_cache` table (Android through
 * `RoomHeaderCache`, iOS through [RoomKmpHeaderCache]); this in-memory copy is
 * for tests and for any caller with no database to hand, where losing the map
 * at launch costs one extra walk and nothing else.
 *
 * Bounded at [MAX_ENTRIES] because a full-history wallet resolves a header per
 * transaction and an unbounded map would grow with the wallet forever.
 * Eviction is least-recently-WRITTEN, not least-recently-read: [put] removes
 * the key before re-inserting it, so re-caching a header moves it to the back
 * of the queue, while [get] leaves the order alone. For a `desc` history walk
 * that evicts the newest blocks first, which are the ones the next walk
 * resolves again anyway.
 *
 * The [Mutex] rather than a plain map: the history walk resolves headers from
 * whichever dispatcher its caller is on, and `LinkedHashMap` is not safe to
 * mutate concurrently.
 */
class InMemoryHeaderCache(
    private val maxEntries: Int = MAX_ENTRIES,
) : HeaderCache {

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, JniHeaderView>()
    private val networks = HashMap<String, String>()

    override suspend fun get(blockHash: String): JniHeaderView? = mutex.withLock {
        entries[blockHash]
    }

    /** The network each header was written under, so a verified-cache reader can still refuse it. */
    override suspend fun getWithNetwork(blockHash: String): Pair<JniHeaderView, String?>? = mutex.withLock {
        entries[blockHash]?.let { it to networks[blockHash] }
    }

    /**
     * [network] is remembered for [getWithNetwork] only: one instance serves
     * one network (the iOS profile opens one database and one cache per
     * network), so [get] needs no scoping.
     */
    override suspend fun getByNumber(number: String, network: String): JniHeaderView? = mutex.withLock {
        entries.values.lastOrNull { it.number == number }
    }

    override suspend fun put(header: JniHeaderView, network: String) {
        val key = header.hash
        if (key.isBlank()) return
        mutex.withLock {
            entries.remove(key)
            entries[key] = header
            networks[key] = network
            while (entries.size > maxEntries) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
                networks.remove(oldest)
            }
        }
    }

    /** Clears everything: one cache per network already, as [put] explains. */
    override suspend fun deleteByNetwork(network: String) = deleteAll()

    override suspend fun deleteAll() = mutex.withLock {
        entries.clear()
        networks.clear()
    }

    companion object {
        /**
         * Roughly a wallet with a few thousand transactions' worth of distinct
         * blocks. A `JniHeaderView` is five short strings, so the ceiling is
         * hundreds of kilobytes, not megabytes.
         */
        const val MAX_ENTRIES = 4_000
    }
}

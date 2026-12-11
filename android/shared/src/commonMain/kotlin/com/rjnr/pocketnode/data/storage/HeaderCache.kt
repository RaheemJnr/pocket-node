package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.gateway.models.JniHeaderView

/**
 * The block-header cache the shared history read consults before it asks the
 * light client.
 *
 * A 50-transaction page used to cost 50 `get_header` round trips even when the
 * same headers had been resolved seconds earlier; this is the table that makes
 * the next page free.
 *
 * Only five of a header's fields survive the round trip on Android (hash,
 * number, epoch, timestamp, dao), so a [get] answer carries empty strings
 * where the store keeps nothing. Callers read the timestamp and the hash,
 * which are both real.
 */
interface HeaderCache {

    /** Cached header for [blockHash], or null on a miss. */
    suspend fun get(blockHash: String): JniHeaderView?

    /**
     * The most recently cached header at block [number] (`0x` hex) on [network], or null.
     * Lets the history read notice a block that was replaced at the same height.
     * When several headers were stored for one height, the latest wins: headers enter the cache
     * from the light client's answers, so that is the canonical one in practice.
     * Default null: a cache without the index cannot vouch for a hash, so the history read
     * re-resolves instead of trusting its cached rows.
     */
    suspend fun getByNumber(number: String, network: String): JniHeaderView? = null

    /** Insert or replace the cached header, scoped to [network]. */
    suspend fun put(header: JniHeaderView, network: String)
}

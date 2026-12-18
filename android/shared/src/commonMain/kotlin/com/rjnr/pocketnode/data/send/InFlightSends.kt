package com.rjnr.pocketnode.data.send

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The tx hashes [SendPipeline] inserted in this process and has not finished with yet.
 *
 * One instance is shared by the pipeline (which claims and releases) and the broadcast watchdog
 * (which only asks), so ownership of a BROADCASTING row is decided by what this process did, not
 * by comparing wall-clock stamps. A row with no entry here was left by a previous process.
 *
 * Claims are counted: each [claim] needs its own [release], so a second submit of the same hash that
 * claims and then releases after a failed insert cannot drop the first submit's claim.
 */
class InFlightSends {
    private val mutex = Mutex()
    private val hashes = mutableMapOf<String, Int>()

    suspend fun claim(txHash: String) { mutex.withLock { hashes[txHash] = (hashes[txHash] ?: 0) + 1 } }

    suspend fun release(txHash: String) {
        mutex.withLock {
            val left = (hashes[txHash] ?: return@withLock) - 1
            if (left > 0) hashes[txHash] = left else hashes.remove(txHash)
        }
    }

    suspend fun isOwned(txHash: String): Boolean = mutex.withLock { txHash in hashes.keys }
}

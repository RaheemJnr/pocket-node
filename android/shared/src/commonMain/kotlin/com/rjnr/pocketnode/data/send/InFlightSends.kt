package com.rjnr.pocketnode.data.send

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The tx hashes [SendPipeline] inserted in this process and has not finished with yet.
 *
 * One instance is shared by the pipeline (which claims and releases) and the broadcast watchdog
 * (which only asks), so ownership of a BROADCASTING row is decided by what this process did, not
 * by comparing wall-clock stamps. A row with no entry here was left by a previous process.
 */
class InFlightSends {
    private val mutex = Mutex()
    private val hashes = mutableSetOf<String>()

    suspend fun claim(txHash: String) { mutex.withLock { hashes.add(txHash) } }

    suspend fun release(txHash: String) { mutex.withLock { hashes.remove(txHash) } }

    suspend fun isOwned(txHash: String): Boolean = mutex.withLock { txHash in hashes }
}

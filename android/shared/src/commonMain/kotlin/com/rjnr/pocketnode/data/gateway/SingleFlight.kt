package com.rjnr.pocketnode.data.gateway

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Shares one in-flight load per key. A caller arriving while a load for the same
 * key is running joins it and gets the same result, so two screens never walk
 * the whole history at once (each walk holds a lot of memory).
 *
 * The load runs in [scope], not in a caller, so one caller being cancelled
 * (a screen closing) cannot cancel the load another caller is waiting on.
 * The entry is removed when the load ends, so the next call starts fresh.
 */
class SingleFlight<K : Any, V>(private val scope: CoroutineScope) {
    private val lock = Mutex()
    private val inFlight = HashMap<K, Deferred<V>>()

    suspend fun run(key: K, load: suspend () -> V): V = runWithin(key, EmptyCoroutineContext, load)

    /** [run] with [within] added to the load's context (a dispatcher); the load still belongs to [scope], never to a caller. */
    suspend fun runWithin(key: K, within: CoroutineContext, load: suspend () -> V): V {
        val job = lock.withLock {
            inFlight[key] ?: scope.async(within, start = CoroutineStart.ATOMIC) {
                try {
                    load()
                } finally {
                    withContext(NonCancellable) { lock.withLock { inFlight.remove(key) } }
                }
            }.also { inFlight[key] = it }
        }
        return job.await()
    }
}

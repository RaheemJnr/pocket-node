package com.rjnr.pocketnode.ui.screens.home

/**
 * Spaces out automatic retries after a failed read: [baseMs] after the first
 * failure, doubling to [maxMs], and back to no wait after a success. A read that
 * failed (for example ran out of memory) is never re-run on the next poll tick.
 *
 * [now] must be monotonic. Call from one thread, the ViewModel's main scope.
 */
class RetryBackoff(
    private val now: () -> Long,
    private val baseMs: Long = 15_000L,
    private val maxMs: Long = 120_000L,
) {
    private var failures = 0
    private var notBefore = 0L

    fun canAttempt(): Boolean = failures == 0 || now() >= notBefore

    fun onFailure() {
        val wait = (baseMs shl failures.coerceAtMost(20)).coerceAtMost(maxMs)
        failures++
        notBefore = now() + wait
    }

    fun onSuccess() {
        failures = 0
        notBefore = 0L
    }
}

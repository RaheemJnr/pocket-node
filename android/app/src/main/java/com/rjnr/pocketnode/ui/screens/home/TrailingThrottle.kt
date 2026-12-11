package com.rjnr.pocketnode.ui.screens.home

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs [action] at most once per [intervalMs], and never loses a trigger: one that
 * arrives inside the window is applied when the window ends, so the last update is
 * always reflected.
 *
 * [action] returns false when it was skipped without doing the work (for example a
 * refresh was still in flight); the throttle then tries again after another interval
 * instead of treating the trigger as consumed.
 *
 * [now] must be monotonic (the app passes `SystemClock.elapsedRealtime`), so a wall
 * clock moving backwards cannot stall the gate. Call [trigger] from one thread, the
 * ViewModel's main scope.
 */
class TrailingThrottle(
    private val intervalMs: Long,
    private val now: () -> Long,
    private val scope: CoroutineScope,
    private val action: suspend () -> Boolean,
) {
    private var lastRunAt: Long? = null
    private var trailing: Job? = null

    fun trigger() {
        val t = now()
        val last = lastRunAt
        if (last == null || t - last >= intervalMs) {
            trailing?.cancel()
            trailing = null
            lastRunAt = t
            scope.launch { if (!action()) scheduleTrailing(intervalMs) }
            return
        }
        scheduleTrailing(intervalMs - (t - last))
    }

    private fun scheduleTrailing(delayMs: Long) {
        if (trailing?.isActive == true) return
        trailing = scope.launch {
            delay(delayMs)
            trailing = null
            lastRunAt = now()
            if (!action()) scheduleTrailing(intervalMs)
        }
    }
}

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
 * [now] must be monotonic (the app passes `SystemClock.elapsedRealtime`), so a wall
 * clock moving backwards cannot stall the gate. Call [trigger] from one thread, the
 * ViewModel's main scope.
 */
class TrailingThrottle(
    private val intervalMs: Long,
    private val now: () -> Long,
    private val scope: CoroutineScope,
    private val action: suspend () -> Unit,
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
            scope.launch { action() }
            return
        }
        if (trailing?.isActive == true) return
        trailing = scope.launch {
            delay(intervalMs - (t - last))
            trailing = null
            lastRunAt = now()
            action()
        }
    }
}

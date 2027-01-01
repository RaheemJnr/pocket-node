package com.rjnr.pocketnode.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.nervosnetwork.ckblightclient.LightClientNative

/**
 * Debug builds only: sets the light client's scan limits on a running app, to
 * measure scan speed at several settings without rebuilding.
 *
 * ```
 * adb shell am broadcast -p com.rjnr.pocketnode \
 *     -a com.rjnr.pocketnode.DEBUG_SCAN_LIMITS --ei inflight 12 --ei perpeer 3
 * ```
 *
 * Extras: `inflight`, `perpeer`, `inmemory`, `lookahead`, `requests`. One left
 * out goes back to its default. The limits last until the process ends.
 */
class DebugScanLimitsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val inForce = LightClientNative.nativeSetScanLimits(
            windowsInFlight = intent.getIntExtra("inflight", 0),
            windowsPerPeer = intent.getIntExtra("perpeer", 0),
            jobsInMemory = intent.getIntExtra("inmemory", 0),
            lookahead = intent.getIntExtra("lookahead", 0),
            requestsPerJob = intent.getIntExtra("requests", 0)
        )
        Log.i("DebugScanLimits", "scan limits now $inForce")
        // Printed by `am broadcast` as the result data.
        resultData = inForce
    }
}

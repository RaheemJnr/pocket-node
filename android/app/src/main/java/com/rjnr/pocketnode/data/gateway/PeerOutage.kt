package com.rjnr.pocketnode.data.gateway

import android.os.SystemClock

/**
 * Decides from peer counts whether the phone is offline (#657). One per process, shared by
 * Home and Send, so both say the same thing.
 *
 * The light client starts with no peers and needs a moment to find some, so before the first
 * peer a count of 0 means "offline" only once it has lasted [STARTUP_GRACE_MS]. After a peer
 * has been seen, 0 means every peer was lost and counts at once.
 */
internal class PeerOutage(var elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() }) {
    private var hadPeer = false
    private var firstZeroAt: Long? = null

    @Synchronized
    fun isOffline(peerCount: Int): Boolean {
        if (peerCount > 0) {
            hadPeer = true
            return false
        }
        if (hadPeer) return true
        val now = elapsedRealtime()
        val since = firstZeroAt ?: now.also { firstZeroAt = it }
        return now - since >= STARTUP_GRACE_MS
    }

    companion object {
        const val STARTUP_GRACE_MS = 20_000L
    }
}

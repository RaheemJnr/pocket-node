package com.rjnr.pocketnode.data.wallet

// DiscoveredProgress itself lives in shared (SubAccountReconciler.kt); a copy here broke R8.

/**
 * Reads live scan cursors from the light client (block numbers from one
 * nativeGetScripts call). A script that cannot be read (node not running, JNI
 * error, script not registered) is absent from the map; the restore path then
 * copies no progress and the child registers from its copied sync mode.
 */
fun interface ScriptCursorProbe {
    suspend fun cursorsFor(scriptArgs: Collection<String>): Map<String, Long>
}

/**
 * How far a parent wallet has really synced on a network, by the one resume
 * rule (`SyncPositions.syncPosition`: the proven sync record, else the
 * cursor, else the legacy saved point), or null when none is known. A
 * discovered child starts no higher than this.
 */
fun interface ParentSyncPosition {
    suspend fun blockOf(
        walletId: String,
        network: com.rjnr.pocketnode.data.gateway.models.NetworkType,
        lockScript: com.rjnr.pocketnode.data.gateway.models.Script,
    ): Long?
}

/**
 * Candidate cursors read at one moment, with the network they were read on.
 * A batch restore takes one snapshot before the first child is activated,
 * because activating a child replaces the light client's script set and drops
 * the other candidates' cursors. A cursor only moves forward, so an older
 * snapshot can only start a child lower (more rescan), never skip blocks.
 */
data class CursorSnapshot(
    val network: com.rjnr.pocketnode.data.gateway.models.NetworkType,
    val cursors: Map<String, Long>,
)

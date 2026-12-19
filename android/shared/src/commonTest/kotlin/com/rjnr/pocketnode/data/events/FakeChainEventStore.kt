package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.data.storage.EventClaimRow
import com.rjnr.pocketnode.data.storage.EventWatchRow

/**
 * In-memory [ChainEventStore] with the real store's behaviour for what the detector depends on:
 * a new watch row has no baseline, an existing row keeps it, the baseline is set once, claims land
 * once per key, and a missing or retired row writes nothing.
 *
 * One deliberate difference: [commitScan] stores the watermark it is given. The real stores clamp
 * it with MAX in SQL (proved by their own tests on a real database), so a detector that lowered it
 * would be caught there; here the detector's own never-lower logic is what the test sees.
 *
 * Several detectors may share one instance, which is how a second process is modelled.
 */
class FakeChainEventStore : ChainEventStore {

    val watches: MutableMap<Pair<String, String>, EventWatchRow> = linkedMapOf()
    val claimRows: MutableMap<String, EventClaimRow> = linkedMapOf()

    /** Every call to [commitScan] that wrote something, for ordering assertions. */
    val commits: MutableList<String> = mutableListOf()

    override suspend fun upsertWatch(wallets: List<WatchedWallet>, network: String, nowMs: Long) {
        for (w in wallets) {
            val key = w.walletId to network
            val existing = watches[key]
            val args = normalizeLockArgs(w.lockArgs)
            watches[key] = when {
                existing == null -> EventWatchRow(w.walletId, network, args, null, 0L, false, nowMs)
                existing.retired -> existing
                existing.lockArgs != args -> EventWatchRow(w.walletId, network, args, null, 0L, false, nowMs)
                else -> existing
            }
        }
    }

    override suspend fun retire(walletId: String, nowMs: Long) {
        for ((key, row) in watches.entries.toList()) {
            if (key.first == walletId) watches[key] = row.copy(retired = true, updatedAt = nowMs)
        }
    }

    override suspend fun unretire(walletId: String, nowMs: Long) {
        for ((key, row) in watches.entries.toList()) {
            if (key.first == walletId && row.retired) {
                watches[key] = row.copy(retired = false, baselineBlock = null, scannedBlock = 0L, updatedAt = nowMs)
            }
        }
    }

    override suspend fun activeWatches(network: String): List<EventWatchRow> =
        watches.values.filter { it.network == network && !it.retired }

    override suspend fun setBaselineIfUnset(
        walletId: String,
        network: String,
        block: Long,
        claims: List<EventClaimRow>,
        nowMs: Long,
    ): Boolean {
        val row = watches[walletId to network] ?: return false
        if (row.retired || row.baselineBlock != null) return false
        watches[walletId to network] = row.copy(baselineBlock = block, scannedBlock = block, updatedAt = nowMs)
        for (c in claims) if (c.claimKey !in claimRows) claimRows[c.claimKey] = c
        return true
    }

    override suspend fun commitScan(
        walletId: String,
        network: String,
        claims: List<EventClaimRow>,
        scannedBlock: Long?,
        nowMs: Long,
    ): List<EventClaimRow> {
        val row = watches[walletId to network] ?: return emptyList()
        if (row.retired) return emptyList()
        val landed = claims.filter { c ->
            if (c.claimKey in claimRows) {
                false
            } else {
                claimRows[c.claimKey] = c
                true
            }
        }
        if (scannedBlock != null) watches[walletId to network] = row.copy(scannedBlock = scannedBlock, updatedAt = nowMs)
        commits += "$walletId:${landed.size}:$scannedBlock"
        return landed
    }

    override suspend fun pruneReceiptClaims(cutoffMs: Long): Int {
        val old = claimRows.values.filter { it.kind == "rx" && it.claimedAt < cutoffMs }.map { it.claimKey }
        old.forEach { claimRows.remove(it) }
        return old.size
    }

    override suspend fun claims(walletId: String, network: String): List<EventClaimRow> =
        claimRows.values.filter { it.walletId == walletId && it.network == network }

    // -- test helpers --

    fun watch(walletId: String, network: String = "TESTNET"): EventWatchRow? = watches[walletId to network]

    fun setScanned(walletId: String, block: Long, network: String = "TESTNET") {
        watches[walletId to network] = watches.getValue(walletId to network).copy(scannedBlock = block)
    }
}

package com.rjnr.pocketnode.data.storage

/**
 * Per-wallet, per-network sync checkpoint as the sync code sees it.
 *
 * Mirrors the Android app's `SyncProgressEntity` field for field, and the
 * `sync_progress` table [SyncProgressRow] declares for the shared Room
 * database, so the iOS side can map one onto the other without inventing a
 * second shape.
 */
data class SyncProgressRecord(
    val walletId: String,
    val network: String,                 // NetworkType.name (MAINNET / TESTNET)
    val lightStartBlockNumber: Long,     // block we passed to setScripts
    val localSavedBlockNumber: Long,     // last block fully processed
    val updatedAt: Long,                 // epoch ms
)

/**
 * The `sync_progress` reads and writes the shared sync code performs, narrowed
 * to the three the registration path needs.
 *
 * Android binds it to `SyncProgressDao` through `RoomSyncProgressStore`; iOS
 * will bind it to the shared Room database's `SyncProgressRoomDao`. Keeping
 * the seam this narrow is what lets `SyncCoordinator` live in `commonMain`
 * without a Room dependency of its own.
 */
interface SyncProgressStore {

    /** Every recorded checkpoint for [network], in no particular order. */
    suspend fun getAllForNetwork(network: String): List<SyncProgressRecord>

    /** Insert or replace [record] wholesale. */
    suspend fun upsert(record: SyncProgressRecord)

    /**
     * Atomic update of the registration metadata only, preserving
     * `localSavedBlockNumber`. Returns rows affected: 0 means no row exists
     * yet and the caller falls back to [upsert]. Closes the read-then-write
     * race between script registration and the sync poll's progress writes.
     */
    suspend fun updateLightStart(
        walletId: String,
        network: String,
        lightStart: Long,
        ts: Long,
    ): Int

    /**
     * [updateLightStart] that never raises the start: the row keeps the lower
     * of its own `lightStartBlockNumber` and [lightStart], in one statement.
     * Returns rows matched, 0 meaning no row exists yet and the caller falls
     * back to [upsert].
     *
     * The light start is the wallet's start intent: where its history begins,
     * not where a session resumed. An ordinary re-registration resumes from the
     * saved point and must not move it up; only the user's explicit change of
     * sync start writes a higher one, through [updateLightStart] (sync diet
     * step 3a).
     */
    suspend fun lowerLightStart(
        walletId: String,
        network: String,
        lightStart: Long,
        ts: Long,
    ): Int

    /**
     * Lowers the saved sync point to [block] when [block] is lower; never
     * raises it. `lightStartBlockNumber` is kept. Returns rows matched, 0
     * meaning no row exists (nothing is created).
     *
     * Sync diet step 4 (K3): nothing advances the saved point any more. It is
     * read only by the legacy fallback of the resume rule (K4 removes it), so
     * the only writes left are the ones that lower it: a resync to an earlier
     * start, a handoff that rebases a wallet to its own start.
     */
    suspend fun lowerLocalSaved(
        walletId: String,
        network: String,
        block: Long,
        ts: Long,
    ): Int
}

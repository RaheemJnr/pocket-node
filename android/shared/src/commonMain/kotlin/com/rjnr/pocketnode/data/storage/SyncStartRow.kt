package com.rjnr.pocketnode.data.storage

import androidx.room.Entity

/**
 * Each wallet's start choice, per (wallet, network): the block its history
 * begins at. Read and written only through [SyncStartStore].
 *
 * The same entity in both databases: the Android app's `AppDatabase` and the
 * shared-core [PocketNodeCoreDatabase]. It replaced `sync_progress` in sync
 * diet step 4 (K4); the migration that dropped that table copied each row's
 * start into this one ([SyncStartMigration]).
 */
@Entity(
    tableName = "sync_start",
    primaryKeys = ["walletId", "network"]
)
data class SyncStartRow(
    val walletId: String,
    val network: String,     // NetworkType.name (MAINNET / TESTNET)
    val startBlock: Long,
    val updatedAt: Long,     // epoch ms
)

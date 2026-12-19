package com.rjnr.pocketnode.data.storage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A claim on one notifiable event. The unique [claimKey] is what makes a notification at-most-once:
 * a row is inserted (INSERT OR IGNORE) before anything is posted, and only the caller whose insert
 * actually landed may post.
 *
 * [kind] is `rx` (a received payment) or `dao` (a DAO withdrawal that can be unlocked).
 *
 * Mirrors the Android app's `EventClaimEntity` column for column.
 */
@Entity(
    tableName = "event_claims",
    indices = [Index(value = ["walletId", "network"], name = "idx_event_claims_wallet_network")],
)
data class EventClaimRow(
    @PrimaryKey val claimKey: String,
    val walletId: String,
    val network: String,
    val kind: String,
    val blockNumber: Long,
    val claimedAt: Long,
)

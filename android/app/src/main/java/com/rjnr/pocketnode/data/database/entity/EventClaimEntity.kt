package com.rjnr.pocketnode.data.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A claim on one notifiable event. The unique `claimKey` makes a notification at-most-once: the
 * row is inserted (INSERT OR IGNORE) before anything is posted. `kind` is `rx` or `dao`.
 *
 * Mirrors the shared module's `EventClaimRow` column for column.
 */
@Entity(
    tableName = "event_claims",
    indices = [Index(value = ["walletId", "network"], name = "idx_event_claims_wallet_network")],
)
data class EventClaimEntity(
    @PrimaryKey val claimKey: String,
    val walletId: String,
    val network: String,
    val kind: String,
    val blockNumber: Long,
    val claimedAt: Long,
)

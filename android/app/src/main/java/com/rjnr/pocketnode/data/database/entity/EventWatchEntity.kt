package com.rjnr.pocketnode.data.database.entity

import androidx.room.Entity

/**
 * One wallet the background event detector watches on one network: the detector's own wallet
 * list, with its scan watermarks. Holds no names. `baselineBlock` is null until the first pass
 * that saw a fresh tip; `scannedBlock` only ever moves up; a retired row never notifies.
 *
 * Mirrors the shared module's `EventWatchRow` column for column.
 */
@Entity(tableName = "event_watch", primaryKeys = ["walletId", "network"])
data class EventWatchEntity(
    val walletId: String,
    val network: String,
    val lockArgs: String,
    val baselineBlock: Long?,
    val scannedBlock: Long,
    val retired: Boolean,
    val updatedAt: Long,
)

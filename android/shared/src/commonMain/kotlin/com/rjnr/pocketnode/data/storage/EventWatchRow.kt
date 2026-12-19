package com.rjnr.pocketnode.data.storage

import androidx.room.Entity

/**
 * One wallet the background event detector watches on one network.
 *
 * This table is the background pass's wallet list: on iOS the wallet list itself lives in a
 * file that cannot be read while the device is locked, so the detector keeps its own copy
 * here (default file protection). It holds no names, only the id, the lock args and the
 * scan watermarks.
 *
 * [baselineBlock] is null until the first pass that saw a fresh chain tip; it is then set to
 * that tip and never changes. [scannedBlock] is the watermark: every block at or below it has
 * been looked at (or deliberately skipped as history), and it only ever moves up. [retired]
 * marks a removed wallet: a retired row is never scanned and never notifies.
 *
 * Mirrors the Android app's `EventWatchEntity` column for column.
 */
@Entity(tableName = "event_watch", primaryKeys = ["walletId", "network"])
data class EventWatchRow(
    val walletId: String,
    val network: String,
    val lockArgs: String,
    val baselineBlock: Long?,
    val scannedBlock: Long,
    val retired: Boolean,
    val updatedAt: Long,
)

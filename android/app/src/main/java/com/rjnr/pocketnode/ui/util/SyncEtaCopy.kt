package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.SyncProgress

/**
 * The sync estimate, worded from the seconds the shared core measured. The
 * shared `SyncProgress.etaDisplay` is English and stays for logs; this is
 * what a screen or the notification shows. Same buckets as
 * `SyncProgressTracker.formatEta` and the iOS `HomeCopy.eta`: under a minute
 * in seconds, under an hour in whole minutes, then whole hours. Null seconds
 * means the rate is still being measured.
 */
internal fun syncEtaMessage(etaSeconds: Long?): UiMessage {
    if (etaSeconds == null) return UiMessage.Resource(R.string.sync_eta_calculating)
    val (id, count) = when {
        etaSeconds < 60 -> R.plurals.sync_eta_seconds to etaSeconds
        etaSeconds < 3_600 -> R.plurals.sync_eta_minutes to etaSeconds / 60
        else -> R.plurals.sync_eta_hours to etaSeconds / 3_600
    }
    val quantity = count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    return UiMessage.Plural(id, quantity)
}

/** The syncing notification's text line for [progress]: its estimate, never the English `etaDisplay`. */
internal fun syncNotificationText(progress: SyncProgress): UiMessage = syncEtaMessage(progress.etaSeconds)

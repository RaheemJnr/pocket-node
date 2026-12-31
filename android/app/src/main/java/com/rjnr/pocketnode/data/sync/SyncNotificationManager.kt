package com.rjnr.pocketnode.data.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.rjnr.pocketnode.MainActivity
import com.rjnr.pocketnode.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncNotificationManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        refreshChannelLabels()
    }

    /**
     * Creates the channel, or gives an existing one its name and description
     * in the language now in use. Android keeps the user's own settings on an
     * existing channel.
     */
    fun refreshChannelLabels() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.sync_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.sync_notification_channel_description)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun launchIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** [statusText] is already in the user's language (see `syncNotificationText`). */
    fun buildSyncingNotification(percentage: Int, statusText: String): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.sync_notification_syncing_title, percentage))
            .setContentText(statusText)
            .setProgress(100, percentage, false)
            .setOngoing(true)
            .setContentIntent(launchIntent())
            .build()
    }

    fun buildSyncedNotification(): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.sync_notification_synced_title))
            .setContentText(context.getString(R.string.sync_notification_synced_text))
            .setOngoing(true)
            .setContentIntent(launchIntent())
            .build()
    }

    fun notify(notification: Notification) {
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        const val CHANNEL_ID = "sync_status"
        const val NOTIFICATION_ID = 1001
    }
}

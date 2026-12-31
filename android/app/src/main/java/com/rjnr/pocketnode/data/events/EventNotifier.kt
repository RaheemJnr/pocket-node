package com.rjnr.pocketnode.data.events

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.rjnr.pocketnode.MainActivity
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.log.Logger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Posts the wallet event notifications: CKB received and Nervos DAO unlock ready.
 *
 * The text is fixed. It never carries an amount or a wallet name (they would show on a lock
 * screen), and the lock-screen version is just the app name. The notification tag is the event's
 * claim key and the id is [NOTIFICATION_ID], so a repost of the same event replaces the earlier
 * notification instead of adding one, and [cancelForWallet] can find a wallet's notifications by
 * the wallet id inside the tag.
 *
 * It posts nothing, and says so in the log, when the system would not show it: notification
 * permission missing on Android 13+, notifications off for the app, or the channel switched off.
 * The existing `sync_status` channel is not touched.
 */
@Singleton
class EventNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: Logger,
) {
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /**
     * The channel is created on the first post, not at construction, so a user who never turns
     * wallet notifications on never sees it in the system settings. Creating it again only
     * updates its name and description (the app language may have changed); Android keeps
     * whatever the user set on it.
     */
    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.event_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.event_notification_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        notificationManager.createNotificationChannel(channel)
    }

    /** After a language change: an existing channel gets its labels in the new language. */
    fun refreshChannelLabels() {
        if (notificationManager.getNotificationChannel(CHANNEL_ID) != null) ensureChannel()
    }

    /** True on Android 13+ while the user has not granted POST_NOTIFICATIONS. */
    fun needsPostPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    /** What, if anything, would stop the system from showing a wallet event notification. */
    fun systemBlock(): SystemBlock {
        if (needsPostPermission() || !NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return SystemBlock.APP_OFF
        }
        val channel = notificationManager.getNotificationChannel(CHANNEL_ID)
        return if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            SystemBlock.CHANNEL_OFF
        } else {
            SystemBlock.NONE
        }
    }

    /** True when a notification posted now would be shown. */
    fun canPost(): Boolean = systemBlock() == SystemBlock.NONE

    /** Why the system would hide wallet event notifications. */
    enum class SystemBlock { NONE, APP_OFF, CHANNEL_OFF }

    /** Post [event]. Answers false when nothing was posted. */
    fun post(event: ChainEvent): Boolean {
        ensureChannel()
        if (!canPost()) {
            logger.d(TAG, "Not posting: notifications are not allowed for this app or channel")
            return false
        }
        val (title, body) = when (event) {
            is ChainEvent.Received ->
                context.getString(R.string.event_notification_received_title) to if (event.txCount > 1) {
                    context.getString(R.string.event_notification_received_many_text)
                } else {
                    context.getString(R.string.event_notification_received_one_text)
                }
            is ChainEvent.DaoUnlockReady ->
                context.getString(R.string.event_notification_dao_unlock_title) to context.getString(R.string.event_notification_dao_unlock_text)
        }
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.event_notification_public_title))
            .setContentText(context.getString(R.string.event_notification_public_text))
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .setContentIntent(launchIntent())
            .build()
        return try {
            notificationManager.notify(event.claimKey, NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            logger.w(TAG, "Notification refused by the system (${e::class.simpleName})")
            false
        }
    }

    /**
     * Remove the shown notifications whose claim key names [walletId]. Claim keys read
     * `<kind>:<network>:<walletId>:...`, and a wallet id holds no colon.
     */
    fun cancelForWallet(walletId: String) {
        try {
            for (active in notificationManager.activeNotifications) {
                val tag = active.tag ?: continue
                if (active.id == NOTIFICATION_ID && tag.split(':').getOrNull(2) == walletId) {
                    notificationManager.cancel(tag, NOTIFICATION_ID)
                }
            }
        } catch (e: RuntimeException) {
            logger.w(TAG, "Could not clear a removed wallet's notifications (${e::class.simpleName})")
        }
    }

    /** Remove every wallet event notification still shown (an installation reset). */
    fun cancelAll() {
        try {
            for (active in notificationManager.activeNotifications) {
                val tag = active.tag ?: continue
                if (active.id == NOTIFICATION_ID) notificationManager.cancel(tag, NOTIFICATION_ID)
            }
        } catch (e: RuntimeException) {
            logger.w(TAG, "Could not clear wallet notifications (${e::class.simpleName})")
        }
    }

    private fun launchIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val CHANNEL_ID = "wallet_events"
        const val NOTIFICATION_ID = 2001
        private const val TAG = "EventNotifier"
    }
}

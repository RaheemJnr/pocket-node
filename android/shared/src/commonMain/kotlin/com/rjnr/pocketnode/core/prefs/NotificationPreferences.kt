package com.rjnr.pocketnode.core.prefs

/**
 * Wallet event notifications ("CKB received", "Nervos DAO unlock ready").
 *
 * Off for everyone until the user turns it on. Nothing in the background event code runs while
 * [isEventNotificationsEnabled] is false.
 */
interface NotificationPreferences {

    /** True once the user has turned wallet notifications on. Default false. */
    fun isEventNotificationsEnabled(): Boolean

    fun setEventNotificationsEnabled(enabled: Boolean)

    /** True once the user has been asked about wallet notifications, whatever they answered. Default false. */
    fun hasAskedEventNotifications(): Boolean

    fun markEventNotificationsAsked()

    /** True once the user dismissed the one-time Home card that offers wallet notifications. Default false. */
    fun isEventNotificationsCardDismissed(): Boolean

    fun dismissEventNotificationsCard()
}

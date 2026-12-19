package com.rjnr.pocketnode.data.events

import javax.inject.Inject
import javax.inject.Singleton

/**
 * What wallet removal has to tell the event code. [retire] runs inside the removal transaction,
 * before the wallet's rows go, so a pass can never again scan the wallet or announce anything for
 * it. [cancelNotifications] runs once the removal has committed.
 */
interface WalletEventCleanup {
    suspend fun retire(walletId: String)

    fun cancelNotifications(walletId: String)

    /** Clear every shown wallet event notification (an installation reset). */
    fun cancelAllNotifications()

    /** For callers and tests that build a repository without the event code. */
    object None : WalletEventCleanup {
        override suspend fun retire(walletId: String) = Unit

        override fun cancelNotifications(walletId: String) = Unit

        override fun cancelAllNotifications() = Unit
    }
}

@Singleton
class DefaultWalletEventCleanup @Inject constructor(
    private val detector: ChainEventDetector,
    private val notifier: EventNotifier,
) : WalletEventCleanup {
    override suspend fun retire(walletId: String) = detector.retire(walletId)

    override fun cancelNotifications(walletId: String) = notifier.cancelForWallet(walletId)

    override fun cancelAllNotifications() = notifier.cancelAll()
}

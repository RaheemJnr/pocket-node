package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.NotificationPreferences
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.NodeLifecycle
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.storage.WalletRegistry
import com.rjnr.pocketnode.data.sync.LifecycleProvider
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs one wallet event pass and posts what it finds. Every trigger goes through here: the Play
 * catch-up worker, the GitHub foreground service and the foreground sync tick.
 *
 * While wallet notifications are off ([NotificationPreferences.isEventNotificationsEnabled]) a
 * pass does nothing at all, not even the watch-row seeding, so a user who never opts in has no
 * event rows and no extra reads.
 *
 * One mutex covers seeding and the pass, so triggers that arrive together take turns and a pass
 * never sees a half-seeded watch list. The detector's claims are unique keys too, so a trigger in
 * another process still cannot post an event twice.
 *
 * While the app is in the foreground the pass claims and advances silently and nothing is posted,
 * so going to the background later never replays what the user already saw.
 */
@Singleton
class EventPassRunner @Inject constructor(
    private val detector: ChainEventDetector,
    private val preferences: NotificationPreferences,
    private val walletRegistry: WalletRegistry,
    private val nodeLifecycle: NodeLifecycle,
    private val notifier: EventNotifier,
    private val lifecycle: LifecycleProvider,
    private val clock: Clock,
    private val logger: Logger,
) {
    private val mutex = Mutex()
    private val lastTickMs = AtomicLong(0L)

    /**
     * Seed the watch rows, run one pass and post its events. Returns how many notifications were
     * posted. Never throws except for cancellation: a failure is logged and the next trigger tries
     * again.
     *
     * [appInForeground] is a provider, read inside the lock: once before the detector runs (a
     * foreground pass claims silently) and again just before posting, so a trigger that waited for
     * the lock, or a pass that ran long, judges the app by when it acts and not by when it was
     * asked. Nothing is posted if the app is in front at post time.
     */
    suspend fun runPass(deadlineEpochMs: Long, reason: String, appInForeground: () -> Boolean): Int {
        if (!preferences.isEventNotificationsEnabled()) return 0
        return mutex.withLock {
            // Re-read under the lock: the user may have turned it off while this call waited.
            if (!preferences.isEventNotificationsEnabled()) return@withLock 0
            try {
                val network = nodeLifecycle.currentNetwork
                val listed = seed(network)
                // Read the wallet list again after seeding: a wallet removed in between left its
                // rows behind, and this keeps it from being scanned.
                val stillListed = walletRegistry.allWallets().map { it.walletId }.toSet()
                val events = detector.pass(network, deadlineEpochMs, appInForeground(), stillListed)
                if (appInForeground()) {
                    logger.d(TAG, "pass ($reason, foreground): watched=$listed, nothing posted")
                    return@withLock 0
                }
                // A wallet removed while the pass ran has had its notifications cancelled already:
                // do not announce anything for it now.
                val listedNow = walletRegistry.allWallets().map { it.walletId }.toSet()
                val toPost = events.filter { it.walletId in listedNow }
                var posted = 0
                for (event in toPost) {
                    // Switched off while this pass ran (its notifications were just cancelled):
                    // post nothing more.
                    if (!preferences.isEventNotificationsEnabled()) break
                    // One failing event must not drop the others, which are already claimed.
                    try {
                        if (notifier.post(event)) posted++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.w(TAG, "posting an event failed (${e::class.simpleName})")
                    }
                }
                logger.d(TAG, "pass ($reason): watched=$listed, events=${events.size}, posted=$posted")
                posted
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(TAG, "pass ($reason) failed (${e::class.simpleName})")
                0
            }
        }
    }

    /** True while the app is in front of the user. Triggers pass this as `appInForeground`. */
    fun isAppInForeground(): Boolean = lifecycle.isAtLeastStarted()

    /**
     * The foreground sync tick: a pass at most once a minute, silent while the app is in front.
     * Cheap to call on every poll.
     */
    suspend fun onSyncTick() {
        if (!preferences.isEventNotificationsEnabled()) return
        val now = clock.nowMs()
        val last = lastTickMs.get()
        if (now - last < TICK_THROTTLE_MS || !lastTickMs.compareAndSet(last, now)) return
        runPass(now + TICK_BUDGET_MS, "foreground", ::isAppInForeground)
    }

    /** Make sure every registered wallet has a watch row on [network]. Answers how many. */
    private suspend fun seed(network: NetworkType): Int {
        val wallets = walletRegistry.allWallets().mapNotNull { wallet ->
            val address = when (network) {
                NetworkType.MAINNET -> wallet.mainnetAddress.ifBlank { wallet.testnetAddress }
                NetworkType.TESTNET -> wallet.testnetAddress.ifBlank { wallet.mainnetAddress }
            }
            val args = try {
                WalletDerivation.lockScriptFromAddress(address).args
            } catch (e: Exception) {
                logger.w(TAG, "Cannot read the lock args of a wallet, skipping it")
                return@mapNotNull null
            }
            WatchedWallet(wallet.walletId, normalizeLockArgs(args))
        }
        detector.watch(wallets, network)
        return wallets.size
    }

    private companion object {
        const val TAG = "EventPassRunner"
        const val TICK_THROTTLE_MS = 60_000L
        const val TICK_BUDGET_MS = 30_000L
    }
}

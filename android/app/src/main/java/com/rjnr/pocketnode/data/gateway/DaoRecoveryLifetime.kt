package com.rjnr.pocketnode.data.gateway

import javax.inject.Inject
import javax.inject.Singleton

/** Foreground/context lifetime of completed receipts, independent of DAO route ownership. */
@Singleton
class DaoRecoveryLifetime @Inject constructor() {
    private var foreground = false
    private val _isForeground = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** True while the app's activity is started; background work such as balance retries pauses on false. */
    val isForeground: kotlinx.coroutines.flow.StateFlow<Boolean> = _isForeground
    private var revision = 0L
    private val invalidators = mutableListOf<() -> Unit>()
    private val cacheResetObservers = mutableListOf<(String) -> Unit>()

    @Synchronized fun onStarted() { foreground = true; _isForeground.value = true }

    // MainActivity is the sole app activity. Navigation and PIN auth stay inside it;
    // rotation is not backgrounding. External activity/home transitions do revoke authority.
    @Synchronized fun onStopped(changingConfigurations: Boolean) {
        if (!changingConfigurations) {
            foreground = false
            _isForeground.value = false
            invalidate()
        }
    }

    @Synchronized fun invalidate() {
        revision++
        invalidators.forEach { it() }
    }

    /**
     * A new native store generation (the light client wiped its evidence, or
     * set an unreadable store aside) replaced the chain data cached for
     * [network]. Called by [VerificationCacheGate] once its handoff has
     * deleted that network's cached balances. Unlike [invalidate] (wallet
     * switch, backgrounding, an ordinary gate close), the last saved balance
     * can no longer be trusted and must not stay on screen.
     */
    @Synchronized fun cacheReset(network: String) {
        revision++
        cacheResetObservers.forEach { it(network) }
    }

    @Synchronized internal fun currentRevision(): Long = revision
    /** Publication and invalidation share the lock, including suspended read results. */
    @Synchronized internal fun ifCurrent(ticket: Long, publish: () -> Unit) {
        if (revision == ticket) publish()
    }

    @Synchronized internal fun observeInvalidation(invalidate: () -> Unit) { invalidators += invalidate }
    @Synchronized internal fun observeCacheReset(observer: (String) -> Unit) { cacheResetObservers += observer }
    @Synchronized internal fun capture(): Long { check(foreground) { "App is not foreground" }; return revision }
    @Synchronized internal fun requireCurrent(ticket: Long) {
        check(foreground && revision == ticket) { "Recovery context changed" }
    }
}

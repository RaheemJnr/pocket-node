package com.rjnr.pocketnode.core.prefs

/**
 * User switches for the outbound HTTP calls the app makes on its own, with no user tap.
 *
 * Only the fiat price lookup is shared: update checks are an Android-only service (iOS updates
 * through the App Store). Android stores the switch under `network_service_price_enabled` in
 * SharedPreferences; iOS uses the same key in UserDefaults.
 */
interface NetworkServicesPreferences {

    /** True while the CoinGecko/Binance price lookup may run. Default true. */
    fun isPriceServiceEnabled(): Boolean

    fun setPriceServiceEnabled(enabled: Boolean)
}

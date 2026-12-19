package com.rjnr.pocketnode.data.price

import com.rjnr.pocketnode.data.gateway.models.NetworkType

/**
 * Endpoints and timings for the CKB/USD price lookup, shared so both platforms ask the same
 * services on the same schedule.
 */
object PricePolicy {

    /** Primary provider. Response shape: `{"nervos-network":{"usd":0.0051}}`. */
    const val COINGECKO_URL: String =
        "https://api.coingecko.com/api/v3/simple/price?ids=nervos-network&vs_currencies=usd"

    /** Fallback provider. Response shape: `{"symbol":"CKBUSDT","price":"0.00499000"}`. */
    const val BINANCE_URL: String = "https://api.binance.com/api/v3/ticker/price?symbol=CKBUSDT"

    /** A cached price older than this is not served when both providers fail. */
    const val MAX_CACHE_AGE_MS: Long = 24L * 60L * 60L * 1000L

    /** How often Home re-fetches the price while it is alive. */
    const val REFRESH_INTERVAL_MS: Long = 5L * 60L * 1000L

    /**
     * Minimum age of the last fetch before a resume or a ticker tick fetches again. Lower than
     * [REFRESH_INTERVAL_MS] so returning to the app can refresh an old price at once.
     */
    const val STALENESS_THRESHOLD_MS: Long = 60L * 1000L

    /**
     * Whether to ask the providers at all. Only on mainnet while the price service is on:
     * testnet never shows a fiat value ([isFiatShown]), so a request there would only tell
     * CoinGecko and Binance this IP runs the wallet, for nothing.
     */
    fun shouldFetch(network: NetworkType, priceServiceEnabled: Boolean): Boolean =
        isFiatShown(network, priceServiceEnabled)
}

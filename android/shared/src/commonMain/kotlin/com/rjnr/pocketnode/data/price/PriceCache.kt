package com.rjnr.pocketnode.data.price

/** The last price a live provider returned, and when (epoch milliseconds). */
data class CachedPrice(val price: Double, val fetchedAtMs: Long)

/**
 * Persistent storage for the last good price, so a cold start that is offline or blocked from
 * both providers can still show a recent value.
 *
 * Android keeps it in the `price_cache` SharedPreferences file (keys `ckb_usd_price`, stored as
 * a Float, and `ckb_usd_price_fetched_at`); iOS in UserDefaults. Freshness is decided by
 * [PriceService], not here.
 */
interface PriceCache {

    /** The stored price, or null when nothing has been stored yet. */
    fun read(): CachedPrice?

    fun write(price: Double, fetchedAtMs: Long)
}

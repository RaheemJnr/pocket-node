package com.rjnr.pocketnode.data.price

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.NetworkServicesPreferences
import com.rjnr.pocketnode.core.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.CoroutineContext

/** Which live provider answered. */
enum class PriceSource { COINGECKO, BINANCE }

/** The outcome of one [PriceService.fetchCkbUsd] call. */
sealed interface PriceResult {

    /** A provider answered just now; the price has been written to the cache. */
    data class Live(val price: Double, val source: PriceSource) : PriceResult

    /** Both providers failed; this is the last good price, at most 24 h old. */
    data class Cached(val price: Double, val fetchedAtMs: Long) : PriceResult

    /** The user turned the price service off. No request was made. */
    data object Disabled : PriceResult

    /** Both providers failed and there is no fresh cached price. [cause] is CoinGecko's failure. */
    data class Unavailable(val cause: Throwable) : PriceResult
}

/**
 * Fetches the CKB/USD spot price.
 *
 * Resilience tiers (CoinGecko is unreliable in some regions):
 *
 *   1. CoinGecko `/simple/price` (primary).
 *   2. Binance `/api/v3/ticker/price?symbol=CKBUSDT` (fallback, globally reliable).
 *   3. The last cached price, if at most [PricePolicy.MAX_CACHE_AGE_MS] old, when both live
 *      endpoints fail.
 *
 * Every live success is written to [cache] so a later session can survive an offline or
 * blocked-endpoint start. A price that is not a finite positive number is treated as a failed
 * response, from a provider or from the cache.
 *
 * [json] is the app's configured instance so CoinGecko's body decodes exactly as before.
 * [httpContext] is where the blocking [PriceHttp.get] runs: Android passes `Dispatchers.IO`,
 * iOS passes its I/O context.
 *
 * The user's switch is read again before the fallback request, before every cache write and
 * before a cached price is served, since a request can be slow: once it is off, nothing more
 * is asked, stored or returned.
 */
class PriceService(
    private val http: PriceHttp,
    private val cache: PriceCache,
    private val preferences: NetworkServicesPreferences,
    private val clock: Clock,
    private val json: Json,
    private val logger: Logger,
    private val httpContext: CoroutineContext = Dispatchers.Default,
) {

    suspend fun fetchCkbUsd(): PriceResult {
        if (!preferences.isPriceServiceEnabled()) return PriceResult.Disabled

        // Try primary, then fallback. Each is caught on its own so a failure in one path
        // does not shadow the success of the next.
        val primary = attempt { fetchFromCoinGecko() }
        primary.getOrNull()?.let { price ->
            if (!preferences.isPriceServiceEnabled()) return PriceResult.Disabled
            cache.write(price, clock.nowMs())
            return PriceResult.Live(price, PriceSource.COINGECKO)
        }
        logger.w(TAG, "CoinGecko fetch failed: ${primary.exceptionOrNull()?.message}; trying Binance")

        if (!preferences.isPriceServiceEnabled()) return PriceResult.Disabled
        val fallback = attempt { fetchFromBinance() }
        fallback.getOrNull()?.let { price ->
            if (!preferences.isPriceServiceEnabled()) return PriceResult.Disabled
            cache.write(price, clock.nowMs())
            return PriceResult.Live(price, PriceSource.BINANCE)
        }
        logger.w(TAG, "Binance fetch failed: ${fallback.exceptionOrNull()?.message}; checking cache")

        if (!preferences.isPriceServiceEnabled()) return PriceResult.Disabled
        cachedPriceIfFresh()?.let { cached ->
            logger.d(TAG, "Using cached CKB/USD price: ${cached.price}")
            return PriceResult.Cached(cached.price, cached.fetchedAtMs)
        }

        // Both live endpoints failed and no fresh cache: report the CoinGecko failure, the
        // primary path users expect, rather than Binance's.
        return PriceResult.Unavailable(primary.exceptionOrNull() ?: Exception("Price fetch failed"))
    }

    private suspend fun fetchFromCoinGecko(): Double {
        val body = httpGet(PricePolicy.COINGECKO_URL)
        val data = json.decodeFromString<Map<String, Map<String, Double>>>(body)
        val price = data["nervos-network"]?.get("usd")
            ?: throw Exception("CKB price not found in CoinGecko response")
        return requireUsablePrice(price)
    }

    private suspend fun fetchFromBinance(): Double {
        val body = httpGet(PricePolicy.BINANCE_URL)
        val obj = json.parseToJsonElement(body).jsonObject
        val priceStr = obj["price"]?.jsonPrimitive?.content
            ?: throw Exception("price field missing in Binance response")
        val price = priceStr.toDoubleOrNull()
            ?: throw Exception("price field is not a number: $priceStr")
        return requireUsablePrice(price)
    }

    /**
     * Runs the blocking [PriceHttp.get] on [httpContext], never on the caller's thread. The
     * blocking call cannot be interrupted, so a caller cancelled while it runs is noticed as
     * soon as it returns: the body is dropped and no other provider is asked.
     */
    private suspend fun httpGet(url: String): String {
        val body = withContext(httpContext) { http.get(url) }
        currentCoroutineContext().ensureActive()
        return body
    }

    private fun cachedPriceIfFresh(): CachedPrice? {
        val cached = cache.read() ?: return null
        if (cached.fetchedAtMs == 0L) return null
        val ageMs = clock.nowMs() - cached.fetchedAtMs
        // A fetch time in the future (the clock was set back) is not trusted as fresh.
        if (ageMs < 0 || ageMs > PricePolicy.MAX_CACHE_AGE_MS) return null
        return if (isUsablePrice(cached.price)) cached else null
    }

    /** Like `runCatching`, but a cancelled caller stays cancelled. */
    private inline fun attempt(block: () -> Double): Result<Double> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    private fun requireUsablePrice(price: Double): Double {
        if (!isUsablePrice(price)) throw Exception("price is not a positive number: $price")
        return price
    }

    private fun isUsablePrice(price: Double): Boolean = price.isFinite() && price > 0.0

    private companion object {
        const val TAG = "PriceRepository"
    }
}

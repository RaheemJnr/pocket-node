package com.rjnr.pocketnode.data.price

import android.content.Context
import android.content.SharedPreferences
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thrown by [PriceRepository.getCkbUsdPrice] when the user has turned the
 * "Fiat price" network service off in Settings (#531). Kept distinct from a
 * real fetch failure so callers can hide the fiat line instead of showing a
 * stale or placeholder value.
 */
class PriceServiceDisabledException : Exception("Fiat price service is disabled")

/**
 * Android adapter over the shared [PriceService]: the fetch, parsing, provider
 * fallback and 24 h cache rules live in `android/shared`. This class supplies
 * the platform pieces (the app's Ktor client, the `price_cache`
 * SharedPreferences file, the wall clock) and keeps the `Result<Double>` API
 * Home has always used.
 *
 * Cache file and keys are unchanged, so a price cached before this refactor is
 * still served.
 */
@Singleton
class PriceRepository @Inject constructor(
    private val httpClient: HttpClient,
    json: Json,
    @ApplicationContext context: Context,
    logger: Logger,
    walletPreferences: WalletPreferences,
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val service = PriceService(
        // PriceHttp is blocking so Swift can implement it; PriceService runs it on IO.
        http = { url -> runBlocking { httpClient.get(url).bodyAsText() } },
        cache = SharedPreferencesPriceCache(prefs),
        preferences = walletPreferences,
        clock = SystemClock,
        json = json,
        logger = logger,
        httpContext = Dispatchers.IO,
    )

    suspend fun getCkbUsdPrice(): Result<Double> = withContext(Dispatchers.IO) {
        when (val result = service.fetchCkbUsd()) {
            is PriceResult.Live -> Result.success(result.price)
            is PriceResult.Cached -> Result.success(result.price)
            PriceResult.Disabled -> Result.failure(PriceServiceDisabledException())
            is PriceResult.Unavailable -> Result.failure(result.cause)
        }
    }

    /** The pre-refactor storage: the price as a Float, the fetch time as epoch ms. */
    private class SharedPreferencesPriceCache(private val prefs: SharedPreferences) : PriceCache {
        override fun read(): CachedPrice? {
            val storedAt = prefs.getLong(KEY_PRICE_AT, 0L)
            if (storedAt == 0L) return null
            return CachedPrice(prefs.getFloat(KEY_PRICE, -1f).toDouble(), storedAt)
        }

        override fun write(price: Double, fetchedAtMs: Long) {
            prefs.edit()
                .putFloat(KEY_PRICE, price.toFloat())
                .putLong(KEY_PRICE_AT, fetchedAtMs)
                .apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "price_cache"
        private const val KEY_PRICE = "ckb_usd_price"
        private const val KEY_PRICE_AT = "ckb_usd_price_fetched_at"
    }
}

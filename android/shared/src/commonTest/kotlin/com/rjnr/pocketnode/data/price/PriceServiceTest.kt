package com.rjnr.pocketnode.data.price

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.NetworkServicesPreferences
import com.rjnr.pocketnode.core.time.FakeClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PriceServiceTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val clock = FakeClock()

    private class FakePrefs(var enabled: Boolean = true) : NetworkServicesPreferences {
        override fun isPriceServiceEnabled(): Boolean = enabled
        override fun setPriceServiceEnabled(enabled: Boolean) {
            this.enabled = enabled
        }
    }

    private class FakeCache(var stored: CachedPrice? = null) : PriceCache {
        var writes = 0
        override fun read(): CachedPrice? = stored
        override fun write(price: Double, fetchedAtMs: Long) {
            writes++
            stored = CachedPrice(price, fetchedAtMs)
        }
    }

    /**
     * Answers per provider; null means a transport failure for that URL.
     *
     * A plain blocking implementation, the only shape Swift can write: [PriceHttp.get] is not
     * `suspend`. [onGet] runs inside the call, before it returns.
     */
    private class FakeHttp(
        private val coingecko: String? = null,
        private val binance: String? = null,
        private val onGet: () -> Unit = {},
    ) : PriceHttp {
        val requested = mutableListOf<String>()
        override fun get(url: String): String {
            requested += url
            onGet()
            val body = when (url) {
                PricePolicy.COINGECKO_URL -> coingecko
                PricePolicy.BINANCE_URL -> binance
                else -> error("unexpected url $url")
            }
            return body ?: throw IllegalStateException("offline: $url")
        }
    }

    private fun service(
        http: FakeHttp,
        cache: FakeCache = FakeCache(),
        prefs: FakePrefs = FakePrefs(),
    ) = PriceService(http, cache, prefs, clock, json, NoopLogger, httpContext = Dispatchers.Unconfined)

    private val coingeckoOk = """{"nervos-network":{"usd":0.0051}}"""
    private val binanceOk = """{"symbol":"CKBUSDT","price":"0.00499000"}"""

    // --- URLs: identical to the pre-refactor Android requests ---

    @Test
    fun providerUrlsAreUnchanged() {
        assertEquals(
            "https://api.coingecko.com/api/v3/simple/price?ids=nervos-network&vs_currencies=usd",
            PricePolicy.COINGECKO_URL,
        )
        assertEquals("https://api.binance.com/api/v3/ticker/price?symbol=CKBUSDT", PricePolicy.BINANCE_URL)
        assertEquals(24L * 60 * 60 * 1000, PricePolicy.MAX_CACHE_AGE_MS)
    }

    // --- Disabled ---

    @Test
    fun disabledMakesNoRequestAndDoesNotReadTheCache() = runTest {
        val http = FakeHttp(coingeckoOk, binanceOk)
        val cache = FakeCache(CachedPrice(0.004, clock.now))
        val result = service(http, cache, FakePrefs(enabled = false)).fetchCkbUsd()

        assertEquals(PriceResult.Disabled, result)
        assertTrue(http.requested.isEmpty())
        assertEquals(0, cache.writes)
    }

    // --- CoinGecko parsing ---

    @Test
    fun coingeckoOkIsLiveAndCached() = runTest {
        val http = FakeHttp(coingecko = coingeckoOk)
        val cache = FakeCache()
        val result = service(http, cache).fetchCkbUsd()

        assertEquals(PriceResult.Live(0.0051, PriceSource.COINGECKO), result)
        assertEquals(listOf(PricePolicy.COINGECKO_URL), http.requested)
        assertEquals(CachedPrice(0.0051, clock.now), cache.stored)
    }

    @Test
    fun coingeckoMissingIdFallsBackToBinance() = runTest {
        val http = FakeHttp(coingecko = """{"bitcoin":{"usd":50000.0}}""", binance = binanceOk)
        val result = service(http).fetchCkbUsd()

        assertEquals(PriceResult.Live(0.00499, PriceSource.BINANCE), result)
        assertEquals(listOf(PricePolicy.COINGECKO_URL, PricePolicy.BINANCE_URL), http.requested)
    }

    @Test
    fun coingeckoEmptyObjectFallsBackToBinance() = runTest {
        val result = service(FakeHttp(coingecko = "{}", binance = binanceOk)).fetchCkbUsd()
        assertEquals(PriceResult.Live(0.00499, PriceSource.BINANCE), result)
    }

    @Test
    fun coingeckoNonNumberFallsBackToBinance() = runTest {
        val result = service(
            FakeHttp(coingecko = """{"nervos-network":{"usd":"cheap"}}""", binance = binanceOk)
        ).fetchCkbUsd()
        assertEquals(PriceResult.Live(0.00499, PriceSource.BINANCE), result)
    }

    @Test
    fun coingeckoErrorPageFallsBackToBinance() = runTest {
        val result = service(
            FakeHttp(coingecko = "<html>429 Too Many Requests</html>", binance = binanceOk)
        ).fetchCkbUsd()
        assertEquals(PriceResult.Live(0.00499, PriceSource.BINANCE), result)
    }

    @Test
    fun coingeckoNegativeOrZeroPriceIsRejected() = runTest {
        for (bad in listOf("-0.005", "0", "0.0")) {
            val cache = FakeCache()
            val result = service(
                FakeHttp(coingecko = """{"nervos-network":{"usd":$bad}}""", binance = binanceOk),
                cache,
            ).fetchCkbUsd()
            assertEquals(PriceResult.Live(0.00499, PriceSource.BINANCE), result, "usd=$bad")
            assertEquals(0.00499, cache.stored?.price, "usd=$bad must not be cached")
        }
    }

    // --- Binance parsing ---

    @Test
    fun binanceMissingPriceIsUnavailable() = runTest {
        val result = service(FakeHttp(binance = """{"symbol":"CKBUSDT"}""")).fetchCkbUsd()
        assertIs<PriceResult.Unavailable>(result)
    }

    @Test
    fun binanceStringNotANumberIsUnavailable() = runTest {
        val result = service(FakeHttp(binance = """{"symbol":"CKBUSDT","price":"abc"}""")).fetchCkbUsd()
        assertIs<PriceResult.Unavailable>(result)
    }

    @Test
    fun binanceNanInfinityAndNegativeAreRejected() = runTest {
        for (bad in listOf("NaN", "Infinity", "-Infinity", "-0.004", "0")) {
            val cache = FakeCache()
            val result = service(
                FakeHttp(binance = """{"symbol":"CKBUSDT","price":"$bad"}"""),
                cache,
            ).fetchCkbUsd()
            assertIs<PriceResult.Unavailable>(result, "price=$bad")
            assertEquals(0, cache.writes, "price=$bad must not be cached")
        }
    }

    // --- Fallback order and failure reporting ---

    @Test
    fun coingeckoWinsWhenBothAnswer() = runTest {
        val http = FakeHttp(coingeckoOk, binanceOk)
        val result = service(http).fetchCkbUsd()

        assertEquals(PriceSource.COINGECKO, (result as PriceResult.Live).source)
        assertEquals(listOf(PricePolicy.COINGECKO_URL), http.requested, "Binance must not be asked")
    }

    @Test
    fun liveBeatsAFreshCache() = runTest {
        val cache = FakeCache(CachedPrice(0.001, clock.now - 1_000))
        val result = service(FakeHttp(binance = binanceOk), cache).fetchCkbUsd()

        assertEquals(PriceResult.Live(0.00499, PriceSource.BINANCE), result)
        assertEquals(CachedPrice(0.00499, clock.now), cache.stored)
    }

    @Test
    fun bothFailWithNoCacheReportsTheCoingeckoFailure() = runTest {
        val http = FakeHttp()
        val result = service(http).fetchCkbUsd()

        val unavailable = assertIs<PriceResult.Unavailable>(result)
        assertTrue(unavailable.cause.message!!.contains("coingecko"), unavailable.cause.message)
        assertEquals(listOf(PricePolicy.COINGECKO_URL, PricePolicy.BINANCE_URL), http.requested)
    }

    // --- Cache freshness ---

    @Test
    fun staleCacheIsServedWhenOffline() = runTest {
        val cache = FakeCache(CachedPrice(0.0042, clock.now - 60 * 60 * 1000))
        val result = service(FakeHttp(), cache).fetchCkbUsd()

        assertEquals(PriceResult.Cached(0.0042, clock.now - 60 * 60 * 1000), result)
        assertEquals(0, cache.writes)
    }

    @Test
    fun cacheExactly24HoursOldIsStillServed() = runTest {
        val fetchedAt = clock.now - PricePolicy.MAX_CACHE_AGE_MS
        val result = service(FakeHttp(), FakeCache(CachedPrice(0.0042, fetchedAt))).fetchCkbUsd()
        assertEquals(PriceResult.Cached(0.0042, fetchedAt), result)
    }

    @Test
    fun cacheOlderThan24HoursIsNotServed() = runTest {
        val fetchedAt = clock.now - PricePolicy.MAX_CACHE_AGE_MS - 1
        val result = service(FakeHttp(), FakeCache(CachedPrice(0.0042, fetchedAt))).fetchCkbUsd()
        assertIs<PriceResult.Unavailable>(result)
    }

    @Test
    fun cacheExpiresAsTheClockMovesPast24Hours() = runTest {
        val cache = FakeCache()
        service(FakeHttp(coingecko = coingeckoOk), cache).fetchCkbUsd()

        clock.advance(PricePolicy.MAX_CACHE_AGE_MS)
        assertIs<PriceResult.Cached>(service(FakeHttp(), cache).fetchCkbUsd())

        clock.advance(1)
        assertIs<PriceResult.Unavailable>(service(FakeHttp(), cache).fetchCkbUsd())
    }

    @Test
    fun cacheWithNoTimestampIsNotServed() = runTest {
        val result = service(FakeHttp(), FakeCache(CachedPrice(0.0042, 0L))).fetchCkbUsd()
        assertIs<PriceResult.Unavailable>(result)
    }

    @Test
    fun cachedUnusablePriceIsNotServed() = runTest {
        for (bad in listOf(-1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val result = service(FakeHttp(), FakeCache(CachedPrice(bad, clock.now))).fetchCkbUsd()
            assertIs<PriceResult.Unavailable>(result, "cached=$bad")
        }
    }

    @Test
    fun cacheWithAFetchTimeInTheFutureIsNotServed() = runTest {
        // The clock was set back after the fetch: a negative age must not count as fresh.
        val result = service(FakeHttp(), FakeCache(CachedPrice(0.0042, clock.now + 1))).fetchCkbUsd()
        assertIs<PriceResult.Unavailable>(result)
    }

    // --- Switched off while a request is slow ---

    @Test
    fun switchedOffDuringAFailingFirstProviderAsksNobodyElse() = runTest {
        val prefs = FakePrefs()
        val http = FakeHttp(binance = binanceOk, onGet = { prefs.enabled = false })
        val cache = FakeCache(CachedPrice(0.004, clock.now))

        val result = service(http, cache, prefs).fetchCkbUsd()

        assertEquals(PriceResult.Disabled, result)
        assertEquals(listOf(PricePolicy.COINGECKO_URL), http.requested)
        assertEquals(0, cache.writes)
    }

    @Test
    fun switchedOffDuringAnAnsweringProviderWritesNothing() = runTest {
        for (http in listOf<(FakePrefs) -> FakeHttp>(
            { prefs -> FakeHttp(coingecko = coingeckoOk, onGet = { prefs.enabled = false }) },
            { prefs ->
                var calls = 0
                FakeHttp(binance = binanceOk, onGet = { if (++calls == 2) prefs.enabled = false })
            },
        )) {
            val prefs = FakePrefs()
            val cache = FakeCache()

            val result = service(http(prefs), cache, prefs).fetchCkbUsd()

            assertEquals(PriceResult.Disabled, result)
            assertEquals(0, cache.writes)
        }
    }

    @Test
    fun switchedOffDuringAFailingFallbackServesNoCachedPrice() = runTest {
        val prefs = FakePrefs()
        var calls = 0
        val http = FakeHttp(onGet = { if (++calls == 2) prefs.enabled = false })
        val cache = FakeCache(CachedPrice(0.004, clock.now))

        val result = service(http, cache, prefs).fetchCkbUsd()

        assertEquals(PriceResult.Disabled, result)
        assertEquals(listOf(PricePolicy.COINGECKO_URL, PricePolicy.BINANCE_URL), http.requested)
        assertEquals(0, cache.writes)
    }

    // --- Cancellation ---

    @Test
    fun cancelledCallerStaysCancelledAfterOneRequest() = runTest {
        lateinit var job: Job
        var thrown: Throwable? = null
        // CoinGecko answers well, but the caller is cancelled while the blocking call runs:
        // the answer is dropped, Binance is not asked, nothing is cached or served.
        val http = FakeHttp(coingecko = coingeckoOk, binance = binanceOk, onGet = { job.cancel() })
        val cache = FakeCache(CachedPrice(0.004, clock.now))
        job = launch(start = CoroutineStart.LAZY) {
            try {
                service(http, cache).fetchCkbUsd()
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        job.join()

        assertIs<CancellationException>(thrown)
        assertTrue(job.isCancelled)
        assertEquals(listOf(PricePolicy.COINGECKO_URL), http.requested)
        assertEquals(0, cache.writes)
    }

    @Test
    fun emptyCacheIsNotServed() = runTest {
        val cache = FakeCache()
        assertIs<PriceResult.Unavailable>(service(FakeHttp(), cache).fetchCkbUsd())
        assertNull(cache.stored)
    }
}

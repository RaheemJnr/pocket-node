package com.rjnr.pocketnode.data.price

import com.rjnr.pocketnode.data.gateway.models.NetworkType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FiatDisplayTest {

    @Test
    fun fiatIsShownOnMainnetWhileTheServiceIsOn() {
        assertTrue(isFiatShown(NetworkType.MAINNET, priceServiceEnabled = true))
    }

    @Test
    fun fiatIsHiddenOnMainnetWhenTheServiceIsOff() {
        assertFalse(isFiatShown(NetworkType.MAINNET, priceServiceEnabled = false))
    }

    @Test
    fun fiatIsNeverShownOnTestnet() {
        assertFalse(isFiatShown(NetworkType.TESTNET, priceServiceEnabled = true))
        assertFalse(isFiatShown(NetworkType.TESTNET, priceServiceEnabled = false))
    }

    @Test
    fun fiatCentsOnMainnetUseTheSharedMath() {
        // 1,000 CKB at $0.005 = $5.00
        assertEquals(500L, fiatCentsFor(NetworkType.MAINNET, 100_000_000_000L, 0.005))
    }

    @Test
    fun fiatCentsAreNullOnTestnetEvenWithAPrice() {
        assertNull(fiatCentsFor(NetworkType.TESTNET, 100_000_000_000L, 0.005))
    }

    @Test
    fun fiatCentsAreNullWithoutAPrice() {
        assertNull(fiatCentsFor(NetworkType.MAINNET, 100_000_000_000L, null))
    }

    @Test
    fun pricesAreFetchedOnlyOnMainnetWhileTheServiceIsOn() {
        assertTrue(PricePolicy.shouldFetch(NetworkType.MAINNET, priceServiceEnabled = true))
        assertFalse(PricePolicy.shouldFetch(NetworkType.MAINNET, priceServiceEnabled = false))
        assertFalse(PricePolicy.shouldFetch(NetworkType.TESTNET, priceServiceEnabled = true))
        assertFalse(PricePolicy.shouldFetch(NetworkType.TESTNET, priceServiceEnabled = false))
    }

    @Test
    fun fiatCentsRejectANegativePrice() {
        assertNull(fiatCentsFor(NetworkType.MAINNET, 100_000_000_000L, -0.005))
    }
}

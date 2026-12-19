package com.rjnr.pocketnode.ui.screens.home

import com.rjnr.pocketnode.data.gateway.models.NetworkType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The balance card's fiat line follows the shared rule: mainnet only, and only while the
 * "Fiat price" service is on. Testnet CKB is never priced at the mainnet rate.
 */
class HomeFiatVisibilityTest {

    @Test
    fun shownOnMainnetWithTheServiceOn() {
        assertTrue(HomeUiState(currentNetwork = NetworkType.MAINNET, isPriceServiceEnabled = true).isFiatShown)
    }

    @Test
    fun hiddenOnMainnetWithTheServiceOff() {
        assertFalse(HomeUiState(currentNetwork = NetworkType.MAINNET, isPriceServiceEnabled = false).isFiatShown)
    }

    @Test
    fun hiddenOnTestnetEvenWithTheServiceOnAndAPrice() {
        val state = HomeUiState(
            currentNetwork = NetworkType.TESTNET,
            isPriceServiceEnabled = true,
            ckbUsdPrice = 0.005,
            fiatCents = 500L,
        )
        assertFalse(state.isFiatShown)
    }
}

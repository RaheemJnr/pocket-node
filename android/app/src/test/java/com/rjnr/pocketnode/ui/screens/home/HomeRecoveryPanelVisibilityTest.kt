package com.rjnr.pocketnode.ui.screens.home

import com.rjnr.pocketnode.data.history.RecoveryHint
import com.rjnr.pocketnode.data.history.RecoveryPresentation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecoveryPanelVisibilityTest {

    private val retained = RecoveryPresentation(transactions = listOf(RecoveryHint("0xabc", "Historical hints, unverified")))

    @Test
    fun `panel hides while the Scan banner is shown`() {
        assertFalse(HomeUiState(recovery = retained, showUpgradeRescanBanner = true).showRecoveryPanel)
    }

    @Test
    fun `panel shows once the Scan banner is gone`() {
        assertTrue(HomeUiState(recovery = retained, showUpgradeRescanBanner = false).showRecoveryPanel)
    }

    @Test
    fun `revalidation panel also waits for the banner`() {
        val revalidating = RecoveryPresentation(isRevalidating = true)
        assertFalse(HomeUiState(recovery = revalidating, showUpgradeRescanBanner = true).showRecoveryPanel)
        assertTrue(HomeUiState(recovery = revalidating).showRecoveryPanel)
    }

    @Test
    fun `nothing retained means no panel`() {
        assertFalse(HomeUiState().showRecoveryPanel)
    }
}

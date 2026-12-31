package com.rjnr.pocketnode.ui.screens.home

import com.rjnr.pocketnode.data.history.RecoveryRecords
import com.rjnr.pocketnode.data.history.RecoveryTransactionRecord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecoveryPanelVisibilityTest {

    private val retained = RecoveryRecords(
        transactions = listOf(RecoveryTransactionRecord("0xabc", null, null, null, null, null)),
    )

    @Test
    fun `panel hides while the Scan banner is shown`() {
        assertFalse(HomeUiState(recovery = retained, showUpgradeRescanBanner = true).showRecoveryPanel)
    }

    @Test
    fun `panel shows once the Scan banner is gone`() {
        assertTrue(HomeUiState(recovery = retained, showUpgradeRescanBanner = false).showRecoveryPanel)
    }

    @Test
    fun `nothing retained means no panel`() {
        assertFalse(HomeUiState().showRecoveryPanel)
    }

    @Test
    fun `panel stays off Home once the user removed it there`() {
        assertFalse(HomeUiState(recovery = retained, olderRecordsHiddenOnHome = true).showRecoveryPanel)
    }

    @Test
    fun `removing the panel from Home does not say the records are gone`() {
        // Home's empty state and Activity read this, not the Home card.
        assertTrue(HomeUiState(recovery = retained, olderRecordsHiddenOnHome = true).recovery.isVisible)
    }
}

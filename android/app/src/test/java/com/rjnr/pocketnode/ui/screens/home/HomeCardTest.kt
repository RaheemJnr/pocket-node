package com.rjnr.pocketnode.ui.screens.home

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The one-time Home card that offers wallet notifications (existing and new users alike). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class HomeCardTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("ckb_wallet_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Security banner done (PIN and backup), nothing else on screen. */
    private val settled = HomeUiState(
        eventNotificationsCardEligible = true, hasPinOrBiometrics = true, hasMnemonicBackup = true,
    )

    private fun eligible(prefs: WalletPreferences) = HomeViewModel.eventNotificationsCardEligible(
        enabled = prefs.isEventNotificationsEnabled(),
        asked = prefs.hasAskedEventNotifications(),
        dismissed = prefs.isEventNotificationsCardDismissed(),
    )

    @Test
    fun shownOnceForExistingUsers() {
        // An upgrade from a build that had no notifications: every flag at its default.
        val prefs = WalletPreferences(context, NoopLogger)
        assertTrue(eligible(prefs))
        assertTrue(settled.showEventNotificationsCard)
    }

    @Test
    fun hiddenWhenEnabled() {
        val prefs = WalletPreferences(context, NoopLogger)
        prefs.setEventNotificationsEnabled(true)
        assertFalse(eligible(prefs))
        assertFalse(settled.copy(eventNotificationsCardEligible = eligible(prefs)).showEventNotificationsCard)
    }

    @Test
    fun dismissIsPermanent() {
        WalletPreferences(context, NoopLogger).dismissEventNotificationsCard()
        // A new instance stands in for the next app start.
        assertFalse(eligible(WalletPreferences(context, NoopLogger)))
    }

    @Test
    fun syncTipNamesATimeOnlyForShortScans() {
        assertFalse(settled.copy(currentSyncMode = SyncMode.NEW_WALLET).syncCoachmarkLongScan)
        assertFalse(settled.copy(currentSyncMode = SyncMode.RECENT).syncCoachmarkLongScan)
        assertTrue(settled.copy(currentSyncMode = SyncMode.FULL_HISTORY).syncCoachmarkLongScan)
        assertTrue(settled.copy(currentSyncMode = SyncMode.CUSTOM).syncCoachmarkLongScan)
    }

    @Test
    fun yieldsToOtherCards() {
        val base = settled
        assertFalse(base.copy(hasPinOrBiometrics = false).showEventNotificationsCard)
        assertFalse(base.copy(hasMnemonicBackup = false).showEventNotificationsCard)
        assertFalse(base.copy(showSyncCoachmark = true).showEventNotificationsCard)
        assertFalse(base.copy(showSyncStallBanner = true).showEventNotificationsCard)
        assertFalse(base.copy(showGapLimitBanner = true).showEventNotificationsCard)
        assertFalse(base.copy(foundFundsAddressCount = 2).showEventNotificationsCard)
        assertFalse(base.copy(showBgSyncStalePill = true).showEventNotificationsCard)
    }

    @Test
    fun hiddenOnceTheQuestionWasAnswered() {
        val prefs = WalletPreferences(context, NoopLogger)
        prefs.markEventNotificationsAsked()
        assertFalse(eligible(prefs))
    }
}

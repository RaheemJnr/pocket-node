package com.rjnr.pocketnode.ui.screens.settings
import com.rjnr.pocketnode.BuildConfig
import androidx.compose.ui.test.junit4.StateRestorationTester
import android.app.Application
import android.content.ComponentName
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.ui.screens.auth.NamedStringsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "w411dp-h1000dp")
class SettingsNavigationTest {
    private val compose = createAndroidComposeRule<NamedStringsActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val context = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, NamedStringsActivity::class.java))
        }
    }).around(compose)
    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
    @Test fun `group navigation keeps sync privacy and help actions reachable`() {
        val calls = mutableListOf<String>()
        compose.setContent {
            SettingsScreenUI(remember { SnackbarHostState() }, { calls += "protection" }, SettingsViewModel.UiState(),
                { calls += "node" }, LocalContext.current, onNavigateToWalletManager = { calls += "wallets" },
                onNavigateToContacts = { calls += "contacts" }, onNavigateToFaq = { calls += "faq" },
                showSyncDialog = { calls += "sync" }, requestNetworkSwitch = { calls += "network" },
                showThemeDialog = { calls += "theme" }, onTogglePriceService = { calls += "price:$it" }, onToggleUpdateService = { calls += "updates:$it" },
                onToggleBackgroundSync = { calls += "background:$it" }, showSyncStrategyDialog = { calls += "strategy" },
                onCheckForUpdate = { calls += "check" },
                onVersionTap = { calls += "version" }, onScanOtherAddresses = { calls += "scan" },
                onExportRestoreHint = { calls += "hint" }, onToggleFasterSync = { calls += "faster:$it" })
        }
        click("security_settings_title"); click("wallet_manager_title"); click("settings_address_book")
        click("settings_sync_network")
        click("settings_sync_options"); click("settings_current_network"); click("settings_sync_strategy_title")
        click("settings_scan_other_addresses"); click("restore_hint_export_title")
        // Faster sync is the first switch, then Background Sync (absent on Play), then Notifications.
        compose.onAllNodes(isToggleable())[0].performScrollTo().performClick()
        if (BuildConfig.BG_FGS_ENABLED) compose.onAllNodes(isToggleable())[1].performScrollTo().performClick()
        else compose.onNodeWithText("settings_background_sync").assertDoesNotExist()
        compose.onNodeWithText("event_notifications_switch").performScrollTo().assertExists()
        click("settings_node_status_logs")
        compose.onNodeWithContentDescription("common_back_cd").performClick()
        click("settings_privacy_services")
        compose.onNodeWithText("settings_these_services_see_your_ip").assertExists()
        compose.onNodeWithText("settings_fiat_price").assertExists()
        compose.onNodeWithText("settings_update_checks").assertExists()
        compose.onAllNodes(isToggleable())[0].performScrollTo().performClick()
        compose.onAllNodes(isToggleable())[1].performScrollTo().performClick()
        compose.onNodeWithContentDescription("common_back_cd").performClick()
        click("settings_appearance")
        click("settings_help_about"); click("settings_help_faq"); click("settings_version")
        compose.onNodeWithText("settings_open_source").performScrollTo().assertExists()
        compose.onNodeWithText("settings_privacy_policy").performScrollTo().assertExists()
        if (BuildConfig.UPDATER_ENABLED) click("settings_check_for_updates")
        else compose.onNodeWithText("settings_check_for_updates").assertDoesNotExist()
        val expected = mutableListOf("protection", "wallets", "contacts", "sync", "network", "strategy", "scan", "hint", "faster:true")
        if (BuildConfig.BG_FGS_ENABLED) expected += "background:false"
        expected += listOf("node", "price:false", "updates:false", "theme", "faq", "version")
        if (BuildConfig.UPDATER_ENABLED) expected += "check"
        compose.runOnIdle { assertEquals(expected, calls) }
    }
    @Test fun `nested settings restores its destination and system Back returns to groups`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            SettingsScreenUI(remember { SnackbarHostState() }, {}, SettingsViewModel.UiState(), {}, LocalContext.current,
                showSyncDialog = {}, requestNetworkSwitch = {}, showThemeDialog = {})
        }
        click("settings_privacy_services")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("settings_these_services_see_your_ip").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("wallet_manager_title").assertExists()
        compose.onNodeWithText("settings_these_services_see_your_ip").assertDoesNotExist()
    }

}

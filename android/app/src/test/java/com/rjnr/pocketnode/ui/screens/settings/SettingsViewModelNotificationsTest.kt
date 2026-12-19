package com.rjnr.pocketnode.ui.screens.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.BuildConfig
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.update.UpdateRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.events.EventNotifier
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.util.UiMessage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Settings "Wallet notifications" switch: nothing is saved before the permission answer, a
 * denial leaves it off, turning it on never starts Background Sync, turning it off clears what is
 * shown, and a system-level block is reported so the row can open Android settings.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SettingsViewModelNotificationsTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var walletPrefs: WalletPreferences
    private lateinit var repository: GatewayRepository
    private lateinit var notifier: EventNotifier

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("ckb_wallet_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        walletPrefs = WalletPreferences(context, NoopLogger)
        walletPrefs.setUpdateServiceEnabled(false)
        repository = mockk(relaxed = true)
        notifier = mockk(relaxed = true)
        every { notifier.needsPostPermission() } returns false
        every { notifier.systemBlock() } returns EventNotifier.SystemBlock.NONE
        every { repository.network } returns MutableStateFlow(NetworkType.MAINNET).asStateFlow()
        every { repository.walletInfo } returns MutableStateFlow(null).asStateFlow()
        every { repository.syncProgress } returns MutableStateFlow(SyncProgress()).asStateFlow()
        every { repository.currentNetwork } returns NetworkType.MAINNET
        every { repository.getCurrentAddress() } returns null
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun newViewModel(): SettingsViewModel {
        val walletRepository = mockk<WalletRepository>(relaxed = true)
        every { walletRepository.getActiveWallet() } returns flowOf(null)
        return SettingsViewModel(
            repository = repository,
            walletPrefs = walletPrefs,
            pinManager = mockk(relaxed = true),
            walletRepository = walletRepository,
            updateRepository = UpdateRepository(
                HttpClient(MockEngine {
                    respond(
                        content = """{"tag_name":"v${BuildConfig.VERSION_NAME}","html_url":"https://example.com","body":"","assets":[]}""",
                        status = HttpStatusCode.OK,
                    )
                }),
                Json { ignoreUnknownKeys = true },
                NoopLogger,
                walletPrefs,
            ),
            seedPhraseAuthorizer = mockk(relaxed = true),
            keyMaterialDao = mockk(relaxed = true),
            restoreHintExporter = mockk(relaxed = true),
            eventNotifier = notifier,
        )
    }

    @Test
    fun deniedPermissionLeavesOff() = runTest(testDispatcher) {
        every { notifier.needsPostPermission() } returns true
        walletPrefs.markEventNotificationsAsked() // a second ask: the system may now refuse for good
        val vm = newViewModel()
        runCurrent()

        assertTrue("the screen must ask for permission first", vm.onEventNotificationsSwitch(true))
        assertFalse("nothing is saved before the answer", walletPrefs.isEventNotificationsEnabled())

        vm.onEventNotificationsPermissionResult(granted = false, canAskAgain = false)

        assertFalse(walletPrefs.isEventNotificationsEnabled())
        assertFalse(vm.uiState.value.eventNotificationsEnabled)
        assertEquals(EventNotifier.SystemBlock.APP_OFF, vm.uiState.value.eventNotificationsSystemBlock)
        assertEquals(
            UiMessage.Resource(R.string.event_notifications_denied),
            vm.uiState.value.error,
        )
    }

    @Test
    fun aDismissedFirstDialogIsNotAPermanentDenial() = runTest(testDispatcher) {
        every { notifier.needsPostPermission() } returns true
        val vm = newViewModel()
        runCurrent()

        assertTrue(vm.onEventNotificationsSwitch(true))
        // Back or outside tap on the very first dialog reads as "denied, cannot ask again".
        vm.onEventNotificationsPermissionResult(granted = false, canAskAgain = false)

        assertFalse(walletPrefs.isEventNotificationsEnabled())
        assertEquals(EventNotifier.SystemBlock.NONE, vm.uiState.value.eventNotificationsSystemBlock)
    }

    @Test
    fun aDenialThatCanBeAskedAgainKeepsTheRowHidden() = runTest(testDispatcher) {
        every { notifier.needsPostPermission() } returns true
        walletPrefs.markEventNotificationsAsked()
        val vm = newViewModel()
        runCurrent()

        vm.onEventNotificationsPermissionResult(granted = false, canAskAgain = true)

        assertFalse(walletPrefs.isEventNotificationsEnabled())
        assertEquals(EventNotifier.SystemBlock.NONE, vm.uiState.value.eventNotificationsSystemBlock)
    }

    @Test
    fun blockedBySystemTheSwitchKeepsTheSavedChoiceAndTappingOffWritesIt() = runTest(testDispatcher) {
        walletPrefs.setEventNotificationsEnabled(true)
        every { notifier.systemBlock() } returns EventNotifier.SystemBlock.APP_OFF
        val vm = newViewModel()
        runCurrent()

        // The screen renders eventNotificationsEnabled as the switch: still on, with the row beneath.
        assertTrue(vm.uiState.value.eventNotificationsEnabled)
        assertEquals(EventNotifier.SystemBlock.APP_OFF, vm.uiState.value.eventNotificationsSystemBlock)

        // A denial in this state writes nothing and does not flip the shown choice.
        vm.onEventNotificationsPermissionResult(granted = false, canAskAgain = true)
        assertTrue(walletPrefs.isEventNotificationsEnabled())
        assertTrue(vm.uiState.value.eventNotificationsEnabled)

        // Tapping the on switch is an "off" request, and it is written.
        assertFalse(vm.onEventNotificationsSwitch(false))
        assertFalse(walletPrefs.isEventNotificationsEnabled())
        assertFalse(vm.uiState.value.eventNotificationsEnabled)
    }

    @Test
    fun grantedPermissionTurnsOnAndMarksAsked() = runTest(testDispatcher) {
        every { notifier.needsPostPermission() } returns true
        val vm = newViewModel()
        runCurrent()

        assertTrue(vm.onEventNotificationsSwitch(true))
        vm.onEventNotificationsPermissionResult(granted = true, canAskAgain = true)

        assertTrue(walletPrefs.isEventNotificationsEnabled())
        assertTrue(walletPrefs.hasAskedEventNotifications())
        assertTrue(vm.uiState.value.eventNotificationsEnabled)
    }

    @Test
    fun enablingSchedulesNothingOnFgsBuildWhenBgSyncOff() = runTest(testDispatcher) {
        walletPrefs.setBackgroundSyncEnabled(false)
        val vm = newViewModel()
        runCurrent()

        assertFalse("no permission request needed here", vm.onEventNotificationsSwitch(true))

        assertTrue(vm.uiState.value.eventNotificationsEnabled)
        assertFalse("Background Sync stays as the user left it", vm.uiState.value.isBackgroundSyncEnabled)
        assertFalse(walletPrefs.isBackgroundSyncEnabled())
        verify(exactly = 0) { repository.startBackgroundSync() }
        verify(exactly = 0) { repository.stopBackgroundSync() }
    }

    @Test
    fun disablingCancelsShownNotifications() = runTest(testDispatcher) {
        val vm = newViewModel()
        runCurrent()
        vm.onEventNotificationsSwitch(true)
        assertTrue(walletPrefs.isEventNotificationsEnabled())

        assertFalse(vm.onEventNotificationsSwitch(false))

        assertFalse(walletPrefs.isEventNotificationsEnabled())
        assertFalse(vm.uiState.value.eventNotificationsEnabled)
        verify(exactly = 1) { notifier.cancelAll() }
    }

    @Test
    fun systemOffShowsOpenSettings() = runTest(testDispatcher) {
        walletPrefs.setEventNotificationsEnabled(true)
        every { notifier.systemBlock() } returns EventNotifier.SystemBlock.CHANNEL_OFF
        val vm = newViewModel()
        runCurrent()

        assertEquals(EventNotifier.SystemBlock.CHANNEL_OFF, vm.uiState.value.eventNotificationsSystemBlock)

        every { notifier.systemBlock() } returns EventNotifier.SystemBlock.APP_OFF
        vm.refreshEventNotifications()
        assertEquals(EventNotifier.SystemBlock.APP_OFF, vm.uiState.value.eventNotificationsSystemBlock)

        // Back from Android settings with everything allowed again.
        every { notifier.systemBlock() } returns EventNotifier.SystemBlock.NONE
        vm.refreshEventNotifications()
        assertEquals(EventNotifier.SystemBlock.NONE, vm.uiState.value.eventNotificationsSystemBlock)
    }
}

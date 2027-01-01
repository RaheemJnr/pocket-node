package com.rjnr.pocketnode.ui.screens.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.data.wallet.WalletRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The "Faster sync" switch: on needs a confirmation, off is immediate. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SettingsViewModelFasterSyncTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var context: Context
    private lateinit var walletPrefs: WalletPreferences
    private lateinit var repository: GatewayRepository
    private lateinit var walletRepository: WalletRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("ckb_wallet_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        walletPrefs = WalletPreferences(context, NoopLogger)

        repository = mockk(relaxed = true)
        walletRepository = mockk(relaxed = true)

        every { repository.network } returns MutableStateFlow(NetworkType.MAINNET).asStateFlow()
        every { repository.walletInfo } returns MutableStateFlow(null).asStateFlow()
        every { repository.syncProgress } returns MutableStateFlow(SyncProgress()).asStateFlow()
        every { repository.currentNetwork } returns NetworkType.MAINNET
        every { repository.getCurrentAddress() } returns null
        every { walletRepository.getActiveWallet() } returns flowOf(null)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newViewModel() = SettingsViewModel(
        repository = repository,
        walletPrefs = walletPrefs,
        pinManager = mockk(relaxed = true),
        walletRepository = walletRepository,
        // The launch-time update check stays in flight; these tests are not about it.
        updateRepository = mockk {
            coEvery { checkForUpdate(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        },
        seedPhraseAuthorizer = mockk(relaxed = true),
        keyMaterialDao = mockk(relaxed = true),
        restoreHintExporter = mockk(relaxed = true),
        eventNotifier = mockk(relaxed = true),
    )

    @Test
    fun `turning on only asks, nothing is saved or applied until confirmed`() = runTest(testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()

        viewModel.onFasterSyncSwitch(true)
        runCurrent()

        assertTrue(viewModel.uiState.value.showFasterSyncDialog)
        assertFalse(viewModel.uiState.value.isFasterSyncEnabled)
        assertFalse(walletPrefs.isFasterSyncEnabled())
        coVerify(exactly = 0) { repository.applyScanSpeed() }

        viewModel.confirmFasterSync()
        runCurrent()

        assertFalse(viewModel.uiState.value.showFasterSyncDialog)
        assertTrue(viewModel.uiState.value.isFasterSyncEnabled)
        assertTrue(walletPrefs.isFasterSyncEnabled())
        coVerify(exactly = 1) { repository.applyScanSpeed() }
    }

    @Test
    fun `cancel leaves it off`() = runTest(testDispatcher) {
        val viewModel = newViewModel()
        runCurrent()

        viewModel.onFasterSyncSwitch(true)
        viewModel.cancelFasterSync()
        runCurrent()

        assertFalse(viewModel.uiState.value.showFasterSyncDialog)
        assertFalse(viewModel.uiState.value.isFasterSyncEnabled)
        assertFalse(walletPrefs.isFasterSyncEnabled())
        coVerify(exactly = 0) { repository.applyScanSpeed() }
    }

    @Test
    fun `turning off saves and applies at once`() = runTest(testDispatcher) {
        walletPrefs.setFasterSyncEnabled(true)
        val viewModel = newViewModel()
        runCurrent()

        viewModel.onFasterSyncSwitch(false)
        runCurrent()

        assertFalse(viewModel.uiState.value.showFasterSyncDialog)
        assertFalse(viewModel.uiState.value.isFasterSyncEnabled)
        assertFalse(walletPrefs.isFasterSyncEnabled())
        coVerify(exactly = 1) { repository.applyScanSpeed() }
    }

    @Test
    fun `the saved choice is restored`() = runTest(testDispatcher) {
        walletPrefs.setFasterSyncEnabled(true)
        walletPrefs = WalletPreferences(context, NoopLogger)

        val viewModel = newViewModel()
        runCurrent()

        assertTrue(viewModel.uiState.value.isFasterSyncEnabled)
    }
}

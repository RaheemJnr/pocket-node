package com.rjnr.pocketnode.ui.screens.settings

import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.ui.util.UiMessageText
import androidx.lifecycle.SavedStateHandle
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.data.crypto.KeyBackupManager
import com.rjnr.pocketnode.data.wallet.KeyManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

/**
 * Tests for [SecuritySettingsViewModel.applyAuthBeforeSend] PIN-gate
 * routing introduced by #292. The toggle no longer applies immediately
 * from the Switch; both ENABLE and DISABLE route through
 * [PinEntryScreen] via [SecuritySettingsViewModel.setPendingAction] +
 * [SecuritySettingsViewModel.executePendingAction].
 *
 * The Switch handler stages the pending action and navigates to PIN
 * verification; only after the user enters the correct PIN does the
 * navigation chain call [SecuritySettingsViewModel.executePendingAction]
 * which invokes the real `applyAuthBeforeSend(enabled)` setter.
 *
 * Pre-#292 a local attacker with a brief unlocked-session window could
 * flip the Switch off and immediately send a transaction without re-auth.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SecuritySettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var savedStateHandle: SavedStateHandle
    private lateinit var authManager: AuthManager
    private lateinit var pinManager: PinManager
    private lateinit var keyBackupManager: KeyBackupManager
    private lateinit var keyManager: KeyManager
    private lateinit var walletDao: WalletDao

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        savedStateHandle = SavedStateHandle()
        authManager = mockk(relaxed = true)
        pinManager = mockk(relaxed = true)
        keyBackupManager = mockk(relaxed = true)
        keyManager = mockk(relaxed = true)
        walletDao = mockk(relaxed = true)

        every { authManager.hasSessionPin() } returns true
        every { authManager.isBiometricAvailable() } returns AuthManager.BiometricStatus.AVAILABLE
        every { authManager.isBiometricEnabled() } returns false
        every { authManager.isAuthBeforeSendEnabled() } returns false
        every { pinManager.hasPin() } returns true
        coEvery { walletDao.count() } returns 0
        every { keyBackupManager.hasAnyBackups() } returns false
    }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    private fun newViewModel(vault: SecurityVaultOperations = mockk(relaxed = true)) = SecuritySettingsViewModel(
        savedStateHandle = savedStateHandle,
        authManager = authManager,
        pinManager = pinManager,
        keyBackupManager = keyBackupManager,
        walletDao = walletDao,
        unlockPreference = mockk(relaxed = true),
        vaultOperations = vault,
    )

    @Test
    fun `setPendingAction does not apply auth-before-send until executePendingAction runs`() = runTest {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.setPendingAction(PendingSecurityAction.ENABLE_AUTH_BEFORE_SEND)
        advanceUntilIdle()

        // Pending action staged in SavedStateHandle. The Switch's onCheckedChange
        // staged it and then navigated to PinEntryScreen. The setter MUST NOT
        // fire yet. the user hasn't verified PIN.
        verify(exactly = 0) { authManager.setAuthBeforeSendEnabled(any()) }
        assertEquals(false, vm.uiState.value.isAuthBeforeSendEnabled)
    }

    @Test
    fun `executePendingAction ENABLE_AUTH_BEFORE_SEND applies and updates UI state`() = runTest {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.setPendingAction(PendingSecurityAction.ENABLE_AUTH_BEFORE_SEND)
        vm.executePendingAction()
        advanceUntilIdle()

        verify(exactly = 1) { authManager.setAuthBeforeSendEnabled(true) }
        assertEquals(true, vm.uiState.value.isAuthBeforeSendEnabled)
    }

    @Test
    fun `executePendingAction DISABLE_AUTH_BEFORE_SEND applies and updates UI state`() = runTest {
        // Pre-condition: auth-before-send already on.
        every { authManager.isAuthBeforeSendEnabled() } returns true
        val vm = newViewModel()
        advanceUntilIdle()

        vm.setPendingAction(PendingSecurityAction.DISABLE_AUTH_BEFORE_SEND)
        vm.executePendingAction()
        advanceUntilIdle()

        verify(exactly = 1) { authManager.setAuthBeforeSendEnabled(false) }
        assertEquals(false, vm.uiState.value.isAuthBeforeSendEnabled)
    }

    @Test
    fun `executePendingAction without setPendingAction is a no-op`() = runTest {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.executePendingAction()
        advanceUntilIdle()

        verify(exactly = 0) { authManager.setAuthBeforeSendEnabled(any()) }
    }

    @Test
    fun `executePendingAction ENABLE without PIN surfaces error and does not apply`() = runTest {
        // Defensive: if the Switch wiring drifts and ENABLE is staged without a PIN,
        // applyAuthBeforeSend must refuse rather than enable a gate that requires
        // PIN verification to operate.
        every { pinManager.hasPin() } returns false
        val vm = newViewModel()
        advanceUntilIdle()

        vm.setPendingAction(PendingSecurityAction.ENABLE_AUTH_BEFORE_SEND)
        vm.executePendingAction()
        advanceUntilIdle()

        verify(exactly = 0) { authManager.setAuthBeforeSendEnabled(any()) }
        assertEquals(false, vm.uiState.value.isAuthBeforeSendEnabled)
        assertNotNull(vm.uiState.value.error)
    }
    @Test
    fun `partial reset exposes per wallet outcomes and never reports inaccessible wallet updated`() = runTest {
        val operations = mockk<SecurityVaultOperations>(relaxed = true)
        coEvery { operations.reset(any(), any()) } returns VaultSettingsResult(UiMessage.Raw("Partial reset"), listOf(
            WalletSecurityStatus("a", "Savings", UiMessage.Raw("Passphrase updated")),
            WalletSecurityStatus("b", "Other", UiMessage.Raw("Not reset. previous protection preserved; recovery required"))))
        val vm = newViewModel(operations); advanceUntilIdle()
        vm.resetPassphrase(mockk()); advanceUntilIdle()
        assertEquals(false, vm.uiState.value.vaultBusy)
        assertEquals(UiMessage.Raw("Partial reset"), vm.uiState.value.vaultMessage)
        assertEquals("b", vm.uiState.value.vaultWallets.single { UiMessageText.resolve(it.message!!).startsWith("Not reset") }.walletId)
    }
    @Test
    fun `cancelling pending reset returns settings to idle without another authentication route`() = runTest {
        val operations = mockk<SecurityVaultOperations>(relaxed = true)
        coEvery { operations.reset(any(), any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val vm = newViewModel(operations); advanceUntilIdle()
        vm.resetPassphrase(mockk()); runCurrent()
        assertEquals(true, vm.uiState.value.vaultBusy)
        vm.cancelVaultOperation(); advanceUntilIdle()
        assertEquals(false, vm.uiState.value.vaultBusy)
        org.junit.Assert.assertTrue(vm.uiState.value.vaultMessage!!.let { UiMessageText.resolve(it) }.contains("Cancelled"))
        coVerify(exactly = 0) { operations.change(any()) }
        coVerify(exactly = 0) { operations.enroll(any(), any(), any()) }
    }

    @Test fun `restored pending security action cannot change settings without a live PIN session`() = runTest {
        every { authManager.hasSessionPin() } returns false
        val vm = newViewModel()
        advanceUntilIdle()
        vm.setPendingAction(PendingSecurityAction.ENABLE_AUTH_BEFORE_SEND)
        vm.executePendingAction()
        advanceUntilIdle()
        assertEquals(false, vm.uiState.value.isAuthBeforeSendEnabled)
        verify(exactly = 0) { authManager.setAuthBeforeSendEnabled(any()) }
    }

    @Test fun `biometric warning cannot apply after the credential session is cleared`() = runTest {
        coEvery { walletDao.count() } returns 1
        val vm = newViewModel()
        advanceUntilIdle()
        vm.setPendingAction(PendingSecurityAction.ENABLE_BIOMETRIC)
        vm.executePendingAction()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.biometricEnrollmentWarning)
        every { authManager.hasSessionPin() } returns false
        vm.confirmBiometricEnrollmentWarning()
        assertEquals(false, vm.uiState.value.isBiometricEnabled)
        verify(exactly = 0) { authManager.setBiometricEnabled(any()) }
    }

    @Test fun `all restored sensitive actions fail closed without a live PIN session`() = runTest {
        every { authManager.hasSessionPin() } returns false
        for (action in PendingSecurityAction.entries) {
            val vm = newViewModel()
            advanceUntilIdle()
            vm.setPendingAction(action)
            vm.executePendingAction()
            advanceUntilIdle()
        }
        verify(exactly = 0) { pinManager.removePin(any()) }
        verify(exactly = 0) { authManager.setBiometricEnabled(any()) }
        verify(exactly = 0) { authManager.setAuthBeforeSendEnabled(any()) }
    }

}

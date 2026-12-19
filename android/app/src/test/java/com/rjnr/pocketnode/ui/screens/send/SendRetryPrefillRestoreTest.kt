package com.rjnr.pocketnode.ui.screens.send

import android.app.Application
import android.content.ComponentName
import android.content.Context
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.locale.AmountLocaleSource
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.data.contacts.ContactRepository
import com.rjnr.pocketnode.data.database.dao.KeyMaterialDao
import com.rjnr.pocketnode.data.diagnostics.ErrorJournal
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.models.BalanceResponse
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.WalletKeyReader
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.screens.auth.NamedStringsActivity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The retry-failed-send prefill is applied once per Send entry. The ViewModel outlives an
 * Activity recreation (rotation, locale or theme change) and the screen asks again; the
 * user's later edits must survive that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "en-rUS-w411dp-h1000dp")
class SendRetryPrefillRestoreTest {

    private val compose = createAndroidComposeRule<NamedStringsActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val context = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(context.packageManager)
                .addActivityIfNotPresent(ComponentName(context, NamedStringsActivity::class.java))
        }
    }).around(compose)

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val senderAddress = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(
        Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "aa".repeat(20)), NetworkType.TESTNET)
    private val retryRecipient = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(
        Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "bb".repeat(20)), NetworkType.TESTNET)
    private val editedRecipient = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(
        Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "cc".repeat(20)), NetworkType.TESTNET)

    private fun newViewModel(): SendViewModel {
        val repository = mockk<GatewayRepository>(relaxed = true)
        every { repository.balance } returns MutableStateFlow(
            BalanceResponse(senderAddress, "0x${(1_000_00000000L).toString(16)}", "1000", "0x1"))
        every { repository.network } returns MutableStateFlow(NetworkType.TESTNET)
        every { repository.walletInfo } returns MutableStateFlow(null)
        every { repository.cellCountReadiness } returns MutableStateFlow(null)
        every { repository.currentNetwork } returns NetworkType.TESTNET
        every { repository.getCurrentAddress() } returns senderAddress
        val transactionBuilder = mockk<TransactionBuilder>(relaxed = true)
        every { transactionBuilder.estimateTransferFeeForDraft(any(), any(), any(), any()) } returns 1_000L
        val walletRepository = mockk<WalletRepository>(relaxed = true)
        every { walletRepository.walletsFlow } returns MutableStateFlow(emptyList())
        every { walletRepository.activeWalletIdSnapshot() } returns "w1"
        val contacts = mockk<ContactRepository>(relaxed = true)
        coEvery { contacts.getByAddress(any()) } returns null
        coEvery { contacts.search(any()) } returns emptyList()
        val uiPreferences = mockk<com.rjnr.pocketnode.core.prefs.UiPreferences>(relaxed = true)
        every { uiPreferences.isBulkSendUnlocked() } returns false
        return SendViewModel(
            repository = repository,
            keyManager = mockk<KeyManager>(relaxed = true),
            transactionBuilder = transactionBuilder,
            authManager = mockk<AuthManager>(relaxed = true),
            pinManager = mockk<PinManager>(relaxed = true),
            walletRepository = walletRepository,
            walletKeyReader = mockk<WalletKeyReader>(relaxed = true),
            keyMaterialDao = mockk<KeyMaterialDao>(relaxed = true),
            contactRepository = contacts,
            errorJournal = mockk<ErrorJournal>(relaxed = true),
            uiPreferences = uiPreferences,
            amountLocaleSource = AmountLocaleSource(context, NoopLogger),
            logger = NoopLogger,
            bulkQuarantineStore = com.rjnr.pocketnode.data.transaction.BulkSendQuarantineStore(context),
        )
    }

    @Test
    fun `recreation keeps the user's edits made after the retry prefill`() {
        val vm = newViewModel()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            SendScreen(
                onNavigateBack = {},
                prefillRecipient = retryRecipient,
                prefillAmountShannons = 100_00000000L,
                viewModel = vm,
            )
        }
        compose.waitForIdle()
        assertEquals("100", vm.uiState.value.amountCkb)
        assertEquals(retryRecipient, vm.uiState.value.recipientAddress)

        compose.runOnIdle {
            vm.updateRecipient(editedRecipient)
            vm.updateAmount("70")
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals("70", vm.uiState.value.amountCkb)
        assertEquals(editedRecipient, vm.uiState.value.recipientAddress)
    }
}

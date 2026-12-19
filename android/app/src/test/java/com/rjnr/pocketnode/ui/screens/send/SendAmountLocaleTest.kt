package com.rjnr.pocketnode.ui.screens.send

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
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
import com.rjnr.pocketnode.data.gateway.models.Cell
import com.rjnr.pocketnode.data.gateway.models.CellsResponse
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.transaction.RecipientOutput
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.transaction.TransferPlan
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.WalletKeyReader
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.util.UiMessageText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * The Send amount is typed in the device locale's decimal separator and never
 * guessed. The source is built from the Robolectric configuration, so `qualifiers`
 * drives the whole chain (DecimalFormatSymbols -> AmountLocale -> parse and Max).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "es-rES")
@OptIn(ExperimentalCoroutinesApi::class)
class SendAmountLocaleTest {

    private val testDispatcher = StandardTestDispatcher()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var repository: GatewayRepository
    private lateinit var transactionBuilder: TransactionBuilder
    private lateinit var source: AmountLocaleSource

    private val senderAddress = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(
        Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "aa".repeat(20)), NetworkType.TESTNET)
    private val recipient = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(
        Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "bb".repeat(20)), NetworkType.TESTNET)

    private val networkFlow = MutableStateFlow(NetworkType.TESTNET)

    /** Large enough that every prefill and Max below is affordable. */
    private val balanceShannons = 100_000_000_00000000L

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        repository = mockk(relaxed = true)
        every { repository.balance } returns MutableStateFlow(
            BalanceResponse(senderAddress, "0x${balanceShannons.toString(16)}", "100000000", "0x1"))
        every { repository.balanceIsLive } returns MutableStateFlow(true)
        every { repository.network } returns networkFlow
        every { repository.walletInfo } returns MutableStateFlow(null)
        every { repository.cellCountReadiness } returns MutableStateFlow(null)
        every { repository.currentNetwork } returns NetworkType.TESTNET
        every { repository.getCurrentAddress() } returns senderAddress
        // Suspending first: MockK cannot return the inline Result from a non-suspending answer.
        coEvery { repository.getCells() } coAnswers { kotlinx.coroutines.yield(); Result.success(CellsResponse(emptyList(), null)) }
        coEvery { repository.previewTransfer(any(), any()) } answers {
            val amount = arg<List<RecipientOutput>>(1).sumOf { it.amountShannons }
            TransferPlan(
                selectedCells = listOf(
                    Cell(OutPoint("0x" + "ab".repeat(32), "0x0"), "0x${balanceShannons.toString(16)}", "0x100",
                        Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "aa".repeat(20)), data = "0x"),
                ),
                totalInput = balanceShannons,
                totalRecipientAmount = amount,
                feeShannons = 1_000L,
                changeShannons = balanceShannons - amount - 1_000L,
            )
        }
        transactionBuilder = mockk(relaxed = true)
        every { transactionBuilder.estimateTransferFeeForDraft(any(), any(), any(), any()) } returns 1_000L
        source = AmountLocaleSource(context, NoopLogger)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newViewModel(): SendViewModel {
        val authManager = mockk<AuthManager>(relaxed = true)
        every { authManager.isAuthBeforeSendEnabled() } returns false
        val walletRepository = mockk<WalletRepository>(relaxed = true)
        every { walletRepository.walletsFlow } returns MutableStateFlow(emptyList())
        every { walletRepository.activeWalletIdSnapshot() } returns "w1"
        val contacts = mockk<ContactRepository>(relaxed = true)
        coEvery { contacts.getByAddress(any()) } returns null
        val uiPreferences = mockk<com.rjnr.pocketnode.core.prefs.UiPreferences>(relaxed = true)
        every { uiPreferences.isBulkSendUnlocked() } returns false
        return SendViewModel(
            repository = repository,
            keyManager = mockk<KeyManager>(relaxed = true),
            transactionBuilder = transactionBuilder,
            authManager = authManager,
            pinManager = mockk<PinManager>(relaxed = true),
            walletRepository = walletRepository,
            walletKeyReader = mockk<WalletKeyReader>(relaxed = true),
            keyMaterialDao = mockk<KeyMaterialDao>(relaxed = true),
            contactRepository = contacts,
            errorJournal = mockk<ErrorJournal>(relaxed = true),
            uiPreferences = uiPreferences,
            amountLocaleSource = source,
            logger = NoopLogger,
            bulkQuarantineStore = com.rjnr.pocketnode.data.transaction.BulkSendQuarantineStore(context),
        )
    }

    /** Types [amount] for [recipient], opens the review and returns the shannons handed to the builder. */
    private fun TestScope.reviewedShannons(vm: SendViewModel, amount: String): Long {
        vm.updateRecipient(recipient)
        vm.updateAmount(amount)
        vm.sendTransaction(); advanceUntilIdle()
        val review = vm.uiState.value.reviewRequest
        assertNotNull("review for $amount (error ${vm.uiState.value.error})", review)
        return review!!.transfers.single().recipients.single().amountShannons
    }

    private fun inputErrorText(vm: SendViewModel): String? =
        vm.uiState.value.amountInputError?.let { UiMessageText.resolve(it) }

    // -- es-ES --

    @Test
    fun `es - Max writes the comma separator`() = runTest(testDispatcher) {
        coEvery { repository.maxSendable(any(), any()) } returns 123_450_000_000L
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateRecipient(recipient)
        vm.setMaxAmount(); advanceUntilIdle()
        assertEquals("error ${vm.uiState.value.error}", "1234,5", vm.uiState.value.amountCkb)
        assertEquals(123_450_000_000L, reviewedShannons(vm, vm.uiState.value.amountCkb))
    }

    @Test
    fun `es - comma decimal is accepted and the builder gets the parsed shannons`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount("1,5")
        assertEquals("1,5", vm.uiState.value.amountCkb)
        assertNull(vm.uiState.value.amountInputError)
        assertEquals(10_050_000_000L, reviewedShannons(vm, "100,5"))
        coVerify { repository.previewTransfer(senderAddress, listOf(RecipientOutput(recipient, 10_050_000_000L))) }
    }

    @Test
    fun `es - dot is refused with the copy and the field keeps the previous text`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount("61")
        vm.updateAmount("1.5")
        assertEquals("61", vm.uiState.value.amountCkb)
        // "." is es-ES grouping, so the parser names it as a thousands separator.
        assertEquals("Type the amount without thousands separators or spaces. Use , for decimals.", inputErrorText(vm))
        vm.updateAmount("1.000")
        assertEquals("61", vm.uiState.value.amountCkb)
        assertNotNull(vm.uiState.value.amountInputError)
        // The next accepted edit clears the message.
        vm.updateAmount("61,")
        assertEquals("61,", vm.uiState.value.amountCkb)
        assertNull(vm.uiState.value.amountInputError)
    }

    @Test
    fun `es - full-width digits are accepted and kept as typed`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        val typed = "１２３，５"
        assertEquals(12_350_000_000L, reviewedShannons(vm, typed))
        assertEquals(typed, vm.uiState.value.amountCkb)
    }

    @Test
    fun `es - retry prefill above 2^53 shannons is exact`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.prefillAmount(9_007_199_254_740_993L)
        assertEquals("90071992,54740993", vm.uiState.value.amountCkb)
        vm.updateRecipient(recipient)
        vm.sendTransaction(); advanceUntilIdle()
        assertEquals(9_007_199_254_740_993L, vm.uiState.value.reviewRequest!!.transfers.single().amountShannons)
    }

    @Test
    fun `es - a locale change re-renders the draft with the same value`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount("100,5")
        source.onConfigurationChanged(configFor("en-US")); advanceUntilIdle()
        assertEquals("100.5", vm.uiState.value.amountCkb)
        assertEquals(10_050_000_000L, reviewedShannons(vm, vm.uiState.value.amountCkb))
        // After the switch, the comma is the wrong separator.
        vm.updateAmount("1,5")
        assertEquals("100.5", vm.uiState.value.amountCkb)
        assertNotNull(vm.uiState.value.amountInputError)
    }

    @Test
    fun `es - the refused-edit message clears on a mode switch, a network change and a Max failure`() = runTest(testDispatcher) {
        coEvery { repository.maxSendable(any(), any()) } throws IllegalStateException("no spendable cells")
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount("61")

        vm.updateAmount("1.5"); assertNotNull(vm.uiState.value.amountInputError)
        vm.updateSendMode(SendMode.BULK)
        assertNull("mode switch", vm.uiState.value.amountInputError)
        vm.updateSendMode(SendMode.SINGLE)

        vm.updateAmount("1.5"); assertNotNull(vm.uiState.value.amountInputError)
        networkFlow.value = NetworkType.MAINNET; advanceUntilIdle()
        assertNull("network change", vm.uiState.value.amountInputError)

        vm.updateAmount("1.5"); assertNotNull(vm.uiState.value.amountInputError)
        vm.setMaxAmount(); advanceUntilIdle()
        assertNotNull("Max failure is reported", vm.uiState.value.error)
        assertNull("Max failure", vm.uiState.value.amountInputError)
        assertEquals("61", vm.uiState.value.amountCkb)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun `en - a separator-only draft the new locale refuses is cleared on a locale change`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount(".")
        assertEquals(".", vm.uiState.value.amountCkb)
        source.onConfigurationChanged(configFor("es-ES")); advanceUntilIdle()
        assertEquals("", vm.uiState.value.amountCkb)
        assertNull(vm.uiState.value.amountInputError)
        // And the next typed comma is accepted.
        vm.updateAmount(",5")
        assertEquals(",5", vm.uiState.value.amountCkb)
    }

    @Test
    @Config(qualifiers = "ru-rRU")
    fun `ru - a separator-only draft the new locale accepts is kept`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount(",")
        source.onConfigurationChanged(configFor("es-ES")); advanceUntilIdle()
        assertEquals(",", vm.uiState.value.amountCkb)
    }

    @Test
    fun `es - the dust warning shows the change in the comma form and follows a locale change`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        // Leaves 60.5 CKB of change after the 1,000-shannon fee estimate.
        val amount = balanceShannons - 1_000L - 6_050_000_000L
        vm.updateAmount(com.rjnr.pocketnode.core.format.formatCkbForInput(amount, source.locale.value))
        val warning = vm.uiState.value.burnWarning?.let { UiMessageText.resolve(it) }
        assertNotNull(warning)
        assertEquals(true, warning!!.contains("leave 60,5 CKB change"))
        source.onConfigurationChanged(configFor("en-US")); advanceUntilIdle()
        val rewritten = UiMessageText.resolve(vm.uiState.value.burnWarning!!)
        assertEquals(true, rewritten.contains("leave 60.5 CKB change"))
    }

    // -- other locales --

    @Test
    @Config(qualifiers = "ru-rRU")
    fun `ru - dot is the wrong separator`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.updateAmount("1.5")
        assertEquals("", vm.uiState.value.amountCkb)
        assertEquals("Use , for decimals, with no thousands separators.", inputErrorText(vm))
    }

    @Test
    @Config(qualifiers = "ar-rEG")
    fun `ar-EG - native digits are accepted, kept as typed, and Max writes them`() = runTest(testDispatcher) {
        coEvery { repository.maxSendable(any(), any()) } returns 123_450_000_000L
        val vm = newViewModel(); advanceUntilIdle()
        val typed = "١٢٣٫٥"
        assertEquals(12_350_000_000L, reviewedShannons(vm, typed))
        assertEquals(typed, vm.uiState.value.amountCkb)
        vm.setMaxAmount(); advanceUntilIdle()
        assertEquals("١٢٣٤٫٥", vm.uiState.value.amountCkb)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun `en - retry prefill above 2^53 shannons is exact`() = runTest(testDispatcher) {
        val vm = newViewModel(); advanceUntilIdle()
        vm.prefillAmount(9_007_199_254_740_993L)
        assertEquals("90071992.54740993", vm.uiState.value.amountCkb)
        vm.prefillAmount(100_000_000_00L)
        assertEquals("100", vm.uiState.value.amountCkb)
    }

    private fun configFor(tag: String) = Configuration(context.resources.configuration).apply {
        setLocales(LocaleList(Locale.forLanguageTag(tag)))
    }
}

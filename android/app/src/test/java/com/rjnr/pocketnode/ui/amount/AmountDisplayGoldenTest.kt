package com.rjnr.pocketnode.ui.amount

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.core.locale.toAmountLocale
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.models.DaoAction
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.data.gateway.models.DaoOverview
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import com.rjnr.pocketnode.data.wallet.GapLimitSweepPreview
import com.rjnr.pocketnode.ui.components.AccountRow
import com.rjnr.pocketnode.ui.components.FoundFundsCard
import com.rjnr.pocketnode.ui.screens.activity.ActivityTransactionItem
import com.rjnr.pocketnode.ui.screens.dao.DaoOverviewCard
import com.rjnr.pocketnode.ui.screens.dao.DaoUnlockDialog
import com.rjnr.pocketnode.ui.screens.dao.DaoWithdrawDialog
import com.rjnr.pocketnode.ui.screens.dao.daoPendingActionText
import com.rjnr.pocketnode.ui.screens.dao.components.DaoDepositCard
import com.rjnr.pocketnode.ui.screens.dao.components.DepositBottomSheet
import com.rjnr.pocketnode.ui.screens.home.GapLimitSweepDialog
import com.rjnr.pocketnode.ui.screens.home.WalletBalanceCard
import com.rjnr.pocketnode.ui.screens.send.SendMode
import com.rjnr.pocketnode.ui.screens.send.SendReview
import com.rjnr.pocketnode.ui.screens.send.SendReviewSheet
import com.rjnr.pocketnode.ui.screens.send.SendScreenUI
import com.rjnr.pocketnode.ui.screens.send.SendUiState
import com.rjnr.pocketnode.ui.screens.wallet.daoLockedWarning
import com.rjnr.pocketnode.ui.util.daoFailureMessage
import com.rjnr.pocketnode.ui.util.resolve
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.ui.util.sendErrorMessage
import com.rjnr.pocketnode.ui.util.sweepFailureMessage
import com.rjnr.pocketnode.data.send.classifySendError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.util.Locale

/**
 * Every converted Android amount surface, rendered under a real device locale
 * (`qualifiers`), so the whole chain runs: configuration -> LocalAmountLocale ->
 * shared formatter -> string resource. One subclass per locale.
 *
 * Goldens are written once in en-US and transliterated into each locale with
 * literal symbols: es-ES "," and ".", ar-EG U+066B, U+066C and Arabic-Indic
 * digits. ru-RU and de-CH group with a mark CLDR moves between releases
 * (U+00A0 or U+202F; U+2019 or "'"), so for those two the grouping mark is read
 * from the locale and checked against the allowed pair, and the decimal stays
 * literal.
 *
 * In a language the app translates (`translated`), the sentence around an
 * amount is no longer English, so a golden checks only that each amount it
 * names appears, written in the locale's symbols. `TranslatedResourcesTest`
 * pins the translated sentences themselves.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "w411dp-h2000dp")
abstract class AmountDisplayGoldenTest(
    private val tag: String,
    private val decimal: String,
    /** Null when CLDR may use either mark in [allowedGrouping]. */
    private val grouping: String?,
    private val allowedGrouping: Set<String>,
    private val zero: Char,
    private val translated: Boolean = false,
) {
    private val compose = createAndroidComposeRule<AmountHostActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val context = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(context.packageManager)
                .addActivityIfNotPresent(ComponentName(context, AmountHostActivity::class.java))
        }
    }).around(compose)

    private val platform: AmountLocale get() = Locale.forLanguageTag(tag).toAmountLocale()

    private val groupingMark: String
        get() = grouping ?: platform.groupingSeparator.also {
            assertTrue("$tag grouping $it", it in allowedGrouping)
        }

    /** An en-US number written in this locale's symbols and digits. */
    private fun l(en: String): String = buildString {
        for (c in en) append(
            when (c) {
                ',' -> groupingMark
                '.' -> decimal
                in '0'..'9' -> (zero + (c - '0')).toString()
                else -> c.toString()
            }
        )
    }

    private fun assertText(text: String) {
        if (!translated) {
            compose.onNodeWithText(text).assertExists()
            return
        }
        numbers(text).forEach { number ->
            assertTrue(
                "no node shows $number (from $text)",
                compose.onAllNodesWithText(number, substring = true).fetchSemanticsNodes().isNotEmpty(),
            )
        }
    }

    /** The amounts and counts in a golden, as written in this locale. */
    private fun numbers(text: String): List<String> =
        Regex("""\p{Nd}(?:[\p{Nd}  .,'’٫٬]*\p{Nd})?""").findAll(text).map { it.value }.toList()

    /** The whole English golden, or in a translated language every amount it names. */
    private fun assertCopy(expected: String, actual: String?) {
        if (!translated) {
            assertEquals(expected, actual)
            return
        }
        numbers(expected).forEach { assertTrue("$actual lacks $it", actual!!.contains(it)) }
    }

    /** [actual] contains the English [fragment], or in a translated language every amount in it. */
    private fun assertMentions(actual: String, fragment: String) {
        if (!translated) {
            assertTrue(actual, actual.contains(fragment))
            return
        }
        numbers(fragment).forEach { assertTrue("$actual lacks $it", actual.contains(it)) }
    }

    private fun assertNoText(text: String) {
        compose.onNodeWithText(text).assertDoesNotExist()
    }

    @Test
    fun `the composition locale is the device locale`() {
        var seen: AmountLocale? = null
        compose.setContent { seen = LocalAmountLocale.current }
        compose.waitForIdle()
        assertEquals(decimal, seen!!.decimalSeparator)
        assertEquals(groupingMark, seen!!.groupingSeparator)
        assertEquals(zero.toString(), seen!!.zeroDigit)
    }

    @Test
    fun `home balance and fiat`() {
        compose.setContent {
            MaterialTheme {
                WalletBalanceCard(
                    balanceShannons = 1_234_560_000_000L,
                    fiatCents = 1_234_567L,
                    address = "ckt1",
                    peerCount = 1,
                    onCopyAddress = {},
                )
            }
        }
        assertText("${l("12,345.60")} CKB")
        assertText("≈ $${l("12,345.67")} USD")
    }

    @Test
    fun `a missing price shows the placeholder`() {
        compose.setContent {
            MaterialTheme {
                WalletBalanceCard(
                    balanceShannons = 1_234_560_000_000L,
                    fiatCents = null,
                    address = "ckt1",
                    peerCount = 1,
                    onCopyAddress = {},
                )
            }
        }
        assertText("≈ - USD")
    }

    @Test
    fun `a hidden balance shows no amount and no fiat value`() {
        compose.setContent {
            MaterialTheme {
                WalletBalanceCard(
                    balanceShannons = 1_234_560_000_000L,
                    fiatCents = 1_234_567L,
                    address = "ckt1",
                    peerCount = 1,
                    isBalanceHidden = true,
                    onCopyAddress = {},
                )
            }
        }
        assertText("••••••")
        assertText("••••")
        assertNoText("${l("12,345.60")} CKB")
        assertNoText("≈ $${l("12,345.67")} USD")
    }

    @Test
    fun `fiat off shows the balance and no fiat line`() {
        compose.setContent {
            MaterialTheme {
                WalletBalanceCard(
                    balanceShannons = 1_234_560_000_000L,
                    fiatCents = 1_234_567L,
                    isFiatEnabled = false,
                    address = "ckt1",
                    peerCount = 1,
                    onCopyAddress = {},
                )
            }
        }
        assertText("${l("12,345.60")} CKB")
        assertNoText("≈ $${l("12,345.67")} USD")
        assertNoText("≈ - USD")
    }

    @Test
    fun `account switcher row balance`() {
        compose.setContent {
            MaterialTheme {
                AccountRow(
                    wallet = WalletEntity(
                        walletId = "w1", name = "Savings", type = "mnemonic",
                        derivationPath = "m/44'/309'/0'/0/0", parentWalletId = null,
                    ),
                    isActive = false,
                    onClick = {},
                    cachedBalance = 1_234_560_000_000L,
                )
            }
        }
        assertText("${l("12,345.60")} CKB")
    }

    @Test
    fun `found funds card`() {
        compose.setContent { MaterialTheme { FoundFundsCard(foundShannons = 123_456_789_000L, addressCount = 2, onLearnMore = {}) } }
        // Balances floor to the hundredth and never round up: 1,234.56789 CKB reads 1,234.56.
        assertText("Found ${l("1,234.56")} CKB on other addresses")
    }

    @Test
    fun `send available and fee estimate`() {
        compose.setContent {
            MaterialTheme {
                SendScreenUI(
                    onNavigateBack = {},
                    uiState = SendUiState(availableBalance = 1_234_560_000_000L, isBalanceLive = true, estimatedFee = 100_000L),
                    onNavigateToScanner = {},
                    updateSendMode = {},
                    updateRecipient = {},
                    updateBulkRecipients = {},
                    updateAmount = {},
                    setMaxAmount = {},
                    sendTransaction = {},
                )
            }
        }
        assertText("${l("12,345.60")} CKB")
        assertText("~${l("0.001000")} CKB")
    }

    @Test
    fun `send bulk total`() {
        compose.setContent {
            MaterialTheme {
                SendScreenUI(
                    onNavigateBack = {},
                    uiState = SendUiState(
                        sendMode = SendMode.BULK,
                        amountCkb = "6172.8",
                        bulkValidRecipients = listOf("ckt1qyqa", "ckt1qyqb"),
                        bulkTotalAmountShannons = 1_234_560_000_000L,
                    ),
                    onNavigateToScanner = {},
                    updateSendMode = {},
                    updateRecipient = {},
                    updateBulkRecipients = {},
                    updateAmount = {},
                    setMaxAmount = {},
                    sendTransaction = {},
                )
            }
        }
        assertText("Total send amount: ${l("12,345.60")} CKB")
    }

    @Test
    fun `send review sweep warning`() {
        val review = SendReview(
            isBulk = false, recipientAddress = "ckt1qyq", recipientName = null, recipientCount = 1,
            amountShannons = 1_234_500_000_000L, feeShannons = 100_000L, totalShannons = 1_234_500_100_000L,
            remainingShannons = 1_234_500L, isNearlyFullBalance = true,
        )
        compose.setContent { MaterialTheme { SendReviewSheet(review, {}, {}) } }
        assertText(
            "This sends nearly your whole balance. You will have ${l("0.012345")} CKB left, " +
                "which is not enough for another transaction."
        )
    }

    @Test
    fun `send review amount, fee and total`() {
        val review = SendReview(
            isBulk = false, recipientAddress = "ckt1qyq", recipientName = null, recipientCount = 1,
            amountShannons = 1_234_500_000_000L, feeShannons = 100_000L, totalShannons = 1_234_500_100_000L,
        )
        compose.setContent { MaterialTheme { SendReviewSheet(review, {}, {}) } }
        assertText("${l("12,345.00")} CKB")
        assertText("${l("0.001")} CKB")
        assertText("${l("12,345.001")} CKB")
    }

    @Test
    fun `the review fee is the detail sheet fee`() {
        val fee = 1_000L
        val review = SendReview(
            isBulk = false, recipientAddress = "ckt1qyq", recipientName = null, recipientCount = 1,
            amountShannons = 6_100_000_000L, feeShannons = fee, totalShannons = 6_100_001_000L,
        )
        var detail: String? = null
        compose.setContent {
            detail = record(direction = "out", shannons = 6_100_000_000L, fee = fee).formattedFee(LocalAmountLocale.current)
            MaterialTheme { SendReviewSheet(review, {}, {}) }
        }
        compose.waitForIdle()
        assertEquals("${l("0.00001")} CKB", detail)
        assertText(detail!!)
    }

    @Test
    fun `dao overview card`() {
        compose.setContent {
            MaterialTheme {
                DaoOverviewCard(
                    overview = DaoOverview(totalLocked = 240_000_000_000L, totalCompensation = 15_961_000L, currentApc = 2.4567),
                    availableBalance = 1_234_560_000_000L,
                    networkType = NetworkType.TESTNET,
                    onDepositClick = {},
                )
            }
        }
        assertText("${l("2,400.00")} CKB")
        assertText("+${l("0.15")} CKB") // 0.15961 CKB floors, never rounds up
        assertText("${l("12,345.60")} CKB")
        assertText("APC ~${l("2.46")}%")
    }

    @Test
    fun `dao withdraw dialog`() {
        val deposit = DaoDeposit(
            outPoint = OutPoint("0xabc", "0x0"), capacity = 123_456_000_000L, status = DaoCellStatus.DEPOSITED,
            depositBlockNumber = 100, compensation = 1_234_567L,
        )
        compose.setContent { MaterialTheme { DaoWithdrawDialog(deposit, {}, {}) } }
        assertText("Deposit: ${l("1,234.56")} CKB")
        assertText("Earned: +${l("0.01")} CKB")
    }

    @Test
    fun `dao unlock dialog`() {
        val deposit = DaoDeposit(
            outPoint = OutPoint("0xabc", "0x0"), capacity = 123_456_000_000L, status = DaoCellStatus.UNLOCKABLE,
            depositBlockNumber = 100, compensation = 150_000_000L,
        )
        compose.setContent { MaterialTheme { DaoUnlockDialog(deposit, {}, {}) } }
        assertText("Deposit: ${l("1,234.56")} CKB")
        assertText("Compensation: +${l("1.50")} CKB")
        assertText("Total received: ${l("1,236.06")} CKB")
    }

    @Test
    fun `dao depositing banner`() {
        var text: String? = null
        compose.setContent { text = daoPendingActionText(DaoAction.Depositing(1_234_560_000_000L)) }
        compose.waitForIdle()
        assertCopy("Depositing ${l("12,345.60")} CKB...", text)
    }

    @Test
    fun `gap limit sweep dialog net and fee`() {
        compose.setContent {
            MaterialTheme {
                GapLimitSweepDialog(
                    preview = GapLimitSweepPreview(totalShannons = 1_234_560_100_000L, feeShannons = 100_000L, addressCount = 3),
                    onConfirm = {},
                    onDismiss = {},
                )
            }
        }
        assertText(
            "This sends ${l("12,345.60")} CKB from ${l("3")} extra addresses to your main address in one transaction. " +
                "The network fee is ${l("0.001")} CKB and is already deducted from that amount. " +
                "Nothing leaves your recovery phrase."
        )
    }

    // ---- error text that names an amount (the builder writes it in machine format) ----

    @Test
    fun `send dust refusal names the change in the device locale`() {
        var text: String? = null
        compose.setContent { text = sendErrorMessage(SEND_DUST).resolve() }
        compose.waitForIdle()
        assertMentions(text!!, "leave ${l("60.123")} CKB of change")
    }

    @Test
    fun `sweep refusal names the funds found in the device locale`() {
        var text: String? = null
        compose.setContent { text = sweepFailureMessage(SWEEP_REFUSED).resolve() }
        compose.waitForIdle()
        assertMentions(text!!, "(${l("60.5")} CKB)")
    }

    @Test
    fun `dao deposit dust refusal names the change in the device locale`() {
        var text: String? = null
        compose.setContent { text = daoFailureMessage(DAO_DUST, deposit = true)!!.resolve() }
        compose.waitForIdle()
        assertMentions(text!!, "leave ${l("49.99")} CKB of change")
    }

    /** A withdraw has no amount to adjust: its copy names the change and asks for a little more CKB. */
    @Test
    fun `dao withdraw dust refusal names the change and no amount to adjust`() {
        var text: String? = null
        compose.setContent { text = daoFailureMessage(DAO_WITHDRAW_DUST, deposit = false)!!.resolve() }
        compose.waitForIdle()
        assertMentions(text!!, "leave ${l("0.5")} CKB of change")
        assertMentions(text!!, "Add a little CKB to this wallet")
        if (!translated) assertFalse(text!!, text!!.contains("amount", ignoreCase = true))
    }

    /** A negative change (the fee outgrew its reservation) gets the copy without an amount. */
    @Test
    fun `dao dust refusal with a negative change names no amount`() {
        var text: String? = null
        compose.setContent { text = daoFailureMessage(DAO_NEGATIVE_DUST, deposit = true)!!.resolve() }
        compose.waitForIdle()
        if (translated) assertMentions(text!!, "61") else assertTrue(text!!, text!!.startsWith("This would leave less than 61 CKB of change"))
        assertFalse(text!!, text!!.contains("0.0005"))
        assertFalse(text!!, text!!.contains(l("0.0005")))
    }

    @Test
    fun `insufficient balance names have and need in the device locale`() {
        var text: String? = null
        compose.setContent { text = sendErrorMessage(INSUFFICIENT).resolve() }
        compose.waitForIdle()
        assertCopy(
            "Insufficient balance for this transaction. You have ${l("61")} CKB; " +
                "it needs at least ${l("62.00001")} CKB.",
            text,
        )
        assertNull(classifySendError(INSUFFICIENT).shownDetail)
    }

    /** The pipeline's minimum-cell refusal shows keyed copy only; its raw shannons stay in the log. */
    @Test
    fun `below minimum cell refusal shows no machine amount`() {
        var text: String? = null
        compose.setContent { text = sendErrorMessage(BELOW_MINIMUM).resolve() }
        compose.waitForIdle()
        assertCopy("Minimum transfer amount is 61 CKB due to CKB's cell model.", text)
        assertNull(classifySendError(BELOW_MINIMUM).shownDetail)
    }

    /** The snackbar path resolves outside composition, from the context's configuration. */
    @Test
    fun `error text resolved from a context uses its locale`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val text = sendErrorMessage(SEND_DUST).resolveString(context)
        assertMentions(text, "leave ${l("60.123")} CKB of change")
    }

    @Test
    fun `dao deposit card`() {
        val deposit = DaoDeposit(
            outPoint = OutPoint("0xabc", "0x0"), capacity = 100_000_012_345L, status = DaoCellStatus.DEPOSITED,
            depositBlockNumber = 100, compensation = 2_461_000L,
        )
        compose.setContent { MaterialTheme { DaoDepositCard(deposit, {}, {}) } }
        assertText("${l("1,000.00012345")} CKB")
        assertText("+${l("0.02")} CKB")
    }

    @Test
    fun `dao deposit sheet available and rewards`() {
        compose.setContent {
            // Available is the balance less the 62 CKB fee reserve.
            MaterialTheme { DepositBottomSheet(availableBalance = 1_234_560_000_000L + 6_200_000_000L, currentApc = 2.4, onDeposit = {}, onDismiss = {}) }
        }
        assertText("Available: ${l("12,345.60")} CKB")
        // ASCII digits are accepted in every locale, ar-EG included.
        compose.onNode(hasSetTextAction()).performTextInput("50000")
        assertText("30 days: ~${l("100.0000")} CKB")
        assertText("360 days: ~${l("1,200.0000")} CKB")
    }

    @Test
    fun `activity row`() {
        compose.setContent {
            MaterialTheme {
                ActivityTransactionItem(
                    transaction = record(direction = "in", shannons = 1_234_560_000_000L),
                    broadcast = null, nowMillis = 0L, onClick = {},
                )
            }
        }
        assertText("+${l("12,345.60")} CKB")
    }

    @Test
    fun `delete wallet dao total`() {
        var warning: String? = null
        compose.setContent { warning = daoLockedWarning(100_000_000_000L) }
        compose.waitForIdle()
        assertCopy(
            "This wallet has ${l("1,000.00")} CKB locked in Nervos DAO. Deleting without a backup means losing these funds forever.",
            warning,
        )
    }

    private fun record(direction: String, shannons: Long, fee: Long? = null) = TransactionRecord(
        txHash = "0x" + "ab".repeat(32), blockNumber = "0x100", blockHash = "0x" + "cd".repeat(32),
        timestamp = 1_700_000_000_000L, balanceChange = "0x" + shannons.toString(16), direction = direction,
        fee = "0x0", confirmations = 10, feeShannons = fee,
    )
}

// The builder's exact refusal texts (TransactionBuilder), machine format.
private const val SEND_DUST =
    "Dust change refused: this send would leave 60.123 CKB of change below the 61 CKB minimum cell " +
        "capacity, which would be silently absorbed as transaction fee. Try sending a slightly different " +
        "amount or sending your full balance minus the fee."
private const val DAO_DUST =
    "Dust change refused: this DAO deposit would leave 49.99 CKB below the 61 CKB minimum, which would " +
        "be silently absorbed as transaction fee. Adjust the deposit amount and retry."
private const val DAO_WITHDRAW_DUST =
    "Dust change refused: this DAO withdraw would leave 0.5 CKB below the 61 CKB minimum, which would be " +
        "silently absorbed as transaction fee. Use a wallet cell with a slightly different capacity to cover the fee."
private const val DAO_NEGATIVE_DUST =
    "Dust change refused: this DAO deposit would leave -0.0005 CKB below the 61 CKB minimum, which would " +
        "be silently absorbed as transaction fee. Adjust the deposit amount and retry."
private const val INSUFFICIENT = "Insufficient balance: have 6100000000, need at least 6200001000"
private const val BELOW_MINIMUM =
    "Output capacity 6000000000 shannons is below the minimum 6100000000 shannons (61 CKB)"
private const val SWEEP_REFUSED =
    "Sweep refused: the funds found (60.5 CKB) minus the fee would be below the 61 CKB minimum cell capacity."

/** A plain Compose host with the app's real string resources and no Hilt application. */
class AmountHostActivity : ComponentActivity()

private val RU_GROUPING = setOf(" ", " ")
private val DE_CH_GROUPING = setOf("’", "'")

@Config(qualifiers = "en-rUS-w411dp-h2000dp")
class AmountDisplayGoldenEnUsTest : AmountDisplayGoldenTest("en-US", ".", ",", setOf(","), '0')

@Config(qualifiers = "es-rES-w411dp-h2000dp")
class AmountDisplayGoldenEsEsTest : AmountDisplayGoldenTest("es-ES", ",", ".", setOf("."), '0', translated = true)

@Config(qualifiers = "ru-rRU-w411dp-h2000dp")
class AmountDisplayGoldenRuRuTest : AmountDisplayGoldenTest("ru-RU", ",", null, RU_GROUPING, '0', translated = true)

@Config(qualifiers = "de-rCH-w411dp-h2000dp")
class AmountDisplayGoldenDeChTest : AmountDisplayGoldenTest("de-CH", ".", null, DE_CH_GROUPING, '0')

@Config(qualifiers = "ar-rEG-w411dp-h2000dp")
class AmountDisplayGoldenArEgTest : AmountDisplayGoldenTest("ar-EG", "٫", "٬", setOf("٬"), '٠')

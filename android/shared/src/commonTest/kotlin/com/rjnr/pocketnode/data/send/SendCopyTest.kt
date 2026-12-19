package com.rjnr.pocketnode.data.send

import com.rjnr.pocketnode.data.transaction.AmountRefusalText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The classification and the exact threshold, because both are decisions
 * rather than implementation detail.
 *
 * The error inputs come from the app module's `SendErrorMessageTest` and the
 * old English-returning mapper's tests; each platform pins the English its own
 * key mapping produces. The sweep cases come from `SendSweepWarningTest`,
 * narrowed to the parts that are shared.
 */
class SendCopyTest {

    private val ckb = 100_000_000L

    // ---- error classification ----

    private val classified: List<Pair<String, SendErrorKey>> = listOf(
        "Failed to get cells: timeout" to SendErrorKey.FETCH_CELLS_FAILED,
        "FAILED TO GET CELLS" to SendErrorKey.FETCH_CELLS_FAILED,
        "This wallet has too many coins to calculate the maximum. Enter an amount instead." to
            SendErrorKey.WALLET_TOO_LARGE_FOR_MAX,
        "No cells available for this address" to SendErrorKey.NO_CELLS_AVAILABLE,
        "Insufficient cells to cover 100 CKB" to SendErrorKey.NO_CELLS_AVAILABLE,
        "Insufficient balance: need 200, have 100" to SendErrorKey.INSUFFICIENT_BALANCE,
        "Insufficient balance: have X, need Y" to SendErrorKey.INSUFFICIENT_BALANCE,
        AmountRefusalText.withdrawFee(feeShannons = 1_000L, haveShannons = 0L) to SendErrorKey.FEE_SHORTFALL,
        AmountRefusalText.recipientMinimum(6_100_000_000L) to SendErrorKey.RECIPIENT_MINIMUM,
        "Output capacity below minimum 61 CKB" to SendErrorKey.BELOW_MINIMUM_CELL,
        "Transfer amount must be at least 61 CKB (minimum cell capacity)" to SendErrorKey.BELOW_MINIMUM_CELL,
        "Dust change refused: 3 CKB" to SendErrorKey.DUST_CHANGE,
        "Dust change refused: ..." to SendErrorKey.DUST_CHANGE,
        "Sweep refused: nothing worth moving" to SendErrorKey.SWEEP_REFUSED,
        "Broadcast rejected: Resolve failed Unknown(OutPoint(0xabc))" to SendErrorKey.UNCONFIRMED_DEPENDENCY,
        "Broadcast rejected: verification failed: Transaction(Resolve(Unknown([OutPoint(0xabc..0)])))" to
            SendErrorKey.UNCONFIRMED_DEPENDENCY,
        "Broadcast rejected: Resolve failed Dead(OutPoint(0xabc))" to SendErrorKey.INPUT_ALREADY_SPENT,
        "Broadcast rejected: verification failed: Dead(OutPoint(0xabc..0))" to SendErrorKey.INPUT_ALREADY_SPENT,
        "light client not ready" to SendErrorKey.NODE_NOT_READY,
        "Broadcast rejected: light client not ready (storage not initialized)" to SendErrorKey.NODE_NOT_READY,
        "Broadcast rejected: script verification failed" to SendErrorKey.VERIFICATION_FAILED,
        "Broadcast rejected: PoolRejectedRBF" to SendErrorKey.BROADCAST_REJECTED,
        "Send failed - native returned null" to SendErrorKey.SEND_FAILED,
        // Contains both "broadcast" and "sync"; the broadcast branch is first.
        "broadcast failed while wallet was out of sync" to SendErrorKey.SEND_FAILED,
        "Wallet is not synced yet" to SendErrorKey.NOT_SYNCED,
        "still syncing" to SendErrorKey.NOT_SYNCED,
        "Malformed json in the response" to SendErrorKey.INTERNAL_DATA_ERROR,
        "could not parse" to SendErrorKey.INTERNAL_DATA_ERROR,
        "serialization failed" to SendErrorKey.INTERNAL_DATA_ERROR,
        "field missing" to SendErrorKey.INTERNAL_DATA_ERROR,
        "kaboom" to SendErrorKey.OTHER,
    )

    @Test
    fun everyBranchClassifiesToItsKeyAndCarriesTheRawText() {
        classified.forEach { (raw, key) ->
            assertEquals(key, classifySendError(raw).key, raw)
            assertEquals(raw, classifySendError(raw).rawDetail, raw)
        }
    }

    @Test
    fun everyKeyIsReachable() {
        assertEquals(
            SendErrorKey.entries.toSet(),
            classified.map { it.second }.toSet(),
        )
    }

    @Test
    fun aFailureWithNoMessageIsOtherWithNoDetail() {
        assertEquals(ClassifiedSendError(SendErrorKey.OTHER, null), classifySendError(null))
    }

    // ---- amounts named by a refusal ----

    /**
     * The builder's own dust text names "the 61 CKB minimum", which the
     * minimum-cell branch used to catch first. It is a dust refusal, and the
     * change it names comes back as exact shannons, not as the machine text.
     */
    @Test
    fun aBuilderDustRefusalIsDustChangeWithItsAmountInShannons() {
        val raw = AmountRefusalText.dustChange(
            operation = "send",
            changeShannons = 6_012_300_000L,
            rest = "of change below the 61 CKB minimum cell capacity, which would be silently absorbed.",
        )
        assertEquals(
            ClassifiedSendError(SendErrorKey.DUST_CHANGE, raw, 6_012_300_000L),
            classifySendError(raw),
        )
    }

    @Test
    fun aBuilderSweepRefusalIsSweepRefusedWithTheFundsFound() {
        val raw = AmountRefusalText.sweep(totalShannons = 6_050_000_000L, minimumCkb = 61)
        assertEquals(
            ClassifiedSendError(SendErrorKey.SWEEP_REFUSED, raw, 6_050_000_000L),
            classifySendError(raw),
        )
    }

    @Test
    fun everyDustOperationAndEveryAmountComesBackExactly() {
        val amounts = listOf(1L, 99_999_999L, 6_012_300_000L, 6_099_999_999L, Long.MAX_VALUE)
        for (operation in listOf("send", "DAO deposit", "DAO withdraw")) {
            for (amount in amounts) {
                val raw = AmountRefusalText.dustChange(operation, amount, "below the 61 CKB minimum.")
                assertEquals(amount, classifySendError(raw).amountShannons, raw)
            }
        }
        for (amount in amounts) {
            assertEquals(amount, classifySendError(AmountRefusalText.sweep(amount, 61)).amountShannons)
        }
    }

    /** A refusal wrapped by a caller still yields its amount. */
    @Test
    fun aWrappedRefusalStillYieldsItsAmount() {
        val raw = "Deposit failed: " +
            AmountRefusalText.dustChange("DAO deposit", 4_999_000_000L, "below the 61 CKB minimum.")
        assertEquals(4_999_000_000L, classifySendError(raw).amountShannons)
    }

    @Test
    fun aDustOrSweepTextWithoutAReadableAmountHasNone() {
        assertNull(classifySendError("Dust change refused: 3 CKB").amountShannons)
        assertNull(classifySendError("Dust change refused: this send would leave 3,5 CKB").amountShannons)
        assertNull(classifySendError("Dust change refused: this send would leave 60.").amountShannons)
        assertNull(classifySendError("Sweep refused: the funds found (").amountShannons)
    }

    @Test
    fun onlyDustAndSweepCarryAnAmount() {
        val raw = "Insufficient balance: have 6100000000, need at least 6200001000"
        assertNull(classifySendError(raw).amountShannons)
    }

    /** Both builder wordings of an insufficient balance yield the have and need figures. */
    @Test
    fun anInsufficientBalanceNamesWhatTheWalletHasAndWhatTheSendNeeds() {
        val send = classifySendError("Insufficient balance: have 6100000000, need at least 6200001000")
        assertEquals(SendErrorKey.INSUFFICIENT_BALANCE, send.key)
        assertEquals(6_100_000_000L, send.haveShannons)
        assertEquals(6_200_001_000L, send.needShannons)
        assertTrue(send.namesAnAmount)

        val deposit = classifySendError("Insufficient balance. Need 45000100000, have 40000000000")
        assertEquals(40_000_000_000L, deposit.haveShannons)
        assertEquals(45_000_100_000L, deposit.needShannons)

        val withdraw = classifySendError(AmountRefusalText.withdrawFee(feeShannons = 1_000L, haveShannons = 0L))
        assertEquals("Insufficient balance to cover withdraw fee. Need 1000 shannons, have 0", withdraw.rawDetail)
        // Its figures are the fee, so it is a fee shortfall, not an insufficient balance.
        assertEquals(SendErrorKey.FEE_SHORTFALL, withdraw.key)
        assertEquals(0L, withdraw.haveShannons)
        assertEquals(1_000L, withdraw.needShannons)
        assertNull(withdraw.shownDetail)
    }

    /** Without both integer figures the classification names neither, and the copy names no amount. */
    @Test
    fun anInsufficientBalanceWithoutBothFiguresNamesNoAmount() {
        for (raw in listOf(
            "Insufficient balance including transaction fee",
            "Insufficient balance: have X, need Y",
            "Insufficient balance: have 100",
            "Insufficient balance: have 1.5, need 2",
            "Insufficient balance: have 99999999999999999999, need 2",
            "Insufficient balance for the requested amount",
        )) {
            val classified = classifySendError(raw)
            assertEquals(SendErrorKey.INSUFFICIENT_BALANCE, classified.key, raw)
            assertNull(classified.haveShannons, raw)
            assertNull(classified.needShannons, raw)
            assertFalse(classified.namesAnAmount, raw)
        }
    }

    /**
     * A DAO deposit whose fee outgrew the reservation reports a negative change. The reader
     * does not take a signed amount, so the platforms fall back to the copy without one.
     */
    @Test
    fun aNegativeDustChangeNamesNoAmount() {
        val raw = AmountRefusalText.dustChange("DAO deposit", -50_000L, "below the 61 CKB minimum.")
        assertTrue(raw.contains("leave -0.0005 CKB"), raw)
        val classified = classifySendError(raw)
        assertEquals(SendErrorKey.DUST_CHANGE, classified.key)
        assertNull(classified.amountShannons)
        assertFalse(classified.namesAnAmount)
        assertNull(classified.shownDetail)
    }

    /**
     * The raw line a screen may print never carries a machine amount: for
     * the refusals that name one, the localized message replaces it.
     */
    @Test
    fun theShownDetailDropsTheTextsThatCarryMachineAmounts() {
        val dust = AmountRefusalText.dustChange("send", 6_012_300_000L, "below the 61 CKB minimum.")
        assertNull(classifySendError(dust).shownDetail)
        assertNull(classifySendError(AmountRefusalText.sweep(6_050_000_000L, 61)).shownDetail)
        assertNull(classifySendError("Insufficient balance: have 6100000000, need at least 6200001000").shownDetail)
        assertNull(
            classifySendError("Output capacity 6000000000 shannons is below the minimum 6100000000 shannons (61 CKB)")
                .shownDetail,
        )
        val other = "Broadcast rejected: PoolRejectedRBF"
        assertEquals(other, classifySendError(other).shownDetail)
        assertEquals("kaboom", classifySendError("kaboom").shownDetail)
    }

    /** "minimum" alone is not enough: the branch needs the number 61 as well. */
    @Test
    fun minimumWithoutTheCellSizeIsNotTheMinimumCellBranch() {
        assertEquals(SendErrorKey.OTHER, classifySendError("below minimum fee rate").key)
    }

    // ---- sweep warning ----

    @Test
    fun theThresholdIsOneMinimalCellOrOnePercentWhicheverIsLarger() {
        // 100 CKB balance: 1% is 1 CKB, so the floor wins.
        assertEquals(61 * ckb, sweepThreshold(100 * ckb))
        // 10,000 CKB balance: 1% is 100 CKB, which is above the floor.
        assertEquals(100 * ckb, sweepThreshold(10_000 * ckb))
    }

    @Test
    fun aSendLeavingPlentyBehindWarnsAboutNothing() {
        assertNull(
            sweepWarning(
                balanceShannons = 10_000 * ckb,
                amountShannons = 100 * ckb,
                feeShannons = 1_000L,
            ),
        )
    }

    @Test
    fun aSendLeavingLessThanACellReportsTheExactLeftover() {
        val warning = sweepWarning(
            balanceShannons = 200 * ckb,
            amountShannons = 150 * ckb,
            feeShannons = 1_000L,
        )
        assertEquals(50 * ckb - 1_000L, warning?.remainingShannons)
        assertEquals(true, warning?.belowMinCell)
    }

    /**
     * The 1% arm: 61 CKB left out of 50,000 is still effectively everything
     * gone, but the wallet can genuinely fund another transaction, so the
     * softer copy applies.
     */
    @Test
    fun aBigWalletSweptToOneCellWarnsWithoutClaimingItIsUnusable() {
        val warning = sweepWarning(
            balanceShannons = 50_000 * ckb,
            amountShannons = 49_939 * ckb,
            feeShannons = 0L,
        )
        assertEquals(61 * ckb, warning?.remainingShannons)
        assertEquals(false, warning?.belowMinCell)
    }

    @Test
    fun theFeeCountsTowardsWhatIsLeft() {
        // Amount alone leaves exactly the threshold, so only the fee tips it.
        val withoutFee = sweepWarning(
            balanceShannons = 200 * ckb,
            amountShannons = 139 * ckb,
            feeShannons = 0L,
        )
        assertNull(withoutFee)

        val withFee = sweepWarning(
            balanceShannons = 200 * ckb,
            amountShannons = 139 * ckb,
            feeShannons = 1L,
        )
        assertEquals(61 * ckb - 1L, withFee?.remainingShannons)
    }

    @Test
    fun aSendPastTheBalanceReportsZeroRatherThanANegativeLeftover() {
        val warning = sweepWarning(
            balanceShannons = 100 * ckb,
            amountShannons = 500 * ckb,
            feeShannons = 1_000L,
        )
        assertEquals(0L, warning?.remainingShannons)
        assertEquals(true, warning?.belowMinCell)
    }

    /**
     * A zero balance is "not loaded yet" far more often than it is "empty".
     * Warning on it would fire on every send made before the first tick.
     */
    @Test
    fun aBalanceOfZeroWarnsAboutNothing() {
        assertNull(sweepWarning(balanceShannons = 0L, amountShannons = 61 * ckb, feeShannons = 0L))
    }

    @Test fun aReadTimeoutAndALostPageClassifyAsSyncingAndFetchFailureNotRawText() {
        val timeout = classifySendError(com.rjnr.pocketnode.data.gateway.SpendableReadTimeoutException().message!!)
        assertEquals(SendErrorKey.NOT_SYNCED, timeout.key)
        for (what in listOf("cells", "transaction history", "cells (more than 5000)")) {
            val lost = classifySendError(com.rjnr.pocketnode.data.gateway.PartialLedgerReadException(what).message!!)
            assertEquals(SendErrorKey.FETCH_CELLS_FAILED, lost.key, what)
        }
    }

    @Test fun aWalletTooLargeForMaxShowsNoRawDetailBecauseTheRawTextIsAUserSentence() {
        val raw = com.rjnr.pocketnode.data.gateway.WalletTooLargeForMaxException().message!!
        // A screen in another language shows its own translation; the English raw text under it
        // would be the same advice twice.
        assertNull(classifySendError(raw).shownDetail)
        assertEquals(raw, classifySendError(raw).rawDetail)
    }

    @Test fun aWalletTooLargeForMaxClassifiesAsTheEnterAnAmountCause() {
        val raw = com.rjnr.pocketnode.data.gateway.WalletTooLargeForMaxException().message!!
        assertEquals(SendErrorKey.WALLET_TOO_LARGE_FOR_MAX, classifySendError(raw).key)
    }
}

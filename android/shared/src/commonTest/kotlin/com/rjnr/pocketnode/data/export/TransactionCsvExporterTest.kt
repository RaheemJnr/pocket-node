package com.rjnr.pocketnode.data.export

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TransactionCsvExporterTest {

    private val exporter = TransactionCsvExporter { "D$it" }

    private fun row(
        hash: String = "0xabc123",
        timestamp: Long = 1709337600000L,
        direction: String = "out",
        balanceChange: String = "10000000000",
        fee: String = "100000",
        status: String = "CONFIRMED",
        blockNumber: String = "18500000",
        confirmations: Int = 1500,
        feeShannons: Long? = null,
    ) = TransactionCsvRow(
        timestamp, hash, direction, balanceChange, fee, status, blockNumber, confirmations, feeShannons,
    )

    private fun amountOf(balanceChange: String, direction: String = "in"): String =
        exporter.exportToCsv(listOf(row(balanceChange = balanceChange, direction = direction))).lines()[1].split(",")[3]

    private fun feeOf(r: TransactionCsvRow): String = exporter.exportToCsv(listOf(r)).lines()[1].split(",")[4]

    @Test
    fun emptyListProducesHeaderOnly() {
        assertEquals(
            "Date,Transaction Hash,Direction,Amount (CKB),Fee (CKB),Status,Block Number,Confirmations",
            exporter.exportToCsv(emptyList()),
        )
    }

    @Test
    fun columnOrderMatchesHeader() {
        val lines = exporter.exportToCsv(listOf(row())).lines()
        assertEquals(2, lines.size)
        assertEquals("D1709337600000,0xabc123,out,-100.00000000,0.00100000,CONFIRMED,18500000,1500", lines[1])
    }

    @Test
    fun positiveAmount() = assertEquals("100.00000000", amountOf("10000000000"))

    @Test
    fun zeroAmount() = assertEquals("0.00000000", amountOf("0"))

    @Test
    fun negativeBelowOneCkbKeepsSign() = assertEquals("-0.50000000", amountOf("-50000000"))

    @Test
    fun negativeAboveOneCkb() = assertEquals("-1.50000000", amountOf("-150000000"))

    @Test
    fun hexAmountsAsStoredAreFormatted() {
        assertEquals("100.00000000", amountOf("0x2540be400"))
        assertEquals("0.00000000", amountOf("0x0"))
    }

    @Test
    fun nonNumericPassesThrough() = assertEquals("n/a", amountOf("n/a"))

    @Test
    fun outgoingAmountIsNegative() = assertEquals("-100.00000000", amountOf("0x2540be400", "out"))

    @Test
    fun outgoingThatIsAlreadyNegativeIsNotNegatedAgain() = assertEquals("-0.50000000", amountOf("-50000000", "out"))

    @Test
    fun incomingAmountIsPositive() = assertEquals("100.00000000", amountOf("0x2540be400", "in"))

    @Test
    fun selfTransferHasNoSign() = assertEquals("100.00000000", amountOf("0x2540be400", "self"))

    @Test
    fun daoDepositIsNegativeAndUnlockPositive() {
        assertEquals("-100.00000000", amountOf("10000000000", "dao_deposit"))
        assertEquals("100.00000000", amountOf("10000000000", "dao_unlock"))
    }

    @Test
    fun feeComesFromFeeShannonsWhenKnown() {
        assertEquals("0.00002000", feeOf(row(fee = "0x0", feeShannons = 2000L)))
    }

    @Test
    fun feeFallsBackToTheLegacyFieldWhenUnknown() {
        assertEquals("0.00100000", feeOf(row(fee = "100000", feeShannons = null)))
    }

    @Test
    fun incomingRowsHaveNoFee() {
        assertEquals("", feeOf(row(direction = "in", fee = "100000", feeShannons = 2000L)))
    }

    @Test
    fun unlockWithoutAKnownFeeIsEmpty() {
        assertEquals("", feeOf(row(direction = "dao_unlock", fee = "0x0", feeShannons = null)))
    }

    @Test
    fun feeFormatsAsCkb() {
        assertTrue(exporter.exportToCsv(listOf(row(fee = "100000"))).contains("0.00100000"))
    }

    @Test
    fun multipleRowsProduceOneLineEach() {
        val lines = exporter.exportToCsv(listOf(row(hash = "0x1"), row(hash = "0x2"), row(hash = "0x3"))).lines()
        assertEquals(4, lines.size)
    }
}

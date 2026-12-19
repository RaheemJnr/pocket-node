package com.rjnr.pocketnode.data.export

import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

class AndroidTransactionCsvTest {

    private fun entity(
        balanceChange: String = "-50000000",
        direction: String = "out",
        feeShannons: Long? = null,
    ) = TransactionEntity(
        txHash = "0xabc", blockNumber = "18500000", blockHash = "0x",
        timestamp = 1709337600000L, balanceChange = balanceChange, direction = direction,
        fee = "100000", confirmations = 12, blockTimestampHex = null,
        network = "MAINNET", status = "CONFIRMED", isLocal = false,
        cachedAt = 0L, walletId = "wallet-1", feeShannons = feeShannons,
    )

    private fun cells(vararg e: TransactionEntity) = e.toList().toCsv().lines()[1].split(",")

    @Test
    fun `date formatter keeps the legacy pattern`() {
        assertEquals("2024-03-02 00:00:00", androidCsvDate(1709337600000L, TimeZone.getTimeZone("UTC")))
        assertEquals("2024-03-02 09:00:00", androidCsvDate(1709337600000L, TimeZone.getTimeZone("Asia/Tokyo")))
    }

    @Test
    fun `entity maps to a csv row`() {
        val row = entity().toCsvRow()
        assertEquals(TransactionCsvRow(1709337600000L, "0xabc", "out", "-50000000", "100000", "CONFIRMED", "18500000", 12, null), row)
    }

    @Test
    fun `small negative amount keeps its sign`() {
        val line = listOf(entity()).toCsv().lines()[1]
        assertEquals(true, line.contains(",out,-0.50000000,0.00100000,"))
    }

    @Test
    fun `outgoing amount is negative from the store's hex magnitude`() {
        assertEquals("-100.00000000", cells(entity(balanceChange = "0x2540be400"))[3])
    }

    @Test
    fun `incoming amount is positive and has no fee`() {
        val c = cells(entity(balanceChange = "0x2540be400", direction = "in", feeShannons = 2000L))
        assertEquals("100.00000000", c[3])
        assertEquals("", c[4])
    }

    @Test
    fun `self transfer amount has no sign`() {
        assertEquals("100.00000000", cells(entity(balanceChange = "0x2540be400", direction = "self"))[3])
    }

    @Test
    fun `fee comes from fee_shannons when known`() {
        assertEquals("0.00002000", cells(entity(feeShannons = 2000L))[4])
    }

    @Test
    fun `fee falls back to the legacy field when fee_shannons is null`() {
        assertEquals("0.00100000", cells(entity(feeShannons = null))[4])
    }
}

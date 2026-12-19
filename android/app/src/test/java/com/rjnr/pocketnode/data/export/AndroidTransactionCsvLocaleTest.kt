package com.rjnr.pocketnode.data.export

import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/**
 * The CSV export is machine text: amounts use "." with eight fixed decimals and
 * no grouping, digits are ASCII, whatever the device locale. Amounts on screen
 * follow the locale; the file a spreadsheet or an accountant imports does not.
 */
class AndroidTransactionCsvLocaleTest {

    private fun entity(hash: String, balanceChange: String, direction: String, feeShannons: Long?) = TransactionEntity(
        txHash = hash, blockNumber = "18500000", blockHash = "0x",
        timestamp = 1709337600000L, balanceChange = balanceChange, direction = direction,
        fee = "100000", confirmations = 12, blockTimestampHex = null,
        network = "MAINNET", status = "CONFIRMED", isLocal = false,
        cachedAt = 0L, walletId = "wallet-1", feeShannons = feeShannons,
    )

    private val rows = listOf(
        entity("0x01", "0x" + 1_234_567_890_123L.toString(16), "in", null),
        entity("0x02", "0x" + 9_007_199_254_740_993L.toString(16), "out", 2_000L),
        entity("0x03", "150000000", "dao_deposit", null),
    )

    private val expected = listOf(
        "Date,Transaction Hash,Direction,Amount (CKB),Fee (CKB),Status,Block Number,Confirmations",
        "2024-03-02 00:00:00,0x01,in,12345.67890123,,CONFIRMED,18500000,12",
        "2024-03-02 00:00:00,0x02,out,-90071992.54740993,0.00002000,CONFIRMED,18500000,12",
        "2024-03-02 00:00:00,0x03,dao_deposit,-1.50000000,0.00100000,CONFIRMED,18500000,12",
    ).joinToString("\n")

    private fun exportUnder(locale: Locale): ByteArray {
        val previousLocale = Locale.getDefault()
        val previousZone = TimeZone.getDefault()
        try {
            Locale.setDefault(locale)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            return rows.toCsv().toByteArray(Charsets.UTF_8)
        } finally {
            Locale.setDefault(previousLocale)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun `the csv is byte identical under German, French and Arabic`() {
        val reference = exportUnder(Locale.US)
        assertEquals(expected, String(reference, Charsets.UTF_8))
        listOf("de-DE", "fr-FR", "ar-EG").forEach { tag ->
            assertArrayEquals(tag, reference, exportUnder(Locale.forLanguageTag(tag)))
        }
    }

    @Test
    fun `the default locale is restored after each export`() {
        val before = Locale.getDefault()
        exportUnder(Locale.forLanguageTag("ar-EG"))
        assertEquals(before, Locale.getDefault())
    }
}

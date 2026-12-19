package com.rjnr.pocketnode.data.export

/**
 * One transaction history record as it appears in the exported CSV. Amounts
 * are shannon strings exactly as the store holds them.
 */
data class TransactionCsvRow(
    val timestampMs: Long,
    val txHash: String,
    val direction: String,
    val balanceChange: String,
    val fee: String,
    val status: String,
    val blockNumber: String,
    val confirmations: Int,
    /** The authoritative network fee in shannons, or null when not known yet. */
    val feeShannons: Long? = null,
)

/**
 * Builds the transaction history CSV shared by Android and iOS. The date
 * formatter is injected so this stays free of platform date APIs.
 */
class TransactionCsvExporter(private val formatDate: (Long) -> String) {

    fun exportToCsv(rows: List<TransactionCsvRow>): String {
        if (rows.isEmpty()) return HEADER
        val lines = rows.map { row ->
            val date = formatDate(row.timestampMs)
            val amount = amountText(row)
            val fee = feeText(row)
            "$date,${row.txHash},${row.direction},$amount,$fee,${row.status},${row.blockNumber},${row.confirmations}"
        }
        return (listOf(HEADER) + lines).joinToString("\n")
    }

    /**
     * The amount with the sign the Activity list shows: the store keeps an
     * unsigned magnitude and the direction decides, so outgoing rows and DAO
     * deposits are negative. A value that is already negative stays as is.
     */
    private fun amountText(row: TransactionCsvRow): String {
        val shannons = parseShannons(row.balanceChange) ?: return row.balanceChange
        val negate = row.direction == "out" || row.direction == "dao_deposit"
        return formatShannons(if (negate && shannons > 0) -shannons else shannons)
    }

    /**
     * The fee column. Rows that pay no fee on screen (incoming, and a DAO
     * unlock whose fee is unknown) are empty. Otherwise the authoritative
     * fee, falling back to the legacy field only when it is not known.
     */
    private fun feeText(row: TransactionCsvRow): String {
        if (row.direction == "in") return ""
        val known = row.feeShannons
        if (known != null) return formatShannons(known)
        if (row.direction == "dao_unlock") return ""
        val legacy = parseShannons(row.fee) ?: return row.fee
        return formatShannons(legacy)
    }

    private fun formatShannons(shannons: Long): String {
        val whole = shannons / SHANNONS_PER_CKB
        val fraction = (shannons % SHANNONS_PER_CKB).let { if (it < 0) -it else it }
        val sign = if (shannons < 0) "-" else ""
        val wholeText = (if (whole < 0) -whole else whole).toString()
        return sign + wholeText + "." + fraction.toString().padStart(FRACTION_DIGITS, '0')
    }

    /**
     * Decimal text, or the `0x` hex magnitude the store actually holds for
     * ledger rows; anything else is not an amount and passes through.
     */
    private fun parseShannons(value: String): Long? =
        if (value.startsWith("0x") || value.startsWith("0X")) {
            value.substring(2).toLongOrNull(16)
        } else {
            value.toLongOrNull()
        }

    private companion object {
        const val HEADER =
            "Date,Transaction Hash,Direction,Amount (CKB),Fee (CKB),Status,Block Number,Confirmations"
        const val SHANNONS_PER_CKB = 100_000_000L
        const val FRACTION_DIGITS = 8
    }
}

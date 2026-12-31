package com.rjnr.pocketnode.data.history

import com.rjnr.pocketnode.data.storage.DaoHistoryArchiveRow
import com.rjnr.pocketnode.data.storage.HistoryArchiveRow

/** What an older transaction record said it was. */
enum class RecoveryDirection { RECEIVED, SENT, DAO_DEPOSIT, DAO_WITHDRAW, DAO_UNLOCK }

/**
 * One older transaction that is not verified yet. Every value is what the old record held and is
 * null when the record held none: an unknown amount is never zero. Display only.
 */
data class RecoveryTransactionRecord(
    val txHash: String,
    val direction: RecoveryDirection?,
    val amountShannons: Long?,
    val timestampMs: Long?,
    val block: Long?,
    val feeShannons: Long?,
)

/** One older DAO deposit that is not verified yet. Display only: it cannot start a withdrawal. */
data class RecoveryDaoRecord(
    val txHash: String,
    val outputIndex: String,
    val depositBlock: Long?,
    val withdrawBlock: Long?,
    val capacityShannons: Long?,
) {
    val identity: String get() = "$txHash:$outputIndex"
}

/**
 * The same older records as [RecoveryPresentation], as values with no wording, so each app writes
 * the text in the user's language.
 */
data class RecoveryRecords(
    val transactions: List<RecoveryTransactionRecord> = emptyList(),
    val daoDeposits: List<RecoveryDaoRecord> = emptyList(),
) {
    val isVisible: Boolean get() = transactions.isNotEmpty() || daoDeposits.isNotEmpty()

    companion object {
        fun from(archive: List<HistoryArchiveRow>, hints: List<DaoHistoryArchiveRow>) = RecoveryRecords(
            transactions = archive.map { row ->
                RecoveryTransactionRecord(
                    txHash = row.txHash,
                    direction = direction(row.directionHint),
                    amountShannons = row.balanceChangeHint?.let(::hexLong),
                    timestampMs = row.timestampHint?.takeIf { it > 0 },
                    block = row.blockNumberHint?.let(::hexLong),
                    feeShannons = row.feeHint?.let(::hexLong),
                )
            },
            daoDeposits = hints.map { row ->
                RecoveryDaoRecord(row.txHash, row.outputIndex, row.depositBlockHint, row.withdrawBlockHint, row.capacityHint)
            },
        )

        private fun direction(value: String?): RecoveryDirection? = when (value) {
            "in" -> RecoveryDirection.RECEIVED
            "out" -> RecoveryDirection.SENT
            "dao_deposit" -> RecoveryDirection.DAO_DEPOSIT
            "dao_withdraw" -> RecoveryDirection.DAO_WITHDRAW
            "dao_unlock" -> RecoveryDirection.DAO_UNLOCK
            else -> null
        }

        private fun hexLong(value: String): Long? = value.removePrefix("0x").toLongOrNull(16)
    }
}

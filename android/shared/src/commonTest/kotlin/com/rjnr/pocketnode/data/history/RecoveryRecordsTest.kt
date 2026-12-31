package com.rjnr.pocketnode.data.history

import com.rjnr.pocketnode.data.storage.DaoHistoryArchiveRow
import com.rjnr.pocketnode.data.storage.HistoryArchiveRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryRecordsTest {

    @Test fun `a full record keeps every value the old row held`() {
        val row = HistoryArchiveRow("w", "MAINNET", "hash", "0x7b", 1_735_689_600_000, "0x1dcd6500", "in", "0x3e8")
        val record = RecoveryRecords.from(listOf(row), emptyList()).transactions.single()
        assertEquals(
            RecoveryTransactionRecord("hash", RecoveryDirection.RECEIVED, 500_000_000, 1_735_689_600_000, 123, 1_000),
            record,
        )
    }

    @Test fun `a value the old row did not hold is null and never zero`() {
        val row = HistoryArchiveRow("w", "MAINNET", "hash", null, null, null, null, null)
        val record = RecoveryRecords.from(listOf(row), emptyList()).transactions.single()
        assertEquals(RecoveryTransactionRecord("hash", null, null, null, null, null), record)
    }

    @Test fun `a zero date and an unreadable number count as not held`() {
        val row = HistoryArchiveRow("w", "MAINNET", "hash", "block", 0, "0xzz", "sideways", "")
        val record = RecoveryRecords.from(listOf(row), emptyList()).transactions.single()
        assertEquals(RecoveryTransactionRecord("hash", null, null, null, null, null), record)
    }

    @Test fun `every direction the old rows used is named`() {
        fun direction(hint: String) = RecoveryRecords.from(
            listOf(HistoryArchiveRow("w", "MAINNET", "hash", null, null, null, hint, null)), emptyList(),
        ).transactions.single().direction
        assertEquals(RecoveryDirection.RECEIVED, direction("in"))
        assertEquals(RecoveryDirection.SENT, direction("out"))
        assertEquals(RecoveryDirection.DAO_DEPOSIT, direction("dao_deposit"))
        assertEquals(RecoveryDirection.DAO_WITHDRAW, direction("dao_withdraw"))
        assertEquals(RecoveryDirection.DAO_UNLOCK, direction("dao_unlock"))
    }

    @Test fun `a DAO deposit keeps its out point and what the old row held`() {
        val hint = DaoHistoryArchiveRow("w", "MAINNET", "dao", "0x2", 12, null, 10_200_000_000, "DEPOSITED")
        val records = RecoveryRecords.from(emptyList(), listOf(hint))
        assertTrue(records.transactions.isEmpty())
        val deposit = records.daoDeposits.single()
        assertEquals("dao:0x2", deposit.identity)
        assertEquals(12L, deposit.depositBlock)
        assertNull(deposit.withdrawBlock)
        assertEquals(10_200_000_000, deposit.capacityShannons)
    }

    @Test fun `nothing saved means nothing to show`() {
        assertFalse(RecoveryRecords.from(emptyList(), emptyList()).isVisible)
        assertFalse(RecoveryRecords().isVisible)
        assertTrue(RecoveryRecords.from(emptyList(), listOf(DaoHistoryArchiveRow("w", "MAINNET", "dao", "0", null, null, null, null))).isVisible)
    }

    @Test fun `the records and the text list are the same rows in the same order`() {
        val archive = listOf(
            HistoryArchiveRow("w", "MAINNET", "b", null, 2, null, "out", null),
            HistoryArchiveRow("w", "MAINNET", "a", null, 1, null, "in", null),
        )
        val hints = listOf(DaoHistoryArchiveRow("w", "MAINNET", "dao", "0x1", 1, 2, 3, "WITHDRAWING"))
        val records = RecoveryRecords.from(archive, hints)
        val text = RecoveryPresentation.from(archive, hints)
        assertEquals(text.transactions.map { it.identity }, records.transactions.map { it.txHash })
        assertEquals(text.daoHints.map { it.identity }, records.daoDeposits.map { it.identity })
    }
}

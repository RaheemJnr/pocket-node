package com.rjnr.pocketnode.data.storage

import androidx.room.useWriterConnection
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*

/** Real iOS Room Flow cancellation and file reopen; no native node or wallet secrets. */
class RecoveryObservationIosTest {
    private suspend fun insertDaoHint(db: PocketNodeCoreDatabase, walletId: String, network: String, outputIndex: String) {
        db.useWriterConnection { transactor ->
            transactor.usePrepared("INSERT INTO dao_history_archive VALUES ('$walletId', '$network', '0xdao', '$outputIndex', 1, NULL, 10200000000, 'DEPOSITED')") { it.step() }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test fun cancelledWalletObservationDoesNotReceiveLaterInvalidationsAndReopenRetainsHints() = runTest {
        val path = NSTemporaryDirectory() + "recovery-scope-${Random.nextLong()}.db"
        var db = createIosPocketNodeCoreDatabase(path)
        try {
            insertDaoHint(db, "old", "MAINNET", "0x0")
            val reader = HistoryRecoveryReader(db.historyRecovery())
            assertTrue(reader.observePresentation("old", "MAINNET").first().isVisible)
            var emissions = 0
            val observation = launch {
                reader.observePresentation("old", "MAINNET").collect { emissions++ }
            }
            // Wait on the actual observed result rather than a fixed sleep.
            while (emissions == 0) kotlinx.coroutines.yield()
            observation.cancelAndJoin()
            val stoppedAt = emissions
            insertDaoHint(db, "old", "MAINNET", "0x1")
            val newScope = reader.observePresentation("new", "TESTNET").first()
            assertFalse(newScope.isVisible)
            assertEquals(stoppedAt, emissions)
            db.close()
            db = createIosPocketNodeCoreDatabase(path)
            val reopened = HistoryRecoveryReader(db.historyRecovery()).observePresentation("old", "MAINNET").first()
            assertEquals(2, reopened.daoHints.size)
            assertFalse(HistoryRecoveryReader(db.historyRecovery()).observePresentation("new", "TESTNET").first().isVisible)
        } finally {
            db.close()
            listOf(path, "$path-wal", "$path-shm").forEach { NSFileManager.defaultManager.removeItemAtPath(it, null) }
        }
    }
}

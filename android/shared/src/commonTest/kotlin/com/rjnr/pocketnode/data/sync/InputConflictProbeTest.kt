package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest

class InputConflictProbeTest {
    private val lock = """{"code_hash":"0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8","hash_type":"type","args":"0x01"}"""
    private val ourTx = """{"cell_deps":[],"inputs":[{"previous_output":{"tx_hash":"0xprev","index":"0x0"}}],"outputs":[],"outputs_data":[],"witnesses":[]}"""
    private val row = PendingBroadcastRecord(
        txHash = "0xours", walletId = "w1", network = "TESTNET", signedTxJson = ourTx, reservedInputs = "[]",
        state = "BROADCAST", submittedAtTipBlock = 1_000L, nullCount = 0, createdAt = 0L, lastCheckedAt = 0L,
    )

    private fun view(hash: String, prevHash: String = "0xprev", prevIndex: String = "0x0") =
        """{"hash":"$hash","version":"0x0","cell_deps":[],"header_deps":[],"inputs":[{"since":"0x0","previous_output":{"tx_hash":"$prevHash","index":"$prevIndex"}}],"outputs":[{"capacity":"0x1","lock":$lock}],"outputs_data":["0x"],"witnesses":[]}"""

    private fun api(
        tip: Long = 1_100L, filtered: Long = 1_100L, spender: String = "0xother", spenderBlock: Long = 1_050L,
        ioType: String = "input", spendsPrev: String = "0xprev", spendsIndex: String = "0x0",
    ) = FakeLightClientApi().apply {
        enqueue("getTipHeader", """{"hash":"0x1","number":"0x${tip.toString(16)}","epoch":"0x0","timestamp":"0x0","parent_hash":"0x0","transactions_root":"0x0","proposals_hash":"0x0","extra_hash":"0x0","dao":"0x0","nonce":"0x0"}""")
        enqueue("getScripts", """[{"script":$lock,"script_type":"lock","block_number":"0x${filtered.toString(16)}"}]""")
        enqueue("getTransaction", """{"transaction":${view("0xprev")},"tx_status":{"status":"committed","block_hash":"0x9"}}""")
        enqueue(
            "getTransactions",
            """{"objects":[{"transaction":${view(spender, prevHash = spendsPrev, prevIndex = spendsIndex)},"block_number":"0x${spenderBlock.toString(16)}","tx_index":"0x0","io_index":"0x0","io_type":"$ioType","io_capacity":"0x1"}],"last_cursor":"0x"}""",
        )
    }

    private suspend fun probe(api: FakeLightClientApi, record: PendingBroadcastRecord = row) =
        LightClientInputConflictProbe(api, Dispatchers.Unconfined, NoopLogger).findConflict(record)

    @Test fun committedSpenderAtLeast24DeepBelowTipIsProof() = runTest {
        assertEquals(InputConflict("0xother", 1_050L), probe(api(tip = 1_074L)))
    }

    @Test fun spenderOnly23DeepIsNoProof() = runTest { assertNull(probe(api(tip = 1_073L))) }

    @Test fun spenderBeyondWhatTheLightClientFilteredIsNoProof() = runTest { assertNull(probe(api(filtered = 1_049L))) }

    @Test fun ourOwnTransactionIsNotAConflict() = runTest { assertNull(probe(api(spender = "0xours"))) }

    @Test fun spendOfADifferentOutpointIsNotAConflict() = runTest { assertNull(probe(api(spendsPrev = "0xelse"))) }

    @Test fun siblingOutputOfTheSameParentIsNotAConflict() = runTest { assertNull(probe(api(spendsIndex = "0x1"))) }

    @Test fun indexIsComparedAsANumber() = runTest {
        assertEquals(InputConflict("0xother", 1_050L), probe(api(spendsIndex = "0x00")))
    }

    @Test fun spenderOlderThanTheLookbackIsNotSearched() = runTest {
        // Sent at block 5000; a spender at block 1 is far older than the 1000 block lookback.
        assertNull(probe(api(tip = 6_000L, filtered = 6_000L, spenderBlock = 1), row.copy(submittedAtTipBlock = 5_000L)))
    }

    @Test fun outputEntriesAreNotSpends() = runTest { assertNull(probe(api(ioType = "output"))) }

    @Test fun unavailableNodeReadsAreNoProof() = runTest { assertNull(probe(FakeLightClientApi())) }
}

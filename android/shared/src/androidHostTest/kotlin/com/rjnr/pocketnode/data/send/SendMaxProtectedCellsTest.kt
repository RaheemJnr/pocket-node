package com.rjnr.pocketnode.data.send

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.models.Cell
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.JniCell
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.transaction.RecipientOutput
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.validation.NetworkValidator
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals

/** Reviewer r2: pipeline MAX (now used by Android) never counts typed, data-bearing, foreign-lock or reserved cells. */
class SendMaxProtectedCellsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val script: Script = WalletDerivation.lockScript(WalletDerivation.publicKey(ByteArray(32) { 1 }))
    private val address = AddressUtils.encode(script, NetworkType.TESTNET)
    private val toAddress = AddressUtils.encode(script.copy(args = "0x" + "bb".repeat(20)), NetworkType.TESTNET)
    private val daoType = Script("0x82d76d1b75fe2fd9a27dfbaa65a039221a380d76c926f378d3f81cf3e7e13f2e", "type", "0x")

    private fun ckb(n: Long) = "0x${(n * 100_000_000L).toString(16)}"
    private class Fixture(val cell: Cell, val data: String)
    private fun fx(b: String, n: Long, lock: Script = script, type: Script? = null, data: String = "0x") =
        Fixture(Cell(OutPoint("0x" + b.repeat(32), "0x0"), ckb(n), "0x100", lock, type, data), data)

    private val plain = fx("aa", 400)
    private val reserved = fx("bb", 300)
    private val fixtures = listOf(
        plain, reserved,
        fx("c1", 10_000, type = daoType, data = "0x0000000000000000"), // DAO deposit
        fx("c2", 10_000, data = "0x01"),                               // data-bearing
        fx("c3", 10_000, type = script),                               // typed (any type)
        fx("c4", 10_000, lock = script.copy(codeHash = "0x" + "42".repeat(32))), // same args, other lock
        fx("c5", 10_000, lock = script.copy(hashType = "data1")),     // same code hash, other hash type
        fx("c6", 10_000, data = ""),                                   // data not observed empty
    )

    private inner class Bridge : FakeLightClientApi() {
        override fun getTipHeader() = LightClientFixtures.TIP_HEADER
        override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? =
            json.encodeToString(JniPagination(fixtures.map {
                JniCell(CellOutput(it.cell.capacity, it.cell.lock, it.cell.type), it.data, it.cell.outPoint, it.cell.blockNumber, "0x0")
            }, null))
        override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? =
            """{"objects":[],"last_cursor":""}"""
    }

    @Test fun maxCountsOnlyUnreservedPlainCellsAndSweepsExactly() = runBlocking<Unit> {
        val api = Bridge()
        val executor = Executors.newFixedThreadPool(4)
        val q = executor.asCoroutineDispatcher()
        try {
            val prefs = FakeSyncPreferences(); val tx = FakeTransactionStore(); val pending = FakePendingBroadcastStore()
            val ledger = LedgerReader(api, FakeBalanceCache(), tx, FakeHeaderCache(), FakeWalletRegistry(),
                FakeSubAccountCandidateStore(), prefs, FakeUiPreferences(), json, NoopLogger, q)
            val pipeline = SendPipeline(api, TransactionBuilder(NetworkValidator()), ledger, pending, tx,
                SyncEngine(api, prefs, json, NoopLogger, queryContext = q),
                SyncCoordinator(FakeWalletRegistry(), FakeSyncProgressStore(), FakeSubAccountCandidateStore(), tx, api, prefs, json, NoopLogger, queryContext = q),
                FakeUiPreferences(), json, NoopLogger, NoDaoRecoveryAdoption, queryContext = q)
            pending.insert(PendingBroadcastRecord(
                txHash = "0x" + "99".repeat(32), walletId = "w1", network = "TESTNET", signedTxJson = "{}",
                reservedInputs = json.encodeToString(listOf(reserved.cell.outPoint)), state = "BROADCASTING",
                submittedAtTipBlock = 100L, nullCount = 0, createdAt = 0L, lastCheckedAt = 0L))
            val ctx = SendContext(NetworkType.TESTNET, "w1", script, { false }, this)
            val max = pipeline.maxSendable(ctx, address, toAddress)
            val expected = TransactionBuilder(NetworkValidator()).calculateMaxSendable(listOf(plain.cell), toAddress)
            assertEquals(expected, max, "MAX must count only the one unreserved plain cell")
            val plan = pipeline.previewTransfer(ctx, address, listOf(RecipientOutput(toAddress, max)))
            assertEquals(listOf(plain.cell.outPoint), plan.selectedCells.map { it.outPoint })
            assertEquals(0L, plan.changeShannons, "a MAX send sweeps with no change")
            assertEquals(400_00000000L, max + plan.feeShannons, "amount + fee is exactly the plain cell")
        } finally { executor.shutdownNow() }
    }
}

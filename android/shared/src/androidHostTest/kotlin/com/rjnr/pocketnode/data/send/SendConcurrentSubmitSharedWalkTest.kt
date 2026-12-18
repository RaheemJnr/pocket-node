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
import com.rjnr.pocketnode.data.gateway.models.Transaction
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.transaction.PrivateKeySigner
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.validation.NetworkValidator
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two submits join one in-flight walk, then take the lock in turn. They must never pick the same input: the
 * reservation filter has to run under the lock, after the first submit has reserved. (The second submit also
 * walks again, because the first changed the held inputs after the shared walk started.)
 */
class SendConcurrentSubmitSharedWalkTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val key = ByteArray(32) { 1 }
    private val script: Script = WalletDerivation.lockScript(WalletDerivation.publicKey(key))
    private val address = AddressUtils.encode(script, NetworkType.TESTNET)
    private val toAddress = AddressUtils.encode(script.copy(args = "0x" + "bb".repeat(20)), NetworkType.TESTNET)

    private fun cell(b: String, ckb: Long) = Cell(OutPoint("0x" + b.repeat(32), "0x0"),
        "0x${(ckb * 100_000_000L).toString(16)}", "0x100", script, null, "0x")

    private inner class Bridge : FakeLightClientApi() {
        val txCalls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val cells = listOf(cell("aa", 400), cell("bb", 300), cell("cc", 500))
        override fun getTipHeader() = LightClientFixtures.TIP_HEADER
        override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? = json.encodeToString(
            JniPagination(cells.map { JniCell(CellOutput(it.capacity, it.lock, it.type), "0x", it.outPoint, it.blockNumber, "0x0") }, null))
        override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
            if (txCalls.getAndIncrement() == 0) { entered.countDown(); check(release.await(30, TimeUnit.SECONDS)) }
            return """{"objects":[],"last_cursor":""}"""
        }
        override fun sendTransaction(txJson: String): String? {
            sent += txJson
            return "\"" + TransactionBuilder(NetworkValidator()).computeTxHash(json.decodeFromString<Transaction>(txJson)) + "\""
        }
    }

    @Test fun twoSubmitsSharingOneWalkNeverSpendTheSameInput() = runBlocking<Unit> {
        val api = Bridge()
        val executor = Executors.newFixedThreadPool(6)
        val q = executor.asCoroutineDispatcher()
        try {
            val prefs = FakeSyncPreferences(); val tx = FakeTransactionStore(); val pending = FakePendingBroadcastStore()
            val ledger = LedgerReader(api, FakeBalanceCache(), tx, FakeHeaderCache(), FakeWalletRegistry(),
                FakeSubAccountCandidateStore(), prefs, FakeUiPreferences(), json, NoopLogger, q)
            val pipeline = SendPipeline(api, TransactionBuilder(NetworkValidator()), ledger, pending, tx,
                SyncEngine(api, prefs, json, NoopLogger, queryContext = q),
                SyncCoordinator(FakeWalletRegistry(), FakeSyncProgressStore(), FakeSubAccountCandidateStore(), tx, api, prefs, json, NoopLogger, queryContext = q),
                FakeUiPreferences(), json, NoopLogger, NoDaoRecoveryAdoption, queryContext = q)
            fun ctx(s: CoroutineScope) = SendContext(NetworkType.TESTNET, "w1", script, { false }, s)
            val a = async(Dispatchers.Default) { pipeline.prepareAndSend(ctx(this), address, toAddress, 100_00000000L, PrivateKeySigner(key.copyOf())) }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            val b = async(Dispatchers.Default) { pipeline.prepareAndSend(ctx(this), address, toAddress, 100_00000000L, PrivateKeySigner(key.copyOf())) }
            delay(300)
            api.release.countDown()
            val ra = a.await(); val rb = b.await()
            assertTrue(ra.isSuccess, "a: ${ra.exceptionOrNull()}"); assertTrue(rb.isSuccess, "b: ${rb.exceptionOrNull()}")
            assertTrue(api.txCalls.get() in 1..2, "the submits shared the first walk (a second one only after the hold change): ${api.txCalls.get()}")
            val inputs = api.sent.map { t -> json.decodeFromString<Transaction>(t).cellInputs.map { it.previousOutput }.toSet() }
            assertEquals(2, inputs.size)
            assertTrue(inputs[0].intersect(inputs[1]).isEmpty(), "same input selected twice: $inputs")
        } finally { api.release.countDown(); executor.shutdownNow() }
    }
}

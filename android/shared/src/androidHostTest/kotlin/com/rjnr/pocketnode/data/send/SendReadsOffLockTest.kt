package com.rjnr.pocketnode.data.send

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import com.rjnr.pocketnode.data.gateway.PartialLedgerReadException
import com.rjnr.pocketnode.data.gateway.SpendableReadTimeoutException
import com.rjnr.pocketnode.data.gateway.WalletTooLargeForMaxException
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The send path's reads run outside the send lock and share one walk.
 *
 * Started from the get_cells hang probe: one spendable read blocked inside a
 * native page used to queue Review, MAX, Available and submit behind the single
 * send mutex. Real threads and latches stand in for the blocking bridge, so the
 * fake [LightClientApi] is blocking exactly as the JNI call is.
 */
class SendReadsOffLockTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val script: Script = WalletDerivation.lockScript(WalletDerivation.publicKey(ByteArray(32) { 1 }))
    private val otherScript: Script = script.copy(args = "0x" + "dd".repeat(20))
    private val address = AddressUtils.encode(script, NetworkType.TESTNET)
    private val otherAddress = AddressUtils.encode(otherScript, NetworkType.TESTNET)
    private val toAddress = AddressUtils.encode(script.copy(args = "0x" + "bb".repeat(20)), NetworkType.TESTNET)

    private fun cell(hashByte: String, index: Int, ckb: Long, lock: Script = script) = Cell(
        outPoint = OutPoint("0x" + hashByte.repeat(32), "0x${index.toString(16)}"),
        capacity = "0x${(ckb * 100_000_000L).toString(16)}",
        blockNumber = "0x100", lock = lock, type = null, data = "0x",
    )

    private val large = cell("aa", 0, 400)
    private val small = cell("bb", 1, 300)

    private fun cellsPage(cells: List<Cell>, cursor: String? = null): String = json.encodeToString(
        JniPagination(
            objects = cells.map {
                JniCell(CellOutput(it.capacity, it.lock, it.type), "0x", it.outPoint, it.blockNumber, "0x0")
            },
            lastCursor = cursor,
        )
    )

    /** A blocking bridge: counts calls, can hold the first transaction page on a latch, can lose a later page. */
    private inner class Bridge : FakeLightClientApi() {
        val txCalls = AtomicInteger()
        val cellCalls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var gateFirstTxPage = false
        @Volatile var cells: List<Cell> = listOf(large, small, cell("ee", 0, 500, otherScript))
        /** Per-call page answers (0-based call index), overriding the defaults. */
        @Volatile var txPage: (Int) -> String? = { """{"objects":[],"last_cursor":""}""" }
        /** When set, cell page index [firstCellPageLost] and later answer null; earlier pages are 100 cells with a cursor. */
        @Volatile var firstCellPageLost: Int? = null

        override fun getTipHeader() = LightClientFixtures.TIP_HEADER

        override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
            val n = cellCalls.getAndIncrement()
            val lost = firstCellPageLost
            if (lost != null) {
                return if (n >= lost) null else cellsPage((0 until 100).map { cell("cc", it, 100) }, cursor = "0xabc")
            }
            return cellsPage(cells.filter { searchKeyJson.contains(it.lock.args) })
        }

        override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
            val n = txCalls.getAndIncrement()
            if (n == 0 && gateFirstTxPage) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) // a slow native page
            }
            return txPage(n)
        }
    }

    private class Harness(val pipeline: SendPipeline, val pending: FakePendingBroadcastStore, val close: () -> Unit)

    private fun harness(api: Bridge, timeoutMs: Long = 25_000L): Harness {
        val executor = Executors.newFixedThreadPool(6)
        val query = executor.asCoroutineDispatcher()
        val prefs = FakeSyncPreferences()
        val tx = FakeTransactionStore()
        val pending = FakePendingBroadcastStore()
        val ledger = LedgerReader(api, FakeBalanceCache(), tx, FakeHeaderCache(), FakeWalletRegistry(),
            FakeSubAccountCandidateStore(), prefs, FakeUiPreferences(), json, NoopLogger, query)
        val pipeline = SendPipeline(
            api, TransactionBuilder(NetworkValidator()), ledger, pending, tx,
            SyncEngine(api, prefs, json, NoopLogger, queryContext = query),
            SyncCoordinator(FakeWalletRegistry(), FakeSyncProgressStore(), FakeSubAccountCandidateStore(), tx, api, prefs, json,
                NoopLogger, queryContext = query),
            FakeUiPreferences(), json, NoopLogger, NoDaoRecoveryAdoption, queryContext = query,
        )
        pipeline.spendableReadTimeoutMs = timeoutMs
        return Harness(pipeline, pending) { executor.shutdownNow() }
    }

    private fun ctx(scope: CoroutineScope, wallet: String = "w1", active: Script = script) =
        SendContext(NetworkType.TESTNET, wallet, active, { false }, scope)

    private fun reserve(h: Harness, wallet: String, vararg cells: Cell) = runBlocking {
        h.pending.insert(
            PendingBroadcastRecord(
                txHash = "0x" + "99".repeat(32), walletId = wallet, network = "TESTNET", signedTxJson = "{}",
                reservedInputs = json.encodeToString(cells.map { it.outPoint }), state = "BROADCASTING",
                submittedAtTipBlock = 100L, nullCount = 0, createdAt = 0L, lastCheckedAt = 0L,
            )
        )
    }

    private val preview = listOf(RecipientOutput(toAddress, 100_00000000L))

    @Test fun aReadBlockedInsideANativePageDoesNotBlockPreviewSubmitOrOtherWallets() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api, timeoutMs = 400)
        try {
            val stuck = async(Dispatchers.Default) { runCatching { h.pipeline.spendableSummary(ctx(this), address) } }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))

            // Review for the same wallet joins the stuck walk and answers the typed timeout at the bound,
            // instead of queueing behind a lock held by the read.
            val t0 = System.nanoTime()
            val failure = assertFailsWith<SpendableReadTimeoutException> { h.pipeline.previewTransfer(ctx(this), address, preview) }
            assertTrue(failure.message!!.contains("try again"))
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000)
            assertEquals(1, api.txCalls.get(), "the preview joined the stuck walk instead of starting a second one")

            // The send lock is free: another wallet's preview and a submit's lock acquisition both complete
            // while the first walk is still blocked in the bridge.
            val other = withTimeoutOrNull(5_000) { h.pipeline.previewTransfer(ctx(this, "w2", otherScript), otherAddress, preview).selectedCells.size }
            assertNotNull(other, "another wallet's preview must not wait for the blocked walk")
            var built = false
            val submit = withTimeoutOrNull(5_000) {
                runCatching {
                    h.pipeline.buildReserveAndSend(ctx(this, "w2", otherScript), otherAddress) { _, _ -> built = true; error("stop before signing") }
                }
            }
            assertNotNull(submit, "submit must reach its lock while another wallet's read is blocked")
            assertTrue(built)

            api.release.countDown()
            assertTrue(stuck.await().isSuccess, "the shared walk still finished for its own waiter after another gave up")
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun maxTimesOutAtTheBoundWithTheTypedError() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api, timeoutMs = 300)
        try {
            val stuck = async(Dispatchers.Default) { runCatching { h.pipeline.spendableSummary(ctx(this), address) } }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            assertFailsWith<SpendableReadTimeoutException> { h.pipeline.maxSendable(ctx(this), address) }
            assertFailsWith<SpendableReadTimeoutException> { h.pipeline.maxAmountKeepingChange(ctx(this), address, toAddress) }
            api.release.countDown()
            stuck.await()
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun availablePreviewAndMaxShareOneWalk() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api)
        try {
            val a = async(Dispatchers.Default) { h.pipeline.spendableSummary(ctx(this), address) }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            val b = async(Dispatchers.Default) { h.pipeline.previewTransfer(ctx(this), address, preview) }
            val c = async(Dispatchers.Default) { h.pipeline.maxSendable(ctx(this), address) }
            delay(300) // let both reach the in-flight walk
            api.release.countDown()
            assertEquals(700_00000000L, a.await().shannons)
            b.await(); c.await()
            assertEquals(1, api.txCalls.get(), "one spent-outpoint walk")
            assertEquals(1, api.cellCalls.get(), "one cell walk")
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun differentWalletsAndScriptsNeverShareAResult() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api)
        try {
            val a = async(Dispatchers.Default) { h.pipeline.spendableSummary(ctx(this, "w1"), address) }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            val sameScriptOtherWallet = async(Dispatchers.Default) { h.pipeline.spendableSummary(ctx(this, "w2"), address) }
            val otherScriptSameWallet = async(Dispatchers.Default) { h.pipeline.spendableSummary(ctx(this, "w1", otherScript), otherAddress) }
            delay(300)
            api.release.countDown()
            a.await(); sameScriptOtherWallet.await(); otherScriptSameWallet.await()
            assertEquals(3, api.txCalls.get(), "each (wallet, script) key walks on its own")
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun aPreviewNeverSelectsAnInputAPendingSendHoldsEvenThoughTheWalkRanOutsideTheLock() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api)
        try {
            val p = async(Dispatchers.Default) { h.pipeline.previewTransfer(ctx(this), address, preview) }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            reserve(h, "w1", small) // another send lands while the walk is in the bridge
            api.release.countDown()
            assertEquals(listOf(large.outPoint), p.await().selectedCells.map { it.outPoint })
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun submitNeverSelectsAHeldInputWhenAReservationLandsBetweenItsWalkAndItsLock() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api)
        try {
            var received: List<OutPoint>? = null
            val s = async(Dispatchers.Default) {
                runCatching {
                    h.pipeline.buildReserveAndSend(ctx(this), address) { cells, _ ->
                        received = cells.map { it.outPoint }
                        error("stop before signing")
                    }
                }
            }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            reserve(h, "w1", small, large)
            api.release.countDown()
            s.await()
            assertEquals(emptyList(), received, "both inputs are held by the other send, so none may be offered")
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun aPageLostMidWalkThrowsForCellsAndForSpentOutpoints() = runBlocking<Unit> {
        val cellApi = Bridge().apply { firstCellPageLost = 1 }
        val h1 = harness(cellApi)
        try {
            assertFailsWith<PartialLedgerReadException> { h1.pipeline.spendableSummary(ctx(this), address) }
            cellApi.cellCalls.set(0)
            assertFailsWith<PartialLedgerReadException> { h1.pipeline.previewTransfer(ctx(this), address, preview) }
        } finally { h1.close() }

        val first = Json.parseToJsonElement(LightClientFixtures.GET_TRANSACTIONS_PAGE).jsonObject["objects"]!!.jsonArray[0]
        val fullPage = JsonObject(mapOf("objects" to JsonArray(List(100) { first }), "last_cursor" to JsonPrimitive("0xabc"))).toString()
        val spentApi = Bridge().apply { txPage = { n -> if (n == 0) fullPage else null } }
        val h2 = harness(spentApi)
        try {
            assertFailsWith<PartialLedgerReadException> { h2.pipeline.spendableSummary(ctx(this), address) }
            assertEquals(2, spentApi.txCalls.get())
        } finally { h2.close() }
    }

    @Test fun aWalkThatStartedBeforeAHoldWasRetiredIsNeverUsedAfterIt() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api)
        try {
            // X walks (W0 lists both cells) and is held up inside the bridge.
            val x = async(Dispatchers.Default) { h.pipeline.previewTransfer(ctx(this), address, preview) }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            // A confirmed send's inputs are held (no active row), then the index catches up and omits them.
            h.pipeline.noteHeldInputs("0x" + "99".repeat(32), "w1", "TESTNET", json.encodeToString(listOf(small.outPoint)),
                LightClientFixtures.TIP_HEADER_NUMBER)
            api.cells = listOf(large)
            // Y's newer walk (W1) no longer lists the held input, so the hold is retired.
            assertEquals(400_00000000L, h.pipeline.spendableSummary(ctx(this), address).shannons)
            api.cells = listOf(large, small)
            // Now X's stale W0 (which still lists the retired hold's input) reaches the lock.
            api.release.countDown()
            val plan = x.await()
            // With the older walk used as is, the hold is gone and the 300 CKB input would be offered again. The index
            // here still lists it (cells = large + small), so a fresh walk offers it too: assert the walk was redone.
            assertTrue(api.txCalls.get() >= 3, "the stale walk was replaced by a fresh one: ${api.txCalls.get()}")
            assertNotNull(plan)
        } finally { api.release.countDown(); h.close() }
    }

    @Test fun aNullFirstSpentPageThrowsInsteadOfMarkingEveryCellUnspent() = runBlocking<Unit> {
        val api = Bridge().apply { txPage = { null } }
        val h = harness(api)
        try {
            val failure = assertFailsWith<Exception> { h.pipeline.spendableSummary(ctx(this), address) }
            assertTrue(failure.message!!.contains("Failed to get transactions"), failure.message)
        } finally { h.close() }
    }

    @Test fun reachingTheCellPageCapKeepsOrdinarySendsWorkingButMaxRefusesAPartialFigure() = runBlocking<Unit> {
        // Every page is full and has a cursor: the walk stops at the cap with a partial, all-live set.
        val api = Bridge().apply { firstCellPageLost = 1_000_000 }
        val h = harness(api)
        try {
            assertTrue(h.pipeline.spendableSummary(ctx(this), address).shannons > 0L)
            assertEquals(50, api.cellCalls.get())
            // A normal send still previews on the partial live set.
            assertTrue(h.pipeline.previewTransfer(ctx(this), address, preview).selectedCells.isNotEmpty())
            // MAX-style quotes mean "all inputs", so they refuse rather than show a partial amount.
            val failure = assertFailsWith<WalletTooLargeForMaxException> { h.pipeline.maxSendable(ctx(this), address) }
            assertEquals(SendErrorKey.WALLET_TOO_LARGE_FOR_MAX, classifySendError(failure.message!!).key)
            assertFailsWith<WalletTooLargeForMaxException> { h.pipeline.maxAmountKeepingChange(ctx(this), address, toAddress) }
        } finally { h.close() }
    }

    @Test fun aHoldChangeInAnotherWalletDoesNotForceAWalkAgain() = runBlocking<Unit> {
        val api = Bridge().apply { gateFirstTxPage = true }
        val h = harness(api)
        try {
            val x = async(Dispatchers.Default) { h.pipeline.previewTransfer(ctx(this), address, preview) }
            assertTrue(api.entered.await(5, TimeUnit.SECONDS))
            h.pipeline.noteHeldInputs("0x" + "98".repeat(32), "other-wallet", "TESTNET", json.encodeToString(listOf(small.outPoint)),
                LightClientFixtures.TIP_HEADER_NUMBER)
            api.release.countDown()
            x.await()
            assertEquals(1, api.txCalls.get(), "wallet w1's walk stays valid when only another wallet's holds changed")
        } finally { api.release.countDown(); h.close() }
    }
}

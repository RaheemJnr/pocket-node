package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.*
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.*

/**
 * Public #189: no light client call may run on the caller's (Main) thread, and
 * a refresh must not re-fetch transactions whose block is already cached.
 *
 * "Main" is a named single thread. The fake bridge records every call that
 * lands on it, because an assertion thrown inside the bridge would be
 * swallowed by the reader's own runCatching.
 */
class LedgerReaderMainThreadTest {
    private val script = Script(Script.SECP256K1_CODE_HASH, "type", LightClientFixtures.LOCK_ARGS)
    private val json = Json { ignoreUnknownKeys = true }

    private fun reader(
        api: LightClientApi,
        query: kotlin.coroutines.CoroutineContext,
        store: TransactionStore,
        headers: FakeHeaderCache = FakeHeaderCache(),
    ) = LedgerReader(
        api, FakeBalanceCache(), store, headers, FakeWalletRegistry(),
        FakeSubAccountCandidateStore(), FakeSyncPreferences(), FakeUiPreferences(),
        json, NoopLogger, query,
    )

    /** One `TxWithCell` per hash, cloned from the recorded fixture. */
    private fun page(count: Int): String {
        val fixture = json.parseToJsonElement(LightClientFixtures.GET_TRANSACTIONS_PAGE).jsonObject
        val template = fixture.getValue("objects").jsonArray.first().jsonObject
        val objects = (0 until count).map { i ->
            val hash = "0x" + i.toString(16).padStart(64, '0')
            val tx = template.getValue("transaction").jsonObject
            JsonObject(template + ("transaction" to JsonObject(tx + ("hash" to JsonPrimitive(hash)))))
        }
        return JsonObject(mapOf("last_cursor" to JsonPrimitive("0xc0"), "objects" to JsonArray(objects))).toString()
    }

    private class RecordingApi(
        private val txPage: String,
        private val mainName: String,
        private val tip: String = LightClientFixtures.TIP_HEADER,
    ) : FakeLightClientApi() {
        val onMain: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val getTransactionCalls = java.util.concurrent.atomic.AtomicInteger()

        private fun guard(name: String) {
            if (Thread.currentThread().name.startsWith(mainName)) onMain += name
        }

        override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String {
            guard("getTransactions")
            return if (cursor == null) txPage else """{"objects":[],"last_cursor":""}"""
        }
        override fun getTipHeader(): String? { guard("getTipHeader"); return tip }
        override fun getTransaction(hash: String): String? {
            guard("getTransaction"); getTransactionCalls.incrementAndGet()
            return LightClientFixtures.GET_TRANSACTION_COMMITTED
        }
        override fun getHeader(hash: String): String? { guard("getHeader"); return LightClientFixtures.HEADER_BLOCK_12 }
        override fun fetchHeader(hash: String): String? { guard("fetchHeader"); return null }
        override fun getHistorySnapshot(scriptJson: String): String? { guard("getHistorySnapshot"); return null }
        override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
            guard("getCells"); return LightClientFixtures.GET_CELLS_PAGE
        }
        override fun getCellsCapacity(searchKeyJson: String): String? {
            guard("getCellsCapacity"); return LightClientFixtures.CELLS_CAPACITY
        }
    }

    private fun threads(block: suspend (main: kotlin.coroutines.CoroutineContext, query: kotlin.coroutines.CoroutineContext) -> Unit) {
        val mainPool = Executors.newSingleThreadExecutor { Thread(it, MAIN) }
        val queryPool = Executors.newSingleThreadExecutor { Thread(it, "ledger-query") }
        try {
            runBlocking { block(mainPool.asCoroutineDispatcher(), queryPool.asCoroutineDispatcher()) }
        } finally {
            mainPool.shutdownNow(); queryPool.shutdownNow()
        }
    }

    @Test fun `getTransactions and getTransactionStatus never touch the bridge on the caller thread`() = threads { main, query ->
        val api = RecordingApi(page(5), MAIN)
        val ledger = reader(api, query, RoomKmpTransactionStore(FakeTransactionRoomDao()))
        withContext(main) {
            assertTrue(Thread.currentThread().name.startsWith(MAIN))
            ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow()
            ledger.getTransactionStatus("0xa6789f42b0568b1872e5a5858f0c42148dd8d313f844252f5fe3dfe556958ba9").getOrThrow()
            ledger.fetchAllSpentOutpoints(json.encodeToString(com.rjnr.pocketnode.data.gateway.models.JniSearchKey.serializer(),
                com.rjnr.pocketnode.data.gateway.models.JniSearchKey(script = script)))
        }
        assertTrue(api.getTransactionCalls.get() > 0, "the guard must actually exercise getTransaction")
        assertEquals(emptyList(), api.onMain.toList(), "bridge calls that ran on the main thread")
    }

    @Test fun `the balance rescue walk stays off the caller thread too`() = threads { main, query ->
        val api = RecordingApi(page(1), MAIN)
        val ledger = reader(api, query, RoomKmpTransactionStore(FakeTransactionRoomDao()))
        val address = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(script, NetworkType.TESTNET)
        withContext(main) {
            ledger.readBalance(address, script, NetworkType.TESTNET, "wallet", { false }, mutableSetOf(), {}, {})
        }
        assertEquals(emptyList(), api.onMain.toList(), "bridge calls that ran on the main thread")
    }

    @Test fun `second refresh over 2000 cached transactions fetches none of them again`() = threads { main, query ->
        val api = RecordingApi(page(2_000), MAIN)
        val ledger = reader(api, query, RoomKmpTransactionStore(FakeTransactionRoomDao()))
        withContext(main) {
            ledger.getTransactions(script, "wallet", NetworkType.TESTNET, limit = 50).getOrThrow()
        }
        assertEquals(2_000, api.getTransactionCalls.get(), "first refresh resolves every new transaction once")

        api.getTransactionCalls.set(0)
        val second = withContext(main) {
            ledger.getTransactions(script, "wallet", NetworkType.TESTNET, limit = 50).getOrThrow()
        }
        assertEquals(0, api.getTransactionCalls.get(), "known transactions must not be re-fetched")
        assertEquals(50, second.items.size)
        // Values still come from the cache row, not a blank fallback.
        assertTrue(second.items.all { it.blockHash != "0x0" && it.blockTimestampHex != null })
        assertEquals(emptyList(), api.onMain.toList())
    }

    @Test fun `a reorged block number re-resolves the transaction`() = threads { main, query ->
        val api = RecordingApi(page(3), MAIN)
        val dao = FakeTransactionRoomDao()
        val ledger = reader(api, query, RoomKmpTransactionStore(dao))
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        // Same hashes, now reported in a different block: the cached block is not trusted.
        dao.rows.replaceAll { it.copy(blockNumber = "0x999") }
        api.getTransactionCalls.set(0)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        assertEquals(3, api.getTransactionCalls.get())
    }

    @Test fun `a block replaced at the same height is re-resolved once and then trusted again`() = threads { main, query ->
        val api = RecordingApi(page(3), MAIN)
        val dao = FakeTransactionRoomDao()
        val ledger = reader(api, query, RoomKmpTransactionStore(dao))
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        // The cache row now names a different block at the same height; the header cache holds the real one.
        val orphan = "0x" + "11".repeat(32)
        dao.rows.replaceAll { it.copy(blockHash = orphan) }

        api.getTransactionCalls.set(0)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        assertEquals(3, api.getTransactionCalls.get(), "a replaced block is re-resolved")
        assertTrue(dao.rows.none { it.blockHash == orphan }, "the rows were rewritten with the canonical hash")

        api.getTransactionCalls.set(0)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        assertEquals(0, api.getTransactionCalls.get(), "rewritten once, not on every refresh")
    }

    @Test fun `a deep row the header cache cannot vouch for is re-resolved, then trusted once cached`() = threads { main, query ->
        val api = RecordingApi(page(3), MAIN)
        val headers = FakeHeaderCache()
        val ledger = reader(api, query, RoomKmpTransactionStore(FakeTransactionRoomDao()), headers)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }

        headers.headers.clear() // evicted, or never cached
        api.getTransactionCalls.set(0)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        // The first tx re-resolves and caches the shared block header; the rest then match it.
        assertEquals(1, api.getTransactionCalls.get(), "no header to vouch for the row: fail closed, once per block")

        api.getTransactionCalls.set(0)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        assertEquals(0, api.getTransactionCalls.get(), "the re-resolution cached the header again")
    }

    @Test fun `rows inside the reorg window are re-resolved on every refresh`() = threads { main, query ->
        // Tip 0x18 is 12 blocks above the transactions' block 0xc: inside the 24-block window.
        val shallowTip = LightClientFixtures.TIP_HEADER.replace("0x156445e", "0x18")
        val api = RecordingApi(page(3), MAIN, shallowTip)
        val ledger = reader(api, query, RoomKmpTransactionStore(FakeTransactionRoomDao()))
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        api.getTransactionCalls.set(0)
        withContext(main) { ledger.getTransactions(script, "wallet", NetworkType.TESTNET).getOrThrow() }
        assertEquals(3, api.getTransactionCalls.get())
    }

    private companion object {
        const val MAIN = "fake-main"
    }
}

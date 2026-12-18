package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.gateway.models.JniSearchKey
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The app-side spent-outpoint history walk runs only while the light client's
 * spent-cell repair is pending for the script, or its status is unknown.
 */
class SpentWalkSkipTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val script = Script(
        codeHash = Script.SECP256K1_CODE_HASH,
        hashType = "type",
        args = LightClientFixtures.LOCK_ARGS,
    )
    private val searchKey = JniSearchKey(script = script)

    private fun reader(api: FakeLightClientApi) = LedgerReader(
        lightClient = api,
        balanceCache = FakeBalanceCache(),
        transactionStore = FakeTransactionStore(),
        headerCache = FakeHeaderCache(),
        walletRegistry = FakeWalletRegistry(),
        candidates = FakeSubAccountCandidateStore(),
        syncPreferences = FakeSyncPreferences(),
        uiPreferences = FakeUiPreferences(),
        json = json,
        logger = NoopLogger,
    )

    private fun scriptsJson(field: String?, args: String = script.args) =
        """[{"script":{"code_hash":"${script.codeHash}","hash_type":"type","args":"$args"},""" +
            """"script_type":"lock","block_number":"0x1"${field?.let { ",$it" } ?: ""}}]"""

    private fun api(scripts: String?, txPage: String = LightClientFixtures.GET_TRANSACTIONS_PAGE) =
        FakeLightClientApi()
            .enqueue("getScripts", scripts)
            .enqueue("getCellsCapacity", LightClientFixtures.CELLS_CAPACITY)
            .enqueue("getCells", LightClientFixtures.GET_CELLS_PAGE)
            .enqueue("getTransactions", txPage)

    private suspend fun balance(api: FakeLightClientApi) = reader(api).readBalance(
        address = ADDRESS,
        script = script,
        network = NetworkType.TESTNET,
        walletId = "w1",
        isSyncing = { false },
        rescanAttempted = mutableSetOf(),
        emitCached = {},
        requestPartialRescan = {},
    ).getOrThrow().capacity

    @Test
    fun `walk is skipped when the repair is done`() = runTest {
        val api = api(scriptsJson("\"repair_pending\":false"))
        reader(api).getCells(script, limit = 2).getOrThrow()
        assertTrue(api.callsTo("getTransactions").isEmpty())
    }

    @Test
    fun `walk runs when the repair is pending`() = runTest {
        val api = api(scriptsJson("\"repair_pending\":true"))
        reader(api).getCells(script, limit = 2).getOrThrow()
        assertTrue(api.callsTo("getTransactions").isNotEmpty())
    }

    @Test
    fun `walk runs when the status is unknown`() = runTest {
        val unknown = listOf(
            "null" to null,
            "field missing (older library)" to scriptsJson(null),
            "script not listed" to scriptsJson("\"repair_pending\":false", args = "0xdeadbeef"),
            "unparseable" to "not json",
        )
        for ((label, payload) in unknown) {
            val api = api(payload)
            reader(api).getCells(script, limit = 2).getOrThrow()
            assertTrue(api.callsTo("getTransactions").isNotEmpty(), "walk must run for: $label")
        }
    }

    /**
     * The same wallet, one cell spent. While the repair is pending the light
     * client may still serve that cell and the walk removes it. Once the repair
     * is done the light client no longer serves it, so the walk is not needed.
     * Both modes must report the same balance.
     */
    @Test
    fun `balance is identical when a spent cell is removed by the walk or absent from get cells`() = runTest {
        val unspentOnly = json.parseToJsonElement(LightClientFixtures.GET_CELLS_PAGE).jsonObject.let { page ->
            JsonObject(page + ("objects" to JsonArray(page.getValue("objects").jsonArray.drop(1)))).toString()
        }
        val pendingApi = FakeLightClientApi()
            .enqueue("getScripts", scriptsJson("\"repair_pending\":true"))
            .enqueue("getCellsCapacity", LightClientFixtures.CELLS_CAPACITY)
            .enqueue("getCells", LightClientFixtures.GET_CELLS_PAGE)
            .enqueue("getTransactions", LedgerReaderTest.SPENDS_FIRST_RECORDED_CELL)
        val doneApi = FakeLightClientApi()
            .enqueue("getScripts", scriptsJson("\"repair_pending\":false"))
            .enqueue("getCellsCapacity", LightClientFixtures.CELLS_CAPACITY)
            .enqueue("getCells", unspentOnly)
            .enqueue("getTransactions", LedgerReaderTest.SPENDS_FIRST_RECORDED_CELL)

        val walked = balance(pendingApi)
        val skipped = balance(doneApi)

        // The ascending one-page probe of the zero-cell rescue is not the spent walk.
        fun walks(api: FakeLightClientApi) = api.callsTo("getTransactions").count { it.args[1] == "desc" }
        assertTrue(walks(pendingApi) > 0)
        assertEquals(0, walks(doneApi))
        assertEquals("0x${LightClientFixtures.GET_CELLS_SECOND_CAPACITY.toString(16)}", walked)
        assertEquals(walked, skipped)
    }

    @Test
    fun `a pending repair still removes a spent cell the walk finds`() = runTest {
        val api = api(scriptsJson("\"repair_pending\":true"), LedgerReaderTest.SPENDS_BOTH_RECORDED_CELLS)
        assertEquals("0x0", balance(api))
    }

    @Test
    fun `done is cached so later reads add no status call and pending is asked again`() = runTest {
        val doneApi = FakeLightClientApi().enqueue("getScripts", scriptsJson("\"repair_pending\":false"))
        val done = SpentFilterPolicy(doneApi, json, NoopLogger)
        assertFalse(done.needsSpentWalk(searchKey))
        assertFalse(done.needsSpentWalk(searchKey))
        assertEquals(1, doneApi.callsTo("getScripts").size)

        val pendingApi = FakeLightClientApi().enqueue("getScripts", scriptsJson("\"repair_pending\":true"))
        val pending = SpentFilterPolicy(pendingApi, json, NoopLogger)
        assertTrue(pending.needsSpentWalk(searchKey))
        assertTrue(pending.needsSpentWalk(searchKey))
        assertEquals(2, pendingApi.callsTo("getScripts").size)
    }

    private companion object {
        const val ADDRESS = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqmfjggsjmwmnglywx36zw6z0jwd8g80pcgtzupsz"
    }
}

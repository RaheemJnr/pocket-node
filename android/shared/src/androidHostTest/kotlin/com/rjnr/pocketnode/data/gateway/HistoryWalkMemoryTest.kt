package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.gateway.models.CellDep
import com.rjnr.pocketnode.data.gateway.models.CellInput
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Home ran out of memory for a wallet with large past sends. The light client
 * returns one entry per cell interaction, each carrying the FULL transaction, so
 * a tx spending K of our cells arrived K times and the walk held every copy
 * (about K squared). These drive the real [LedgerReader] with pages shaped like
 * the bridge's and measure what the walk holds when it reaches the last page.
 */
class HistoryWalkMemoryTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Script(Script.SECP256K1_CODE_HASH, "type", LightClientFixtures.LOCK_ARGS)
    private val other = Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "cd".repeat(20))
    private fun h(i: Int, salt: Int) = "0x" + "%064x".format(i.toLong() * 7919 + salt)
    private val dep = CellDep(OutPoint(h(1, 9), "0x0"), "dep_group")
    private val sig = "0x55000000100000005500000055000000410000" + "11".repeat(65)

    private fun tx(hash: String, inputs: Int, outputs: Int) = JniTransactionView(
        hash = hash, version = "0x0", cellDeps = listOf(dep), headerDeps = emptyList(),
        inputs = List(inputs) { CellInput("0x0", OutPoint(h(it, hash.hashCode()), "0x${(it % 3).toString(16)}")) },
        outputs = List(outputs) { CellOutput("0x" + (6_100_000_000L + it).toString(16), if (it == 0) lock else other) },
        outputsData = List(outputs) { "0x" },
        witnesses = List(inputs) { if (it == 0) sig else "0x" },
    )

    /** Interactions as the light client returns them: one entry per cell touch, each with the FULL tx. */
    private fun history(simpleTxs: Int, consolidations: List<Int>): List<JniTxWithCell> {
        val out = mutableListOf<JniTxWithCell>()
        var block = 18_000_000L
        consolidations.forEachIndexed { ci, k ->
            val t = tx(h(1_000_000 + ci, 3), inputs = k, outputs = 1)
            repeat(k) { i -> out += JniTxWithCell(t, "0x" + block.toString(16), "0x1", "0x" + i.toString(16), "input", "0x16bcc41e9") }
            out += JniTxWithCell(t, "0x" + block.toString(16), "0x1", "0x0", "output", "0x16bcc41e9"); block++
        }
        repeat(simpleTxs) { n ->
            val t = tx(h(n, 5), inputs = 1, outputs = 2)
            out += JniTxWithCell(t, "0x" + block.toString(16), "0x1", "0x0", "input", "0x16bcc41e9")
            out += JniTxWithCell(t, "0x" + block.toString(16), "0x1", "0x1", "output", "0x16bcc41e9"); block++
        }
        return out
    }

    private fun usedAfterGc(): Long {
        repeat(4) { System.gc(); Thread.sleep(30) }
        val r = Runtime.getRuntime(); return r.totalMemory() - r.freeMemory()
    }

    /** Serves [pages] by cursor and records the heap held when the LAST page is requested. */
    private class PagedApi(val pages: List<String>) : FakeLightClientApi() {
        var heapAtLastPage = 0L
        var gc: () -> Long = { 0L }
        override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
            val idx = cursor?.removePrefix("c")?.toInt()?.plus(1) ?: 0
            if (idx == pages.size - 1) heapAtLastPage = gc()
            return pages.getOrNull(idx)
        }
    }

    private fun reader(api: LightClientApi) = LedgerReader(
        api, FakeBalanceCache(), FakeTransactionStore(), FakeHeaderCache(), FakeWalletRegistry(),
        FakeSubAccountCandidateStore(), FakeSyncPreferences(), FakeUiPreferences(), json, NoopLogger,
    )

    private data class Held(val interactions: Int, val jsonKb: Long, val historyKb: Long, val spentKb: Long)

    private fun measure(label: String, simple: Int, consolidations: List<Int>): Held = runBlocking {
        val all = history(simple, consolidations)
        val pages = all.chunked(100).mapIndexed { i, objs ->
            // The last page must be full-size-agnostic: an empty cursor ends the walk.
            json.encodeToString(JniPagination(objs, if (objs.size < 100) "" else "c$i"))
        }
        val api = PagedApi(pages).also { it.gc = ::usedAfterGc }
        val searchKey = json.encodeToString(com.rjnr.pocketnode.data.gateway.models.JniSearchKey(script = lock))

        var base = usedAfterGc()
        reader(api).getTransactions(activeScript = lock, activeWalletId = "w", network = NetworkType.TESTNET).getOrThrow()
        // The last page was reached, so the number below is what the whole walk held.
        assertTrue(api.heapAtLastPage > 0, "$label: the transaction walk never reached its last page")
        val history = api.heapAtLastPage - base

        api.heapAtLastPage = 0L
        base = usedAfterGc()
        val spent = reader(api).fetchAllSpentOutpoints(searchKey)
        assertTrue(api.heapAtLastPage > 0, "$label: the spent walk never reached its last page")
        val spentHeld = api.heapAtLastPage - base
        assertTrue(spent.isNotEmpty())

        val held = Held(all.size, pages.sumOf { it.length.toLong() } / 1024, history / 1024, spentHeld / 1024)
        println("HISTORYWALK $label interactions=${held.interactions} jsonKB=${held.jsonKb} heldByTxWalkKB=${held.historyKb} heldBySpentWalkKB=${held.spentKb}")
        held
    }

    @Test
    fun `a wallet with three 300-input sends holds only a few MB while walking its history`() {
        val held = measure("300 simple + three 300-input", 300, listOf(300, 300, 300))
        // About 84 MB per walk before one shared, slimmed tx per hash.
        assertTrue(held.historyKb < 8 * 1024, "transaction walk held ${held.historyKb} KB")
        assertTrue(held.spentKb < 8 * 1024, "spent walk held ${held.spentKb} KB")
    }

    @Test
    fun `a wallet with a 1000-input send holds only a few MB while walking its history`() {
        val held = measure("300 simple + one 1000-input", 300, listOf(1000))
        // Was about 303 MB for the transaction walk before one shared, slimmed tx per hash.
        assertTrue(held.historyKb < 8 * 1024, "transaction walk held ${held.historyKb} KB")
        // The spent-set walk only needs outpoint strings and drops each page.
        assertTrue(held.spentKb < 8 * 1024, "spent walk held ${held.spentKb} KB")
    }

    @Test
    fun `the spent set is the same after streaming as over the full walk`() = runBlocking {
        val all = history(300, listOf(250, 40))
        val pages = all.chunked(100).mapIndexed { i, objs ->
            json.encodeToString(JniPagination(objs, if (objs.size < 100) "" else "c$i"))
        }
        val searchKey = json.encodeToString(com.rjnr.pocketnode.data.gateway.models.JniSearchKey(script = lock))
        val streamed = reader(PagedApi(pages)).fetchAllSpentOutpoints(searchKey)
        assertEquals(spentOutpointsOf(all), streamed)
    }
}

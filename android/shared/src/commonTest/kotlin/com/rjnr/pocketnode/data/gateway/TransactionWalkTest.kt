package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.models.CellDep
import com.rjnr.pocketnode.data.gateway.models.CellInput
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression guard for the #386/#388 pagination-boundary bug class, verified
 * independently by a Nervos tester (yanli): "the actual trigger is the fixed
 * first-page limit of 100 cells/transactions. A 200-cell mock dataset already
 * reproduces the same failure mode deterministically." The failure was
 * computing balance / spent-set / transaction net from a SINGLE page, so a
 * transaction whose interactions straddle the 100-item boundary was scored
 * from partial data — wrong amount, even wrong send/receive direction.
 *
 * These lock in the fix: the walk collects every page before any computation,
 * and the net/spent computations are correct over the complete set.
 */
class TransactionWalkTest {

    private fun view(hash: String) = JniTransactionView(
        hash = hash, version = "0x0", cellDeps = emptyList(), headerDeps = emptyList(),
        inputs = listOf(CellInput(previousOutput = OutPoint(hash, "0x0"))),
        outputs = emptyList(), outputsData = emptyList(), witnesses = emptyList(),
    )

    private fun interaction(txHash: String, ioType: String, capacityShannons: Long) = JniTxWithCell(
        transaction = view(txHash),
        blockNumber = "0x1", txIndex = "0x0", ioIndex = "0x0",
        ioType = ioType, ioCapacity = "0x${capacityShannons.toString(16)}",
    )

    private fun page(items: List<JniTxWithCell>, cursor: String?) = JniPagination(items, cursor)

    // --- walkAllPages: the walk must not stop at the first page ---

    @Test
    fun `walk collects every page across the 100 item boundary`() = runTest {
        // 200 interactions split into two full pages, exactly yanli's repro.
        val p1 = (0 until 100).map { interaction("0x${it}", "output", 1) }
        val p2 = (100 until 200).map { interaction("0x${it}", "output", 1) }
        var call = 0
        val result = walkAllPages(pageLimit = 100, maxPages = 200) { cursor ->
            when (call++) {
                0 -> page(p1, "0xcursor").also { assertEquals(null, cursor) }
                1 -> page(p2, null).also { assertEquals("0xcursor", cursor) }
                else -> null
            }
        }
        assertEquals(200, result.items.size)
        assertEquals(2, result.pagesWalked)
        assertFalse(result.hitCap)
    }

    @Test
    fun `walk stops early on a short page`() = runTest {
        val result = walkAllPages(pageLimit = 100, maxPages = 200) { _ ->
            page((0 until 40).map { interaction("0x$it", "output", 1) }, "0xstillhascursor")
        }
        assertEquals(40, result.items.size)
        assertEquals(1, result.pagesWalked) // size < limit ⇒ last page
    }

    @Test
    fun `walk stops at the runaway cap and flags it`() = runTest {
        // Never-ending cursor: the cap must bound it and report the truncation.
        val result = walkAllPages(pageLimit = 100, maxPages = 3) { _ ->
            page((0 until 100).map { interaction("0x$it", "output", 1) }, "0xnever-empty")
        }
        assertEquals(3, result.pagesWalked)
        assertTrue(result.hitCap)
    }

    @Test
    fun `walk stops on a null page JNI failure`() = runTest {
        val result = walkAllPages<JniTxWithCell>(pageLimit = 100, maxPages = 200) { _ -> null }
        assertTrue(result.items.isEmpty())
    }

    @Test
    fun `short final page at the budget is complete not capped`() = runTest {
        val result = walkAllPages<JniTxWithCell>(100, 1) { page(emptyList(), null) }
        assertFalse(result.hitCap)
        assertTrue(result.complete)
    }

    @Test
    fun `middle failure and full page missing cursor never prove completion`() = runTest {
        var calls = 0
        val middleFailure = walkAllPages(1, 5) { if (calls++ == 0) page(listOf(interaction("h", "output", 1)), "cursor") else null }
        assertFalse(middleFailure.complete)
        assertFalse(middleFailure.hitCap)
        val missingCursor = walkAllPages(1, 5) { page(listOf(interaction("h", "output", 1)), null) }
        assertFalse(missingCursor.complete)
        val capped = walkAllPages(1, 1) { page(listOf(interaction("h", "output", 1)), "cursor") }
        assertFalse(capped.complete)
        assertTrue(capped.hitCap)
    }

    @Test
    fun `a lost page after the first throws when asked to fail on it`() = runTest {
        var calls = 0
        kotlin.test.assertFailsWith<PartialLedgerReadException> {
            walkAllPages(1, 5, failOnLostPage = true) { if (calls++ == 0) page(listOf(interaction("h", "output", 1)), "cursor") else null }
        }
        // A null FIRST page throws too: an empty set would mark every cell unspent.
        kotlin.test.assertFailsWith<PartialLedgerReadException> {
            walkAllPages<JniTxWithCell>(1, 5, failOnLostPage = true) { null }
        }
        // The history walk does not opt in and keeps ending quietly.
        assertEquals(0, walkAllPages<JniTxWithCell>(1, 5) { null }.items.size)
    }

    // --- netShannonsByTx: correct over the COMPLETE set ---

    @Test
    fun `boundary straddling transaction nets correctly from the full walk`() {
        // Tx T's input lands on page 1, its change output on page 2. Scored
        // from either page alone it looks like a +95k receive or a -100k send;
        // only the complete set gives the true -5k net (amount sent + fee).
        val inputOnPage1 = interaction("0xT", "input", 100_000)
        val changeOnPage2 = interaction("0xT", "output", 95_000)
        val net = netShannonsByTx(listOf(inputOnPage1, changeOnPage2))
        assertEquals(-5_000L, net["0xT"])
    }

    @Test
    fun `net groups independent transactions separately`() {
        val net = netShannonsByTx(
            listOf(
                interaction("0xA", "output", 500),   // receive
                interaction("0xB", "input", 300),     // send
                interaction("0xB", "output", 100),    // its change
            )
        )
        assertEquals(500L, net["0xA"])
        assertEquals(-200L, net["0xB"])
    }

    // --- spentOutpointsOf: collects from the full set ---

    @Test
    fun `spent outpoints are collected across both pages`() {
        val all = listOf(
            interaction("0xtx1", "input", 1),
            interaction("0xtx2", "input", 1),
        )
        val spent = spentOutpointsOf(all)
        assertTrue(spent.contains("0xtx1:0x0"))
        assertTrue(spent.contains("0xtx2:0x0"))
        assertEquals(2, spent.size)
    }

    // --- walkUntil: newest-first down to a watermark, never splitting a block ---

    private fun atBlock(txHash: String, block: Long, ioIndex: Int = 0) = JniTxWithCell(
        transaction = view(txHash),
        blockNumber = "0x${block.toString(16)}", txIndex = "0x0", ioIndex = "0x${ioIndex.toString(16)}",
        ioType = "output", ioCapacity = "0x1",
    )

    private fun blockNumberOf(item: JniTxWithCell) = item.blockNumber.removePrefix("0x").toLong(16)

    /** Pages of [pageSize] over [rows] (already newest first), cursor = next offset, like the node. */
    private fun pager(
        rows: List<JniTxWithCell>,
        pageSize: Int,
        calls: MutableList<String?> = mutableListOf(),
    ): suspend (String?) -> JniPagination<JniTxWithCell>? = { cursor ->
        calls += cursor
        val from = cursor?.toInt() ?: 0
        val items = rows.drop(from).take(pageSize)
        JniPagination(items, (from + items.size).toString())
    }

    private fun blocksOf(items: List<JniTxWithCell>) = items.map { blockNumberOf(it) }

    @Test
    fun walkUntilStopsAtWatermarkWithoutSplittingBlocks() = runTest {
        // Page size 3. Block 8 straddles the first page boundary and block 7 sits at the watermark.
        val rows = listOf(
            atBlock("0xa", 9), atBlock("0xb", 9, 1), atBlock("0xc", 8),
            atBlock("0xd", 8, 1), atBlock("0xe", 7), atBlock("0xf", 7, 1),
            atBlock("0x10", 6), atBlock("0x11", 5), atBlock("0x12", 5, 1),
        )
        val calls = mutableListOf<String?>()
        val result = walkUntil(3, 10, 7, ::blockNumberOf, pager(rows, 3, calls))

        assertEquals(listOf(9L, 9L, 8L, 8L), blocksOf(result.items), "both rows of block 8 are kept, nothing at or below 7")
        assertEquals(2, result.pagesWalked)
        assertEquals(listOf(null, "3"), calls, "the walk stops at the page holding the watermark")
        assertTrue(result.complete)
        assertFalse(result.hitCap)
    }

    @Test
    fun walkUntilWithNothingAboveTheWatermarkReadsOnePage() = runTest {
        val rows = listOf(atBlock("0xa", 7), atBlock("0xb", 6))
        val result = walkUntil(3, 10, 7, ::blockNumberOf, pager(rows, 3))
        assertTrue(result.items.isEmpty())
        assertEquals(1, result.pagesWalked)
        assertTrue(result.complete)
    }

    @Test
    fun walkUntilCapDropsTheLastBlockAndIsIncomplete() = runTest {
        // The cap lands inside block 8: its remaining rows may be on the next page, so it is dropped whole.
        val rows = listOf(atBlock("0xa", 9), atBlock("0xb", 9, 1), atBlock("0xc", 8), atBlock("0xd", 8, 1), atBlock("0xe", 1))
        val result = walkUntil(3, 1, 0, ::blockNumberOf, pager(rows, 3))
        assertEquals(listOf(9L, 9L), blocksOf(result.items))
        assertTrue(result.hitCap)
        assertFalse(result.complete)
    }

    @Test
    fun walkUntilFailedPageIsIncomplete() = runTest {
        val rows = listOf(atBlock("0xa", 9), atBlock("0xb", 9, 1), atBlock("0xc", 8))
        var call = 0
        val inner = pager(rows, 3)
        val result = walkUntil(3, 10, 0, ::blockNumberOf) { c -> if (call++ == 0) inner(c) else null }
        assertFalse(result.complete)
        assertFalse(result.hitCap)
        assertEquals(listOf(9L, 9L), blocksOf(result.items), "the block the failure cut off is dropped")
    }

    @Test
    fun walkUntilUnreadableBlockIsIncompleteNotTheWatermark() = runTest {
        // A negative block stands for "could not be read": it must not read as at-or-below the watermark.
        val rows = listOf(atBlock("0xa", 9), atBlock("0xb", 9, 1), atBlock("0xc", 8), atBlock("0xbad", 7))
        val result = walkUntil(10, 10, 5, { if (it.transaction.hash == "0xbad") -1L else blockNumberOf(it) }, pager(rows, 10))
        assertFalse(result.complete)
        assertFalse(result.hitCap)
        assertEquals(listOf(9L, 9L), blocksOf(result.items), "the block before the unreadable row is dropped whole")
    }

    @Test
    fun walkUntilShortPageWithoutReachingTheWatermarkIsComplete() = runTest {
        val rows = listOf(atBlock("0xa", 9), atBlock("0xb", 8))
        val result = walkUntil(3, 10, 1, ::blockNumberOf, pager(rows, 3))
        assertEquals(listOf(9L, 8L), blocksOf(result.items))
        assertTrue(result.complete)
    }

    // --- shared, slimmed transactions (Home out-of-memory) ---

    private val lock = Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "ab".repeat(20))
    private val daoType = Script("0x82d76d1b75fe2fd9a27dfbaa65a039221a380d76c926f378d3f81cf3e7e13f2e", "type", "0x")

    private fun fullTx(hash: String, inputs: Int, outputs: List<CellOutput>) = JniTransactionView(
        hash = hash, version = "0x0",
        cellDeps = listOf(CellDep(OutPoint("0xdep", "0x0"), "dep_group")),
        headerDeps = listOf("0xheader"),
        inputs = List(inputs) { CellInput("0x0", OutPoint("0xprev-$hash-$it", "0x${it % 2}")) },
        outputs = outputs,
        outputsData = outputs.map { "0x00" },
        witnesses = List(inputs) { "0xwitness$it" },
    )

    /** A history with a multi-input tx, a self transfer and a DAO deposit, one entry per cell interaction. */
    private fun mixedHistory(): List<JniTxWithCell> {
        val multi = fullTx("0xmulti", 3, listOf(CellOutput("0x64", lock)))
        val self = fullTx("0xself", 1, listOf(CellOutput("0x32", lock), CellOutput("0x31", lock)))
        val dao = fullTx("0xdao", 2, listOf(CellOutput("0x40", lock, daoType), CellOutput("0x10", lock)))
        fun i(t: JniTransactionView, type: String, io: Int, cap: Long) =
            JniTxWithCell(t, "0x1", "0x0", "0x$io", type, "0x${cap.toString(16)}")
        return listOf(
            i(multi, "input", 0, 10), i(multi, "input", 1, 20), i(multi, "input", 2, 70), i(multi, "output", 0, 100),
            i(self, "input", 0, 100), i(self, "output", 0, 50), i(self, "output", 1, 49),
            i(dao, "input", 0, 60), i(dao, "input", 1, 30), i(dao, "output", 0, 64), i(dao, "output", 1, 16),
        )
    }

    @Test
    fun `slimming keeps net and spent results identical on multi input self and DAO txs`() {
        val full = mixedHistory()
        val seen = HashMap<String, JniTransactionView>()
        val slim = JniPagination(full, null).sharingTransactions(seen).objects

        assertEquals(netShannonsByTx(full), netShannonsByTx(slim))
        assertEquals(spentOutpointsOf(full), spentOutpointsOf(slim))
        assertEquals(
            full.groupBy { it.transaction.hash }.mapValues { it.value.size },
            slim.groupBy { it.transaction.hash }.mapValues { it.value.size },
        )
        // Every field a history row reads is untouched.
        slim.zip(full).forEach { (s, f) ->
            assertEquals(f.transaction.inputs, s.transaction.inputs)
            assertEquals(f.transaction.outputs, s.transaction.outputs)
            assertEquals(f.transaction.headerDeps, s.transaction.headerDeps)
            assertEquals(f.ioType, s.ioType)
            assertEquals(f.ioIndex, s.ioIndex)
            assertEquals(f.ioCapacity, s.ioCapacity)
            assertEquals(f.blockNumber, s.blockNumber)
        }
        assertEquals(3, spentOutpointsOf(slim).count { it.startsWith("0xprev-0xmulti") })
    }

    @Test
    fun `slimming shares one tx object per hash across pages and drops the unread fields`() {
        val full = mixedHistory()
        val seen = HashMap<String, JniTransactionView>()
        val page1 = JniPagination(full.take(5), "c").sharingTransactions(seen).objects
        val page2 = JniPagination(full.drop(5), null).sharingTransactions(seen).objects
        val all = page1 + page2

        assertEquals(3, seen.size)
        all.groupBy { it.transaction.hash }.values.forEach { group ->
            group.forEach { assertTrue(it.transaction === group.first().transaction) }
        }
        all.forEach {
            assertTrue(it.transaction.witnesses.isEmpty())
            assertTrue(it.transaction.outputsData.isEmpty())
            assertTrue(it.transaction.cellDeps.isEmpty())
        }
    }

    @Test
    fun `streaming walk folds every page and ends where the plain walk ends`() = runTest {
        val items = (0 until 250).map { interaction("0x$it", "input", 1) }
        val pages = items.chunked(100).mapIndexed { i, p -> page(p, if (p.size < 100) "" else "c$i") }
        val folded = mutableListOf<JniTxWithCell>()
        val result = walkAllPagesStreaming(100, 50, onPage = { folded += it }) { c ->
            pages.getOrNull(c?.removePrefix("c")?.toInt()?.plus(1) ?: 0)
        }
        assertEquals(items, folded)
        assertEquals(3, result.pagesWalked)
        assertTrue(result.complete)
        assertEquals(spentOutpointsOf(items), spentOutpointsOf(folded))
    }

    @Test
    fun `a cancelled walk stops before the next page`() = runTest {
        val items = (0 until 500).map { interaction("0x$it", "input", 1) }
        val pages = items.chunked(100).mapIndexed { i, p -> page(p, "c$i") }
        var fetched = 0
        val walk = async {
            walkAllPages(100, 50) { c ->
                fetched++
                // A blocking native read returns its page even when the caller was
                // cancelled meanwhile; the walk must not ask for another one.
                if (fetched == 2) currentCoroutineContext().cancel()
                pages.getOrNull(c?.removePrefix("c")?.toInt()?.plus(1) ?: 0)
            }
        }
        walk.join()
        assertTrue(walk.isCancelled)
        assertEquals(2, fetched)
    }
}

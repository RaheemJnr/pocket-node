package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.DaoCellRow
import com.rjnr.pocketnode.data.storage.EventClaimRow
import com.rjnr.pocketnode.data.storage.FakeDaoCellStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChainEventDetectorTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val clock = EventTestClock(BASE)
    private val node = EventTestNode(clock, json)
    private val store = FakeChainEventStore()
    private val daoCells = FakeDaoCellStore()
    private val unlocks = FakePendingDaoUnlockStore()

    private fun detector(on: ChainEventStore = store) =
        ChainEventDetector(on, node, daoCells, unlocks, json, NoopLogger, clock, Dispatchers.Unconfined)

    private suspend fun ChainEventDetector.run(
        foreground: Boolean = false,
        filter: Set<String>? = null,
        network: NetworkType = NetworkType.TESTNET,
        budgetMs: Long = 30_000L,
    ): List<ChainEvent> = pass(network, clock.now + budgetMs, foreground, filter)

    private fun wallet(id: String, args: String, registeredAt: Long = 1_000L): WatchedWallet {
        node.scripts[args] = registeredAt
        return WatchedWallet(id, args)
    }

    private fun receipt(hash: String, block: Long, capacity: Long, args: String = ARGS_A) =
        eventReceipt(hash, block, capacity, args)

    private fun received(events: List<ChainEvent>) = events.filterIsInstance<ChainEvent.Received>()

    /** Baseline [id] at the current tip with one empty pass. */
    private suspend fun ChainEventDetector.baseline(id: String, args: String) {
        watch(listOf(wallet(id, args, node.tipNumber)), NetworkType.TESTNET)
        assertTrue(run().isEmpty())
        assertEquals(node.tipNumber, store.watch(id)?.baselineBlock)
    }

    private fun advance(to: Long, scriptsTo: Long = to) {
        node.tipNumber = to
        for (args in node.scripts.keys.toList()) node.scripts[args] = scriptsTo
    }

    // -- B3: baselines -------------------------------------------------------------------------

    @Test
    fun firstPassBaselinesWithoutNotifying() = runTest {
        // A wallet with a long history, watched for the first time while its script is still far
        // behind the tip (block 400 of 1,000): nothing is reported, and the baseline is the tip.
        for (b in 100L..990L step 10) node.addRows(ARGS_A, receipt("0xold$b", b, 100_00000000L))
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A, registeredAt = 400L)), NetworkType.TESTNET)

        assertTrue(d.run().isEmpty())
        val row = store.watch("w1")!!
        assertEquals(1_000L, row.baselineBlock)
        assertEquals(1_000L, row.scannedBlock)
        assertTrue(store.claimRows.isEmpty())
        assertTrue(node.callsTo("getTransactions").isEmpty(), "the baseline pass does not walk history")

        // The next payment is the first thing it reports.
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xnew", 1_005, 5_00000000L))
        val events = received(d.run())
        assertEquals(1, events.size)
        assertEquals(5_00000000L, events.single().amountShannons)
        assertEquals(1, events.single().txCount)
    }

    @Test
    fun staleTipDefersBaseline() = runTest {
        node.tipAgeMs = 11 * 60 * 1_000L
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A)), NetworkType.TESTNET)

        assertTrue(d.run().isEmpty())
        assertNull(store.watch("w1")?.baselineBlock, "no baseline from a stale tip")
        assertTrue(store.commits.isEmpty(), "a stale pass writes nothing")

        node.tipAgeMs = 0
        assertTrue(d.run().isEmpty())
        assertEquals(1_000L, store.watch("w1")?.baselineBlock)
    }

    @Test
    fun historyBelowWatermarkNeverNotifies() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)

        // A Custom height rescan: the script rewinds and old blocks are indexed again.
        node.scripts[ARGS_A] = 100L
        node.addRows(ARGS_A, receipt("0xhistory", 500, 9_00000000L), receipt("0xatbase", 1_000, 9_00000000L))
        assertTrue(d.run().isEmpty())
        node.scripts[ARGS_A] = 1_000L
        assertTrue(d.run().isEmpty(), "re-synced history is below the watermark")
        assertTrue(store.claimRows.isEmpty())
    }

    @Test
    fun newWalletIdBaselinesFresh() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_500)

        // A restore or sub-account add: a new id, with history already on chain.
        node.addRows(ARGS_B, receipt("0xb1", 1_200, 7_00000000L))
        d.watch(listOf(wallet("w2", ARGS_B, 1_500)), NetworkType.TESTNET)
        assertTrue(d.run().isEmpty())
        assertEquals(1_500L, store.watch("w2")?.baselineBlock, "baselined at the tip of its own first pass")
        assertEquals(1_000L, store.watch("w1")?.baselineBlock, "the existing wallet keeps its baseline")
        assertTrue(store.claimRows.isEmpty())
    }

    @Test
    fun watchNeverTouchesAnExistingBaseline() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_200)
        d.watch(listOf(WatchedWallet("w1", ARGS_A)), NetworkType.TESTNET)
        assertEquals(1_000L, store.watch("w1")?.baselineBlock)
        assertEquals(1_000L, store.watch("w1")?.scannedBlock)
    }

    @Test
    fun lockArgsSpellingDoesNotResetARow() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_200)
        // The same args without the prefix, in capitals: still the same script.
        d.watch(listOf(WatchedWallet("w1", ARGS_A.removePrefix("0x").uppercase())), NetworkType.TESTNET)
        assertEquals(1_000L, store.watch("w1")?.baselineBlock, "a different spelling is not a different script")
        assertEquals(ARGS_A, store.watch("w1")?.lockArgs)
    }

    @Test
    fun watchDoesNotUnretireARetiredWallet() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        d.retire("w1")
        advance(1_300)
        node.addRows(ARGS_A, receipt("0xwhileaway", 1_100, 4_00000000L))

        // A wallet list read before the removal still names it.
        d.watch(listOf(WatchedWallet("w1", ARGS_A)), NetworkType.TESTNET)
        assertTrue(store.watch("w1")!!.retired, "watch does not bring it back")
        assertTrue(d.run().isEmpty())
        assertTrue(node.callsTo("getTransactions").isEmpty())
        assertEquals(1_000L, store.watch("w1")?.baselineBlock)
    }

    @Test
    fun unretireBringsAWalletBackWithAFreshBaseline() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        d.retire("w1")
        advance(1_300)
        node.addRows(ARGS_A, receipt("0xwhileaway", 1_100, 4_00000000L))

        d.unretire("w1")
        assertNull(store.watch("w1")?.baselineBlock)
        assertFalse(store.watch("w1")!!.retired)
        assertTrue(d.run().isEmpty())
        assertEquals(1_300L, store.watch("w1")?.baselineBlock)
        advance(1_310)
        node.addRows(ARGS_A, receipt("0xafter", 1_305, 2_00000000L))
        assertEquals(1, received(d.run()).size)
    }

    @Test
    fun watermarkNeverMovesDown() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_100)
        node.addRows(ARGS_A, receipt("0xr1", 1_050, 3_00000000L))
        assertEquals(1, received(d.run()).size)
        assertEquals(1_050L, store.watch("w1")?.scannedBlock)

        // The script is rewound to 900 while the node still holds a row past it.
        node.scripts[ARGS_A] = 900L
        node.addRows(ARGS_A, receipt("0xbeyond", 1_200, 3_00000000L))
        assertTrue(d.run().isEmpty(), "a row past the script's synced block is not judged")
        assertEquals(1_050L, store.watch("w1")?.scannedBlock, "the watermark stays where it was")
    }

    // -- B2: at most once ----------------------------------------------------------------------

    @Test
    fun sameTxNeverNotifiedTwiceAcrossPasses() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        assertEquals(1, received(d.run()).size)

        // The watermark is lost (another process, a restore): the claim alone holds the line.
        store.setScanned("w1", 1_000)
        assertTrue(d.run().isEmpty())
        assertEquals(1, store.claims("w1", "TESTNET").size)
    }

    @Test
    fun concurrentPassesClaimOnce() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        val other = detector() // a second process over the same store

        val results = mutableListOf<List<ChainEvent>>()
        val jobs = listOf(
            launch { results += d.run() },
            launch { results += d.run() },
            launch { results += other.run() },
        )
        jobs.joinAll()

        assertEquals(1, results.sumOf { received(it).size }, "exactly one pass posts the payment")
        assertEquals(1, store.claims("w1", "TESTNET").size)
    }

    @Test
    fun claimThenPostFailureDoesNotRepost() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        assertEquals(1, received(d.run()).size) // claimed; the caller then fails to post and drops it

        // A fresh process, an older watermark, the same chain: no second chance.
        store.setScanned("w1", 1_000)
        val relaunched = detector()
        assertTrue(relaunched.run().isEmpty())
        assertTrue(relaunched.run().isEmpty())
    }

    @Test
    fun receiptsFoldIntoOneEventPerWalletPerPass() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        node.addRows(
            ARGS_A,
            receipt("0xr1", 1_010, 3_00000000L), receipt("0xr2", 1_020, 4_00000000L), receipt("0xr3", 1_030, 5_00000000L),
        )
        val event = received(d.run()).single()
        assertEquals(3, event.txCount)
        assertEquals(12_00000000L, event.amountShannons)
        assertEquals("rx:TESTNET:w1:0xr3", event.claimKey, "the newest receipt names the fold")
        assertEquals(3, event.claimKeys.size)
    }

    // -- B6: the wallet set --------------------------------------------------------------------

    @Test
    fun retiredWatchNeverNotifies() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        d.retire("w1")

        assertTrue(d.run().isEmpty())
        assertTrue(node.callsTo("getTransactions").isEmpty(), "a retired wallet is not even read")
        assertTrue(store.claimRows.isEmpty())
    }

    @Test
    fun aWalletRetiredMidPassNeverNotifies() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        node.onTxRead = { store.watches["w1" to "TESTNET"] = store.watch("w1")!!.copy(retired = true) }

        assertTrue(d.run().isEmpty(), "the removal wins the race against the commit")
        assertTrue(store.claimRows.isEmpty())
    }

    @Test
    fun otherNetworkRowsIgnored() = runTest {
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A)), NetworkType.MAINNET)

        assertTrue(d.run(network = NetworkType.TESTNET).isEmpty())
        assertNull(store.watch("w1", "MAINNET")?.baselineBlock, "the other network's row is untouched")
        assertTrue(node.callsTo("getTransactions").isEmpty())
    }

    @Test
    fun unregisteredScriptIsSkipped() = runTest {
        val d = detector()
        d.watch(listOf(WatchedWallet("w1", ARGS_A)), NetworkType.TESTNET) // never registered with the node

        assertTrue(d.run().isEmpty())
        assertNull(store.watch("w1")?.baselineBlock, "no registration, no baseline")
        assertTrue(node.callsTo("getTransactions").isEmpty())

        // Once the node syncs it, the usual first pass follows.
        node.scripts[ARGS_A] = 1_000L
        assertTrue(d.run().isEmpty())
        assertEquals(1_000L, store.watch("w1")?.baselineBlock)
    }

    @Test
    fun tombstonedIdDroppedWhenListReadable() = runTest {
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A), wallet("w2", ARGS_B)), NetworkType.TESTNET)
        d.run()
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xa1", 1_005, 3_00000000L))
        node.addRows(ARGS_B, receipt("0xb1", 1_005, 4_00000000L))

        val events = received(d.run(filter = setOf("w2")))
        assertEquals(listOf("w2"), events.map { it.walletId })
        assertEquals(1_000L, store.watch("w1")?.scannedBlock, "the dropped wallet is left exactly as it was")
        assertTrue(store.claims("w1", "TESTNET").isEmpty())

        // An unreadable list (null) means every watch row, as they are.
        assertEquals(listOf("w1"), received(d.run(filter = null)).map { it.walletId })
    }

    @Test
    fun walletsSharingLockArgsCountOnce() = runTest {
        val d = detector()
        d.watch(listOf(wallet("w2", ARGS_A), WatchedWallet("w1", ARGS_A)), NetworkType.TESTNET)
        d.run()
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))

        val events = received(d.run())
        assertEquals(listOf("w1"), events.map { it.walletId }, "the first id by walletId reports it, once")
        assertEquals(1, store.claimRows.size)
        assertEquals(1, node.callsTo("getTransactions").size)
    }

    // -- B8: bounded, and fair -----------------------------------------------------------------

    @Test
    fun deadlineLeavesWatermarkForUnscannedWallet() = runTest {
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A), wallet("w2", ARGS_B)), NetworkType.TESTNET)
        d.run()
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xa1", 1_005, 3_00000000L))
        node.addRows(ARGS_B, receipt("0xb1", 1_005, 4_00000000L))
        // Reading the first wallet burns the whole budget.
        node.onTxRead = { clock.now += 40_000L }

        val events = received(d.run(budgetMs = 30_000L))
        assertEquals(listOf("w1"), events.map { it.walletId }, "the wallet that finished is reported")
        assertEquals(1_000L, store.watch("w2")?.scannedBlock, "the wallet that never ran keeps its watermark")
        assertTrue(store.claims("w2", "TESTNET").isEmpty())

        // The next pass picks it up from where it was.
        node.onTxRead = null
        assertEquals(listOf("w2"), received(d.run()).map { it.walletId })
    }

    @Test
    fun aSlowWalletDoesNotStarveTheOthers() = runTest {
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A), wallet("w2", ARGS_B), wallet("w3", ARGS_C)), NetworkType.TESTNET)
        d.run()
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xa1", 1_005, 1_00000000L))
        node.addRows(ARGS_B, receipt("0xb1", 1_005, 2_00000000L))
        node.addRows(ARGS_C, receipt("0xc1", 1_005, 3_00000000L))
        // Every wallet read burns the whole budget, so a pass only ever finishes one wallet.
        node.onTxRead = { clock.now += 40_000L }

        val order = (1..3).map { received(d.run(budgetMs = 30_000L)).map { e -> e.walletId } }
        assertEquals(listOf(listOf("w1"), listOf("w2"), listOf("w3")), order, "each pass starts with the wallet waiting longest")
    }

    @Test
    fun aWalkCutByTheDeadlineCommitsNothing() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_200)
        // 150 receipts: the first page is full, so a second read is needed.
        for (i in 1..150) node.addRows(ARGS_A, receipt("0xr$i", 1_000L + i, 1_00000000L))
        node.onTxRead = { clock.now += 40_000L }

        assertTrue(d.run(budgetMs = 30_000L).isEmpty())
        assertEquals(1_000L, store.watch("w1")?.scannedBlock)
        assertTrue(store.claimRows.isEmpty(), "no claims from a partial walk")

        node.onTxRead = null
        val event = received(d.run()).single()
        assertEquals(150, event.txCount)
    }

    @Test
    fun aBackloggedWalletDoesNotStarveTheOthers() = runTest {
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A), wallet("w2", ARGS_B)), NetworkType.TESTNET)
        d.run()
        advance(1_200)
        // w1 has two pages of receipts and every read burns the budget, so its walk never finishes.
        for (i in 1..150) node.addRows(ARGS_A, receipt("0xr$i", 1_000L + i, 1_00000000L))
        node.addRows(ARGS_B, receipt("0xb1", 1_100, 4_00000000L))
        node.onTxRead = { clock.now += 40_000L }

        val first = received(d.run(budgetMs = 30_000L))
        assertTrue(first.isEmpty(), "w1 ran out of budget mid-walk")
        assertEquals(1_000L, store.watch("w1")?.scannedBlock, "the watermark does not move for an unfinished walk")

        val second = received(d.run(budgetMs = 30_000L))
        assertEquals(listOf("w2"), second.map { it.walletId }, "w2 is scanned within two passes")
        assertEquals(1_000L, store.watch("w1")?.scannedBlock)
        assertTrue(store.claims("w1", "TESTNET").isEmpty(), "no receipt of w1 was claimed or skipped")

        // Once the budget is back, w1 resumes from its watermark and reports all 150.
        node.onTxRead = null
        assertEquals(150, received(d.run()).single { it.walletId == "w1" }.txCount)
    }

    @Test
    fun pageCapSkipsAheadSilentlyThenResumes() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_500)
        // 1,200 rows above the watermark is 12 pages; the cap is 10.
        for (i in 1..1_200) node.addRows(ARGS_A, receipt("0xr$i", 1_000L + (i / 3) + 1, 1_00000000L))

        assertTrue(d.run().isEmpty(), "a backlog bigger than the cap is skipped, not reported")
        assertEquals(10, node.callsTo("getTransactions").size, "the walk stops at the cap")
        assertEquals(1_500L, store.watch("w1")?.scannedBlock, "the watermark skips ahead to the synced block")
        assertTrue(store.claimRows.isEmpty(), "and claims nothing for the backlog")

        // The wallet is not stuck: its next payment notifies.
        advance(1_600)
        node.addRows(ARGS_A, receipt("0xlater", 1_550, 8_00000000L))
        val event = received(d.run()).single()
        assertEquals(listOf("rx:TESTNET:w1:0xlater"), event.claimKeys)
        assertEquals(8_00000000L, event.amountShannons)
    }

    @Test
    fun anUnreadableBlockNumberMarksTheWalkIncomplete() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        node.addRows(
            ARGS_A,
            receipt("0xgood", 1_030, 7_00000000L),
            eventIo("0xbad", 0, "output", 5_00000000L, blockHex = "0xzz"),
        )
        assertTrue(d.run().isEmpty(), "the walk could not be trusted, so nothing is claimed")
        assertEquals(1_000L, store.watch("w1")?.scannedBlock, "and the watermark does not move")
        assertTrue(store.claimRows.isEmpty())
    }

    // -- B9: foreground ------------------------------------------------------------------------

    @Test
    fun foregroundPassClaimsWithoutPosting() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))

        assertTrue(d.run(foreground = true).isEmpty(), "nothing is posted while the app is open")
        assertEquals(1, store.claims("w1", "TESTNET").size, "but the payment is claimed")
        assertEquals(1_005L, store.watch("w1")?.scannedBlock, "and the watermark moved")

        assertTrue(d.run().isEmpty(), "going to the background later replays nothing")
    }

    // -- B1: read-only -------------------------------------------------------------------------

    @Test
    fun neverCallsSendOrSetScripts() = runTest {
        // The node throws on send, setScripts, start and stop; a full pass must not touch them.
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        val d = detector()
        d.baseline("w1", ARGS_A)
        d.retire("w1")
        d.unretire("w1")
        d.watch(listOf(WatchedWallet("w1", ARGS_A)), NetworkType.TESTNET)
        d.run()
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        d.run()
        d.run(foreground = true)

        val forbidden = setOf("sendTransaction", "setScripts", "stop", "start", "init")
        assertTrue(node.calls.none { it.function in forbidden })
    }

    // -- receipts, precisely -------------------------------------------------------------------

    @Test
    fun daoUnlockIsNotAReceipt() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        node.addRows(
            ARGS_A,
            // A DAO deposit made to the wallet by someone else: a DAO-typed output, silent.
            eventIo("0xdaoOut", 1_010, "output", 500_00000000L, daoOutput = true),
            // A transaction with two header deps (the shape of an unlock), plain output, no input row.
            eventIo("0xunlock", 1_020, "output", 600_00000000L, headerDeps = listOf("0xh1", "0xh2")),
            // A plain payment.
            receipt("0xplain", 1_030, 7_00000000L),
        )
        val event = received(d.run()).single()
        assertEquals(1, event.txCount)
        assertEquals(7_00000000L, event.amountShannons)
        assertEquals(listOf("rx:TESTNET:w1:0xplain"), event.claimKeys)
    }

    @Test
    fun ownSendIsNotAReceipt() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        node.addRows(
            ARGS_A,
            // The wallet spent a cell (input row) and got more back than it put in: net is positive,
            // but it is the wallet's own transaction.
            eventIo("0xown", 1_010, "input", 100_00000000L),
            eventIo("0xown", 1_010, "output", 300_00000000L, ioIndex = 1),
            receipt("0xplain", 1_030, 7_00000000L),
        )
        val event = received(d.run()).single()
        assertEquals(listOf("rx:TESTNET:w1:0xplain"), event.claimKeys)
        assertEquals(7_00000000L, event.amountShannons)
    }

    @Test
    fun aTokenCellIsNotAReceipt() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        val xudt = Script("0x" + "11".repeat(32), "type", "0x" + "22".repeat(32))
        node.addRows(
            ARGS_A,
            // An xUDT cell sent to the wallet: it carries CKB capacity, but it is not a payment of CKB.
            eventIo("0xtoken", 1_010, "output", 142_00000000L, typeScript = xudt),
            // A transaction paying the wallet one token cell and one plain cell counts the plain one only.
            *eventTxRows("0xmixed", 1_020, listOf(142_00000000L to xudt, 9_00000000L to null)).toTypedArray(),
        )
        val event = received(d.run()).single()
        assertEquals(listOf("rx:TESTNET:w1:0xmixed"), event.claimKeys)
        assertEquals(9_00000000L, event.amountShannons)
        assertEquals(1, event.txCount)
    }

    @Test
    fun aTransferFromASiblingAccountIsAReceipt() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        // The sender is another of the user's accounts: its input row belongs to a different lock, so
        // this wallet's rows hold only the output. It is still money arriving.
        node.addRows(ARGS_A, receipt("0xsibling", 1_010, 11_00000000L))
        val event = received(d.run()).single()
        assertEquals(11_00000000L, event.amountShannons)
    }

    @Test
    fun aNegativeTransactionIsNotAReceipt() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        advance(1_050)
        node.addRows(
            ARGS_A,
            eventIo("0xspend", 1_010, "input", 100_00000000L),
            eventIo("0xspend", 1_010, "output", 40_00000000L, ioIndex = 1),
        )
        assertTrue(d.run().isEmpty())
        assertEquals(1_010L, store.watch("w1")?.scannedBlock, "the walk still advances the watermark")
    }

    // -- DAO unlock ready ----------------------------------------------------------------------

    private fun readyCell(
        txHash: String = "0xcell",
        index: String = "0x0",
        unlockEpoch: Long = 400,
        status: String = "LOCKED",
        walletId: String = "w1",
    ) = DaoCellRow(
        txHash = txHash, index = index, capacity = 10_200_000_000L, status = status,
        depositBlockNumber = 100L, depositBlockHash = "0xdb", depositEpochHex = eventEpochHex(100),
        withdrawBlockNumber = 200L, withdrawBlockHash = "0xwb", withdrawEpochHex = eventEpochHex(220),
        compensation = 5L, unlockEpochHex = eventEpochHex(unlockEpoch), depositTimestamp = 7L,
        network = "TESTNET", lastUpdatedAt = 9L, walletId = walletId,
    )

    @Test
    fun readyDaoCellNotifiesOnce() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))

        val events = d.run().filterIsInstance<ChainEvent.DaoUnlockReady>()
        assertEquals(1, events.size)
        assertEquals(OutPoint("0xcell", "0x0"), events.single().outPoint)
        assertEquals("dao:TESTNET:w1:0xcell:0", events.single().claimKey)
        assertTrue(d.run().isEmpty(), "claimed, so it is never announced again")
    }

    @Test
    fun oneCellInTwoOutpointSpellingsNotifiesOnce() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        // dao_cells can hold the same cell as 0x0 and 0x00, and the hash in either case.
        daoCells.upsert(readyCell(txHash = "0xcell", index = "0x0"))
        daoCells.upsert(readyCell(txHash = "0xCELL", index = "0x00"))
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))

        assertEquals(1, d.run().filterIsInstance<ChainEvent.DaoUnlockReady>().size)
        assertEquals(1, store.claims("w1", "TESTNET").size)
        assertTrue(d.run().isEmpty())
    }

    @Test
    fun unlockedElsewhereIsNotReady() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xsomethingelse", "0x0")) // the cell was spent elsewhere

        assertTrue(d.run().isEmpty())
        assertTrue(store.claims("w1", "TESTNET").isEmpty(), "no claim for a cell that is not live")

        // A failed read is no better than a missing cell.
        node.cellReadsFail = true
        assertTrue(d.run().isEmpty())
        assertTrue(store.claims("w1", "TESTNET").isEmpty())
    }

    @Test
    fun aCellDeepInALongListOfLiveCellsIsStillFound() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell())
        // 700 newer cells ahead of it in a newest-first list: well past any small page budget.
        node.liveCells[ARGS_A] = (1..700).map { OutPoint("0xnewer$it", "0x0") }.toMutableList()
        node.liveCells[ARGS_A]!!.add(OutPoint("0xcell", "0x0"))

        assertEquals(1, d.run().filterIsInstance<ChainEvent.DaoUnlockReady>().size)
        assertEquals(8, node.callsTo("getCells").size, "it pages until the cell turns up")
    }

    @Test
    fun daoCellBeforeItsUnlockEpochIsNotReady() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell(unlockEpoch = 501)) // the tip is at epoch 500
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        assertTrue(d.run().isEmpty())
        assertTrue(node.callsTo("getCells").isEmpty(), "no live read for a cell that is not due")

        node.tipEpochHex = eventEpochHex(501)
        assertEquals(1, d.run().filterIsInstance<ChainEvent.DaoUnlockReady>().size)
    }

    @Test
    fun anUnlockInFlightIsNotReady() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        unlocks.upsert(PendingDaoUnlockRow("0xCELL", "0x0", "0xunlock", "w1", "TESTNET", 1L))
        assertTrue(d.run().isEmpty())
    }

    @Test
    fun onlyWithdrawnCellsCanBeReady() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell(txHash = "0xdeposited", status = "DEPOSITED"))
        daoCells.upsert(readyCell(txHash = "0xunlocking", status = "UNLOCKING"))
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xdeposited", "0x0"), OutPoint("0xunlocking", "0x0"))
        assertTrue(d.run().isEmpty())
    }

    @Test
    fun anUnlockableRowNotifies() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        // The row was last written as already due; the user may never have opened the app since.
        daoCells.upsert(readyCell(status = "UNLOCKABLE"))
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        assertEquals(1, d.run().filterIsInstance<ChainEvent.DaoUnlockReady>().size)
    }

    @Test
    fun daoCellReadyAtBaselineIsClaimedSilently() = runTest {
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        val d = detector()
        d.baseline("w1", ARGS_A) // asserts the first pass is empty

        assertEquals(1, store.claims("w1", "TESTNET").size)
        assertTrue(d.run().isEmpty(), "a cell that was already due when watching began is not news")
    }

    @Test
    fun aFailedDaoReadAtBaselineDefersTheBaseline() = runTest {
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        val d = detector()
        d.watch(listOf(wallet("w1", ARGS_A)), NetworkType.TESTNET)

        daoCells.failReads = true
        assertTrue(d.run().isEmpty())
        assertNull(store.watch("w1")?.baselineBlock, "without the DAO cells the baseline cannot be taken safely")
        assertTrue(store.claimRows.isEmpty())

        daoCells.failReads = false
        assertTrue(d.run().isEmpty())
        assertEquals(1_000L, store.watch("w1")?.baselineBlock)
        assertEquals(1, store.claims("w1", "TESTNET").size, "the baseline and the silent claim land together")
        assertTrue(d.run().isEmpty(), "so the already-due cell is never announced")
    }

    @Test
    fun foregroundDaoPassClaimsWithoutPosting() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.upsert(readyCell())
        node.liveCells[ARGS_A] = mutableListOf(OutPoint("0xcell", "0x0"))
        assertTrue(d.run(foreground = true).isEmpty())
        assertEquals(1, store.claims("w1", "TESTNET").size)
        assertTrue(d.run().isEmpty())
    }

    // -- housekeeping --------------------------------------------------------------------------

    @Test
    fun oldReceiptClaimsArePrunedAndDaoClaimsKept() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        val old = clock.now - 91L * 24 * 60 * 60 * 1_000
        store.claimRows["rx:TESTNET:w1:0xold"] = EventClaimRow("rx:TESTNET:w1:0xold", "w1", "TESTNET", "rx", 5, old)
        store.claimRows["dao:TESTNET:w1:0xoldcell:0"] = EventClaimRow("dao:TESTNET:w1:0xoldcell:0", "w1", "TESTNET", "dao", 5, old)
        d.run()
        assertEquals(setOf("dao:TESTNET:w1:0xoldcell:0"), store.claimRows.keys)
    }

    @Test
    fun aFailingDaoReadDoesNotLoseAClaimedReceipt() = runTest {
        val d = detector()
        d.baseline("w1", ARGS_A)
        daoCells.failReads = true
        advance(1_010)
        node.addRows(ARGS_A, receipt("0xr1", 1_005, 3_00000000L))
        // The receipt walk was committed before the DAO read threw: the event must still come back.
        val events = d.run()
        assertEquals(1, received(events).size)
        assertFalse(events.any { it is ChainEvent.DaoUnlockReady })
    }

    private companion object {
        const val BASE = 1_800_000_000_000L
        val ARGS_A = EVENT_ARGS_A
        val ARGS_B = EVENT_ARGS_B
        val ARGS_C = EVENT_ARGS_C
    }
}

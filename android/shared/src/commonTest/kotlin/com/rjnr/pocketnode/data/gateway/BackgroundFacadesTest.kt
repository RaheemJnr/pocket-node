package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.sync.CatchUp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundFacadesTest {

    /** A node on a fresh tip whose one script is at [scriptBlock]. */
    private class Node(var tipTimestampMs: Long, var scriptBlock: Long) : FakeLightClientApi() {
        override fun getTipHeader(): String =
            """{"hash":"0x00","number":"0x3e8","epoch":"0x0","timestamp":"0x${tipTimestampMs.toString(16)}",
                "parent_hash":"0x00","transactions_root":"0x00","proposals_hash":"0x00","extra_hash":"0x00",
                "dao":"0x00","nonce":"0x0"}"""

        override fun getScripts(): String =
            """[{"script":{"code_hash":"0x9b","hash_type":"type","args":"0xaa"},
                "script_type":"lock","block_number":"0x${scriptBlock.toString(16)}"}]"""

        override fun getPeers(): String = "[]"
    }

    private val transactions = FakeTransactionStore()
    private val json = Json { ignoreUnknownKeys = true }

    private fun TestScope.nowMs() = BASE + testScheduler.currentTime

    private fun TestScope.catchUp(node: Node) =
        CatchUp(node, json, NoopLogger, Clock { nowMs() }, queryContext = Dispatchers.Unconfined)

    private fun TestScope.launcher(node: Node, onFetch: () -> Unit) = StartupReconcileLauncher(
        reconciler = StartupReconciler(FakePendingBroadcastStore(), transactions, NoopLogger, Clock { nowMs() }),
        transactions = transactions,
        statusSource = {
            onFetch()
            Result.success(TransactionStatusResponse(txHash = it, status = "unknown"))
        },
        catchUp = catchUp(node),
        clock = Clock { nowMs() },
        // The test scheduler's dispatcher, so virtual time drives the launcher's scope.
        scopeContext = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
    )

    private val context = object : ReconcileContext {
        override fun activeWalletId() = WALLET
        override fun networkName() = NETWORK
    }

    @Test
    fun readyNodeCatchUpDoesNotWaitForNodeReadiness() = runTest {
        val node = Node(BASE, scriptBlock = 995L)
        val r = ReadyNodeCatchUp(catchUp(node)).run(nowMs() + 30_000)
        assertEquals(CatchUp.Outcome.CAUGHT_UP, r.outcome)
    }

    @Test
    fun launcherRunsTheFirstPassOnTheGateWithoutTheFifteenSecondWait() = runTest {
        transactions.orphanPending[WALLET to NETWORK] = listOf(HASH)
        var fetches = 0
        val node = Node(BASE, scriptBlock = 995L)
        val launcher = launcher(node) { fetches++ }
        launcher.launch(WALLET, NETWORK, context)

        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(1, fetches, "a caught-up node runs the first pass at once")
        launcher.close()
    }

    @Test
    fun launcherFallsBackToTheFifteenSecondWaitWhenTheNodeIsBehind() = runTest {
        transactions.orphanPending[WALLET to NETWORK] = listOf(HASH)
        var fetches = 0
        val node = Node(BASE, scriptBlock = 0L)
        val launcher = launcher(node) { fetches++ }
        launcher.launch(WALLET, NETWORK, context)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(0, fetches, "still inside the gate and the fallback wait")
        advanceTimeBy(70_000)
        runCurrent()
        assertTrue(fetches >= 1, "the fallback ran the pass")
        launcher.close()
    }

    @Test
    fun launcherPollsNothingWhenThereIsNothingToReconcile() = runTest {
        var fetches = 0
        val node = Node(BASE, scriptBlock = 0L)
        val launcher = launcher(node) { fetches++ }
        launcher.launch(WALLET, NETWORK, context)

        advanceTimeBy(120_000)
        runCurrent()

        assertEquals(0, fetches)
        assertTrue(
            node.calls.none { it.function == "getTipHeader" || it.function == "getScripts" },
            "no orphan rows means the catch-up gate is never polled",
        )
        launcher.close()
    }

    @Test
    fun aNewLaunchCancelsThePreviousLoop() = runTest {
        transactions.orphanPending[WALLET to NETWORK] = listOf(HASH)
        var fetches = 0
        val node = Node(BASE, scriptBlock = 0L)
        val launcher = launcher(node) { fetches++ }
        launcher.launch(WALLET, NETWORK, context)
        advanceTimeBy(3_000)
        runCurrent()

        // A second activation for a wallet with nothing to reconcile supersedes the first loop.
        launcher.launch("w2", NETWORK, context)
        advanceTimeBy(200_000)
        runCurrent()

        assertEquals(0, fetches, "the first loop was cancelled before its pass")
        launcher.close()
    }

    private companion object {
        const val BASE = 1_700_000_000_000L
        const val WALLET = "w1"
        const val NETWORK = "TESTNET"
        const val HASH = "0xabc"
    }
}

package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.TipSource
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest

/** Automatic resend of the stored signed bytes of a stuck send (Fix B). */
class BroadcastWatchdogRebroadcastTest {

    private class FakeRebroadcaster(var peers: Int = 2, var accept: Boolean = true) : TxRebroadcaster {
        val sent = mutableListOf<String>()
        var onResend: (suspend () -> Unit)? = null
        override suspend fun connectedPeers() = peers
        override suspend fun resend(signedTxJson: String): Result<String> {
            sent += signedTxJson
            onResend?.invoke()
            return if (accept) Result.success("0xaa") else Result.failure(IllegalStateException("rejected"))
        }
    }

    private fun txJson(parent: String? = null) =
        """{"cell_deps":[],"inputs":[{"previous_output":{"tx_hash":"${parent ?: "0xfeed"}","index":"0x1"}}],"outputs":[],"outputs_data":[],"witnesses":[]}"""

    private fun row(
        hash: String = "0xaa", state: String = "BROADCAST", nullCount: Int = 0,
        wallet: String = "w1", network: String = "TESTNET", createdAt: Long = 0L, json: String = "signed-$hash",
    ) = PendingBroadcastRecord(
        txHash = hash, walletId = wallet, network = network, signedTxJson = json,
        reservedInputs = "[]", state = state, submittedAtTipBlock = 1L, nullCount = nullCount,
        createdAt = createdAt, lastCheckedAt = 0L,
    )

    private class Env(val store: FakePendingBroadcastStore, val rb: FakeRebroadcaster, val wd: BroadcastWatchdog, val clock: FakeClock)

    private fun env(
        scheduler: TestCoroutineScheduler, rb: FakeRebroadcaster, result: (Env?) -> TxFetchResult,
        vararg rows: PendingBroadcastRecord, probe: InputConflictProbe? = null,
    ): Env {
        val transactions = FakeTransactionStore()
        val store = FakePendingBroadcastStore().apply { activityStore = transactions; rows.forEach { byHash[it.txHash] = it } }
        val clock = FakeClock()
        var self: Env? = null
        val wd = BroadcastWatchdog(
            pendingBroadcasts = store, statusGateway = { result(self) }, transactions = transactions,
            tipSource = object : TipSource {
                override val tipFlow: StateFlow<Long> = MutableStateFlow(0L)
                override suspend fun fetchAndPublishTip() = 0L
                override fun activeWalletAndNetworkOrNull() = "w1" to "TESTNET"
            },
            lifecycleProvider = { true }, dispatcher = StandardTestDispatcher(scheduler),
            logger = NoopLogger, clock = clock, rebroadcaster = rb, conflictProbe = probe,
        )
        return Env(store, rb, wd, clock).also { self = it }
    }

    private suspend fun Env.check(advanceMs: Long = 61_000L) {
        clock.advance(advanceMs)
        wd.checkAll(currentTip = 10L, walletId = "w1", network = "TESTNET")
    }

    @Test
    fun restoredRowWithPersistedNullCountIsResentOnFirstCheck() = runTest {
        // The QA stuck row: relaunched with nullCount 18, which is not a backoff step.
        val e = env(testScheduler, FakeRebroadcaster(), { TxFetchResult.NotFound }, row(nullCount = 18))
        e.check()
        assertEquals(listOf("signed-0xaa"), e.rb.sent)
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
    }

    @Test
    fun noResendWithoutConnectedPeerThenResendsOnceOneConnects() = runTest {
        val rb = FakeRebroadcaster(peers = 0)
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row())
        e.check(); e.check()
        assertTrue(rb.sent.isEmpty())
        rb.peers = 1
        e.check()
        assertEquals(1, rb.sent.size)
    }

    @Test
    fun noResendForCommittedUnreadableOrOtherNetworkOrWalletRows() = runTest {
        val rb = FakeRebroadcaster()
        for (r in listOf(TxFetchResult.OnChain("0xb"), TxFetchResult.Exception)) {
            env(testScheduler, rb, { r }, row()).check()
        }
        env(testScheduler, rb, { TxFetchResult.InPool }, row()).check()
        val e = env(
            testScheduler, rb, { TxFetchResult.NotFound },
            row("0xf", state = "FAILED"), row("0xc", state = "CONFIRMED"),
            row("0xn", network = "MAINNET"), row("0xw", wallet = "w2"),
        )
        e.check()
        assertTrue(rb.sent.isEmpty(), "sent ${rb.sent}")
    }

    @Test
    fun backoffResendsOnFirstThirdSixthTenthThenEveryTenth() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row())
        val resentAt = mutableListOf<Int>()
        for (n in 1..30) {
            val before = rb.sent.size
            e.check()
            if (rb.sent.size > before) resentAt += n
        }
        assertEquals(listOf(1, 3, 6, 10, 20, 30), resentAt)
    }

    @Test
    fun rowThatOnlyReadsPendingInOurOwnPoolIsReRelayedOnTheSameSchedule() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.InPool }, row())
        val resentAt = mutableListOf<Int>()
        for (n in 1..30) {
            val before = rb.sent.size
            e.check()
            if (rb.sent.size > before) resentAt += n
        }
        assertEquals(listOf(6, 10, 20, 30), resentAt)
    }

    @Test
    fun refusedResendsAndLongUnknownNeverFailARow() = runTest {
        val rb = FakeRebroadcaster(accept = false)
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row())
        repeat(90) { e.check() }
        assertTrue(rb.sent.size > 5)
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
        assertEquals(1, e.store.getActive("w1", "TESTNET").size)
    }

    @Test
    fun broadcastingRowCreatedInThisProcessBelongsToThePipelineAndIsNeverResent() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING", createdAt = FakeClock().now))
        repeat(40) { e.check() }
        assertTrue(rb.sent.isEmpty(), "sent ${rb.sent}")
    }

    @Test
    fun broadcastingRowLeftByAPreviousProcessIsResent() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING", createdAt = 0L))
        e.check()
        assertEquals(1, rb.sent.size)
    }

    @Test
    fun broadcastRowCreatedInThisProcessIsStillEligible() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCAST", createdAt = FakeClock().now))
        e.check()
        assertEquals(1, rb.sent.size)
    }

    @Test
    fun rowThatMovedToBroadcastBeforeTheResendIsSkipped() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { self ->
            // Still in the active set, but no longer the state the check read.
            self?.store?.byHash?.put("0xaa", row(state = "BROADCAST"))
            TxFetchResult.NotFound
        }, row(state = "BROADCASTING"))
        e.check()
        assertTrue(rb.sent.isEmpty())
    }

    @Test
    fun probeThatNeverAnswersTimesOutAsNoProofAndResendStillRuns() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = {
            delay(10 * BroadcastWatchdog.LOOKUP_TIMEOUT_MS)
            InputConflict("0xother", 100L)
        })
        e.check()
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
        assertEquals(1, rb.sent.size)
    }

    @Test
    fun chainedRowsAreResentParentFirstEvenWhenChildIsReadFirst() = runTest {
        val rb = FakeRebroadcaster()
        val child = row("0xbb", json = txJson(parent = "0xaa"))
        val parent = row("0xaa", json = txJson())
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, child, parent)
        e.check()
        assertEquals(listOf(parent.signedTxJson, child.signedTxJson), rb.sent)
    }

    @Test
    fun refusedParentDoesNotChangeStateOrStopTheChild() = runTest {
        val rb = FakeRebroadcaster(accept = false)
        val child = row("0xbb", json = txJson(parent = "0xaa"))
        val parent = row("0xaa", json = txJson())
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, child, parent)
        e.check()
        assertEquals(2, rb.sent.size)
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
        assertEquals("BROADCAST", e.store.byHash.getValue("0xbb").state)
    }

    @Test
    fun committedConflictFailsTheRowAndReleasesItsInputsWithoutResending() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = { InputConflict("0xother", 100L) })
        e.check()
        assertEquals("FAILED", e.store.byHash.getValue("0xaa").state)
        assertTrue(e.store.getActive("w1", "TESTNET").isEmpty())
        assertTrue(rb.sent.isEmpty())
    }

    @Test
    fun noConflictProofOrFailingProbeLeavesRowAndStillResends() = runTest {
        for (probe in listOf(InputConflictProbe { null }, InputConflictProbe { error("node not ready") })) {
            val rb = FakeRebroadcaster()
            val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = probe)
            e.check()
            assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
            assertEquals(1, rb.sent.size)
        }
    }

    @Test
    fun rowThatLeftTheActiveSetDuringResendIsNotOverwritten() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row())
        rb.onResend = { e.store.byHash.remove("0xaa") }
        e.check()
        assertTrue(e.store.byHash.isEmpty())
    }

    @Test
    fun rowChangedBeforeResendIsSkipped() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { self ->
            // The node answers "unknown" while a concurrent flow settles the row.
            self?.store?.byHash?.put("0xaa", row(state = "FAILED"))
            TxFetchResult.NotFound
        }, row())
        e.check()
        assertTrue(rb.sent.isEmpty())
        assertEquals("FAILED", e.store.byHash.getValue("0xaa").state)
    }
}

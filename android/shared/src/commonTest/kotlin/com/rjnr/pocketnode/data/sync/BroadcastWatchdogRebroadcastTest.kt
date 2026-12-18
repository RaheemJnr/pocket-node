package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.TipSource
import com.rjnr.pocketnode.data.send.InFlightSends
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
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

    private class Env(
        val store: FakePendingBroadcastStore, val rb: FakeRebroadcaster, val wd: BroadcastWatchdog, val clock: FakeClock,
        val inFlight: InFlightSends, val transactions: FakeTransactionStore,
    )

    private fun env(
        scheduler: TestCoroutineScheduler, rb: FakeRebroadcaster, result: (Env?) -> TxFetchResult,
        vararg rows: PendingBroadcastRecord, probe: InputConflictProbe? = null,
        inFlight: InFlightSends = InFlightSends(),
        statusFor: ((String) -> TxFetchResult?)? = null,
    ): Env {
        val transactions = FakeTransactionStore()
        val store = FakePendingBroadcastStore().apply { activityStore = transactions; rows.forEach { byHash[it.txHash] = it } }
        val clock = FakeClock()
        var self: Env? = null
        val wd = BroadcastWatchdog(
            pendingBroadcasts = store, statusGateway = { h -> statusFor?.invoke(h) ?: result(self) }, transactions = transactions,
            tipSource = object : TipSource {
                override val tipFlow: StateFlow<Long> = MutableStateFlow(0L)
                override suspend fun fetchAndPublishTip() = 0L
                override fun activeWalletAndNetworkOrNull() = "w1" to "TESTNET"
            },
            lifecycleProvider = { true }, dispatcher = StandardTestDispatcher(scheduler),
            logger = NoopLogger, clock = clock, rebroadcaster = rb, conflictProbe = probe, inFlight = inFlight,
        )
        return Env(store, rb, wd, clock, inFlight, transactions).also { self = it }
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
    fun broadcastingRowThePipelineIsSubmittingIsNeverResentEvenWithAnOlderCreatedAt() = runTest {
        val rb = FakeRebroadcaster()
        val inFlight = InFlightSends().also { it.claim("0xaa") }
        // createdAt 0 is long before the watchdog existed: a clock comparison would call this row stale.
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING", createdAt = 0L), inFlight = inFlight)
        repeat(40) { e.check() }
        assertTrue(rb.sent.isEmpty(), "sent ${rb.sent}")
    }

    @Test
    fun broadcastingRowIsResentOnceThePipelineReleasesIt() = runTest {
        val rb = FakeRebroadcaster()
        val inFlight = InFlightSends().also { it.claim("0xaa") }
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING", createdAt = 0L), inFlight = inFlight)
        e.check()
        assertTrue(rb.sent.isEmpty())
        inFlight.release("0xaa")
        e.check(); e.check(); e.check()
        assertEquals(1, rb.sent.size)
    }

    @Test
    fun broadcastingRowWithNoPipelineEntryIsResent() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING", createdAt = FakeClock().now))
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

    @Test
    fun aLookupThatNeverReturnsDoesNotStopAnotherRowsCheck() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row("0xaa"), probe = { r ->
            if (r.txHash == "0xaa") awaitCancellation() else null
        })
        val first = async { e.check() }
        testScheduler.runCurrent()
        // The first pass is now waiting on 0xaa's lookup. A second row appears and is checked meanwhile.
        e.store.byHash["0xbb"] = row("0xbb")
        val before = testScheduler.currentTime
        e.wd.checkAll(currentTip = 10L, walletId = "w1", network = "TESTNET")
        assertEquals(before, testScheduler.currentTime, "the second check waited for the stuck lookup")
        assertEquals(listOf("signed-0xbb"), rb.sent)
        first.await()
    }

    @Test
    fun rowThatConfirmedWhileItsLookupRanIsNotMarkedFailed() = runTest {
        val rb = FakeRebroadcaster()
        lateinit var e: Env
        e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = {
            e.store.byHash.remove("0xaa") // committed and removed while the lookup ran
            InputConflict("0xother", 100L)
        })
        e.check()
        assertTrue(e.store.byHash.isEmpty())
        assertTrue(e.transactions.statusWrites.none { it.first == "0xaa" })
        assertTrue(rb.sent.isEmpty())
    }

    @Test
    fun rowThatMovedOnWhileItsLookupRanKeepsItsNewState() = runTest {
        val rb = FakeRebroadcaster()
        lateinit var e: Env
        e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING"), probe = {
            e.store.byHash["0xaa"] = row(state = "BROADCAST")
            InputConflict("0xother", 100L)
        })
        e.check()
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
        assertTrue(e.transactions.statusWrites.none { it.first == "0xaa" })
    }

    @Test
    fun proofIsAppliedToTheCurrentRowWhenOnlyItsCountersMovedDuringTheLookup() = runTest {
        val rb = FakeRebroadcaster()
        lateinit var e: Env
        e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = {
            // Another pass observed the row meanwhile: same attempt, newer counters.
            e.store.byHash["0xaa"] = row(nullCount = 5)
            InputConflict("0xother", 100L)
        })
        e.check()
        assertEquals("FAILED", e.store.byHash.getValue("0xaa").state)
    }

    private fun failedParentEnv(
        scheduler: TestCoroutineScheduler, rb: FakeRebroadcaster, probe: InputConflictProbe? = null,
        parentStatus: TxFetchResult = TxFetchResult.NotFound,
    ): Triple<Env, PendingBroadcastRecord, PendingBroadcastRecord> {
        val child = row("0xbb", json = txJson(parent = "0xaa"))
        val parent = row("0xaa", json = txJson())
        val e = env(
            scheduler, rb, { TxFetchResult.NotFound }, child, parent.copy(state = "FAILED"), probe = probe,
            statusFor = { h -> if (h == "0xaa") parentStatus else null },
        )
        return Triple(e, child, parent)
    }

    @Test
    fun rowThePipelineClaimedWhileItsLookupRanIsNotResent() = runTest {
        val rb = FakeRebroadcaster()
        val inFlight = InFlightSends()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(state = "BROADCASTING"), inFlight = inFlight, probe = {
            inFlight.claim("0xaa")
            null
        })
        e.check()
        assertTrue(rb.sent.isEmpty(), "sent ${rb.sent}")
    }

    @Test
    fun childOfAFailedParentWithoutProofStaysPausedAndIsNotFailed() = runTest {
        val rb = FakeRebroadcaster()
        val (e, _, _) = failedParentEnv(testScheduler, rb, probe = { null })
        repeat(12) { e.check() }
        assertTrue(rb.sent.isEmpty(), "sent ${rb.sent}")
        assertEquals("BROADCAST", e.store.byHash.getValue("0xbb").state)
    }

    @Test
    fun childOfAFailedParentThatIsOnChainAfterAllIsResent() = runTest {
        val rb = FakeRebroadcaster()
        val (e, child, _) = failedParentEnv(testScheduler, rb, probe = { r -> if (r.txHash == "0xaa") InputConflict("0xother", 100L) else null }, parentStatus = TxFetchResult.OnChain("0xblock"))
        e.check()
        assertEquals(listOf(child.signedTxJson), rb.sent)
        assertEquals("BROADCAST", e.store.byHash.getValue("0xbb").state)
    }

    @Test
    fun childOfAParentWhoseInputWasSpentElsewhereIsFailedAndItsInputsReleased() = runTest {
        val rb = FakeRebroadcaster()
        val (e, _, _) = failedParentEnv(testScheduler, rb, probe = { r -> if (r.txHash == "0xaa") InputConflict("0xother", 100L) else null })
        e.check()
        assertEquals("FAILED", e.store.byHash.getValue("0xbb").state)
        assertTrue(e.store.getActive("w1", "TESTNET").isEmpty(), "inputs still reserved")
        assertTrue(rb.sent.isEmpty())
    }

    @Test
    fun childResendsResumeWhenARetriedParentReturnsToBroadcast() = runTest {
        val rb = FakeRebroadcaster()
        val (e, child, parent) = failedParentEnv(testScheduler, rb, probe = { null })
        e.check()
        assertTrue(rb.sent.isEmpty(), "sent ${rb.sent}")
        // User Retry: the same parent hash is rebroadcast and the row is armed again.
        e.store.byHash["0xaa"] = parent
        repeat(6) { e.check() }
        assertTrue(child.signedTxJson in rb.sent, "sent ${rb.sent}")
        assertTrue(rb.sent.indexOf(parent.signedTxJson) < rb.sent.indexOf(child.signedTxJson))
    }

    @Test
    fun pausedChildIsReEvaluatedOnlyOnTheResendSchedule() = runTest {
        val rb = FakeRebroadcaster()
        var parentLookups = 0
        val (e, _, _) = failedParentEnv(testScheduler, rb, probe = { r -> if (r.txHash == "0xaa") parentLookups++; null })
        repeat(12) { e.check() }
        // Steps 1, 3, 6, 10 only.
        assertEquals(4, parentLookups)
    }

    @Test
    fun oneStuckLookupDoesNotHoldBackAnotherRowsProofOrTheNextPass() = runTest {
        val rb = FakeRebroadcaster()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row("0xaa"), row("0xbb"), probe = { r ->
            // Not cancellable, like a blocking native call.
            if (r.txHash == "0xaa") withContext(NonCancellable) { release.await() }
            if (r.txHash == "0xbb") InputConflict("0xother", 100L) else null
        })
        e.check()
        // 0xbb's proof was applied although 0xaa's lookup never returned.
        assertEquals("FAILED", e.store.byHash.getValue("0xbb").state)
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
        // The next pass still observes and resends another row.
        e.store.byHash["0xcc"] = row("0xcc")
        e.check()
        assertTrue("signed-0xcc" in rb.sent, "sent ${rb.sent}")
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun stopCancelsRunningLookups() = runTest {
        val rb = FakeRebroadcaster()
        var cancelled = false
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = {
            try { awaitCancellation() } finally { cancelled = true }
        })
        val pass = async { e.check() }
        testScheduler.runCurrent()
        e.wd.stop()
        testScheduler.runCurrent()
        assertTrue(cancelled, "the lookup kept running after stop")
        pass.await()
    }

    @Test
    fun aLookupThatFinishesAfterStopNeitherWritesNorResends() = runTest {
        val rb = FakeRebroadcaster()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = {
            // Not cancellable, like a blocking native call.
            withContext(NonCancellable) { release.await() }
            InputConflict("0xother", 100L)
        })
        val pass = async { e.check() }
        testScheduler.runCurrent()
        e.wd.stop()
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        pass.await()
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state, "a proof was written after stop")
        assertTrue(rb.sent.isEmpty(), "resent after stop")
    }

    @Test
    fun aFailedLookupCoroutineDoesNotThrowOutOfCheckAll() = runTest {
        val rb = FakeRebroadcaster()
        val e = env(testScheduler, rb, { TxFetchResult.NotFound }, row(), probe = { throw Error("boom") })
        e.check() // must not throw
        assertEquals("BROADCAST", e.store.byHash.getValue("0xaa").state)
    }

    @Test
    fun aResendThatWasBlockedAcrossStopDoesNotGoOut() = runTest {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val rb = object : TxRebroadcaster {
            val sent = mutableListOf<String>()
            override suspend fun connectedPeers(): Int { withContext(NonCancellable) { release.await() }; return 2 }
            override suspend fun resend(signedTxJson: String): Result<String> { sent += signedTxJson; return Result.success("0xaa") }
        }
        val env = env(testScheduler, FakeRebroadcaster(), { TxFetchResult.NotFound }, row(), probe = { null })
        val wd = BroadcastWatchdog(
            pendingBroadcasts = env.store, statusGateway = { TxFetchResult.NotFound }, transactions = env.transactions,
            tipSource = object : TipSource {
                override val tipFlow: StateFlow<Long> = MutableStateFlow(0L)
                override suspend fun fetchAndPublishTip() = 0L
                override fun activeWalletAndNetworkOrNull() = "w1" to "TESTNET"
            },
            lifecycleProvider = { true }, dispatcher = StandardTestDispatcher(testScheduler), logger = NoopLogger,
            clock = env.clock, rebroadcaster = rb, conflictProbe = { null }, inFlight = env.inFlight,
        )
        env.clock.advance(61_000L)
        val pass = async { wd.checkAll(currentTip = 10L, walletId = "w1", network = "TESTNET") }
        testScheduler.runCurrent()
        wd.stop()
        release.complete(Unit)
        testScheduler.advanceUntilIdle()
        pass.await()
        assertTrue(rb.sent.isEmpty(), "resent after stop")
    }

    @Test
    fun stopBeforeAQueuedLookupStartsStillReleasesTheRowForLaterChecks() = runTest {
        val rb = FakeRebroadcaster()
        var fetches = 0
        val e = env(testScheduler, rb, { fetches++; TxFetchResult.NotFound }, row(), probe = { null })
        e.clock.advance(61_000L)
        val pass = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            e.wd.checkAll(currentTip = 10L, walletId = "w1", network = "TESTNET")
        }
        // The lookup is queued but has not started when stop() cancels its parent.
        e.wd.stop()
        testScheduler.runCurrent()
        pass.join()
        assertEquals(1, fetches)
        e.wd.start()
        testScheduler.runCurrent()
        repeat(30) { e.check() }
        testScheduler.runCurrent()
        e.wd.stop()
        assertTrue(fetches > 1, "row never checked again: its probing mark leaked (fetches=$fetches)")
    }

    @Test
    fun aLookupFromBeforeStopCannotResendAfterStopThenStart() = runTest {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val rb = object : TxRebroadcaster {
            val sent = mutableListOf<String>()
            override suspend fun connectedPeers(): Int { withContext(NonCancellable) { release.await() }; return 2 }
            override suspend fun resend(signedTxJson: String): Result<String> { sent += signedTxJson; return Result.success("0xaa") }
        }
        val env = env(testScheduler, FakeRebroadcaster(), { TxFetchResult.NotFound }, row(), probe = { null })
        val wd = BroadcastWatchdog(
            pendingBroadcasts = env.store, statusGateway = { TxFetchResult.NotFound }, transactions = env.transactions,
            tipSource = object : TipSource {
                override val tipFlow: StateFlow<Long> = MutableStateFlow(0L)
                override suspend fun fetchAndPublishTip() = 0L
                override fun activeWalletAndNetworkOrNull() = "w1" to "TESTNET"
            },
            lifecycleProvider = { true }, dispatcher = StandardTestDispatcher(testScheduler), logger = NoopLogger,
            clock = env.clock, rebroadcaster = rb, conflictProbe = { null }, inFlight = env.inFlight,
        )
        env.clock.advance(61_000L)
        val pass = async { wd.checkAll(currentTip = 10L, walletId = "w1", network = "TESTNET") }
        testScheduler.runCurrent()
        wd.stop()
        wd.start()
        release.complete(Unit)
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(1_000L)
        testScheduler.runCurrent()
        wd.stop()
        pass.await()
        assertTrue(rb.sent.isEmpty(), "an old lookup resent after stop and start: ${rb.sent}")
    }
}

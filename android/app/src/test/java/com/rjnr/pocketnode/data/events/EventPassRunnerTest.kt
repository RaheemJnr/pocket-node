package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.NotificationPreferences
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.NodeLifecycle
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.storage.WalletRegistry
import com.rjnr.pocketnode.data.sync.LifecycleProvider
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class EventPassRunnerTest {

    private class FakePrefs(var enabled: Boolean) : NotificationPreferences {
        override fun isEventNotificationsEnabled() = enabled
        override fun setEventNotificationsEnabled(enabled: Boolean) { this.enabled = enabled }
        override fun hasAskedEventNotifications() = false
        override fun markEventNotificationsAsked() = Unit
        override fun isEventNotificationsCardDismissed() = false
        override fun dismissEventNotificationsCard() = Unit
    }

    private class FakeRegistry(var wallets: List<WalletRecord>) : WalletRegistry {
        var reads = 0
        override suspend fun allWallets(): List<WalletRecord> {
            reads++
            return wallets
        }
    }

    private class FakeClock(var now: Long = 1_000_000L) : Clock {
        override fun nowMs() = now
    }

    private fun addressWithArgs(hex40: String): String = AddressUtils.encode(
        Script(codeHash = Script.SECP256K1_CODE_HASH, hashType = "type", args = "0x$hex40"),
        NetworkType.TESTNET,
    )

    private val testnetA = addressWithArgs("aa".repeat(20))
    private val testnetB = addressWithArgs("bb".repeat(20))

    private val detector = mockk<ChainEventDetector>(relaxed = true)
    private val notifier = mockk<EventNotifier>(relaxed = true)
    private val nodeLifecycle = mockk<NodeLifecycle>(relaxed = true)
    private var inForeground = false
    private val clock = FakeClock()
    private val registry = FakeRegistry(
        listOf(
            WalletRecord("w1", mainnetAddress = "", testnetAddress = testnetA, lastActiveAt = 2L),
            WalletRecord("w2", mainnetAddress = "", testnetAddress = testnetB, lastActiveAt = 1L),
        ),
    )

    private fun runner(prefs: NotificationPreferences) = EventPassRunner(
        detector, prefs, registry, nodeLifecycle, notifier,
        LifecycleProvider { inForeground }, clock, NoopLogger,
    )

    private fun received(key: String = "rx:TESTNET:w1:0xtx") =
        ChainEvent.Received(key, "w1", NetworkType.TESTNET, 100L, 1, listOf(key))

    @Before
    fun setUp() {
        every { nodeLifecycle.currentNetwork } returns NetworkType.TESTNET
        coEvery { detector.pass(any(), any(), any(), any()) } returns emptyList()
    }

    @Test
    fun offPreferenceDoesNothing() = runBlocking {
        val r = runner(FakePrefs(enabled = false))

        assertEquals(0, r.runPass(clock.nowMs() + 60_000, "test", appInForeground = { false }))
        r.onSyncTick()

        coVerify(exactly = 0) { detector.watch(any(), any()) }
        coVerify(exactly = 0) { detector.pass(any(), any(), any(), any()) }
        verify(exactly = 0) { notifier.post(any()) }
        assertEquals("not even the wallet list is read", 0, registry.reads)
    }

    @Test
    fun foregroundPassClaimsWithoutPosting() = runBlocking {
        // The detector answers empty in the foreground; a misbehaving one must still not get posted.
        coEvery { detector.pass(any(), any(), true, any()) } returns listOf(received())
        val r = runner(FakePrefs(enabled = true))

        assertEquals(0, r.runPass(clock.nowMs() + 60_000, "foreground", appInForeground = { true }))

        coVerify(exactly = 1) { detector.pass(NetworkType.TESTNET, any(), true, any()) }
        verify(exactly = 0) { notifier.post(any()) }
    }

    @Test
    fun backgroundPassPostsWhatTheDetectorReturns() = runBlocking {
        val events = listOf(
            received(),
            ChainEvent.DaoUnlockReady("dao:TESTNET:w2:0xtx:0", "w2", NetworkType.TESTNET, OutPoint("0xtx", "0x0")),
        )
        coEvery { detector.pass(any(), any(), false, any()) } returns events
        every { notifier.post(any()) } returns true

        assertEquals(2, runner(FakePrefs(true)).runPass(clock.nowMs() + 60_000, "worker", appInForeground = { false }))

        verify(exactly = 1) { notifier.post(events[0]) }
        verify(exactly = 1) { notifier.post(events[1]) }
    }

    @Test
    fun singleFlightAcrossTriggers() = runBlocking {
        val running = AtomicInteger(0)
        val highest = AtomicInteger(0)
        val calls = AtomicInteger(0)
        coEvery { detector.pass(any(), any(), any(), any()) } coAnswers {
            calls.incrementAndGet()
            val now = running.incrementAndGet()
            highest.updateAndGet { maxOf(it, now) }
            delay(80)
            running.decrementAndGet()
            emptyList()
        }
        val r = runner(FakePrefs(true))

        listOf("worker", "service", "foreground").map { reason ->
            async(Dispatchers.Default) { r.runPass(clock.nowMs() + 60_000, reason, appInForeground = { false }) }
        }.awaitAll()

        assertEquals("the triggers took turns", 1, highest.get())
        assertEquals(3, calls.get())
    }

    @Test
    fun seedsWatchRowsForRegisteredWallets() = runBlocking {
        runner(FakePrefs(true)).runPass(clock.nowMs() + 60_000, "worker", appInForeground = { false })

        val expected = listOf(
            WatchedWallet("w1", normalizeLockArgs(WalletDerivation.lockScriptFromAddress(testnetA).args)),
            WatchedWallet("w2", normalizeLockArgs(WalletDerivation.lockScriptFromAddress(testnetB).args)),
        )
        assertTrue(expected[0].lockArgs != expected[1].lockArgs)
        coVerify(exactly = 1) { detector.watch(expected, NetworkType.TESTNET) }
        // Seeding comes before the pass, and the pass is scoped to the wallets still listed.
        io.mockk.coVerifyOrder {
            detector.watch(expected, NetworkType.TESTNET)
            detector.pass(NetworkType.TESTNET, any(), false, setOf("w1", "w2"))
        }
    }

    @Test
    fun syncTickIsThrottledToOnceAMinute() = runBlocking {
        val r = runner(FakePrefs(true))

        r.onSyncTick()
        clock.now += 30_000
        r.onSyncTick()
        clock.now += 31_000
        r.onSyncTick()

        coVerify(exactly = 2) { detector.pass(any(), any(), any(), any()) }
    }

    @Test
    fun syncTickPassesTheProcessForegroundState() = runBlocking {
        inForeground = true
        runner(FakePrefs(true)).onSyncTick()

        coVerify(exactly = 1) { detector.pass(any(), any(), true, any()) }
    }

    @Test
    fun foregroundFlagIsReadInsideTheMutexOncePerPhase() = runBlocking {
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        coEvery { detector.pass(any(), any(), any(), any()) } coAnswers {
            log += "pass"
            delay(120)
            emptyList()
        }
        val r = runner(FakePrefs(true))
        fun provider(tag: String) = { log += "$tag:read"; false }

        val first = async(Dispatchers.Default) { r.runPass(clock.nowMs() + 60_000, "a", provider("a")) }
        delay(40)
        val second = async(Dispatchers.Default) { r.runPass(clock.nowMs() + 60_000, "b", provider("b")) }
        first.await(); second.await()

        // Each pass reads before its detector call and again before posting, and the second
        // pass reads only after the first has finished.
        assertEquals(listOf("a:read", "pass", "a:read", "b:read", "pass", "b:read"), log.toList())
    }

    @Test
    fun nothingIsPostedWhenTheAppCameToTheFrontDuringThePass() = runBlocking {
        var front = false
        coEvery { detector.pass(any(), any(), any(), any()) } coAnswers {
            front = true // the user opened the app while the pass ran
            listOf(received())
        }

        assertEquals(0, runner(FakePrefs(true)).runPass(clock.nowMs() + 60_000, "worker") { front })

        verify(exactly = 0) { notifier.post(any()) }
    }

    @Test
    fun aWalletRemovedBetweenTheScanAndThePostIsNotAnnounced() = runBlocking {
        val gone = ChainEvent.Received("rx:TESTNET:w1:0xtx", "w1", NetworkType.TESTNET, 100L, 1, listOf("rx:TESTNET:w1:0xtx"))
        val kept = ChainEvent.Received("rx:TESTNET:w2:0xtx", "w2", NetworkType.TESTNET, 100L, 1, listOf("rx:TESTNET:w2:0xtx"))
        coEvery { detector.pass(any(), any(), any(), any()) } coAnswers {
            // The removal commits after the scan claimed both events.
            registry.wallets = registry.wallets.filter { it.walletId != "w1" }
            listOf(gone, kept)
        }
        every { notifier.post(any()) } returns true

        assertEquals(1, runner(FakePrefs(true)).runPass(clock.nowMs() + 60_000, "worker") { false })

        verify(exactly = 0) { notifier.post(gone) }
        verify(exactly = 1) { notifier.post(kept) }
    }

    @Test
    fun switchedOffDuringThePassPostsNothing() = runBlocking {
        val prefs = FakePrefs(enabled = true)
        coEvery { detector.pass(any(), any(), any(), any()) } coAnswers {
            prefs.enabled = false // the user turns the switch off while the pass is scanning
            listOf(received())
        }

        assertEquals(0, runner(prefs).runPass(clock.nowMs() + 60_000, "test", appInForeground = { false }))

        verify(exactly = 0) { notifier.post(any()) }
    }

    @Test
    fun oneFailingPostDoesNotDropTheRemainingEvents() = runBlocking {
        val a = received("rx:TESTNET:w1:0xa")
        val b = received("rx:TESTNET:w1:0xb")
        coEvery { detector.pass(any(), any(), any(), any()) } returns listOf(a, b)
        every { notifier.post(a) } throws IllegalStateException("notification service gone")
        every { notifier.post(b) } returns true

        assertEquals(1, runner(FakePrefs(true)).runPass(clock.nowMs() + 60_000, "worker") { false })

        verify(exactly = 1) { notifier.post(b) }
    }
}

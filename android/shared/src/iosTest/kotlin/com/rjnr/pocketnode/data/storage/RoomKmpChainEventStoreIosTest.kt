package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.events.ChainEventDetector
import com.rjnr.pocketnode.data.events.EVENT_ARGS_A
import com.rjnr.pocketnode.data.events.EventTestClock
import com.rjnr.pocketnode.data.events.EventTestNode
import com.rjnr.pocketnode.data.events.WatchedWallet
import com.rjnr.pocketnode.data.events.eventReceipt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [RoomKmpChainEventStore] over a real database on the simulator: the SQL behind the guarantees
 * the detector relies on (INSERT OR IGNORE claims, a watermark that only moves up, a baseline set
 * once, a retired row that writes nothing).
 */
class RoomKmpChainEventStoreIosTest {

    private val path = NSTemporaryDirectory() + "m4-events-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    private fun claim(key: String, wallet: String = "w1", kind: String = "rx", block: Long = 10L, at: Long = 1L) =
        EventClaimRow(key, wallet, "TESTNET", kind, block, at)

    private suspend fun withStore(block: suspend (RoomKmpChainEventStore, PocketNodeCoreDatabase) -> Unit) {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            block(RoomKmpChainEventStore(db.chainEvents()), db)
        } finally {
            db.close()
        }
    }

    @Test
    fun `upsert creates a row with no baseline and never touches an existing one`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            val fresh = store.activeWatches("TESTNET").single()
            assertNull(fresh.baselineBlock)
            assertEquals(0L, fresh.scannedBlock)
            assertFalse(fresh.retired)

            assertTrue(store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L))
            store.upsertWatch(listOf(WatchedWallet("w1", "0xAA")), "TESTNET", 3L)
            val again = store.activeWatches("TESTNET").single()
            assertEquals(100L, again.baselineBlock, "a refresh with the same args keeps the baseline")
            assertEquals(100L, again.scannedBlock)
        }
    }

    @Test
    fun `the baseline is set once and moves the watermark with it`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            assertTrue(store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L))
            assertFalse(store.setBaselineIfUnset("w1", "TESTNET", 999L, emptyList(), 3L), "a second baseline is refused")
            val row = store.activeWatches("TESTNET").single()
            assertEquals(100L, row.baselineBlock)
            assertEquals(100L, row.scannedBlock)
        }
    }

    @Test
    fun `changed lock args start over and a retired row stays retired until unretired`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L)
            store.upsertWatch(listOf(WatchedWallet("w1", "0xbb")), "TESTNET", 3L)
            val changed = store.activeWatches("TESTNET").single()
            assertEquals("0xbb", changed.lockArgs)
            assertNull(changed.baselineBlock)
            assertEquals(0L, changed.scannedBlock)

            store.setBaselineIfUnset("w1", "TESTNET", 200L, emptyList(), 4L)
            store.retire("w1", 5L)
            assertTrue(store.activeWatches("TESTNET").isEmpty(), "a retired row is not active")
            // A stale wallet list names it again: it must stay retired, with its baseline untouched.
            store.upsertWatch(listOf(WatchedWallet("w1", "0xbb")), "TESTNET", 6L)
            assertTrue(store.activeWatches("TESTNET").isEmpty(), "watch does not bring a retired wallet back")

            store.unretire("w1", 7L)
            val revived = store.activeWatches("TESTNET").single()
            assertNull(revived.baselineBlock, "an unretired wallet rebaselines")
            assertEquals(0L, revived.scannedBlock)
            assertFalse(revived.retired)
        }
    }

    @Test
    fun `lock args spelling does not reset a row`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xAABB")), "TESTNET", 1L)
            assertEquals("0xaabb", store.activeWatches("TESTNET").single().lockArgs)
            store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L)
            store.upsertWatch(listOf(WatchedWallet("w1", "aabb")), "TESTNET", 3L)
            store.upsertWatch(listOf(WatchedWallet("w1", " 0xaaBB ")), "TESTNET", 4L)
            assertEquals(100L, store.activeWatches("TESTNET").single().baselineBlock)
        }
    }

    @Test
    fun `the baseline and its claims land in one transaction and only when the baseline is set`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            assertTrue(store.setBaselineIfUnset("w1", "TESTNET", 100L, listOf(claim("dao-1", kind = "dao")), 2L))
            assertEquals(listOf("dao-1"), store.claims("w1", "TESTNET").map { it.claimKey })

            // A second baseline is refused and its claims do not land either.
            assertFalse(store.setBaselineIfUnset("w1", "TESTNET", 900L, listOf(claim("dao-2", kind = "dao")), 3L))
            assertEquals(listOf("dao-1"), store.claims("w1", "TESTNET").map { it.claimKey })
        }
    }

    @Test
    fun `two passes started together claim a payment once`() = runTest {
        // The real store, two detectors (two processes) and a third pass on the first detector (its mutex),
        // all launched at once on real threads.
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val clock = EventTestClock(1_800_000_000_000L)
            val node = EventTestNode(clock, json).apply { recordCalls = false }
            val store = RoomKmpChainEventStore(db.chainEvents())
            fun detector() = ChainEventDetector(
                store, node, RoomKmpDaoCellStore(db.daoCells()), RoomKmpPendingDaoUnlockStore(db.pendingDaoUnlocks()),
                json, com.rjnr.pocketnode.core.log.NoopLogger, clock,
            )
            val first = detector()
            val second = detector()
            node.scripts[EVENT_ARGS_A] = 1_000L
            first.watch(listOf(WatchedWallet("w1", EVENT_ARGS_A)), com.rjnr.pocketnode.data.gateway.models.NetworkType.TESTNET)
            assertTrue(first.pass(com.rjnr.pocketnode.data.gateway.models.NetworkType.TESTNET, clock.now + 30_000, false, null).isEmpty())
            node.tipNumber = 1_010
            node.scripts[EVENT_ARGS_A] = 1_010L
            node.addRows(EVENT_ARGS_A, eventReceipt("0xr1", 1_005, 3_00000000L))

            val events = withContext(Dispatchers.Default) {
                listOf(
                    async { first.pass(com.rjnr.pocketnode.data.gateway.models.NetworkType.TESTNET, clock.now + 30_000, false, null) },
                    async { first.pass(com.rjnr.pocketnode.data.gateway.models.NetworkType.TESTNET, clock.now + 30_000, false, null) },
                    async { second.pass(com.rjnr.pocketnode.data.gateway.models.NetworkType.TESTNET, clock.now + 30_000, false, null) },
                ).awaitAll().flatten()
            }
            assertEquals(1, events.size, "exactly one pass reports the payment")
            assertEquals(1, store.claims("w1", "TESTNET").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `claims land once and the watermark only moves up`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L)

            val first = store.commitScan("w1", "TESTNET", listOf(claim("k1", block = 120), claim("k2", block = 130)), 130L, 3L)
            assertEquals(listOf("k1", "k2"), first.map { it.claimKey })
            assertEquals(130L, store.activeWatches("TESTNET").single().scannedBlock)

            val second = store.commitScan("w1", "TESTNET", listOf(claim("k2"), claim("k3", block = 140)), 90L, 4L)
            assertEquals(listOf("k3"), second.map { it.claimKey }, "only the new key is answered")
            assertEquals(130L, store.activeWatches("TESTNET").single().scannedBlock, "a lower candidate never lowers it")
            assertEquals(setOf("k1", "k2", "k3"), store.claims("w1", "TESTNET").map { it.claimKey }.toSet())

            store.commitScan("w1", "TESTNET", emptyList(), null, 5L)
            assertEquals(130L, store.activeWatches("TESTNET").single().scannedBlock, "null leaves the watermark")
        }
    }

    @Test
    fun `a missing or retired row writes nothing`() = runTest {
        withStore { store, _ ->
            assertTrue(store.commitScan("ghost", "TESTNET", listOf(claim("k1", wallet = "ghost")), 5L, 1L).isEmpty())
            assertTrue(store.claims("ghost", "TESTNET").isEmpty())

            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L)
            store.retire("w1", 3L)
            assertTrue(store.commitScan("w1", "TESTNET", listOf(claim("k2")), 200L, 4L).isEmpty())
            assertTrue(store.claims("w1", "TESTNET").isEmpty())
            assertFalse(store.setBaselineIfUnset("w1", "TESTNET", 300L, emptyList(), 5L), "a retired row takes no baseline")
        }
    }

    @Test
    fun `retire covers every network and rows are per network`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "MAINNET", 1L)
            assertEquals(1, store.activeWatches("TESTNET").size)
            assertEquals(1, store.activeWatches("MAINNET").size)
            store.retire("w1", 2L)
            assertTrue(store.activeWatches("TESTNET").isEmpty())
            assertTrue(store.activeWatches("MAINNET").isEmpty())
        }
    }

    @Test
    fun `pruning removes old receipt claims and keeps dao claims and recent ones`() = runTest {
        withStore { store, _ ->
            store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
            store.commitScan(
                "w1", "TESTNET",
                listOf(
                    claim("old-rx", kind = "rx", at = 10L),
                    claim("old-dao", kind = "dao", at = 10L),
                    claim("new-rx", kind = "rx", at = 1_000L),
                ),
                null, 2L,
            )
            assertEquals(1, store.pruneReceiptClaims(500L))
            assertEquals(setOf("old-dao", "new-rx"), store.claims("w1", "TESTNET").map { it.claimKey }.toSet())
        }
    }
}

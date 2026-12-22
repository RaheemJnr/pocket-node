package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SubAccountCandidateRecord
import com.rjnr.pocketnode.data.storage.SubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The four registration hooks the iOS wallet list needs from the coordinator:
 * `includeWallet`, `onLandedSet`, `afterLandedLocked`, and
 * `registeredActiveWalletId` set only when the active wallet's script is in
 * the set that landed. Each one's default must leave Android's registration
 * exactly as it was.
 */
class SyncCoordinatorContextHooksTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val network = NetworkType.TESTNET
    private val tip = LightClientFixtures.TIP_HEADER_NUMBER

    private fun argsFor(n: Int) = "0x" + n.toString(16).padStart(2, '0').repeat(20)

    private fun addressFor(args: String) = AddressUtils.encode(
        Script(
            codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
            hashType = "type",
            args = args,
        ),
        network,
    )

    private fun wallet(id: String, n: Int, lastActiveAt: Long = 0L) =
        WalletRecord(id, mainnetAddress = "", testnetAddress = addressFor(argsFor(n)), lastActiveAt = lastActiveAt)

    private val fake = FakeLightClientApi()
        .enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        .enqueueFlag("setScripts", true)
    private val preferences = FakeSyncPreferences()
    private val rows = FakeSyncProgressStore()
    private val directory = SyncWalletDirectory()
    private val clock = FakeClock()

    private var candidates: List<SubAccountCandidateRecord> = emptyList()
    private val candidateStore = object : SubAccountCandidateStore {
        override suspend fun getForParent(parentId: String) = candidates.filter { it.parentWalletId == parentId }
        override suspend fun updateRegisteredFrom(parentId: String, derivationPath: String, fromBlock: Long) = Unit
        override suspend fun allScriptArgs() = candidates.map { it.scriptArgs }
        override suspend fun insertAll(candidates: List<SubAccountCandidateRecord>, createdAt: Long) = Unit
        override suspend fun getByState(state: String) = candidates.filter { it.state == state }
        override suspend fun updateState(parentId: String, derivationPath: String, state: String) = Unit
    }

    private fun coordinator(store: SyncProgressStore = rows) = SyncCoordinator(
        walletRegistry = directory,
        syncProgressStore = store,
        subAccountCandidateStore = candidateStore,
        transactionStore = EmptyTransactionStore,
        lightClient = fake,
        syncPreferences = preferences,
        json = json,
        logger = NoopLogger,
        clock = clock,
        queryContext = Dispatchers.Unconfined,
    )

    private fun context(
        active: String,
        saved: Map<String, Long> = emptyMap(),
    ) = SyncCoordinator.SyncContext(
        network = network,
        activeWalletId = active,
        awaitNodeReady = { true },
        getWalletSyncBlock = { id -> saved[id] ?: 0L },
        onScriptsRegistered = {},
    )

    /** The args of every script the last set carried. */
    private fun lastSetArgs(): List<String> =
        json.decodeFromString<List<JniScriptStatus>>(fake.callsTo("setScripts").last().args[0] as String)
            .map { it.script.args }

    private fun lastSet(): List<JniScriptStatus> =
        json.decodeFromString(fake.callsTo("setScripts").last().args[0] as String)

    // MARK: - includeWallet

    @Test
    fun `the default context registers every wallet as before`() = runTest {
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")

        coordinator().registerAllWalletScripts(context("A"))

        assertEquals(setOf(argsFor(1), argsFor(2)), lastSetArgs().toSet())
    }

    @Test
    fun `includeWallet leaves out the wallets it rejects`() = runTest {
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")

        coordinator().registerAllWalletScripts(context("A").copy(includeWallet = { it == "A" }))

        assertEquals(listOf(argsFor(1)), lastSetArgs())
    }

    @Test
    fun `a wallet the override names is kept whatever includeWallet says`() = runTest {
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "B")

        coordinator().registerAllWalletScripts(
            context("B").copy(
                includeWallet = { it == "A" },
                syncModeOverride = { id -> if (id == "B") SyncMode.RECENT to null else null },
            )
        )

        assertEquals(setOf(argsFor(1), argsFor(2)), lastSetArgs().toSet())
        val b = lastSet().single { it.script.args == argsFor(2) }
        assertEquals("0x${(tip - 200_000L).toString(16)}", b.blockNumber, "the override's mode, not the prefs")
    }

    @Test
    fun `the filter runs before the cap`() = runTest {
        // W1 is the most recent; the active W4 the least. Without the filter
        // the cap of three keeps W4, W1, W2.
        directory.replace(
            listOf(wallet("W1", 1, 40), wallet("W2", 2, 30), wallet("W3", 3, 20), wallet("W4", 4, 10)),
            "W4",
        )

        coordinator().registerAllWalletScripts(context("W4").copy(includeWallet = { it != "W1" }))

        assertEquals(listOf(argsFor(4), argsFor(2), argsFor(3)), lastSetArgs(), "active first, then by recency")
    }

    @Test
    fun `the filter runs before the BALANCED lag check`() = runTest {
        // B is far ahead. Counted, it would make C a laggard and drop it;
        // filtered out first, it is not the reference.
        preferences.setSyncStrategy(SyncStrategy.BALANCED)
        directory.replace(listOf(wallet("A", 1, 3), wallet("B", 2, 2), wallet("C", 3, 1)), "A")
        val saved = mapOf("A" to 10L, "B" to 1_000_000L, "C" to 1L)

        coordinator().registerAllWalletScripts(context("A", saved).copy(includeWallet = { it != "B" }))

        assertEquals(listOf(argsFor(1), argsFor(3)), lastSetArgs())
    }

    @Test
    fun `the BALANCED re-evaluation applies the same filter`() = runTest {
        preferences.setSyncStrategy(SyncStrategy.BALANCED)
        directory.replace(listOf(wallet("A", 1, 3), wallet("B", 2, 2), wallet("C", 3, 1)), "A")
        val saved = mapOf("A" to 10L, "B" to 1_000_000L, "C" to 1L)

        coordinator().maybeReregisterBalanced(context("A", saved).copy(includeWallet = { it != "B" }))

        assertEquals(listOf(argsFor(1), argsFor(3)), lastSetArgs())
    }

    // MARK: - onLandedSet

    @Test
    fun `onLandedSet reports the landed wallets and their start blocks without the candidates`() = runTest {
        candidates = listOf(
            SubAccountCandidateRecord("A", "m/44'/309'/1'/0/0", 1, argsFor(9)),
        )
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        // A's legacy saved point (no record, no cursor) is read from the store.
        rows.rows["A" to network.name] = SyncProgressRecord("A", network.name, 5_000L, 5_000L, 0L)
        val calls = mutableListOf<Pair<Set<String>, Map<String, Long>>>()

        coordinator().registerAllWalletScripts(
            context("A", saved = mapOf("A" to 5_000L)).copy(
                onLandedSet = { ids, starts -> calls += ids to starts },
                syncModeOverride = { id -> if (id == "B") SyncMode.RECENT to null else null },
            )
        )

        assertEquals(3, lastSetArgs().size, "the candidate was registered")
        assertEquals(
            listOf(setOf("A", "B") to mapOf("A" to 5_000L, "B" to tip - 200_000L)),
            calls,
            "once per landing, with the exact start each wallet registered from",
        )
    }

    @Test
    fun `onLandedSet and afterLandedLocked do not run for a refused set`() = runTest {
        fake.reset()
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER).enqueueFlag("setScripts", false)
        directory.replace(listOf(wallet("A", 1)), "A")
        var landedCalls = 0
        var afterCalls = 0
        var notLandedCalls = 0

        assertFailsWith<Exception> {
            coordinator().registerAllWalletScripts(
                context("A").copy(
                    onLandedSet = { _, _ -> landedCalls++ },
                    afterLandedLocked = { afterCalls++ },
                    onSetScriptsNotLanded = { notLandedCalls++ },
                )
            )
        }

        assertEquals(0, landedCalls)
        assertEquals(0, afterCalls)
        assertEquals(1, notLandedCalls)
        assertTrue(rows.rows.isEmpty())
    }

    // MARK: - afterLandedLocked

    @Test
    fun `afterLandedLocked runs under the lock and non-cancellable after the bookkeeping`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        val coordinator = coordinator()
        var lockedDuring = false
        var finished = false
        var rowDuring: SyncProgressRecord? = null
        lateinit var registration: Job

        registration = launch {
            coordinator.registerAllWalletScripts(
                context("A").copy(
                    afterLandedLocked = {
                        lockedDuring = coordinator.isRegistrationLocked
                        rowDuring = rows.rows["A" to network.name]
                        // Cancelled right here, it must still finish.
                        registration.cancel()
                        delay(1)
                        finished = true
                    },
                )
            )
        }
        registration.join()

        assertTrue(lockedDuring, "no other registration or poll can run in between")
        assertTrue(finished, "a cancellation does not cut it short")
        assertEquals(
            historicalStartBlock(preferences.getSyncMode(walletId = "A"), null, tip, network),
            rowDuring?.lightStartBlockNumber,
            "the bookkeeping row was already written",
        )
    }

    @Test
    fun `afterLandedLocked still runs when the bookkeeping after the set throws`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        val failing = object : SyncProgressStore by rows {
            override suspend fun updateLightStart(walletId: String, network: String, lightStart: Long, ts: Long): Int =
                throw IllegalStateException("disk full")
            override suspend fun lowerLightStart(walletId: String, network: String, lightStart: Long, ts: Long): Int =
                throw IllegalStateException("disk full")
        }
        var afterCalls = 0

        assertFailsWith<IllegalStateException> {
            coordinator(failing).registerAllWalletScripts(
                context("A").copy(afterLandedLocked = { afterCalls++ })
            )
        }

        assertEquals(1, afterCalls)
    }

    // MARK: - registeredActiveWalletId

    /** The context iOS builds: only a set carrying the active wallet records it. */
    private fun iosContext(active: String) = context(active).copy(requireActiveInLandedSet = true)

    @Test
    fun `by default a landed set records its active wallet as Android always has`() = runTest {
        // Android-shaped: the active wallet's address does not decode, so its
        // script is not in the set, and b531cf90 still recorded it.
        directory.replace(
            listOf(WalletRecord("A", "", "ckt1notanaddress", 0L), wallet("B", 2)),
            "A",
        )
        val coordinator = coordinator()

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(listOf(argsFor(2)), lastSetArgs())
        assertEquals("A", coordinator.registeredActiveWalletId)
    }

    @Test
    fun `with requireActiveInLandedSet a set without the active wallet does not mark it registered`() = runTest {
        directory.replace(
            listOf(WalletRecord("A", "", "ckt1notanaddress", 0L), wallet("B", 2)),
            "A",
        )
        val coordinator = coordinator()

        coordinator.registerAllWalletScripts(iosContext("A"))

        assertEquals(listOf(argsFor(2)), lastSetArgs())
        assertNull(coordinator.registeredActiveWalletId)
    }

    @Test
    fun `with requireActiveInLandedSet a set filtered to other wallets does not mark the active one`() = runTest {
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        val coordinator = coordinator()

        coordinator.registerAllWalletScripts(iosContext("A").copy(includeWallet = { it == "B" }))

        assertNull(coordinator.registeredActiveWalletId)

        coordinator.registerAllWalletScripts(iosContext("A"))

        assertEquals("A", coordinator.registeredActiveWalletId, "and a set that carries it does")
    }

    @Test
    fun `a candidate placeholder never counts as the active wallet`() = runTest {
        // Candidates register under the empty id; an empty active id must not
        // read as registered because of them.
        candidates = listOf(SubAccountCandidateRecord("A", "m/44'/309'/0'/0/1", 0, argsFor(9)))
        directory.replace(listOf(wallet("A", 1)), "A")
        val coordinator = coordinator()

        coordinator.registerAllWalletScripts(iosContext(""))

        assertEquals(2, lastSetArgs().size, "the candidate was in the set")
        assertNull(coordinator.registeredActiveWalletId)
    }

    @Test
    fun `by default the recorded active wallet does not depend on candidates`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        val without = coordinator().also { it.registerAllWalletScripts(context("")) }.registeredActiveWalletId
        candidates = listOf(SubAccountCandidateRecord("A", "m/44'/309'/0'/0/1", 0, argsFor(9)))
        val with = coordinator().also { it.registerAllWalletScripts(context("")) }.registeredActiveWalletId

        assertEquals(without, with)
    }
}

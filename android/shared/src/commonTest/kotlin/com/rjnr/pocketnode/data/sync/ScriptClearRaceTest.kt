package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.EmptySubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The erase's pending script clear against a first registration that lands
 * while it waits for the registration lock: the decision to send the empty
 * set is taken again under the lock, so the set that just landed is never
 * emptied.
 */
class ScriptClearRaceTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scriptArgs = "0xda648442dbb7347e467d1d09da13e5cd3a0ef0e1"
    private val address = AddressUtils.encode(
        Script("0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8", "type", scriptArgs),
        NetworkType.TESTNET,
    )
    private val walletId = "wallet-w"
    private val fake = FakeLightClientApi()
    private val inner = FakeSyncPreferences()

    private class HookedPrefs(private val inner: FakeSyncPreferences) : SyncPreferences by inner {
        var beforeSetSyncMode: (() -> Unit)? = null
        override fun setSyncMode(mode: SyncMode, network: NetworkType?, walletId: String?) {
            beforeSetSyncMode?.let { beforeSetSyncMode = null; it() }
            inner.setSyncMode(mode, network, walletId)
        }
    }

    private val preferences = HookedPrefs(inner)
    private val rows = FakeSyncProgressStore()
    private val registry = SyncWalletDirectory()
    private val clock = FakeClock()
    private val coordinator = SyncCoordinator(
        walletRegistry = registry, syncProgressStore = rows,
        subAccountCandidateStore = EmptySubAccountCandidateStore, transactionStore = EmptyTransactionStore,
        lightClient = fake, syncPreferences = preferences, json = json, logger = NoopLogger,
        clock = clock, queryContext = Dispatchers.Unconfined,
    )
    private val service = SingleWalletSyncService(
        coordinator = coordinator,
        engine = SyncEngine(fake, preferences, json, NoopLogger, clock, Dispatchers.Unconfined),
        syncProgressStore = rows, directory = registry, syncPreferences = preferences,
        logger = NoopLogger, clock = clock,
    )

    @Test
    fun `a settle racing a first registration never empties the set that just landed`() = runTest {
        // Flag pending (erase earlier); new wallet W, no sync mode yet.
        service.setWallets(
            listOf(WalletRecord(walletId, mainnetAddress = "", testnetAddress = address, lastActiveAt = 0L)),
            ActiveWallet(address, scriptArgs), walletId, NetworkType.TESTNET,
        )
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueueFlag("setScripts", true) // W's registration
        fake.enqueueFlag("setScripts", true) // the settle's empty set

        var settle: Job? = null
        var outcome: ScriptClearOutcome? = null
        // Inside registerWallet's locked onLandedSet, right before W's mode is written.
        preferences.beforeSetSyncMode = {
            settle = launch(start = CoroutineStart.UNDISPATCHED) {
                outcome = service.settleScriptClear { true }
            }
        }
        assertTrue(service.registerWallet(SyncMode.RECENT, null, walletId) { true })
        assertNotNull(settle).join()

        val sets = fake.callsTo("setScripts").map { it.args[0] as String }
        assertEquals(SyncMode.RECENT, inner.getSyncModeOrNull(walletId = walletId))
        assertNotEquals("[]", sets.last(), "W's registration was emptied by the settle")
        assertEquals(walletId, coordinator.registeredActiveWalletId)
        assertTrue(sets.none { it == "[]" }, "no empty set was sent at all")
        assertEquals(ScriptClearOutcome.PENDING, outcome, "the raced settle sends nothing and stays pending")
        assertTrue(service.isRegistered.value)

        // The next settle sees the landed registration: the set is clean.
        assertEquals(ScriptClearOutcome.CLEARED, service.settleScriptClear { true })
        assertEquals(sets.size, fake.callsTo("setScripts").size, "still nothing sent")
        service.close()
    }

    @Test
    fun `the default predicate keeps sending the empty set`() = runTest {
        fake.enqueueFlag("setScripts", true)
        assertTrue(coordinator.unregisterAll({ true }))
        assertEquals(listOf("[]"), fake.callsTo("setScripts").map { it.args[0] as String })
    }
}

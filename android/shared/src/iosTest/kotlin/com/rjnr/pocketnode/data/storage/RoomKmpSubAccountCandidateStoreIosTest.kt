package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.sync.ActiveWallet
import com.rjnr.pocketnode.data.sync.SingleWalletSyncService
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [RoomKmpSubAccountCandidateStore] against a real per-network database on the
 * simulator: the row mapping, the keep-min registered start (which lives in
 * the SQL, not in a read-modify-write), and that an empty table answers what
 * [EmptySubAccountCandidateStore] did. Plus the other half of "the wallet list
 * lives in wallet.json": a full registration through the iOS sync stack never
 * writes the `wallets` table.
 */
class RoomKmpSubAccountCandidateStoreIosTest {

    private val path = NSTemporaryDirectory() + "m4-candidates-${Random.nextLong()}.db"
    private val db = createIosPocketNodeCoreDatabase(path)
    private val store = RoomKmpSubAccountCandidateStore(db.subAccountCandidates())

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        db.close()
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    private fun row(
        parent: String,
        path: String,
        accountIndex: Int,
        args: String,
        state: String = SubAccountCandidateRecord.STATE_PENDING,
        registeredFrom: Long = 0L,
    ) = SubAccountCandidateRow(
        parentWalletId = parent,
        derivationPath = path,
        accountIndex = accountIndex,
        scriptArgs = args,
        state = state,
        createdAt = 1L,
        registeredFromBlock = registeredFrom,
    )

    @Test
    fun `an empty table answers what the empty store did`() = runTest {
        assertEquals(EmptySubAccountCandidateStore.getForParent("A"), store.getForParent("A"))
        assertEquals(EmptySubAccountCandidateStore.allScriptArgs(), store.allScriptArgs())
        store.updateRegisteredFrom("A", "m/44'/309'/1'/0/0", 100L)
        assertTrue(store.getForParent("A").isEmpty(), "updating a missing row creates nothing")
    }

    @Test
    fun `rows map to records field for field and lowest account first`() = runTest {
        db.subAccountCandidates().insertAll(
            listOf(
                row("A", "m/44'/309'/2'/0/0", 2, "0x02", SubAccountCandidateRecord.STATE_FOUND, 7L),
                row("A", "m/44'/309'/1'/0/0", 1, "0x01"),
                row("B", "m/44'/309'/1'/0/0", 1, "0x03"),
            )
        )

        assertEquals(
            listOf(
                SubAccountCandidateRecord("A", "m/44'/309'/1'/0/0", 1, "0x01"),
                SubAccountCandidateRecord(
                    "A", "m/44'/309'/2'/0/0", 2, "0x02", SubAccountCandidateRecord.STATE_FOUND, 7L,
                ),
            ),
            store.getForParent("A"),
        )
    }

    @Test
    fun `the registered start keeps the lowest block ever used`() = runTest {
        db.subAccountCandidates().insertAll(listOf(row("A", "p", 1, "0x01")))

        store.updateRegisteredFrom("A", "p", 5_000L)
        store.updateRegisteredFrom("A", "p", 9_000L)
        assertEquals(5_000L, store.getForParent("A").single().registeredFromBlock, "a later, higher start is ignored")

        store.updateRegisteredFrom("A", "p", 2_000L)
        assertEquals(2_000L, store.getForParent("A").single().registeredFromBlock)
    }

    @Test
    fun `every candidate's args are known and across parents`() = runTest {
        db.subAccountCandidates().insertAll(
            listOf(row("A", "p1", 1, "0x01"), row("B", "p2", 1, "0x02", SubAccountCandidateRecord.STATE_EMPTY))
        )

        assertEquals(setOf("0x01", "0x02"), store.allScriptArgs().toSet())
    }

    @Test
    fun `insertAll writes records ignores a repeat and getByState and updateState move a slot`() = runTest {
        val first = SubAccountCandidateRecord("A", "m/44'/309'/1'/0/0", 1, "0x01")
        val second = SubAccountCandidateRecord("A", "m/44'/309'/2'/0/0", 2, "0x02", registeredFromBlock = 9L)

        store.insertAll(listOf(first, second), createdAt = 5L)
        assertEquals(listOf(first, second), store.getForParent("A"))
        assertEquals(5L, db.subAccountCandidates().getForParent("A").first().createdAt)

        store.updateState("A", first.derivationPath, SubAccountCandidateRecord.STATE_FOUND)
        assertEquals(
            listOf(first.copy(state = SubAccountCandidateRecord.STATE_FOUND)),
            store.getByState(SubAccountCandidateRecord.STATE_FOUND),
        )
        assertEquals(listOf(second), store.getByState(SubAccountCandidateRecord.STATE_PENDING))

        // IGNORE: writing the same slot again must not reset a FOUND state.
        store.insertAll(listOf(first), createdAt = 6L)
        assertEquals(SubAccountCandidateRecord.STATE_FOUND, store.getForParent("A").first().state)

        // A missing row is a no-op, not an insert.
        store.updateState("A", "m/44'/309'/9'/0/0", SubAccountCandidateRecord.STATE_FOUND)
        assertEquals(2, store.getForParent("A").size)
    }

    @Test
    fun `the throwing members Swift calls do what the interface members do`() = runTest {
        val first = SubAccountCandidateRecord("A", "m/44'/309'/1'/0/0", 1, "0x01")
        val second = SubAccountCandidateRecord("A", "m/44'/309'/2'/0/0", 2, "0x02")

        store.recordSlots(listOf(first, second), createdAt = 3L)
        assertEquals(listOf(first, second), store.slotsOf("A"))

        store.moveSlot("A", first.derivationPath, SubAccountCandidateRecord.STATE_FOUND)
        assertEquals(
            listOf(first.copy(state = SubAccountCandidateRecord.STATE_FOUND)),
            store.slotsIn(SubAccountCandidateRecord.STATE_FOUND),
        )
        assertEquals(store.getByState(SubAccountCandidateRecord.STATE_PENDING), store.slotsIn(SubAccountCandidateRecord.STATE_PENDING))
    }

    @Test
    fun `a full registration never writes the wallets table`() = runTest {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val args = "0xda648442dbb7347e467d1d09da13e5cd3a0ef0e1"
        val address = AddressUtils.encode(
            Script(
                codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
                hashType = "type",
                args = args,
            ),
            NetworkType.TESTNET,
        )
        val fake = FakeLightClientApi()
            .enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
            .enqueueFlag("setScripts", true)
        val preferences = FakeSyncPreferences()
        val clock = FakeClock()
        val progress = RoomKmpSyncProgressStore(db.syncProgress())
        val directory = SyncWalletDirectory()
        val service = SingleWalletSyncService(
            coordinator = SyncCoordinator(
                walletRegistry = directory,
                syncProgressStore = progress,
                subAccountCandidateStore = store,
                transactionStore = EmptyTransactionStore,
                lightClient = fake,
                syncPreferences = preferences,
                json = json,
                logger = NoopLogger,
                clock = clock,
                queryContext = Dispatchers.Unconfined,
            ),
            engine = SyncEngine(fake, preferences, json, NoopLogger, clock, Dispatchers.Unconfined),
            syncProgressStore = progress,
            directory = directory,
            syncPreferences = preferences,
            logger = NoopLogger,
            clock = clock,
        )
        service.setWallets(
            listOf(WalletRecord("A", "", address, 0L)),
            ActiveWallet(address, args),
            "A",
            NetworkType.TESTNET,
        )

        service.prepareActiveWallet()
        assertTrue(service.registerWallet(SyncMode.RECENT, null, "A") { true })
        service.reregisterFromSavedProgress { true }
        service.ensureActiveRegistered { true }

        assertTrue(progress.getAllForNetwork("TESTNET").isNotEmpty(), "the registration did write")
        assertTrue(db.wallets().getAll().isEmpty(), "iOS keeps its wallet list in wallet.json")
        service.close()
    }
}

package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.gateway.models.*
import com.rjnr.pocketnode.data.storage.*
import com.rjnr.pocketnode.data.wallet.AddressUtils
import io.mockk.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class HistoryRecoveryContractTest {
    private lateinit var db: AppDatabase
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val generation = "a".repeat(32)
    private val script = Script("0x" + "1".repeat(64), "type", "0x01")
    private val inactiveScript = script.copy(args = "0x02")
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
    }
    @After fun close() = db.close()
    private fun tip() = json.encodeToString(JniHeaderView("hash", "0x14", "0x0", "0x0", "parent", "tx", "prop", "extra", "dao", "0x0"))
    private fun registry() = object : WalletRegistry {
        override suspend fun allWallets() = listOf(
            WalletRecord("active", AddressUtils.encode(script, NetworkType.MAINNET), "", 2),
            WalletRecord("inactive", AddressUtils.encode(inactiveScript, NetworkType.MAINNET), "", 1),
        )
    }
    private fun assemblyPreferences() = mockk<com.rjnr.pocketnode.core.prefs.SyncPreferences>(relaxed = true) {
        every { getSyncStrategy() } returns com.rjnr.pocketnode.core.prefs.SyncStrategy.ALL_WALLETS
        every { getSyncMode(any(), any()) } returns SyncMode.RECENT
    }
    private fun assemblyContext() = SyncCoordinator.SyncContext(network = NetworkType.MAINNET,
        activeWalletId = "active", awaitNodeReady = { true }, onScriptsRegistered = {})

    private val childScript = script.copy(args = "0x" + "ab".repeat(20))
    private val siblingScript = script.copy(args = "0x" + "cd".repeat(20))

    /** A FOUND candidate for the child and a PENDING sibling. */
    private suspend fun candidates() {
        db.subAccountCandidateDao().insertAll(listOf(
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity("active", "m/44'/309'/1'/0/0", 1, childScript.args, "FOUND", 1),
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity("active", "m/44'/309'/2'/0/0", 2, siblingScript.args, "PENDING", 1),
        ))
    }

    @Test fun `restoring a candidate marks it restored and the child registers from its seeded start`() = runTest {
        candidates()

        db.subAccountCandidateDao().markRestored("active", "m/44'/309'/1'/0/0")

        val states = db.subAccountCandidateDao().getForParent("active").associate { it.accountIndex to it.state }
        assertEquals("RESTORED", states[1])
        assertEquals("PENDING", states[2])

        // The restored child is a wallet now; its seeded start (#624) applies.
        val payloads = mutableListOf<String>()
        val api = mockk<LightClientApi>(relaxed = true) {
            every { getTipHeader() } returns tip()
            every { setScripts(capture(payloads), any()) } returns true
        }
        val coordinator = SyncCoordinator(registry(), mockk(relaxed = true), RoomSubAccountCandidateStore(db.subAccountCandidateDao()),
            mockk(relaxed = true), api, mockk(relaxed = true), json, NoopLogger, historyRecovery = db.historyRecovery())
        assertTrue(coordinator.setScriptsAndRecord(listOf(JniScriptStatus(childScript, "lock", "0x2710")), listOf("child"),
            SyncCoordinator.CMD_SET_SCRIPTS_ALL, NetworkType.MAINNET))
        val sent = json.decodeFromString<List<JniScriptStatus>>(payloads.single()).single { it.script == childScript }
        assertEquals("0x2710", sent.blockNumber)
        assertFalse(sent.historyRecovery)
    }

    @Test fun `startup repair restores a candidate whose child wallet exists`() = runTest {
        candidates()
        // createSubAccount committed the child but markRestored failed.
        db.walletDao().insert(com.rjnr.pocketnode.data.database.entity.WalletEntity(
            walletId = "child", name = "child", type = "mnemonic", derivationPath = "m/44'/309'/1'/0/0",
            parentWalletId = "active", accountIndex = 1, mainnetAddress = "ckb1c", testnetAddress = "ckt1c",
            isActive = false, createdAt = 0L, lastActiveAt = 0L))

        assertEquals(1, db.subAccountCandidateDao().restoreCandidatesWithWallets())

        val states = db.subAccountCandidateDao().getForParent("active").associate { it.accountIndex to it.state }
        assertEquals("RESTORED", states[1])
        assertEquals("PENDING", states[2])
        assertEquals(0, db.subAccountCandidateDao().restoreCandidatesWithWallets())
    }


    /**
     * P3/P6: after an upgrade (the epoch recorded, no job queued) and on a
     * fresh install alike, registration is ordinary: each wallet resumes at
     * its cursor, candidates register from their own historical start,
     * nothing is sent from genesis with historyRecovery, and no discovery job
     * is created implicitly.
     */
    @Test fun `upgrade and fresh install register at their cursors with no implicit recovery`() = runTest {
        db.historyRecovery().recordEpoch("MAINNET", generation)
        db.subAccountCandidateDao().insertAll((1..3).map {
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity("active", "path$it", it,
                "0x${(it + 80).toString(16)}", "PENDING", 1)
        })
        val payloads = mutableListOf<String>()
        val api = mockk<LightClientApi>(relaxed = true) {
            every { getTipHeader() } returns tip()
            every { getScripts() } returns "[" + cursor(script, 19_100_000L) + "," + cursor(inactiveScript, 19_050_000L) + "]"
            every { setScripts(capture(payloads), any()) } returns true
        }
        // No record: each wallet resumes from its cursor, never below it to its start choice.
        val coordinator = SyncCoordinator(registry(), startStore(mapOf("active" to 100L, "inactive" to 100L)),
            RoomSubAccountCandidateStore(db.subAccountCandidateDao()),
            mockk(relaxed = true), api, assemblyPreferences(), json, NoopLogger, historyRecovery = db.historyRecovery())
        coordinator.registerAllWalletScripts(SyncCoordinator.SyncContext(network = NetworkType.MAINNET,
            activeWalletId = "active", awaitNodeReady = { true }, onScriptsRegistered = {}))
        val sent = json.decodeFromString<List<JniScriptStatus>>(payloads.single())
        assertTrue("nothing registers from genesis with recovery", sent.none { it.historyRecovery })
        assertEquals("0x" + 19_100_000L.toString(16), sent.single { it.script == script }.blockNumber)
        assertEquals("0x" + 19_050_000L.toString(16), sent.single { it.script == inactiveScript }.blockNumber)
        val candidates = sent.filter { it.script != script && it.script != inactiveScript }
        assertEquals(3, candidates.size)
        val candidateStart = candidateScanStart(historicalStartBlock(SyncMode.RECENT, null, 0x14, NetworkType.MAINNET), null, 0x14)
        assertTrue("candidates use candidateScanStart", candidates.all { it.blockNumber == "0x" + candidateStart.toString(16) })
        db.openHelper.writableDatabase.query("SELECT (SELECT COUNT(*) FROM history_recovery_jobs) + (SELECT COUNT(*) FROM history_script_recovery_jobs)").use {
            assertTrue(it.moveToFirst()); assertEquals("no implicit discovery jobs", 0, it.getInt(0))
        }
    }

    /**
     * F2/A3: a script the light client reports unseeded registers from the
     * wallet's own start (here its earliest archived transaction minus the
     * margin), never its saved block and never the tip-relative mode start.
     * F8: the flag is matched on the full script, so a same-args script with
     * another hash type does not mark the inactive wallet.
     */
    /**
     * A3b (G2): an unseeded own start can sit above the native cursor (no
     * progress and no hints: the mode start). The registration is capped at
     * the cursor the light client reports, so nothing above it is skipped.
     */
    @Test fun `an unseeded registration never starts above the native cursor`() = runTest {
        db.historyRecovery().recordEpoch("MAINNET", generation)
        val payloads = mutableListOf<String>()
        val api = mockk<LightClientApi>(relaxed = true) {
            every { getTipHeader() } returns tip()
            every { getScripts() } returns
                """[{"script":${json.encodeToString(script)},"script_type":"lock","block_number":"0x1f4","history_unseeded":true}]"""
            every { setScripts(capture(payloads), any()) } returns true
        }
        val coordinator = SyncCoordinator(registry(), mockk(relaxed = true), RoomSubAccountCandidateStore(db.subAccountCandidateDao()),
            mockk(relaxed = true), api, assemblyPreferences(), json, NoopLogger, historyRecovery = db.historyRecovery())
        coordinator.registerAllWalletScripts(SyncCoordinator.SyncContext(network = NetworkType.MAINNET,
            activeWalletId = "active", awaitNodeReady = { true }, onScriptsRegistered = {}))
        val sent = json.decodeFromString<List<JniScriptStatus>>(payloads.single()).single { it.script == script }
        val start = sent.blockNumber.removePrefix("0x").toLong(16)
        assertTrue("starts at or below the native cursor 500, got $start", start in 1..500)
    }

    /** The real start store over this test's database, seeded with these start choices. */
    private suspend fun startStore(starts: Map<String, Long>): SyncStartStore {
        for ((id, block) in starts) db.syncStartDao().seed(id, "MAINNET", block, 0L)
        return RoomKmpSyncStartStore(db.syncStartDao())
    }

    /** A get_scripts entry: the script registered with its cursor at [block]. */
    private fun cursor(script: Script, block: Long) =
        """{"script":${json.encodeToString(script)},"script_type":"lock","block_number":"0x${block.toString(16)}"}"""

    @Test fun `an unseeded script registers from the wallet's own start`() = runTest {
        db.historyRecovery().recordEpoch("MAINNET", generation)
        db.openHelper.writableDatabase.execSQL("INSERT INTO history_archive VALUES ('active', 'MAINNET', 'old', '0x${15_000_000L.toString(16)}', NULL, NULL, 'in', NULL)")
        val payloads = mutableListOf<String>()
        val api = mockk<LightClientApi>(relaxed = true) {
            every { getTipHeader() } returns tip()
            every { getScripts() } returns "[" +
                """{"script":${json.encodeToString(script)},"script_type":"lock","block_number":"0x1312d00","history_unseeded":true},""" +
                """{"script":${json.encodeToString(inactiveScript.copy(hashType = "data"))},"script_type":"lock","block_number":"0x0","history_unseeded":true},""" +
                cursor(inactiveScript, 19_100_000L) +
                "]"
            every { setScripts(capture(payloads), any()) } returns true
        }
        val coordinator = SyncCoordinator(registry(), startStore(mapOf("active" to 19_100_000L, "inactive" to 19_100_000L)),
            RoomSubAccountCandidateStore(db.subAccountCandidateDao()),
            mockk(relaxed = true), api, assemblyPreferences(), json, NoopLogger, historyRecovery = db.historyRecovery())
        coordinator.registerAllWalletScripts(SyncCoordinator.SyncContext(network = NetworkType.MAINNET,
            activeWalletId = "active", awaitNodeReady = { true }, onScriptsRegistered = {}))
        val sent = json.decodeFromString<List<JniScriptStatus>>(payloads.single())
        assertEquals("0x" + (15_000_000L - 1_000L).toString(16), sent.single { it.script == script }.blockNumber)
        assertEquals("0x" + 19_100_000L.toString(16), sent.single { it.script == inactiveScript }.blockNumber)
    }
}

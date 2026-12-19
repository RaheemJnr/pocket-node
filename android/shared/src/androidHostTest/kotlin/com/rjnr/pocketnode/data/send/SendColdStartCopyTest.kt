package com.rjnr.pocketnode.data.send

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.transaction.RecipientOutput
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.validation.NetworkValidator
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Reviewer r2: with the light client not started (every query null, no tip), Review should say "starting up". */
class SendColdStartCopyTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val script: Script = WalletDerivation.lockScript(WalletDerivation.publicKey(ByteArray(32) { 1 }))
    private val address = AddressUtils.encode(script, NetworkType.TESTNET)
    private val toAddress = AddressUtils.encode(script.copy(args = "0x" + "bb".repeat(20)), NetworkType.TESTNET)

    @Test fun coldStartReviewSaysStartingUp() = runBlocking<Unit> {
        val api = FakeLightClientApi()
        val q = Dispatchers.Default
        val prefs = FakeSyncPreferences(); val tx = FakeTransactionStore()
        val ledger = LedgerReader(api, FakeBalanceCache(), tx, FakeHeaderCache(), FakeWalletRegistry(),
            FakeSubAccountCandidateStore(), prefs, FakeUiPreferences(), json, NoopLogger, q)
        val pipeline = SendPipeline(api, TransactionBuilder(NetworkValidator()), ledger, FakePendingBroadcastStore(), tx,
            SyncEngine(api, prefs, json, NoopLogger, queryContext = q),
            SyncCoordinator(FakeWalletRegistry(), FakeSyncProgressStore(), FakeSubAccountCandidateStore(), tx, api, prefs, json, NoopLogger, queryContext = q),
            FakeUiPreferences(), json, NoopLogger, NoDaoRecoveryAdoption, queryContext = q)
        val ctx = SendContext(NetworkType.TESTNET, "w1", script, { false }, this)
        val error = runCatching { pipeline.previewTransfer(ctx, address, listOf(RecipientOutput(toAddress, 100_00000000L))) }
            .exceptionOrNull()
        val raw = error?.message ?: "none"
        val key = classifySendError(raw).key
        assertEquals(SendErrorKey.NODE_NOT_READY, key, "raw=[$raw] key=[$key]")
    }
}

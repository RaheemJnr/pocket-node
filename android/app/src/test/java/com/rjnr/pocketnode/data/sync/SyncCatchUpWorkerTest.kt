package com.rjnr.pocketnode.data.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.events.EventPassRunner
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.NodeLifecycle
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.wallet.WalletInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SyncCatchUpWorkerTest {

    private val repository = mockk<GatewayRepository>(relaxed = true)
    private val nodeLifecycle = mockk<NodeLifecycle>(relaxed = true)
    private val catchUp = mockk<CatchUp>()
    private val runner = mockk<EventPassRunner>()

    /** Every call the worker makes on the catch-up and the runner, in order. */
    private val calls = mutableListOf<String>()

    private fun worker(catchUp: CatchUp = this.catchUp): SyncCatchUpWorker {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return SyncCatchUpWorker(
            context, mockk<WorkerParameters>(relaxed = true),
            repository, nodeLifecycle, catchUp, runner, NoopLogger,
        )
    }

    private val activeArgs = "0x" + "aa".repeat(20)
    private val activeInfo = WalletInfo(
        publicKey = "", script = Script(Script.SECP256K1_CODE_HASH, "type", activeArgs),
        testnetAddress = "", mainnetAddress = "",
    )

    private fun result(outcome: CatchUp.Outcome) = CatchUp.Result(
        outcome = outcome, tipFresh = true, tipStart = 10L, tipEnd = 20L,
        minScriptStart = 5L, minScriptEnd = 15L, peersMax = 3, elapsedMs = 1_000L,
    )

    private fun stubRunner() {
        every { runner.isAppInForeground() } returns false
        coEvery { runner.runPass(any(), any(), any()) } coAnswers {
            calls += "pass:${secondArg<String>()}"
            0
        }
    }

    @Test
    fun runsPassAfterCatchUpWhateverOutcome() = runBlocking {
        coEvery { repository.hasWallet() } returns true
        every { nodeLifecycle.isNodeReady } returns false
        every { repository.walletInfo } returns MutableStateFlow(activeInfo)
        stubRunner()

        for (outcome in CatchUp.Outcome.entries) {
            calls.clear()
            coEvery { catchUp.run(any(), any(), any()) } coAnswers {
                calls += "catchUp"
                result(outcome)
            }

            assertEquals(ListenableWorker.Result.success(), worker().catchUpThenCheckEvents())

            assertEquals("$outcome", listOf("catchUp", "pass:worker"), calls)
        }

        // A catch-up that throws still gets its pass, and asks for a retry.
        calls.clear()
        coEvery { catchUp.run(any(), any(), any()) } coAnswers {
            calls += "catchUp"
            throw IllegalStateException("bridge down")
        }

        assertEquals(ListenableWorker.Result.retry(), worker().catchUpThenCheckEvents())

        assertEquals(listOf("catchUp", "pass:worker"), calls)
    }

    @Test
    fun noWalletMeansNoCatchUpAndNoPass() = runBlocking {
        coEvery { repository.hasWallet() } returns false
        stubRunner()

        assertEquals(ListenableWorker.Result.success(), worker().catchUpThenCheckEvents())

        coVerify(exactly = 0) { catchUp.run(any(), any(), any()) }
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun stopsWhenTheActiveWalletIsSyncedEvenIfAnotherWalletLags() = runBlocking {
        coEvery { repository.hasWallet() } returns true
        every { nodeLifecycle.isNodeReady } returns true
        every { repository.walletInfo } returns MutableStateFlow(activeInfo)
        coEvery { nodeLifecycle.awaitNodeReady() } returns true
        stubRunner()
        val now = System.currentTimeMillis()
        val api = mockk<LightClientApi>()
        every { api.getTipHeader() } returns """{"hash":"0x00","number":"0x3e8","epoch":"0x0",
            "timestamp":"0x${now.toString(16)}","parent_hash":"0x00","transactions_root":"0x00",
            "proposals_hash":"0x00","extra_hash":"0x00","dao":"0x00","nonce":"0x0"}"""
        // The active wallet is at the tip; a second registered wallet is far behind.
        every { api.getScripts() } returns """[
            {"script":{"code_hash":"0x9b","hash_type":"type","args":"$activeArgs"},"script_type":"lock","block_number":"0x3e8"},
            {"script":{"code_hash":"0x9b","hash_type":"type","args":"0x${"bb".repeat(20)}"},"script_type":"lock","block_number":"0x0"}]"""
        every { api.getPeers() } returns "[]"
        val real = CatchUp(api, Json { ignoreUnknownKeys = true }, NoopLogger, SystemClock, pollMs = 5_000)

        // The worker's own bound is 8 minutes: a worker that waited for the lagging wallet would
        // sit here, so give it a few seconds.
        val outcome = withTimeoutOrNull(4_000) { worker(real).catchUpThenCheckEvents() }

        assertEquals(ListenableWorker.Result.success(), outcome)
        assertEquals(listOf("pass:worker"), calls)
        io.mockk.verify(exactly = 1) { api.getTipHeader() }
        io.mockk.verify(exactly = 1) { api.getScripts() }
        io.mockk.verify(exactly = 1) { api.getPeers() }
    }
}

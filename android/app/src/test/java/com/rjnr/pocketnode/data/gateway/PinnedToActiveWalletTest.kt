package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import io.mockk.every
import io.mockk.mockk
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Public #189: a wallet or network switch during the IO hop must abort the DAO and
 * gap-limit call instead of running it against the new wallet. Wallet and network are
 * captured by the same helper, so the network switch pins both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PinnedToActiveWalletTest {
    private lateinit var db: AppDatabase
    private var network = NetworkType.TESTNET

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private fun repository(): GatewayRepository {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val lifecycle = mockk<NodeLifecycle>(relaxed = true)
        every { lifecycle.currentNetwork } answers { network }
        return testGatewayRepository(
            db = db,
            walletPreferences = WalletPreferences(context, NoopLogger),
            nodeLifecycle = lifecycle,
        )
    }

    /** Runs the dispatched block after [beforeRun], the way a real hop lets other work interleave. */
    private class Interleaving(private val beforeRun: () -> Unit) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            beforeRun()
            block.run()
        }
    }

    @Test fun `block runs when the wallet and network are unchanged across the hop`() = runBlocking {
        val result = repository().pinnedToActiveWallet(onChanged = { "changed" }, context = Interleaving {}) { "ran" }
        assertEquals("ran", result)
    }

    @Test fun `an aborted DAO call surfaces a message the user can read`() = runBlocking {
        val result = repository().pinnedToActiveWallet(
            onChanged = { Result.failure<String>(WalletChangedDuringCallException()) },
            context = Interleaving { network = NetworkType.MAINNET },
        ) { Result.success("ran") }
        assertEquals("Wallet changed. Try again.", result.exceptionOrNull()?.message)
    }

    @Test fun `a switch during the hop aborts the call without running it`() = runBlocking {
        var ran = false
        val result = repository().pinnedToActiveWallet(
            onChanged = { "changed" },
            context = Interleaving { network = NetworkType.MAINNET },
        ) { ran = true; "ran" }
        assertEquals("changed", result)
        assertEquals(false, ran)
    }
}

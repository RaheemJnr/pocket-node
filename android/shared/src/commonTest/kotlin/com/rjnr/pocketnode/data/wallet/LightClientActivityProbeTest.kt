package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The probe's three answers: history (true), none (false) and "cannot say"
 * (null). The null is the load-bearing one: the reconciler retires a candidate
 * as EMPTY on `false`, so an error read as `false` would hide a real account.
 */
class LightClientActivityProbeTest {

    private val args = LightClientFixtures.LOCK_ARGS

    private fun probe(api: FakeLightClientApi) =
        LightClientActivityProbe(api, Dispatchers.Unconfined)

    @Test
    fun `a page with transactions means the script has activity`() = runTest {
        val api = FakeLightClientApi().enqueue("getTransactions", LightClientFixtures.GET_TRANSACTIONS_PAGE)
        assertEquals(true, probe(api).hasActivity(args))
    }

    @Test
    fun `an empty page means no activity`() = runTest {
        val api = FakeLightClientApi().enqueue("getTransactions", """{"objects":[],"last_cursor":"0x"}""")
        assertEquals(false, probe(api).hasActivity(args))
    }

    @Test
    fun `no answer from the light client is null not false`() = runTest {
        // An empty queue answers null, exactly what the bridge does when the node is down.
        assertNull(probe(FakeLightClientApi()).hasActivity(args))
    }

    @Test
    fun `an unreadable answer is null not false`() = runTest {
        val api = FakeLightClientApi().enqueue("getTransactions", "not json")
        assertNull(probe(api).hasActivity(args))
    }

    @Test
    fun `a throwing light client is null not false`() = runTest {
        val throwing = object : FakeLightClientApi() {
            override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? =
                throw IllegalStateException("bridge down")
        }
        assertNull(probe(throwing).hasActivity(args))
    }

    @Test
    fun `it asks for one newest transaction of the secp256k1 lock with these args`() = runTest {
        val api = FakeLightClientApi().enqueue("getTransactions", """{"objects":[],"last_cursor":"0x"}""")
        probe(api).hasActivity(args)

        val call = api.callsTo("getTransactions").single()
        val searchKey = call.args[0] as String
        assertEquals("desc", call.args[1])
        assertEquals(1, call.args[2])
        assertEquals(null, call.args[3])
        assertTrue(searchKey.contains(args), searchKey)
        assertTrue(searchKey.contains("0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8"), searchKey)
        assertTrue(searchKey.contains("\"script_type\":\"lock\""), searchKey)
    }
}

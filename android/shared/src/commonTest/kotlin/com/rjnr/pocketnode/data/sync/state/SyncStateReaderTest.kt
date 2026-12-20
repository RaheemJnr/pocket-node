package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SyncStateReaderTest {

    @Test
    fun `asks for every registered script and maps an answer to Ok`() = runTest {
        val api = FakeLightClientApi().enqueue("callRpc", SyncStateJson.response(SyncStateJson.entry(SyncStateJson.ARGS_A)))
        val result = SyncStateReader(api, RecordingLogger()).read()
        assertIs<SyncStateResult.Ok>(result)
        assertEquals(listOf<Any?>("""{"method":"get_sync_state","params":[]}"""), api.callsTo("callRpc").single().args)
    }

    @Test
    fun `maps an error envelope to RpcError and null to Unavailable`() = runTest {
        val api = FakeLightClientApi().enqueue("callRpc", SyncStateJson.error(-32603), null)
        val reader = SyncStateReader(api, RecordingLogger())
        assertEquals(SyncStateResult.RpcError(-32603), reader.read())
        assertIs<SyncStateResult.Unavailable>(reader.read())
        assertFalse(reader.isDisabled, "only -32601 turns the reader off")
    }

    @Test
    fun `method not found turns further calls off with one log line`() = runTest {
        val api = FakeLightClientApi().enqueue("callRpc", SyncStateJson.error(-32601))
        val logger = RecordingLogger()
        val reader = SyncStateReader(api, logger)
        repeat(3) { assertEquals(SyncStateResult.RpcError(-32601), reader.read()) }
        assertTrue(reader.isDisabled)
        assertEquals(1, api.callsTo("callRpc").size, "the bridge is asked once")
        assertEquals(1, logger.lines.size)
    }

    @Test
    fun `a throwing bridge is Unavailable`() = runTest {
        val api = object : FakeLightClientApi() {
            override fun callRpc(method: String): String? = throw IllegalStateException("native")
        }
        assertIs<SyncStateResult.Unavailable>(SyncStateReader(api, RecordingLogger()).read())
    }
}

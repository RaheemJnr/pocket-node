package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_A
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.CODE_HASH
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncStateParserTest {

    /** The shape `get_sync_state_returns_documented_shape` in sync_state.rs pins. */
    private val documented = """{"jsonrpc":"2.0","id":1,"result":{"divergences":{"data_removed":0,""" +
        """"registration_gap":0,"rewind_kept":0,"stale_rebuilt":0},"scripts":[{"floor":"0xa",""" +
        """"legacy_cursor":"0xa","legacy_floor":"0xa","ready_for_send":false,"script":{"args":"0x01",""" +
        """"code_hash":"0x0000000000000000000000000000000000000000000000000000000000000000",""" +
        """"hash_type":"data"},"script_type":"lock","synced_to":"0xa","tip":"0x0"}]}}"""

    @Test
    fun `the documented shape parses`() {
        val ok = assertIs<SyncStateResult.Ok>(SyncStateParser.parseEnvelope(documented))
        val entry = ok.state.scripts.single()
        assertEquals("0x01", entry.args)
        assertEquals("data", entry.hashType)
        assertEquals("lock", entry.scriptType)
        assertEquals(10L, entry.floor)
        assertEquals(10L, entry.syncedTo)
        assertEquals(0L, entry.tip)
        assertEquals(false, entry.readyForSend)
        assertEquals(10L, entry.legacyCursor)
        assertEquals(10L, entry.legacyFloor)
        assertEquals(
            mapOf("data_removed" to 0L, "registration_gap" to 0L, "rewind_kept" to 0L, "stale_rebuilt" to 0L),
            ok.state.divergences,
        )
    }

    @Test
    fun `nulls stay null`() {
        val raw = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A, floor = null, syncedTo = null, ready = null, legacyCursor = null, legacyFloor = null),
        )
        val entry = assertIs<SyncStateResult.Ok>(SyncStateParser.parseEnvelope(raw)).state.scripts.single()
        assertNull(entry.floor)
        assertNull(entry.syncedTo)
        assertNull(entry.readyForSend)
        assertNull(entry.legacyCursor)
        assertNull(entry.legacyFloor)
        assertEquals(1_005L, entry.tip)
    }

    @Test
    fun `coveredFrom is the block after the floor`() {
        fun coveredFrom(floor: Long?) = assertIs<SyncStateResult.Ok>(
            SyncStateParser.parseEnvelope(SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = floor))),
        ).state.scripts.single().coveredFrom

        assertNull(coveredFrom(null), "no floor, no coverage claim")
        assertEquals(1L, coveredFrom(0L), "floor 0 covers from block 1")
        assertEquals(18_000_001L, coveredFrom(18_000_000L))
        assertEquals(Long.MAX_VALUE, coveredFrom(Long.MAX_VALUE - 1))
        assertEquals(Long.MAX_VALUE, coveredFrom(Long.MAX_VALUE), "the largest floor does not wrap")
    }

    @Test
    fun `an empty script list and no divergences parse`() {
        val ok = assertIs<SyncStateResult.Ok>(
            SyncStateParser.parseEnvelope("""{"jsonrpc":"2.0","id":1,"result":{"scripts":[]}}"""),
        )
        assertTrue(ok.state.scripts.isEmpty())
        assertTrue(ok.state.divergences.isEmpty())
    }

    @Test
    fun `hex edge cases`() {
        assertEquals(0L, SyncStateParser.parseHexText("0x0"))
        assertEquals(255L, SyncStateParser.parseHexText("0xFF"))
        assertEquals(Long.MAX_VALUE, SyncStateParser.parseHexText("0x7fffffffffffffff"))
        assertNull(SyncStateParser.parseHexText("0x8000000000000000"), "u64 above Long.MAX_VALUE")
        assertNull(SyncStateParser.parseHexText("0xffffffffffffffff"))
        assertNull(SyncStateParser.parseHexText("0x10000000000000000"), "more than 64 bits")
        assertNull(SyncStateParser.parseHexText("0x"))
        assertNull(SyncStateParser.parseHexText("10"), "no prefix")
        assertNull(SyncStateParser.parseHexText("0x-1"))
        assertNull(SyncStateParser.parseHexText("0x+1"))
        assertNull(SyncStateParser.parseHexText("0xg1"))
        assertNull(SyncStateParser.parseHexText(""))
    }

    @Test
    fun `a malformed number makes the answer unavailable and not zero`() {
        val bad = SyncStateJson.response(SyncStateJson.entry(ARGS_A)).replace("\"0x3e8\"", "\"1000\"")
        assertIs<SyncStateResult.Unavailable>(SyncStateParser.parseEnvelope(bad))
        val numeric = SyncStateJson.response(SyncStateJson.entry(ARGS_A)).replace("\"0x3ed\"", "1005")
        assertIs<SyncStateResult.Unavailable>(SyncStateParser.parseEnvelope(numeric))
    }

    @Test
    fun `a missing tip or script is unavailable`() {
        val noTip = """{"result":{"scripts":[{"script":${SyncStateJson.script(ARGS_A)},"script_type":"lock"}]}}"""
        assertIs<SyncStateResult.Unavailable>(SyncStateParser.parseEnvelope(noTip))
        val noScript = """{"result":{"scripts":[{"script_type":"lock","tip":"0x1"}]}}"""
        assertIs<SyncStateResult.Unavailable>(SyncStateParser.parseEnvelope(noScript))
        val badType = SyncStateJson.response(SyncStateJson.entry(ARGS_A, scriptType = "both"))
        assertIs<SyncStateResult.Unavailable>(SyncStateParser.parseEnvelope(badType))
    }

    @Test
    fun `error envelopes carry their code`() {
        for (code in listOf(-32603, -32601, -32602, -32700)) {
            assertEquals(SyncStateResult.RpcError(code), SyncStateParser.parseEnvelope(SyncStateJson.error(code)))
        }
        assertIs<SyncStateResult.Unavailable>(
            SyncStateParser.parseEnvelope("""{"error":{"message":"no code"}}"""),
        )
    }

    @Test
    fun `garbage and null never throw`() {
        for (raw in listOf(null, "", "garbage", "[]", "42", "null", "{}", """{"result":null}""",
            """{"result":[]}""", """{"result":{"scripts":{}}}""", """{"result":{"scripts":[1]}}""",
            """{"result":{"scripts":[],"divergences":[]}}""", """{"result":{"scripts":[],"divergences":{"x":-1}}}""",
            """{"result":{"scripts":[],"divergences":{"x":"1"}}}""", "{\"result\":")) {
            assertIs<SyncStateResult.Unavailable>(SyncStateParser.parseEnvelope(raw), "input: $raw")
        }
    }

    @Test
    fun `an entry prints without its args`() {
        val raw = SyncStateJson.response(SyncStateJson.entry(ARGS_A))
        val entry = assertIs<SyncStateResult.Ok>(SyncStateParser.parseEnvelope(raw)).state.scripts.single()
        assertFalse(ARGS_A.removePrefix("0x") in entry.toString())
        assertFalse(CODE_HASH.removePrefix("0x") in entry.toString())
    }
}

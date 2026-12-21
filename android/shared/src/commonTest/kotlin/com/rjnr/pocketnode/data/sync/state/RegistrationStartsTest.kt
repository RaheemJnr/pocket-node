package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_A
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_B
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RegistrationStartsTest {

    private val logger = RecordingLogger()
    private val starts = RegistrationStarts(logger)

    private fun read(vararg entries: String): SyncStateResult =
        SyncStateParser.parseEnvelope(SyncStateJson.response(*entries))

    private fun fallbacks() = logger.containing("registration start fallback").map { it.msg }
    private fun changes() = logger.containing("registration start wallet=").map { it.msg }

    @Test
    fun `a proven record equal to the cursor is used and logs nothing when it matches`() {
        val r = read(SyncStateJson.entry(ARGS_A, syncedTo = 30_000))
        assertEquals(30_000L, starts.start("A", ARGS_A, r, cursor = 30_000, saved = 30_000, today = 30_000))
        assertTrue(changes().isEmpty())
        assertTrue(fallbacks().isEmpty())
    }

    @Test
    fun `a record below the cursor wins`() {
        val r = read(SyncStateJson.entry(ARGS_A, syncedTo = 20_000))
        assertEquals(20_000L, starts.start("A", ARGS_A, r, cursor = 30_000, saved = 50_000, today = 50_000))
        assertEquals(
            listOf("registration start wallet=A record=20000 cursor=30000 saved=50000 used=20000"),
            changes(),
        )
    }

    @Test
    fun `a record at block 0 keeps the start the app used before`() {
        // Both callers replace a start of 0 with the mode start, which can be
        // near the tip; the old start is the safe one.
        val r = read(SyncStateJson.entry(ARGS_A, floor = 0, syncedTo = 0))
        assertEquals(50_000L, starts.start("A", ARGS_A, r, cursor = null, saved = 50_000, today = 50_000))
        assertTrue(changes().isEmpty())
        assertEquals(listOf("registration start fallback wallet=A reason=start_zero"), fallbacks())
    }

    @Test
    fun `a record above the cursor never wins`() {
        val r = read(SyncStateJson.entry(ARGS_A, syncedTo = 40_000))
        assertEquals(30_000L, starts.start("A", ARGS_A, r, cursor = 30_000, saved = 50_000, today = 50_000))
    }

    @Test
    fun `a script not listed in get_scripts registers from synced_to`() {
        val r = read(SyncStateJson.entry(ARGS_A, syncedTo = 30_000))
        assertEquals(30_000L, starts.start("A", ARGS_A, r, cursor = null, saved = 50_000, today = 50_000))
        assertEquals(
            listOf("registration start wallet=A record=30000 cursor=none saved=50000 used=30000"),
            changes(),
        )
    }

    @Test
    fun `the args match whatever their case`() {
        val r = read(SyncStateJson.entry(ARGS_A, syncedTo = 30_000))
        assertEquals(30_000L, starts.start("A", ARGS_A.uppercase().replace("0X", "0x"), r, null, 50_000, 50_000))
    }

    @Test
    fun `each unproven record falls back and logs once per wallet and reason`() {
        val cases = listOf(
            SyncStateParser.parseEnvelope(SyncStateJson.error(-32603)) to "rpc_error",
            SyncStateParser.parseEnvelope(SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND)) to "method_missing",
            SyncStateParser.parseEnvelope(null) to "unavailable",
            null to "unavailable",
            read(SyncStateJson.entry(ARGS_B)) to "script_missing",
            read(SyncStateJson.entry(ARGS_A, floor = null)) to "floor_null",
            read(SyncStateJson.entry(ARGS_A, syncedTo = null)) to "synced_to_null",
            // Another code hash with the same args is not the wallet's record.
            read(SyncStateJson.entry(ARGS_A).replace(SyncStateJson.CODE_HASH, "0x" + "11".repeat(32))) to
                "script_missing",
        )
        repeat(2) {
            for ((r, reason) in cases) {
                assertEquals(50_000L, starts.start("A", ARGS_A, r, 30_000, 50_000, 50_000), reason)
                assertEquals(50_000L, starts.progress("A", ARGS_A, r, 50_000), reason)
            }
        }
        assertEquals(
            listOf("rpc_error", "method_missing", "unavailable", "script_missing", "floor_null", "synced_to_null")
                .map { "registration start fallback wallet=A reason=$it" },
            fallbacks(),
        )
        assertTrue(changes().isEmpty())

        // Another wallet logs its own line.
        starts.start("B", ARGS_B, null, null, 1, 1)
        assertEquals("registration start fallback wallet=B reason=unavailable", fallbacks().last())
    }

    @Test
    fun `progress is the proven synced_to else today's value`() {
        val r = read(SyncStateJson.entry(ARGS_A, syncedTo = 30_000))
        assertEquals(30_000L, starts.progress("A", ARGS_A, r, 50_000))
        assertEquals(50_000L, starts.progress("A", null, r, 50_000))
    }
}

package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_A
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_B
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncRecordStartsTest {

    private val cache = SyncStateCache()
    private val logger = RecordingLogger()
    private val starts = SyncRecordStarts(cache, logger)

    private fun read(vararg entries: String) {
        val ok = assertIs<SyncStateResult.Ok>(SyncStateParser.parseEnvelope(SyncStateJson.response(*entries)))
        cache.recordSuccess(ok.state, readAtMs = 1L)
    }

    private fun fallbacks() = logger.containing("sync record fallback")

    private fun rule(use: SyncRecordStarts.Use) = { args: String?, lightStart: Long? ->
        starts.start("wallet-a", args, lightStart, use)
    }

    // The two uses share one rule; each case runs for both.

    @Test
    fun `a record below the light start wins for both uses`() {
        read(SyncStateJson.entry(ARGS_A, floor = 99))
        for (use in SyncRecordStarts.Use.entries) {
            assertEquals(100L, rule(use)(ARGS_A, 5_000L), "floor 99 covers from 100 ($use)")
        }
        assertTrue(fallbacks().isEmpty())
    }

    @Test
    fun `a known record wins even when the start choice is lower`() {
        // A rescan the user asked for: the start choice is already low, the
        // record has only scanned from 9_001 so far. Claiming 5_000 would overclaim.
        read(SyncStateJson.entry(ARGS_A, floor = 9_000))
        for (use in SyncRecordStarts.Use.entries) {
            assertEquals(9_001L, rule(use)(ARGS_A, 5_000L), use.label)
        }
        assertTrue(fallbacks().isEmpty())
    }

    @Test
    fun `the record alone answers when there is no light start`() {
        read(SyncStateJson.entry(ARGS_A, floor = 0))
        assertEquals(1L, starts.baselineStart("wallet-a", ARGS_A, null))
        assertEquals(1L, starts.coverageStart("wallet-a", ARGS_A, null))
    }

    @Test
    fun `a lock with the same args but another code hash is not the wallet's record`() {
        read(SyncStateJson.entry(ARGS_A, floor = 99).replace(SyncStateJson.CODE_HASH, "0x" + "11".repeat(32)))
        assertEquals(5_000L, starts.coverageStart("wallet-a", ARGS_A, 5_000L))
        assertTrue(fallbacks().any { "reason=script_missing" in it.msg })
    }

    @Test
    fun `the args match whatever their case`() {
        read(SyncStateJson.entry(ARGS_A, floor = 99))
        assertEquals(100L, starts.coverageStart("wallet-a", ARGS_A.uppercase().replace("0X", "0x"), 5_000L))
    }

    @Test
    fun `an unknown record falls back to the light start and logs once per wallet and use`() {
        for (use in SyncRecordStarts.Use.entries) {
            assertEquals(5_000L, rule(use)(ARGS_A, 5_000L), use.label)
            assertEquals(5_000L, rule(use)(ARGS_A, 5_000L), use.label)
        }
        assertNull(starts.baselineStart("wallet-a", ARGS_A, null))

        val lines = fallbacks().map { it.msg }
        assertEquals(
            listOf(
                "sync record fallback wallet=wallet-a use=baseline reason=no_read_yet",
                "sync record fallback wallet=wallet-a use=coverage reason=no_read_yet",
            ),
            lines,
        )
        assertTrue(lines.none { ARGS_A in it }, "no script args in a log line")
    }

    @Test
    fun `each unknown case says why`() {
        val reasons = mutableListOf<String>()
        fun reasonFor(walletId: String, args: String?) {
            starts.baselineStart(walletId, args, 5_000L)
            reasons += fallbacks().last().msg.substringAfter("reason=")
        }

        cache.recordFailure(SyncStateCache.FAILURE_METHOD_MISSING)
        reasonFor("w1", ARGS_A)
        read(SyncStateJson.entry(ARGS_B))
        reasonFor("w2", ARGS_A)
        read(SyncStateJson.entry(ARGS_A, floor = null))
        reasonFor("w3", ARGS_A)
        reasonFor("w4", null)
        read(SyncStateJson.entry(ARGS_A, scriptType = "type"))
        reasonFor("w5", ARGS_A)

        assertEquals(
            listOf("method_missing", "script_missing", "floor_null", "no_script", "script_missing"),
            reasons,
        )
    }

    @Test
    fun `a failed read keeps the last clean record`() {
        read(SyncStateJson.entry(ARGS_A, floor = 99))
        cache.recordFailure(SyncStateCache.FAILURE_RPC_ERROR)

        assertEquals(100L, starts.baselineStart("wallet-a", ARGS_A, 5_000L))
        assertEquals(SyncStateCache.FAILURE_RPC_ERROR, cache.lastFailure)
        assertEquals(1L, cache.latest?.readAtMs)
        assertFalse(fallbacks().isNotEmpty())
    }
    @Test
    fun `an invalidated cache falls back to the light start until the next clean read`() {
        read(SyncStateJson.entry(ARGS_A, floor = 99))
        cache.invalidate()

        assertNull(cache.latest)
        assertEquals(900L, starts.baselineStart("wallet-a", ARGS_A, 900L), "the new start, not the reseeded record")
        assertTrue(fallbacks().single().msg.contains("reason=no_read_yet"))

        read(SyncStateJson.entry(ARGS_A, floor = 899))
        assertEquals(900L, starts.coverageStart("wallet-a", ARGS_A, 900L))
    }

    @Test
    fun `a read that started before an invalidation publishes nothing`() {
        read(SyncStateJson.entry(ARGS_A, floor = 99))
        val ok = assertIs<SyncStateResult.Ok>(
            SyncStateParser.parseEnvelope(SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = 99))),
        )
        val before = cache.generation
        cache.invalidate()

        assertFalse(cache.recordSuccess(ok.state, readAtMs = 2L, generation = before))
        assertFalse(cache.recordFailure(SyncStateCache.FAILURE_RPC_ERROR, generation = before))
        assertNull(cache.latest, "the superseded record stays dropped")
        assertNull(cache.lastFailure)

        assertTrue(cache.recordSuccess(ok.state, readAtMs = 3L, generation = cache.generation))
        assertEquals(3L, cache.latest?.readAtMs)
    }
}

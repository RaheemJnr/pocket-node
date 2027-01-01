package com.rjnr.pocketnode.data.diagnostics

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.core.time.TimeZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ErrorJournalTest {

    /** In-memory storage; the blocking shape Swift implements. */
    private class MemoryStorage(var text: String? = null) : JournalStorage {
        var failReads = false
        var failWrites = false
        var writes = 0
        override fun read(): String? {
            if (failReads) throw IllegalStateException("read failed")
            return text
        }
        override fun write(text: String) {
            if (failWrites) throw IllegalStateException("write failed")
            writes++
            this.text = text
        }
        override fun delete() {
            text = null
        }
    }

    private val clock = FakeClock()
    private val storage = MemoryStorage()
    private val journal = ErrorJournal(storage, clock, NoopLogger)

    // A real-shaped testnet address (secp256k1-blake160 full address, 97 chars).
    private val testnetAddress =
        "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgx5lfz4dwfqdz8tqc5sdqtamp6t6h4yhs2vfp9t"
    private val mainnetAddress =
        "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqfkcv576ccddnn4quf2ga65xee2m26h7nq4sds0r"
    private val txHash = "0x" + "ab12".repeat(16)

    @Test
    fun recordAppendsOldestFirstWithClockTime() {
        journal.record("send", "first")
        clock.advance(1_000)
        journal.record("dao", "second")

        val entries = journal.entries()
        assertEquals(
            listOf(
                ErrorJournal.Entry(FakeClock.DEFAULT_START_MS, "send", "first"),
                ErrorJournal.Entry(FakeClock.DEFAULT_START_MS + 1_000, "dao", "second"),
            ),
            entries,
        )
    }

    @Test
    fun keepsOnlyTheNewestFiftyEntries() {
        repeat(ErrorJournal.MAX_ENTRIES + 7) { i ->
            clock.advance(1)
            journal.record("send", "m$i")
        }
        val entries = journal.entries()
        assertEquals(ErrorJournal.MAX_ENTRIES, entries.size)
        assertEquals("m7", entries.first().message)
        assertEquals("m56", entries.last().message)
        // Persisted the same way.
        val reread = ErrorJournal(MemoryStorage(storage.text), clock, NoopLogger).entries()
        assertEquals(entries, reread)
    }

    @Test
    fun cutsMessagesToTheCap() {
        journal.record("send", "x".repeat(ErrorJournal.MAX_MESSAGE_LEN + 500))
        assertEquals(ErrorJournal.MAX_MESSAGE_LEN, journal.entries().single().message.length)
    }

    @Test
    fun tabsAndLineBreaksAreFlattenedInStorageAndRoundTrip() {
        journal.record("send", "line one\nline\ttwo\r\nthree")
        assertEquals("${FakeClock.DEFAULT_START_MS}\tsend\tline one line two  three", storage.text)

        val reread = ErrorJournal(MemoryStorage(storage.text), clock, NoopLogger).entries()
        assertEquals(listOf(ErrorJournal.Entry(FakeClock.DEFAULT_START_MS, "send", "line one line two  three")), reread)
    }

    @Test
    fun readsTheAndroidOnlyFormatAndSkipsBrokenLines() {
        // Exactly what the Android-only journal wrote: atMs TAB tag TAB message, "\n" between.
        val legacy = listOf(
            "1700000000000\tsend\tCould not broadcast: TransactionFailedToResolve",
            "not-a-number\tsend\tskipped",
            "only\ttwo",
            "",
            "1700000005000\tsend\tmessage with\textra tab kept in the message",
        ).joinToString("\n")
        val entries = ErrorJournal(MemoryStorage(legacy), clock, NoopLogger).entries()
        assertEquals(
            listOf(
                ErrorJournal.Entry(1_700_000_000_000, "send", "Could not broadcast: TransactionFailedToResolve"),
                ErrorJournal.Entry(1_700_000_005_000, "send", "message with\textra tab kept in the message"),
            ),
            entries,
        )
    }

    @Test
    fun readsWindowsLineEndings() {
        val text = "1\ta\tone\r\n2\tb\ttwo"
        assertEquals(
            listOf(ErrorJournal.Entry(1, "a", "one"), ErrorJournal.Entry(2, "b", "two")),
            ErrorJournal(MemoryStorage(text), clock, NoopLogger).entries(),
        )
    }

    @Test
    fun redactsMainnetAndTestnetAddressesBeforeStoring() {
        journal.record("send", "to $testnetAddress from $mainnetAddress failed")

        val expected = "to ${testnetAddress.take(8)}…${testnetAddress.takeLast(5)}" +
            " from ${mainnetAddress.take(8)}…${mainnetAddress.takeLast(5)} failed"
        assertEquals(expected, journal.entries().single().message)
        val stored = storage.text!!
        assertFalse(stored.contains(testnetAddress), stored)
        assertFalse(stored.contains(mainnetAddress), stored)
    }

    @Test
    fun redactsUppercaseAndPunctuationWrappedAddresses() {
        val upper = testnetAddress.uppercase()
        journal.record("send", "address=($upper).")
        assertEquals("address=(${upper.take(8)}…${upper.takeLast(5)}).", journal.entries().single().message)
    }

    @Test
    fun keepsHexHashesAndOutpoints() {
        val message = "tx $txHash out_point $txHash:0x1 rejected"
        journal.record("send", message)
        assertEquals(message, journal.entries().single().message)
    }

    @Test
    fun leavesShortCkbLookingWordsAlone() {
        journal.record("send", "ckb1 is not an address, nor is ckt1qq")
        assertEquals("ckb1 is not an address, nor is ckt1qq", journal.entries().single().message)
    }

    @Test
    fun redactsAddressesInEntriesStoredBeforeRedactionExisted() {
        val legacy = "1700000000000\tsend\tbad address $mainnetAddress"
        val entries = ErrorJournal(MemoryStorage(legacy), clock, NoopLogger).entries()
        assertEquals("bad address ${mainnetAddress.take(8)}…${mainnetAddress.takeLast(5)}", entries.single().message)
    }

    @Test
    fun clearEmptiesMemoryAndStorage() {
        journal.record("send", "one")
        journal.clear()
        assertTrue(journal.entries().isEmpty())
        assertNull(storage.text)
        // A fresh journal on the same storage agrees.
        assertTrue(ErrorJournal(storage, clock, NoopLogger).entries().isEmpty())
    }

    @Test
    fun storageFailuresNeverReachTheCaller() {
        val broken = MemoryStorage().apply { failReads = true; failWrites = true }
        val j = ErrorJournal(broken, clock, NoopLogger)
        j.record("send", "lost")
        j.clear()
        assertEquals("", j.dump())
    }

    @Test
    fun dumpIsNewestFirstInLocalTimeToTheSecond() {
        clock.now = 1_700_000_000_123L // 2023-11-14T22:13:20.123Z
        journal.record("send", "boom")
        clock.now = 1_700_000_061_999L // 2023-11-14T22:14:21.999Z
        journal.record("dao", "bang")
        // UTC by default.
        assertEquals(
            "[2023-11-14 22:14:21] dao: bang\n[2023-11-14 22:13:20] send: boom",
            journal.dump(),
        )
        // Lagos (+01:00) stays on the same date; Tokyo (+09:00) rolls into the next day.
        val lagos = ErrorJournal(MemoryStorage(storage.text), clock, NoopLogger, TimeZoneOffset { 3_600_000L })
        assertEquals("[2023-11-14 23:14:21] dao: bang\n[2023-11-14 23:13:20] send: boom", lagos.dump())
        val tokyo = ErrorJournal(MemoryStorage(storage.text), clock, NoopLogger, TimeZoneOffset { 9 * 3_600_000L })
        assertEquals("[2023-11-15 07:14:21] dao: bang\n[2023-11-15 07:13:20] send: boom", tokyo.dump())
    }

    @Test
    fun dumpAppliesTheOffsetOfEachInstant() {
        // A DST-like zone: +1 h before the switch, +2 h from it on.
        val switchAt = 1_700_000_030_000L
        val zone = TimeZoneOffset { at -> if (at < switchAt) 3_600_000L else 7_200_000L }
        val j = ErrorJournal(storage, clock, NoopLogger, zone)
        clock.now = 1_700_000_000_000L
        j.record("a", "before")
        clock.now = 1_700_000_060_000L
        j.record("b", "after")
        assertEquals("[2023-11-15 00:14:20] b: after\n[2023-11-14 23:13:20] a: before", j.dump())
    }

    @Test
    fun emptyJournalDumpsEmpty() {
        assertEquals("", journal.dump())
    }

    @Test
    fun redactsLockArgsButKeepsHashesAndOutpoints() {
        val args = "0x36c329ed630d6ce750712a477543672adab57f4c"
        journal.record("send", "No key provided for lock group $args; tx $txHash out_point $txHash:0x1")
        assertEquals(
            "No key provided for lock group 0x36c3…; tx $txHash out_point $txHash:0x1",
            journal.entries().single().message,
        )
    }

    @Test
    fun leavesHexThatIsNotExactlyTwentyBytesAlone() {
        val short = "0x" + "a".repeat(39)
        val long = "0x" + "a".repeat(41)
        val glued = "x0x" + "a".repeat(40)
        journal.record("send", "$short $long $glued")
        assertEquals("$short $long $glued", journal.entries().single().message)
    }

    @Test
    fun redactsAmounts() {
        val cases = mapOf(
            // TransactionBuilder's two insufficient-balance texts.
            "Insufficient balance. Need 10000100000, have 6100000000" to
                "Insufficient balance. Need [amount], have [amount]",
            "Insufficient balance: have 6100000000, need at least 10000100000" to
                "Insufficient balance: have [amount], need at least [amount]",
            "Sending 1,234.5 CKB failed" to "Sending [amount] CKB failed",
            "capacity: 0x174876e800 too small" to "capacity: [amount] too small",
            "min 6100000000 shannons" to "min [amount] shannons",
            "amount=42" to "amount=[amount]",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ErrorJournal.redact(input), input)
        }
        journal.record("send", "Insufficient balance. Need 10000100000, have 6100000000")
        assertEquals("Insufficient balance. Need [amount], have [amount]", journal.entries().single().message)
    }

    @Test
    fun redactsQuotedAmounts() {
        val cases = mapOf(
            """{"capacity":"0x1234"}""" to """{"capacity":"[amount]"}""",
            "capacity '123' too small" to "capacity '[amount]' too small",
            """"amount": 42, "balance" : "7"""" to """"amount": [amount], "balance" : "[amount]"""",
            """{\"capacity\":\"0x1234\"}""" to """{\"capacity\":\"[amount]\"}""",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ErrorJournal.redact(input), input)
        }
    }

    @Test
    fun redactsAmountsInTheShapesOfCkbErrors() {
        val cases = mapOf(
            // ckb-types InsufficientCellCapacity and OutputsSumOverflow.
            "InsufficientCellCapacity(Outputs[0]): expected occupied capacity (0x16b969d00) <= capacity (0x174876e800)" to
                "InsufficientCellCapacity(Outputs[0]): expected occupied capacity ([amount]) <= capacity ([amount])",
            "OutputsSumOverflow: expected outputs capacity (0x174876e801) <= inputs capacity (0x174876e800)" to
                "OutputsSumOverflow: expected outputs capacity ([amount]) <= inputs capacity ([amount])",
            "capacity (0x174876e800)" to "capacity ([amount])",
            "occupied capacity (0x16b969d00)" to "occupied capacity ([amount])",
            """"occupied_capacity":"0x1234"""" to """"occupied_capacity":"[amount]"""",
            "capacity: Some(61)" to "capacity: Some([amount])",
            "Capacity(6100000000)" to "Capacity([amount])",
            "inputs_sum: Capacity(6100000000)" to "inputs_sum: Capacity([amount])",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ErrorJournal.redact(input), input)
        }
    }

    @Test
    fun sentencesAboutCapacityWithNoNumberAreUntouched() {
        val message = "Not enough capacity (see the cell): capacity: None, occupied_capacity unknown, " +
            "InsufficientCellCapacity(Outputs[0]) at Capacity()"
        assertEquals(message, ErrorJournal.redact(message))
    }

    @Test
    fun quotedOrdinaryTextIsNotRedacted() {
        val message = """the "balance" check failed at input '2'; field "capacity": "missing"; we have "no" cells, code '5'"""
        assertEquals(message, ErrorJournal.redact(message))
    }

    @Test
    fun aFailedReadLosesNothingAndIsNotWrittenOver() {
        val old = "1\tsend\told"
        val stored = MemoryStorage(old).apply { failReads = true }
        val j = ErrorJournal(stored, clock, NoopLogger)

        j.record("dao", "during")

        assertEquals(0, stored.writes)
        assertEquals(old, stored.text)
        assertEquals(listOf("during"), j.entries().map { it.message })

        stored.failReads = false

        assertEquals(listOf("old", "during"), j.entries().map { it.message })
        // The held entry is saved by the read that merged it.
        assertEquals(listOf("old", "during"), ErrorJournal.decode(stored.text!!).entries.map { it.message })
        j.record("send", "after")
        assertEquals(listOf("old", "during", "after"), ErrorJournal.decode(stored.text!!).entries.map { it.message })
    }

    @Test
    fun aRecordAfterAFailedReadKeepsTheOldEntries() {
        val stored = MemoryStorage("1\tsend\told").apply { failReads = true }
        val j = ErrorJournal(stored, clock, NoopLogger)
        j.entries()
        stored.failReads = false

        j.record("send", "new")

        assertEquals(listOf("old", "new"), ErrorJournal.decode(stored.text!!).entries.map { it.message })
    }

    @Test
    fun clearWhileUnreadableDropsTheHeldEntriesToo() {
        val stored = MemoryStorage("1\tsend\told").apply { failReads = true }
        val j = ErrorJournal(stored, clock, NoopLogger)
        j.record("send", "held")

        j.clear()
        stored.failReads = false

        assertTrue(j.entries().isEmpty())
        assertNull(stored.text)
    }

    @Test
    fun keepsNumbersThatAreNotAmounts() {
        val message = "TransactionFailedToVerify: script error code 5 at input 2, block 18300000, v1.8.4"
        assertEquals(message, ErrorJournal.redact(message))
    }

    @Test
    fun redactsAMistypedAddressWhole() {
        // The review's typo case: a 'b' (not in bech32) mid-address used to stop the match.
        val typo = "ckt1qzda0cr08m85hc8jlnfp3zebr7xulejywt49kt2rr0vthywaa50xwsqgx5lfz4dwfqdz8tqc5sdqtamp6t6h4yhs2vfp9t"
        journal.record("send", "Invalid address: $typo")
        val stored = journal.entries().single().message
        assertEquals("Invalid address: ckt1qzda…vfp9t", stored)
        assertFalse(stored.contains("fp3zebr7xul"), stored)
    }

    @Test
    fun rewritesAStoredFileThatHeldUnredactedText() {
        val legacy = MemoryStorage("1700000000000\tsend\tbad address $mainnetAddress, need 100")
        val j = ErrorJournal(legacy, clock, NoopLogger)
        j.entries()
        assertEquals(1, legacy.writes)
        assertEquals(
            "1700000000000\tsend\tbad address ${mainnetAddress.take(8)}…${mainnetAddress.takeLast(5)}, need [amount]",
            legacy.text,
        )
        j.entries()
        assertEquals(1, legacy.writes)
    }

    @Test
    fun doesNotRewriteACleanFile() {
        val clean = MemoryStorage("1700000000000\tsend\tCould not broadcast: $txHash")
        ErrorJournal(clean, clock, NoopLogger).entries()
        assertEquals(0, clean.writes)
    }

    @Test
    fun aLoggerThatRecordsIntoTheJournalDoesNotHang() {
        val failing = MemoryStorage().apply { failReads = true }
        lateinit var j: ErrorJournal
        val recordingLogger = object : Logger {
            var depth = 0
            override fun d(tag: String, msg: String) {}
            override fun i(tag: String, msg: String) {}
            override fun w(tag: String, msg: String, t: Throwable?) {
                if (depth > 3) return
                depth++
                j.record("log", msg)
                depth--
            }
            override fun e(tag: String, msg: String, t: Throwable?) {}
        }
        j = ErrorJournal(failing, clock, recordingLogger)
        j.record("send", "first")
        val messages = j.entries().map { it.message }
        assertTrue("first" in messages, messages.toString())
        assertTrue("journal read failed" in messages, messages.toString())
    }

    @Test
    fun concurrentRecordsAreNotLost() = runTest {
        withContext(Dispatchers.Default) {
            repeat(4) { worker ->
                launch {
                    repeat(10) { i -> journal.record("w$worker", "m$i") }
                }
            }
        }
        assertEquals(40, journal.entries().size)
        assertEquals(40, ErrorJournal(MemoryStorage(storage.text), clock, NoopLogger).entries().size)
    }
}

package com.rjnr.pocketnode.data.wallet

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubAccountNamesTest {

    @Test
    fun autoNamesRoundTrip() {
        for (index in listOf(1, 2, 9, 10, 42, 999_999_999)) {
            assertEquals("Sub-account $index", SubAccountNames.auto(index))
            assertEquals(index, SubAccountNames.autoIndex(SubAccountNames.auto(index)))
        }
    }

    @Test
    fun onlyTheExactPatternMatches() {
        for (name in listOf(
            "Sub-account", "Sub-account ", "Sub-account 0", "Sub-account 01", "sub-account 1",
            "Sub-Account 1", " Sub-account 1", "Sub-account 1 ", "Sub-account 1 2", "Sub-account 1 (2)",
            "Main account 1", "Sub-account 1a", "Sub-account -1", "Sub-account ١", "Sub-account 1234567890",
            "My savings",
        )) {
            assertNull(SubAccountNames.autoIndex(name), name)
        }
    }
}

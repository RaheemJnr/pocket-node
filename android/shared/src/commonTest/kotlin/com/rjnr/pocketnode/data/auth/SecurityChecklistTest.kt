package com.rjnr.pocketnode.data.auth

import kotlin.test.Test
import kotlin.test.assertEquals

class SecurityChecklistTest {

    private data class Row(
        val pin: Boolean,
        val mnemonic: Boolean,
        val backedUp: Boolean,
        val items: List<SecurityCheckItem>,
        val completed: Int,
        val total: Int,
        val allComplete: Boolean,
    )

    private fun pin(done: Boolean) = SecurityCheckItem(SecurityCheck.APP_PIN, done)
    private fun phrase(done: Boolean) = SecurityCheckItem(SecurityCheck.RECOVERY_PHRASE, done)

    /** Every combination of the three inputs. */
    private val table = listOf(
        Row(pin = false, mnemonic = false, backedUp = false, listOf(pin(false)), 0, 1, false),
        Row(pin = false, mnemonic = false, backedUp = true, listOf(pin(false)), 0, 1, false),
        Row(pin = true, mnemonic = false, backedUp = false, listOf(pin(true)), 1, 1, true),
        Row(pin = true, mnemonic = false, backedUp = true, listOf(pin(true)), 1, 1, true),
        Row(pin = false, mnemonic = true, backedUp = false, listOf(pin(false), phrase(false)), 0, 2, false),
        Row(pin = false, mnemonic = true, backedUp = true, listOf(pin(false), phrase(true)), 1, 2, false),
        Row(pin = true, mnemonic = true, backedUp = false, listOf(pin(true), phrase(false)), 1, 2, false),
        Row(pin = true, mnemonic = true, backedUp = true, listOf(pin(true), phrase(true)), 2, 2, true),
    )

    @Test
    fun checklistTruthTable() {
        assertEquals(8, table.map { Triple(it.pin, it.mnemonic, it.backedUp) }.toSet().size)
        for (row in table) {
            val c = SecurityChecklist(row.pin, row.mnemonic, row.backedUp)
            val label = "pin=${row.pin} mnemonic=${row.mnemonic} backedUp=${row.backedUp}"
            assertEquals(row.items, c.items, label)
            assertEquals(row.completed, c.completedCount, label)
            assertEquals(row.total, c.totalCount, label)
            assertEquals(row.allComplete, c.allComplete, label)
        }
    }

    @Test
    fun bannerTruthTable() {
        assertEquals(SecurityBannerKind.SECURE_WALLET, SecurityBannerKind.of(pinPresent = false, backupDone = false))
        assertEquals(SecurityBannerKind.SET_UP_PIN, SecurityBannerKind.of(pinPresent = false, backupDone = true))
        assertEquals(SecurityBannerKind.BACK_UP_PHRASE, SecurityBannerKind.of(pinPresent = true, backupDone = false))
        assertEquals(SecurityBannerKind.NONE, SecurityBannerKind.of(pinPresent = true, backupDone = true))
    }

    @Test
    fun onlyNoneHidesTheBanner() {
        for (kind in SecurityBannerKind.entries) {
            assertEquals(kind != SecurityBannerKind.NONE, kind.isVisible, kind.name)
        }
    }
}

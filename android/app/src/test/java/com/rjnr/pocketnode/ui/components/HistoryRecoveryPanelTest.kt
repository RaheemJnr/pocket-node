package com.rjnr.pocketnode.ui.components

import android.app.Application
import android.content.ComponentName
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.history.RecoveryDaoRecord
import com.rjnr.pocketnode.data.history.RecoveryDirection
import com.rjnr.pocketnode.data.history.RecoveryRecords
import com.rjnr.pocketnode.data.history.RecoveryTransactionRecord
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The older records card: Home can close it, Activity cannot, and a row shows only what the old
 * record held.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "en-rUS-w360dp-h800dp")
class HistoryRecoveryPanelTest {

    private val rule = createAndroidComposeRule<LayoutHostActivity>()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(object : ExternalResource() {
            override fun before() {
                shadowOf(context.packageManager).addActivityIfNotPresent(
                    ComponentName(context, LayoutHostActivity::class.java)
                )
            }
        })
        .around(rule)

    private val records = RecoveryRecords(
        transactions = listOf(
            RecoveryTransactionRecord("0xfull", RecoveryDirection.RECEIVED, 500_000_000, null, 123, 1_000),
            RecoveryTransactionRecord("0xbare", null, null, null, null, null),
        ),
        daoDeposits = listOf(RecoveryDaoRecord("0xdao", "0x0", 77, null, 10_200_000_000)),
    )

    private fun text(id: Int) = context.getString(id)

    @Test
    fun `on Home the card can be closed and the tap reaches the caller`() {
        var closed = 0
        rule.setContent { HistoryRecoveryPanel(records, onDontShowHere = { closed++ }) }
        rule.onNodeWithText(text(R.string.older_records_title)).assertExists()
        rule.onNodeWithText(text(R.string.older_records_dont_show_here)).performClick()
        rule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun `in Activity the card has no close button`() {
        rule.setContent { HistoryRecoveryPanel(records) }
        rule.onNodeWithText(text(R.string.older_records_title)).assertExists()
        rule.onNodeWithText(text(R.string.older_records_dont_show_here)).assertDoesNotExist()
    }

    @Test
    fun `a row shows what the old record held and leaves the rest out`() {
        rule.setContent { HistoryRecoveryPanel(records) }
        rule.onNodeWithText("0xfull").assertDoesNotExist()
        rule.onNodeWithText(text(R.string.history_recovery_show)).performClick()
        rule.waitForIdle()

        rule.onNodeWithText("0xfull").assertExists()
        rule.onNodeWithText("Received · 5 CKB · Block 123 · Fee 0.00001 CKB").assertExists()
        // A record that held nothing shows its hash and no line of "unknown" values.
        rule.onNodeWithText("0xbare").assertExists()
        rule.onAllNodesWithText("unknown", substring = true, ignoreCase = true).assertCountEquals(0)
        rule.onNodeWithText("0xdao:0x0").assertExists()
        rule.onNodeWithText("102 CKB · Deposit block 77").assertExists()
        rule.onNodeWithText(text(R.string.older_records_dao_note)).assertExists()

        rule.onNodeWithText(text(R.string.history_recovery_hide)).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("0xfull").assertDoesNotExist()
    }
}

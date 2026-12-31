package com.rjnr.pocketnode.ui.screens.send

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.ui.screens.home.OfflineChip
import com.rjnr.pocketnode.ui.screens.home.WalletBalanceCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #657: with no peers, Home does not say "Synced" and Send says it cannot reach the network yet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS")
class OfflineNoticeTest {

    private val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(compose)

    private fun send(state: SendUiState, onSend: () -> Unit = {}) = compose.setContent {
        MaterialTheme {
            SendScreenUI(
                onNavigateBack = {},
                uiState = state,
                onNavigateToScanner = {},
                updateSendMode = {},
                updateRecipient = {},
                updateBulkRecipients = {},
                updateAmount = {},
                setMaxAmount = {},
                sendTransaction = onSend,
            )
        }
    }

    @Test
    fun `send explains there are no peers`() {
        send(SendUiState(isOffline = true))
        compose.onNodeWithTag("send-no-peers").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h480dp")
    fun `the send button can be reached on a short screen with the notice up`() {
        var sends = 0
        send(SendUiState(isOffline = true, isBalanceLive = true, recipientAddress = "ckt1", amountCkb = "100")) { sends++ }
        compose.onNodeWithTag("send-submit").performScrollTo().assertIsDisplayed()
            .assertHeightIsAtLeast(56.dp).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, sends) }
    }

    @Test
    fun `send shows no notice while connected`() {
        send(SendUiState(isOffline = false))
        compose.onNodeWithTag("send-no-peers").assertDoesNotExist()
    }

    @Test
    fun `home names the block the last known balance is from`() {
        compose.setContent {
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    OfflineChip()
                    WalletBalanceCard(
                        balanceShannons = 1L,
                        fiatCents = null,
                        address = "ckt1",
                        peerCount = 0,
                        lastKnownAtBlock = "18,300,000",
                        onCopyAddress = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Offline").assertExists()
        compose.onNodeWithText("Last known balance, as of block 18,300,000").assertExists()
    }
}

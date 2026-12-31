package com.rjnr.pocketnode.ui.components

import android.app.Application
import android.content.ComponentName
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.R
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
 * The first-scan tip is a card in Home's list, not a layer over it: a tap on Send while the tip is
 * up reaches Send and leaves the tip alone, and only "Got it" dismisses it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "w360dp-h800dp")
class SyncTipCardTest {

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

    private var sendTaps = 0
    private var dismissals = 0
    private var tipUp by mutableStateOf(true)

    private fun show(longScan: Boolean) {
        rule.setContent {
            Column {
                Button(onClick = { sendTaps++ }) { Text(SEND) }
                if (tipUp) SyncTipCard(longScan = longScan, onDismiss = { dismissals++; tipUp = false })
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun `a tap on Send while the tip is up reaches Send and keeps the tip`() {
        show(longScan = false)
        val body = context.getString(R.string.coachmark_sync_body)
        rule.onNodeWithText(body).assertExists()

        rule.onNodeWithText(SEND).performClick()
        rule.waitForIdle()

        assertEquals(1, sendTaps)
        assertEquals(0, dismissals)
        rule.onNodeWithText(body).assertExists()
    }

    @Test
    fun `Got it dismisses the tip`() {
        show(longScan = false)

        rule.onNodeWithText(context.getString(R.string.edu_got_it)).performClick()
        rule.waitForIdle()

        assertEquals(1, dismissals)
        assertEquals(0, sendTaps)
        rule.onNodeWithText(context.getString(R.string.coachmark_sync_body)).assertDoesNotExist()
    }

    @Test
    fun `a long scan gets the text without the two minute promise`() {
        show(longScan = true)

        rule.onNodeWithText(context.getString(R.string.coachmark_sync_body_long)).assertExists()
        rule.onNodeWithText(context.getString(R.string.coachmark_sync_body)).assertDoesNotExist()
    }

    private companion object {
        const val SEND = "SEND"
    }
}

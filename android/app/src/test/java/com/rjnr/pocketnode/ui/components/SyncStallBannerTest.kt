package com.rjnr.pocketnode.ui.components

import android.app.Application
import android.content.ComponentName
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
 * The stall banner never changes where the scan starts. With peers it offers the sync mode sheet;
 * with no peers it names the connection as the cause and offers only Dismiss.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "w360dp-h800dp")
class SyncStallBannerTest {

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

    private var syncOptionsOpens = 0
    private var dismissals = 0

    private fun show(hasPeers: Boolean) {
        rule.setContent {
            SyncStallBanner(
                minutesStalled = 7,
                hasPeers = hasPeers,
                onOpenSyncOptions = { syncOptionsOpens++ },
                onDismiss = { dismissals++ },
            )
        }
        rule.waitForIdle()
    }

    private fun text(id: Int) = context.getString(id)

    @Test
    fun `with peers the banner offers Sync options and the tap only opens the sheet`() {
        show(hasPeers = true)
        rule.onNodeWithText(context.getString(R.string.sync_stall_banner_title, 7L)).assertExists()
        rule.onNodeWithText(text(R.string.sync_stall_banner_body)).assertExists()
        rule.onNodeWithText(text(R.string.sync_stall_banner_body_no_peers)).assertDoesNotExist()

        rule.onNodeWithText(text(R.string.sync_stall_banner_action_sync_options)).performClick()
        rule.waitForIdle()

        assertEquals(1, syncOptionsOpens)
        assertEquals(0, dismissals)
    }

    @Test
    fun `with no peers the banner names the connection and offers only Dismiss`() {
        show(hasPeers = false)
        rule.onNodeWithText(text(R.string.sync_stall_banner_body_no_peers)).assertExists()
        rule.onNodeWithText(text(R.string.sync_stall_banner_body)).assertDoesNotExist()
        rule.onNodeWithText(text(R.string.sync_stall_banner_action_sync_options)).assertDoesNotExist()

        rule.onNodeWithText(text(R.string.sync_stall_banner_action_dismiss)).performClick()
        rule.waitForIdle()

        assertEquals(1, dismissals)
        assertEquals(0, syncOptionsOpens)
    }

    @Test
    fun `Dismiss with peers does not open the sync options`() {
        show(hasPeers = true)

        rule.onNodeWithText(text(R.string.sync_stall_banner_action_dismiss)).performClick()
        rule.waitForIdle()

        assertEquals(1, dismissals)
        assertEquals(0, syncOptionsOpens)
    }
}

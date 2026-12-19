package com.rjnr.pocketnode.data.events

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class EventNotifierTest {

    private lateinit var app: Application
    private lateinit var manager: NotificationManager
    private lateinit var notifier: EventNotifier

    // Shaped like real values on purpose: the text must not carry any of them.
    private val walletId = "11111111-aaaa-bbbb-cccc-222222222222"
    private val amount = 12_345_678_900L
    private val EM_DASH = 0x2014.toChar().toString()
    private val TEXT_KEYS = listOf(
        Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT,
        Notification.EXTRA_BIG_TEXT, Notification.EXTRA_INFO_TEXT, Notification.EXTRA_SUMMARY_TEXT,
    )

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier = EventNotifier(app, NoopLogger)
    }

    private fun received(claimKey: String = "rx:TESTNET:$walletId:0xtx1", count: Int = 1, wallet: String = walletId) =
        ChainEvent.Received(claimKey, wallet, NetworkType.TESTNET, amount, count, listOf(claimKey))

    private fun unlockReady(claimKey: String = "dao:TESTNET:$walletId:0xtx9:0") =
        ChainEvent.DaoUnlockReady(claimKey, walletId, NetworkType.TESTNET, OutPoint("0xtx9", "0x0"))

    private fun Notification.text(key: String): String = extras.getCharSequence(key)?.toString() ?: ""

    @Test
    fun noChannelUntilTheFirstPost() {
        assertEquals(null, manager.getNotificationChannel("wallet_events"))
        assertTrue(notifier.post(received()))
        assertNotNull(manager.getNotificationChannel("wallet_events"))
    }

    @Test
    fun channelIsDefaultImportance() {
        notifier.post(received())
        val channel = manager.getNotificationChannel("wallet_events")
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel!!.importance)
        assertEquals("Wallet activity", channel.name.toString())
        assertEquals("Received CKB and Nervos DAO unlocks", channel.description)
        assertEquals(Notification.VISIBILITY_PRIVATE, channel.lockscreenVisibility)
    }

    @Test
    fun tagIsClaimKey() {
        val event = received()
        assertTrue(notifier.post(event))
        val active = manager.activeNotifications
        assertEquals(1, active.size)
        assertEquals(event.claimKey, active[0].tag)
        assertEquals(2001, active[0].id)

        // The same event again replaces the earlier notification instead of adding one.
        assertTrue(notifier.post(event))
        assertEquals(1, manager.activeNotifications.size)

        // A different claim key is a different notification.
        assertTrue(notifier.post(unlockReady()))
        assertEquals(2, manager.activeNotifications.size)
    }

    @Test
    fun publicVersionHasNoAmount() {
        notifier.post(received(count = 3))
        val notification = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val publicVersion = notification.publicVersion
        assertNotNull(publicVersion)
        assertEquals("Pocket Node", publicVersion.text(Notification.EXTRA_TITLE))
        assertEquals("New wallet activity", publicVersion.text(Notification.EXTRA_TEXT))
    }

    @Test
    fun bodyHasNoAmountOrName() {
        val events = listOf(received(), received(count = 4), unlockReady())
        val expected = listOf(
            "CKB received" to "Open Pocket Node to see the details.",
            "CKB received" to "New payments arrived. Open Pocket Node to see the details.",
            "Nervos DAO unlock ready" to "A withdrawal can be unlocked now. Open Pocket Node to unlock it.",
        )
        events.forEachIndexed { i, event ->
            manager.cancelAll()
            notifier.post(event)
            val n = manager.activeNotifications.single().notification
            assertEquals(expected[i].first, n.text(Notification.EXTRA_TITLE))
            assertEquals(expected[i].second, n.text(Notification.EXTRA_TEXT))
            val everything = (listOf(n) + listOfNotNull(n.publicVersion)).joinToString("|") { shown ->
                TEXT_KEYS.joinToString("|") { shown.text(it) }
            }
            for (secret in listOf("12345678900", "123", walletId, "Wallet", "CKB " + "12")) {
                assertFalse("notification leaks '$secret': $everything", secret in everything)
            }
            assertFalse(EM_DASH in everything)
        }
    }

    /**
     * Machine pin (D-M4-3): notifications carry no amounts, so they never need a locale.
     * Every character a posted notification shows, private and public versions, for every
     * event shape and a payment count large enough to be noticed: no digit of any script.
     */
    @Test
    fun notificationTextHasNoDigitsAtAll() {
        val events = listOf(received(), received(count = 4), received(count = 98_765), unlockReady())
        events.forEach { event ->
            manager.cancelAll()
            notifier.post(event)
            val n = manager.activeNotifications.single().notification
            val everything = (listOf(n) + listOfNotNull(n.publicVersion)).joinToString("|") { shown ->
                TEXT_KEYS.joinToString("|") { shown.text(it) }
            }
            assertTrue("nothing posted for $event", everything.isNotBlank())
            assertFalse("notification shows a digit: $everything", everything.any { it.isDigit() })
        }
        val channel = manager.getNotificationChannel("wallet_events")
        assertFalse(channel.name.any { it.isDigit() })
        assertFalse((channel.description ?: "").any { it.isDigit() })
    }

    @Test
    fun postsNothingWithoutPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(notifier.canPost())
        assertFalse(notifier.post(received()))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun postsNothingWhenTheChannelIsSwitchedOff() {
        manager.createNotificationChannel(
            android.app.NotificationChannel("wallet_events", "Wallet activity", NotificationManager.IMPORTANCE_NONE),
        )
        assertFalse(notifier.post(received()))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun cancelForWalletRemovesOnlyThatWalletsNotifications() {
        val other = "99999999-aaaa-bbbb-cccc-000000000000"
        notifier.post(received())
        notifier.post(unlockReady())
        notifier.post(received(claimKey = "rx:TESTNET:$other:0xtx2", wallet = other))
        assertEquals(3, manager.activeNotifications.size)

        notifier.cancelForWallet(walletId)

        val left = manager.activeNotifications
        assertEquals(1, left.size)
        assertEquals("rx:TESTNET:$other:0xtx2", left[0].tag)
    }

    @Test
    fun cancelAllRemovesEveryWalletEventNotification() {
        notifier.post(received())
        notifier.post(unlockReady())
        assertEquals(2, manager.activeNotifications.size)

        notifier.cancelAll()

        assertEquals(0, manager.activeNotifications.size)
    }
}

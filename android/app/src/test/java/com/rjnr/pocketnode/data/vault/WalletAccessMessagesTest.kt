package com.rjnr.pocketnode.data.vault

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class WalletAccessMessagesTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun `every cause has its own message`() {
        val ids = WalletAccessCause.entries.map { it.messageRes() }
        assertTrue(ids.all { it != 0 })
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test fun `every message is non-blank and has no em dash in any language`() {
        for (qualifiers in listOf("en", "es", "ru", "b+zh+Hans")) {
            RuntimeEnvironment.setQualifiers(qualifiers)
            for (cause in WalletAccessCause.entries) {
                val text = context.getString(cause.messageRes())
                assertTrue("$qualifiers $cause", text.isNotBlank())
                assertFalse("$qualifiers $cause", text.contains('—') || text.contains('–'))
            }
        }
    }

    @Test fun `the localized messages differ from English`() {
        RuntimeEnvironment.setQualifiers("en")
        val english = WalletAccessCause.entries.associateWith { context.getString(it.messageRes()) }
        for (qualifiers in listOf("es", "ru", "b+zh+Hans")) {
            RuntimeEnvironment.setQualifiers(qualifiers)
            for (cause in WalletAccessCause.entries)
                assertFalse("$qualifiers $cause is not translated", english.getValue(cause) == context.getString(cause.messageRes()))
        }
    }
}

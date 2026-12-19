package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.data.send.ClassifiedSendError
import com.rjnr.pocketnode.data.send.SendErrorKey
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every shared send error key must map to a non-blank Android string resource. */
class SendErrorKeyResourcesTest {

    @Test
    fun `every shared send error key resolves to a non blank string`() {
        SendErrorKey.entries.forEach { key ->
            val detail = if (key == SendErrorKey.OTHER) "raw detail" else null
            val text = UiMessageText.resolve(ClassifiedSendError(key, detail).toUiMessage())
            assertTrue("$key resolved to a blank string", text.isNotBlank())
        }
    }

    @Test
    fun `other without detail still resolves`() {
        val text = UiMessageText.resolve(ClassifiedSendError(SendErrorKey.OTHER, null).toUiMessage())
        assertTrue(text.isNotBlank())
    }
}

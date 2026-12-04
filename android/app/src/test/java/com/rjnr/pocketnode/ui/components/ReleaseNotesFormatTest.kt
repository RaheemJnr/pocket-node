package com.rjnr.pocketnode.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseNotesFormatTest {

    private fun AnnotatedString.bold(): List<String> =
        spanStyles.filter { it.item.fontWeight == FontWeight.Bold }.map { text.substring(it.start, it.end) }

    private fun AnnotatedString.italic(): List<String> =
        spanStyles.filter { it.item.fontStyle == FontStyle.Italic }.map { text.substring(it.start, it.end) }

    @Test
    fun `bold markers are removed and styled`() {
        val out = formatReleaseNotes("**NOTE:** Updating resets data. __Keep__ it.")
        assertEquals("NOTE: Updating resets data. Keep it.", out.text)
        assertEquals(listOf("NOTE:", "Keep"), out.bold())
    }

    @Test
    fun `italic markers are removed and styled`() {
        val out = formatReleaseNotes("Choose *Full History* or _Custom_.")
        assertEquals("Choose Full History or Custom.", out.text)
        assertEquals(listOf("Full History", "Custom"), out.italic())
    }

    @Test
    fun `bullets headings and code`() {
        val out = formatReleaseNotes("## What's new\n- Tap `Scan` on Home\n* Faster sync")
        assertEquals("What's new\n• Tap Scan on Home\n• Faster sync", out.text)
        assertEquals(listOf("What's new"), out.bold())
    }

    @Test
    fun `nested bold inside a bullet`() {
        val out = formatReleaseNotes("- Download **PocketNode-v1.8.7.1.apk** below")
        assertEquals("• Download PocketNode-v1.8.7.1.apk below", out.text)
        assertEquals(listOf("PocketNode-v1.8.7.1.apk"), out.bold())
    }

    @Test
    fun `unmatched and in-word markers stay as typed`() {
        val text = "2 * 3 = 6, snake_case_name, **open, a*b"
        val out = formatReleaseNotes(text)
        assertEquals(text, out.text)
        assertTrue(out.spanStyles.isEmpty())
    }

    @Test
    fun `plain notes pass through unchanged`() {
        val text = "Restores balances.\n\nAPK version code 30."
        assertEquals(text, formatReleaseNotes(text).text)
    }
}

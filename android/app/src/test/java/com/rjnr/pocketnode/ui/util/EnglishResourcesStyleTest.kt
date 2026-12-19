package com.rjnr.pocketnode.ui.util

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** House style for the English source the translations are made from. */
class EnglishResourcesStyleTest {

    private val strings: String = listOf("src/main/res/values/strings.xml", "app/src/main/res/values/strings.xml")
        .map { File(it) }
        .first { it.exists() }
        .readText()

    @Test
    fun `no English resource uses an em dash`() {
        val offenders = strings.lines().filter { '—' in it }
        assertTrue("em dash in:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }
}

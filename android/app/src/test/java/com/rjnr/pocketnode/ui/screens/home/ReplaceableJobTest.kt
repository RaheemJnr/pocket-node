package com.rjnr.pocketnode.ui.screens.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReplaceableJobTest {

    // HomeViewModel starts its sync-progress collector through this on every
    // registration or sync-mode change; each used to add one more collector.
    @Test fun `relaunching leaves exactly one collector on the flow`() = runTest {
        val progress = MutableStateFlow(0)
        val seen = mutableListOf<Int>()
        val holder = ReplaceableJob()
        repeat(3) { holder.launch(this) { progress.collect { seen += it } } }
        runCurrent()
        assertEquals(1, progress.subscriptionCount.value)

        seen.clear()
        progress.value = 1
        runCurrent()
        assertEquals("one collector sees each update once", listOf(1), seen)
        coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
    }
}

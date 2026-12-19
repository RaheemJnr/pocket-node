package com.rjnr.pocketnode.ui.screens.contacts

import androidx.lifecycle.SavedStateHandle
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.contacts.ContactRepository
import com.rjnr.pocketnode.data.contacts.ContactStore
import com.rjnr.pocketnode.data.storage.ContactRow
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EditContactViewModelTest {

    private val row = ContactRow(
        id = "c1", walletId = "w1", name = "Alice", address = "ckt1_alice", network = "testnet",
        notes = "rent", tags = null, createdAt = 1L, updatedAt = 1L, lastUsedAt = null, useCount = 0,
    )
    private lateinit var store: ContactStore
    private val written = slot<ContactRow>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        store = mockk(relaxed = true)
        coEvery { store.getById("c1") } returns row
        coEvery { store.update(capture(written)) } returns Unit
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = EditContactViewModel(
        SavedStateHandle(mapOf("id" to "c1")),
        ContactRepository(store, { "w1" }, NoopLogger, { 2L }, { "new-id" }),
    )

    @Test
    fun `clearing the notes field saves null notes`() = runTest {
        val vm = viewModel()
        assertEquals("rent", vm.uiState.value.notes)

        vm.onNotesChange("   ")
        vm.save()

        coVerify(exactly = 1) { store.update(any()) }
        assertNull(written.captured.notes)
        assertTrue(vm.uiState.value.saved)
    }

    @Test
    fun `editing the notes field saves the trimmed text`() = runTest {
        val vm = viewModel()

        vm.onNotesChange("  new  ")
        vm.save()

        assertEquals("new", written.captured.notes)
    }
}

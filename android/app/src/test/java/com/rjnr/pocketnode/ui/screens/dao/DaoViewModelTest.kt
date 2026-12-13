package com.rjnr.pocketnode.ui.screens.dao

import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.models.*
import com.rjnr.pocketnode.data.wallet.WalletInfo
import com.rjnr.pocketnode.data.wallet.WalletKeyReader
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.util.UiMessage
import androidx.fragment.app.FragmentActivity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DaoViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var repository: GatewayRepository
    private lateinit var authManager: AuthManager
    private lateinit var pinManager: PinManager
    private lateinit var walletKeyReader: WalletKeyReader
    private lateinit var walletRepository: WalletRepository
    private val checking = MutableStateFlow<com.rjnr.pocketnode.data.gateway.RecoveryOutPoint?>(null)
    private val invalidation = MutableStateFlow(0L)
    private val liveFlow = MutableStateFlow(true)
    private val foregroundFlow = MutableStateFlow(true)
    private val recoveryScheduler = mockk<com.rjnr.pocketnode.data.gateway.DaoRecoveryScheduler>(relaxed = true) {
        every { checking } returns this@DaoViewModelTest.checking
        every { invalidation } returns this@DaoViewModelTest.invalidation
    }

    private val testOutPoint = OutPoint("0x" + "ab".repeat(32), "0x0")
    private val otherOutPoint = OutPoint("0x" + "cd".repeat(32), "0x0")

    private fun makeDaoDeposit(
        outPoint: OutPoint = testOutPoint,
        status: DaoCellStatus = DaoCellStatus.DEPOSITED
    ) = DaoDeposit(
        outPoint = outPoint,
        capacity = 10_200_000_000L,
        status = status,
        depositBlockNumber = 100L,
        depositBlockHash = "0x" + "aa".repeat(32),
        depositEpoch = EpochInfo(100, 0, 1800),
        withdrawBlockHash = "0x" + "bb".repeat(32)
    )

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        repository = mockk(relaxed = true) {
            every { balance } returns MutableStateFlow<BalanceResponse?>(null)
            every { balanceIsLive } returns liveFlow
            every { appForeground } returns foregroundFlow
            every { network } returns MutableStateFlow(NetworkType.TESTNET)
            every { walletInfo } returns MutableStateFlow<WalletInfo?>(null)
        }
        coEvery { repository.getDaoDeposits() } returns Result.success<List<DaoDeposit>>(emptyList())
        authManager = mockk(relaxed = true) {
            every { isAuthBeforeSendEnabled() } returns false
        }
        pinManager = mockk(relaxed = true) {
            every { hasPin() } returns false
        }
        walletKeyReader = mockk(relaxed = true)
        walletRepository = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun `DAO keeps retrying the live balance read until it lands`() = kotlinx.coroutines.test.runTest(testDispatcher) {
        liveFlow.value = false
        var calls = 0
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() }
        coEvery { repository.refreshBalance(any()) } coAnswers {
            calls++
            if (calls < 3) {
                Result.failure(IllegalStateException("node not ready"))
            } else {
                liveFlow.value = true
                Result.success(BalanceResponse("a", "0x0", "0", "0x1"))
            }
        }
        DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, calls)
        testDispatcher.scheduler.advanceTimeBy(1_000L); testDispatcher.scheduler.runCurrent()
        assertEquals(2, calls)
        testDispatcher.scheduler.advanceTimeBy(2_000L); testDispatcher.scheduler.runCurrent()
        assertEquals(3, calls)
        testDispatcher.scheduler.advanceTimeBy(60_000L); testDispatcher.scheduler.runCurrent()
        assertEquals("no more reads once live", 3, calls)
    }

    @Test fun `DAO does not retry the live balance read while the app is in the background`() = kotlinx.coroutines.test.runTest(testDispatcher) {
        liveFlow.value = false
        foregroundFlow.value = false
        var calls = 0
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() }
        coEvery { repository.refreshBalance(any()) } coAnswers {
            calls++
            Result.failure(IllegalStateException("node not ready"))
        }
        DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.advanceTimeBy(60_000L); testDispatcher.scheduler.runCurrent()
        assertEquals("nothing while backgrounded", 0, calls)

        foregroundFlow.value = true
        testDispatcher.scheduler.runCurrent()
        assertEquals("resumes on return", 1, calls)
        foregroundFlow.value = false
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.advanceTimeBy(60_000L); testDispatcher.scheduler.runCurrent()
        assertEquals("pauses again", 1, calls)
    }

    @Test fun `checking state blocks action across normalized aliases and clears when recovery stops`() = kotlinx.coroutines.test.runTest(testDispatcher) {
        val active = makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE).copy(withdrawBlockNumber = 200)
        // Park the unrelated read loop: MockK boxes suspended Result values.
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() }
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        testDispatcher.scheduler.runCurrent()
        checking.value = com.rjnr.pocketnode.data.gateway.RecoveryOutPoint.from(testOutPoint.copy(index = "0000"))
        testDispatcher.scheduler.runCurrent()
        assertEquals(testOutPoint, vm.uiState.value.checkingWithdrawal)
        vm.unlock(active)
        assertNull(vm.uiState.value.pendingAction)
        checking.value = null
        testDispatcher.scheduler.runCurrent()
        assertNull(vm.uiState.value.checkingWithdrawal)
    }

    @Test fun `newer refresh wins when older actionable result resumes last`() = kotlinx.coroutines.test.runTest(testDispatcher) {
        val old = makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE).copy(compensation = 99, recoveryReceiptId = "old")
        val fresh = makeDaoDeposit(status = DaoCellStatus.LOCKED)
        val continuations = mutableListOf<kotlin.coroutines.Continuation<Any?>>()
        captureDaoLoads(continuations)
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val store = androidx.lifecycle.ViewModelStore().apply { put("dao", vm) }
        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, continuations.size)
            invalidation.value++
            vm.refresh()
            testDispatcher.scheduler.runCurrent()
            assertEquals(2, continuations.size)
            continuations[1].resumeWith(Result.success(Result.success(listOf(fresh))))
            testDispatcher.scheduler.runCurrent()
            assertEquals(listOf(fresh), vm.uiState.value.activeDeposits)
            continuations[0].resumeWith(Result.success(Result.success(listOf(old))))
            testDispatcher.scheduler.runCurrent()
            assertEquals(listOf(fresh), vm.uiState.value.activeDeposits)
            assertEquals(0L, vm.uiState.value.overview.totalCompensation)
        } finally { store.clear() }
    }

    @Test fun `observed invalidation suppresses result before a successor refresh even starts`() = kotlinx.coroutines.test.runTest(testDispatcher) {
        val continuations = mutableListOf<kotlin.coroutines.Continuation<Any?>>()
        captureDaoLoads(continuations)
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val store = androidx.lifecycle.ViewModelStore().apply { put("dao", vm) }
        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(1, continuations.size)
            invalidation.value++
            continuations.single().resumeWith(Result.success(Result.success(listOf(makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE).copy(recoveryReceiptId = "old")))))
            testDispatcher.scheduler.runCurrent()
            assertTrue(vm.uiState.value.activeDeposits.isEmpty())
        } finally { store.clear() }
    }

    /** Resume the suspend Result method's JVM ABI directly: MockK otherwise double-boxes Result. */
    @Suppress("UNCHECKED_CAST")
    private fun captureDaoLoads(continuations: MutableList<kotlin.coroutines.Continuation<Any?>>) {
        (coEvery { repository.getDaoDeposits() } as io.mockk.MockKStubScope<Any?, Any?>).answers {
            continuations += invocation.args.last() as kotlin.coroutines.Continuation<Any?>
            kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
        }
    }

    // --- Synchronous ViewModel operations ---

    @Test
    fun `selectTab changes tab to COMPLETED`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        vm.selectTab(DaoTab.COMPLETED)
        assertEquals(DaoTab.COMPLETED, vm.uiState.value.selectedTab)
    }

    @Test
    fun `selectTab changes tab back to ACTIVE`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        vm.selectTab(DaoTab.COMPLETED)
        vm.selectTab(DaoTab.ACTIVE)
        assertEquals(DaoTab.ACTIVE, vm.uiState.value.selectedTab)
    }

    @Test
    fun `clearError sets error to null`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        vm.clearError()
        assertNull(vm.uiState.value.error)
    }

    @Test
    fun `deposit sets pending action to Depositing`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val amount = 10_200_000_000L
        vm.deposit(amount)
        assertEquals(DaoAction.Depositing(amount), vm.uiState.value.pendingAction)
    }

    @Test
    fun `withdraw sets pending action to Withdrawing`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val deposit = makeDaoDeposit()
        vm.withdraw(deposit)
        assertEquals(DaoAction.Withdrawing(deposit.outPoint), vm.uiState.value.pendingAction)
    }

    @Test
    fun `unlock sets pending action to Unlocking`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val deposit = makeDaoDeposit()
        vm.unlock(deposit)
        assertEquals(DaoAction.Unlocking(deposit.outPoint), vm.uiState.value.pendingAction)
    }

    // --- shouldClearPendingAction (pure function) ---

    @Test
    fun `shouldClear Depositing when DEPOSITED exists with matching amount`() {
        val deposits = listOf(makeDaoDeposit(status = DaoCellStatus.DEPOSITED))
        assertTrue(shouldClearPendingAction(DaoAction.Depositing(10_200_000_000L), deposits))
    }

    @Test
    fun `shouldClear Depositing false when DEPOSITED exists but amount differs`() {
        val deposits = listOf(makeDaoDeposit(status = DaoCellStatus.DEPOSITED))
        assertFalse(shouldClearPendingAction(DaoAction.Depositing(999L), deposits))
    }

    @Test
    fun `shouldClear Depositing false when no DEPOSITED`() {
        val deposits = listOf(makeDaoDeposit(status = DaoCellStatus.DEPOSITING))
        assertFalse(shouldClearPendingAction(DaoAction.Depositing(10_200_000_000L), deposits))
    }

    @Test
    fun `shouldClear Depositing false when empty deposits`() {
        assertFalse(shouldClearPendingAction(DaoAction.Depositing(10_200_000_000L), emptyList()))
    }

    @Test
    fun `shouldClear Withdrawing when matching outPoint is LOCKED`() {
        val deposits = listOf(makeDaoDeposit(outPoint = testOutPoint, status = DaoCellStatus.LOCKED))
        assertTrue(shouldClearPendingAction(DaoAction.Withdrawing(testOutPoint), deposits))
    }

    @Test
    fun `shouldClear Withdrawing when matching outPoint is UNLOCKABLE`() {
        val deposits = listOf(makeDaoDeposit(outPoint = testOutPoint, status = DaoCellStatus.UNLOCKABLE))
        assertTrue(shouldClearPendingAction(DaoAction.Withdrawing(testOutPoint), deposits))
    }

    @Test
    fun `shouldClear Withdrawing false when outPoint still DEPOSITED`() {
        val deposits = listOf(makeDaoDeposit(outPoint = testOutPoint, status = DaoCellStatus.DEPOSITED))
        assertFalse(shouldClearPendingAction(DaoAction.Withdrawing(testOutPoint), deposits))
    }

    @Test
    fun `shouldClear Withdrawing true when original outPoint is no longer in deposits list`() {
        // Phase 1 confirms = original deposit cell consumed = its outPoint
        // disappears from live cells. The new withdrawing cell appears with a
        // different outPoint (here represented by `otherOutPoint`, LOCKED).
        // Original behavior treated this as "don't clear" because the strict
        // outPoint+LOCKED match never hit, leaving the spinner stuck. The
        // corrected semantic clears when the tracked outPoint is no longer
        // DEPOSITED — which is true here (it's not in the list at all).
        val deposits = listOf(makeDaoDeposit(outPoint = otherOutPoint, status = DaoCellStatus.LOCKED))
        assertTrue(shouldClearPendingAction(DaoAction.Withdrawing(testOutPoint), deposits))
    }

    @Test
    fun `shouldClear Unlocking when outPoint no longer in deposits`() {
        val deposits = listOf(makeDaoDeposit(outPoint = otherOutPoint))
        assertTrue(shouldClearPendingAction(DaoAction.Unlocking(testOutPoint), deposits))
    }

    @Test
    fun `shouldClear Unlocking true when deposits empty`() {
        assertTrue(shouldClearPendingAction(DaoAction.Unlocking(testOutPoint), emptyList()))
    }

    @Test
    fun `shouldClear Unlocking false when outPoint still present`() {
        val deposits = listOf(makeDaoDeposit(outPoint = testOutPoint))
        assertFalse(shouldClearPendingAction(DaoAction.Unlocking(testOutPoint), deposits))
    }

    // --- #529: double unlock, spinner clearing, rescan prompt ---
    //
    // NOTE: the remaining half of the spinner contract, "a failed unlockDao
    // clears pendingAction and surfaces the message", cannot be expressed
    // here. `GatewayRepository.unlockDao` returns `kotlin.Result<String>`, and
    // MockK 1.13.16 cannot round-trip a stubbed inline-value-class return
    // through the suspend continuation resume boundary (the same limitation
    // documented in AddWalletViewModelTest): the stub comes back as a boxed
    // `kotlin.Result` and the call site throws ClassCastException before the
    // ViewModel sees it. Any test here that drives the launched coroutine hits
    // it, relaxed stubs included. The failure itself is pinned one layer down
    // in DaoGatewayUnlockTest, which asserts the terminal Result.failure and
    // its message; the `onFailure { pendingAction = null }` clause it feeds is
    // the same one every other DAO operation already uses.

    @Test
    fun `shouldClear Unlocking when the outPoint survives the spend as COMPLETED`() {
        // COMPLETED is a terminal state for the position, whether or not the
        // retired row is surfaced. Insisting on total absence is what left
        // the spinner running forever.
        val deposits = listOf(makeDaoDeposit(outPoint = testOutPoint, status = DaoCellStatus.COMPLETED))
        assertTrue(shouldClearPendingAction(DaoAction.Unlocking(testOutPoint), deposits))
    }

    @Test
    fun `unlock is refused while another action is already in flight for that outPoint`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)

        vm.withdraw(makeDaoDeposit(status = DaoCellStatus.DEPOSITED))
        assertEquals(DaoAction.Withdrawing(testOutPoint), vm.uiState.value.pendingAction)

        // Same position, second operation: must not replace the in-flight one.
        vm.unlock(makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE))

        assertEquals(DaoAction.Withdrawing(testOutPoint), vm.uiState.value.pendingAction)
    }

    @Test
    fun `unlock is refused for a deposit already overlaid as UNLOCKING`() {
        // After a relaunch mid-unlock the in-memory pending action is gone;
        // the persisted marker's UNLOCKING overlay is the only guard left.
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)

        vm.unlock(makeDaoDeposit(status = DaoCellStatus.UNLOCKING))

        assertNull(vm.uiState.value.pendingAction)
    }

    @Test
    fun `a failure on one deposit leaves another deposit's spinner alone`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)

        // One position is genuinely unlocking.
        vm.unlock(makeDaoDeposit(outPoint = testOutPoint, status = DaoCellStatus.UNLOCKABLE))
        assertEquals(DaoAction.Unlocking(testOutPoint), vm.uiState.value.pendingAction)

        // A failure reported against a DIFFERENT outpoint must not stop it.
        vm.failAction(otherOutPoint, "This deposit was already unlocked")

        assertEquals(DaoAction.Unlocking(testOutPoint), vm.uiState.value.pendingAction)
        assertEquals(UiMessage.Raw("This deposit was already unlocked"), vm.uiState.value.error)
    }

    @Test
    fun `a failure on the deposit that is in flight clears its spinner`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)

        vm.unlock(makeDaoDeposit(outPoint = testOutPoint, status = DaoCellStatus.UNLOCKABLE))
        vm.failAction(testOutPoint, "This deposit was already unlocked")

        assertNull(vm.uiState.value.pendingAction)
        assertEquals(UiMessage.Raw("This deposit was already unlocked"), vm.uiState.value.error)
    }

    @Test
    fun `withdraw is refused for a deposit already overlaid as WITHDRAWING`() {
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)

        vm.withdraw(makeDaoDeposit(status = DaoCellStatus.WITHDRAWING))

        assertNull(vm.uiState.value.pendingAction)
    }

    @Test
    fun `a same-frame double tap on Unlock runs one preflight and keeps the spinner`() {
        // The preflight never returns, so the first attempt stays in flight and
        // no kotlin.Result crosses the MockK resume boundary (see NOTE above).
        coEvery { repository.unlockPreflight(any()) } coAnswers { awaitCancellation() }
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() } // park the poll
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val activity = com.rjnr.pocketnode.data.wallet.ForegroundTestHost().activity
        val deposit = makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE)

        vm.unlockWithActivity(activity, deposit)
        assertEquals(
            "the position is claimed before any coroutine runs",
            DaoAction.Unlocking(testOutPoint),
            vm.uiState.value.pendingAction,
        )
        vm.unlockWithActivity(activity, deposit)
        testDispatcher.scheduler.runCurrent()

        coVerify(exactly = 1) { repository.unlockPreflight(testOutPoint) }
        assertEquals(DaoAction.Unlocking(testOutPoint), vm.uiState.value.pendingAction)
    }

    @Test
    fun `a same-frame double tap on Withdraw asks for auth once and keeps the spinner`() {
        every { walletRepository.activeWalletIdSnapshot() } returns "wallet-1"
        coEvery { walletKeyReader.readPrivateKey(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() } // park the poll
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val activity = com.rjnr.pocketnode.data.wallet.ForegroundTestHost().activity
        val deposit = makeDaoDeposit(status = DaoCellStatus.DEPOSITED)

        vm.withdrawWithActivity(activity, deposit)
        assertEquals(DaoAction.Withdrawing(testOutPoint), vm.uiState.value.pendingAction)
        vm.withdrawWithActivity(activity, deposit)
        testDispatcher.scheduler.runCurrent()

        coVerify(exactly = 1) { walletKeyReader.readPrivateKey(any(), any(), any(), any()) }
        assertEquals(DaoAction.Withdrawing(testOutPoint), vm.uiState.value.pendingAction)
    }

    @Test fun `legacy unlock carries immutable selected proof into repository authentication`() {
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() }
        var received: DaoDeposit? = null
        coEvery { repository.unlockDao(any(), any<DaoDeposit>()) } coAnswers {
            received = secondArg(); awaitCancellation()
        }
        val selected = makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE).copy(recoveryReceiptId = "dr1.r.01")
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        vm.unlock(selected); testDispatcher.scheduler.runCurrent()
        try { assertEquals(selected, received) }
        finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }; testDispatcher.scheduler.runCurrent() }
    }

    @Test fun `activity unlock retains selected proof across suspended authentication`() {
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() }
        coEvery { repository.unlockPreflight(any()) } returns Result.success(Unit)
        every { walletRepository.activeWalletIdSnapshot() } returns "wallet-1"
        val authenticated = kotlinx.coroutines.CompletableDeferred<Unit>()
        val key = ByteArray(32) { 7 }
        coEvery { walletKeyReader.readPrivateKey(any(), any(), any(), any()) } coAnswers {
            authenticated.await(); WalletKeyReader.Result.Success(key)
        }
        var received: DaoDeposit? = null
        coEvery { repository.unlockDao(any(), any<ByteArray>(), any<DaoDeposit>()) } coAnswers {
            received = thirdArg(); awaitCancellation()
        }
        val selected = makeDaoDeposit(status = DaoCellStatus.UNLOCKABLE).copy(recoveryReceiptId = "dr1.r.01")
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        val host = com.rjnr.pocketnode.data.wallet.ForegroundTestHost()
        vm.unlockWithActivity(host.activity, selected); testDispatcher.scheduler.runCurrent()
        assertNull(received)
        authenticated.complete(Unit); testDispatcher.scheduler.runCurrent()
        try { assertEquals(selected, received) }
        finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }; testDispatcher.scheduler.runCurrent() }
        assertTrue(key.all { it == 0.toByte() })
    }

    // --- outsideWindowPromptCount (pure function) ---

    @Test
    fun `rescan prompt ignores a retired outside-window deposit`() {
        val deposits = listOf(
            makeDaoDeposit(status = DaoCellStatus.COMPLETED).copy(outsideSyncWindow = true)
        )
        assertEquals(0, outsideWindowPromptCount(deposits))
    }

    @Test
    fun `rescan prompt still fires for a live outside-window deposit`() {
        val deposits = listOf(
            makeDaoDeposit(status = DaoCellStatus.DEPOSITED).copy(outsideSyncWindow = true)
        )
        assertEquals(1, outsideWindowPromptCount(deposits))
    }

    @Test
    fun `rescan prompt ignores deposits the light client can see`() {
        val deposits = listOf(makeDaoDeposit(status = DaoCellStatus.DEPOSITED))
        assertEquals(0, outsideWindowPromptCount(deposits))
    }    @Test fun `stop after authentication cancels DAO secret work and wipes owned key`() {
        every { walletRepository.activeWalletIdSnapshot() } returns "wallet-1"
        val key = ByteArray(32) { 7 }
        coEvery { walletKeyReader.readPrivateKey(any(), any(), any(), any()) } returns WalletKeyReader.Result.Success(key)
        coEvery { repository.getDaoDeposits() } coAnswers { awaitCancellation() }
        var entered = false; var cancelled = false
        coEvery { repository.withdrawFromDao(any(), any()) } coAnswers {
            entered = true
            try { awaitCancellation() } finally { cancelled = true }
        }
        val host = com.rjnr.pocketnode.data.wallet.ForegroundTestHost()
        val vm = DaoViewModel(repository, authManager, pinManager, walletKeyReader, walletRepository, recoveryScheduler)
        vm.withdrawWithActivity(host.activity, makeDaoDeposit())
        testDispatcher.scheduler.runCurrent(); assertTrue(entered)
        host.stopResume(); testDispatcher.scheduler.runCurrent()
        try {
            assertTrue(cancelled); assertTrue(key.all { it == 0.toByte() })
            assertNull(vm.uiState.value.pendingAction)
        } finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }; testDispatcher.scheduler.runCurrent() }
    }


}

package com.rjnr.pocketnode.ui.screens.dao

import androidx.compose.ui.res.pluralStringResource
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.core.format.formatCkbBalanceNeverUp
import com.rjnr.pocketnode.data.auth.AuthMethod
import com.rjnr.pocketnode.data.gateway.models.DaoAction
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.formatCkbAmount
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.data.gateway.models.DaoOverview
import com.rjnr.pocketnode.data.gateway.models.DaoTab
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.ui.screens.dao.components.DaoDepositCard
import com.rjnr.pocketnode.ui.screens.dao.components.DepositBottomSheet
import com.rjnr.pocketnode.ui.theme.PendingAmber
import com.rjnr.pocketnode.ui.theme.TestnetOrange

private val DaoGreen = Color(0xFF1ED882)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DaoScreen(
    viewModel: DaoViewModel,
    onNavigateToPinVerify: () -> Unit = {},
    daoPinVerified: Boolean = false
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.runForegroundRecovery()
        }
    }
    val uiState by viewModel.uiState.collectAsState()
    val availableBalance by viewModel.availableBalance.collectAsState()
    val liveAvailableBalance by viewModel.liveAvailableBalance.collectAsState()
    val isBalanceLive by viewModel.isBalanceLive.collectAsState()
    val networkType by viewModel.networkType.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    // #524: the open deposit sheet and the withdraw / unlock confirmations
    // survive the re-auth lock and rotation. Targets are saved by out point
    // and read from the current active deposits in the state their action
    // needs, so a deposit that moved on (or was spent) closes its dialog.
    var showDepositSheet by rememberSaveable { mutableStateOf(false) }
    var showDeepRescanConfirm by remember { mutableStateOf(false) }
    var withdrawTargetKey by rememberSaveable { mutableStateOf<String?>(null) }
    var unlockTargetKey by rememberSaveable { mutableStateOf<String?>(null) }
    val withdrawTarget = resolveDaoTarget(uiState.activeDeposits, withdrawTargetKey, DaoCellStatus.DEPOSITED)
    val unlockTarget = resolveDaoTarget(uiState.activeDeposits, unlockTargetKey, DaoCellStatus.UNLOCKABLE)
    val context = LocalContext.current

    // Captured here so the non-@Composable LaunchedEffect callback below
    // can reference them (stringResource is @Composable-only).
    val daoAuthTitle = stringResource(R.string.dao_auth_biometric_title)
    val daoAuthSubtitle = stringResource(R.string.dao_auth_biometric_subtitle)
    val daoAuthNegative = stringResource(R.string.dao_auth_biometric_negative)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        // Initial-load fullscreen spinner (only on first ever load — subsequent
        // refreshes use the PullToRefresh indicator).
        if (uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        // Whole content lives inside PullToRefreshBox so the user can refresh
        // from anywhere on the screen (overview card, tabs, list, or the empty
        // state) without needing to navigate away and back. Single LazyColumn
        // hosts every section as an `item { ... }` — same pattern as HomeScreen.
        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = com.rjnr.pocketnode.ui.util.screenHorizontalPadding())
        ) {
            val deposits = when (uiState.selectedTab) {
                DaoTab.ACTIVE -> uiState.activeDeposits
                DaoTab.COMPLETED -> uiState.completedDeposits
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                item("overview") {
                    DaoOverviewCard(
                        overview = uiState.overview,
                        availableBalance = availableBalance,
                        networkType = networkType,
                        onDepositClick = { showDepositSheet = true }
                    )
                }

                item("tabs") {
                    DaoTabRow(
                        selectedTab = uiState.selectedTab,
                        activeCount = uiState.overview.activeCount,
                        completedCount = uiState.overview.completedCount,
                        onTabSelected = viewModel::selectTab
                    )
                }

                // #332: cached deposits that predate the sync window. The
                // light client can't see them, so status/compensation are
                // stale and they don't count toward live balance — offer the
                // deeper rescan instead of silently hiding them.
                if (uiState.outsideWindowCount > 0) {
                    item("outside-window-banner") {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer
                            )
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = pluralStringResource(R.plurals.dao_deposits_made_before_sync_window, uiState.outsideWindowCount, uiState.outsideWindowCount),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = stringResource(R.string.dao_shown_from_this_devices_records),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    Button(
                                        onClick = { showDeepRescanConfirm = true },
                                        enabled = !uiState.isDeepRescanning,
                                    ) {
                                        Text(if (uiState.isDeepRescanning) stringResource(R.string.dao_starting) else stringResource(R.string.dao_deep_rescan))
                                    }
                                }
                            }
                        }
                    }
                }

                // Pending action banner — only when an action is in flight.
                uiState.pendingAction?.let { action ->
                    item("pending-action") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = PendingAmber.copy(alpha = 0.1f)
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = PendingAmber
                                )
                                Text(
                                    text = daoPendingActionText(action),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = PendingAmber
                                )
                            }
                        }
                    }
                }

                if (deposits.isEmpty() && uiState.selectedTab == DaoTab.ACTIVE) {
                    item("empty-active") {
                        // fillParentMaxHeight gives the empty-state vertical
                        // breathing room AND keeps the LazyColumn scrollable so
                        // pull-to-refresh still detects the gesture.
                        Box(
                            modifier = Modifier.fillParentMaxHeight(0.85f),
                            contentAlignment = Alignment.Center
                        ) {
                            DaoEmptyState(onDepositClick = { showDepositSheet = true })
                        }
                    }
                } else if (deposits.isEmpty()) {
                    item("empty-completed") {
                        Box(
                            modifier = Modifier.fillParentMaxHeight(0.6f),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = stringResource(R.string.dao_no_completed_deposits),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.dao_fully_unlocked_deposits_are_consumed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 32.dp)
                                )
                            }
                        }
                    }
                } else {
                    items(deposits, key = { "${it.outPoint.txHash}:${it.outPoint.index}" }) { deposit ->
                        DaoDepositCard(
                            deposit = deposit,
                            onWithdraw = { withdrawTargetKey = deposit.daoTargetKey() },
                            onUnlock = { unlockTargetKey = deposit.daoTargetKey() },
                            actionEnabled = daoActionEnabled(deposit, uiState.pendingAction, uiState.checkingWithdrawal),
                            checkingWithdrawal = daoRecoveryTargets(uiState.checkingWithdrawal, deposit.outPoint),
                        )
                    }
                }
            }
        }
    }

    // #332 deep-rescan confirmation: rewinding the script means re-scanning
    // millions of block filters — hours on mainnet. Never trigger silently.
    if (showDeepRescanConfirm) {
        AlertDialog(
            onDismissRequest = { showDeepRescanConfirm = false },
            title = { Text(stringResource(R.string.dao_deep_rescan_for_older_deposits)) },
            text = {
                Text(
                    stringResource(R.string.dao_your_wallet_will_rescan_the)
                )
            },
            confirmButton = {
                Button(onClick = {
                    showDeepRescanConfirm = false
                    viewModel.deepRescanForOlderDeposits()
                }) { Text(stringResource(R.string.dao_start_rescan)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeepRescanConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    // Snackbar for errors
    uiState.error?.let { error ->
        LaunchedEffect(error) {
            snackbarHostState.showSnackbar(error.resolveString(context))
            viewModel.clearError()
        }
    }

    // Handle PIN auth result
    LaunchedEffect(daoPinVerified) {
        if (daoPinVerified) {
            viewModel.executeDeposit()
        }
    }

    // Handle auth requirement (biometric prompt or PIN navigation)
    LaunchedEffect(uiState.requiresAuth, uiState.authMethod) {
        if (!uiState.requiresAuth) return@LaunchedEffect
        when (uiState.authMethod) {
            AuthMethod.BIOMETRIC -> {
                val activity = context as? FragmentActivity ?: run {
                    viewModel.cancelAuth()
                    return@LaunchedEffect
                }
                val executor = ContextCompat.getMainExecutor(context)
                val prompt = BiometricPrompt(
                    activity, executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            viewModel.executeDeposit()
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                                viewModel.dismissAuthPrompt()
                                onNavigateToPinVerify()
                            } else {
                                viewModel.cancelAuth()
                            }
                        }
                    }
                )
                val promptInfo = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(daoAuthTitle)
                    .setSubtitle(daoAuthSubtitle)
                    .setNegativeButtonText(daoAuthNegative)
                    .build()
                prompt.authenticate(promptInfo)
            }
            AuthMethod.PIN -> {
                viewModel.dismissAuthPrompt()
                onNavigateToPinVerify()
            }
            null -> {}
        }
    }

    // Deposit bottom sheet
    if (showDepositSheet) {
        DepositBottomSheet(
            availableBalance = liveAvailableBalance,
            isBalanceLive = isBalanceLive,
            currentApc = uiState.overview.currentApc,
            onDeposit = { amount ->
                showDepositSheet = false
                // V2-aware: passing the host FragmentActivity lets the VM
                // drive a BiometricPrompt CryptoObject for V2 wallets when
                // signing the DAO deposit (#213 sub-PR 5). V1 wallets fall
                // through the same path with no extra prompt.
                val activity = context as? FragmentActivity
                if (activity != null) viewModel.depositWithActivity(activity, amount)
                else viewModel.deposit(amount)
            },
            onDismiss = { showDepositSheet = false }
        )
    }

    // Withdraw confirmation
    withdrawTarget?.let { deposit ->
        DaoWithdrawDialog(
            deposit = deposit,
            onConfirm = {
                val activity = context as? FragmentActivity
                if (activity != null) viewModel.withdrawWithActivity(activity, deposit)
                else viewModel.withdraw(deposit)
                withdrawTargetKey = null
            },
            onDismiss = { withdrawTargetKey = null },
        )
    }

    // Unlock confirmation
    unlockTarget?.let { deposit ->
        DaoUnlockDialog(
            deposit = deposit,
            onConfirm = {
                val activity = context as? FragmentActivity
                if (activity != null) viewModel.unlockWithActivity(activity, deposit)
                else viewModel.unlock(deposit)
                unlockTargetKey = null
            },
            onDismiss = { unlockTargetKey = null },
        )
    }
}

/** The in-flight banner's text; a deposit names its amount in the device locale. */
@Composable
internal fun daoPendingActionText(action: DaoAction): String = when (action) {
    is DaoAction.Depositing -> stringResource(R.string.dao_depositing_ckb, formatCkbAmount(action.amount, LocalAmountLocale.current))
    is DaoAction.Withdrawing -> stringResource(R.string.dao_withdrawing_from_dao)
    is DaoAction.Unlocking -> stringResource(R.string.dao_unlocking_dao_deposit)
}

/** Withdraw confirmation: the deposit and what it earned, in the device locale. */
@Composable
internal fun DaoWithdrawDialog(deposit: DaoDeposit, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dao_withdraw_title)) },
        text = {
            Column {
                Text(stringResource(R.string.dao_withdraw_deposit_amount, formatCkbBalanceNeverUp(deposit.capacity, LocalAmountLocale.current)))
                Text(stringResource(R.string.dao_withdraw_earned, formatCkbBalanceNeverUp(deposit.compensation, LocalAmountLocale.current)))
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.dao_your_funds_will_remain_locked),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(R.string.dao_withdraw_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dao_withdraw_cancel))
            }
        }
    )
}

/** Unlock confirmation: deposit, compensation and total received, in the device locale. */
@Composable
internal fun DaoUnlockDialog(deposit: DaoDeposit, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val totalReceived = deposit.capacity + deposit.compensation
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dao_unlock_title)) },
        text = {
            Column {
                Text(stringResource(R.string.dao_withdraw_deposit_amount, formatCkbBalanceNeverUp(deposit.capacity, LocalAmountLocale.current)))
                Text(stringResource(R.string.dao_unlock_compensation, formatCkbBalanceNeverUp(deposit.compensation, LocalAmountLocale.current)))
                Text(stringResource(R.string.dao_unlock_total, formatCkbBalanceNeverUp(totalReceived, LocalAmountLocale.current)))
                Text(stringResource(R.string.dao_unlock_fee))
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(R.string.dao_unlock_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dao_unlock_cancel))
            }
        }
    )
}

@Composable
internal fun DaoOverviewCard(
    overview: DaoOverview,
    availableBalance: Long,
    networkType: NetworkType,
    onDepositClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier.padding(20.dp)
        ) {
            Text(
                text = stringResource(R.string.dao_nervos_dao),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = stringResource(R.string.common_ckb_amount, formatCkbBalanceNeverUp(overview.totalLocked, LocalAmountLocale.current)),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = stringResource(R.string.common_ckb_amount_gain, formatCkbBalanceNeverUp(overview.totalCompensation, LocalAmountLocale.current)),
                style = MaterialTheme.typography.bodyMedium,
                color = DaoGreen
            )

            Spacer(modifier = Modifier.height(4.dp))

            com.rjnr.pocketnode.ui.screens.dao.components.ApcLabel(
                apc = overview.currentApc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(8.dp))

            HorizontalDivider(
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.dao_available_balance),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.common_ckb_amount, formatCkbBalanceNeverUp(availableBalance, LocalAmountLocale.current)),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Text(
                text = if (networkType == NetworkType.TESTNET) stringResource(R.string.dao_testnet) else stringResource(R.string.dao_mainnet),
                style = MaterialTheme.typography.labelSmall,
                color = if (networkType == NetworkType.TESTNET) TestnetOrange
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = onDepositClick,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(stringResource(R.string.dao_deposit_cta))
            }
        }
    }
}

@Composable
private fun DaoTabRow(
    selectedTab: DaoTab,
    activeCount: Int,
    completedCount: Int,
    onTabSelected: (DaoTab) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp)
        ) {
            val tabs = listOf(
                DaoTab.ACTIVE to stringResource(R.string.dao_active, activeCount),
                DaoTab.COMPLETED to stringResource(R.string.dao_completed, completedCount)
            )
            tabs.forEach { (tab, label) ->
                val isSelected = selectedTab == tab
                Surface(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.surface
                            else Color.Transparent,
                    onClick = { onTabSelected(tab) }
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(vertical = 8.dp),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isSelected) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun DaoEmptyState(onDepositClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.dao_earn_rewards_with_nervos_dao),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = stringResource(R.string.dao_deposit_ckb_to_earn_25),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(24.dp))

        Button(
            onClick = onDepositClick,
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(stringResource(R.string.dao_make_first_deposit))
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.dao_not_seeing_expected_deposits_try),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}

/** Saved identity of a deposit for the withdraw / unlock dialogs (#524). */
internal fun DaoDeposit.daoTargetKey(): String = "${outPoint.txHash}:${outPoint.index}"

/**
 * The deposit a saved withdraw or unlock dialog refers to, or null when it
 * is no longer among [activeDeposits] in [status] (the only state its
 * action applies to): withdraw needs DEPOSITED, unlock needs UNLOCKABLE.
 */
internal fun resolveDaoTarget(
    activeDeposits: List<DaoDeposit>,
    key: String?,
    status: DaoCellStatus,
): DaoDeposit? = key?.let { k ->
    activeDeposits.firstOrNull { it.status == status && it.daoTargetKey() == k }
}

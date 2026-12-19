package com.rjnr.pocketnode.ui.screens.home

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentActivity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.composables.icons.lucide.CircleHelp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Info
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.X
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.formatCkbBalance
import com.rjnr.pocketnode.core.format.formatCkbTrimmed
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import com.rjnr.pocketnode.ui.util.localizedName
import com.composables.icons.lucide.ChevronDown
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.ui.components.SecurityBanner
import com.rjnr.pocketnode.ui.components.SecurityBannerState
import com.rjnr.pocketnode.ui.components.BgSyncStaleBanner
import com.rjnr.pocketnode.ui.components.EventNotificationsCard
import com.rjnr.pocketnode.ui.components.FoundFundsCard
import com.rjnr.pocketnode.ui.components.GapLimitBanner
import com.rjnr.pocketnode.ui.components.SyncStallBanner
import com.rjnr.pocketnode.ui.components.UpgradeRescanBanner
import com.rjnr.pocketnode.ui.components.SyncOptionsSheet
import com.rjnr.pocketnode.ui.components.UpdateDialog
import com.rjnr.pocketnode.ui.components.AccountSelectorSheet
import com.rjnr.pocketnode.ui.components.WalletAvatar
import androidx.compose.material3.rememberModalBottomSheetState
import com.rjnr.pocketnode.ui.education.EducationSheet
import com.rjnr.pocketnode.ui.education.EducationTopic
import com.rjnr.pocketnode.ui.education.TransactionStatusExplainer
import com.rjnr.pocketnode.ui.transaction.BroadcastInfo
import com.rjnr.pocketnode.ui.transaction.TransactionStatusChip
import com.rjnr.pocketnode.ui.transaction.TransactionStatusUi
import com.rjnr.pocketnode.ui.transaction.TxDisplayState
import com.rjnr.pocketnode.ui.transaction.elapsedText
import com.rjnr.pocketnode.ui.transaction.rememberTickingNow
import com.rjnr.pocketnode.ui.education.coachmark.CoachmarkRegistry
import com.rjnr.pocketnode.ui.education.coachmark.LocalCoachmarkRegistry
import com.rjnr.pocketnode.ui.education.coachmark.SyncCoachmark
import com.rjnr.pocketnode.ui.education.coachmark.coachmarkAnchor
import com.rjnr.pocketnode.ui.education.coachmark.rememberCoachmarkRegistry
import com.rjnr.pocketnode.ui.theme.CkbWalletTheme
import com.rjnr.pocketnode.ui.theme.ErrorRed
import com.rjnr.pocketnode.ui.theme.SuccessGreen
import com.rjnr.pocketnode.ui.theme.TestnetOrange
import com.rjnr.pocketnode.ui.theme.TestnetOrangeDark
import com.rjnr.pocketnode.util.formatBlockTimestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateToSend: (recipient: String?, amountShannons: Long?) -> Unit = { _, _ -> },
    onNavigateToReceive: () -> Unit = {},
    onNavigateToBackup: () -> Unit = {},
    onNavigateToDao: () -> Unit = {},
    onNavigateToActivity: () -> Unit = {},
    onNavigateToWalletManager: () -> Unit = {},
    onNavigateToSecurityChecklist: () -> Unit = {},
    onNavigateToFaq: (anchor: String?) -> Unit = {},
    onNavigateToNodeStatus: () -> Unit = {},
    onNavigateToSettings: () -> Unit = {},
    viewModel: HomeViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val txHashCopiedMessage = stringResource(R.string.home_transaction_hash_copied)
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    // #524: only the hash is saved (it survives the re-auth lock and
    // rotation); the record is read from the current list.
    var selectedTxHash by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedTransaction = selectedTxHash?.let { hash ->
        uiState.transactions.firstOrNull { it.txHash == hash }
    }
    var retryDialogTx by remember { mutableStateOf<TransactionRecord?>(null) }
    var showAccountSelector by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // The wallet notifications card's permission request lives here, not in the card, so the
    // answer is not lost if the card leaves the screen while the system dialog is up.
    val answerEventNotificationsCard: (Boolean) -> Unit = { granted ->
        if (!viewModel.onEventNotificationsCardTurnOn(granted)) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.event_notifications_denied))
            }
        }
    }
    val eventNotificationsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> answerEventNotificationsCard(granted) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current

    // Education sheet + coachmark scaffolding (#90).
    // Hoisted at root so both SyncOptionsSheet call sites and section
    // header `?` icons share the same state.
    val coachmarkRegistry: CoachmarkRegistry = rememberCoachmarkRegistry()
    var educationTopic by rememberSaveable { mutableStateOf<EducationTopic?>(null) }
    var resumeSyncSheet by rememberSaveable { mutableStateOf(false) }
    var resumePostImportSheet by rememberSaveable { mutableStateOf(false) }


    // Refresh security state (PIN, backup) when returning from setup screens.
    // Also refresh CKB/USD price on foreground if it's stale (#117 deferred —
    // periodic ticker keeps it fresh while the app stays open; this covers
    // long backgrounds where the ticker was paused / process slept).
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.refreshSecurityState()
                viewModel.refreshPriceIfStale()
                viewModel.refreshEventNotificationsCard()
                // If we sent the user to Android settings to grant install
                // permission, resume the download automatically when they
                // come back instead of making them re-tap Update.
                viewModel.retryPendingUpdateIfPermissionGranted()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val tipBlockNumberLong = uiState.tipBlockNumber.toLongOrNull() ?: 0L

    // "Don't know your block height?" helper — opens the user's address page
    // on the CKB explorer so non-technical users can scroll to their first
    // transaction and read the block number off (#85).
    //
    // Uses an in-process WebView bottom sheet (#139) rather than Custom Tabs:
    // this flow is round-trip critical (the user needs to come back with a
    // specific block number in hand), and an OEM memory manager killing a
    // Custom Tab mid-read forces a full restart. Tx-detail explorer links
    // elsewhere in the app remain on Custom Tabs because they are fire-and-
    // forget. Off-host nav inside the sheet escapes to Custom Tabs.
    var explorerLookupUrl by remember { mutableStateOf<String?>(null) }
    val onLookupBlockHeight: (() -> Unit)? = uiState.address.takeIf { it.isNotBlank() }?.let { addr ->
        {
            explorerLookupUrl = buildExplorerAddressUrl(addr, uiState.currentNetwork)
        }
    }

    explorerLookupUrl?.let { url ->
        com.rjnr.pocketnode.ui.components.ExplorerWebViewSheet(
            url = url,
            onDismiss = { explorerLookupUrl = null },
        )
    }

    // Sync options sheet (settings path)
    if (uiState.showSyncOptionsDialog) {
        SyncOptionsSheet(
            currentMode = uiState.currentSyncMode,
            onDismiss = { viewModel.hideSyncOptions() },
            onSelectMode = { mode, customBlock ->
                viewModel.hideSyncOptions()
                viewModel.changeSyncMode(mode, customBlock)
            },
            onTopicHelp = { topic ->
                viewModel.hideSyncOptions()
                resumeSyncSheet = true
                educationTopic = topic
            },
            savedCustomBlockHeight = uiState.savedCustomBlockHeight,
            tipBlockNumber = tipBlockNumberLong,
            onLookupAddressOnExplorer = onLookupBlockHeight
        )
    }

    // Post-import sync mode sheet (mainnet only)
    if (uiState.showPostImportSyncDialog) {
        SyncOptionsSheet(
            currentMode = SyncMode.RECENT,
            title = stringResource(R.string.home_post_import_sync_title),
            description = stringResource(R.string.home_post_import_sync_description),
            availableModes = listOf(SyncMode.RECENT, SyncMode.CUSTOM),
            onDismiss = { viewModel.hidePostImportSyncDialog() },
            onSelectMode = { mode, customBlock ->
                viewModel.hidePostImportSyncDialog()
                // Apply UNCONDITIONALLY. The old `if (mode != RECENT)` assumed
                // RECENT was already active, but an import can register from
                // the tip first — picking RECENT was then silently dropped:
                // Settings kept the stale mode and the wallet never scanned
                // its history window (device-test 2026-07, also starved
                // sub-account discovery of coverage). changeSyncMode's
                // isSyncSettingApplied guard (#362) already makes a genuine
                // re-selection a safe no-op, so there is nothing to save here.
                viewModel.changeSyncMode(mode, customBlock)
            },
            onTopicHelp = { topic ->
                // Close-and-reopen via the post-import flag so dismissing the
                // education sheet brings the post-import picker back, not the
                // settings picker.
                viewModel.hidePostImportSyncDialog()
                resumePostImportSheet = true
                educationTopic = topic
            },
            tipBlockNumber = tipBlockNumberLong,
            onLookupAddressOnExplorer = onLookupBlockHeight
        )
    }

    // Network switch confirmation dialog
    val pendingSwitch = uiState.pendingNetworkSwitch
    if (uiState.showNetworkSwitchDialog && pendingSwitch != null) {
        val targetName = pendingSwitch.localizedName()
        AlertDialog(
            onDismissRequest = { viewModel.cancelNetworkSwitch() },
            title = { Text(stringResource(R.string.home_switch_network_title, targetName)) },
            text = {
                Text(
                    stringResource(R.string.home_the_app_will_close_and, targetName)
                )
            },
            confirmButton = {
                Button(onClick = { viewModel.confirmNetworkSwitch() }) {
                    Text(stringResource(R.string.home_switch_restart))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelNetworkSwitch() }) {
                    Text(stringResource(R.string.home_cancel))
                }
            }
        )
    }

    // Confirmation dialog announcing a new version. After the user taps
    // Update Now this closes, the download proceeds in the background, and
    // the persistent banner above the bottom navigation surfaces progress
    // and the install CTA.
    if (uiState.showUpdateDialog && uiState.updateInfo != null) {
        UpdateDialog(
            updateInfo = uiState.updateInfo!!,
            onUpdate = { viewModel.startUpdate() },
            onDismiss = { viewModel.dismissUpdate() },
        )
    }

    // Install-from-unknown-sources permission prompt. Previously the
    // ViewModel raised this flag with no UI bound to it, so users who
    // hadn't granted the permission tapped Update and got nothing.
    if (uiState.showInstallPermissionNeeded) {
        com.rjnr.pocketnode.ui.components.InstallPermissionDialog(
            onGrant = {
                viewModel.openInstallPermissionSettings { intent ->
                    context.startActivity(intent)
                }
            },
            onDismiss = { viewModel.dismissInstallPermission() },
        )
    }

    // Once, after the light client set an unreadable store aside: the
    // balance and history are rebuilt from scratch, so say why.
    val lightClientResetMessage = stringResource(R.string.home_light_client_reset)
    LaunchedEffect(uiState.lightClientReset) {
        if (uiState.lightClientReset) {
            snackbarHostState.showSnackbar(lightClientResetMessage, duration = SnackbarDuration.Long)
            viewModel.acknowledgeLightClientReset()
        }
    }

    LaunchedEffect(uiState.error) {
        uiState.error?.let { error ->
            val resolved = error.resolveString(context)
            snackbarHostState.showSnackbar(resolved)
            Log.e("HomeScreen", "Error: $resolved")
            viewModel.clearError()
        }
    }

    // Retry-failed-tx confirmation. Copy intentionally hedges: FAILED is a
    // heuristic (null × 3 + tip past +25), not proof the network rejected
    // the tx. See spec §6 cases a–d.
    retryDialogTx?.let { tx ->
        AlertDialog(
            onDismissRequest = { retryDialogTx = null },
            title = { Text(stringResource(R.string.home_retry_dialog_title)) },
            text = { Text(stringResource(R.string.home_retry_dialog_body)) },
            confirmButton = {
                TextButton(onClick = {
                    retryDialogTx = null
                    viewModel.retryFailedTransaction(tx.txHash)
                }) { Text(stringResource(R.string.home_retry)) }
            },
            dismissButton = {
                TextButton(onClick = { retryDialogTx = null }) { Text(stringResource(R.string.home_cancel)) }
            }
        )
    }

    // Transaction detail bottom sheet
    if (selectedTransaction != null) {
        TransactionDetailSheet(
            transaction = selectedTransaction!!,
            broadcast = uiState.broadcastStates[selectedTransaction!!.txHash],
            network = uiState.currentNetwork,
            onDismiss = { selectedTxHash = null },
            onCopyTxHash = { txHash ->
                haptic.performHapticFeedback(HapticFeedbackType.Confirm) // #304
                clipboardManager.setText(AnnotatedString(txHash))
                scope.launch {
                    snackbarHostState.showSnackbar(
                        message = txHashCopiedMessage,
                        duration = SnackbarDuration.Short
                    )
                }
            },
            onOpenExplorer = { url ->
                com.rjnr.pocketnode.ui.util.openInBrowser(context, url)
            },
            onRetry = { tx ->
                selectedTxHash = null
                retryDialogTx = tx
            }
        )
    }

    // Account selector bottom sheet
    if (showAccountSelector) {
        AccountSelectorSheet(
            sheetState = rememberModalBottomSheetState(),
            walletGroups = uiState.walletGroups,
            activeWalletId = uiState.wallets.find { it.isActive }?.walletId ?: "",
            onSelectAccount = { viewModel.switchWallet(it) },
            onManageWallets = onNavigateToWalletManager,
            onDismiss = { showAccountSelector = false },
            balances = uiState.walletBalanceShannons,
            network = uiState.currentNetwork
        )
    }

    CompositionLocalProvider(LocalCoachmarkRegistry provides coachmarkRegistry) {
    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {
                    val activeWallet = uiState.wallets.find { it.isActive }
                    Row(
                        modifier = Modifier
                            .padding(8.dp)
                            .clickable { showAccountSelector = true },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        WalletAvatar(
                            name = activeWallet?.name?.let { com.rjnr.pocketnode.ui.util.walletDisplayName(it) } ?: "P",
                            colorIndex = activeWallet?.colorIndex ?: 0,
                            size = 32.dp
                        )
                        Column {
                            Text(
                                text = stringResource(R.string.home_wallet_caption),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = activeWallet?.name?.let { com.rjnr.pocketnode.ui.util.walletDisplayName(it) } ?: stringResource(R.string.app_name),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Icon(
                            Lucide.ChevronDown,
                            contentDescription = stringResource(R.string.home_switch_cd),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                },
                actions = {
                    if (uiState.recovery.isRevalidating) {
                        Text(stringResource(R.string.home_history_revalidating), style = MaterialTheme.typography.labelSmall)
                    } else if (uiState.isSyncing) {
                        SyncingChip()
                    } else {
                        SyncedChip()
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        if (uiState.isSwitchingNetwork) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    CircularProgressIndicator()
                    Text(
                        stringResource(R.string.home_switching_network),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    CircularProgressIndicator()
                    Text(
                        stringResource(R.string.home_loading_wallet),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                HomeScreenUI(
                    uiState = uiState,
                    refresh = { viewModel.refresh() },
                    padding = padding,
                    onNavigateToBackup = onNavigateToBackup,
                    onNavigateToSend = onNavigateToSend,
                    onNavigateToReceive = onNavigateToReceive,
                    onNavigateToDao = onNavigateToDao,
                    onNavigateToActivity = onNavigateToActivity,
                    onNavigateToSecurityChecklist = onNavigateToSecurityChecklist,
                    onNavigateToNodeStatus = onNavigateToNodeStatus,
                    onNavigateToSettings = onNavigateToSettings,
                    onRequestNetworkSwitch = { viewModel.requestNetworkSwitch(it) },
                    dismissBackupReminder = { viewModel.dismissBackupReminder() },
                    onToggleBalanceVisibility = { viewModel.toggleBalanceVisibility() },
                    clipboardManager = clipboardManager,
                    snackbarHostState = snackbarHostState,
                    scope = scope,
                    selectedTransaction = { selectedTxHash = it.txHash },
                    onRetryFailed = { retryDialogTx = it },
                    onTopicHelp = { topic -> educationTopic = topic },
                    onSyncStallSwitchToRecent = { viewModel.switchToRecentSyncFromStall() },
                    onSyncStallDismiss = { viewModel.dismissSyncStallBanner() },
                    onBgSyncStaleEnable = { viewModel.enableBackgroundSyncFromPill() },
                    onBgSyncStaleDismiss = { viewModel.dismissBgSyncStalePill() },
                    onEventNotificationsTurnOn = {
                        val needsPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                context, Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        if (needsPermission) {
                            eventNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            answerEventNotificationsCard(true)
                        }
                    },
                    onEventNotificationsDismiss = { viewModel.dismissEventNotificationsCard() },
                    onGapLimitLearnMore = { onNavigateToFaq("imported_funds") },
                    onGapLimitDismiss = { viewModel.dismissGapLimitBanner() },
                    onGapLimitScanNow = { (context as? FragmentActivity)?.let { viewModel.runGapLimitScan(it) } },
                    onGapLimitSweep = { viewModel.requestGapLimitSweep() },
                    onUpgradeRescan = { viewModel.startUpgradeRescan() },
                    onUpgradeRescanDismiss = { viewModel.dismissUpgradeRescan() },
                )
                if (uiState.isSwitchingWallet) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = padding.calculateTopPadding()),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }

        // #382 Tier 3: sweep confirm — one transaction moving everything the
        // gap-limit scan found to this wallet's main address. Amount and the
        // exact fee come from the key-free preview.
        uiState.sweepPreview?.let { preview ->
            GapLimitSweepDialog(
                preview = preview,
                onConfirm = { (context as? FragmentActivity)?.let { viewModel.confirmGapLimitSweep(it) } },
                onDismiss = { viewModel.dismissGapLimitSweep() },
            )
        }

        // Coachmark overlay (above all content)
        SyncCoachmark(
            show = uiState.showSyncCoachmark,
            anchorKey = "sync_card",
            onDismiss = { viewModel.onCoachmarkDismissed() },
        )

        // Education sheet (overlay)
        educationTopic?.let { topic ->
            EducationSheet(
                topic = topic,
                onDismiss = {
                    val resumeSettings = resumeSyncSheet
                    val resumePostImport = resumePostImportSheet
                    educationTopic = null
                    resumeSyncSheet = false
                    resumePostImportSheet = false
                    when {
                        resumePostImport -> viewModel.showPostImportSyncDialog()
                        resumeSettings -> viewModel.showSyncOptions()
                    }
                },
                onOpenFaq = { anchor ->
                    educationTopic = null
                    resumeSyncSheet = false
                    resumePostImportSheet = false
                    onNavigateToFaq(anchor)
                },
            )
        }
    }
    }
}

@Composable
fun HomeScreenUI(
    uiState: HomeUiState,
    refresh: () -> Unit,
    padding: PaddingValues,
    onNavigateToBackup: () -> Unit,
    onNavigateToSend: (recipient: String?, amountShannons: Long?) -> Unit,
    onNavigateToReceive: () -> Unit,
    onNavigateToDao: () -> Unit = {},
    onNavigateToActivity: () -> Unit = {},
    onNavigateToSecurityChecklist: () -> Unit = {},
    onNavigateToNodeStatus: () -> Unit = {},
    onNavigateToSettings: () -> Unit = {},
    onRequestNetworkSwitch: (NetworkType) -> Unit = {},
    dismissBackupReminder: () -> Unit,
    onToggleBalanceVisibility: () -> Unit,
    clipboardManager: androidx.compose.ui.platform.ClipboardManager,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
    selectedTransaction: (tx: TransactionRecord) -> Unit,
    onRetryFailed: (tx: TransactionRecord) -> Unit = {},
    onTopicHelp: (EducationTopic) -> Unit = {},
    onSyncStallSwitchToRecent: () -> Unit = {},
    onSyncStallDismiss: () -> Unit = {},
    onBgSyncStaleEnable: () -> Unit = {},
    onBgSyncStaleDismiss: () -> Unit = {},
    onEventNotificationsTurnOn: () -> Unit = {},
    onEventNotificationsDismiss: () -> Unit = {},
    onGapLimitLearnMore: () -> Unit = {},
    onGapLimitDismiss: () -> Unit = {},
    onGapLimitScanNow: () -> Unit = {},
    onGapLimitSweep: () -> Unit = {},
    onUpgradeRescan: () -> Unit = {},
    onUpgradeRescanDismiss: () -> Unit = {},
) {
    val homeContentHaptic = LocalHapticFeedback.current
    val addressCopiedMessage = stringResource(R.string.home_address_copied_to_clipboard)

    // "Pending · 2 min" has to age on screen. Ticks only while something is
    // actually in flight; reads the device clock only, no queries or JNI (#432).
    val hasInFlight = uiState.broadcastStates.values.any {
        it.state == "BROADCASTING" || it.state == "BROADCAST"
    }
    val nowMillis by rememberTickingNow(enabled = hasInFlight)

    PullToRefreshBox(
        isRefreshing = uiState.isRefreshing,
        onRefresh = { refresh() },
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
    )
    {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = com.rjnr.pocketnode.ui.util.screenHorizontalPadding(), vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Security Banner (PIN/biometrics + backup status)
            item {
                SecurityBanner(
                    state = SecurityBannerState(
                        hasPinOrBiometrics = uiState.hasPinOrBiometrics,
                        hasMnemonicBackup = uiState.hasMnemonicBackup
                    ),
                    onActionClick = onNavigateToSecurityChecklist
                )
            }

            // Mnemonic Backup Reminder
            if (uiState.showBackupReminder) {
                item {
                    BackupReminderBanner(
                        onDismiss = { dismissBackupReminder() },
                        onBackup = onNavigateToBackup
                    )
                }
            }

            item {
                NetworkBadge(
                    network = uiState.currentNetwork,
                    // #405: switch inline from the chip. Tapping it targets the
                    // other network and opens the existing restart-confirm dialog
                    // in place, instead of deep-linking to Settings.
                    onClick = {
                        onRequestNetworkSwitch(
                            if (uiState.currentNetwork == NetworkType.MAINNET) NetworkType.TESTNET
                            else NetworkType.MAINNET
                        )
                    },
                )
                Spacer(Modifier.width(4.dp))
            }

            // Balance Hero Card
            item {
                WalletBalanceCard(
                    balanceShannons = uiState.balanceShannons,
                    hasBalance = uiState.hasBalance,
                    balanceUnavailable = uiState.balanceReadFailed,
                    isBalanceUpdating = uiState.hasBalance && !uiState.isBalanceLive,
                    fiatCents = uiState.fiatCents,
                    isFiatEnabled = uiState.isFiatShown,
                    address = uiState.address,
                    peerCount = uiState.peerCount,
                    isBalanceHidden = uiState.isBalanceHidden,
                    onToggleVisibility = onToggleBalanceVisibility,
                    onPeersClick = onNavigateToNodeStatus,
                    onCopyAddress = {
                        homeContentHaptic.performHapticFeedback(HapticFeedbackType.Confirm) // #304
                        clipboardManager.setText(AnnotatedString(uiState.address))
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                message = addressCopiedMessage,
                                duration = SnackbarDuration.Short
                            )
                        }
                    }
                )
            }

            if (uiState.showRecoveryPanel) {
                item {
                    com.rjnr.pocketnode.ui.components.HistoryRecoveryPanel(uiState.recovery)
                }
            }

            // Sync-stall warning banner (#150): syncedToBlock has not advanced
            // for >= 5 min. Offers one-tap switch to RECENT or dismiss.
            if (uiState.showSyncStallBanner) {
                item {
                    SyncStallBanner(
                        minutesStalled = uiState.syncStallMinutes,
                        onSwitchToRecent = onSyncStallSwitchToRecent,
                        onDismiss = onSyncStallDismiss,
                    )
                }
            }

            // 1.8.7.1: older history the 1.8.6 -> 1.8.7 upgrade left out of
            // this wallet's scan range. Scan looks up their blocks, then resyncs.
            if (uiState.showUpgradeRescanBanner) {
                item {
                    UpgradeRescanBanner(
                        lookingUp = uiState.upgradeRescanLookingUp,
                        onScan = onUpgradeRescan,
                        onDismiss = onUpgradeRescanDismiss,
                    )
                }
            }

            // #382: change from this seed left to addresses we never derived
            // (seed also used in Neuron/standard BIP44 wallets). Calm notice
            // with the Tier 2 deep-scan action; switches to the found-funds
            // card once the scan resolves FOUND.
            if (uiState.foundFundsAddressCount > 0) {
                item {
                    FoundFundsCard(
                        foundShannons = uiState.foundFundsShannons,
                        addressCount = uiState.foundFundsAddressCount,
                        onLearnMore = onGapLimitLearnMore,
                        onSweep = onGapLimitSweep,
                        sweepInProgress = uiState.sweepInProgress,
                    )
                }
            } else if (uiState.showGapLimitBanner) {
                item {
                    GapLimitBanner(
                        onLearnMore = onGapLimitLearnMore,
                        onDismiss = onGapLimitDismiss,
                        onScanNow = if (uiState.gapLimitScanAvailable) onGapLimitScanNow else null,
                        scanning = uiState.gapLimitScanning,
                    )
                }
            }

            // #286 staleness banner: wallet went >1h without observed sync
            // while the app was closed. Latched at app open in HomeViewModel.
            if (uiState.showBgSyncStalePill) {
                item {
                    BgSyncStaleBanner(
                        bgSyncEnabled = uiState.bgSyncEnabledAtOpen,
                        onEnable = onBgSyncStaleEnable,
                        onDismiss = onBgSyncStaleDismiss,
                    )
                }
            }

            // One-time wallet notifications offer; yields to the cards above.
            if (uiState.showEventNotificationsCard) {
                item {
                    EventNotificationsCard(
                        onTurnOn = onEventNotificationsTurnOn,
                        onDismiss = onEventNotificationsDismiss,
                    )
                }
            }

            // Sync warning banner
            if (uiState.isSyncing) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Lucide.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                stringResource(R.string.home_finish_syncing_before_making_transactions),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }

            // Quick Actions Row
            item {
                ActionRow(
                    onSend = { onNavigateToSend(null, null) },
                    onReceive = onNavigateToReceive,
                    onStake = onNavigateToDao
                )
            }

            // Sync Progress Bar — only when actively syncing
            if (uiState.isSyncing) {
                item {
                    SyncProgressBar(
                        syncProgress = uiState.syncProgress,
                        isSyncing = uiState.isSyncing,
                        syncedToBlock = uiState.syncedToBlock,
                        tipBlockNumber = uiState.tipBlockNumber,
                        onHelp = { onTopicHelp(EducationTopic.Sync) },
                        modifier = Modifier.coachmarkAnchor("sync_card"),
                    )
                }
            }

            // Transactions Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.home_activity_section_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        IconButton(
                            onClick = { onTopicHelp(EducationTopic.Activity) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Lucide.CircleHelp,
                                contentDescription = stringResource(R.string.common_help_cd),
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    TextButton(onClick = onNavigateToActivity) {
                        Text(
                            text = stringResource(R.string.home_see_all),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Transaction List (last 5)
            if (uiState.transactions.isEmpty()) {
                item {
                    EmptyTransactionState(hasRetainedHistory = uiState.recovery.isVisible)
                }
            } else {
                items(
                    items = uiState.transactions.take(5),
                    key = { it.txHash }
                ) { tx ->
                    TransactionItems(
                        transaction = tx,
                        onClick = { selectedTransaction(tx) },
                        onRetry = if (tx.status == "FAILED" && tx.canRetry()) {
                            { onRetryFailed(tx) }
                        } else null,
                        broadcast = uiState.broadcastStates[tx.txHash],
                        nowMillis = nowMillis,
                    )
                }
            }
        }
    }
}

/**
 * #382 Tier 3 sweep confirm: the net amount (found minus fee) and the exact fee,
 * both in the device locale. Internal so the amount goldens can render it.
 */
@Composable
internal fun GapLimitSweepDialog(
    preview: com.rjnr.pocketnode.data.wallet.GapLimitSweepPreview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val amountLocale = LocalAmountLocale.current
    val netCkb = formatCkbBalance(preview.totalShannons - preview.feeShannons, amountLocale)
    val feeCkb = formatCkbTrimmed(preview.feeShannons, amountLocale)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sweep_dialog_title)) },
        text = {
            Text(
                stringResource(
                    R.string.sweep_dialog_body,
                    netCkb, preview.addressCount, feeCkb,
                )
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.sweep_dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
private fun BackupReminderBanner(
    onDismiss: () -> Unit,
    onBackup: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        ),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Lucide.TriangleAlert,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.home_back_up_your_wallet),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                    Icon(
                        imageVector = Lucide.X,
                        contentDescription = stringResource(R.string.home_dismiss_cd),
                        tint = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.6f)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.home_your_recovery_phrase_hasnt_been),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onBackup,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                modifier = Modifier.align(Alignment.End)
            ) {
                Text(stringResource(R.string.home_backup_now))
            }
        }
    }
}

@Composable
private fun SyncProgressBar(
    syncProgress: Double,
    isSyncing: Boolean,
    syncedToBlock: String?,
    tipBlockNumber: String,
    onHelp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.home_sync_section_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onHelp, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Lucide.CircleHelp,
                    contentDescription = stringResource(R.string.common_help_cd),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        LinearProgressIndicator(
            progress = { syncProgress.toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant
        )
        if (isSyncing) {
            val current = syncedToBlock?.takeIf { it.isNotBlank() }
                ?.toLongOrNull()?.let { formatBlockNumber(it) } ?: "—"
            val tip = tipBlockNumber.takeIf { it.isNotBlank() }
                ?.toLongOrNull()?.let { formatBlockNumber(it) } ?: "—"
            Text(
                text = catchingUpAnnotated(current = current, tip = tip),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = stringResource(R.string.home_sync_status_up_to_date),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Build an AnnotatedString of the form
 * "Catching up from <bold>current</bold> to <bold>tip</bold>"
 * by splitting the localized template on the two `%s` placeholders.
 */
@Composable
private fun catchingUpAnnotated(current: String, tip: String): AnnotatedString {
    val template = stringResource(R.string.home_sync_status_catching_up_from_to)
    return buildAnnotatedString {
        // Locate the two placeholders in the template so we can replace them
        // with bold spans without losing the surrounding localized prose.
        val firstIdx = template.indexOf("%1\$s")
        val secondIdx = template.indexOf("%2\$s")
        if (firstIdx < 0 || secondIdx < 0 || secondIdx <= firstIdx) {
            // Defensive fallback: bold both values appended to a plain prefix.
            append(template.replace("%1\$s", current).replace("%2\$s", tip))
            return@buildAnnotatedString
        }
        append(template.substring(0, firstIdx))
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(current) }
        append(template.substring(firstIdx + 4, secondIdx))
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(tip) }
        append(template.substring(secondIdx + 4))
    }
}

/** Format a block height with thousands separators, e.g. 18,300,000. */
private fun formatBlockNumber(n: Long): String =
    java.text.NumberFormat.getInstance(java.util.Locale.US).format(n)

@Composable
private fun SyncingChip() {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(10.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.primary
            )
            // Plain-language status — no block height (#90).
            // Power users can find block height on Node Status.
            Text(
                text = stringResource(R.string.home_sync_chip_syncing),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun SyncedChip() {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
        modifier = Modifier.padding(vertical = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.home_synced),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun EmptyTransactionState(hasRetainedHistory: Boolean = false) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Lucide.FileText,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = if (hasRetainedHistory) stringResource(R.string.home_no_verified_activity) else stringResource(R.string.home_no_transactions_yet),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (hasRetainedHistory) stringResource(R.string.home_retained_history_listed) else stringResource(R.string.home_your_transaction_history_will_appear),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                textAlign = TextAlign.Center
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransactionDetailSheet(
    transaction: TransactionRecord,
    network: NetworkType,
    onDismiss: () -> Unit,
    onCopyTxHash: (String) -> Unit,
    onOpenExplorer: (String) -> Unit,
    onRetry: ((TransactionRecord) -> Unit)? = null,
    broadcast: BroadcastInfo? = null,
) {
    val isIncoming = transaction.isIncoming()
    val isOutgoing = transaction.isOutgoing()
    val isSelfTransfer = transaction.isSelfTransfer()
    val explorerUrl = buildExplorerUrl(transaction.txHash, network)
    val displayState = TransactionStatusUi.displayState(
        status = transaction.status,
        confirmations = transaction.confirmations,
        broadcast = broadcast,
    )
    val sinceMillis = TransactionStatusUi.pendingSince(transaction.timestamp, broadcast)
    // The sheet is a single transaction, so the ticker runs only while that one
    // is in flight.
    val nowMillis by rememberTickingNow(
        enabled = TransactionStatusUi.showsElapsed(displayState)
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = com.rjnr.pocketnode.ui.util.centredContentMaxWidth())
                .align(Alignment.CenterHorizontally)
                .padding(24.dp)
                .padding(bottom = 32.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.home_transaction_details),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )

                // Status badge — Confirmed / Broadcasting / Pending / Failed,
                // with elapsed time while in flight (#115, #432)
                TransactionStatusChip(
                    state = displayState,
                    sinceMillis = sinceMillis,
                    nowMillis = nowMillis,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // What this state means and what happens next (#432).
            TransactionStatusExplainer(state = displayState, broadcast = broadcast)

            Spacer(modifier = Modifier.height(20.dp))

            // Amount card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = when {
                            isIncoming -> stringResource(R.string.home_received)
                            isSelfTransfer -> stringResource(R.string.home_self_transfer)
                            isOutgoing -> stringResource(R.string.home_sent)
                            else -> stringResource(R.string.send_review_amount)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = transaction.formattedAmount(LocalAmountLocale.current),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            isIncoming -> SuccessGreen
                            isOutgoing -> ErrorRed
                            // isSelfTransfer falls through here: onSurface,
                            // the same neutral tone the Home card icon uses.
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // TX Hash row with copy + explorer
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_tx_hash),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = transaction.shortTxHash(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                IconButton(
                    onClick = { onCopyTxHash(transaction.txHash) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Lucide.Copy,
                        contentDescription = stringResource(R.string.home_copy_tx_cd),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = { onOpenExplorer(explorerUrl) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Lucide.ExternalLink,
                        contentDescription = stringResource(R.string.home_explorer_cd),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // An in-flight tx is in no block yet, so say that rather than
            // rendering an empty value or a bare dash.
            val inFlight = TransactionStatusUi.showsElapsed(displayState)

            DetailRow(
                label = stringResource(R.string.home_block_number),
                value = if (inFlight) {
                    stringResource(R.string.tx_detail_not_in_block)
                } else {
                    transaction.blockNumber.removePrefix("0x").toLongOrNull(16)?.toString()
                        ?: transaction.blockNumber
                }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            DetailRow(
                label = if (inFlight) stringResource(R.string.tx_detail_submitted) else stringResource(R.string.home_time),
                value = if (inFlight) {
                    elapsedText(sinceMillis, nowMillis)
                } else {
                    formatBlockTimestamp(transaction.blockTimestampHex)
                }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            DetailRow(
                label = stringResource(R.string.home_confirmations),
                value = "${transaction.confirmations}"
            )

            // Network fee (#497). Shown for everything we can originate;
            // hidden for a plain receive, where the sender paid it. "Pending"
            // when the fee is not resolvable yet — never a silent 0, which no
            // real transaction pays.
            if (transaction.paysNetworkFee()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                DetailRow(
                    label = stringResource(R.string.send_review_fee),
                    value = transaction.formattedFee(LocalAmountLocale.current) ?: stringResource(R.string.tx_status_pending)
                )
            }

            val displayBlockHash = transaction.blockHash
                .takeIf { it.isNotBlank() && it != "0x0" }
                ?.let { "${it.take(10)}...${it.takeLast(8)}" }
            if (displayBlockHash != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                DetailRow(
                    label = stringResource(R.string.home_block_hash),
                    value = displayBlockHash,
                    isMonospace = true
                )
            }

            // Retry CTA, for any FAILED row this wallet originated (plain
            // sends and self-transfers/sweeps, canRetry(); #538 review: a
            // self-transfer or gap-limit sweep is broadcast by this device
            // too, just to one of its own scripts, so it must not lose Retry
            // just because it isn't isOutgoing()). Retry re-broadcasts the
            // original signed bytes (#316), so it's safe regardless of tx
            // type; DAO rows are still excluded, canRetry() does not cover them.
            if (displayState == TxDisplayState.FAILED && transaction.canRetry() && onRetry != null) {
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = { onRetry(transaction) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.home_retry_transaction))
                }
            }
        }
    }
}

@Composable
private fun DetailRow(
    label: String,
    value: String,
    isMonospace: Boolean = false,
    showCopy: Boolean = false,
    onCopy: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.35f)
        )

        Row(
            modifier = Modifier.weight(0.65f),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = if (isMonospace) FontFamily.Monospace else FontFamily.Default,
                textAlign = TextAlign.End,
                maxLines = if (isMonospace) 2 else 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )

            if (showCopy && onCopy != null) {
                Spacer(modifier = Modifier.width(8.dp))
                IconButton(
                    onClick = onCopy,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Lucide.Copy,
                        contentDescription = stringResource(R.string.home_copy_cd),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun NetworkBadge(network: NetworkType, onClick: (() -> Unit)? = null) {
    val isTestnet = network == NetworkType.TESTNET
    val backgroundColor = if (isTestnet) TestnetOrange else MaterialTheme.colorScheme.primary
    val textColor = if (isTestnet) Color.White else MaterialTheme.colorScheme.onPrimary
    val dotColor =
        if (isTestnet) TestnetOrangeDark else SuccessGreen

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = backgroundColor,
        // #353/#405: the chip looked tappable but wasn't, then deep-linked to
        // Settings. It now switches the network inline — tapping it targets the
        // other network and raises the restart-confirm dialog in place.
        modifier = Modifier
            .padding(8.dp)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(dotColor, CircleShape)
            )
            Text(
                text = stringResource(R.string.common_ckb_network, network.localizedName()),
                style = MaterialTheme.typography.labelSmall,
                color = textColor
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenUIPreview() {
    CkbWalletTheme {
        HomeScreenUI(
            uiState = HomeUiState(
                balanceShannons = 123_456_000_000L,
                fiatCents = 1_234L,
                address = "ckt1qzda0cr08m85hc8jve3z9rcr97760lg6xl6llx",
                peerCount = 8,
                transactions = listOf(
                    TransactionRecord(
                        txHash = "0x1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef",
                        blockNumber = "0x123456",
                        blockHash = "0xabcdef1234567890abcdef1234567890abcdef1234567890abcdef12345678",
                        timestamp = System.currentTimeMillis() - 3600000,
                        balanceChange = "0x3b9aca00", // 10 CKB in shannons (0x3b9aca00 = 1000000000)
                        direction = "in",
                        fee = "0x2710",
                        confirmations = 12,
                        blockTimestampHex = "0x18c8d0a7a00"
                    ),
                    TransactionRecord(
                        txHash = "0xabcdef1234567890abcdef1234567890abcdef1234567890abcdef12345678",
                        blockNumber = "0x123457",
                        blockHash = "0x1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef",
                        timestamp = System.currentTimeMillis() - 7200000,
                        balanceChange = "0x1dcd6500", // 5 CKB in shannons
                        direction = "out",
                        fee = "0x2710",
                        confirmations = 5,
                        blockTimestampHex = "0x18c8d0a7a00"
                    )
                ),
                showBackupReminder = true
            ),
            refresh = {},
            padding = PaddingValues(0.dp),
            onNavigateToBackup = {},
            onNavigateToSend = { _, _ -> },
            onNavigateToReceive = {},
            dismissBackupReminder = {},
            onToggleBalanceVisibility = {},
            clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current,
            snackbarHostState = remember { SnackbarHostState() },
            scope = rememberCoroutineScope(),
            selectedTransaction = {}
        )
    }
}

private fun buildExplorerUrl(txHash: String, network: NetworkType): String {
    val base = when (network) {
        NetworkType.MAINNET -> "https://explorer.nervos.org/transaction"
        NetworkType.TESTNET -> "https://testnet.explorer.nervos.org/transaction"
    }
    return "$base/$txHash"
}

/**
 * Address page URL on the public CKB explorer (#85). Used by
 * SyncOptionsDialog's "Don't know your block height?" helper so non-technical
 * users can scroll to their first transaction and read the block number off.
 */
internal fun buildExplorerAddressUrl(address: String, network: NetworkType): String {
    val base = when (network) {
        NetworkType.MAINNET -> "https://explorer.nervos.org/address"
        NetworkType.TESTNET -> "https://testnet.explorer.nervos.org/address"
    }
    return "$base/$address"
}

@Preview(showBackground = true)
@Composable
private fun TransactionItemPreview() {
    CkbWalletTheme {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val sampleTxIn = TransactionRecord(
                txHash = "0x1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef",
                blockNumber = "0x123456",
                blockHash = "0xabcdef1234567890abcdef1234567890abcdef1234567890abcdef12345678",
                timestamp = System.currentTimeMillis() - 3600000,
                balanceChange = "0x3b9aca00", // 10 CKB in shannons (0x3b9aca00 = 1000000000)
                direction = "in",
                fee = "0x2710",
                confirmations = 12,
                blockTimestampHex = "0x18c8d0a7a00"
            )
            val sampleTxOut = TransactionRecord(
                txHash = "0xabcdef1234567890abcdef1234567890abcdef1234567890abcdef12345678",
                blockNumber = "0x123457",
                blockHash = "0x1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef",
                timestamp = System.currentTimeMillis() - 7200000,
                balanceChange = "0x1dcd6500", // 5 CKB in shannons
                direction = "out",
                fee = "0x2710",
                confirmations = 0,
                blockTimestampHex = "0x18c8d0a7a00"
            )

            TransactionItems(
                transaction = sampleTxIn,
                onClick = {}
            )
            TransactionItems(
                transaction = sampleTxOut,
                onClick = {}
            )
        }
    }
}

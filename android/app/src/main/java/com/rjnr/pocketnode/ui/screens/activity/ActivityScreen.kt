package com.rjnr.pocketnode.ui.screens.activity

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import com.composables.icons.lucide.*
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.ui.education.TransactionStatusExplainer
import com.rjnr.pocketnode.ui.theme.ErrorRed
import com.rjnr.pocketnode.ui.theme.PendingAmber
import com.rjnr.pocketnode.ui.theme.SuccessGreen
import com.rjnr.pocketnode.ui.transaction.BroadcastInfo
import com.rjnr.pocketnode.ui.transaction.TransactionStatusChip
import com.rjnr.pocketnode.ui.transaction.TransactionStatusUi
import com.rjnr.pocketnode.ui.transaction.TxDisplayState
import com.rjnr.pocketnode.ui.transaction.elapsedText
import com.rjnr.pocketnode.ui.transaction.rememberTickingNow
import com.rjnr.pocketnode.ui.transaction.statusColors
import com.rjnr.pocketnode.util.formatBlockTimestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val AmberPending = PendingAmber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(
    onNavigateToSend: (recipient: String?, amountShannons: Long?) -> Unit = { _, _ -> },
    viewModel: ActivityViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val recovery by viewModel.recovery.collectAsState()
    // #524: only the hash is saved (it survives the re-auth lock and
    // rotation); the record is read from the current list below.
    var selectedTxHash by rememberSaveable { mutableStateOf<String?>(null) }
    var retryDialogTx by remember { mutableStateOf<TransactionRecord?>(null) }
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current


    // Retry-failed-tx confirmation. Copy mirrors HomeScreen exactly: FAILED is
    // a heuristic, not proof the network rejected the tx.
    retryDialogTx?.let { tx ->
        AlertDialog(
            onDismissRequest = { retryDialogTx = null },
            title = { Text(stringResource(R.string.activity_retry_dialog_title)) },
            text = { Text(stringResource(R.string.activity_retry_dialog_body)) },
            confirmButton = {
                TextButton(onClick = {
                    retryDialogTx = null
                    viewModel.retryFailedTransaction(tx.txHash)
                }) { Text(stringResource(R.string.activity_retry)) }
            },
            dismissButton = {
                TextButton(onClick = { retryDialogTx = null }) { Text(stringResource(R.string.activity_cancel)) }
            }
        )
    }

    // #562: the CSV itself waits in the ViewModel, which also writes it, so
    // the re-auth gate hiding this screen mid-picker (or a rotation) cannot
    // leave an empty file.
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv")
    ) { uri -> viewModel.onExportDocumentChosen(uri, context.contentResolver) }

    val pagingItems = viewModel.transactionPagingFlow.collectAsLazyPagingItems()
    val selectedTransaction = selectedTxHash?.let { hash ->
        pagingItems.itemSnapshotList.items.firstOrNull { it.txHash == hash }
    }
    // The open transaction left the loaded list (e.g. another filter or
    // wallet): close the sheet rather than reopen it later.
    val selectionMissing = selectedTxHash != null && selectedTransaction == null &&
        pagingItems.itemCount > 0 && pagingItems.loadState.refresh is LoadState.NotLoading
    LaunchedEffect(selectionMissing) {
        if (selectionMissing) selectedTxHash = null
    }
    val broadcastStates by viewModel.broadcastStates.collectAsState()

    // "Pending · 2 min" has to age on screen. The ticker only runs while
    // something is actually in flight, and it reads the device clock only:
    // no extra queries, no JNI, no change to sync or broadcast polling.
    val hasInFlight = broadcastStates.values.any {
        it.state == "BROADCASTING" || it.state == "BROADCAST"
    }
    val now by rememberTickingNow(enabled = hasInFlight)

    LaunchedEffect(Unit) {
        viewModel.exportEvent.collect { fileName -> exportLauncher.launch(fileName) }
    }

    // Failed actions (rebroadcast, CSV export and save) show once, whatever is on screen.
    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    LaunchedEffect(uiState.error) {
        uiState.error?.let { error ->
            snackbarHostState.showSnackbar(error.resolveString(context))
            viewModel.clearError()
        }
    }

    Scaffold(
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.activity_title),
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp
                    )
                },
                actions = {
                    IconButton(onClick = { viewModel.exportTransactions() }) {
                        Icon(
                            imageVector = Lucide.Download,
                            contentDescription = stringResource(R.string.activity_export_csv_cd)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            if (recovery.isVisible) {
                com.rjnr.pocketnode.ui.components.HistoryRecoveryPanel(recovery)
            }
            // Filter tabs
            FilterTabRow(
                currentFilter = uiState.filter,
                onFilterSelected = { viewModel.setFilter(it) }
            )

            // Initial empty load → fullscreen spinner. Subsequent refreshes are
            // surfaced through the PullToRefreshBox indicator instead.
            val isInitialLoading = pagingItems.itemCount == 0 &&
                (pagingItems.loadState.refresh is LoadState.Loading || uiState.isLoading)

            PullToRefreshBox(
                isRefreshing = uiState.isLoading && pagingItems.itemCount > 0,
                onRefresh = { viewModel.refreshCache() },
                modifier = Modifier.fillMaxSize()
            ) {
            when {
                isInitialLoading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                }

                pagingItems.loadState.refresh is LoadState.Error && pagingItems.itemCount == 0 -> {
                    ErrorState(
                        message = uiState.loadError?.resolveString(context)
                            ?: context.getString(com.rjnr.pocketnode.R.string.vm_error_load_transactions_failed),
                        onRetry = { viewModel.refreshCache() }
                    )
                }

                // Rows already on screen stay; a failed refresh does not replace them.
                uiState.loadError != null && pagingItems.itemCount == 0 -> {
                    ErrorState(
                        message = uiState.loadError!!.resolveString(context),
                        onRetry = { viewModel.refreshCache() }
                    )
                }

                pagingItems.itemCount == 0 && pagingItems.loadState.refresh is LoadState.NotLoading -> {
                    EmptyState(filter = uiState.filter, hasRetainedHistory = recovery.isVisible)
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        items(
                            count = pagingItems.itemCount,
                            key = { index -> pagingItems.peek(index)?.txHash ?: "item_$index" }
                        ) { index ->
                            val tx = pagingItems[index] ?: return@items

                            // Date header: show if first item or date changed from previous
                            val currentDate = tx.dateLabel()
                            val previousDate = if (index > 0) pagingItems.peek(index - 1)?.dateLabel() else null
                            if (currentDate != previousDate) {
                                DateGroupHeader(label = currentDate)
                            }

                            ActivityTransactionItem(
                                transaction = tx,
                                broadcast = broadcastStates[tx.txHash],
                                nowMillis = now,
                                onClick = { selectedTxHash = tx.txHash },
                                onRetry = if (tx.status == "FAILED" && tx.canRetry()) {
                                    { retryDialogTx = tx }
                                } else null
                            )
                        }

                        // Loading indicator at bottom when appending more pages
                        if (pagingItems.loadState.append is LoadState.Loading) {
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                            }
                        }
                    }
                }
            }
            }

            selectedTransaction?.let { tx ->
                TransactionDetailSheet(
                    transaction = tx,
                    broadcast = broadcastStates[tx.txHash],
                    nowMillis = now,
                    network = uiState.currentNetwork,
                    onDismiss = { selectedTxHash = null },
                    onCopyTxHash = { hash ->
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm) // #304
                        clipboardManager.setText(AnnotatedString(hash))
                    },
                    onRetry = { failed ->
                        selectedTxHash = null
                        retryDialogTx = failed
                    },
                    onOpenExplorer = { url ->
                        com.rjnr.pocketnode.ui.util.openInBrowser(context, url)
                    }
                )
            }
        }
    }
}

// ─── Filter Tab Row ──────────────────────────────────────────────────────────

@Composable
private fun FilterTabRow(
    currentFilter: ActivityViewModel.Filter,
    onFilterSelected: (ActivityViewModel.Filter) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ActivityViewModel.Filter.entries.forEach { filter ->
            val label = when (filter) {
                ActivityViewModel.Filter.ALL -> stringResource(R.string.activity_all)
                ActivityViewModel.Filter.RECEIVED -> stringResource(R.string.home_received)
                ActivityViewModel.Filter.SENT -> stringResource(R.string.home_sent)
            }
            FilterTab(
                label = label,
                selected = currentFilter == filter,
                onClick = { onFilterSelected(filter) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun FilterTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val onSurfaceVariantColor = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) primaryColor else onSurfaceVariantColor
        )
        Spacer(modifier = Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(if (selected) primaryColor else Color.Transparent)
        )
    }
}

// ─── Date Group Header ────────────────────────────────────────────────────────

@Composable
private fun DateGroupHeader(label: String) {
    Text(
        text = label.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
    )
}

// ─── Transaction Row ──────────────────────────────────────────────────────────

@Composable
internal fun ActivityTransactionItem(
    transaction: TransactionRecord,
    broadcast: BroadcastInfo?,
    nowMillis: Long,
    onClick: () -> Unit,
    onRetry: (() -> Unit)? = null
) {
    val displayState = TransactionStatusUi.displayState(
        status = transaction.status,
        confirmations = transaction.confirmations,
        broadcast = broadcast,
    )
    val isFailed = displayState == TxDisplayState.FAILED
    val inFlight = TransactionStatusUi.showsElapsed(displayState)
    val sinceMillis = TransactionStatusUi.pendingSince(transaction.timestamp, broadcast)

    val primaryColor = MaterialTheme.colorScheme.primary
    val onSurfaceVariantColor = MaterialTheme.colorScheme.onSurfaceVariant

    val (icon, iconBg, amountColor) = when {
        transaction.isDaoDeposit() -> Triple(Lucide.Landmark, primaryColor.copy(alpha = 0.15f), primaryColor)
        transaction.isDaoWithdraw() -> Triple(Lucide.Landmark, AmberPending.copy(alpha = 0.15f), AmberPending)
        transaction.isDaoUnlock() -> Triple(Lucide.ArrowDownLeft, SuccessGreen.copy(alpha = 0.15f), SuccessGreen)
        transaction.isIncoming() -> Triple(Lucide.ArrowDownLeft, primaryColor.copy(alpha = 0.15f), primaryColor)
        transaction.isSelfTransfer() -> Triple(Lucide.ArrowLeftRight, onSurfaceVariantColor.copy(alpha = 0.15f), onSurfaceVariantColor)
        else -> Triple(Lucide.ArrowUpRight, ErrorRed.copy(alpha = 0.15f), ErrorRed)
    }

    val typeLabel = when {
        transaction.isDaoDeposit() -> stringResource(R.string.activity_dao_deposit)
        transaction.isDaoWithdraw() -> stringResource(R.string.activity_dao_withdraw)
        transaction.isDaoUnlock() -> stringResource(R.string.activity_dao_unlock)
        transaction.isIncoming() -> stringResource(R.string.home_received)
        transaction.isSelfTransfer() -> stringResource(R.string.home_self_transfer)
        else -> stringResource(R.string.home_sent)
    }

    // In-flight rows get a tinted ground and a left accent bar so they read as
    // a distinct block at the top of the list rather than as ordinary history
    // with a small chip on it (#432).
    val rowBackground = when {
        inFlight -> statusColors(displayState).background.copy(alpha = 0.10f)
        isFailed -> ErrorRed.copy(alpha = 0.06f)
        else -> Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(rowBackground)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (inFlight || isFailed) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(36.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(statusColors(displayState).foreground)
            )
            Spacer(modifier = Modifier.width(9.dp))
        }

        // Direction icon
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(iconBg),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = amountColor
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Middle: type label + tx hash + status badge
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = typeLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                // Confirmed rows stay unbadged: the list is overwhelmingly
                // confirmed history, and badging every row would drown the
                // handful that actually need attention.
                if (isFailed || inFlight) {
                    Spacer(modifier = Modifier.width(6.dp))
                    TransactionStatusChip(
                        state = displayState,
                        sinceMillis = sinceMillis,
                        nowMillis = nowMillis,
                        onClick = if (isFailed) onRetry else null,
                        textStyle = MaterialTheme.typography.labelSmall,
                        horizontalPadding = 6.dp,
                        verticalPadding = 2.dp,
                    )
                }
                if (transaction.isBulk) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.send_mode_bulk),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            // The hash stays on the row from the moment of broadcast, so it is
            // copyable from the detail sheet before the tx is anywhere on chain.
            Text(
                text = transaction.shortTxHash(),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (isFailed) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(TransactionStatusUi.failureReasonRes(broadcast)),
                    style = MaterialTheme.typography.labelSmall,
                    color = ErrorRed,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Right: amount + time
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = transaction.formattedAmount(LocalAmountLocale.current),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = amountColor
            )
            // An in-flight tx has no block timestamp yet; the placeholder dash
            // read as missing data. Its elapsed time is on the badge instead.
            if (!inFlight) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = formatBlockTimestamp(transaction.blockTimestampHex),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
    )
}

// ─── Empty / Error States ─────────────────────────────────────────────────────

@Composable
private fun EmptyState(filter: ActivityViewModel.Filter, hasRetainedHistory: Boolean = false) {
    val message = if (hasRetainedHistory) stringResource(R.string.home_no_verified_activity) else when (filter) {
        ActivityViewModel.Filter.ALL -> stringResource(R.string.home_no_transactions_yet)
        ActivityViewModel.Filter.RECEIVED -> stringResource(R.string.activity_no_received_transactions)
        ActivityViewModel.Filter.SENT -> stringResource(R.string.activity_no_sent_transactions)
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Lucide.FileText,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun ErrorState(message: String?, onRetry: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = message ?: stringResource(R.string.activity_failed_to_load_transactions),
                style = MaterialTheme.typography.bodyMedium,
                color = ErrorRed,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
            ) {
                Text(stringResource(R.string.activity_retry), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ─── Transaction Detail Bottom Sheet ─────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransactionDetailSheet(
    transaction: TransactionRecord,
    broadcast: BroadcastInfo?,
    nowMillis: Long,
    network: NetworkType,
    onDismiss: () -> Unit,
    onCopyTxHash: (String) -> Unit,
    onOpenExplorer: (String) -> Unit,
    onRetry: ((TransactionRecord) -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val displayState = TransactionStatusUi.displayState(
        status = transaction.status,
        confirmations = transaction.confirmations,
        broadcast = broadcast,
    )
    val amountColor = when {
        transaction.isDaoDeposit() -> MaterialTheme.colorScheme.primary
        transaction.isDaoWithdraw() -> AmberPending
        transaction.isDaoUnlock() || transaction.isIncoming() -> MaterialTheme.colorScheme.primary
        transaction.isOutgoing() -> ErrorRed
        // isSelfTransfer() falls through here: onSurfaceVariant, same neutral
        // tone the Activity row and Home card already use for it.
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val explorerUrl = buildExplorerUrl(transaction.txHash, network)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = com.rjnr.pocketnode.ui.util.centredContentMaxWidth())
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = 24.dp)
                .padding(bottom = 40.dp)
        ) {
            // Header row: title + status badge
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
                TransactionStatusChip(
                    state = displayState,
                    sinceMillis = TransactionStatusUi.pendingSince(transaction.timestamp, broadcast),
                    nowMillis = nowMillis,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // What this state means and what happens next (#432). Shown for
            // every state, not just pending: "Confirmed" is the answer to the
            // same question the user came in with.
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
                            transaction.isDaoDeposit() -> stringResource(R.string.activity_dao_deposit)
                            transaction.isDaoWithdraw() -> stringResource(R.string.activity_dao_withdraw)
                            transaction.isDaoUnlock() -> stringResource(R.string.activity_dao_unlock)
                            transaction.isIncoming() -> stringResource(R.string.home_received)
                            transaction.isSelfTransfer() -> stringResource(R.string.home_self_transfer)
                            transaction.isOutgoing() -> stringResource(R.string.home_sent)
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
                        color = amountColor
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
                        contentDescription = stringResource(R.string.activity_copy_tx_cd),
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
                        contentDescription = stringResource(R.string.activity_explorer_cd),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Block number. An in-flight tx is in no block yet, so say that
            // rather than rendering an empty value or a bare dash.
            DetailRow(
                label = stringResource(R.string.home_block_number),
                value = if (TransactionStatusUi.showsElapsed(displayState)) {
                    stringResource(R.string.tx_detail_not_in_block)
                } else {
                    formatBlockNumber(transaction.blockNumber)
                }
            )

            // Block hash (hidden if "0x0")
            if (transaction.blockHash.isNotBlank() && transaction.blockHash != "0x0") {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                DetailRow(
                    label = stringResource(R.string.home_block_hash),
                    value = truncateHash(transaction.blockHash)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Time. Before the tx is in a block there is no block timestamp, so
            // the row shows how long it has been in flight instead.
            DetailRow(
                label = if (TransactionStatusUi.showsElapsed(displayState)) {
                    stringResource(R.string.tx_detail_submitted)
                } else {
                    stringResource(R.string.home_time)
                },
                value = if (TransactionStatusUi.showsElapsed(displayState)) {
                    elapsedText(
                        TransactionStatusUi.pendingSince(transaction.timestamp, broadcast),
                        nowMillis,
                    )
                } else {
                    formatBlockTimestamp(transaction.blockTimestampHex)
                }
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

            // Retry CTA, for any FAILED row this wallet originated (see
            // HomeScreen's canRetry() comment for why isOutgoing() alone missed
            // self-transfers/sweeps, #538 review).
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
                    Text(stringResource(R.string.activity_retry_transaction))
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.4f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.6f)
        )
    }
}

// ─── Helpers ──────────────────────────────────────────────────────────────────

/** Returns a human-readable date group label for inline date headers in the paged list. */
@Composable
private fun TransactionRecord.dateLabel(): String {
    val hex = blockTimestampHex
    if (hex.isNullOrBlank() || hex == "0x0" || hex == "0") return stringResource(R.string.tx_status_pending)
    val millis = runCatching {
        if (hex.startsWith("0x", ignoreCase = true))
            hex.removePrefix("0x").removePrefix("0X").toLong(16)
        else hex.toLong()
    }.getOrElse { 0L }
    if (millis <= 0L) return stringResource(R.string.tx_status_pending)
    val today = LocalDate.now(ZoneId.systemDefault())
    val date = Instant.ofEpochMilli(millis)
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
    return when (date) {
        today -> stringResource(R.string.activity_today)
        today.minusDays(1) -> stringResource(R.string.activity_yesterday)
        else -> stringResource(R.string.activity_earlier)
    }
}

private fun buildExplorerUrl(txHash: String, network: NetworkType): String {
    val base = when (network) {
        NetworkType.MAINNET -> "https://explorer.nervos.org/transaction"
        NetworkType.TESTNET -> "https://testnet.explorer.nervos.org/transaction"
    }
    return "$base/$txHash"
}

/** Formats a hex block number (e.g. "0x1170ea8") into a comma-separated decimal string. */
private fun formatBlockNumber(raw: String): String {
    val decimal = raw.removePrefix("0x").toLongOrNull(16) ?: return raw
    return "%,d".format(decimal)
}

/** Truncates a long hash to "0xabc...xyz" form for compact display. */
private fun truncateHash(hash: String): String {
    return if (hash.length > 20) "${hash.take(10)}...${hash.takeLast(6)}" else hash
}

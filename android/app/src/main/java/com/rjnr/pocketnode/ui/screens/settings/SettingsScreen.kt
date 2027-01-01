package com.rjnr.pocketnode.ui.screens.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Languages
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentActivity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rjnr.pocketnode.data.events.EventNotifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Bell
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleDollarSign
import com.composables.icons.lucide.CircleHelp
import com.composables.icons.lucide.Github
import com.composables.icons.lucide.Info
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Moon
import com.composables.icons.lucide.Network
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Shield
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Terminal
import com.composables.icons.lucide.Users
import com.composables.icons.lucide.Wallet
import com.composables.icons.lucide.Zap
import com.rjnr.pocketnode.BuildConfig
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.ui.util.localizedName
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.ui.components.SyncOptionsSheet
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.prefs.ThemeMode
import com.rjnr.pocketnode.ui.education.EducationSheet
import com.rjnr.pocketnode.ui.education.EducationTopic
import com.rjnr.pocketnode.ui.theme.CkbWalletTheme
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.ui.theme.PendingAmber

private const val GITHUB_URL = "https://github.com/RaheemJnr/pocket-node/"

// Privacy Policy lives at the canonical public domain. Mirror at
// docs/PRIVACY.md in the source repository (also published under
// `https://github.com/RaheemJnr/pocket-node/blob/main/docs/PRIVACY.md`).
// Update both when policy text changes.
private const val PRIVACY_URL = "https://pocket-node.com/privacy"

private val ColorAmber = PendingAmber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateToNodeStatus: () -> Unit = {},
    onNavigateToSecuritySettings: () -> Unit = {},
    onNavigateToWalletManager: () -> Unit = {},
    onNavigateToContacts: () -> Unit = {},
    onNavigateToFaq: (anchor: String?) -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val notificationNeededMessage = stringResource(R.string.settings_background_sync_needs_notification_permission)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Education sheet hoisted at root so it composes alongside other dialogs/sheets.
    // `resumeSyncSheet` lets us reopen SyncOptionsSheet after EducationSheet dismisses
    // when the user opened education from inside the sync sheet (Task 3.4 close-and-reopen).
    var educationTopic by rememberSaveable { mutableStateOf<EducationTopic?>(null) }
    var resumeSyncSheet by rememberSaveable { mutableStateOf(false) }

    // Notification permission explanation dialog + system permission launcher
    var showNotificationExplanation by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // Only enable background sync if the user actually granted notification
        // permission. The foreground service needs to post a notification to
        // run — without permission, FGS startForeground silently fails and the
        // service gets killed, leaving the user with a misleading "ON" toggle.
        // (#116 — user observed sync freeze on background despite the toggle
        // showing enabled.)
        if (granted) {
            viewModel.toggleBackgroundSync(true)
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(
                    notificationNeededMessage
                )
            }
        }
    }

    // Wallet notifications: the same POST_NOTIFICATIONS request, answered to the ViewModel,
    // which only turns the switch on after a grant.
    val eventNotificationsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val canAskAgain = (context as? FragmentActivity)?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(
                it, Manifest.permission.POST_NOTIFICATIONS
            )
        } ?: true
        viewModel.onEventNotificationsPermissionResult(granted, canAskAgain)
    }
    // Back from Android's notification settings: read the system state again.
    val settingsLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(settingsLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshEventNotifications()
        }
        settingsLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { settingsLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showNotificationExplanation) {
        AlertDialog(
            onDismissRequest = { showNotificationExplanation = false },
            title = { Text(stringResource(R.string.settings_allow_notifications_title)) },
            text = {
                Text(
                    stringResource(R.string.settings_pocket_node_needs_notification_permission)
                )
            },
            confirmButton = {
                Button(onClick = {
                    showNotificationExplanation = false
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) {
                    Text(stringResource(R.string.settings_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    // "Skip" leaves background sync OFF. Previously this enabled
                    // sync anyway, but on Android 13+ the FGS can't actually run
                    // without notification permission — so the toggle would show
                    // ON while sync was silently dead. (#116)
                    showNotificationExplanation = false
                }) {
                    Text(stringResource(R.string.settings_skip))
                }
            }
        )
    }

    // Sync options dialog
    var explorerLookupUrl by remember { mutableStateOf<String?>(null) }
    if (uiState.showSyncDialog) {
        // "Don't know your block height?" helper (#85). Opens the user's
        // address page on the CKB explorer when CUSTOM is selected.
        // Uses the in-process WebView bottom sheet (#139): the lookup flow
        // is round-trip critical, so Custom Tabs (#138) which is great for
        // fire-and-forget links is not the right primitive here.
        val onLookupBlockHeight: (() -> Unit)? = uiState.address?.takeIf { it.isNotBlank() }?.let { addr ->
            {
                explorerLookupUrl = com.rjnr.pocketnode.ui.screens.home.buildExplorerAddressUrl(
                    addr, uiState.currentNetwork
                )
            }
        }
        SyncOptionsSheet(
            currentMode = uiState.syncMode,
            onDismiss = { viewModel.hideSyncDialog() },
            onSelectMode = { mode, customBlock -> viewModel.setSyncMode(mode, customBlock) },
            onTopicHelp = { topic ->
                // Close-and-reopen: dismiss the sync sheet, mark for resume, then open education.
                viewModel.hideSyncDialog()
                resumeSyncSheet = true
                educationTopic = topic
            },
            savedCustomBlockHeight = uiState.savedCustomBlockHeight,
            tipBlockNumber = uiState.tipBlockNumber,
            onLookupAddressOnExplorer = onLookupBlockHeight
        )
    }

    explorerLookupUrl?.let { url ->
        com.rjnr.pocketnode.ui.components.ExplorerWebViewSheet(
            url = url,
            onDismiss = { explorerLookupUrl = null },
        )
    }

    // Network switch confirmation dialog
    val pendingSwitch = uiState.pendingNetworkSwitch
    if (uiState.showNetworkSwitchDialog && pendingSwitch != null) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelNetworkSwitch() },
            title = { Text(stringResource(R.string.settings_switch_network_title, pendingSwitch.localizedName())) },
            text = {
                Text(
                    stringResource(R.string.settings_the_app_will_close_and, pendingSwitch.localizedName())
                )
            },
            confirmButton = {
                Button(onClick = { viewModel.confirmNetworkSwitch() }) {
                    Text(stringResource(R.string.settings_switch_restart))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelNetworkSwitch() }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (uiState.showFasterSyncDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelFasterSync() },
            title = { Text(stringResource(R.string.faster_sync_dialog_title)) },
            text = { Text(stringResource(R.string.faster_sync_dialog_body)) },
            confirmButton = {
                Button(onClick = { viewModel.confirmFasterSync() }) {
                    Text(stringResource(R.string.faster_sync_turn_on))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelFasterSync() }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    // Sync strategy selection dialog
    if (uiState.showSyncStrategyDialog) {
        SettingsChoiceSheet(
            onDismiss = { viewModel.hideSyncStrategyDialog() },
            title = stringResource(R.string.settings_sync_strategy_title),
            content = {
                androidx.compose.foundation.layout.Column {
                    SyncStrategy.entries.forEach { strategy ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.setSyncStrategy(strategy) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            androidx.compose.material3.RadioButton(
                                selected = uiState.syncStrategy == strategy,
                                onClick = { viewModel.setSyncStrategy(strategy) }
                            )
                            Spacer(Modifier.width(8.dp))
                            androidx.compose.foundation.layout.Column {
                                Text(
                                    syncStrategyLabel(strategy),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    syncStrategyDescription(strategy),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        )
    }

    // Language sheet (#704). The tag is held in state and set on a pick: the
    // system recreates the activity only when the pick changes the language in
    // use, so pinning the language the phone already uses must still update
    // the row and the sheet. Below Android 13 nothing recreates the activity
    // for the app, so it asks for that itself.
    val languageStore = remember(context) { appLanguageStore(context) }
    var languageTag by remember(languageStore) { mutableStateOf(languageStore.currentTag()) }
    val languageTags = remember(languageStore) { languageStore.supportedTags }
    var showLanguageSheet by rememberSaveable { mutableStateOf(false) }
    if (showLanguageSheet) {
        SettingsChoiceSheet(
            onDismiss = { showLanguageSheet = false },
            title = stringResource(R.string.settings_language),
            content = {
                AppLanguageChoices(languageTags, languageTag) { tag ->
                    showLanguageSheet = false
                    val changed = tag != languageTag
                    languageTag = tag
                    languageStore.setTag(tag)
                    if (changed && !languageStore.recreatesActivity) (context as? android.app.Activity)?.recreate()
                }
            }
        )
    }

    // Theme selection dialog
    if (uiState.showThemeDialog) {
        SettingsChoiceSheet(
            onDismiss = { viewModel.hideThemeDialog() },
            title = stringResource(R.string.settings_theme_title),
            content = {
                androidx.compose.foundation.layout.Column {
                    ThemeMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.setThemeMode(mode) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            androidx.compose.material3.RadioButton(
                                selected = uiState.themeMode == mode,
                                onClick = { viewModel.setThemeMode(mode) }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when (mode) {
                                    ThemeMode.SYSTEM -> stringResource(R.string.settings_system_default)
                                    ThemeMode.LIGHT -> stringResource(R.string.settings_light)
                                    ThemeMode.DARK -> stringResource(R.string.settings_dark)
                                }
                            )
                        }
                    }
                }
            }
        )
    }

    // EducationSheet — opens from SyncOptionsSheet help icons. On dismiss, if the user
    // came from the sync sheet, reopen it so they don't lose their place.
    educationTopic?.let { topic ->
        EducationSheet(
            topic = topic,
            onDismiss = {
                val resume = resumeSyncSheet
                educationTopic = null
                if (resume) {
                    resumeSyncSheet = false
                    viewModel.showSyncDialog()
                }
            },
            onOpenFaq = { anchor ->
                educationTopic = null
                resumeSyncSheet = false
                onNavigateToFaq(anchor)
            },
        )
    }

    LaunchedEffect(uiState.error) {
        uiState.error?.let { msg ->
            snackbarHostState.showSnackbar(msg.resolveString(context))
            viewModel.clearError()
        }
    }

    // #559: the export itself waits in the ViewModel, which also writes it,
    // so the re-auth gate hiding this screen mid-picker cannot lose it.
    val restoreHintSaver = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> viewModel.onRestoreHintDocumentChosen(uri, context.contentResolver) }
    LaunchedEffect(Unit) {
        viewModel.restoreHintFiles.collect { fileName -> restoreHintSaver.launch(fileName) }
    }

    SettingsScreenUI(
        snackbarHostState,
        onNavigateToSecuritySettings,
        uiState,
        onNavigateToNodeStatus,
        context,
        onNavigateToWalletManager = onNavigateToWalletManager,
        onNavigateToContacts = onNavigateToContacts,
        onNavigateToFaq = { onNavigateToFaq(null) },
        showSyncDialog = { viewModel.showSyncDialog() },
        showSyncStrategyDialog = { viewModel.showSyncStrategyDialog() },
        requestNetworkSwitch = {
            viewModel.requestNetworkSwitch(it)
        },
        showThemeDialog = { viewModel.showThemeDialog() },
        languageSummary = languageTag?.let(::languageOwnName) ?: stringResource(R.string.settings_system_default),
        showLanguageSheet = { showLanguageSheet = true },
        onCheckForUpdate = { viewModel.checkForUpdate() },
        onVersionTap = { viewModel.onVersionRowTap() },
        onScanOtherAddresses = { (context as? FragmentActivity)?.let { viewModel.runGapLimitScan(it) } },
        onExportRestoreHint = { (context as? FragmentActivity)?.let { viewModel.exportRestoreHint(it) } },
        onToggleBackgroundSync = { enabled ->
            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val hasPermission = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasPermission) {
                    showNotificationExplanation = true
                    return@SettingsScreenUI
                }
            }
            viewModel.toggleBackgroundSync(enabled)
        },
        onToggleFasterSync = { viewModel.onFasterSyncSwitch(it) },
        onToggleEventNotifications = { on ->
            if (viewModel.onEventNotificationsSwitch(on)) {
                eventNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        },
        onOpenNotificationSettings = { block -> openNotificationSettings(context, block) },
        onTogglePriceService = { viewModel.togglePriceService(it) },
        onToggleUpdateService = { viewModel.toggleUpdateService(it) }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreenUI(
    snackbarHostState: SnackbarHostState,
    onNavigateToSecuritySettings: () -> Unit,
    uiState: SettingsViewModel.UiState,
    onNavigateToNodeStatus: () -> Unit,
    context: Context,
    onNavigateToWalletManager: () -> Unit = {},
    onNavigateToContacts: () -> Unit = {},
    onNavigateToFaq: () -> Unit = {},
    showSyncDialog: () -> Unit,
    showSyncStrategyDialog: () -> Unit = {},
    requestNetworkSwitch: (NetworkType) -> Unit,
    showThemeDialog: () -> Unit,
    // Null hides the Language row (#704); the screen always passes one, previews and tests may not.
    languageSummary: String? = null,
    showLanguageSheet: () -> Unit = {},
    onCheckForUpdate: () -> Unit = {},
    onVersionTap: () -> Unit = {},
    onScanOtherAddresses: () -> Unit = {},
    onExportRestoreHint: () -> Unit = {},
    onToggleBackgroundSync: (Boolean) -> Unit = {},
    onToggleFasterSync: (Boolean) -> Unit = {},
    onToggleEventNotifications: (Boolean) -> Unit = {},
    onOpenNotificationSettings: (EventNotifier.SystemBlock) -> Unit = {},
    onTogglePriceService: (Boolean) -> Unit = {},
    onToggleUpdateService: (Boolean) -> Unit = {}
) {
    var destination by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = destination != null) { destination = null }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(destination?.let { stringResource(settingsDestinationTitle(it)) } ?: stringResource(R.string.settings_title), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    if (destination != null) IconButton(onClick = { destination = null }) {
                        Icon(Lucide.ArrowLeft, contentDescription = stringResource(R.string.common_back_cd))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(MaterialTheme.colorScheme.surface),
            verticalArrangement = Arrangement.spacedBy(0.dp)
        )
        {
            if (destination == null) {
                item {
                    SettingsDestinationGroup {
                        SettingsDestinationRow(Lucide.Shield, stringResource(R.string.security_settings_title), stringResource(R.string.settings_passphrase_unlock_and_recovery), onNavigateToSecuritySettings)
                        SettingsDestinationRow(Lucide.Wallet, stringResource(R.string.wallet_manager_title), stringResource(R.string.settings_manage_wallets_and_accounts), onNavigateToWalletManager)
                        SettingsDestinationRow(Lucide.Users, stringResource(R.string.settings_address_book), onClick = onNavigateToContacts)
                    }
                }
                item {
                    SettingsDestinationGroup {
                        SettingsDestinationRow(Lucide.RefreshCw, stringResource(R.string.settings_sync_network), stringResource(R.string.settings_network_and_sync_preferences, uiState.currentNetwork.localizedName()), { destination = DEST_SYNC })
                        SettingsDestinationRow(Lucide.ShieldCheck, stringResource(R.string.settings_privacy_services), stringResource(R.string.settings_optional_external_connections), { destination = DEST_PRIVACY })
                        SettingsDestinationRow(Lucide.Moon, stringResource(R.string.settings_appearance), stringResource(when (uiState.themeMode) { ThemeMode.SYSTEM -> R.string.settings_theme_summary_system; ThemeMode.LIGHT -> R.string.settings_theme_summary_light; ThemeMode.DARK -> R.string.settings_theme_summary_dark }), showThemeDialog)
                        if (languageSummary != null) SettingsDestinationRow(Lucide.Languages, stringResource(R.string.settings_language), languageSummary, showLanguageSheet)
                    }
                }
                item {
                    SettingsDestinationGroup {
                        SettingsDestinationRow(Lucide.CircleHelp, stringResource(R.string.settings_help_about), stringResource(R.string.settings_help_version_and_updates), { destination = DEST_HELP })
                    }
                }
            }
            if (destination == DEST_SYNC) {
                item {
                    val isTestnet = uiState.currentNetwork == NetworkType.TESTNET
                    SettingsValueRow(
                        icon = Lucide.Network,
                        title = stringResource(R.string.settings_current_network),
                        value = stringResource(R.string.common_ckb_network, uiState.currentNetwork.localizedName()),
                        valueColor = if (isTestnet) ColorAmber else MaterialTheme.colorScheme.primary,
                        onClick = {
                            val target = if (isTestnet) NetworkType.MAINNET else NetworkType.TESTNET
                            requestNetworkSwitch(target)
                        }
                    )
                }

                item {
                    SettingsLinkRow(
                        icon = Lucide.RefreshCw,
                        title = stringResource(R.string.settings_sync_options),
                        badgeText = syncModeLabel(uiState.syncMode),
                        onClick = { showSyncDialog() }
                    )
                }

                item {
                    SettingsSwitchRow(
                        icon = Lucide.Zap,
                        title = stringResource(R.string.faster_sync_switch),
                        checked = uiState.isFasterSyncEnabled,
                        onCheckedChange = onToggleFasterSync
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.faster_sync_blurb),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(top = 4.dp, bottom = 8.dp)
                    )
                }

                // #382 Tier 2: explicit gap-limit scan. Recovery path for wallets
                // whose Home banner was dismissed, and the window-extension entry
                // (20 -> 40 -> 60) when the boundary slot showed activity.
                item {
                    SettingsLinkRow(
                        icon = Lucide.Wallet,
                        title = stringResource(R.string.settings_scan_other_addresses),
                        onClick = onScanOtherAddresses
                    )
                }

                // #559: restore hint for a faster phrase restore on a new phone.
                item {
                    SettingsLinkRow(
                        icon = Lucide.FileText,
                        title = stringResource(R.string.restore_hint_export_title),
                        onClick = onExportRestoreHint
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.restore_hint_export_explainer),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(top = 4.dp, bottom = 8.dp)
                    )
                }

                // Background sync is powered by the foreground service, which is
                // compiled out of the Play build (BG_FGS_ENABLED=false, #338). Hide
                // the toggle there so we don't offer a control that does nothing;
                // the GitHub/website release still shows it.
                if (BuildConfig.BG_FGS_ENABLED) {
                    item {
                        SettingsSwitchRow(
                            icon = Lucide.RefreshCw,
                            title = stringResource(R.string.settings_background_sync),
                            checked = uiState.isBackgroundSyncEnabled,
                            onCheckedChange = onToggleBackgroundSync
                        )
                    }

                    // #286: one-line tradeoff blurb at the point of choice.
                    item {
                        Text(
                            text = stringResource(R.string.settings_keeps_your_balance_fresh_while),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .padding(top = 4.dp, bottom = 8.dp)
                        )
                    }
                }

                item {
                    SettingsValueRow(
                        icon = Lucide.RefreshCw,
                        title = stringResource(R.string.settings_sync_strategy_title),
                        value = syncStrategyLabel(uiState.syncStrategy),
                        onClick = { showSyncStrategyDialog() }
                    )
                }

                item {
                    SettingsLinkRow(
                        icon = Lucide.Terminal,
                        title = stringResource(R.string.settings_node_status_logs),
                        onClick = onNavigateToNodeStatus
                    )
                }

                // Wallet notifications (opt-in, off by default). The switch shows the saved
                // choice; when the system would hide them, the row below says so and opens
                // Android's settings.
                item { SectionHeader(stringResource(R.string.event_notifications_section).uppercase()) }
                item {
                    SettingsSwitchRow(
                        icon = Lucide.Bell,
                        title = stringResource(R.string.event_notifications_switch),
                        checked = uiState.eventNotificationsEnabled,
                        onCheckedChange = onToggleEventNotifications
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.event_notifications_blurb),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(top = 4.dp, bottom = 8.dp)
                    )
                }
                if (uiState.eventNotificationsSystemBlock != EventNotifier.SystemBlock.NONE) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.event_notifications_system_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { onOpenNotificationSettings(uiState.eventNotificationsSystemBlock) }) {
                                Text(stringResource(R.string.event_notifications_open_settings))
                            }
                        }
                    }
                }
                // Decision 7: on a build with a background-sync foreground service, the
                // checks only run while that sync runs.
                if (BuildConfig.BG_FGS_ENABLED && uiState.eventNotificationsEnabled && !uiState.isBackgroundSyncEnabled) {
                    item {
                        Text(
                            text = stringResource(R.string.event_notifications_bg_sync_off),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 8.dp)
                        )
                    }
                }

            }
            if (destination == DEST_PRIVACY) {
                // ── NETWORK SERVICES ─────────────────────────────────────────
                // Pocket Node talks to CKB through its embedded light client, not
                // through company servers. These two optional features are the
                // only outbound requests the app makes on its own, with no user
                // tap (#531). Each gets its own switch; one line under the header
                // says what they receive. Explorer links the user taps to open a
                // browser do not count and are not listed here.
                item { SectionHeader(stringResource(R.string.settings_network_services)) }
                item {
                    Text(
                        text = stringResource(R.string.settings_these_services_see_your_ip),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp)
                    )
                }

                item {
                    SettingsSwitchRow(
                        icon = Lucide.CircleDollarSign,
                        title = stringResource(R.string.settings_fiat_price),
                        checked = uiState.isPriceServiceEnabled,
                        onCheckedChange = onTogglePriceService
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.settings_run_by_coingecko_and_binance),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(top = 4.dp, bottom = 8.dp)
                    )
                }

                item {
                    SettingsSwitchRow(
                        icon = Lucide.RefreshCw,
                        title = stringResource(R.string.settings_update_checks),
                        checked = uiState.isUpdateServiceEnabled,
                        onCheckedChange = onToggleUpdateService
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.settings_checks_github_for_a_new),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(top = 4.dp, bottom = 8.dp)
                    )
                }

            }
            if (destination == DEST_HELP) {
                // ── ABOUT ─────────────────────────────────────────────────────
                item { SectionHeader(stringResource(R.string.settings_about)) }

                item {
                    SettingsLinkRow(
                        icon = Lucide.CircleHelp,
                        title = stringResource(R.string.settings_help_faq),
                        onClick = onNavigateToFaq
                    )
                }

                item {
                    val updateStatus = uiState.updateStatus
                    val available = updateStatus as? SettingsViewModel.UpdateStatus.Available
                    SettingsValueRow(
                        icon = Lucide.Info,
                        title = stringResource(R.string.settings_version),
                        value = BuildConfig.VERSION_NAME,
                        // Tapping counts toward the hidden bulk-airdrop unlock
                        // (7 taps, dev-options style). When an update also exists,
                        // the tap additionally opens the release to grab it.
                        onClick = {
                            onVersionTap()
                            available?.let { com.rjnr.pocketnode.ui.util.openInBrowser(context, it.url) }
                        },
                        trailing = when {
                            available != null -> {
                                {
                                    Text(
                                        text = stringResource(R.string.settings_update_available),
                                        color = MaterialTheme.colorScheme.primary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            BuildConfig.DEBUG -> {
                                { DebugBuildPill(gitSha = BuildConfig.GIT_SHA) }
                            }
                            else -> null
                        }
                    )
                }

                // Self-update lives only in GitHub-distributed builds. Play updates
                // through the store, so the Play build has no updater and hides this row.
                if (BuildConfig.UPDATER_ENABLED) {
                    item {
                        val updateStatus = uiState.updateStatus
                        val statusText = when (updateStatus) {
                            is SettingsViewModel.UpdateStatus.Checking -> stringResource(R.string.settings_checking)
                            is SettingsViewModel.UpdateStatus.UpToDate -> stringResource(R.string.home_sync_status_up_to_date)
                            is SettingsViewModel.UpdateStatus.Available ->
                            stringResource(R.string.settings_version_available, updateStatus.version)
                            is SettingsViewModel.UpdateStatus.Failed -> stringResource(R.string.settings_couldnt_check_tap_to_retry)
                            // #531: the "Update checks" switch above is off.
                            is SettingsViewModel.UpdateStatus.Disabled -> stringResource(R.string.settings_update_checks_are_off)
                            is SettingsViewModel.UpdateStatus.Idle -> null
                        }
                        SettingsValueRow(
                            icon = Lucide.RefreshCw,
                            title = stringResource(R.string.settings_check_for_updates),
                            value = statusText.orEmpty(),
                            valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = {
                                val available = updateStatus as? SettingsViewModel.UpdateStatus.Available
                                when {
                                    available != null ->
                                    com.rjnr.pocketnode.ui.util.openInBrowser(context, available.url)
                                    // Nothing to check while the switch above is off.
                                    updateStatus is SettingsViewModel.UpdateStatus.Disabled -> Unit
                                    else -> onCheckForUpdate()
                                }
                            }
                        )
                    }
                }

                item {
                    SettingsLinkRow(
                        icon = Lucide.Github,
                        title = stringResource(R.string.settings_open_source),
                        badgeText = stringResource(R.string.settings_github),
                        onClick = {
                            // Custom Tabs keeps the GitHub round-trip inside the app
                            // task, same reasoning as the explorer launches (#138).
                            com.rjnr.pocketnode.ui.util.openInBrowser(context, GITHUB_URL)
                        }
                    )
                }

                item {
                    SettingsLinkRow(
                        icon = Lucide.ShieldCheck,
                        title = stringResource(R.string.settings_privacy_policy),
                        onClick = {
                            com.rjnr.pocketnode.ui.util.openInBrowser(context, PRIVACY_URL)
                        }
                    )
                }

            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** Open Android's own notification settings: the channel page when only the channel is off. */
private fun openNotificationSettings(context: Context, block: EventNotifier.SystemBlock) {
    val intent = if (block == EventNotifier.SystemBlock.CHANNEL_OFF) {
        Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, EventNotifier.CHANNEL_ID)
    } else {
        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    }.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        // No settings screen to open on this device; the row stays as the explanation.
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsChoiceSheet(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 16.dp))
            content()
        }
    }
}

@Composable
internal fun SettingsDestinationGroup(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) { Column(content = content) }
}

@Composable
internal fun SettingsDestinationRow(icon: ImageVector, title: String, subtitle: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.width(8.dp))
        Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ── Section header ─────────────────────────────────────────────────────────────
@Composable
fun SectionHeader(title: String) {
    Text(
        text = title,
        modifier = Modifier.padding(
            start = com.rjnr.pocketnode.ui.util.screenHorizontalPadding(),
            top = 24.dp,
            bottom = 8.dp
        ),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp
    )
}

// ── Settings row ───────────────────────────────────────────────────────────────

@Composable
private fun SettingsRow(
    icon: ImageVector,
    title: String,
    trailingContent: @Composable () -> Unit,
    onClick: (() -> Unit)?
) {
    val modifier = if (onClick != null) {
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    } else {
        Modifier.fillMaxWidth()
    }

    Row(
        modifier = modifier.padding(vertical = 14.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f)
        )
        trailingContent()
    }
}

@Composable
fun SettingsLinkRow(
    icon: ImageVector,
    title: String,
    badgeText: String? = null,
    onClick: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onClick?.invoke() }
            .padding(horizontal = com.rjnr.pocketnode.ui.util.screenHorizontalPadding()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                title,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (badgeText != null) {
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                    shape = RoundedCornerShape(100.dp)
                ) {
                    Text(
                        text = badgeText,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }
            Icon(
                Icons.Default.ChevronRight,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            )
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 1.dp)
}

@Composable
fun SettingsValueRow(
    icon: ImageVector,
    title: String,
    value: String,
    onClick: (() -> Unit)?,
    valueColor: Color = MaterialTheme.colorScheme.primary,
    trailing: (@Composable RowScope.() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onClick?.invoke() }
            .padding(horizontal = com.rjnr.pocketnode.ui.util.screenHorizontalPadding(), vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .6f), modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            if (value.isNotBlank()) Text(value, color = valueColor, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 1.dp)
}

/**
 * Pill rendered in the Settings → Version row of debug builds only. Shows
 * "DEBUG • <short SHA>" so testers can report exactly which commit they're
 * running. Hidden in release per `BuildConfig.DEBUG`.
 */
@Composable
fun DebugBuildPill(gitSha: String) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(100.dp)
    ) {
        Text(
            // i18n-allow: debug-build-only badge
            text = "DEBUG • $gitSha",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
            color = MaterialTheme.colorScheme.onErrorContainer,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun SettingsSwitchRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = com.rjnr.pocketnode.ui.util.screenHorizontalPadding()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                title,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 1.dp)
}

// ── Trailing content helpers ───────────────────────────────────────────────────

@Composable
private fun StatusPill(
    enabled: Boolean,
    enabledLabel: String = stringResource(R.string.settings_enabled),
    disabledLabel: String = stringResource(R.string.settings_disabled)
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (enabled) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface
    ) {
        Text(
            text = if (enabled) enabledLabel else disabledLabel,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun ValuePill(
    text: String,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = color
    )
}

@Composable
private fun ChevronTrailing() {
    Icon(
        imageVector = Lucide.ChevronRight,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// ── Helpers ────────────────────────────────────────────────────────────────────

@Composable
private fun syncModeLabel(mode: SyncMode): String = when (mode) {
    SyncMode.NEW_WALLET -> stringResource(R.string.add_wallet_new_wallet)
    SyncMode.RECENT -> stringResource(R.string.settings_recent)
    SyncMode.FULL_HISTORY -> stringResource(R.string.settings_full_history)
    SyncMode.CUSTOM -> stringResource(R.string.settings_custom)
}

@Composable
private fun syncStrategyLabel(strategy: SyncStrategy): String = when (strategy) {
    SyncStrategy.ACTIVE_ONLY -> stringResource(R.string.settings_active_only)
    SyncStrategy.ALL_WALLETS -> stringResource(R.string.settings_all_wallets)
    SyncStrategy.BALANCED -> stringResource(R.string.settings_balanced)
}

@Composable
private fun syncStrategyDescription(strategy: SyncStrategy): String = when (strategy) {
    SyncStrategy.ACTIVE_ONLY -> stringResource(R.string.settings_only_syncs_the_wallet_youre)
    SyncStrategy.ALL_WALLETS -> stringResource(R.string.settings_keeps_all_wallets_synced_up)
    SyncStrategy.BALANCED -> stringResource(R.string.settings_active_wallet_realtime_others_every)
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenUIPreview() {
    CkbWalletTheme {
        SettingsScreenUI(
            snackbarHostState = remember { SnackbarHostState() },
            onNavigateToSecuritySettings = {},
            uiState = SettingsViewModel.UiState(
                isPinEnabled = true,
                syncMode = SyncMode.RECENT,
                currentNetwork = NetworkType.MAINNET,
                themeMode = ThemeMode.SYSTEM
            ),
            onNavigateToNodeStatus = {},
            context = LocalContext.current,
            showSyncDialog = {},
            requestNetworkSwitch = {},
            showThemeDialog = {}
        )
    }
}

// Stable keys for the saved settings sub-page (resource ids change between builds).
private const val DEST_SYNC = "sync_network"
private const val DEST_PRIVACY = "privacy_services"
private const val DEST_HELP = "help_about"

private fun settingsDestinationTitle(key: String): Int = when (key) {
    DEST_SYNC -> R.string.settings_sync_network
    DEST_PRIVACY -> R.string.settings_privacy_services
    else -> R.string.settings_help_about
}

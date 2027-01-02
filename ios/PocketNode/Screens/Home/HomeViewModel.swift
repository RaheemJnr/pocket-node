import Foundation
@preconcurrency import PocketNodeCore

/// Backs the wallet shell's first screen: which wallet is active, its address
/// on the selected network, and whether the backup nag belongs on screen.
///
/// No balance and no activity yet, those are M3. Everything here is read back
/// from `WalletStore` on demand rather than cached, so a backup completed on
/// another screen, or a network switched elsewhere, shows up on the next
/// ``refresh()`` without this object subscribing to anything.
@MainActor
@Observable
final class HomeViewModel {
    private(set) var walletName = ""
    /// The name the toolbar chip shows: "Parent › <account name>" for a
    /// sub-account, the plain name otherwise.
    private(set) var walletTitle = ""
    /// The wallet an account belongs to, for the chip, which shortens this
    /// part first. Nil for a top-level wallet or an account with no listed
    /// parent.
    private(set) var walletParentName: String?
    /// Which palette colour the wallet's avatar is drawn in.
    private(set) var colorIndex = 0
    private(set) var address = ""

    /// True only for a mnemonic wallet whose phrase has not been verified. A
    /// raw-key wallet has no phrase, so there is nothing the banner could send
    /// the user to do. The same condition as `ReceiveViewModel.showBackupPrompt`.
    private(set) var needsBackup = false

    private let walletStore: WalletStore
    private let preferences: any NetworkPreferences

    /// The number symbols the balance is shown with. Read in ``balanceText``,
    /// so a view drawing the balance is redrawn when they change.
    private let amountLocale: AmountLocaleStore

    /// The sync layer, or nil in the tests and previews that do not have one.
    /// Read through rather than mirrored: `SyncService` is `@Observable`, so a
    /// view that reads one of the properties below is subscribed to it.
    private let sync: (any SyncStatusProviding)?

    /// A restore hint's outcome waiting for this wallet's first sync choice
    /// (#559), or nil where none can arrive.
    private let restoreHint: RestoreHintHandoff?

    /// Where the peer state comes from, nil in the tests and previews that do
    /// not have one.
    private let lightClient: LightClientService?

    /// The price behind the fiat line, nil in the tests and previews that do
    /// not have one.
    private let fiatPrice: FiatPriceModel?

    /// The loaded wallet's id, so a hint verified for another wallet is never
    /// applied here.
    private var walletId: String?

    /// The wallet notifications opt-in, or nil where there is none (tests,
    /// previews), which keeps the Home card away.
    private let notifications: NotificationOptIn?

    /// The opt-in says the one-time card may be offered. The card itself also
    /// yields to the screen's own blocking cards (``showsNotificationsCard``).
    private var notificationsCardEligible = false

    init(
        walletStore: WalletStore,
        preferences: any NetworkPreferences,
        amountLocale: AmountLocaleStore,
        sync: (any SyncStatusProviding)? = nil,
        restoreHint: RestoreHintHandoff? = nil,
        notifications: NotificationOptIn? = nil,
        refreshHistory: (@MainActor () async -> Void)? = nil,
        lightClient: LightClientService? = nil,
        fiatPrice: FiatPriceModel? = nil
    ) {
        self.lightClient = lightClient
        self.fiatPrice = fiatPrice
        self.refreshHistory = refreshHistory
        self.walletStore = walletStore
        self.preferences = preferences
        self.amountLocale = amountLocale
        self.sync = sync
        self.restoreHint = restoreHint
        self.notifications = notifications
        refresh()
    }

    /// Re-reads the wallet record and the selected network. Called from the
    /// view's `onAppear`, which covers both the first draw and coming back
    /// from a pushed screen.
    func refresh() {
        refreshBalance()
        notificationsCardEligible = notifications?.cardMayShow ?? false
        guard let record = walletStore.load() else {
            walletId = nil
            walletName = ""
            walletTitle = ""
            walletParentName = nil
            colorIndex = 0
            address = ""
            needsBackup = false
            return
        }
        walletId = record.id
        walletName = WalletDisplayName.name(record.name)
        if case .loaded(let list, _) = walletStore.loadState() {
            walletTitle = WalletDisplayName.text(for: record, in: list.records)
            walletParentName = record.parentWalletId.flatMap { id in list.records.first { $0.id == id }.map { WalletDisplayName.name($0.name) } }
        } else {
            walletTitle = WalletDisplayName.name(record.name)
            walletParentName = nil
        }
        colorIndex = record.colorIndex
        address = preferences.getSelectedNetwork() == .mainnet
            ? record.mainnetAddress
            : record.testnetAddress
        needsBackup = !record.mnemonicBackedUp && record.hasOwnPhrase
    }

    // MARK: - Notifications card

    /// The one-time "Get notified when CKB arrives?" card. It yields to the
    /// backup banner (the security reminder) and to the sync choice prompt,
    /// and is gone once notifications are on, were asked about anywhere, or the
    /// card was answered.
    var showsNotificationsCard: Bool {
        notificationsCardEligible && !needsBackup && !needsSyncMode
    }

    /// "Turn on": asks for permission and enables. Either way the card is
    /// answered for good. Called from a model that outlives the card, so the
    /// system prompt cannot lose its owner when the card disappears.
    func acceptNotificationsCard() async {
        guard let notifications, !isRequestingNotifications else { return }
        isRequestingNotifications = true
        defer { isRequestingNotifications = false }
        switch await notifications.requestAndEnable() {
        case .blockedBySystem:
            // Already denied in iPhone Settings: that is where it can change.
            notifications.openNotificationSettings()
        case .undetermined, .busy:
            // No answer from the system: the card stays for another try.
            return
        case .enabled, .denied:
            break
        }
        notifications.dismissCard()
        notificationsCardEligible = false
    }

    /// True while the permission request from the card is pending. Both card
    /// buttons are off meanwhile, so "No thanks" cannot race a "Turn on".
    private(set) var isRequestingNotifications = false

    /// "No thanks".
    func declineNotificationsCard() {
        guard !isRequestingNotifications else { return }
        notifications?.dismissCard()
        notificationsCardEligible = false
    }

    // MARK: - Sync

    /// Whether the sync card belongs on screen at all. False only where no
    /// sync layer was injected.
    var showsSync: Bool { sync != nil }

    /// How far along this wallet's chain sync is.
    var syncStatus: SyncStatus {
        #if DEBUG
        if let fixture = syncFixtureForScreenshots { return fixture }
        #endif
        return syncIsForThisWallet ? (sync?.status ?? SyncStatus()) : SyncStatus()
    }

    #if DEBUG
    /// Debug-only: `POCKETNODE_SYNC_FIXTURE=1` draws a sync in progress, for
    /// the pseudo-locale screenshots and `HomeSyncEtaUITests` (a headless
    /// run cannot tap through a real sync start). Honoured only while the
    /// open wallet is the seeded keyless one, like the Send fixture. Its
    /// `etaDisplay` deliberately differs from the worded estimate, so a view
    /// that showed the Kotlin English would be caught.
    var syncFixtureForScreenshots: SyncStatus? {
        guard walletId == AppContainer.seededTestWalletId,
              ProcessInfo.processInfo.environment["POCKETNODE_SKIP_ONBOARDING"] == "1",
              ProcessInfo.processInfo.environment["POCKETNODE_SYNC_FIXTURE"] == "1" else { return nil }
        return SyncStatus(
            isSyncing: true, syncedToBlock: 18_300_512, tipBlockNumber: 18_400_000,
            percentage: 42, etaDisplay: "KOTLIN ETA ENGLISH", etaSeconds: 600
        )
    }
    #endif

    /// False while the sync layer still holds another wallet's state, which is
    /// the case between a wallet change and the activation that follows it.
    /// Everything below that reads sync state shows its empty value until then:
    /// a number, a mode or an error from the previous wallet would be shown as
    /// this one's. A sync layer that has not been activated yet (nil) or none
    /// at all counts as matching, since it holds nothing of another wallet.
    private var syncIsForThisWallet: Bool {
        guard let active = sync?.activeWalletId else { return true }
        return active == walletId
    }

    var recovery: RecoveryPresentation? { sync?.recovery }

    /// The mode the user picked, or nil if they never have.
    var syncMode: SyncMode? {
        #if DEBUG
        if syncFixtureForScreenshots != nil { return .recent }
        #endif
        return syncIsForThisWallet ? sync?.mode : nil
    }

    /// True while the wallet has no sync mode, which is the one state the card
    /// asks the user to resolve. Android reaches the same prompt from its
    /// post-import sheet.
    var needsSyncMode: Bool { showsSync && syncIsForThisWallet && syncMode == nil }

    /// Whether the light client has been handed this wallet's lock script.
    var isRegistered: Bool { syncIsForThisWallet ? (sync?.isRegistered ?? false) : false }

    /// Whether the sync poll has reported anything yet.
    ///
    /// A fresh `SyncStatus` is all zeros, and `isSyncing` is one of those
    /// zeros, so "not started" and "caught up" are the same value. Without this
    /// the card claims Synced from the first frame, before the node has even
    /// come up. A tip of zero is the tell: the chain's tip is never zero once a
    /// poll has landed.
    var hasSyncReading: Bool { syncStatus.tipBlockNumber > 0 }

    /// The last sync failure worth telling the user about.
    var syncError: String? { syncIsForThisWallet ? sync?.lastError : nil }

    /// Shown once after the light client set an unreadable store aside.
    var storeResetNotice: String? { sync?.storeResetNotice }

    // MARK: - Connection

    /// What the card says once there is no scan progress to show: "Synced"
    /// only when the peer reads do not say otherwise (#657).
    /// Without a light client (tests, previews) there is nothing to doubt.
    var connection: PeerOutage.Connection { lightClient?.connection ?? .connected }

    var isOffline: Bool { connection == .offline }

    /// Peers are read while the screen is up; see ``LightClientService/pollPeers()``.
    func pollPeers() async {
        await lightClient?.pollPeers()
    }

    // MARK: - Balance

    /// The wallet's spendable balance, cached-first.
    var balance: BalanceStatus { syncIsForThisWallet ? (sync?.balance ?? BalanceStatus()) : BalanceStatus() }

    /// The balance as the card draws it in the device's number format, e.g.
    /// `"12,345.60 CKB"` in en_US and `"12.345,60 CKB"` in es_ES.
    ///
    /// Formatted by the shared core from shannons, never through a Swift
    /// `Double`: a balance the user cannot reconcile against an explorer is
    /// worse than no balance.
    var balanceText: String { "\(balance.formatted(amountLocale.current)) CKB" }

    /// True while the number on screen came out of the cache and the live read
    /// has not answered yet. The card puts a quiet line under the number.
    var isBalanceCached: Bool { balance.hasValue && balance.isCached }

    /// The line under the number, or nil for none. Offline it names the block
    /// the balance itself is complete to.
    var balanceCaption: String? {
        guard hasBalance else { return nil }
        if isOffline, let block = balance.asOfBlock {
            return HomeCopy.lastKnownBalance(asOfBlock: block.formatted())
        }
        return isBalanceCached ? HomeCopy.lastKnownBalance : nil
    }

    /// False until any balance read lands, which is what lets the card tell
    /// "nothing yet" from a real zero.
    var hasBalance: Bool { balance.hasValue }

    /// The fiat value under the balance, or nil for no line. Only ever priced
    /// from the balance on screen, and never in its way.
    var fiatLine: String? {
        fiatPrice?.line(shannons: balance.shannons, hasBalance: hasBalance, locale: amountLocale.current)
    }

    /// Keeps the price fresh while the screen is up.
    func watchFiatPrice() async {
        await fiatPrice?.refreshWhileVisible()
    }

    /// Re-read the balance. The view calls it on appear; the sync poll calls it
    /// itself after every reading that moved.
    func refreshBalance() {
        sync?.refreshBalance()
    }

    /// The history refresh the Activity list runs on its own pull, or nil
    /// where there is none (tests and previews).
    private let refreshHistory: (@MainActor () async -> Void)?

    /// How many times the user has pulled Home down to refresh. Read by the UI
    /// tests, which cannot see the balance read it starts.
    private(set) var pullRefreshCount = 0

    /// Pull to refresh: the same re-read the screen does on appear, awaited so
    /// the spinner lasts as long as the balance read does. Safe while a read
    /// is already running: that read is joined, not started again.
    func pullToRefresh() async {
        pullRefreshCount += 1
        refresh()
        // History is refreshed beside the balance, exactly as Activity's own
        // pull does it, and the spinner waits for both.
        let history = Task { await self.refreshHistory?() }
        await sync?.refreshBalanceAndWait()
        await history.value
    }

    /// Run sync activation again. What the card's Retry does after the light
    /// client failed to start.
    func retrySync() {
        sync?.retry()
    }

    /// Apply a sync mode the user picked in the sheet. A pending restore
    /// hint is dropped once any choice is applied: the user chose instead.
    func chooseSyncMode(_ mode: SyncMode, customBlockHeight: Int64?) async -> Bool {
        guard let sync else { return false }
        let applied = await sync.choose(mode: mode, customBlockHeight: customBlockHeight)
        if applied { restoreHint?.clear() }
        return applied
    }

    // MARK: - Restore hint (#559)

    /// The hint waiting for this wallet, only while it still has no sync
    /// mode: once one is chosen the hint has nothing left to decide.
    private var pendingRestoreHint: PendingRestoreHint? {
        guard needsSyncMode else { return nil }
        return restoreHint?.pending(for: walletId)
    }

    /// The start a verified hint offers.
    var restoreHintStart: RestoreHintStart? {
        guard case .ready(let start) = pendingRestoreHint?.verification else { return nil }
        return start
    }

    /// Why the picked hint was not used. The normal choices stay available.
    var restoreHintRejection: String? {
        guard case .rejected(let reason) = pendingRestoreHint?.verification else { return nil }
        return reason.message
    }

    /// True while "Start restore" is applying a hint's start. Home disables
    /// its sync choices meanwhile and Settings hides Sync options, so no
    /// second choice can race the one being applied.
    private(set) var isApplyingRestoreHint = false

    /// "Start restore": applies the hint's start exactly as a manual pick
    /// would, CUSTOM at the start height, or FULL_HISTORY when it is block 0.
    /// Nothing else from the file is applied, and no safety flag is set.
    func applyRestoreHint() async -> Bool {
        guard !isApplyingRestoreHint, let start = restoreHintStart else { return false }
        isApplyingRestoreHint = true
        defer { isApplyingRestoreHint = false }
        return await chooseSyncMode(start.syncMode, customBlockHeight: start.customHeight)
    }

    // MARK: - Address

    /// The address as the shell shows it: head, ellipsis, tail. A CKB address
    /// is too long to read on a phone, and the two ends are what a user checks
    /// against another screen.
    var shortAddress: String { Self.shortened(address) }

    static let headLength = 12
    static let tailLength = 8

    /// Short form of `address`. Anything no longer than the two ends put
    /// together comes back whole: abbreviating it would hide characters
    /// without making the line any shorter.
    static func shortened(_ address: String) -> String {
        guard address.count > headLength + tailLength else { return address }
        return "\(address.prefix(headLength))...\(address.suffix(tailLength))"
    }
}

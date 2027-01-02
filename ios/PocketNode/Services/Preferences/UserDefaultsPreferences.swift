import Foundation
@preconcurrency import PocketNodeCore

/// `UserDefaults`-backed implementation of every `core.prefs` domain from the
/// shared KMP module (`android/shared/.../core/prefs/{Sync,Ui,Network,AppState}Preferences.kt`).
///
/// Mirrors the Android implementation,
/// `android/app/.../data/wallet/WalletPreferences.kt`, key for key: the same
/// key strings (documented next to each one below), the same defaults, and
/// the same per-network / per-wallet suffix scheme. A `network: NetworkType?`
/// parameter follows the Kotlin convention: `nil` means "the currently
/// selected network". A `walletId: String?` parameter follows it too: `nil`
/// means "the network-wide value", non-`nil` means "this wallet's value".
///
/// Nothing secret lives here. Wallet key material stays in
/// `Services/Keys/WalletKeyStore`, backed by the Keychain and the Secure
/// Enclave.
final class UserDefaultsPreferences: SyncPreferences, UiPreferences, NetworkPreferences, AppStatePreferences, NotificationPreferences, NetworkServicesPreferences {
    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    /// Narrow live read handle for the pre-signing check on a Kotlin thread.
    func selectedNetworkReader() -> NetworkSelectionReader {
        NetworkSelectionReader(defaults: defaults, key: Keys.selectedNetwork)
    }

    // MARK: - Network selection (global, not namespaced)
    // Android key: "selected_network"

    func getSelectedNetwork() -> NetworkType {
        guard let raw = defaults.string(forKey: Keys.selectedNetwork),
              let network = Self.networkType(named: raw) else {
            return BetaDefaults.defaultNetwork
        }
        return network
    }

    /// Must flush synchronously (shared contract): the caller may act on a
    /// process-restart-equivalent state change right after this returns.
    func setSelectedNetwork(network: NetworkType) {
        defaults.set(network.name, forKey: Keys.selectedNetwork)
        defaults.set(network.name, forKey: Keys.backgroundNetworkMarker)
        defaults.synchronize()
    }

    // MARK: - Pending network switch (iOS only)

    /// The network the user chose to switch to, applied at the next launch.
    /// The Rust bridge fixes the network for the life of the process and iOS
    /// cannot relaunch itself, so the choice waits here. Writing it leaves
    /// `selected_network` and the background marker alone: both must keep
    /// naming the network the running node is on.
    func getPendingNetwork() -> NetworkType? {
        defaults.string(forKey: Keys.pendingNetwork).flatMap { Self.networkType(named: $0) }
    }

    func setPendingNetwork(_ network: NetworkType) {
        defaults.set(network.name, forKey: Keys.pendingNetwork)
        defaults.synchronize()
    }

    func clearPendingNetwork() {
        defaults.removeObject(forKey: Keys.pendingNetwork)
        defaults.synchronize()
    }

    /// The network saved as selected, or nil when none is saved or the
    /// defaults cannot be read. Unlike ``getSelectedNetwork()`` it never
    /// answers the default network instead.
    func storedSelectedNetwork() -> NetworkType? {
        defaults.string(forKey: Keys.selectedNetwork).flatMap { Self.networkType(named: $0) }
    }

    /// Makes a pending choice the selected network. For the start of a launch
    /// only, before anything reads the network. Does nothing without a valid
    /// pending name, which is also what unreadable defaults (a launch before
    /// the first unlock) answer, so the choice waits for a later launch.
    ///
    /// The selection is written before the pending key goes: a process killed
    /// in between promotes the same value again next time.
    func promotePendingNetwork() {
        guard let target = getPendingNetwork() else { return }
        setSelectedNetwork(network: target)
        clearPendingNetwork()
    }

    // MARK: - Sync mode
    // Android key: "sync_mode", namespaced per network / wallet.

    func getSyncModeOrNull(network: NetworkType?, walletId: String?) -> SyncMode? {
        let key = self.key(Keys.syncMode, network: network, walletId: walletId)
        guard let raw = defaults.string(forKey: key) else { return nil }
        return Self.syncMode(named: raw)
    }

    /// Defaults to `.newWallet` when nothing is explicitly stored. A fresh
    /// wallet has no past activity to find, and defaulting to `.recent` here
    /// would silently kick off an unrequested 30-day re-scan.
    func getSyncMode(network: NetworkType?, walletId: String?) -> SyncMode {
        getSyncModeOrNull(network: network, walletId: walletId) ?? .theNewWallet
    }

    func setSyncMode(mode: SyncMode, network: NetworkType?, walletId: String?) {
        let key = self.key(Keys.syncMode, network: network, walletId: walletId)
        defaults.set(mode.name, forKey: key)
    }

    // MARK: - Custom block height
    // Android key: "custom_block_height", namespaced per network / wallet.

    func getCustomBlockHeight(network: NetworkType?, walletId: String?) -> KotlinLong? {
        let key = self.key(Keys.customBlockHeight, network: network, walletId: walletId)
        guard let number = defaults.object(forKey: key) as? NSNumber else { return nil }
        return KotlinLong(longLong: number.int64Value)
    }

    func setCustomBlockHeight(height: KotlinLong?, network: NetworkType?, walletId: String?) {
        let key = self.key(Keys.customBlockHeight, network: network, walletId: walletId)
        if let height {
            defaults.set(height.int64Value, forKey: key)
        } else {
            defaults.removeObject(forKey: key)
        }
    }

    // MARK: - Initial sync
    // Android key: "initial_sync_completed", namespaced per network / wallet.

    func hasCompletedInitialSync(network: NetworkType?, walletId: String?) -> Bool {
        defaults.bool(forKey: key(Keys.initialSyncCompleted, network: network, walletId: walletId))
    }

    func setInitialSyncCompleted(completed: Bool, network: NetworkType?, walletId: String?) {
        defaults.set(completed, forKey: key(Keys.initialSyncCompleted, network: network, walletId: walletId))
    }

    // MARK: - Zero-live-cell rescue rescan (#332 parity)
    // Android key: "zero_cell_rescan_done", namespaced per wallet+network.

    func isZeroCellRescanDone(walletId: String, network: NetworkType?) -> Bool {
        defaults.bool(forKey: walletKey(walletId, network: network, key: Keys.zeroCellRescanDone))
    }

    func setZeroCellRescanDone(walletId: String, network: NetworkType?) {
        defaults.set(true, forKey: walletKey(walletId, network: network, key: Keys.zeroCellRescanDone))
    }

    func clearZeroCellRescanDone(walletId: String, network: NetworkType?) {
        defaults.removeObject(forKey: walletKey(walletId, network: network, key: Keys.zeroCellRescanDone))
    }

    // MARK: - Background sync (global, not per-network)
    // Android keys: "background_sync_enabled", "last_synced_at_ms".
    // Default OFF, matching Android (#116): background sync needs an
    // explicit opt-in gated on OS permission, not a default-on switch.

    func isBackgroundSyncEnabled() -> Bool {
        defaults.bool(forKey: Keys.backgroundSyncEnabled)
    }

    func setBackgroundSyncEnabled(enabled: Bool) {
        defaults.set(enabled, forKey: Keys.backgroundSyncEnabled)
        defaults.synchronize()
    }

    /// Wall-clock of the last observed sync progress (#286 parity). 0 = never synced.
    func getLastSyncedAt() -> Int64 {
        Int64(defaults.integer(forKey: Keys.lastSyncedAt))
    }

    func setLastSyncedAt(timestampMs: Int64) {
        defaults.set(timestampMs, forKey: Keys.lastSyncedAt)
    }

    // MARK: - Sync strategy (M3 multi-wallet)
    // Android key: "sync_strategy". Default ALL_WALLETS.

    func getSyncStrategy() -> SyncStrategy {
        guard let raw = defaults.string(forKey: Keys.syncStrategy),
              let strategy = Self.syncStrategy(named: raw) else {
            return .allWallets
        }
        return strategy
    }

    func setSyncStrategy(strategy: SyncStrategy) {
        defaults.set(strategy.name, forKey: Keys.syncStrategy)
    }

    // MARK: - Gap-limit signature detection (#382 parity)
    // Android keys: "gap_limit_signal", "gap_limit_banner_dismissed", namespaced per network / wallet.

    func isGapLimitSignalDetected(network: NetworkType?, walletId: String?) -> Bool {
        defaults.bool(forKey: key(Keys.gapLimitSignal, network: network, walletId: walletId))
    }

    func setGapLimitSignalDetected(detected: Bool, network: NetworkType?, walletId: String?) {
        defaults.set(detected, forKey: key(Keys.gapLimitSignal, network: network, walletId: walletId))
    }

    // MARK: - Theme
    // Android key: "theme_mode". Default SYSTEM.

    func getThemeMode() -> ThemeMode {
        guard let raw = defaults.string(forKey: Keys.themeMode),
              let mode = Self.themeMode(named: raw) else {
            return .system
        }
        return mode
    }

    func setThemeMode(mode: ThemeMode) {
        defaults.set(mode.name, forKey: Keys.themeMode)
    }

    // MARK: - Sync coachmark (first-run education, global)
    // Android key: "sync_coachmark_seen".

    func hasSeenSyncCoachmark() -> Bool {
        defaults.bool(forKey: Keys.syncCoachmarkSeen)
    }

    func markSyncCoachmarkSeen() {
        defaults.set(true, forKey: Keys.syncCoachmarkSeen)
    }

    // MARK: - Home staleness pill (#286 parity) — dismissal is permanent, not a nag.
    // Android key: "bg_sync_pill_dismissed".

    func isBgSyncPillDismissed() -> Bool {
        defaults.bool(forKey: Keys.bgSyncPillDismissed)
    }

    func setBgSyncPillDismissed() {
        defaults.set(true, forKey: Keys.bgSyncPillDismissed)
    }

    func isGapLimitBannerDismissed(network: NetworkType?, walletId: String?) -> Bool {
        defaults.bool(forKey: key(Keys.gapLimitBannerDismissed, network: network, walletId: walletId))
    }

    func setGapLimitBannerDismissed(network: NetworkType?, walletId: String?) {
        defaults.set(true, forKey: key(Keys.gapLimitBannerDismissed, network: network, walletId: walletId))
    }

    // MARK: - Bulk send (founder easter egg)
    // Android keys: "bulk_send_unlocked", "bulk_tx_hashes".

    func isBulkSendUnlocked() -> Bool {
        defaults.bool(forKey: Keys.bulkSendUnlocked)
    }

    func setBulkSendUnlocked(unlocked: Bool) {
        defaults.set(unlocked, forKey: Keys.bulkSendUnlocked)
    }

    func isBulkTxHash(hash: String) -> Bool {
        (defaults.array(forKey: Keys.bulkTxHashes) as? [String])?.contains(hash) == true
    }

    func addBulkTxHash(hash: String) {
        let current = (defaults.array(forKey: Keys.bulkTxHashes) as? [String]) ?? []
        guard !current.contains(hash) else { return }
        defaults.set(current + [hash], forKey: Keys.bulkTxHashes)
    }

    // MARK: - Active wallet (M3 multi-wallet)
    // Android key: "active_wallet_id".
    //
    // Unused on iOS: `wallet.json`'s `activeWalletId` is the truth (see
    // `WalletStore`), written in the same atomic write as the list. These
    // exist only because `AppStatePreferences` declares them; nothing in the
    // app may call them (a source-guard test checks).

    func getActiveWalletId() -> String? {
        defaults.string(forKey: Keys.activeWalletId)
    }

    func setActiveWalletId(walletId: String) {
        defaults.set(walletId, forKey: Keys.activeWalletId)
    }

    func clearActiveWalletId() {
        defaults.removeObject(forKey: Keys.activeWalletId)
    }

    // MARK: - App version (#370 parity)
    // Android key: "last_seen_version_code". 0 = never recorded (fresh install).

    func getLastSeenVersionCode() -> Int32 {
        Int32(defaults.integer(forKey: Keys.lastSeenVersionCode))
    }

    func setLastSeenVersionCode(code: Int32) {
        defaults.set(Int(code), forKey: Keys.lastSeenVersionCode)
        defaults.synchronize()
    }

    // MARK: - Database maintenance
    // Android key: "last_vacuum_at".

    func getLastVacuumAt() -> Int64 {
        Int64(defaults.integer(forKey: Keys.lastVacuumAt))
    }

    func setLastVacuumAt(timestampMs: Int64) {
        defaults.set(timestampMs, forKey: Keys.lastVacuumAt)
    }

    // MARK: - Auth settings (iOS-only members, global)
    //
    // Android keeps these two in a separate `ckb_auth_settings` prefs file
    // owned by `data/auth/AuthManager.kt`, not in `WalletPreferences`, so
    // there is no shared `core.prefs` interface to implement here. The key
    // names are Android's all the same, so a future shared `AuthPreferences`
    // can adopt both sides without a migration.
    //
    // Both default off: a user who has never opted in is not silently signed
    // up to unlock with their face, and `auth_before_send` is an extra
    // confirmation step that has to be asked for.

    /// Whether Face ID / Touch ID may unlock the app. Android key:
    /// "biometric_enabled".
    var isBiometricEnabled: Bool {
        get { defaults.bool(forKey: Keys.biometricEnabled) }
        set { defaults.set(newValue, forKey: Keys.biometricEnabled) }
    }

    /// Whether a send has to be re-authenticated. Android key:
    /// "auth_before_send".
    var isAuthBeforeSendEnabled: Bool {
        get { defaults.bool(forKey: Keys.authBeforeSend) }
        set { defaults.set(newValue, forKey: Keys.authBeforeSend) }
    }

    // MARK: - Erasing the wallets' settings

    /// The per-wallet setting names, each stored as `<walletId>_<network>_<name>`.
    private static let perWalletSettings = [
        Keys.syncMode, Keys.customBlockHeight, Keys.initialSyncCompleted, Keys.zeroCellRescanDone,
        Keys.gapLimitSignal, Keys.gapLimitBannerDismissed,
    ]

    /// Removes every per-wallet setting of every wallet on both networks, by
    /// key shape rather than by id: its sync mode, custom height,
    /// initial-sync flag, rescan flag and the gap-limit flags. For Forgot
    /// PIN, which may run again after the list that named the ids is gone.
    /// Network-wide (`<network>_<name>`) and app-wide settings are kept.
    func clearAllWalletSettings() {
        let suffixes = [NetworkType.mainnet, NetworkType.testnet].flatMap { network in
            Self.perWalletSettings.map { "_\(network.name.lowercased())_\($0)" }
        }
        for key in defaults.dictionaryRepresentation().keys {
            guard let suffix = suffixes.first(where: { key.hasSuffix($0) }),
                  key.count > suffix.count
            else { continue }
            defaults.removeObject(forKey: key)
        }
    }

    /// Removes one wallet's per-wallet settings on both networks, by the
    /// EXACT keys (`<walletId>_<network>_<name>` for each name in the list),
    /// never by prefix: one id can be a prefix of another, and a prefix match
    /// would clear a different wallet's settings. A blank id clears nothing.
    func clearWalletSettings(walletId: String) {
        guard !walletId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        for network in [NetworkType.mainnet, NetworkType.testnet] {
            for name in Self.perWalletSettings {
                defaults.removeObject(forKey: walletKey(walletId, network: network, key: name))
            }
        }
    }

    // MARK: - Light-client scripts to clear

    /// Whether the light client on `network` may still hold erased wallets'
    /// scripts, so the next time its node is ready the registered set must
    /// be replaced (a wallet's registration) or emptied. Set by Forgot PIN
    /// for both networks; not wallet data, so the erase never clears it.
    func isScriptClearPending(network: NetworkType) -> Bool {
        defaults.bool(forKey: Self.scriptClearKey(network))
    }

    func setScriptClearPending(_ pending: Bool, network: NetworkType) {
        defaults.set(pending, forKey: Self.scriptClearKey(network))
    }

    private static func scriptClearKey(_ network: NetworkType) -> String {
        "\(network.name.lowercased())_\(Keys.scriptClearPending)"
    }

    // MARK: - Per-network / per-wallet key helpers

    private func key(_ base: String, network: NetworkType?, walletId: String?) -> String {
        let net = network ?? getSelectedNetwork()
        if let walletId {
            return walletKey(walletId, network: net, key: base)
        }
        return "\(net.name.lowercased())_\(base)"
    }

    private func walletKey(_ walletId: String, network: NetworkType?, key: String) -> String {
        let net = network ?? getSelectedNetwork()
        return "\(walletId)_\(net.name.lowercased())_\(key)"
    }

    // MARK: - Enum <-> Kotlin name lookups
    // `NetworkType`, `SyncMode`, `SyncStrategy` and `ThemeMode` are Kotlin
    // enum classes bridged in as `KotlinEnum` subclasses; `.name` is the
    // original Kotlin constant name (e.g. "NEW_WALLET"), independent of the
    // Swift-visible case label (e.g. `.theNewWallet`).

    private static func networkType(named name: String) -> NetworkType? {
        NetworkType.entries.first { $0.name == name }
    }

    private static func syncMode(named name: String) -> SyncMode? {
        SyncMode.entries.first { $0.name == name }
    }

    private static func syncStrategy(named name: String) -> SyncStrategy? {
        SyncStrategy.entries.first { $0.name == name }
    }

    private static func themeMode(named name: String) -> ThemeMode? {
        ThemeMode.entries.first { $0.name == name }
    }

    // MARK: - Key names
    // One place per key string, mirroring the `companion object` constants in
    // `WalletPreferences.kt`. No migration constants here: iOS has no legacy
    // un-namespaced prefs to migrate from.

    // MARK: - Wallet event notifications (global, default off)
    // Android keys: "event_notifications_enabled", "event_notifications_asked",
    // "event_notifications_card_dismissed"

    func isEventNotificationsEnabled() -> Bool {
        defaults.bool(forKey: Keys.eventNotificationsEnabled)
    }

    func setEventNotificationsEnabled(enabled: Bool) {
        defaults.set(enabled, forKey: Keys.eventNotificationsEnabled)
    }

    func hasAskedEventNotifications() -> Bool {
        defaults.bool(forKey: Keys.eventNotificationsAsked)
    }

    func markEventNotificationsAsked() {
        defaults.set(true, forKey: Keys.eventNotificationsAsked)
    }

    func isEventNotificationsCardDismissed() -> Bool {
        defaults.bool(forKey: Keys.eventNotificationsCardDismissed)
    }

    func dismissEventNotificationsCard() {
        defaults.set(true, forKey: Keys.eventNotificationsCardDismissed)
    }

    // MARK: - Network services (global)
    // Android key: "network_service_price_enabled". Default on.

    func isPriceServiceEnabled() -> Bool {
        defaults.object(forKey: Keys.priceServiceEnabled) == nil || defaults.bool(forKey: Keys.priceServiceEnabled)
    }

    func setPriceServiceEnabled(enabled: Bool) {
        defaults.set(enabled, forKey: Keys.priceServiceEnabled)
    }

    // MARK: - Background network marker (iOS only)

    /// The network recorded the last time one was selected, or when the user
    /// opted in to wallet notifications. nil when nothing was recorded or the
    /// defaults cannot be read. The background handlers compare it with the
    /// network their node is on, because ``getSelectedNetwork()`` answers
    /// the default network when it cannot read the defaults.
    var backgroundNetworkMarker: NetworkType? {
        guard let raw = defaults.string(forKey: Keys.backgroundNetworkMarker) else { return nil }
        return Self.networkType(named: raw)
    }

    /// Puts wallet notifications back to "never asked": the opt-in, the asked flag, the Home
    /// card's dismissal and the network marker. Forgot PIN calls it (Android's factory reset does
    /// the same), so the next wallet on this iPhone is not enrolled without a new consent.
    func resetEventNotifications() {
        defaults.removeObject(forKey: Keys.eventNotificationsEnabled)
        defaults.removeObject(forKey: Keys.eventNotificationsAsked)
        defaults.removeObject(forKey: Keys.eventNotificationsCardDismissed)
        defaults.removeObject(forKey: Keys.backgroundNetworkMarker)
    }

    /// Records the currently selected network as the one background runs may
    /// use. Called when the user opts in.
    func recordBackgroundNetwork() {
        defaults.set(getSelectedNetwork().name, forKey: Keys.backgroundNetworkMarker)
    }

    private enum Keys {
        static let backgroundNetworkMarker = "bg_network_marker"
        static let priceServiceEnabled = "network_service_price_enabled"
        static let eventNotificationsEnabled = "event_notifications_enabled"
        static let eventNotificationsAsked = "event_notifications_asked"
        static let eventNotificationsCardDismissed = "event_notifications_card_dismissed"
        static let selectedNetwork = "selected_network"
        /// iOS only: a network switch waiting for the next launch.
        static let pendingNetwork = "pending_network"
        static let lastSeenVersionCode = "last_seen_version_code"
        static let syncMode = "sync_mode"
        static let customBlockHeight = "custom_block_height"
        static let initialSyncCompleted = "initial_sync_completed"
        static let zeroCellRescanDone = "zero_cell_rescan_done"
        static let activeWalletId = "active_wallet_id"
        static let syncStrategy = "sync_strategy"
        static let themeMode = "theme_mode"
        static let bulkSendUnlocked = "bulk_send_unlocked"
        static let bulkTxHashes = "bulk_tx_hashes"
        static let backgroundSyncEnabled = "background_sync_enabled"
        static let lastSyncedAt = "last_synced_at_ms"
        static let bgSyncPillDismissed = "bg_sync_pill_dismissed"
        static let gapLimitSignal = "gap_limit_signal"
        static let gapLimitBannerDismissed = "gap_limit_banner_dismissed"
        static let lastVacuumAt = "last_vacuum_at"
        static let syncCoachmarkSeen = "sync_coachmark_seen"
        /// iOS only: the erase's pending light-client script clear.
        static let scriptClearPending = "script_clear_pending"
        // Android's `AuthManager` keys, kept verbatim.
        static let biometricEnabled = "biometric_enabled"
        static let authBeforeSend = "auth_before_send"
    }
}

/// The network a fresh install starts on, used when no choice has been saved.
/// Community beta builds start on testnet so testers cannot lose real CKB. The
/// planned in-app network switch revisits this default; a saved choice
/// always wins over it.
enum BetaDefaults {
    static let defaultNetwork: NetworkType = .testnet
}

/// Only reads one UserDefaults key. UserDefaults synchronizes concurrent reads/writes;
/// this handle does not expose preference mutations or the owner's other operations.
struct NetworkSelectionReader: @unchecked Sendable {
    fileprivate let defaults: UserDefaults
    fileprivate let key: String
    func read() -> String { defaults.string(forKey: key) ?? BetaDefaults.defaultNetwork.name }
}

extension UserDefaultsPreferences: EventNotificationSettings {
    var eventNotificationsEnabled: Bool { isEventNotificationsEnabled() }
}

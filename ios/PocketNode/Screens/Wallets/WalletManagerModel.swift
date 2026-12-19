import Foundation

/// Where a line of words from an outcome belongs. Each screen shows only its
/// own, so a refusal in the switcher never lingers on the list or a detail.
enum MessageSurface: Hashable {
    case switcher
    case list
    case detail(String)
}

/// Backs the Wallets screen, its detail and the Home chip's switcher sheet.
///
/// Keeps no copy of the list that outlives an outcome: every switch, rename
/// and bring-back ends in ``reload()``, which reads the store again, and the
/// rows are keyed by wallet id so a reorder never moves a row under a tap.
@MainActor
@Observable
final class WalletManagerModel {
    private(set) var rows: [WalletEntry] = []
    /// Wallets with keys on this iPhone and no record.
    private(set) var found: [WalletKeyID] = []
    /// True once the first read has landed, so the screen does not flash
    /// "nothing" before it knows.
    private(set) var hasLoaded = false

    /// The wallet whose rename or bring-back is running.
    private(set) var busyId: String?

    /// A restore waiting for the switcher sheet to finish closing: a sheet
    /// cannot open over one that is still on its way out.
    var deferredRestore: (record: WalletRecord, health: KeyHealth)?

    private var messages: [MessageSurface: String] = [:]

    private let manager: WalletManager
    /// Switches to a wallet (the first argument) when the active one is still
    /// the second, and runs the after-change routine. Answers a line to show,
    /// nil when it worked or needs no words.
    private let switchTo: @MainActor (String, String) async -> String?
    /// Opens the restore for a wallet whose keys need it, without switching.
    private let restore: @MainActor (WalletRecord, KeyHealth) -> Void
    /// Removes wallets and answers what the sheet shows first. Nil in a model
    /// built without removal.
    private let remover: WalletRemover?
    /// Runs after the ACTIVE wallet was removed and another is active: the
    /// root's after-change routine, then the wait for that wallet's
    /// activation. The argument is the new active wallet's id (empty when it
    /// could not be read); the answer is false when the wait for the
    /// activation ran out.
    private let afterActiveRemoved: @MainActor (_ newActiveId: String, _ removedId: String) async -> Bool
    /// Finds accounts with past activity and restores them. Nil in a model
    /// built without discovery.
    private let discovery: AccountDiscovery?

    /// Accounts of a listed wallet that discovery found and that are not yet
    /// listed or pending: the banner. Rebuilt on every ``reload()``.
    private(set) var foundBanners: [FoundAccounts] = []
    /// Listed wallets with a recovery phrase and no candidate on record:
    /// they offer "Scan for accounts".
    private(set) var scanNeeded: Set<String> = []
    /// The wallet whose found accounts are being restored.
    private(set) var restoringParentId: String?
    /// The wallet being scanned.
    private(set) var scanningParentId: String?

    init(
        manager: WalletManager,
        switchTo: @escaping @MainActor (String, String) async -> String?,
        restore: @escaping @MainActor (WalletRecord, KeyHealth) -> Void,
        remover: WalletRemover? = nil,
        afterActiveRemoved: @escaping @MainActor (_ newActiveId: String, _ removedId: String) async -> Bool = { _, _ in true },
        discovery: AccountDiscovery? = nil
    ) {
        self.manager = manager
        self.switchTo = switchTo
        self.restore = restore
        self.remover = remover
        self.afterActiveRemoved = afterActiveRemoved
        self.discovery = discovery
    }

    // MARK: - Discovery

    /// Rebuilds only the banners and the scan offers, for a screen that is
    /// already showing (a candidate can turn FOUND while it is open).
    func reloadDiscovery() async {
        guard let discovery, restoringParentId == nil else { return }
        let currentRows = rows
        let banners = await discovery.banners()
        var needing: Set<String> = []
        for row in currentRows where WalletManagerModel.canHaveAccounts(row) {
            if await discovery.needsScan(row.record) { needing.insert(row.id) }
        }
        guard restoringParentId == nil else { return }
        foundBanners = banners
        scanNeeded = needing
    }

    /// "Restore" on a found-accounts banner: one prompt for the wallet's
    /// phrase, then every found account is added as a non-active wallet.
    func restoreFound(parentId: String) async {
        guard let discovery, restoringParentId == nil else { return }
        restoringParentId = parentId
        defer { restoringParentId = nil }
        messages[.list] = nil
        let outcome = await discovery.restore(parentId: parentId)
        messages[.list] = WalletsCopy.discoveryMessage(for: outcome, scanning: false)
        await reload()
    }

    /// "Scan for accounts" on a wallet with none on record.
    func scanForAccounts(parentId: String) async {
        guard let discovery, scanningParentId == nil else { return }
        scanningParentId = parentId
        defer { scanningParentId = nil }
        messages[.detail(parentId)] = nil
        let outcome = await discovery.scan(parentId: parentId)
        messages[.detail(parentId)] = WalletsCopy.discoveryMessage(for: outcome, scanning: true)
        await reload()
    }

    // MARK: - Removal

    /// What the remove sheet shows for `id`, or nil when it is not listed.
    func removalPreview(id: String) async -> RemovalPreview? {
        await remover?.preview(id: id)
    }

    /// Removes the wallet `preview` described. An active wallet's removal
    /// hands to the root's after-change routine before the cleanup runs, so
    /// the sync layer has moved off the wallet before its rows are purged.
    func remove(_ preview: RemovalPreview) async -> RemovalOutcome {
        guard let remover else { return .refused(.readOnlyList) }
        let id = preview.identity.id
        busyId = id
        defer { busyId = nil }
        // In a background task of its own, ended on every exit, so a removal
        // the user started finishes if the app is backgrounded meanwhile.
        // i18n-allow: a background task name for the system, never shown
        let outcome = await BackgroundTaskScope.run(name: "RemoveWallet") { () -> RemovalOutcome in
            let first = await remover.remove(id: id, identity: preview.identity)
            guard case .removed(activeChanged: true) = first else { return first }
            // The after-change routine always runs for an active removal,
            // even if the new active id cannot be read right now.
            let moved = await afterActiveRemoved(manager.activeId ?? "", id)
            return await remover.finishRemoval(id: id, activeChanged: true, syncMoved: moved)
        }
        await reload()
        return outcome
    }

    // MARK: - Messages

    func message(for surface: MessageSurface) -> String? {
        messages[surface]
    }

    func setMessage(_ text: String?, for surface: MessageSurface) {
        messages[surface] = text
    }

    /// Called when a screen goes away, so its line is not there next time.
    func clearMessage(for surface: MessageSurface) {
        messages[surface] = nil
    }

    // MARK: - Reading

    /// Reads the rows and the found keys again.
    func reload() async {
        let newRows = await manager.rows()
        let newFound = await manager.foundKeys()
        rows = newRows
        found = newFound
        if let discovery {
            foundBanners = await discovery.banners()
            var needing: Set<String> = []
            for row in newRows where WalletManagerModel.canHaveAccounts(row) {
                if await discovery.needsScan(row.record) { needing.insert(row.id) }
            }
            scanNeeded = needing
        }
        hasLoaded = true
    }

    func row(id: String) -> WalletEntry? {
        rows.first { $0.id == id }
    }

    /// The listed wallet a sub-account's recovery phrase belongs to.
    func parent(of row: WalletEntry) -> WalletEntry? {
        guard let parentId = row.record.parentWalletId else { return nil }
        return self.row(id: parentId)
    }

    /// The wallets an account can be derived from: a recovery phrase of their
    /// own and keys that work. In list order.
    var subAccountParents: [WalletEntry] {
        rows.filter { Self.canHaveAccounts($0) }
    }

    /// True for a wallet with a recovery phrase of its own (not an account
    /// itself) and usable keys.
    static func canHaveAccounts(_ row: WalletEntry) -> Bool {
        row.record.hasOwnPhrase && row.health == .usable
    }

    /// The sub-accounts of `row`, in account order.
    func children(of row: WalletEntry) -> [WalletEntry] {
        rows.filter { $0.record.parentWalletId == row.id }
    }

    // MARK: - Actions

    /// Switches to `id`, expecting the wallet that was active when the list
    /// was last shown: a change between showing and tapping reports stale
    /// instead of switching on a screen that is out of date. A target that
    /// needs its keys restored opens the restore instead and changes nothing.
    func open(_ id: String, surface: MessageSurface) async {
        let shownActive = rows.first { $0.isActive }?.id ?? ""
        messages[surface] = nil
        let text = await switchTo(id, shownActive)
        messages[surface] = text
        await reload()
    }

    /// "Restore" on a row that needs it: the restore for that record, with
    /// no switch.
    func restore(_ row: WalletEntry) {
        guard row.needsRestore, let health = row.health else { return }
        restore(row.record, health)
    }

    /// Renames `id`.
    func rename(id: String, to name: String) async -> RenameOutcome {
        busyId = id
        defer { busyId = nil }
        let outcome = await manager.rename(id: id, to: name)
        await reload()
        return outcome
    }

    /// "Bring back" on a found wallet.
    func bringBack(_ id: WalletKeyID) async {
        busyId = id.rawValue
        defer { busyId = nil }
        messages[.list] = nil
        switch await manager.bringBack(id) {
        case .brought: break
        case .legacyKeysPresent: messages[.list] = WalletsCopy.bringBackLegacy
        case .cancelled: break
        case .failed(let error):
            messages[.list] = error.flatMap { OnboardingViewModel.message(for: $0) } ?? WalletsCopy.bringBackFailed
        }
        await reload()
    }

    /// What the list says when it has nothing to draw.
    var isEmpty: Bool { hasLoaded && rows.isEmpty }
}

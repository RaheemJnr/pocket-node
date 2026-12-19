import Foundation
@preconcurrency import PocketNodeCore

/// What a sub-account needs from the sync layer and the discovery store when
/// it is created, kept apart from ``WalletCreator`` so the creator holds no
/// Room handle.
///
/// A sub-account copies its parent's sync choice (mode and custom height, on
/// both networks) before it is listed, so it never shows up without a start:
/// a wallet with no mode is never registered. It then copies the parent's
/// `sync_progress` row on the open network only for an account found by
/// discovery (its script was scanned alongside the parent's), so that
/// registration does not rescan a window already covered. A manual add copies
/// no progress: it registers from the copied mode's start. The two async
/// hooks default to doing nothing.
struct SubAccountSupport {
    let preferences: any SyncPreferences
    /// Starts a discovered account's `sync_progress` (open network) at the
    /// LOWER of the parent's saved height and where the account's own script
    /// scan got to (``DiscoveredProgress``): a candidate is found on its first
    /// matching transaction, which can be long before its scan reaches the
    /// parent's height. Copies nothing when that is unknown. Best effort: a
    /// failure leaves the child to sync from its copied mode's start.
    var copyProgress: @MainActor (_ parentId: String, _ childId: String, _ accountIndex: Int) async -> Void = { _, _, _ in }
    /// Remembers that `parentId` needs no "Scan for accounts": a wallet
    /// created here has no past activity to find, so it records no candidates
    /// and must not offer a scan for having none.
    var markScanNotNeeded: @MainActor (_ parentId: String) -> Void = { _ in }
    /// Marks the parent's discovery candidate at `accountIndex` as restored,
    /// on both networks. Best effort.
    var markCandidateRestored: @MainActor (_ parentId: String, _ accountIndex: Int) async -> Void = { _, _ in }
    /// Records a parent's discovery candidates (public lock args, state
    /// pending) on both networks. Insert-ignore, best effort: a failure
    /// leaves the parent to "Scan for accounts" later.
    var recordCandidates: @MainActor (_ parentId: String, _ candidates: [DiscoveryCandidate]) async -> Void = { _, _ in }
    /// The account indices of `parentId` the sync layer has found activity
    /// for, on the open network. Read again inside a restore, after the
    /// parent's prompt.
    var foundIndices: @MainActor (_ parentId: String) async -> [Int] = { _ in [] }
    /// Whether any candidate is recorded for `parentId` on the open network.
    var hasCandidates: @MainActor (_ parentId: String) async -> Bool = { _ in true }

    /// The parent's sync mode and custom height, copied to the child for both
    /// networks. A network on which the parent has no mode gets none: the
    /// child then waits for a choice exactly as its parent does.
    @MainActor
    func copySyncChoice(from parentId: String, to childId: String) {
        for network in [NetworkType.mainnet, NetworkType.testnet] {
            if let mode = preferences.getSyncModeOrNull(network: network, walletId: parentId) {
                preferences.setSyncMode(mode: mode, network: network, walletId: childId)
            }
            if let height = preferences.getCustomBlockHeight(network: network, walletId: parentId) {
                preferences.setCustomBlockHeight(height: height, network: network, walletId: childId)
            }
        }
    }
}

/// Where a new sub-account sits: under which wallet, at which account.
struct SubAccountPlacement {
    /// The parent as it was when the flow began; its identity (id, both
    /// addresses, creation time) is checked again right before the write.
    let parent: WalletRecord
    let accountIndex: Int

    /// `m/44'/309'/N'/0/0`.
    var derivationPath: String { "m/44'/309'/\(accountIndex)'/0/0" }

    /// The name an account gets when none is typed, before any suffix.
    var defaultName: String { SubAccountNames.shared.auto(index: Int32(accountIndex)) }
}

/// One account to create under a parent.
struct SubAccountRequest {
    let accountIndex: Int
    /// A typed name, or nil / blank for the default.
    let name: String?
    /// True for an account found by discovery, whose script was already
    /// scanned alongside its parent's: it takes the parent's progress. False
    /// for a manual add, which registers from the copied mode's start.
    var inheritsProgress = false
    /// True to skip this account, rather than fail, when the parent already
    /// has a listed or pending account at this index when its turn comes
    /// (a restore of several found accounts re-checks each one inside).
    var skipsIfPresent = false
}

/// One account slot a parent's recovery phrase can derive: only the public
/// lock args, never a key.
struct DiscoveryCandidate: Equatable, Sendable {
    /// 1 or more; account 0 is the parent itself.
    let accountIndex: Int
    /// The 0x-prefixed lock args of `m/44'/309'/N'/0/0`.
    let scriptArgs: String

    var derivationPath: String { "m/44'/309'/\(accountIndex)'/0/0" }
}

/// A candidate the sync layer found activity for.
struct FoundCandidate: Equatable, Sendable {
    let parentId: String
    let accountIndex: Int
}

/// Found accounts of one listed wallet that are not yet listed or pending.
struct FoundAccounts: Equatable, Identifiable {
    let parentId: String
    let parentName: String
    /// Ascending account indices.
    let indices: [Int]

    var id: String { parentId }
}

/// Which found candidates the Wallets screen still offers to restore.
enum AccountDiscoveryPlan {
    /// Account indices scanned per parent: 1 through 10. Account-axis only:
    /// iOS never records chain-axis slots, so a parent costs at most five
    /// registered scripts (the coordinator's cap) however many rows it has.
    static let candidateWindow = 10

    /// FOUND candidates of a LISTED phrase wallet, minus the indices already
    /// listed or pending as that wallet's accounts. A manual add of the same
    /// index therefore clears the banner by itself, and so does a found row
    /// whose account is already here; a parent that is not listed (removed,
    /// or another network's stale row) offers nothing. In list order.
    static func banners(
        found: [FoundCandidate],
        listed: [WalletRecord],
        pending: [WalletRecord]
    ) -> [FoundAccounts] {
        var result: [FoundAccounts] = []
        for parent in WalletListOrder.ordered(listed) where parent.hasOwnPhrase {
            let taken = Set((listed + pending).filter { $0.parentWalletId == parent.id }.map(\.accountIndex))
            let indices = Set(found.filter { $0.parentId == parent.id }.map(\.accountIndex))
                .filter { $0 >= 1 && !taken.contains($0) }
                .sorted()
            if !indices.isEmpty {
                result.append(FoundAccounts(parentId: parent.id, parentName: parent.name, indices: indices))
            }
        }
        return result
    }
}

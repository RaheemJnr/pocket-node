import Foundation

/// What a restore of found accounts, or a scan for accounts, came to.
enum DiscoveryOutcome: Equatable {
    /// This many accounts were added (non-active).
    case restored(Int)
    /// Every found account was already listed or pending. No prompt was shown.
    case nothingToRestore
    /// The slots were derived and recorded.
    case scanned
    /// The unlock prompt was dismissed. Silent; nothing was written.
    case cancelled
    /// Another wallet flow held the write lock past the wait.
    case busy
    /// Anything else. The screen turns the error into words.
    case failed(WalletCreationError?)
}

/// Account-axis discovery on the Wallets screen: the banner of accounts with
/// past activity, the one-prompt restore, and "Scan for accounts".
///
/// Reads wallet.json (the list and the pending-add journal) and the open
/// network's found candidates; derives and writes only through
/// ``WalletCreator``, which holds the write lock, asks for the parent's
/// phrase once and wipes it. Holds no key and no Room handle.
@MainActor
final class AccountDiscovery {
    private let walletStore: WalletStore
    private let creator: WalletCreator
    private let found: @MainActor () async -> [FoundCandidate]
    private let hasCandidates: @MainActor (String) async -> Bool

    /// - Parameters:
    ///   - found: the candidates found to have activity, on the open network.
    ///   - hasCandidates: whether any candidate is recorded for a wallet, on
    ///     the open network.
    init(
        walletStore: WalletStore,
        creator: WalletCreator,
        found: @escaping @MainActor () async -> [FoundCandidate],
        hasCandidates: @escaping @MainActor (String) async -> Bool
    ) {
        self.walletStore = walletStore
        self.creator = creator
        self.found = found
        self.hasCandidates = hasCandidates
    }

    /// The banners to show now: FOUND candidates of a listed wallet minus the
    /// indices already listed or pending as that wallet's accounts. Empty
    /// with no readable list.
    func banners() async -> [FoundAccounts] {
        let candidates = await found()
        guard case .loaded(let list, _) = walletStore.loadState() else { return [] }
        return AccountDiscoveryPlan.banners(found: candidates, listed: list.records, pending: walletStore.pendingAdds())
    }

    /// True for a wallet with its own phrase and nothing recorded for it: it
    /// was added while its list write failed, or imported before discovery
    /// existed. Offers "Scan for accounts".
    func needsScan(_ record: WalletRecord) async -> Bool {
        guard record.hasOwnPhrase, record.type == WalletCreator.typeMnemonic else { return false }
        return !(await hasCandidates(record.id))
    }

    /// Restores `parentId`'s found accounts: one lock wait, one prompt.
    func restore(parentId: String) async -> DiscoveryOutcome {
        #if DEBUG
        // `POCKETNODE_UITEST_RESTORE_DELAY_MS`: holds the restore so a UI
        // test can see the "Restoring..." state. Debug-only.
        if let raw = ProcessInfo.processInfo.environment["POCKETNODE_UITEST_RESTORE_DELAY_MS"], let ms = Int(raw) {
            try? await Task.sleep(for: .milliseconds(ms))
        }
        #endif
        do {
            let added = try await creator.restoreDiscoveredAccounts(parentId: parentId)
            return added.isEmpty ? .nothingToRestore : .restored(added.count)
        } catch {
            return Self.outcome(for: error)
        }
    }

    /// Derives and records `parentId`'s account slots, behind the prompt.
    func scan(parentId: String) async -> DiscoveryOutcome {
        do {
            try await creator.scanForAccounts(parentId: parentId)
            return .scanned
        } catch {
            return Self.outcome(for: error)
        }
    }

    private static func outcome(for error: Error) -> DiscoveryOutcome {
        guard let creation = error as? WalletCreationError else { return .failed(nil) }
        switch creation {
        case .walletChangeBusy:
            return .busy
        case .keyReadFailed(.authenticationCancelled), .keyStorageFailed(.authenticationCancelled):
            return .cancelled
        default:
            return .failed(creation)
        }
    }
}

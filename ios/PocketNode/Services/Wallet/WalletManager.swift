import Foundation

/// One wallet as the Wallets screen and the switcher draw it.
struct WalletEntry: Identifiable, Equatable {
    let record: WalletRecord
    /// "Parent › <account name>" for a sub-account, the plain name otherwise.
    let displayName: String
    let isActive: Bool
    /// The wallet's prompt-free key health, nil while it is not known.
    let health: KeyHealth?

    var id: String { record.id }

    /// A badge on the row.
    enum Badge: Equatable {
        case notBackedUp
        case needsRestore
    }

    /// "Not backed up" for a wallet with its own phrase that was never
    /// verified; "Needs restore" for keys that are absent, unusable or
    /// suspended. No restore badge while the health is unknown: a Keychain
    /// that cannot answer yet says nothing about the keys.
    var badges: [Badge] {
        var result: [Badge] = []
        if record.hasOwnPhrase && !record.mnemonicBackedUp { result.append(.notBackedUp) }
        if needsRestore { result.append(.needsRestore) }
        return result
    }

    /// True for health that a restore for this record fixes.
    var needsRestore: Bool {
        switch health {
        case .some(.absent), .some(.invalidated), .some(.suspended): return true
        case .some(.usable), .some(.unknown), .none: return false
        }
    }

    /// Whether this wallet has a parent that is also listed.
    var isSubAccount: Bool { record.parentWalletId != nil }
}

/// The order the Wallets screen lists wallets in.
enum WalletListOrder {
    /// Oldest first; every wallet followed by its sub-accounts by account
    /// index. Never active-first: a row must not jump under a tap. A
    /// sub-account whose parent is not listed stands as a wallet of its own,
    /// in creation order.
    static func ordered(_ records: [WalletRecord]) -> [WalletRecord] {
        let listed = Set(records.map(\.id))
        func isChild(_ record: WalletRecord) -> Bool {
            guard let parent = record.parentWalletId else { return false }
            return listed.contains(parent) && parent != record.id
        }
        let tops = records.enumerated()
            .filter { !isChild($0.element) }
            .sorted { ($0.element.createdAt, $0.offset) < ($1.element.createdAt, $1.offset) }
            .map(\.element)
        var result: [WalletRecord] = []
        for top in tops {
            result.append(top)
            let children = records.enumerated()
                .filter { isChild($0.element) && $0.element.parentWalletId == top.id }
                .sorted { ($0.element.accountIndex, $0.offset) < ($1.element.accountIndex, $1.offset) }
                .map(\.element)
            result.append(contentsOf: children)
        }
        return result
    }
}

/// What a rename came to.
enum RenameOutcome: Equatable {
    /// Saved under this (trimmed) name.
    case renamed(String)
    /// The name is the one it already had. Nothing was written.
    case unchanged
    /// Empty after trimming, or longer than 40 characters.
    case invalid
    /// Another listed wallet already has it (ignoring case).
    case duplicate
    /// The wallet is no longer listed.
    case removed
    /// Another wallet flow held the lock past the wait.
    case busy
    /// The list could not be written.
    case failed
}

/// What "Bring back" came to.
enum BringBackOutcome: Equatable {
    /// Listed again, under this record.
    case brought(WalletRecord)
    /// The legacy envelope is still on the iPhone: listing a second wallet
    /// beside it would stop it routing for the wallet it may belong to.
    case legacyKeysPresent
    /// The prompt was dismissed. Silent.
    case cancelled
    /// Anything else. The screen turns it into words; nil for an error that
    /// is not a wallet creation failure.
    case failed(WalletCreationError?)
}

/// The Wallets screen's reads and writes, apart from any view.
///
/// Reading is prompt-free. Writing a name takes the wallet write lock with a
/// wait of three seconds, so a tap stuck behind another flow's prompt
/// reports busy instead of landing minutes later (W1); the body is
/// synchronous, so the record checked is the record written (W2).
@MainActor
final class WalletManager {
    private let walletStore: WalletStore
    private let writeLock: WalletWriteLock
    private let health: @MainActor () async -> [LaunchGate.WalletHealth]
    private let unlisted: @MainActor () async -> Set<WalletKeyID>?
    private let adopt: @MainActor (WalletKeyID) async throws -> WalletRecord
    private let lockTimeout: Duration

    /// - Parameters:
    ///   - health: every listed wallet's prompt-free key health.
    ///   - unlisted: key ids with an envelope and no record, nil while the
    ///     Keychain cannot answer.
    ///   - adopt: lists a wallet from its unlisted keys (behind a prompt).
    init(
        walletStore: WalletStore,
        writeLock: WalletWriteLock,
        health: @escaping @MainActor () async -> [LaunchGate.WalletHealth],
        unlisted: @escaping @MainActor () async -> Set<WalletKeyID>?,
        adopt: @escaping @MainActor (WalletKeyID) async throws -> WalletRecord,
        lockTimeout: Duration = .seconds(3)
    ) {
        self.walletStore = walletStore
        self.writeLock = writeLock
        self.health = health
        self.unlisted = unlisted
        self.adopt = adopt
        self.lockTimeout = lockTimeout
    }

    // MARK: - Reading

    /// The active wallet's id now, or nil with no readable list.
    var activeId: String? { walletStore.load()?.id }

    /// The rows in list order with the active wallet marked, or empty with
    /// no readable list. Read fresh from the store every time.
    func rows() async -> [WalletEntry] {
        guard case .loaded = walletStore.loadState() else { return [] }
        let healthById = Dictionary(
            await health().map { ($0.record.id, $0.health) },
            uniquingKeysWith: { first, _ in first }
        )
        // The list may have moved while the Keychain answered.
        guard case .loaded(let current, _) = walletStore.loadState() else { return [] }
        return WalletListOrder.ordered(current.records).map { record in
            WalletEntry(
                record: record,
                displayName: WalletDisplayName.text(for: record, in: current.records),
                isActive: record.id == current.activeWalletId,
                health: healthById[record.id]
            )
        }
    }

    /// Wallets with keys on this iPhone and no record, in a stable order.
    /// Empty while the Keychain cannot answer.
    func foundKeys() async -> [WalletKeyID] {
        guard let ids = await unlisted() else { return [] }
        return ids.sorted { $0.rawValue < $1.rawValue }
    }

    // MARK: - Rename

    /// Renames `id`. The name is trimmed, 1 to 40 characters, and unique
    /// among the other listed wallets ignoring case.
    func rename(id: String, to raw: String) async -> RenameOutcome {
        do {
            return try await writeLock.withLock(timeout: lockTimeout) {
                renameLocked(id: id, to: raw)
            }
        } catch {
            return .busy
        }
    }

    /// Runs inside the lock, synchronously. Takes no lock itself.
    private func renameLocked(id: String, to raw: String) -> RenameOutcome {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else { return .failed }
        guard let current = list.records.first(where: { $0.id == id }) else { return .removed }
        // Its own name stays as it is, even where an older build let another
        // wallet share it: only a name being changed to is checked.
        if raw.trimmingCharacters(in: .whitespacesAndNewlines) == current.name { return .unchanged }
        let name: String
        switch WalletNames.check(raw, among: list.records, excluding: id) {
        case .ok(let trimmed): name = trimmed
        case .empty, .tooLong: return .invalid
        case .duplicate: return .duplicate
        }
        do {
            try walletStore.update(id: id) { $0.with(name: name) }
            return .renamed(name)
        } catch WalletStoreError.walletIdMismatch {
            return .removed
        } catch {
            return .failed
        }
    }

    // MARK: - Bring back

    /// Lists the wallet whose keys are on this iPhone without a record.
    func bringBack(_ id: WalletKeyID) async -> BringBackOutcome {
        do {
            return .brought(try await adopt(id))
        } catch WalletCreationError.keyStorageFailed(.migrationPending) {
            return .legacyKeysPresent
        } catch {
            let creation = error as? WalletCreationError
            if creation == .keyReadFailed(.authenticationCancelled)
                || creation == .keyStorageFailed(.authenticationCancelled) {
                return .cancelled
            }
            return .failed(creation)
        }
    }
}

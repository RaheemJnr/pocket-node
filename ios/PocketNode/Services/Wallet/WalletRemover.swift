import Foundation

/// The parts of a wallet record that say WHICH wallet it is: id, both
/// addresses and creation time. A rename changes none of them. The remove
/// sheet records this when it shows a wallet and the removal checks it again
/// under the lock, so a removal can never land on a different wallet than the
/// one the user confirmed.
struct WalletIdentity: Equatable, Sendable {
    let id: String
    let mainnetAddress: String
    let testnetAddress: String
    let createdAt: Int64

    init(_ record: WalletRecord) {
        id = record.id
        mainnetAddress = record.mainnetAddress
        testnetAddress = record.testnetAddress
        createdAt = record.createdAt
    }
}

/// Why a wallet cannot be removed.
enum RemovalBlocker: Equatable {
    /// The only wallet on this iPhone.
    case lastWallet
    /// Accounts derived from it are still listed or being added.
    case hasSubAccounts(Int)
    /// The legacy key is still on the iPhone, so removing would leave one
    /// wallet beside it (H2) or the Keychain cannot say it is gone.
    case legacyKeysPresent
    case busy(BusyReason)
    /// The list cannot be written by this build right now.
    case readOnlyList
    /// The active wallet is removed and no other wallet has keys that work.
    case noUsableNext
}

/// A wallet's holdings on one network. Named for its first use, the network
/// the app is not running.
struct OtherNetworkHoldings: Equatable, Sendable {
    var daoShannons: Int64 = 0
    var confirmingTxCount = 0
}

/// What the remove sheet shows before the user confirms. Prompt-free.
struct RemovalPreview: Equatable {
    let identity: WalletIdentity
    let name: String
    let isActive: Bool
    /// The wallet that becomes active, when this one is.
    let nextActiveName: String?
    /// A phrase wallet whose phrase was never verified.
    let notBackedUp: Bool
    /// Nervos DAO capacity held by this wallet on the open network.
    let daoShannons: Int64
    /// False when the open network's records could not be read.
    let runningNetworkChecked: Bool
    /// The same on the other network.
    let otherDaoShannons: Int64
    /// False when the other network's records could not be read.
    let otherNetworkChecked: Bool
    /// Transactions of this wallet still confirming, on both networks.
    let confirmingTxCount: Int
    let subAccountCount: Int
    let blocker: RemovalBlocker?
}

/// What one removal came to.
enum RemovalOutcome: Equatable {
    /// Gone, and its keys and data are cleaned up. `activeChanged`: another
    /// wallet is active now.
    case removed(activeChanged: Bool)
    /// Gone from the list; the keys or data are finished by the next launch.
    case removedCleanupPending(activeChanged: Bool)
    case busy(BusyReason)
    /// The wallet list or the wallet itself changed since it was shown.
    case stale
    case refused(RemovalBlocker)
    /// The user dismissed the authentication prompt. Silent.
    case cancelled
    /// The system or the app cancelled the prompt, or the app locked while it
    /// was up. Nothing was removed, and the user is told so.
    case interrupted
    /// The system prompt was shown and did not recognise the user. Nothing was
    /// removed, and the user is told so.
    case verificationFailed
    /// The list could not be written for a reason that is not a read-only
    /// list. Nothing was removed.
    case failed
}

/// Removes a wallet from this iPhone: record first, keys afterwards (W4).
///
/// ## Order
///
/// 1. `requireAuth` (the same gate as Send). A cancel writes nothing.
/// 2. Prompt-free awaits: the legacy envelope, the health of the other
///    wallets, the session refresh.
/// 3. ``WalletWriteLock/withLock(timeout:_:)`` for at most three seconds, then
///    one synchronous body: the activity hold, the DAO flag, the permission
///    check, a fresh list read, the identity check, every blocker, the choice
///    of the next active wallet, and `WalletStore.remove`, which drops the
///    record and creates the tombstone in one atomic write.
/// 4. After the lock is released: a non-active removal pushes the new list to
///    the sync layer and WAITS for the re-registration; an active one hands
///    back to the root, which runs the after-change routine and waits for the
///    new wallet's activation, then calls ``finishRemoval(id:activeChanged:)``.
/// 5. ``finishRemoval(id:activeChanged:)`` settles the tombstone through the
///    launch gate (keys, then rows of both networks, then the tombstone).
///    Rows are purged only after step 4's registration, so a registration
///    still running cannot write them back.
///
/// The keys are never deleted here. Only the settle deletes them, and only
/// for a tombstoned id that is not listed or pending.
@MainActor
final class WalletRemover {
    private let walletStore: WalletStore
    private let writeLock: WalletWriteLock
    private let activityGuard: WalletActivityGuard
    private let auth: any AuthGating
    private let isDaoBusy: @MainActor () -> Bool
    private let health: @MainActor (String) async -> KeyHealth?
    private let legacyPresence: @MainActor () async -> KeyMaterialPresence
    private let refresh: @MainActor () async -> Void
    private let mayChange: @MainActor () -> Bool
    private let applyMembership: @MainActor (WalletList) async -> Bool
    private let settle: @MainActor (_ purging: Bool) async -> Void
    private let inFlight: RemovalsInFlight
    /// The marks of removals whose write landed, until their cleanup runs. A
    /// removal that did not get that far has already ended its own mark.
    private var landedMarks: [String: RemovalsInFlight.Token] = [:]
    private let runningNetworkHoldings: @MainActor (String) async -> OtherNetworkHoldings?
    private let otherNetworkHoldings: @MainActor (String) async -> OtherNetworkHoldings?
    /// Runs when a sub-account is removed: resets its parent's discovery
    /// candidate at that account index to pending, on both networks, so the
    /// account can be found again. Best effort.
    private let resetParentCandidate: @MainActor (_ parentId: String, _ accountIndex: Int) async -> Void
    /// Retires the wallet's wallet-event watch rows on both networks. Runs
    /// right after the record is gone, before anything awaits the sync layer:
    /// until then the removed wallet's script is still registered and its rows
    /// still exist, and a background pass in that gap would announce it.
    private let retireEventWatch: @MainActor (_ walletId: String) async -> Void
    /// Clears the notifications still shown for the wallet.
    private let clearDeliveredNotifications: @MainActor (_ walletId: String) async -> Void
    private let now: @MainActor () -> Int64
    private let lockTimeout: Duration

    static var authReason: String { String(localized: "wallets.remove_auth_reason", defaultValue: "Verify it is you to remove this wallet", comment: "Face ID and PIN prompt reason before removing a wallet") }

    init(
        walletStore: WalletStore,
        writeLock: WalletWriteLock,
        activityGuard: WalletActivityGuard,
        auth: any AuthGating,
        isDaoBusy: @escaping @MainActor () -> Bool,
        health: @escaping @MainActor (String) async -> KeyHealth?,
        legacyPresence: @escaping @MainActor () async -> KeyMaterialPresence,
        refresh: @escaping @MainActor () async -> Void,
        mayChange: @escaping @MainActor () -> Bool,
        inFlight: RemovalsInFlight = RemovalsInFlight(),
        applyMembership: @escaping @MainActor (WalletList) async -> Bool,
        settle: @escaping @MainActor (_ purging: Bool) async -> Void,
        runningNetworkHoldings: @escaping @MainActor (String) async -> OtherNetworkHoldings? = { _ in OtherNetworkHoldings() },
        otherNetworkHoldings: @escaping @MainActor (String) async -> OtherNetworkHoldings? = { _ in OtherNetworkHoldings() },
        resetParentCandidate: @escaping @MainActor (_ parentId: String, _ accountIndex: Int) async -> Void = { _, _ in },
        retireEventWatch: @escaping @MainActor (_ walletId: String) async -> Void = { _ in },
        clearDeliveredNotifications: @escaping @MainActor (_ walletId: String) async -> Void = { _ in },
        now: @escaping @MainActor () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
        lockTimeout: Duration = .seconds(3)
    ) {
        self.walletStore = walletStore
        self.writeLock = writeLock
        self.activityGuard = activityGuard
        self.auth = auth
        self.isDaoBusy = isDaoBusy
        self.health = health
        self.legacyPresence = legacyPresence
        self.refresh = refresh
        self.mayChange = mayChange
        self.applyMembership = applyMembership
        self.settle = settle
        self.inFlight = inFlight
        self.runningNetworkHoldings = runningNetworkHoldings
        self.otherNetworkHoldings = otherNetworkHoldings
        self.resetParentCandidate = resetParentCandidate
        self.retireEventWatch = retireEventWatch
        self.clearDeliveredNotifications = clearDeliveredNotifications
        self.now = now
        self.lockTimeout = lockTimeout
    }

    // MARK: - Preview

    /// What the sheet shows for `id`, or nil when it is not listed or the
    /// list cannot be read. Prompt-free; the blocker is advice for the sheet,
    /// the removal checks everything again under the lock.
    func preview(id: String) async -> RemovalPreview? {
        guard case .loaded(let list, let isReadOnly) = walletStore.loadState(),
              let record = list.records.first(where: { $0.id == id })
        else { return nil }
        let children = Self.childCount(of: id, list: list, pending: walletStore.pendingAdds())
        var healths: [String: KeyHealth] = [:]
        for other in list.records where other.id != id {
            if let known = await health(other.id) { healths[other.id] = known }
        }
        let isActive = list.activeWalletId == id
        let next = isActive ? Self.chooseNext(removing: id, in: list, healths: healths) : nil
        var blocker: RemovalBlocker?
        if isReadOnly {
            blocker = .readOnlyList
        } else if list.records.count < 2 {
            blocker = .lastWallet
        } else if children > 0 {
            blocker = .hasSubAccounts(children)
        } else if let reason = activityGuard.blockingReason {
            blocker = .busy(reason)
        } else if isDaoBusy() {
            blocker = .busy(.dao)
        } else if list.records.count == 2, await legacyPresence() != .absent {
            blocker = .legacyKeysPresent
        } else if isActive, next == nil {
            blocker = .noUsableNext
        }
        let running = await runningNetworkHoldings(id)
        let other = await otherNetworkHoldings(id)
        return RemovalPreview(
            identity: WalletIdentity(record),
            name: record.name,
            isActive: isActive,
            nextActiveName: next.flatMap { id in list.records.first { $0.id == id }?.name },
            notBackedUp: record.hasOwnPhrase && !record.mnemonicBackedUp,
            daoShannons: running?.daoShannons ?? 0,
            runningNetworkChecked: running != nil,
            otherDaoShannons: other?.daoShannons ?? 0,
            otherNetworkChecked: other != nil,
            confirmingTxCount: (running?.confirmingTxCount ?? 0) + (other?.confirmingTxCount ?? 0),
            subAccountCount: children,
            blocker: blocker
        )
    }

    // MARK: - Removal

    /// Removes the wallet `identity` names. See the type's doc for the order.
    func remove(id: String, identity: WalletIdentity) async -> RemovalOutcome {
        // The grant, not the Bool: a prompt the system or app cancelled must
        // not read as the user's own no. Removal needs no key, so a granted
        // context has nothing to unwrap and is ended at once.
        switch await auth.requireAuthGrant(reason: Self.authReason) {
        case .granted(let evaluated): evaluated?.invalidate()
        case .declined: return .cancelled
        case .interrupted: return .interrupted
        case .failed: return .verificationFailed
        }

        // Prompt-free awaits, all before the lock.
        let legacy = await legacyPresence()
        var healths: [String: KeyHealth] = [:]
        if case .loaded(let list, _) = walletStore.loadState() {
            for other in list.records where other.id != id {
                if let known = await health(other.id) { healths[other.id] = known }
            }
        }
        await refresh()

        // From before the write until the cleanup runs, the launch settle must
        // leave this wallet's tombstone alone (see ``RemovalsInFlight``).
        let mark = inFlight.begin(id)
        let written: Written
        do {
            // No await in the body: see `removeLocked`.
            written = try await writeLock.withLock(timeout: lockTimeout) {
                removeLocked(id: id, identity: identity, legacy: legacy, healths: healths)
            }
        } catch {
            inFlight.end(mark)
            return .busy(.walletChange)
        }
        switch written {
        case .failed(let outcome):
            inFlight.end(mark)
            return outcome
        case .written(let activeChanged, let list, let removed):
            landedMarks[id] = mark
            // First, before any await on the sync layer: the watch rows are
            // retired (never deleted, so a stale seed cannot revive them) and
            // the wallet's shown notifications go.
            await retireEventWatch(id)
            await clearDeliveredNotifications(id)
            // A removed account can be found again by discovery.
            if let parentId = removed.parentWalletId {
                await resetCandidateIfFree(parentId: parentId, accountIndex: removed.accountIndex)
            }
            if activeChanged {
                // The root runs the after-change routine, waits for the new
                // wallet's activation, then calls `finishRemoval`.
                return .removed(activeChanged: true)
            }
            // The node stops watching the removed wallet before its rows go.
            // A wait that runs out (false) skips the purge: the tombstone
            // stays and the next launch finishes it.
            let moved = await applyMembership(list)
            return await finishRemoval(id: id, activeChanged: false, syncMoved: moved)
        }
    }

    /// Puts the parent's candidate at `accountIndex` back to pending, inside
    /// the write lock and only when no account of that parent is listed or
    /// pending at that index right now. An add holds the same lock while it
    /// marks its candidate restored, so a reset can never land after it and
    /// leave a listed account's slot pending (its script would then register
    /// beside the wallet's own). A lock that cannot be had in time skips the
    /// reset: best effort.
    private func resetCandidateIfFree(parentId: String, accountIndex: Int) async {
        _ = try? await writeLock.withLock(timeout: lockTimeout) {
            var records = walletStore.pendingAdds()
            if case .loaded(let list, _) = walletStore.loadState() { records += list.records }
            if records.contains(where: { $0.parentWalletId == parentId && $0.accountIndex == accountIndex }) { return }
            await resetParentCandidate(parentId, accountIndex)
        }
    }

    /// Settles the tombstone: keys, rows of both networks, then the
    /// tombstone itself. Called after the lock is released, and after the
    /// sync layer has moved off the removed wallet.
    ///
    /// The removal stops being in flight first, so the settle may act.
    /// - Parameter syncMoved: false when the wait for the sync layer ran
    ///   out. The keys are still deleted (the record is gone for good, and
    ///   leaving keys behind buys nothing), but the rows are NOT purged: a
    ///   registration may still be running and could write them back. The
    ///   purge is put off for this whole launch (``RemovalsInFlight/deferPurge(_:)``),
    ///   the tombstone stays, and the result is cleanup pending; the next
    ///   launch purges.
    func finishRemoval(id: String, activeChanged: Bool, syncMoved: Bool = true) async -> RemovalOutcome {
        if let mark = landedMarks.removeValue(forKey: id) { inFlight.end(mark) }
        // A wait that ran out puts the purge off for the rest of this launch:
        // a reroute before the next launch must not purge under a registration
        // that may still be running.
        if !syncMoved { inFlight.deferPurge(id) }
        await settle(syncMoved)
        let pending = walletStore.removedWallets().contains { $0.id == id }
        return pending ? .removedCleanupPending(activeChanged: activeChanged) : .removed(activeChanged: activeChanged)
    }

    private enum Written {
        case written(activeChanged: Bool, list: WalletList, removed: WalletRecord)
        case failed(RemovalOutcome)
    }

    /// Runs inside the lock, synchronously: every check and the write with no
    /// suspension between them, so the state checked is the state written.
    /// Takes no lock itself.
    private func removeLocked(
        id: String,
        identity: WalletIdentity,
        legacy: KeyMaterialPresence,
        healths: [String: KeyHealth]
    ) -> Written {
        guard let token = activityGuard.tryBegin(.walletChange) else {
            return .failed(.busy(activityGuard.blockingReason ?? .walletChange))
        }
        defer { activityGuard.end(token) }
        if isDaoBusy() { return .failed(.busy(.dao)) }
        guard mayChange() else { return .failed(.refused(.readOnlyList)) }
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            return .failed(.refused(.readOnlyList))
        }
        // The same wallet the user confirmed. A rename is allowed.
        guard let record = list.records.first(where: { $0.id == id }), WalletIdentity(record) == identity else {
            return .failed(.stale)
        }
        guard list.records.count >= 2 else { return .failed(.refused(.lastWallet)) }
        let children = Self.childCount(of: id, list: list, pending: walletStore.pendingAdds())
        guard children == 0 else { return .failed(.refused(.hasSubAccounts(children))) }
        // H2: one wallet left beside the legacy key re-arms its migration.
        if list.records.count == 2, legacy != .absent { return .failed(.refused(.legacyKeysPresent)) }
        let isActive = list.activeWalletId == id
        var next: String?
        if isActive {
            next = Self.chooseNext(removing: id, in: list, healths: healths)
            guard next != nil else { return .failed(.refused(.noUsableNext)) }
        }
        do {
            try walletStore.remove(id: id, makeActive: next, now: now())
        } catch WalletStoreError.hasSubAccounts(let count) {
            return .failed(.refused(.hasSubAccounts(count)))
        } catch WalletStoreError.emptyList {
            return .failed(.refused(.lastWallet))
        } catch WalletStoreError.walletIdMismatch {
            return .failed(.stale)
        } catch WalletStoreError.newerFormat {
            return .failed(.refused(.readOnlyList))
        } catch {
            // The file could not be read or written: nothing was removed.
            return .failed(.failed)
        }
        // The write landed. A failed read after it must not turn that into a
        // refusal (the root would never run the after-change routine): the
        // list is what the write produced.
        if case .loaded(let after, _) = walletStore.loadState() {
            return .written(activeChanged: isActive, list: after, removed: record)
        }
        var expected = list
        expected.records.removeAll { $0.id == id }
        if let next { expected.activeWalletId = next }
        return .written(activeChanged: isActive, list: expected, removed: record)
    }

    // MARK: - Choices

    /// Listed or pending children of `id`.
    private static func childCount(of id: String, list: WalletList, pending: [WalletRecord]) -> Int {
        list.records.filter { $0.parentWalletId == id }.count + pending.filter { $0.parentWalletId == id }.count
    }

    /// The wallet to make active when the active `id` goes: the first
    /// top-level record in list order whose keys are usable, else the first
    /// other record whose health is known, else nil.
    static func chooseNext(removing id: String, in list: WalletList, healths: [String: KeyHealth]) -> String? {
        let others = list.records.filter { $0.id != id }
        if let usable = others.first(where: { $0.parentWalletId == nil && healths[$0.id] == .usable }) {
            return usable.id
        }
        return others.first { healths[$0.id].map { $0 != .unknown } ?? false }?.id
    }
}

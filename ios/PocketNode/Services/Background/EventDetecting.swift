import Foundation
import os
@preconcurrency import PocketNodeCore

/// Something that happened on chain that the user should be told about, as a
/// Swift value. A mirror of the Kotlin `ChainEvent` rather than a reference to
/// it, so the poster and the tests never touch a Kotlin type.
///
/// Carries no amount and no wallet name on purpose: nothing user-facing may
/// show either (they would appear on a lock screen).
struct WalletEvent: Equatable, Sendable {
    enum Kind: Equatable, Sendable {
        case received(count: Int)
        case daoUnlockReady
    }

    /// Also the notification identifier, so a repost replaces the earlier one.
    let claimKey: String
    let walletId: String
    let kind: Kind
}

/// A wallet to watch: its id and the lock args of its primary script.
struct WatchedLock: Equatable, Sendable {
    let walletId: String
    let lockArgs: String
}

/// The background event detector, as the pass runner and the sync layer see it.
/// A protocol so the tests can drive both without a node or a database;
/// ``KotlinEventDetector`` is the real one.
@MainActor
protocol EventDetecting: AnyObject {
    /// Makes sure each wallet has a watch row on `network`. Never touches an
    /// existing baseline and never brings a retired row back.
    func watch(_ wallets: [WatchedLock], network: NetworkType) async

    /// Retires one wallet on the open network. A retired wallet never notifies.
    func retire(walletId: String) async

    /// Ids of the watch rows on `network` that are not retired, or nil when the
    /// table cannot be read. A read error is not "nothing watched": callers must
    /// not act on it as if it were.
    func activeWatchIds(network: NetworkType) async -> Set<String>?

    /// One detection pass. Answers the events to post, already claimed in the
    /// store, and empty while `appInForeground`.
    func pass(
        network: NetworkType,
        deadlineEpochMs: Int64,
        appInForeground: Bool,
        listFilter: Set<String>?
    ) async -> [WalletEvent]
}

/// `EventDetecting` over the shared `ChainEventDetector` and its Room store.
@MainActor
final class KotlinEventDetector: EventDetecting {
    private let detector: ChainEventDetector
    private let store: RoomKmpChainEventStore
    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "KotlinEventDetector")

    init(detector: ChainEventDetector, store: RoomKmpChainEventStore) {
        self.detector = detector
        self.store = store
    }

    func watch(_ wallets: [WatchedLock], network: NetworkType) async {
        guard !wallets.isEmpty else { return }
        let rows = wallets.map { WatchedWallet(walletId: $0.walletId, lockArgs: $0.lockArgs) }
        do {
            try await detector.watch(wallets: rows, network: network)
        } catch {
            logger.error("watch failed: \(error.localizedDescription, privacy: .public)")
        }
    }

    func retire(walletId: String) async {
        do {
            try await detector.retire(walletId: walletId)
        } catch {
            logger.error("retire failed: \(error.localizedDescription, privacy: .public)")
        }
    }

    func activeWatchIds(network: NetworkType) async -> Set<String>? {
        do {
            return Set(try await store.activeWatches(network: network.name).map(\.walletId))
        } catch {
            logger.error("watch rows unreadable: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    /// The live watch rows themselves, for tests that check a baseline stays unset.
    func watchRows(network: NetworkType) async -> [EventWatchRow] {
        (try? await store.activeWatches(network: network.name)) ?? []
    }

    func pass(
        network: NetworkType,
        deadlineEpochMs: Int64,
        appInForeground: Bool,
        listFilter: Set<String>?
    ) async -> [WalletEvent] {
        do {
            let events = try await detector.pass(
                network: network,
                deadlineEpochMs: deadlineEpochMs,
                appInForeground: appInForeground,
                listFilter: listFilter
            )
            return events.compactMap(Self.value(of:))
        } catch {
            logger.error("pass failed: \(error.localizedDescription, privacy: .public)")
            return []
        }
    }

    private static func value(of event: ChainEvent) -> WalletEvent? {
        if let received = event as? ChainEvent.Received {
            return WalletEvent(
                claimKey: received.claimKey,
                walletId: received.walletId,
                kind: .received(count: Int(received.txCount))
            )
        }
        if let unlock = event as? ChainEvent.DaoUnlockReady {
            return WalletEvent(claimKey: unlock.claimKey, walletId: unlock.walletId, kind: .daoUnlockReady)
        }
        return nil
    }
}

/// What the detector needs to watch a wallet list: lock args per wallet on the
/// open network, and which ids are listed.
@MainActor
enum WatchSeeding {
    /// A watch entry for every record whose address on `network` decodes to a
    /// lock script. A record that does not decode is skipped, never guessed.
    static func locks(for list: WalletList, network: NetworkType) -> [WatchedLock] {
        list.records.compactMap { record in
            let address = network == .mainnet ? record.mainnetAddress : record.testnetAddress
            guard let script = AddressUtils.shared.parseAddress(address: address) else { return nil }
            return WatchedLock(walletId: record.id, lockArgs: script.args)
        }
    }

    /// Every seeding, from activation and from the pass runner alike, takes turns here, and the
    /// whole watch, read, retire sequence runs inside one turn.
    private static let gate = PassGate()
    /// The newest list handed to `apply`. A list that is no longer the newest by the time its turn
    /// comes is stale and does nothing: it could otherwise retire (for good, watching never
    /// un-retires) a wallet that a newer list added.
    private static var newest = 0

    /// Seeds the watch rows of `list` and retires every live row whose wallet
    /// is no longer listed. Watching is an upsert that never moves a baseline,
    /// so calling this on every list is safe. A row that cannot be read is
    /// left alone: an error is not a reason to retire anything.
    static func apply(list: WalletList, network: NetworkType, to detector: any EventDetecting) async {
        newest += 1
        let ticket = newest
        await gate.acquire()
        defer { gate.release() }
        guard ticket == newest else { return }
        await detector.watch(locks(for: list, network: network), network: network)
        guard let live = await detector.activeWatchIds(network: network) else { return }
        let listed = Set(list.records.map(\.id))
        for id in live where !listed.contains(id) {
            await detector.retire(walletId: id)
        }
    }
}

/// `ChainEventDetector` holds a `Mutex` and `val` collaborators; the store is a
/// passthrough to a Room DAO; the event and watch types are immutable data
/// classes. All are safe to hand across the main actor into SKIE's
/// non-isolated `async` wrappers, on the same terms as the rest of
/// `SharedSendable.swift`.
extension ChainEventDetector: @retroactive @unchecked Sendable {}
extension RoomKmpChainEventStore: @retroactive @unchecked Sendable {}
extension WatchedWallet: @retroactive @unchecked Sendable {}
extension ChainEvent: @retroactive @unchecked Sendable {}
extension EventWatchRow: @retroactive @unchecked Sendable {}
extension CatchUp.Result: @retroactive @unchecked Sendable {}
extension CatchUp.Outcome: @retroactive @unchecked Sendable {}
extension ReadyNodeCatchUp: @retroactive @unchecked Sendable {}
extension StartupReconciler: @retroactive @unchecked Sendable {}
extension StartupReconcileLauncher: @retroactive @unchecked Sendable {}
extension LedgerStatusSource: @retroactive @unchecked Sendable {}

import Foundation
@preconcurrency import PocketNodeCore

/// Choosing the other network. The running node cannot change network, so a
/// switch only saves a pending choice; the next launch applies it
/// (``UserDefaultsPreferences/promotePendingNetwork()``). Nothing is removed,
/// reset or rewound: each network keeps its own folder and database.
@MainActor
@Observable
final class NetworkSwitchModel {
    enum Refusal: Equatable {
        /// A payment, DAO operation or wallet change is running.
        case busy(BusyReason)
        /// A broadcast or DAO step on this network is still waiting.
        case unfinished
        /// The wallet list or the database could not be read.
        case unreadable
    }

    /// The network the node was started on.
    let running: NetworkType
    private(set) var pending: NetworkType?

    @ObservationIgnored private let preferences: UserDefaultsPreferences
    @ObservationIgnored private let activityGuard: WalletActivityGuard
    @ObservationIgnored private let walletIds: @MainActor () -> [String]?
    @ObservationIgnored private let hasUnfinishedWork: @MainActor (String, NetworkType) async throws -> Bool

    init(
        running: NetworkType,
        preferences: UserDefaultsPreferences,
        activityGuard: WalletActivityGuard,
        walletIds: @escaping @MainActor () -> [String]?,
        hasUnfinishedWork: @escaping @MainActor (String, NetworkType) async throws -> Bool
    ) {
        self.running = running
        self.preferences = preferences
        self.activityGuard = activityGuard
        self.walletIds = walletIds
        self.hasUnfinishedWork = hasUnfinishedWork
        self.pending = preferences.getPendingNetwork()
    }

    var other: NetworkType { running == NetworkType.mainnet ? NetworkType.testnet : NetworkType.mainnet }

    /// The network waiting for a restart, when it is not the running one.
    var restartTarget: NetworkType? {
        guard let pending, pending != running else { return nil }
        return pending
    }

    /// Why a switch cannot be made now, or nil when it can.
    func refusal() async -> Refusal? {
        if let reason = activityGuard.blockingReason { return .busy(reason) }
        guard let ids = walletIds() else { return .unreadable }
        do {
            for id in ids {
                if try await hasUnfinishedWork(id, running) { return .unfinished }
            }
        } catch {
            return .unreadable
        }
        // Something may have started during the reads.
        if let reason = activityGuard.blockingReason { return .busy(reason) }
        return nil
    }

    /// Saves the choice, after asking again: the dialog may have been up for
    /// a while. Answers why it was not saved, or nil when it was.
    func confirm() async -> Refusal? {
        if let refusal = await refusal() { return refusal }
        preferences.setPendingNetwork(other)
        pending = other
        return nil
    }

    /// Drops the pending choice.
    func stay() {
        preferences.clearPendingNetwork()
        pending = nil
    }

    func refresh() {
        pending = preferences.getPendingNetwork()
    }
}

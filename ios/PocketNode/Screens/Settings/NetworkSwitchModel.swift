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
        /// The wallet list or the database could not be read.
        case unreadable
    }

    /// What a switch would meet now.
    enum Check: Equatable {
        case refused(Refusal)
        /// `hasUnfinishedWork`: a broadcast or DAO step on this network is
        /// still waiting. It stays in that network's database, so the dialog
        /// says so and the switch goes ahead.
        case allowed(hasUnfinishedWork: Bool)
    }

    /// Why the restart screen is up.
    struct Restart: Equatable {
        /// What the next launch will run on.
        let target: NetworkType
        /// True for a choice that can still be dropped. False when the saved
        /// network already differs from the running node's: only closing the
        /// app puts the two right.
        let canStay: Bool
    }

    /// The network the node was started on.
    let running: NetworkType
    private(set) var pending: NetworkType?
    /// The saved selected network, as last read. It differs from ``running``
    /// after a launch that could not read the defaults (before the phone's
    /// first unlock) and started the node on the default network.
    private(set) var selected: NetworkType?
    /// A tap on the Network row is being checked.
    private(set) var isChecking = false

    @ObservationIgnored private let preferences: UserDefaultsPreferences
    @ObservationIgnored private let activityGuard: WalletActivityGuard
    @ObservationIgnored private let isSendBusy: @MainActor () -> Bool
    @ObservationIgnored private let isDaoBusy: @MainActor () -> Bool
    @ObservationIgnored private let walletIds: @MainActor () -> [String]?
    @ObservationIgnored private let hasUnfinishedWork: @MainActor (String, NetworkType) async throws -> Bool

    init(
        running: NetworkType,
        preferences: UserDefaultsPreferences,
        activityGuard: WalletActivityGuard,
        isSendBusy: @escaping @MainActor () -> Bool = { false },
        isDaoBusy: @escaping @MainActor () -> Bool = { false },
        walletIds: @escaping @MainActor () -> [String]?,
        hasUnfinishedWork: @escaping @MainActor (String, NetworkType) async throws -> Bool
    ) {
        self.running = running
        self.preferences = preferences
        self.activityGuard = activityGuard
        self.isSendBusy = isSendBusy
        self.isDaoBusy = isDaoBusy
        self.walletIds = walletIds
        self.hasUnfinishedWork = hasUnfinishedWork
        self.pending = preferences.getPendingNetwork()
        self.selected = preferences.storedSelectedNetwork()
    }

    var other: NetworkType { running == NetworkType.mainnet ? NetworkType.testnet : NetworkType.mainnet }

    var restart: Restart? {
        if let selected, selected != running {
            // A pending choice wins at the next launch, whatever is saved.
            return Restart(target: pending ?? selected, canStay: false)
        }
        guard let pending, pending != running else { return nil }
        return Restart(target: pending, canStay: true)
    }

    /// The network waiting for a restart.
    var restartTarget: NetworkType? { restart?.target }

    /// What holds a switch off. The two busy flags cover a payment and a DAO
    /// operation past signing, when their activity hold is already released.
    private var busyReason: BusyReason? {
        if let reason = activityGuard.blockingReason { return reason }
        if isSendBusy() { return .send }
        return isDaoBusy() ? .dao : nil
    }

    /// Whether a switch can be made now. Refused only while something is
    /// running, or when the records cannot be read.
    func check() async -> Check {
        if let reason = busyReason { return .refused(.busy(reason)) }
        guard let ids = walletIds() else { return .refused(.unreadable) }
        var unfinished = false
        do {
            for id in ids {
                if try await hasUnfinishedWork(id, running) { unfinished = true }
            }
        } catch {
            return .refused(.unreadable)
        }
        // Something may have started during the reads.
        if let reason = busyReason { return .refused(.busy(reason)) }
        return .allowed(hasUnfinishedWork: unfinished)
    }

    /// What a tap on the Network row puts up, or nil when an earlier tap is
    /// still being checked.
    func tapped() async -> NetworkSwitchAlert? {
        guard !isChecking else { return nil }
        isChecking = true
        defer { isChecking = false }
        switch await check() {
        case .refused(let refusal):
            return .refused(refusal, running: running)
        case .allowed(let hasUnfinishedWork):
            return .confirm(running: running, target: other, hasUnfinishedWork: hasUnfinishedWork)
        }
    }

    /// Saves the choice, after asking again: the dialog may have been up for
    /// a while. Answers why it was not saved, or nil when it was.
    func confirm() async -> Refusal? {
        if case .refused(let refusal) = await check() { return refusal }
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
        selected = preferences.storedSelectedNetwork()
    }
}

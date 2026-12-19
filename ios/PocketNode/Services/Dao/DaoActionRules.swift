import Foundation

/// The screen's claim on a position, from the tap to the broadcast and, for a
/// withdraw or unlock, a bounded while after it.
struct DaoClaim: Equatable, Sendable {
    enum Kind: Equatable, Sendable {
        case deposit(Int64)
        case withdraw
        case unlock
    }

    let token: UUID
    let walletId: String
    let kind: Kind
    /// The position's ``DaoOutPoint/key``; nil for a deposit, which has no
    /// outpoint until it is broadcast.
    let key: String?
    var txHash: String?
    let startedAt: Date
}

/// The one operation being prepared, and the positions held after a broadcast.
struct DaoClaims: Equatable, Sendable {
    var inFlight: DaoClaim?
    /// Keyed by ``heldKey(walletId:key:)``, so a claim never answers for
    /// another wallet's row.
    var held: [String: DaoClaim] = [:]

    static func heldKey(walletId: String, key: String) -> String { "\(walletId):\(key)" }
}

/// The DAO screen's guards, ported from Android's `DaoViewModel` so they can
/// run over the Swift mirrors.
///
/// Parity is pinned by table tests copied case for case from Android's
/// `DaoActionGuardsTest`, `DaoTargetTest` and the `shouldClearPendingAction`
/// and `outsideWindowPromptCount` cases of `DaoViewModelTest`. Pure and
/// nonisolated: nothing here reads a store or the clock.
enum DaoActionRules {

    /// Whether a position's Withdraw or Unlock button may be offered.
    ///
    /// Stricter than Android in three ways, each on purpose: an outpoint an
    /// active broadcast reserved is closed, a position the light client has
    /// not re-read yet is closed, and (unless asked otherwise) a position known
    /// only from this device's records outside the sync window is closed,
    /// because those records may be stale if the phrase is used elsewhere.
    static func canAct(
        _ position: DaoPosition,
        claims: DaoClaims,
        activeWalletId: String?,
        reserved: Set<String>,
        phase: DaoScreenPhase,
        allowOutsideWindow: Bool = false
    ) -> Bool {
        let key = position.outPoint.key
        guard phase == .live else { return false }
        // Defence in depth: a saved, unverified row is never actionable.
        guard !position.savedUnverified else { return false }
        guard position.status != .withdrawing, position.status != .unlocking, position.status != .unknown else { return false }
        guard !position.awaitingIndex else { return false }
        guard allowOutsideWindow || !position.outsideSyncWindow else { return false }
        guard !reserved.contains(key) else { return false }
        return !isClaimed(key, claims: claims, activeWalletId: activeWalletId)
    }

    /// Whether this screen's own claim covers the outpoint: the operation in
    /// flight, or a hold after its broadcast. Only the active wallet's claims
    /// count.
    static func isClaimed(_ key: String, claims: DaoClaims, activeWalletId: String?) -> Bool {
        guard let activeWalletId else { return false }
        if let inFlight = claims.inFlight, inFlight.walletId == activeWalletId, inFlight.key == key {
            return true
        }
        return claims.held[DaoClaims.heldKey(walletId: activeWalletId, key: key)] != nil
    }

    /// Whether the card reads "Confirming...".
    static func isConfirming(
        _ position: DaoPosition,
        claims: DaoClaims,
        activeWalletId: String?,
        reserved: Set<String>
    ) -> Bool {
        position.status == .withdrawing || position.status == .unlocking
            || reserved.contains(position.outPoint.key)
            || isClaimed(position.outPoint.key, claims: claims, activeWalletId: activeWalletId)
    }

    /// Android's `shouldClearPendingAction`: has the list moved past the
    /// operation this claim was for?
    ///
    /// A withdraw consumes the deposit cell, so it is done once no DEPOSITED
    /// entry carries the outpoint. An unlock consumes the withdrawing cell, so
    /// it is done once nothing but a COMPLETED entry does. A deposit claim is
    /// released on broadcast and never held, so it never clears here.
    static func listCleared(_ claim: DaoClaim, positions: [DaoPosition]) -> Bool {
        guard let key = claim.key else { return false }
        switch claim.kind {
        case .deposit:
            return false
        case .withdraw:
            return !positions.contains { $0.outPoint.key == key && $0.status == .deposited }
        case .unlock:
            return !positions.contains { $0.outPoint.key == key && $0.status != .completed }
        }
    }

    /// How many positions justify offering the deep rescan: only live ones the
    /// light client cannot see.
    static func outsideWindowPromptCount(_ positions: [DaoPosition]) -> Int {
        positions.filter { $0.outsideSyncWindow && $0.status != .completed }.count
    }

    /// Android's `resolveDaoTarget`: a sheet's position, only while it is still
    /// in the list in the state the sheet's action applies to.
    static func resolveTarget(_ positions: [DaoPosition], key: String?, status: DaoPositionStatus) -> DaoPosition? {
        guard let key else { return nil }
        return positions.first { $0.outPoint.key == key && $0.status == status }
    }

    /// The overview card and the two tabs, computed the way Android computes them.
    static func overview(_ positions: [DaoPosition]) -> DaoOverviewData {
        let active = positions
            .filter { $0.status != .completed }
            .sorted { $0.depositBlockNumber > $1.depositBlockNumber }
        let completed = positions
            .filter { $0.status == .completed }
            .sorted { $0.depositBlockNumber > $1.depositBlockNumber }
        let earning = active.filter { $0.apc > 0 }
        let apc: Double
        if earning.isEmpty {
            apc = DaoOverviewData.fallbackApc
        } else {
            let totalCapacity = earning.reduce(0.0) { $0 + Double($1.capacity) }
            apc = earning.reduce(0.0) { $0 + $1.apc * Double($1.capacity) } / totalCapacity
        }
        return DaoOverviewData(
            active: active,
            completed: completed,
            totalLocked: active.reduce(0) { $0 + $1.capacity },
            totalCompensation: positions.reduce(0) { $0 + $1.compensation },
            apc: apc
        )
    }
}

/// The overview card's numbers and the two sorted tabs.
struct DaoOverviewData: Equatable, Sendable {
    /// Android's figure when no deposit has a measured APC yet.
    static let fallbackApc = 2.47

    var active: [DaoPosition] = []
    var completed: [DaoPosition] = []
    var totalLocked: Int64 = 0
    var totalCompensation: Int64 = 0
    var apc: Double = fallbackApc
}

import Foundation
@preconcurrency import PocketNodeCore

/// A DAO cell's outpoint as a Swift value.
///
/// ``key`` is the shared `normalizedOutPointKey`, the same string the Kotlin
/// side compares markers, reservations and cached rows by, so a hex index and
/// a decimal one name the same cell here too.
struct DaoOutPoint: Hashable, Sendable {
    let txHash: String
    let index: String

    var key: String { DaoClaimRulesKt.normalizedOutPointKey(txHash: txHash, index: index) }
}

/// The seven DAO states, mirrored from the shared `DaoCellStatus`.
///
/// ``unknown`` is where anything unexpected lands, and it fails closed: no
/// action is ever offered on it.
enum DaoPositionStatus: String, Sendable {
    case depositing, deposited, withdrawing, locked, unlockable, unlocking, completed, unknown

    init(_ status: DaoCellStatus) {
        switch status {
        case DaoCellStatus.depositing: self = .depositing
        case DaoCellStatus.deposited: self = .deposited
        case DaoCellStatus.withdrawing: self = .withdrawing
        case DaoCellStatus.locked: self = .locked
        case DaoCellStatus.unlockable: self = .unlockable
        case DaoCellStatus.unlocking: self = .unlocking
        case DaoCellStatus.completed: self = .completed
        default: self = .unknown
        }
    }
}

/// Where a deposit is in its 180-epoch compensation cycle, for the bar colour.
enum DaoCyclePhase: Sendable {
    case normal, suggested, ending

    init(_ phase: CyclePhase) {
        switch phase {
        case CyclePhase.suggested: self = .suggested
        case CyclePhase.ending: self = .ending
        default: self = .normal
        }
    }
}

/// One DAO position as the screen draws it.
///
/// A Swift mirror of the shared `DaoDeposit`, for the same reason `SyncStatus`
/// mirrors `SyncProgress`: the Kotlin object is not `Sendable` and SwiftUI
/// wants something it can compare. Only what the screen and the guards read
/// is carried.
struct DaoPosition: Identifiable, Equatable, Sendable {
    let outPoint: DaoOutPoint
    let capacity: Int64
    let compensation: Int64
    let status: DaoPositionStatus
    let depositBlockNumber: Int64
    let depositTimestampMs: Int64
    let apc: Double
    let cycleProgress: Double
    let cyclePhase: DaoCyclePhase
    let lockRemainingHours: Int?
    /// Known only from this device's records, older than the sync window.
    let outsideSyncWindow: Bool
    /// Known only from this device's records, not re-read by the light client yet.
    let awaitingIndex: Bool
    /// An earlier withdraw or unlock for this position left the pool and was
    /// never confirmed, so it was handed back: its normal action is the retry.
    let earlierTxNotConfirmed: Bool
    /// Listed from this device's saved records before the network verified
    /// them. Display only: nothing may ever be offered on it.
    let savedUnverified: Bool

    var id: String { outPoint.key }

    init(
        outPoint: DaoOutPoint,
        capacity: Int64,
        compensation: Int64 = 0,
        status: DaoPositionStatus,
        depositBlockNumber: Int64,
        depositTimestampMs: Int64 = 0,
        apc: Double = 0,
        cycleProgress: Double = 0,
        cyclePhase: DaoCyclePhase = .normal,
        lockRemainingHours: Int? = nil,
        outsideSyncWindow: Bool = false,
        awaitingIndex: Bool = false,
        earlierTxNotConfirmed: Bool = false,
        savedUnverified: Bool = false
    ) {
        self.outPoint = outPoint
        self.capacity = capacity
        self.compensation = compensation
        self.status = status
        self.depositBlockNumber = depositBlockNumber
        self.depositTimestampMs = depositTimestampMs
        self.apc = apc
        self.cycleProgress = cycleProgress
        self.cyclePhase = cyclePhase
        self.lockRemainingHours = lockRemainingHours
        self.outsideSyncWindow = outsideSyncWindow
        self.awaitingIndex = awaitingIndex
        self.earlierTxNotConfirmed = earlierTxNotConfirmed
        self.savedUnverified = savedUnverified
    }

    /// This position as the saved, unverified list shows it.
    func markedSavedUnverified() -> DaoPosition {
        DaoPosition(
            outPoint: outPoint, capacity: capacity, compensation: compensation, status: status,
            depositBlockNumber: depositBlockNumber, depositTimestampMs: depositTimestampMs, apc: apc,
            cycleProgress: cycleProgress, cyclePhase: cyclePhase, lockRemainingHours: lockRemainingHours,
            outsideSyncWindow: outsideSyncWindow, awaitingIndex: awaitingIndex,
            earlierTxNotConfirmed: earlierTxNotConfirmed, savedUnverified: true
        )
    }

    init(_ deposit: DaoDeposit) {
        self.init(
            outPoint: DaoOutPoint(txHash: deposit.outPoint.txHash, index: deposit.outPoint.index),
            capacity: deposit.capacity,
            compensation: deposit.compensation,
            status: DaoPositionStatus(deposit.status),
            depositBlockNumber: deposit.depositBlockNumber,
            depositTimestampMs: deposit.depositTimestamp,
            apc: deposit.apc,
            cycleProgress: Double(deposit.compensationCycleProgress),
            cyclePhase: DaoCyclePhase(deposit.cyclePhase),
            lockRemainingHours: deposit.lockRemainingHours.map { Int($0.int32Value) },
            outsideSyncWindow: deposit.outsideSyncWindow,
            awaitingIndex: deposit.awaitingIndex,
            earlierTxNotConfirmed: deposit.earlierTxNotConfirmed,
            savedUnverified: deposit.savedUnverified
        )
    }
}

/// A deposit this wallet broadcast that the live scan does not list yet.
struct DaoPendingDeposit: Equatable, Sendable, Identifiable {
    let txHash: String
    let amountShannons: Int64
    let createdAtMs: Int64

    var id: String { txHash }
}

/// One refresh of the screen: positions, the pending-deposit banner, the
/// outpoints active broadcasts reserved, and whether the walk read everything.
struct DaoScreenData: Equatable, Sendable {
    var positions: [DaoPosition]
    var pendingDeposits: [DaoPendingDeposit] = []
    var reservedKeys: Set<String> = []
    var scanComplete: Bool = true
}

/// What the screen knew when the user confirmed: the wallet the sheet was
/// opened for, whether the screen was live, and the outpoints active
/// broadcasts had reserved. The service refuses on the same facts.
struct DaoScreenContext: Equatable, Sendable {
    let walletId: String
    let phase: DaoScreenPhase
    let reserved: Set<String>
}

/// What the screen is showing.
///
/// Declared here, beside the guards that read it, rather than in the view
/// model: the guards are core code, and core must not reach into the screens.
enum DaoScreenPhase: Equatable, Sendable {
    case loading
    /// Read from the light client; actions may be offered.
    case live
    /// This device's records only, read-only, with the reason shown inline.
    case local(reason: String)
    /// This device's saved positions, greyed and read-only, while the network
    /// check for this node run is still going. Replaced by ``live`` once it
    /// completes. Nothing here is ever actionable.
    case checking
    /// No sync mode chosen yet, so there is nothing to read.
    case needsSyncMode
}

#if DEBUG
import Foundation
@preconcurrency import PocketNodeCore

/// A canned DAO feed for the UI tests and screenshots, swapped in by
/// `POCKETNODE_DAO_FIXTURE=1` beside the seeded test wallet only.
///
/// One position in each state the screen draws differently, plus a pending
/// deposit. Its deposit, withdraw and unlock only count the call: they never
/// sign or broadcast anything, and the seeded wallet has no keys, so a UI test
/// can only ever get as far as the review sheet.
final class FixtureDaoFeed: DaoFeeding, @unchecked Sendable {

    /// Every deposit, withdraw and unlock that reached the feed. Main-actor so
    /// the screen can draw it for the UI test without a lock.
    @MainActor static var operationCalls: Int {
        get { FixtureCallCounter.shared.count }
        set { FixtureCallCounter.shared.count = newValue }
    }

    static let ckb: Int64 = 100_000_000

    static func outPoint(_ byte: String) -> DaoOutPoint {
        DaoOutPoint(txHash: "0x" + String(repeating: byte, count: 32), index: "0x0")
    }

    static let positions: [DaoPosition] = [
        DaoPosition(
            outPoint: outPoint("a1"), capacity: 1_000 * ckb, compensation: 2_461_000,
            status: .deposited, depositBlockNumber: 900, apc: 2.51, cycleProgress: 0.42
        ),
        DaoPosition(
            outPoint: outPoint("a2"), capacity: 500 * ckb, compensation: 1_100_000,
            status: .locked, depositBlockNumber: 800, apc: 2.48, cycleProgress: 0.86,
            cyclePhase: .suggested, lockRemainingHours: 76
        ),
        DaoPosition(
            outPoint: outPoint("a3"), capacity: 250 * ckb, compensation: 3_250_000,
            status: .unlockable, depositBlockNumber: 700, apc: 2.45, cycleProgress: 0.99,
            cyclePhase: .ending
        ),
        DaoPosition(
            outPoint: outPoint("a4"), capacity: 300 * ckb, compensation: 150_000,
            status: .withdrawing, depositBlockNumber: 600, apc: 2.40, cycleProgress: 0.2
        ),
        DaoPosition(
            outPoint: outPoint("a5"), capacity: 200 * ckb, compensation: 9_000_000,
            status: .deposited, depositBlockNumber: 100, cycleProgress: 0.5, outsideSyncWindow: true
        ),
        DaoPosition(
            outPoint: outPoint("a6"), capacity: 150 * ckb, compensation: 0,
            status: .deposited, depositBlockNumber: 50, awaitingIndex: true
        ),
    ]

    static let pendingDeposit = DaoPendingDeposit(
        txHash: "0x" + String(repeating: "b1", count: 32),
        amountShannons: 150 * ckb,
        createdAtMs: 0
    )

    /// `POCKETNODE_DAO_FIXTURE_CHECKING=1`: the network check never finishes, so
    /// the screen lists the saved positions greyed under "Checking with the
    /// network", as it does on a cold start before verification.
    static let checking = ProcessInfo.processInfo.environment["POCKETNODE_DAO_FIXTURE_CHECKING"] == "1"

    private struct StillChecking: Error {}

    func snapshot(_ wallet: DaoWalletSnapshot) async throws -> DaoScreenData {
        if Self.checking { throw StillChecking() }
        return DaoScreenData(positions: Self.positions, pendingDeposits: [Self.pendingDeposit], reservedKeys: [], scanComplete: true)
    }

    func localPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition] {
        Self.checking ? [] : Self.positions
    }

    func savedPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition] {
        Self.checking ? Self.positions.map { $0.markedSavedUnverified() } : []
    }

    func conflict(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws -> String? { nil }

    func unlockPreflight(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws {}

    func depositPreflight(_ wallet: DaoWalletSnapshot, amount: Int64) async throws -> Int64 {
        estimateFee(inputs: 1, outputs: 2)
    }

    func deposit(_ wallet: DaoWalletSnapshot, amount: Int64, key: KotlinByteArray) async throws -> String {
        await Self.count()
    }

    func withdraw(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String {
        await Self.count()
    }

    func unlock(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String {
        await Self.count()
    }

    func rescan(_ wallet: DaoWalletSnapshot) async throws -> Int64 { 0 }

    func txStatus(_ hash: String) async throws -> String? { nil }

    func estimateFee(inputs: Int, outputs: Int) -> Int64 {
        // The shape the real estimator has, so the review rows read plausibly.
        Int64(400 + 100 * inputs + 70 * outputs)
    }

    @MainActor
    private static func count() -> String {
        operationCalls += 1
        return "0x" + String(repeating: "f0", count: 32)
    }
}

/// The fixture's call count, observable so the screen redraws when it moves.
@MainActor
@Observable
final class FixtureCallCounter {
    static let shared = FixtureCallCounter()
    var count = 0
}

/// The fixture's key: the public all-0x01 test scalar, which owns nothing.
///
/// The seeded wallet has no keys, so without this a confirmed operation would
/// stop at the key read and never reach ``FixtureDaoFeed``, and a UI test
/// asserting "nothing reached the feed" could not fail. With it, a confirm
/// that should not have happened is counted.
struct FixtureKeyLoader: WalletKeyLoading {
    func load(for id: WalletKeyID, reason: String) async throws -> WalletKeyBundle {
        WalletKeyBundle(privateKeyHex: String(repeating: "01", count: 32))
    }
}

/// The sync state the fixture screen runs against: a chosen mode, a
/// registered wallet and a live balance, none of which an offline simulator
/// would otherwise reach.
@MainActor
final class FixtureDaoSyncState: DaoSyncState {
    let activeWalletId: String?
    let mode: SyncMode? = SyncMode.recent
    let isRegistered = true
    let balance = BalanceStatus(shannons: 1_000 * FixtureDaoFeed.ckb, isCached: false, hasValue: true)

    init(walletId: String) {
        self.activeWalletId = walletId
    }

    func refreshBalance() {}
}
#endif

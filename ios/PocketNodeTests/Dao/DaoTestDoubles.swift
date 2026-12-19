import Foundation
@preconcurrency import PocketNodeCore

@testable import PocketNode

enum DaoFixtures {
    static let ckb: Int64 = 100_000_000
    static let walletId = "w1"
    static let otherWalletId = "w2"
    static let address = SendFixtures.testnetAddress
    static let keyHex = String(repeating: "01", count: 32)
    static let txHash = "0x" + String(repeating: "ab", count: 32)

    static func wallet(_ id: String = walletId, network: NetworkType = .testnet) -> DaoWalletSnapshot {
        DaoWalletSnapshot(walletId: id, keyID: WalletKeyID(id)!, network: network, address: address)
    }

    static func outPoint(_ byte: String, index: String = "0x0") -> DaoOutPoint {
        DaoOutPoint(txHash: "0x" + String(repeating: byte, count: 32), index: index)
    }

    static func position(
        _ byte: String = "a1",
        status: DaoPositionStatus = .deposited,
        capacity: Int64 = 1_000 * ckb,
        compensation: Int64 = 0,
        block: Int64 = 100,
        apc: Double = 0,
        lockHours: Int? = nil,
        outside: Bool = false,
        awaiting: Bool = false,
        earlier: Bool = false,
        saved: Bool = false
    ) -> DaoPosition {
        DaoPosition(
            outPoint: outPoint(byte),
            capacity: capacity,
            compensation: compensation,
            status: status,
            depositBlockNumber: block,
            apc: apc,
            lockRemainingHours: lockHours,
            outsideSyncWindow: outside,
            awaitingIndex: awaiting,
            earlierTxNotConfirmed: earlier,
            savedUnverified: saved
        )
    }
}

struct FakeFeedError: Error, CustomNSError {
    let message: String
    var errorUserInfo: [String: Any] { [NSLocalizedDescriptionKey: message] }
}

/// A `DaoFeeding` whose every answer the test decides, with call counts.
///
/// Main-actor isolated, so its state needs no lock: its async members satisfy
/// the protocol's nonisolated requirements by hopping here.
@MainActor
final class FakeDaoFeed: DaoFeeding {
    var snapshotResult: Result<DaoScreenData, Error> = .success(DaoScreenData(positions: []))
    var localResult: [DaoPosition] = []
    var savedResult: Result<[DaoPosition], Error> = .success([])
    private(set) var savedWallets: [DaoWalletSnapshot] = []
    /// Answers the conflict checks in order; the last answer repeats.
    var conflictAnswers: [Result<String?, Error>] = [.success(nil)]
    var preflightError: Error?
    var operationResult: Result<String, Error> = .success(DaoFixtures.txHash)
    var txStatuses: [String: String] = [:]
    var rescanResult: Result<Int64, Error> = .success(0)
    /// Runs inside a deposit, withdraw or unlock, before it answers.
    var duringOperation: (@MainActor () async -> Void)?

    private(set) var snapshotCalls = 0
    private(set) var conflictCalls = 0
    private(set) var preflightCalls = 0
    private(set) var depositCalls: [Int64] = []
    private(set) var withdrawCalls: [DaoOutPoint] = []
    private(set) var unlockCalls: [DaoOutPoint] = []
    private(set) var keysSeen: [KotlinByteArray] = []
    private(set) var walletsSeen: [DaoWalletSnapshot] = []

    var operationCalls: Int { depositCalls.count + withdrawCalls.count + unlockCalls.count }

    func snapshot(_ wallet: DaoWalletSnapshot) async throws -> DaoScreenData {
        snapshotCalls += 1
        return try snapshotResult.get()
    }

    func localPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition] { localResult }

    func savedPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition] {
        savedWallets.append(wallet)
        return try savedResult.get()
    }

    func conflict(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws -> String? {
        let answer = conflictAnswers[min(conflictCalls, conflictAnswers.count - 1)]
        conflictCalls += 1
        return try answer.get()
    }

    func unlockPreflight(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws {
        preflightCalls += 1
        if let preflightError { throw preflightError }
    }

    /// What the deposit dry run throws, or nil for a deposit the builder takes.
    var depositPreflightError: Error?
    /// The fee the dry run's plan answers with.
    var depositPreflightFee: Int64 = 1_350
    /// When set, the dry run waits on it, as a light client that hangs does.
    var depositPreflightGate: Gate?
    private(set) var depositPreflightCalls: [Int64] = []

    func depositPreflight(_ wallet: DaoWalletSnapshot, amount: Int64) async throws -> Int64 {
        depositPreflightCalls.append(amount)
        await depositPreflightGate?.wait()
        if let depositPreflightError { throw depositPreflightError }
        return depositPreflightFee
    }

    func deposit(_ wallet: DaoWalletSnapshot, amount: Int64, key: KotlinByteArray) async throws -> String {
        depositCalls.append(amount)
        return try await operate(wallet, key)
    }

    func withdraw(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String {
        withdrawCalls.append(outPoint)
        return try await operate(wallet, key)
    }

    func unlock(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String {
        unlockCalls.append(outPoint)
        return try await operate(wallet, key)
    }

    private func operate(_ wallet: DaoWalletSnapshot, _ key: KotlinByteArray) async throws -> String {
        keysSeen.append(key)
        walletsSeen.append(wallet)
        // The key must still be intact while the feed signs with it.
        precondition(key.size == 32)
        await duringOperation?()
        return try operationResult.get()
    }

    func rescan(_ wallet: DaoWalletSnapshot) async throws -> Int64 { try rescanResult.get() }

    func txStatus(_ hash: String) async throws -> String? { txStatuses[hash] }

    nonisolated func estimateFee(inputs: Int, outputs: Int) -> Int64 {
        Int64(1_000 + 100 * inputs + 50 * outputs)
    }
}

/// A key loader that hands out a fixed bundle, or a key-store error.
@MainActor
final class FakeKeyLoader: WalletKeyLoading {
    var result: Result<PocketNode.WalletKeyBundle, WalletKeyStoreError> = .success(
        PocketNode.WalletKeyBundle(privateKeyHex: DaoFixtures.keyHex, mnemonic: "abandon abandon about")
    )
    /// Runs while the Secure Enclave prompt is "up".
    var whileLoading: (@MainActor () async -> Void)?
    private(set) var loads: [(id: WalletKeyID, reason: String)] = []
    /// The context each load was handed, in order.
    private(set) var receivedContexts: [EvaluatedAuthContext?] = []

    func load(for id: WalletKeyID, reason: String) async throws -> PocketNode.WalletKeyBundle {
        try await load(for: id, reason: reason, authContext: nil)
    }

    func load(for id: WalletKeyID, reason: String, authContext: EvaluatedAuthContext?) async throws -> PocketNode.WalletKeyBundle {
        receivedContexts.append(authContext)
        loads.append((id, reason))
        await whileLoading?()
        return try result.get()
    }
}

@MainActor
final class FakeDaoSyncState: DaoSyncState {
    var activeWalletId: String? = DaoFixtures.walletId
    var mode: SyncMode? = SyncMode.recent
    var isRegistered = true
    var balance = BalanceStatus(shannons: 1_000 * DaoFixtures.ckb, isCached: false, hasValue: true)
    private(set) var refreshCount = 0

    func refreshBalance() { refreshCount += 1 }
}

@MainActor
final class FakeBackgroundTasks: BackgroundTaskRunning {
    private(set) var begun = 0
    private(set) var ended = 0
    func begin(_ name: String) -> Int { begun += 1; return begun }
    func end(_ token: Int) { ended += 1 }
}

/// A `DaoServicing` for the view-model tests.
@MainActor
final class FakeDaoService: DaoServicing {
    var claims = DaoClaims()
    var isBusy = false
    var alert: DaoAlert?
    var activeWalletId: String? = DaoFixtures.walletId
    var network: NetworkType = .testnet
    var availableShannons: Int64 = 1_000 * DaoFixtures.ckb
    var balanceIsLive = true
    var availableIsCached = false
    var syncModeChosen = true
    var isRegistered = true
    var depositDraft = ""
    var depositDraftLocale: AmountLocale?

    var loadResult: Result<DaoScreenData, Error> = .success(DaoScreenData(positions: []))
    var localResult: [DaoPosition] = []
    var savedResult: [DaoPosition] = []
    /// Runs inside ``loadSaved()`` before it answers.
    var duringLoadSaved: (@MainActor () async -> Void)?
    /// Runs inside ``load()`` before it answers.
    var duringLoad: (@MainActor () async -> Void)?
    var operationResult: DaoOpResult = .sent(DaoFixtures.txHash)

    private(set) var loadCalls = 0
    private(set) var localCalls = 0
    private(set) var reconcileCalls = 0
    private(set) var withdrawCalls: [DaoPosition] = []
    private(set) var unlockCalls: [DaoPosition] = []
    private(set) var depositCalls: [Int64] = []
    private(set) var dismissCalls = 0

    func dismissAlert() { dismissCalls += 1; alert = nil }

    func load() async throws -> DaoScreenData {
        loadCalls += 1
        await duringLoad?()
        return try loadResult.get()
    }

    func loadLocal() async -> [DaoPosition] {
        localCalls += 1
        return localResult
    }

    func loadSaved() async -> [DaoPosition] {
        savedCalls += 1
        await duringLoadSaved?()
        return savedResult
    }

    private(set) var savedCalls = 0

    func reconcileClaims(with data: DaoScreenData) async { reconcileCalls += 1 }

    private(set) var contexts: [DaoScreenContext] = []
    private(set) var keepBacks: [Int64] = []

    func deposit(amount: Int64, keepBack: Int64, from screen: DaoScreenContext) async -> DaoOpResult {
        depositCalls.append(amount)
        keepBacks.append(keepBack)
        contexts.append(screen)
        return operationResult
    }

    func withdraw(_ position: DaoPosition, from screen: DaoScreenContext) async -> DaoOpResult {
        withdrawCalls.append(position)
        contexts.append(screen)
        return operationResult
    }

    func unlock(_ position: DaoPosition, from screen: DaoScreenContext) async -> DaoOpResult {
        unlockCalls.append(position)
        contexts.append(screen)
        return operationResult
    }

    var rescanResult: Result<Int64, DaoAlert> = .success(0)

    func rescan() async -> Result<Int64, DaoAlert> { rescanResult }

    /// What ``quoteDepositFee(amount:)`` answers; nil keeps the estimate.
    var quotedDepositFee: Int64?
    func quoteDepositFee(amount: Int64) async -> Int64? { quotedDepositFee }

    func estimateFee(inputs: Int, outputs: Int) -> Int64 { Int64(1_000 + 100 * inputs + 50 * outputs) }
}

/// Records each wait and cancels the poll after a set number of them.
@MainActor
final class RecordingSleeper: DaoSleeping {
    private(set) var intervals: [Int] = []
    var stopAfter = 1
    /// Runs before each wait returns, to change state between polls.
    var betweenPolls: (@MainActor () -> Void)?

    func sleep(seconds: Int) async {
        intervals.append(seconds)
        betweenPolls?()
        if intervals.count >= stopAfter {
            withUnsafeCurrentTask { $0?.cancel() }
        }
    }
}

/// A value a test closure fills in, since a closure may not capture a mutable
/// local under Swift 6.
@MainActor
final class Captured<Value> {
    var value: Value?
}

extension DaoScreenContext {
    /// A live screen for `walletId` with nothing reserved, the context every
    /// operation test starts from.
    static func live(_ walletId: String = DaoFixtures.walletId, reserved: Set<String> = []) -> DaoScreenContext {
        DaoScreenContext(walletId: walletId, phase: .live, reserved: reserved)
    }
}

/// Shorthands for the service tests: a confirm from a live screen for the
/// fixture wallet, keeping the screen's 62 CKB back on a deposit.
extension DaoService {
    func deposit(amount: Int64) async -> DaoOpResult {
        await deposit(amount: amount, keepBack: DaoViewModel.reserveShannons, from: .live())
    }

    func withdraw(_ position: DaoPosition) async -> DaoOpResult {
        await withdraw(position, from: .live())
    }

    func unlock(_ position: DaoPosition) async -> DaoOpResult {
        await unlock(position, from: .live())
    }
}

/// Holds a suspended read until the test opens it.
@MainActor
final class Gate {
    private var continuation: CheckedContinuation<Void, Never>?
    private var released = false

    func wait() async {
        if released { return }
        await withCheckedContinuation { continuation = $0 }
    }

    func open() {
        released = true
        continuation?.resume()
        continuation = nil
    }
}

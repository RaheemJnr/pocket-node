import Foundation
@preconcurrency import PocketNodeCore

/// Who one DAO call is for, captured once before anything is read or signed.
struct DaoWalletSnapshot: Equatable, Sendable {
    let walletId: String
    let keyID: WalletKeyID
    let network: NetworkType
    let address: String
}

/// The DAO surface ``DaoService`` drives, in Swift values only, so a test can
/// stand a plain Swift fake in for the shared `DaoFeed`.
///
/// Every member may be called from the main actor: the Kotlin side hops to its
/// own query context for the blocking bridge reads.
protocol DaoFeeding: AnyObject, Sendable {
    func snapshot(_ wallet: DaoWalletSnapshot) async throws -> DaoScreenData
    func localPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition]
    /// This wallet's saved positions, for display only while the network check
    /// is still running, each marked ``DaoPosition/savedUnverified``.
    func savedPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition]
    /// Nil, or the user-facing reason this outpoint must not be acted on.
    /// Throws when it cannot tell, which the caller treats as a refusal.
    func conflict(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws -> String?
    func unlockPreflight(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws
    /// Plans the deposit over the spendable cells without signing, and throws
    /// the builder's refusal (not enough balance, change below one cell).
    /// Returns the fee the planned transaction pays.
    func depositPreflight(_ wallet: DaoWalletSnapshot, amount: Int64) async throws -> Int64
    func deposit(_ wallet: DaoWalletSnapshot, amount: Int64, key: KotlinByteArray) async throws -> String
    func withdraw(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String
    func unlock(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String
    func rescan(_ wallet: DaoWalletSnapshot) async throws -> Int64
    func txStatus(_ hash: String) async throws -> String?
    func estimateFee(inputs: Int, outputs: Int) -> Int64
}

/// The one key-store call the DAO path makes, so a test can hand out a key
/// without the Keychain or the Secure Enclave.
protocol WalletKeyLoading: Sendable {
    func load(for id: WalletKeyID, reason: String) async throws -> WalletKeyBundle
    /// ``load(for:reason:)`` through the context the auth step evaluated.
    func load(for id: WalletKeyID, reason: String, authContext: EvaluatedAuthContext?) async throws -> WalletKeyBundle
}

extension WalletKeyLoading {
    func load(for id: WalletKeyID, reason: String, authContext: EvaluatedAuthContext?) async throws -> WalletKeyBundle {
        try await load(for: id, reason: reason)
    }
}

extension WalletKeyStore: WalletKeyLoading {}

/// ``DaoFeeding`` over the shared `DaoFeed`.
///
/// Builds the Kotlin `DaoTarget` per call from the snapshot it is handed: the
/// wallet's script parsed from its address, the sync layer's `isSyncing`
/// supplier and the send path's long-lived scope, which is the same scope
/// every transfer's `SendContext` carries.
///
/// `@unchecked Sendable` on the same terms as `SharedSendable.swift`: every
/// stored property is a `let`, the Kotlin feed is designed to be called
/// concurrently (its state is in Room or behind its mutex), `SyncingFlag` is a
/// lock-guarded box and `SharedScope` wraps one immutable `CoroutineScope`.
final class KotlinDaoFeed: DaoFeeding, @unchecked Sendable {
    let feed: DaoFeed
    private let syncingFlag: SyncingFlag
    private let scope: SharedScope

    init(feed: DaoFeed, syncingFlag: SyncingFlag, scope: SharedScope) {
        self.feed = feed
        self.syncingFlag = syncingFlag
        self.scope = scope
    }

    /// The Kotlin target for one call. `internal` so the wiring test can check
    /// it carries the send path's scope.
    func target(_ wallet: DaoWalletSnapshot) throws -> DaoTarget {
        guard let script = AddressUtils.shared.parseAddress(address: wallet.address) else {
            throw DaoFeedError.unreadableAddress
        }
        let context = SendContext(
            network: wallet.network,
            walletId: wallet.walletId,
            activeScript: script,
            isSyncing: SendService.syncingSupplier(syncingFlag),
            scope: scope.scope
        )
        return DaoTarget(sendContext: context, address: wallet.address)
    }

    func snapshot(_ wallet: DaoWalletSnapshot) async throws -> DaoScreenData {
        let snapshot = try await feed.snapshot(t: target(wallet))
        return DaoScreenData(
            positions: snapshot.deposits.map(DaoPosition.init),
            pendingDeposits: snapshot.pendingDeposits.map {
                DaoPendingDeposit(txHash: $0.txHash, amountShannons: $0.amountShannons, createdAtMs: $0.createdAt)
            },
            reservedKeys: snapshot.reservedOutPointKeys,
            scanComplete: snapshot.scanComplete
        )
    }

    func localPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition] {
        try await feed.localDeposits(t: target(wallet)).map(DaoPosition.init)
    }

    func savedPositions(_ wallet: DaoWalletSnapshot) async throws -> [DaoPosition] {
        try await feed.savedDeposits(t: target(wallet)).map(DaoPosition.init)
    }

    func conflict(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws -> String? {
        try await feed.conflict(t: target(wallet), outPoint: Self.kotlin(outPoint))?.message
    }

    func unlockPreflight(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint) async throws {
        try await feed.unlockPreflight(t: target(wallet), outPoint: Self.kotlin(outPoint))
    }

    func depositPreflight(_ wallet: DaoWalletSnapshot, amount: Int64) async throws -> Int64 {
        try await feed.depositPreflight(t: target(wallet), amountShannons: amount).int64Value
    }

    func deposit(_ wallet: DaoWalletSnapshot, amount: Int64, key: KotlinByteArray) async throws -> String {
        try await feed.deposit(t: target(wallet), amountShannons: amount, privateKey: key)
    }

    func withdraw(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String {
        try await feed.withdraw(t: target(wallet), outPoint: Self.kotlin(outPoint), privateKey: key)
    }

    func unlock(_ wallet: DaoWalletSnapshot, _ outPoint: DaoOutPoint, key: KotlinByteArray) async throws -> String {
        try await feed.unlock(t: target(wallet), outPoint: Self.kotlin(outPoint), privateKey: key)
    }

    func rescan(_ wallet: DaoWalletSnapshot) async throws -> Int64 {
        try await feed.rescanForOlderDeposits(t: target(wallet)).int64Value
    }

    func txStatus(_ hash: String) async throws -> String? {
        try await feed.transactionStatus(txHash: hash)
    }

    func estimateFee(inputs: Int, outputs: Int) -> Int64 {
        feed.estimateFee(inputCount: Int32(inputs), outputCount: Int32(outputs))
    }

    private static func kotlin(_ outPoint: DaoOutPoint) -> OutPoint {
        OutPoint(txHash: outPoint.txHash, index: outPoint.index)
    }
}

enum DaoFeedError: Error, Equatable {
    case unreadableAddress
}

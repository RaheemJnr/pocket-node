import Foundation
@preconcurrency import PocketNodeCore

/// Which wallet and network the sync layer is on, readable from any thread.
///
/// The startup reconciler asks this from its own Kotlin coroutine, between
/// transactions, to learn whether the wallet it started for is still the one on
/// screen. `SyncService` is main-actor isolated, so a closure reading
/// `activeWalletId` off it would be a main-actor access from a Kotlin thread:
/// Swift 6 refuses it, and it would be a real race if it did not. The service
/// mirrors the wallet into this box on every swap instead (the `syncingFlag`
/// pattern in `SyncingFlag.swift`).
final class ReconcileContextBox: NSObject, ReconcileContext, @unchecked Sendable {
    private let wallet = SharedValueBox<String?>(nil)
    private let network: String

    init(network: String) {
        self.network = network
    }

    func set(walletId: String?) {
        wallet.set(walletId)
    }

    func activeWalletId() -> String? {
        wallet.get()
    }

    func networkName() -> String {
        network
    }
}

// MARK: - Background handlers

extension SyncService: BackgroundNode {
    func ensureReady() async -> Bool {
        do {
            try await ensureVerifiedCache()
            return true
        } catch {
            return false
        }
    }

    func reconcilePending(walletIds: [String], deadlineEpochMs: Int64) async {
        let source = LedgerStatusSource(ledger: ledger)
        for id in walletIds {
            guard !Task.isCancelled else { return }
            do {
                _ = try await startupReconciler.reconcileOnce(
                    walletId: id,
                    networkName: network.name,
                    statusSource: source,
                    deadlineEpochMs: deadlineEpochMs
                )
            } catch {
                return
            }
        }
    }
}

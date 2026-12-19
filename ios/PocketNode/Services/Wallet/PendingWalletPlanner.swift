import Foundation

/// What to do with a wallet left in the pending-add journal
/// (``WalletStore/beginAdd(_:)``) by an add that did not finish: its keys
/// may have been stored, or not, before the process stopped or the list
/// write failed.
///
/// Pure. `LaunchGate` carries the answer out on the next reroute, under the
/// wallet write lock so it never races an add that is still running.
enum PendingWalletPlanner {
    enum Action: Equatable {
        /// The keys landed: list the wallet (non-active).
        case commit(String)
        /// Nothing to list: drop the journal entry. Never a key action.
        case discard(String)
        /// The Keychain cannot say yet; ask again next time.
        case wait
    }

    /// First match wins:
    /// 1. the id is already listed: discard (the commit landed);
    /// 2. the id cannot name a key slot: discard;
    /// 3. its envelope is present: commit;
    /// 4. its envelope is confirmed absent: discard (the keys never landed);
    /// 5. the envelope lookup was refused: wait.
    static func plan(pending: WalletRecord, listedIds: Set<String>, envelope: KeyMaterialPresence) -> Action {
        if listedIds.contains(pending.id) { return .discard(pending.id) }
        guard pending.keyID != nil else { return .discard(pending.id) }
        switch envelope {
        case .present: return .commit(pending.id)
        case .absent: return .discard(pending.id)
        case .unknown: return .wait
        }
    }
}

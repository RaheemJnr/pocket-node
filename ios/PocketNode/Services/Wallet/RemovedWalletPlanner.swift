import Foundation

/// What to do next with a removed wallet's tombstone (``RemovedWallet``): its
/// keys, then its database rows, then the tombstone itself.
///
/// Pure. `LaunchGate.settleRemovedWallets()` carries one action out per
/// tombstone per pass, under the wallet write lock, after reading the
/// Keychain.
///
/// The one destructive action is ``Action/deleteKeys(_:)``. It is planned
/// only when all of these hold at once:
/// - the id is not listed or pending (rule 1 catches it first), because the
///   tombstone was written in the same atomic write that dropped its record;
/// - the keys are not yet marked gone;
/// - the Keychain answered ``KeyMaterialPresence/present``. An
///   ``KeyMaterialPresence/unknown`` answer always waits.
enum RemovedWalletPlanner {
    enum Action: Equatable {
        /// The wallet is listed or pending again: the tombstone is stale and
        /// goes. Never a key action.
        case dropTombstone(String)
        /// Delete the wallet's exact key accounts and its Secure Enclave key.
        case deleteKeys(String)
        /// The Keychain confirms there is nothing to delete: record that.
        case markKeysGone(String)
        /// Delete the wallet's database rows. `network` is the one that is
        /// not yet purged (`"mainnet"` or `"testnet"`); the purge itself
        /// covers both databases and reports which succeeded.
        case purge(id: String, network: String)
        /// The Keychain cannot say yet; ask again next time.
        case wait
    }

    /// The networks a purge has to cover.
    static let networks = ["mainnet", "testnet"]

    /// First match wins:
    /// 1. the id is listed or pending: drop the tombstone;
    /// 2. the keys are not marked gone: present deletes them, absent marks
    ///    them gone, unknown waits;
    /// 3. the open network is not yet purged: purge it;
    /// 4. both networks are purged: drop the tombstone;
    /// 5. otherwise the other network is the one left: purge it.
    static func plan(
        tombstone: RemovedWallet,
        listedOrPendingIds: Set<String>,
        envelope: KeyMaterialPresence,
        openNetwork: String
    ) -> Action {
        if listedOrPendingIds.contains(tombstone.id) { return .dropTombstone(tombstone.id) }
        if !tombstone.keysGone {
            switch envelope {
            case .present: return .deleteKeys(tombstone.id)
            case .absent: return .markKeysGone(tombstone.id)
            case .unknown: return .wait
            }
        }
        let purged = Set(tombstone.purgedNetworks)
        if !purged.contains(openNetwork) {
            return .purge(id: tombstone.id, network: openNetwork)
        }
        if Set(networks).isSubset(of: purged) {
            return .dropTombstone(tombstone.id)
        }
        return .purge(id: tombstone.id, network: openNetwork == "mainnet" ? "testnet" : "mainnet")
    }
}

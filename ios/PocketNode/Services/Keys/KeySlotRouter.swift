import Foundation

/// The answer to one Keychain lookup: a value, a confirmed absence, or a
/// lookup that was refused (``unknown``), which is never read as absent.
enum Lookup<T: Equatable & Sendable>: Equatable, Sendable {
    case present(T)
    case absent
    case unknown
}

/// Which envelope accounts exist, from one ``KeyValueStoring/accounts()`` call.
struct EnvelopeInventory: Equatable, Sendable {
    /// `wallet.envelope` is there.
    var legacy: Bool
    /// The ids with a `wallet.envelope.<id>`.
    var perWallet: Set<WalletKeyID>
    /// The ids with a `wallet.envelope.adopted.<id>`.
    var adopted: Set<WalletKeyID>
    /// Some account under the envelope prefix does not parse. It counts as an
    /// envelope for presence, and nothing is deleted or adopted beside it; an
    /// id whose own exact account exists still routes to it.
    var malformed: Bool

    init(legacy: Bool = false, perWallet: Set<WalletKeyID> = [], adopted: Set<WalletKeyID> = [], malformed: Bool = false) {
        self.legacy = legacy
        self.perWallet = perWallet
        self.adopted = adopted
        self.malformed = malformed
    }

    /// Sorts `accounts` by kind; accounts that are not envelopes are ignored.
    init(accounts: [String]) {
        self.init()
        for account in accounts {
            switch WalletKeyAccount.parse(account) {
            case .legacy: legacy = true
            case .perWallet(let id): perWallet.insert(id)
            case .adopted(let id): adopted.insert(id)
            case .malformed: malformed = true
            case nil: break
            }
        }
    }

    var isEmpty: Bool { !legacy && perWallet.isEmpty && adopted.isEmpty && !malformed }
}

/// Which Secure Enclave tag wraps a slot's envelope. Decided by the
/// account's kind alone, never by which keys happen to be present.
enum KeyTagKind: Equatable, Sendable {
    /// The legacy tag: `wallet.envelope` and `wallet.envelope.adopted.<id>`.
    case legacy
    /// The wallet's own tag: `wallet.envelope.<id>`.
    case perWallet
}

/// Where a wallet's keys are read from and written to.
struct KeySlot: Equatable, Sendable {
    let account: String
    let tagKind: KeyTagKind
    let walletID: WalletKeyID
}

enum KeySlotRoute: Equatable, Sendable {
    case slot(KeySlot)
    /// The inventory could not be read, or a malformed account is there and
    /// the id has no exact account of its own to route to.
    case unknown
}

/// Who the key material on this device belongs to, for the paths that have
/// no record to name a wallet (rebuilding metadata, importing over dead keys).
enum SoleKeyOwner: Equatable, Sendable {
    /// No envelope at all.
    case none
    /// Exactly one id across the adopted and per-wallet envelopes, and no
    /// legacy envelope.
    case wallet(WalletKeyID)
    /// Only the legacy envelope, not yet adopted by any id.
    case legacyUnadopted
    /// More than one id, or the legacy envelope beside any other envelope.
    case ambiguous
    /// The inventory could not be read or holds a malformed account.
    case unknown
}

/// Pure routing from an inventory to a slot. No Security calls.
///
/// The rules, first match wins, for id X:
/// 1. An unreadable inventory routes nowhere (``KeySlotRoute/unknown``). A
///    malformed account beside the others leaves rules 2 and 4 standing and
///    makes rules 3 and 5 unknown.
/// 2. `wallet.envelope.X` wins: a per-wallet envelope is only ever written
///    after its fresh key wrapped successfully.
/// 3. `wallet.envelope` next: while the legacy envelope exists it is the
///    authority, but only beside a wallet list of at most one wallet
///    (`legacyMayRoute`): the legacy envelope only ever belonged to a
///    device's single wallet. Beside a list of several wallets, or one whose
///    size is unknown, an id without its own envelope routes
///    ``KeySlotRoute/unknown``: never to the legacy envelope (it may be
///    another wallet's keys), never to an adopted copy (the legacy one may
///    have moved on since), and never as absent.
/// 4. `wallet.envelope.adopted.X`.
/// 5. Otherwise `wallet.envelope.X`, which reads as absent.
///
/// So no input ever routes to an absent slot while the legacy envelope or
/// X's adopted one exists.
enum KeySlotRouter {
    /// - Parameter legacyMayRoute: whether the wallet list beside the keys
    ///   holds at most one wallet (no list counts). Required, so every call
    ///   site has to say.
    static func route(for id: WalletKeyID, inventory: Lookup<EnvelopeInventory>, legacyMayRoute: Bool) -> KeySlotRoute {
        guard case .present(let inventory) = inventory else { return .unknown }
        // A malformed account (a name this build cannot parse) says nothing
        // about an id whose own exact account is there, so that routing
        // stands. Anything that would rest on an absence, or on the legacy
        // envelope's single-wallet rule, is unknown beside one.
        let malformed = inventory.malformed
        let perWallet = KeySlot(account: WalletKeyAccount.envelope(for: id), tagKind: .perWallet, walletID: id)
        if inventory.perWallet.contains(id) { return .slot(perWallet) }
        if inventory.legacy {
            guard !malformed, legacyMayRoute else { return .unknown }
            return .slot(KeySlot(account: WalletKeyAccount.legacyEnvelope, tagKind: .legacy, walletID: id))
        }
        if inventory.adopted.contains(id) {
            return .slot(KeySlot(account: WalletKeyAccount.adopted(for: id), tagKind: .legacy, walletID: id))
        }
        return malformed ? .unknown : .slot(perWallet)
    }

    /// Keys with no record that no single wallet provably owns: the legacy
    /// envelope beside another envelope, more than one wallet's, or any
    /// account this build cannot parse (nothing it holds can be matched to a
    /// record, and nothing would ever clear it). The legacy envelope beside
    /// only its own adopted copy is not this: that is a migration stopped
    /// between its copy and its delete, which the next pass finishes.
    static func hasUnmatchedKeys(_ inventory: Lookup<EnvelopeInventory>) -> Bool {
        guard case .present(let readable) = inventory else { return false }
        if readable.malformed { return true }
        guard soleOwner(inventory) == .ambiguous else { return false }
        let migrationInFlight = readable.legacy && readable.perWallet.isEmpty && readable.adopted.count == 1
        return !migrationInFlight
    }

    static func soleOwner(_ inventory: Lookup<EnvelopeInventory>) -> SoleKeyOwner {
        guard case .present(let inventory) = inventory, !inventory.malformed else { return .unknown }
        let ids = inventory.perWallet.union(inventory.adopted)
        if ids.isEmpty {
            return inventory.legacy ? .legacyUnadopted : .none
        }
        // The legacy envelope beside any other envelope has no proven owner
        // without a record: it may be a different wallet an older build
        // created. Naming one would let a record be written for it and the
        // next migration delete the other.
        guard !inventory.legacy, ids.count == 1, let only = ids.first else { return .ambiguous }
        return .wallet(only)
    }
}

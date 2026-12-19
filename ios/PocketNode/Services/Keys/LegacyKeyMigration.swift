import Foundation

/// Moves the single legacy envelope (`wallet.envelope`) to the first
/// wallet's id, as `wallet.envelope.adopted.<id>`, byte for byte.
///
/// No decrypt, no re-wrap, no prompt, and no change to the Secure Enclave:
/// the key at the legacy tag stays exactly where it is, so the label the
/// envelope records still matches and the wallet's health reads the same
/// before and after. The wallet moves to a key of its own only on its next
/// key replacement (``WalletKeyStore/replaceUnusableKeys(for:with:allowingSuspended:)``).
///
/// Nothing new is persisted: the Keychain items are the record of progress.
/// Whether the legacy envelope exists, which adopted and per-wallet envelopes
/// exist, and whether the adopted copy equals the legacy one decide every
/// step, re-observed after each single Keychain operation. This type is the
/// pure planner; ``WalletKeyStore/migrateLegacyKeysIfNeeded(metadata:)``
/// observes and carries the steps out.
///
/// Invariants, pinned by tests:
/// - The legacy envelope is deleted only when its adopted copy was read back
///   equal to it in the same observation, or the wallet's own per-wallet
///   envelope reads usable.
/// - The wallet never has zero envelopes: the copy lands before any delete.
/// - No delete is ever planned from a lookup that was refused.
enum LegacyKeyMigration {
    /// What `wallet.json` says, as the migration needs it.
    enum Metadata: Equatable, Sendable {
        /// A readable record with a valid id: the only wallet in the list.
        case record(WalletKeyID)
        /// A readable list of more than one wallet, whose active one has a
        /// valid id. The legacy envelope belonged to a single wallet, and
        /// beside several nothing proves which: it is never adopted, copied
        /// or deleted here (the pass waits as ``WaitReason/ambiguous``).
        /// Cleanups that need no legacy envelope still run for the active id.
        case oneOfMany(active: WalletKeyID)
        /// No file, or one that does not decode (it is set aside and rebuilt
        /// anyway, with a new id).
        case missing
        /// A file that cannot be read, or a record whose id cannot name a
        /// key slot. Nothing may be adopted under a guessed id.
        case unreadable
    }

    /// One observation of the store.
    struct Observed: Equatable, Sendable {
        /// The reinstall marker has been recorded (``InstallMarker``).
        var installCleared: Bool
        var inventory: Lookup<EnvelopeInventory>
        /// `wallet.envelope`.
        var legacyBytes: Lookup<Data>
        /// Every `wallet.envelope.adopted.<id>`.
        var adoptedBytes: [WalletKeyID: Lookup<Data>]
        /// The health of `wallet.envelope.<target>`, when it exists.
        var targetPerWalletHealth: KeyHealth?
        /// The key at the legacy tag.
        var legacyKeyLabel: WrappingKeyLabel
        var metadata: Metadata
    }

    enum WaitReason: Equatable, Sendable {
        /// The reinstall wipe has not completed: stale items from an earlier
        /// install must never be adopted.
        case notCleared
        /// A Keychain lookup was refused, an account is malformed, or a copy
        /// did not read back equal.
        case unreadable
        /// The record cannot be read or its id cannot name a slot.
        case metadataUnreadable
        /// The legacy envelope sits beside this wallet's own envelope, which
        /// does not read usable: neither is deleted.
        case perWalletNotUsable
        /// An adopted envelope for another id exists and cannot be proven dead.
        case foreignAdoptedCopy
        /// No record, and the envelopes name more than one possible owner.
        case ambiguous
    }

    enum Step: Equatable, Sendable {
        case nothingToDo
        case wait(WaitReason)
        /// No record and nothing adopted yet: mint an id for this pass.
        case mintTarget
        /// Delete another id's adopted envelope, proven by labels to wrap
        /// nothing that exists.
        case deleteForeignAdopted(WalletKeyID)
        /// Write the legacy bytes to the id's adopted account, then read them
        /// back and require equality.
        case copyLegacy(to: WalletKeyID)
        /// Delete the legacy envelope: the commit.
        case deleteLegacy
        /// Delete the id's adopted envelope, left beside its usable
        /// per-wallet envelope by a replacement that stopped after its commit.
        case deleteAdopted(WalletKeyID)
        /// Delete the key at the legacy tag: no legacy or adopted envelope
        /// is left for it to wrap.
        case deleteOrphanLegacyKey
    }

    enum Outcome: Equatable, Sendable {
        /// Nothing was there to do.
        case notNeeded
        /// The legacy envelope now lives at this id's adopted account.
        case migrated(WalletKeyID)
        /// Leftovers were removed; no adoption happened in this pass.
        case cleaned
        /// Stopped without finishing; every read still routes to a usable
        /// slot, and the next pass retries.
        case waiting(WaitReason)
    }

    /// The id the legacy envelope is adopted under: the record's id; with no
    /// record, the only adopted id (an earlier pass minted it and its copy
    /// landed); otherwise nil.
    static func target(_ observed: Observed) -> WalletKeyID? {
        switch observed.metadata {
        case .record(let id), .oneOfMany(active: let id):
            return id
        case .unreadable:
            return nil
        case .missing:
            guard case .present(let inventory) = observed.inventory,
                  !inventory.malformed,
                  inventory.adopted.count == 1
            else { return nil }
            return inventory.adopted.first
        }
    }

    /// The single next step, first matching rule wins.
    ///
    /// - P0: the reinstall wipe has not run, the inventory is unreadable or
    ///   malformed: wait.
    /// - P1 (no legacy envelope): delete an adopted envelope left beside a
    ///   usable per-wallet one; delete the legacy-tag key when no legacy or
    ///   adopted envelope is left; otherwise nothing.
    /// - P2 (legacy beside the target's per-wallet envelope): delete the
    ///   legacy one only if the per-wallet one reads usable, else wait.
    /// - P3 (legacy beside another id's adopted copy): delete that copy only
    ///   on label proof that it wraps nothing, else wait.
    /// - P4: copy the legacy envelope to the target's adopted account when
    ///   that is absent or differs (the legacy one wins).
    /// - P5: the copy equals the legacy envelope: delete the legacy one.
    ///
    /// - Parameter target: ``target(_:)``, or the id minted for this pass.
    static func nextStep(_ observed: Observed, target: WalletKeyID?) -> Step {
        // P0
        guard observed.installCleared else { return .wait(.notCleared) }
        guard case .present(let inventory) = observed.inventory, !inventory.malformed else {
            return .wait(.unreadable)
        }

        // P1
        guard inventory.legacy else {
            if let target,
               inventory.perWallet.contains(target),
               inventory.adopted.contains(target),
               observed.targetPerWalletHealth == .usable {
                return .deleteAdopted(target)
            }
            // Only with metadata that reads (a record, or confirmed missing):
            // nothing is deleted while any lookup is refused.
            if inventory.adopted.isEmpty, observed.metadata != .unreadable, case .label = observed.legacyKeyLabel {
                return .deleteOrphanLegacyKey
            }
            return .nothingToDo
        }

        // The legacy envelope is here, beside a list of several wallets:
        // nothing is minted, copied or deleted.
        if case .oneOfMany = observed.metadata { return .wait(.ambiguous) }

        guard let target else {
            switch observed.metadata {
            case .missing:
                // Minting is only safe with nothing else to belong to: a
                // per-wallet or adopted envelope with no record could be the
                // legacy envelope's owner, or not.
                return inventory.adopted.isEmpty && inventory.perWallet.isEmpty ? .mintTarget : .wait(.ambiguous)
            case .unreadable, .record, .oneOfMany:
                return .wait(.metadataUnreadable)
            }
        }

        // Nothing below acts on a legacy envelope whose own read was refused,
        // not even P2's delete, which does not need its bytes: no delete is
        // ever planned beside a lookup that failed.
        guard case .present(let legacy) = observed.legacyBytes else { return .wait(.unreadable) }

        // P2. Only when nothing else could own the legacy envelope: beside
        // another wallet's envelope (a phrase restore under a new id over
        // unmatched keys leaves exactly this) its owner is unproven, and an
        // envelope of unproven ownership is never deleted.
        if inventory.perWallet.contains(target) {
            let others = inventory.perWallet.union(inventory.adopted).subtracting([target])
            guard others.isEmpty else { return .wait(.ambiguous) }
            return observed.targetPerWalletHealth == .usable ? .deleteLegacy : .wait(.perWalletNotUsable)
        }

        // P3
        let foreign = inventory.adopted.subtracting([target]).sorted { $0.rawValue < $1.rawValue }
        if let other = foreign.first {
            let dead = provesAdoptedCopyDead(
                observed.adoptedBytes[other] ?? .unknown,
                legacy: legacy,
                legacyKeyLabel: observed.legacyKeyLabel
            )
            return dead ? .deleteForeignAdopted(other) : .wait(.foreignAdoptedCopy)
        }

        // P4 / P5
        guard inventory.adopted.contains(target) else { return .copyLegacy(to: target) }
        switch observed.adoptedBytes[target] ?? .unknown {
        case .unknown:
            return .wait(.unreadable)
        case .present(let adopted) where adopted == legacy:
            return .deleteLegacy
        case .present, .absent:
            return .copyLegacy(to: target)
        }
    }

    /// Label proof that an adopted envelope wraps nothing that exists: it is
    /// version 2 with a real (not retired) label; the key at the legacy tag
    /// has a readable label that differs from it; and the legacy envelope
    /// records exactly that key's label. Any other answer, a version 1
    /// envelope or an unreadable label included, is no proof.
    static func provesAdoptedCopyDead(_ adopted: Lookup<Data>, legacy: Data, legacyKeyLabel: WrappingKeyLabel) -> Bool {
        guard case .label(let keyLabel) = legacyKeyLabel,
              case .present(let adoptedBytes) = adopted,
              let adoptedEnvelope = try? WalletKeyEnvelope.decode(adoptedBytes),
              let adoptedLabel = adoptedEnvelope.keyLabel,
              WalletKeyEnvelope.retireReason(of: adoptedLabel) == nil,
              adoptedLabel != keyLabel,
              let legacyEnvelope = try? WalletKeyEnvelope.decode(legacy),
              legacyEnvelope.keyLabel == keyLabel
        else { return false }
        return true
    }
}

extension LegacyKeyMigration.Metadata {
    /// The one mapping from a read of `wallet.json` to what the migration may
    /// act on. Both the launch gate and the wallet creator use it, so the two
    /// can never disagree about whose keys the legacy envelope is.
    ///
    /// - missing or undecodable: ``missing`` (an undecodable file is set
    ///   aside and rebuilt with a new id anyway);
    /// - unreadable, or a newer build's list (read-only): ``unreadable``;
    /// - a list whose active record has no id that can name a key slot:
    ///   ``unreadable``, so nothing is adopted under a guess;
    /// - one wallet: ``record(_:)``; more than one: ``oneOfMany(active:)``.
    static func from(_ state: WalletListState) -> Self {
        switch state {
        case .missing, .undecodable:
            return .missing
        case .unreadable, .loaded(_, isReadOnly: true):
            return .unreadable
        case .loaded(let list, isReadOnly: false):
            guard let id = list.active.keyID else { return .unreadable }
            return list.records.count > 1 ? .oneOfMany(active: id) : .record(id)
        }
    }
}

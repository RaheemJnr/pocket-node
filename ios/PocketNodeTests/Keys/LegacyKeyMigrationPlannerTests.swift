import XCTest

@testable import PocketNode

/// The pure migration planner: every rule P0 to P5 by example, then an
/// invariant sweep over every combination of observations.
final class LegacyKeyMigrationPlannerTests: XCTestCase {
    private typealias M = LegacyKeyMigration

    private let t = WalletKeyID("T")!
    private let o = WalletKeyID("O")!
    private let keyLabel = Data(repeating: 0xAA, count: 20)
    private let otherLabel = Data(repeating: 0xBB, count: 20)

    private func envelope(label: Data?, fill: UInt8 = 1) -> Data {
        WalletKeyEnvelope.encode(
            wrappedDataKey: Data(repeating: fill, count: 64),
            ciphertext: Data(repeating: fill, count: 40),
            keyLabel: label
        )
    }

    private var legacy: Data { envelope(label: keyLabel) }

    private func observed(
        cleared: Bool = true,
        inventory: Lookup<EnvelopeInventory>,
        legacyBytes: Lookup<Data>? = nil,
        adopted: [WalletKeyID: Lookup<Data>] = [:],
        health: KeyHealth? = nil,
        label: WrappingKeyLabel? = nil,
        metadata: M.Metadata? = nil
    ) -> M.Observed {
        var legacyLookup: Lookup<Data> = .absent
        if case .present(let inv) = inventory, inv.legacy { legacyLookup = .present(legacy) }
        return M.Observed(
            installCleared: cleared,
            inventory: inventory,
            legacyBytes: legacyBytes ?? legacyLookup,
            adoptedBytes: adopted,
            targetPerWalletHealth: health,
            legacyKeyLabel: label ?? .label(keyLabel),
            metadata: metadata ?? .record(t)
        )
    }

    private func step(_ o: M.Observed) -> M.Step {
        M.nextStep(o, target: M.target(o))
    }

    // MARK: - P0

    func testP0WaitsUntilTheInstallIsCleared() {
        XCTAssertEqual(step(observed(cleared: false, inventory: .present(EnvelopeInventory(legacy: true)))), .wait(.notCleared))
    }

    func testP0WaitsOnAnUnreadableOrMalformedInventory() {
        XCTAssertEqual(step(observed(inventory: .unknown)), .wait(.unreadable))
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(legacy: true, malformed: true)))), .wait(.unreadable))
    }

    // MARK: - P1

    func testP1aDeletesAnAdoptedLeftoverBesideAUsablePerWalletEnvelope() {
        let inv = EnvelopeInventory(perWallet: [t], adopted: [t])
        XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [t: .present(legacy)], health: .usable)), .deleteAdopted(t))
        for health in [KeyHealth.invalidated, .suspended, .unknown, .absent] {
            XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [t: .present(legacy)], health: health)), .nothingToDo)
        }
    }

    func testP1bDeletesTheLegacyKeyOnlyWithNoLegacyOrAdoptedEnvelope() {
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory()))), .deleteOrphanLegacyKey)
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(perWallet: [t])), health: .usable)), .deleteOrphanLegacyKey)
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory()), label: .absent)), .nothingToDo)
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory()), label: .unknown)), .nothingToDo)
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(adopted: [t])), adopted: [t: .present(legacy)])), .nothingToDo)
    }

    /// Nothing is deleted while the metadata cannot be read (review F4); a
    /// confirmed missing file is readable.
    func testP1bWaitsOnUnreadableMetadata() {
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory()), metadata: .unreadable)), .nothingToDo)
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory()), metadata: .missing)), .deleteOrphanLegacyKey)
    }

    func testP1cMigratedDeviceHasNothingToDo() {
        let inv = EnvelopeInventory(adopted: [t])
        XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [t: .present(legacy)])), .nothingToDo)
    }

    // MARK: - Targets

    func testTargetIsTheRecordThenTheSoleAdoptedId() {
        XCTAssertEqual(M.target(observed(inventory: .present(EnvelopeInventory(legacy: true)), metadata: .record(t))), t)
        XCTAssertEqual(M.target(observed(inventory: .present(EnvelopeInventory(legacy: true, adopted: [o])), metadata: .missing)), o)
        XCTAssertNil(M.target(observed(inventory: .present(EnvelopeInventory(legacy: true, adopted: [o, t])), metadata: .missing)))
        XCTAssertNil(M.target(observed(inventory: .present(EnvelopeInventory(legacy: true)), metadata: .missing)))
        XCTAssertNil(M.target(observed(inventory: .present(EnvelopeInventory(legacy: true, adopted: [o])), metadata: .unreadable)))
    }

    func testMissingMetadataMintsOnlyWithNothingElseToBelongTo() {
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(legacy: true)), metadata: .missing)), .mintTarget)
        XCTAssertEqual(
            step(observed(inventory: .present(EnvelopeInventory(legacy: true, perWallet: [o])), health: .usable, metadata: .missing)),
            .wait(.ambiguous)
        )
        XCTAssertEqual(
            step(observed(inventory: .present(EnvelopeInventory(legacy: true, adopted: [o, t])),
                          adopted: [o: .present(legacy), t: .present(legacy)], metadata: .missing)),
            .wait(.ambiguous)
        )
        // A minted target is then copied to.
        let mint = observed(inventory: .present(EnvelopeInventory(legacy: true)), metadata: .missing)
        XCTAssertEqual(M.nextStep(mint, target: t), .copyLegacy(to: t))
    }

    func testUnreadableMetadataWaitsWhileTheLegacyEnvelopeIsThere() {
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(legacy: true)), metadata: .unreadable)), .wait(.metadataUnreadable))
    }

    // MARK: - P2

    func testP2DeletesTheLegacyEnvelopeOnlyBesideAUsablePerWalletOne() {
        let inv = EnvelopeInventory(legacy: true, perWallet: [t])
        XCTAssertEqual(step(observed(inventory: .present(inv), health: .usable)), .deleteLegacy)
        for health in [KeyHealth.invalidated, .suspended, .unknown, .absent] {
            XCTAssertEqual(step(observed(inventory: .present(inv), health: health)), .wait(.perWalletNotUsable))
        }
    }

    /// After the phrase restore over unmatched keys: a record for the new
    /// id, its usable per-wallet envelope, and the leftovers (the legacy
    /// envelope beside another wallet's per-wallet or adopted one). The
    /// legacy envelope's owner is unproven, so nothing is deleted (review R2).
    func testP2LeavesTheLegacyEnvelopeBesideAnotherWalletsEnvelopeAlone() {
        let leftovers: [EnvelopeInventory] = [
            EnvelopeInventory(legacy: true, perWallet: [t, o]),
            EnvelopeInventory(legacy: true, perWallet: [t], adopted: [o]),
            EnvelopeInventory(legacy: true, perWallet: [t, o], adopted: [o]),
        ]
        for inventory in leftovers {
            for health in [KeyHealth.usable, .invalidated, .unknown] {
                XCTAssertEqual(
                    step(observed(inventory: .present(inventory), adopted: [o: .present(envelope(label: otherLabel, fill: 2))], health: health)),
                    .wait(.ambiguous),
                    "\(inventory) \(health)"
                )
            }
        }
    }

    // MARK: - P3

    func testP3DeletesAForeignAdoptedCopyOnlyOnLabelProof() {
        let inv = EnvelopeInventory(legacy: true, adopted: [o])
        let dead = envelope(label: otherLabel, fill: 2)
        XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [o: .present(dead)])), .deleteForeignAdopted(o))

        // Each failing precondition is a wait, never a delete.
        let cases: [(String, M.Observed)] = [
            ("foreign v1", observed(inventory: .present(inv), adopted: [o: .present(envelope(label: nil, fill: 2))])),
            ("foreign retired", observed(inventory: .present(inv), adopted: [o: .present(envelope(label: Data([0x02]), fill: 2))])),
            ("foreign label matches the key", observed(inventory: .present(inv), adopted: [o: .present(envelope(label: keyLabel, fill: 2))])),
            ("foreign unreadable", observed(inventory: .present(inv), adopted: [o: .unknown])),
            ("foreign unparseable", observed(inventory: .present(inv), adopted: [o: .present(Data([0x09]))])),
            ("key label unknown", observed(inventory: .present(inv), adopted: [o: .present(dead)], label: .unknown)),
            ("key absent", observed(inventory: .present(inv), adopted: [o: .present(dead)], label: .absent)),
            ("legacy v1", observed(inventory: .present(inv), legacyBytes: .present(envelope(label: nil)), adopted: [o: .present(dead)])),
            ("legacy label differs", observed(inventory: .present(inv), legacyBytes: .present(envelope(label: otherLabel)), adopted: [o: .present(dead)])),
        ]
        for (name, observation) in cases {
            XCTAssertEqual(step(observation), .wait(.foreignAdoptedCopy), name)
        }
        XCTAssertEqual(
            step(observed(inventory: .present(inv), legacyBytes: .unknown, adopted: [o: .present(dead)])),
            .wait(.unreadable)
        )
    }

    // MARK: - P4 / P5

    func testP4CopiesWhenTheAdoptedCopyIsAbsentOrDiffers() {
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(legacy: true)))), .copyLegacy(to: t))
        let inv = EnvelopeInventory(legacy: true, adopted: [t])
        XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [t: .present(envelope(label: keyLabel, fill: 9))])), .copyLegacy(to: t))
        XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [t: .unknown])), .wait(.unreadable))
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(legacy: true)), legacyBytes: .unknown)), .wait(.unreadable))
    }

    func testP5DeletesTheLegacyEnvelopeOnceTheCopyEqualsIt() {
        let inv = EnvelopeInventory(legacy: true, adopted: [t])
        XCTAssertEqual(step(observed(inventory: .present(inv), adopted: [t: .present(legacy)])), .deleteLegacy)
    }

    // MARK: - Beside a list of several wallets

    /// With the legacy envelope beside a list of several wallets, nothing is
    /// minted, copied or deleted, whatever else the Keychain holds.
    func testOneOfManyWithTheLegacyEnvelopeAlwaysWaits() {
        for perWallet in [false, true] {
            for adoptedT in [false, true] {
                for adoptedO in [false, true] {
                    let inv = EnvelopeInventory(
                        legacy: true,
                        perWallet: perWallet ? [t] : [],
                        adopted: Set((adoptedT ? [t] : []) + (adoptedO ? [o] : []))
                    )
                    for health in [KeyHealth.usable, .invalidated, nil] {
                        let next = step(observed(
                            inventory: .present(inv),
                            adopted: [t: .present(legacy), o: .present(envelope(label: otherLabel, fill: 2))],
                            health: health,
                            metadata: .oneOfMany(active: t)
                        ))
                        XCTAssertEqual(next, .wait(.ambiguous), "\(inv)")
                    }
                }
            }
        }
    }

    /// With no legacy envelope, the cleanups run for the active id exactly
    /// as they do for a single record.
    func testOneOfManyWithoutTheLegacyEnvelopeCleansUpLikeASingleRecord() {
        let leftover = EnvelopeInventory(perWallet: [t], adopted: [t])
        XCTAssertEqual(
            step(observed(inventory: .present(leftover), adopted: [t: .present(legacy)], health: .usable, metadata: .oneOfMany(active: t))),
            .deleteAdopted(t)
        )
        XCTAssertEqual(step(observed(inventory: .present(EnvelopeInventory(perWallet: [t, o])), health: .usable, metadata: .oneOfMany(active: t))), .deleteOrphanLegacyKey)
        XCTAssertEqual(M.target(observed(inventory: .present(EnvelopeInventory()), metadata: .oneOfMany(active: t))), t)
    }

    func testMetadataFromTheListState() {
        let one = WalletRecord(id: "T", name: "T", type: "raw_key", mainnetAddress: "m", testnetAddress: "t", createdAt: 1)
        let two = WalletRecord(id: "O", name: "O", type: "raw_key", mainnetAddress: "m2", testnetAddress: "t2", createdAt: 1)
        let bad = WalletRecord(id: "a.b", name: "B", type: "raw_key", mainnetAddress: "m3", testnetAddress: "t3", createdAt: 1)
        XCTAssertEqual(M.Metadata.from(.missing), .missing)
        XCTAssertEqual(M.Metadata.from(.undecodable), .missing)
        XCTAssertEqual(M.Metadata.from(.unreadable), .unreadable)
        XCTAssertEqual(M.Metadata.from(.loaded(WalletList(records: [one], activeWalletId: "T"), isReadOnly: true)), .unreadable)
        XCTAssertEqual(M.Metadata.from(.loaded(WalletList(records: [one], activeWalletId: "T"), isReadOnly: false)), .record(t))
        XCTAssertEqual(M.Metadata.from(.loaded(WalletList(records: [one, two], activeWalletId: "T"), isReadOnly: false)), .oneOfMany(active: t))
        XCTAssertEqual(M.Metadata.from(.loaded(WalletList(records: [bad, one], activeWalletId: "a.b"), isReadOnly: false)), .unreadable)
    }

    // MARK: - Invariant sweep

    func testInvariantsHoldForEveryObservation() {
        var count = 0
        let inventories: [Lookup<EnvelopeInventory>] = {
            var out: [Lookup<EnvelopeInventory>] = [.unknown]
            for malformed in [false, true] {
                for legacy in [false, true] {
                    for perWallet in [false, true] {
                        for adoptedT in [false, true] {
                            for adoptedO in [false, true] {
                                out.append(.present(EnvelopeInventory(
                                    legacy: legacy,
                                    perWallet: perWallet ? [t] : [],
                                    adopted: Set((adoptedT ? [t] : []) + (adoptedO ? [o] : [])),
                                    malformed: malformed
                                )))
                            }
                        }
                    }
                }
            }
            return out
        }()
        let legacyLookups: [Lookup<Data>] = [.unknown, .absent, .present(legacy)]
        let adoptedT: [Lookup<Data>?] = [nil, .unknown, .present(legacy), .present(envelope(label: keyLabel, fill: 7))]
        let adoptedO: [Lookup<Data>?] = [nil, .unknown, .present(envelope(label: otherLabel, fill: 2)), .present(envelope(label: nil, fill: 2))]
        let healths: [KeyHealth?] = [nil, .usable, .invalidated, .suspended, .unknown, .absent]
        let labels: [WrappingKeyLabel] = [.label(keyLabel), .absent, .unknown]
        let metadatas: [M.Metadata] = [.record(t), .oneOfMany(active: t), .missing, .unreadable]

        for cleared in [true, false] {
            for inventory in inventories {
                for legacyBytes in legacyLookups {
                    for at in adoptedT {
                        for ao in adoptedO {
                            for health in healths {
                                for label in labels {
                                    for metadata in metadatas {
                                        var adopted: [WalletKeyID: Lookup<Data>] = [:]
                                        adopted[t] = at
                                        adopted[o] = ao
                                        let observation = M.Observed(
                                            installCleared: cleared, inventory: inventory, legacyBytes: legacyBytes,
                                            adoptedBytes: adopted, targetPerWalletHealth: health,
                                            legacyKeyLabel: label, metadata: metadata
                                        )
                                        let target = M.target(observation)
                                        let next = M.nextStep(observation, target: target)
                                        check(next, observation, target)
                                        count += 1
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        XCTAssertGreaterThan(count, 100_000)
    }

    private func check(_ step: M.Step, _ observation: M.Observed, _ target: WalletKeyID?) {
        let readable: EnvelopeInventory? = {
            guard case .present(let inv) = observation.inventory, !inv.malformed else { return nil }
            return inv
        }()
        switch step {
        case .nothingToDo, .wait, .mintTarget:
            return
        default:
            break
        }
        // Every step that touches the Keychain: cleared, readable inventory.
        guard observation.installCleared, let inventory = readable else {
            return XCTFail("\(step) planned from an unknown or uncleared observation: \(observation)")
        }
        switch step {
        case .deleteLegacy:
            guard let target, inventory.legacy, case .present(let legacyBytes) = observation.legacyBytes else {
                return XCTFail("deleteLegacy without a readable legacy envelope: \(observation)")
            }
            let copyEqual = inventory.adopted.contains(target) && observation.adoptedBytes[target] == .present(legacyBytes)
            let nobodyElse = inventory.perWallet.union(inventory.adopted).subtracting([target]).isEmpty
            let perWalletUsable = inventory.perWallet.contains(target) && observation.targetPerWalletHealth == .usable && nobodyElse
            XCTAssertTrue(copyEqual || perWalletUsable, "deleteLegacy with no surviving envelope: \(observation)")
        case .deleteAdopted(let id):
            XCTAssertEqual(id, target)
            XCTAssertTrue(inventory.perWallet.contains(id))
            XCTAssertEqual(observation.targetPerWalletHealth, .usable)
        case .deleteForeignAdopted(let id):
            XCTAssertNotEqual(id, target)
            guard case .present = observation.adoptedBytes[id] ?? .unknown,
                  case .label = observation.legacyKeyLabel,
                  case .present = observation.legacyBytes
            else { return XCTFail("foreign delete from an unknown lookup: \(observation)") }
        case .deleteOrphanLegacyKey:
            XCTAssertFalse(inventory.legacy)
            XCTAssertTrue(inventory.adopted.isEmpty)
            XCTAssertNotEqual(observation.metadata, .unreadable, "orphan delete with unreadable metadata")
            guard case .label = observation.legacyKeyLabel else { return XCTFail("orphan delete with no confirmed key") }
        case .copyLegacy:
            guard case .present = observation.legacyBytes else { return XCTFail("copy without legacy bytes") }
        case .nothingToDo, .wait, .mintTarget:
            break
        }
    }
}

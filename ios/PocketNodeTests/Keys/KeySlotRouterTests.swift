import XCTest

@testable import PocketNode

/// The pure routing table, exhaustively: inventory {unknown, malformed,
/// readable} x legacy x E(X) x A(X) x A(other).
final class KeySlotRouterTests: XCTestCase {
    private let x = WalletKeyID("X")!
    private let other = WalletKeyID("O")!

    private func inventory(legacy: Bool, perWallet: Bool, adopted: Bool, adoptedOther: Bool) -> EnvelopeInventory {
        EnvelopeInventory(
            legacy: legacy,
            perWallet: perWallet ? [x] : [],
            adopted: Set((adopted ? [x] : []) + (adoptedOther ? [other] : [])),
            malformed: false
        )
    }

    private var allReadable: [(EnvelopeInventory, Bool, Bool, Bool, Bool)] {
        var out: [(EnvelopeInventory, Bool, Bool, Bool, Bool)] = []
        for legacy in [false, true] {
            for perWallet in [false, true] {
                for adopted in [false, true] {
                    for adoptedOther in [false, true] {
                        out.append((inventory(legacy: legacy, perWallet: perWallet, adopted: adopted, adoptedOther: adoptedOther),
                                    legacy, perWallet, adopted, adoptedOther))
                    }
                }
            }
        }
        return out
    }

    func testUnknownAndMalformedInventoriesRouteNowhere() {
        XCTAssertEqual(KeySlotRouter.route(for: x, inventory: .unknown, legacyMayRoute: true), .unknown)
        XCTAssertEqual(KeySlotRouter.soleOwner(.unknown), .unknown)
    }

    /// A malformed account leaves an id's own exact account routable (its
    /// per-wallet envelope, or its adopted one with no legacy envelope), and
    /// makes everything resting on the legacy rule or on an absence unknown
    /// (review R2). Ownership stays unknown beside it.
    func testAMalformedAccountOnlyHidesRoutesThatRestOnTheLegacyRuleOrAnAbsence() {
        let perWalletSlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope.X", tagKind: .perWallet, walletID: x))
        let adoptedSlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope.adopted.X", tagKind: .legacy, walletID: x))
        for (inventory, legacy, perWallet, adopted, _) in allReadable {
            var malformed = inventory
            malformed.malformed = true
            let route = KeySlotRouter.route(for: x, inventory: .present(malformed), legacyMayRoute: true)
            let expected: KeySlotRoute
            if perWallet {
                expected = perWalletSlot
            } else if legacy {
                expected = .unknown
            } else if adopted {
                expected = adoptedSlot
            } else {
                expected = .unknown
            }
            XCTAssertEqual(route, expected, "\(malformed)")
            XCTAssertEqual(KeySlotRouter.soleOwner(.present(malformed)), .unknown)
            // With no record, an account nothing can parse is unmatched (review round 3).
            XCTAssertTrue(KeySlotRouter.hasUnmatchedKeys(.present(malformed)))
        }
    }

    func testUnmatchedKeysAreTheAmbiguousStatesOtherThanAMigrationInFlight() {
        XCTAssertTrue(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory(legacy: true, perWallet: [x]))))
        XCTAssertTrue(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory(legacy: true, adopted: [x, other]))))
        XCTAssertTrue(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory(perWallet: [x, other]))))
        // The legacy envelope beside its own copy: the next pass finishes it.
        XCTAssertFalse(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory(legacy: true, adopted: [x]))))
        XCTAssertFalse(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory(legacy: true))))
        XCTAssertFalse(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory(perWallet: [x]))))
        XCTAssertFalse(KeySlotRouter.hasUnmatchedKeys(.present(EnvelopeInventory())))
        XCTAssertFalse(KeySlotRouter.hasUnmatchedKeys(.unknown))
    }

    func testRoutingTable() {
        let perWalletSlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope.X", tagKind: .perWallet, walletID: x))
        let legacySlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope", tagKind: .legacy, walletID: x))
        let adoptedSlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope.adopted.X", tagKind: .legacy, walletID: x))

        for (inventory, legacy, perWallet, adopted, _) in allReadable {
            let route = KeySlotRouter.route(for: x, inventory: .present(inventory), legacyMayRoute: true)
            let expected: KeySlotRoute
            if perWallet {
                expected = perWalletSlot          // E(X) always wins
            } else if legacy {
                expected = legacySlot             // L beats A(X)
            } else if adopted {
                expected = adoptedSlot
            } else {
                expected = perWalletSlot          // reads absent
            }
            XCTAssertEqual(route, expected, "\(inventory)")

            // Never absent while L or A(X) exists: the slot named is one
            // that exists whenever either does.
            if legacy || adopted {
                guard case .slot(let slot) = route else { return XCTFail() }
                let exists = (slot.account == "wallet.envelope" && legacy)
                    || (slot.account == "wallet.envelope.adopted.X" && adopted)
                    || (slot.account == "wallet.envelope.X" && perWallet)
                XCTAssertTrue(exists, "\(inventory) routed to a missing slot")
            }
        }
    }

    /// I2: beside a list of several wallets (or one of unknown size) the
    /// legacy envelope routes for no id that lacks its own envelope: never
    /// to the legacy slot, never to an adopted copy, never as absent. An id
    /// with its own per-wallet envelope still routes to it.
    func testTheLegacyEnvelopeDoesNotRouteBesideSeveralWallets() {
        let perWalletSlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope.X", tagKind: .perWallet, walletID: x))
        let adoptedSlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope.adopted.X", tagKind: .legacy, walletID: x))
        for (inventory, legacy, perWallet, adopted, _) in allReadable {
            let route = KeySlotRouter.route(for: x, inventory: .present(inventory), legacyMayRoute: false)
            let expected: KeySlotRoute
            if perWallet {
                expected = perWalletSlot          // E(X) still wins
            } else if legacy {
                expected = .unknown               // never L, never A(X), never absent
            } else if adopted {
                expected = adoptedSlot
            } else {
                expected = perWalletSlot          // reads absent: no L to belong to anyone
            }
            XCTAssertEqual(route, expected, "\(inventory)")
            if legacy && !perWallet {
                XCTAssertNotEqual(
                    route,
                    .slot(KeySlot(account: "wallet.envelope", tagKind: .legacy, walletID: x)),
                    "the legacy envelope must never be read as another wallet's keys"
                )
            }
        }
    }

    /// With one wallet (or none) the table is unchanged: the legacy envelope
    /// is that wallet's.
    func testTheLegacyEnvelopeStillRoutesBesideOneWallet() {
        let legacySlot = KeySlotRoute.slot(KeySlot(account: "wallet.envelope", tagKind: .legacy, walletID: x))
        let inventory = EnvelopeInventory(legacy: true, adopted: [x])
        XCTAssertEqual(KeySlotRouter.route(for: x, inventory: .present(inventory), legacyMayRoute: true), legacySlot)
        XCTAssertEqual(KeySlotRouter.route(for: x, inventory: .present(inventory), legacyMayRoute: false), .unknown)
    }

    func testSoleOwner() {
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory())), .none)
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(legacy: true))), .legacyUnadopted)
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(perWallet: [x]))), .wallet(x))
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(adopted: [x]))), .wallet(x))
        // The legacy envelope beside anything else has no proven owner.
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(legacy: true, adopted: [x]))), .ambiguous)
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(legacy: true, perWallet: [x]))), .ambiguous)
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(perWallet: [x], adopted: [x]))), .wallet(x))
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(perWallet: [x], adopted: [other]))), .ambiguous)
        XCTAssertEqual(KeySlotRouter.soleOwner(.present(EnvelopeInventory(perWallet: [x, other]))), .ambiguous)
    }
}

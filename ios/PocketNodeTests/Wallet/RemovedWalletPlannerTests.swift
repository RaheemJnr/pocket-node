import XCTest

@testable import PocketNode

/// `RemovedWalletPlanner`: the one table that decides when a removed wallet's
/// keys may be deleted.
final class RemovedWalletPlannerTests: XCTestCase {
    private func plan(
        keysGone: Bool = false,
        purged: [String] = [],
        listed: Set<String> = [],
        envelope: KeyMaterialPresence = .present,
        open: String = "testnet"
    ) -> RemovedWalletPlanner.Action {
        RemovedWalletPlanner.plan(
            tombstone: RemovedWallet(id: "X", removedAt: 1, keysGone: keysGone, purgedNetworks: purged),
            listedOrPendingIds: listed,
            envelope: envelope,
            openNetwork: open
        )
    }

    // MARK: - Rule 1

    func testAListedOrPendingIdDropsTheTombstoneAndNeverDeletesKeys() {
        for envelope in [KeyMaterialPresence.present, .absent, .unknown] {
            for keysGone in [false, true] {
                XCTAssertEqual(
                    plan(keysGone: keysGone, listed: ["X"], envelope: envelope),
                    .dropTombstone("X"),
                    "envelope \(envelope), keysGone \(keysGone)"
                )
            }
        }
    }

    // MARK: - Rule 2

    func testPresentKeysAreDeleted() {
        XCTAssertEqual(plan(envelope: .present), .deleteKeys("X"))
    }

    func testAbsentKeysAreMarkedGone() {
        XCTAssertEqual(plan(envelope: .absent), .markKeysGone("X"))
    }

    func testAnUnknownAnswerAlwaysWaits() {
        XCTAssertEqual(plan(envelope: .unknown), .wait)
        XCTAssertEqual(plan(purged: ["mainnet", "testnet"], envelope: .unknown), .wait,
                       "even with both networks purged, unmarked keys wait")
    }

    func testKeysMarkedGoneAreNeverDeletedAgainWhateverTheKeychainSays() {
        for envelope in [KeyMaterialPresence.present, .absent, .unknown] {
            let action = plan(keysGone: true, envelope: envelope)
            XCTAssertNotEqual(action, .deleteKeys("X"))
            XCTAssertNotEqual(action, .wait)
        }
    }

    // MARK: - Rules 3 to 5

    func testTheOpenNetworkIsPurgedFirst() {
        XCTAssertEqual(plan(keysGone: true, open: "testnet"), .purge(id: "X", network: "testnet"))
        XCTAssertEqual(plan(keysGone: true, open: "mainnet"), .purge(id: "X", network: "mainnet"))
    }

    func testTheOtherNetworkIsPurgedWhenOnlyTheOpenOneIs() {
        XCTAssertEqual(
            plan(keysGone: true, purged: ["testnet"], open: "testnet"),
            .purge(id: "X", network: "mainnet")
        )
        XCTAssertEqual(
            plan(keysGone: true, purged: ["mainnet"], open: "testnet"),
            .purge(id: "X", network: "testnet"),
            "the open network still comes first"
        )
    }

    func testBothNetworksPurgedAndKeysGoneDropsTheTombstone() {
        XCTAssertEqual(plan(keysGone: true, purged: ["testnet", "mainnet"]), .dropTombstone("X"))
    }

    func testBothNetworksPurgedButKeysNotMarkedGoneStillHandlesTheKeysFirst() {
        XCTAssertEqual(plan(keysGone: false, purged: ["testnet", "mainnet"], envelope: .present), .deleteKeys("X"))
    }

    // MARK: - The whole walk

    func testAFreshTombstoneWalksToTheEnd() {
        var tombstone = RemovedWallet(id: "X", removedAt: 1)
        var steps: [RemovedWalletPlanner.Action] = []
        for _ in 0..<8 {
            let action = RemovedWalletPlanner.plan(
                tombstone: tombstone,
                listedOrPendingIds: [],
                envelope: tombstone.keysGone ? .absent : .present,
                openNetwork: "testnet"
            )
            steps.append(action)
            switch action {
            case .deleteKeys, .markKeysGone: tombstone.keysGone = true
            case .purge(_, let network): tombstone.purgedNetworks.append(network)
            case .dropTombstone, .wait: break
            }
            if case .dropTombstone = action { break }
        }
        XCTAssertEqual(steps, [
            .deleteKeys("X"),
            .purge(id: "X", network: "testnet"),
            .purge(id: "X", network: "mainnet"),
            .dropTombstone("X"),
        ])
    }
}

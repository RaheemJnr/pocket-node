import XCTest

@testable import PocketNode

/// The pure decision for a wallet left in the pending-add journal.
final class PendingWalletPlannerTests: XCTestCase {
    private func pending(_ id: String) -> WalletRecord {
        WalletRecord(id: id, name: "P", type: "raw_key", mainnetAddress: "m", testnetAddress: "t", createdAt: 1)
    }

    func testAnIdAlreadyListedIsDiscarded() {
        for envelope in [KeyMaterialPresence.present, .absent, .unknown] {
            XCTAssertEqual(
                PendingWalletPlanner.plan(pending: pending("B"), listedIds: ["A", "B"], envelope: envelope),
                .discard("B")
            )
        }
    }

    func testAnIdThatNamesNoKeySlotIsDiscarded() {
        XCTAssertEqual(
            PendingWalletPlanner.plan(pending: pending("not.an.id"), listedIds: ["A"], envelope: .unknown),
            .discard("not.an.id")
        )
    }

    func testKeysThatLandedAreCommitted() {
        XCTAssertEqual(PendingWalletPlanner.plan(pending: pending("B"), listedIds: ["A"], envelope: .present), .commit("B"))
    }

    func testKeysThatNeverLandedAreDiscarded() {
        XCTAssertEqual(PendingWalletPlanner.plan(pending: pending("B"), listedIds: ["A"], envelope: .absent), .discard("B"))
    }

    func testAKeychainThatCannotAnswerWaits() {
        XCTAssertEqual(PendingWalletPlanner.plan(pending: pending("B"), listedIds: ["A"], envelope: .unknown), .wait)
    }
}

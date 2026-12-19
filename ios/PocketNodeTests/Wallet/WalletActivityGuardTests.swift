import XCTest

@testable import PocketNode

/// The rules that keep a payment, a DAO operation and a wallet change from
/// starting under each other.
@MainActor
final class WalletActivityGuardTests: XCTestCase {
    private var activityGuard: WalletActivityGuard!

    override func setUp() async throws {
        activityGuard = WalletActivityGuard()
    }

    func testNothingIsHeldAtFirst() {
        XCTAssertFalse(activityGuard.blocksWalletChange)
        XCTAssertNil(activityGuard.blockingReason)
    }

    func testASendBlocksAWalletChange() throws {
        let send = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: "A")))

        XCTAssertTrue(activityGuard.blocksWalletChange)
        XCTAssertEqual(activityGuard.blockingReason, .send)
        XCTAssertNil(activityGuard.tryBegin(.walletChange))

        activityGuard.end(send)
        XCTAssertFalse(activityGuard.blocksWalletChange)
        XCTAssertNotNil(activityGuard.tryBegin(.walletChange))
    }

    func testADaoOperationBlocksAWalletChange() throws {
        _ = try XCTUnwrap(activityGuard.tryBegin(.dao(walletId: "A")))

        XCTAssertEqual(activityGuard.blockingReason, .dao)
        XCTAssertNil(activityGuard.tryBegin(.walletChange))
    }

    func testAWalletChangeRefusesASendAndADaoOperation() throws {
        let change = try XCTUnwrap(activityGuard.tryBegin(.walletChange))

        XCTAssertNil(activityGuard.tryBegin(.send(walletId: "A")))
        XCTAssertNil(activityGuard.tryBegin(.dao(walletId: "A")))
        XCTAssertNil(activityGuard.tryBegin(.walletChange), "a second change is refused too")
        XCTAssertEqual(activityGuard.blockingReason, .walletChange)

        activityGuard.end(change)
        XCTAssertNotNil(activityGuard.tryBegin(.send(walletId: "A")))
    }

    func testASendAndADaoOperationMayOverlap() {
        XCTAssertNotNil(activityGuard.tryBegin(.send(walletId: "A")))
        XCTAssertNotNil(activityGuard.tryBegin(.dao(walletId: "A")))
    }

    func testEndingTwiceOrWithAStrangerTokenIsANoOp() throws {
        let first = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: "A")))
        let second = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: "A")))

        activityGuard.end(first)
        activityGuard.end(first)
        activityGuard.end(WalletActivityGuard.Token(id: UUID()))

        XCTAssertTrue(activityGuard.blocksWalletChange, "the second hold survives the first one's double release")
        activityGuard.end(second)
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }
}

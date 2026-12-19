@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The DAO screen's words: no em dash anywhere, and every raw failure mapped
/// to something that says what to do.
final class DaoCopyTests: XCTestCase {

    func testNoStringCarriesAnEmDash() {
        for text in DaoCopy.all {
            XCTAssertFalse(text.contains("\u{2014}"), "em dash in: \(text)")
        }
        XCTAssertGreaterThan(DaoCopy.all.count, 60)
    }

    func testTheNewLinesReadVerbatim() {
        XCTAssertEqual(DaoCopy.checkingWithNetwork, "Checking with the network")
        XCTAssertEqual(DaoCopy.earlierTxNotConfirmed, "The earlier transaction was not confirmed. You can try again.")
        XCTAssertTrue(DaoCopy.all.contains(DaoCopy.checkingWithNetwork))
        XCTAssertTrue(DaoCopy.all.contains(DaoCopy.earlierTxNotConfirmed))
    }

    func testTheGatewaysOwnRefusalsPassThrough() {
        let unlocking = DaoGateway.companion.alreadyUnlockingMessage(unlockTxHash: "0x" + String(repeating: "cd", count: 32))
        for raw in [
            DaoGateway.companion.ALREADY_UNLOCKED_MESSAGE,
            unlocking,
            DaoGateway.companion.ALREADY_WITHDRAWING_MESSAGE,
            DaoGateway.companion.AWAITING_INDEX_MESSAGE,
            DaoConflict.companion.RESERVED_MESSAGE,
            "Minimum deposit is 102 CKB",
            "Deposit block hash unavailable. Please retry after sync.",
        ] {
            XCTAssertEqual(DaoCopy.message(for: raw, op: .withdraw), raw)
        }
        XCTAssertTrue(unlocking.contains("(tx 0xcdcdcdcd...cdcdcdcd)"), unlocking)
    }

    func testAMissingDepositSaysToRefresh() {
        XCTAssertEqual(DaoCopy.message(for: "Deposit not found", op: .withdraw), DaoCopy.notInRecords)
        XCTAssertEqual(DaoCopy.message(for: "Withdrawing cell not found", op: .unlock), DaoCopy.notInRecords)
    }

    func testDustChangeIsWordedForTheOperation() {
        let raw = "Dust change refused: 30 CKB"
        XCTAssertEqual(DaoCopy.message(for: raw, op: .deposit), DaoCopy.depositDust)
        XCTAssertEqual(DaoCopy.message(for: raw, op: .withdraw), DaoCopy.withdrawDust)
        XCTAssertNotEqual(DaoCopy.depositDust, DaoCopy.withdrawDust)
    }

    func testInsufficientBalanceOnADepositNamesTheFee() {
        XCTAssertEqual(DaoCopy.message(for: "Insufficient balance", op: .deposit), DaoCopy.notEnoughForDeposit)
    }

    func testEverythingElseGoesThroughTheSharedSendMapping() {
        let raw = "Broadcast rejected: something"
        XCTAssertEqual(DaoCopy.message(for: raw, op: .unlock), SendErrorCopy.message(forRaw: raw))
    }

    func testTheBannerReadsAShortHash() {
        let hash = "0x2b5e8c498fa376f95da3d978dc7ee0adc356b8828c33efb39213189112e100f2"
        XCTAssertEqual(DaoCopy.shortHash(hash), "0x2b5e8c49...12e100f2")
        XCTAssertEqual(DaoCopy.shortHash("0xab"), "0xab")
    }

    func testCountdownCopy() {
        XCTAssertEqual(DaoCopy.unlockCountdown(hours: 76), "Unlock in 3d 4h")
        XCTAssertEqual(DaoCopy.unlockCountdown(hours: 24), "Unlock in 1d 0h")
        XCTAssertEqual(DaoCopy.pendingDeposit(amount: "150"), "Depositing 150 CKB. Confirming...")
    }
}

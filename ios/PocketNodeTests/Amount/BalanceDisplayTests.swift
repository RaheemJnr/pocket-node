@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Home and the Send form's Available row show a balance that is never higher
/// than the wallet holds. Android's shared `formatCkbBalance` rounds half up
/// to two decimals; 9,899.99999 CKB must not read as 9,900.00 on the card.
final class BalanceDisplayTests: XCTestCase {
    private let ckb: Int64 = 100_000_000
    private let en = AmountLocale.enUS

    private func shown(_ shannons: Int64) -> String {
        formatCkbBalanceNeverUp(shannons: shannons, locale: en)
    }

    func testTheDeviceCaseNeverRoundsUp() {
        // 9,899.99999 CKB: the DAO screen's number, which Home read as 9,900.00.
        let shannons: Int64 = 989_999_999_000
        XCTAssertEqual(formatCkbBalance(shannons: shannons, locale: en), "9,900.00", "Android's rule rounds up")
        XCTAssertEqual(shown(shannons), "9,899.99")
    }

    func testAWholeAndATwoDecimalBalanceReadExactly() {
        XCTAssertEqual(shown(0), "0.00")
        XCTAssertEqual(shown(61 * ckb), "61.00")
        XCTAssertEqual(shown(1_234_560_000_000), "12,345.60")
        XCTAssertEqual(shown(10_000_000_000), "100.00")
    }

    func testDigitsPastTheSecondDecimalAreDroppedNotRounded() {
        XCTAssertEqual(shown(999_999_999), "9.99")
        XCTAssertEqual(shown(1), "0.00")
        XCTAssertEqual(shown(999_999), "0.00")
        XCTAssertEqual(shown(1_000_000), "0.01")
        XCTAssertEqual(shown(1_999_999), "0.01")
        XCTAssertEqual(shown(500_000), "0.00", "the half-up tie Android rounds to 0.01")
    }

    func testItIsNeverMoreThanWhatIsHeldForAnyValue() {
        for value: Int64 in [0, 1, 499_999, 500_000, 999_999, 1_000_000, 123_456_789, 999_999_999, 6_099_999_999] {
            let text = shown(value).replacingOccurrences(of: ",", with: "")
            let parts = text.split(separator: ".")
            let whole = Int64(parts[0])!
            let hundredths = Int64(parts[1])!
            XCTAssertLessThanOrEqual((whole * 100 + hundredths) * 1_000_000, value, "\(value) -> \(text)")
        }
    }

    func testTheGroupingFollowsTheLocaleAsBefore() {
        let spanish = AmountLocale.from(Locale(identifier: "es_ES"))
        XCTAssertEqual(formatCkbBalanceNeverUp(shannons: 1_234_567_899_999, locale: spanish), "12.345,67")
    }

    func testNegativeFiguresMoveAwayFromZeroToo() {
        XCTAssertEqual(shown(-1), "-0.01")
    }

    func testTheMostNegativeValueDoesNotTrap() {
        _ = shown(Int64.min)
    }
}

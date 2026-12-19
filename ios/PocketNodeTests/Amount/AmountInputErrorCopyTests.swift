@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The sentences behind the shared amount-input keys.
final class AmountInputErrorCopyTests: XCTestCase {

    /// The Swift keys and the Kotlin keys are the same set, so the bridge by
    /// name never falls through to the general sentence.
    func testTheSwiftKeysAreExactlyTheSharedKeys() {
        let shared = Set(AmountInputError.entries.map(\.name))
        let swift = Set(AmountInputErrorCopy.Key.allCases.map(\.rawValue))
        XCTAssertEqual(shared, swift)
        XCTAssertEqual(shared.count, 7)
        for error in AmountInputError.entries {
            XCTAssertNotNil(AmountInputErrorCopy.Key(error), error.name)
        }
    }

    func testEveryKeyReadsAsTheSpecifiedEnglish() {
        let cases: [(AmountInputError, String)] = [
            (.wrongSeparator, "Use , for decimals, with no thousands separators."),
            (.groupingNotAllowed, "Type the amount without thousands separators or spaces. Use , for decimals."),
            (.multipleDecimalSeparators, "Use , only once."),
            (.tooManyDecimals, "CKB has at most 8 decimal places."),
            (.signNotAllowed, "Enter the amount without a + or - sign."),
            (.unsupportedCharacter, "Use digits and , only."),
            (.tooLarge, "This amount is too large."),
        ]
        XCTAssertEqual(cases.count, AmountInputError.entries.count)
        for (error, expected) in cases {
            XCTAssertEqual(AmountInputErrorCopy.message(for: error, separator: ","), expected, error.name)
        }
    }

    func testTheSeparatorIsTheOneHandedIn() {
        XCTAssertEqual(
            AmountInputErrorCopy.message(for: AmountInputError.wrongSeparator, separator: "\u{066B}"),
            "Use \u{066B} for decimals, with no thousands separators."
        )
        XCTAssertEqual(AmountInputErrorCopy.message(for: AmountInputError.multipleDecimalSeparators, separator: "."), "Use . only once.")
    }

    func testNoSentenceHasAnEmDash() {
        for key in AmountInputErrorCopy.Key.allCases {
            let message = AmountInputErrorCopy.message(for: key, separator: ",")
            XCTAssertFalse(message.isEmpty, key.rawValue)
            XCTAssertFalse(message.contains("\u{2014}"), key.rawValue)
        }
    }
}

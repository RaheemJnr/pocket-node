import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `AmountLocale.from`: the device's number symbols reach the shared parser
/// exactly as the decimal pad types them.
///
/// The decimal separator is asserted exactly; grouping only against the shared
/// allowlist, because CLDR moves it between releases (fr is U+00A0 or U+202F,
/// de_CH U+2019 or "'").
final class AmountLocaleFromTests: XCTestCase {

    /// `AmountLocale.of`'s grouping allowlist.
    private static let groupingAllowlist: Set<String> = [
        "", ",", ".", " ", "\u{00A0}", "\u{202F}", "\u{2009}", "'", "\u{2019}", "\u{066C}",
    ]

    private func assertSymbols(
        _ identifier: String, decimal: String, zero: String,
        file: StaticString = #filePath, line: UInt = #line
    ) {
        let locale = AmountLocale.from(Locale(identifier: identifier))
        XCTAssertEqual(locale.decimalSeparator, decimal, identifier, file: file, line: line)
        XCTAssertTrue(
            Self.groupingAllowlist.contains(locale.groupingSeparator),
            "\(identifier) grouping \(locale.groupingSeparator.unicodeScalars.map { String($0.value, radix: 16) })",
            file: file, line: line
        )
        XCTAssertNotEqual(locale.groupingSeparator, locale.decimalSeparator, identifier, file: file, line: line)
        XCTAssertEqual(locale.zeroDigit, zero, identifier, file: file, line: line)
        // Never the fallback by accident: the formatter's own decimal survived.
        let formatter = NumberFormatter()
        formatter.locale = Locale(identifier: identifier)
        formatter.numberStyle = .decimal
        XCTAssertEqual(formatter.decimalSeparator, decimal, "\(identifier) formatter", file: file, line: line)
    }

    func testSpanishTypesACommaAndGroupsWithAPoint() {
        assertSymbols("es_ES", decimal: ",", zero: "0")
        XCTAssertEqual(AmountLocale.from(Locale(identifier: "es_ES")).groupingSeparator, ".")
    }

    func testRussianTypesACommaAndGroupsWithASpace() {
        assertSymbols("ru_RU", decimal: ",", zero: "0")
    }

    func testFrenchTypesAComma() {
        assertSymbols("fr_FR", decimal: ",", zero: "0")
    }

    func testSwissGermanTypesAPoint() {
        assertSymbols("de_CH", decimal: ".", zero: "0")
    }

    func testChineseTypesAPoint() {
        assertSymbols("zh_CN", decimal: ".", zero: "0")
    }

    func testUSEnglishTypesAPointAndGroupsWithAComma() {
        assertSymbols("en_US", decimal: ".", zero: "0")
        XCTAssertEqual(AmountLocale.from(Locale(identifier: "en_US")).groupingSeparator, ",")
    }

    func testEgyptianArabicTypesTheArabicDecimalSeparatorAndArabicIndicDigits() {
        assertSymbols("ar_EG", decimal: "\u{066B}", zero: "\u{0660}")
    }

    /// Symbols the shared validation refuses fall back to "." and ",", never to
    /// a half-built locale.
    func testRefusedSymbolsFallBack() {
        let fallback = AmountLocale.companion.FALLBACK
        XCTAssertEqual(AmountLocale.from(decimal: "..", grouping: ",", zero: "0", identifier: "test"), fallback)
        XCTAssertEqual(AmountLocale.from(decimal: ",", grouping: ",", zero: "0", identifier: "test"), fallback)
        XCTAssertEqual(AmountLocale.from(decimal: "/", grouping: "", zero: "0", identifier: "test"), fallback)
        XCTAssertEqual(fallback.decimalSeparator, ".")
        XCTAssertEqual(fallback.groupingSeparator, ",")
        // A missing symbol reads as the machine default, not as a refusal.
        let defaults = AmountLocale.from(decimal: nil, grouping: nil, zero: nil, identifier: "test")
        XCTAssertEqual(defaults.decimalSeparator, ".")
        XCTAssertEqual(defaults.groupingSeparator, "")
    }

    /// Every locale the device knows either keeps its own decimal separator
    /// or falls back, and in both cases the MAX text parses back to the value.
    func testEveryAvailableLocaleRoundTripsTheMaxText() {
        let value: Int64 = 123_456_789_012
        for identifier in Locale.availableIdentifiers {
            let locale = AmountLocale.from(Locale(identifier: identifier))
            let formatter = NumberFormatter()
            formatter.locale = Locale(identifier: identifier)
            formatter.numberStyle = .decimal
            if locale != AmountLocale.companion.FALLBACK {
                XCTAssertEqual(locale.decimalSeparator, formatter.decimalSeparator, identifier)
            }
            let text = formatCkbForInput(shannons: value, locale: locale)
            XCTAssertEqual(
                parseCkbAmount(text: text, locale: locale).shannonsOrNull()?.int64Value, value,
                "\(identifier): \(text)"
            )
        }
    }
}

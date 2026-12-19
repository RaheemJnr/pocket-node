import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The Send amount in the device's locale: what is accepted, what is refused
/// and why, what MAX writes, and that the amount signed is the amount parsed.
@MainActor
final class SendAmountLocaleTests: XCTestCase {

    private var service: FakeSendService!
    private var store: AmountLocaleStore!
    private var model: SendViewModel!

    private let ckb = SendFixtures.ckb

    override func setUp() async throws {
        service = FakeSendService()
        service.availableShannons = 1_000 * ckb
        store = .fixed("es_ES")
        model = SendViewModel(service: service, amountLocale: store)
    }

    override func tearDown() async throws {
        model = nil
        store = nil
        service = nil
    }

    private func use(_ identifier: String) {
        store = .fixed(identifier)
        model = SendViewModel(service: service, amountLocale: store)
    }

    // MARK: - es_ES

    func testACommaFractionIsAcceptedAndParsedExactly() {
        model.updateAmount("1,5")

        XCTAssertEqual(model.amount, "1,5")
        XCTAssertEqual(model.amountShannons, 150_000_000)
        XCTAssertNil(model.amountInputError)
        XCTAssertNil(model.amountErrorText)
    }

    /// In es_ES the point is the thousands separator, so the shared parser
    /// reports it as grouping (its rule order checks the locale's own grouping
    /// mark first); the copy still names the comma.
    func testThePointIsRefusedAsGroupingAndTheFieldIsUnchanged() {
        model.updateAmount("1")
        model.updateAmount("1.5")

        XCTAssertEqual(model.amount, "1")
        XCTAssertEqual(model.amountShannons, 100_000_000)
        XCTAssertEqual(model.amountInputError, .groupingNotAllowed)
        XCTAssertEqual(
            model.amountErrorText,
            "Type the amount without thousands separators or spaces. Use , for decimals."
        )
    }

    /// Where the point is not the grouping mark (ru_RU and fr_FR group with a
    /// space), it is the wrong decimal separator, never reinterpreted.
    func testThePointIsTheWrongSeparatorWhereItIsNotTheGroupingMark() {
        for identifier in ["ru_RU", "fr_FR"] {
            use(identifier)
            model.updateAmount("1")
            model.updateAmount("1.5")

            XCTAssertEqual(model.amount, "1", identifier)
            XCTAssertEqual(model.amountInputError, .wrongSeparator, identifier)
            XCTAssertEqual(model.amountErrorText, "Use , for decimals, with no thousands separators.", identifier)
        }
    }

    /// "1.000" is a thousand to an es_ES reader and is never read as one.
    func testAThousandsGroupIsRefused() {
        model.updateAmount("1.000")

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.amountInputError, .groupingNotAllowed)
        XCTAssertEqual(
            model.amountErrorText,
            "Type the amount without thousands separators or spaces. Use , for decimals."
        )
    }

    /// The reason stays up through the field's write-back (the same text
    /// handed in again) and goes with the next accepted edit.
    func testTheReasonStaysUntilTheNextAcceptedEdit() {
        model.updateAmount("12")
        model.updateAmount("12-")
        XCTAssertEqual(model.amountInputError, .signNotAllowed)

        model.updateAmount("12")
        XCTAssertEqual(model.amountInputError, .signNotAllowed, "the write-back is not an edit")

        model.updateAmount("12,")
        XCTAssertNil(model.amountInputError)
        XCTAssertEqual(model.amount, "12,")
    }

    func testTheOtherRefusalsSayWhy() {
        model.updateAmount("1,123456789")
        XCTAssertEqual(model.amountInputError, .tooManyDecimals)
        model.updateAmount("1,2,3")
        XCTAssertEqual(model.amountInputError, .multipleDecimalSeparators)
        model.updateAmount("1e5")
        XCTAssertEqual(model.amountInputError, .unsupportedCharacter)
        model.updateAmount("99999999999999")
        XCTAssertEqual(model.amountInputError, .tooLarge)
        XCTAssertEqual(model.amount, "")
    }

    func testFullWidthDigitsAreAcceptedAndKeptAsTyped() {
        model.updateAmount("\u{FF11}\u{FF12},\u{FF15}")

        XCTAssertEqual(model.amount, "\u{FF11}\u{FF12},\u{FF15}", "the field keeps the full-width text")
        XCTAssertEqual(model.amountShannons, 1_250_000_000)
    }

    func testMaxWritesTheCommaAndNoGrouping() async {
        service.availableShannons = 200_000 * ckb
        service.maxSendable = 123_456_789_000
        model = SendViewModel(service: service, amountLocale: store)

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "1234,56789")
        XCTAssertEqual(model.amountShannons, 123_456_789_000)
    }

    func testMaxClearsARefusalReason() async {
        service.maxSendable = 100 * ckb
        model.updateAmount("1.5")
        XCTAssertNotNil(model.amountInputError)

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "100")
        XCTAssertNil(model.amountInputError)
    }

    /// End to end through the send doubles: the review, and then the
    /// transaction, carry exactly the parsed shannons.
    func testTheSignedAmountIsTheParsedAmount() async throws {
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100,12345678")
        await model.submit()

        let review = try XCTUnwrap(model.review, model.alert?.message ?? "no review")
        XCTAssertEqual(review.amountShannons, 10_012_345_678)
        XCTAssertEqual(service.previewCalls.last?.recipients.first?.amountShannons, 10_012_345_678)

        await model.confirm()
        XCTAssertEqual(service.sendCalls.map(\.amount), [10_012_345_678])
    }

    func testTheSeparatorAloneIsAnInvalidAmountOnSubmit() async {
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount(",")
        XCTAssertEqual(model.amount, ",")

        await model.submit()

        XCTAssertEqual(model.alert?.message, "Invalid amount")
        XCTAssertNil(model.review)
    }

    // MARK: - Other locales

    func testEgyptianArabicDigitsAreAcceptedAndKeptAsTyped() {
        use("ar_EG")

        model.updateAmount("\u{0661}\u{0662}\u{066B}\u{0665}")

        XCTAssertEqual(model.amount, "\u{0661}\u{0662}\u{066B}\u{0665}")
        XCTAssertEqual(model.amountShannons, 1_250_000_000)
    }

    func testUSEnglishIsUnchanged() {
        use("en_US")

        model.updateAmount("1.5")
        XCTAssertEqual(model.amount, "1.5")
        XCTAssertEqual(model.amountShannons, 150_000_000)

        model.updateAmount("1,5")
        XCTAssertEqual(model.amount, "1.5")
        XCTAssertEqual(model.amountInputError, .groupingNotAllowed)
        XCTAssertEqual(
            model.amountErrorText,
            "Type the amount without thousands separators or spaces. Use . for decimals."
        )
    }

    // MARK: - A locale change with a draft open

    func testALocaleChangeRewritesTheDraftInTheNewSymbols() {
        model.updateAmount("1,5")
        model.updateAmount("1.5")
        XCTAssertNotNil(model.amountInputError)

        store.update(to: Locale(identifier: "en_US"))

        XCTAssertEqual(model.amount, "1.5")
        XCTAssertEqual(model.amountShannons, 150_000_000)
        XCTAssertNil(model.amountInputError, "a reason naming the old separator would be wrong now")
    }

    func testALocaleChangeKeepsAnOpenReviewSinceTheAmountIsTheSame() async throws {
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100,5")
        await model.submit()
        XCTAssertNotNil(model.review)

        store.update(to: Locale(identifier: "en_US"))

        XCTAssertEqual(model.amount, "100.5")
        XCTAssertEqual(model.review?.amountShannons, 10_050_000_000)
        await model.confirm()
        XCTAssertEqual(service.sendCalls.map(\.amount), [10_050_000_000])
    }
}

import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The DAO deposit amount in the device's locale: the same rules as Send.
@MainActor
final class DaoDepositLocaleTests: XCTestCase {

    private var service: FakeDaoService!
    private var store: AmountLocaleStore!
    private var model: DaoViewModel!

    private let ckb = DaoFixtures.ckb

    override func setUp() async throws {
        service = FakeDaoService()
        service.availableShannons = 1_000 * ckb
        store = .fixed("es_ES")
        model = DaoViewModel(service: service, amountLocale: store, sleeper: RecordingSleeper())
        service.loadResult = .success(DaoScreenData(positions: [], pendingDeposits: [], reservedKeys: []))
        await model.refresh()
    }

    override func tearDown() async throws {
        model = nil
        store = nil
        service = nil
    }

    func testACommaFractionIsAcceptedAndParsedExactly() {
        model.updateDepositDraft("150,5")

        XCTAssertEqual(service.depositDraft, "150,5")
        XCTAssertEqual(model.depositAmount, 15_050_000_000)
        XCTAssertNil(model.depositInputErrorText)
        XCTAssertNil(model.depositError)
    }

    /// In es_ES the point is the thousands separator, so it is refused as
    /// grouping; the copy names the comma.
    func testThePointIsRefusedAndTheDraftIsUnchanged() {
        model.updateDepositDraft("150")
        model.updateDepositDraft("150.5")

        XCTAssertEqual(service.depositDraft, "150")
        XCTAssertEqual(model.depositAmount, 15_000_000_000)
        XCTAssertEqual(model.depositInputError, .groupingNotAllowed)
        XCTAssertEqual(
            model.depositInputErrorText,
            "Type the amount without thousands separators or spaces. Use , for decimals."
        )

        model.updateDepositDraft("150")
        XCTAssertNotNil(model.depositInputError, "the write-back is not an edit")
        model.updateDepositDraft("150,")
        XCTAssertNil(model.depositInputError)
    }

    func testThePointIsTheWrongSeparatorInRussian() {
        store = .fixed("ru_RU")
        model = DaoViewModel(service: service, amountLocale: store, sleeper: RecordingSleeper())
        model.updateDepositDraft("150")
        model.updateDepositDraft("150.5")

        XCTAssertEqual(service.depositDraft, "150")
        XCTAssertEqual(model.depositInputError, .wrongSeparator)
        XCTAssertEqual(model.depositInputErrorText, "Use , for decimals, with no thousands separators.")
    }

    func testAThousandsGroupIsRefused() {
        model.updateDepositDraft("1.000")

        XCTAssertEqual(service.depositDraft, "")
        XCTAssertEqual(model.depositInputError, .groupingNotAllowed)
    }

    func testFullWidthAndArabicDigitsAreKeptAsTyped() {
        model.updateDepositDraft("\u{FF11}\u{FF15}\u{FF10},\u{FF15}")
        XCTAssertEqual(service.depositDraft, "\u{FF11}\u{FF15}\u{FF10},\u{FF15}")
        XCTAssertEqual(model.depositAmount, 15_050_000_000)

        store = .fixed("ar_EG")
        service.depositDraft = ""
        model = DaoViewModel(service: service, amountLocale: store, sleeper: RecordingSleeper())
        model.updateDepositDraft("\u{0661}\u{0665}\u{0660}\u{066B}\u{0665}")
        XCTAssertEqual(service.depositDraft, "\u{0661}\u{0665}\u{0660}\u{066B}\u{0665}")
        XCTAssertEqual(model.depositAmount, 15_050_000_000)
    }

    func testMaxWritesTheComma() {
        service.balanceIsLive = true
        model.useMax()

        let expected = model.maxDepositable
        XCTAssertEqual(service.depositDraft, formatCkbForInput(shannons: expected, locale: store.current))
        XCTAssertFalse(service.depositDraft.contains("."), service.depositDraft)
        XCTAssertEqual(model.depositAmount, expected)
    }

    func testTheReviewCarriesTheParsedAmount() {
        model.updateDepositDraft("150,25")
        model.openDepositSheet()
        model.continueDeposit()

        XCTAssertEqual(model.depositReview?.amountShannons, 15_025_000_000)
    }

    func testALocaleChangeRewritesTheDraft() {
        model.updateDepositDraft("150,5")

        store.update(to: Locale(identifier: "en_US"))

        XCTAssertEqual(service.depositDraft, "150.5")
        XCTAssertEqual(model.depositAmount, 15_050_000_000)
    }

    /// A draft kept from before a change this view model never saw can only
    /// be refused, and the field says why.
    func testAStaleDraftReadsAsAnErrorNotAsAnotherAmount() {
        service.depositDraft = "150,5"
        store.update(to: Locale(identifier: "en_US"))
        // The subscriber re-rendered it; put the stale text back as an older
        // screen would have left it.
        service.depositDraft = "150,5"

        XCTAssertNil(model.depositAmount)
        XCTAssertEqual(
            model.depositError,
            "Type the amount without thousands separators or spaces. Use . for decimals."
        )
        XCTAssertFalse(model.canContinueDeposit)
    }

    // MARK: - A draft kept across screens

    /// The draft lives on the service and the view model is rebuilt per push,
    /// so a change of locale while no DAO screen is open is caught up on the
    /// next one: re-rendered from the symbols it was accepted under.
    func testADraftFromBeforeALocaleChangeIsReRenderedWhenTheScreenOpensAgain() {
        model.updateDepositDraft("150,5")
        XCTAssertEqual(model.depositAmount, 15_050_000_000)
        model = nil

        store = .fixed("en_US")
        model = DaoViewModel(service: service, amountLocale: store, sleeper: RecordingSleeper())

        XCTAssertEqual(service.depositDraft, "150.5")
        XCTAssertEqual(model.depositAmount, 15_050_000_000, "the same shannons")
        XCTAssertNil(model.depositError)
        // And it is editable again: backspace is an ordinary edit.
        model.updateDepositDraft("150.")
        XCTAssertEqual(service.depositDraft, "150.")
        XCTAssertNil(model.depositInputError)
    }

    /// A draft with no record of its symbols that the current ones refuse
    /// cannot be recovered without guessing, so it is cleared rather than
    /// left to refuse every edit.
    func testAnUnrecoverableDraftIsClearedWhenTheScreenOpens() {
        service.depositDraft = "150,5"
        service.depositDraftLocale = nil

        model = DaoViewModel(service: service, amountLocale: .fixed("en_US"), sleeper: RecordingSleeper())

        XCTAssertEqual(service.depositDraft, "")
        XCTAssertNil(model.depositError)
    }

    func testReopeningTheSheetDropsAnEarlierRefusalAndARefusalBlocksContinue() {
        model.updateDepositDraft("150")
        XCTAssertTrue(model.canContinueDeposit, "precondition")
        model.updateDepositDraft("150.5")
        XCTAssertNotNil(model.depositInputErrorText)
        XCTAssertFalse(model.canContinueDeposit, "no Continue under a red line")

        model.openDepositSheet()

        XCTAssertNil(model.depositInputError)
        XCTAssertTrue(model.canContinueDeposit)
    }
}

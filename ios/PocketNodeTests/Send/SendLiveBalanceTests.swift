@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The Send form waits for a live balance, like Android: the last known
/// figure is shown, but validation, MAX and Send measure only against a
/// verified read, and the form recovers on its own once one lands.
@MainActor
final class SendLiveBalanceTests: XCTestCase {

    private var service: FakeSendService!
    private var model: SendViewModel!
    private let ckb = SendFixtures.ckb

    override func setUp() async throws {
        service = FakeSendService()
        service.availableShannons = 125 * ckb
        service.balanceIsLive = false
        service.availableIsCached = true
        model = SendViewModel(service: service, amountLocale: .enUS)
    }

    override func tearDown() async throws {
        service = nil
        model = nil
    }

    private func fillForm(amount: String = "100") {
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount(amount)
    }

    // MARK: - Cached

    func testACachedBalanceIsStillShownAsLastKnown() {
        XCTAssertEqual(model.availableShannons, 125 * ckb)
        XCTAssertEqual(model.availableText, "125.00")
        XCTAssertTrue(model.isShowingLastKnownBalance)
        XCTAssertFalse(model.isBalanceLive)
    }

    /// Send stays tappable so the form can still name a typo while the node
    /// catches up; it is Review that refuses, before anything is priced.
    func testACachedBalanceStillNamesMistakesThatNeedNoBalance() async {
        fillForm(amount: "10")
        XCTAssertTrue(model.canSubmit)

        await model.submit()
        XCTAssertEqual(model.alert?.message, SendCopy.minimumTransfer)

        model.dismissAlert()
        model.updateRecipient("not-an-address")
        model.updateAmount("100")
        await model.submit()
        XCTAssertEqual(model.alert?.title, SendCopy.checkAddressTitle)
        XCTAssertTrue(service.previewCalls.isEmpty)
    }

    func testSubmitWithACachedBalanceSaysTheBalanceIsUpdating() async {
        fillForm()

        await model.submit()

        XCTAssertEqual(model.alert?.message, "Updating balance...")
        XCTAssertEqual(model.alert?.title, SendCopy.notReadyTitle)
        XCTAssertTrue(service.previewCalls.isEmpty, "nothing is priced against a last known figure")
        XCTAssertNil(model.review)
    }

    /// A cached figure higher than the coins must not let an amount through,
    /// and a lower one must not call an affordable amount insufficient.
    func testACachedFigureNeverDecidesTheAmount() async {
        fillForm(amount: "500")

        await model.submit()

        XCTAssertEqual(model.alert?.message, SendCopy.balanceUpdating)
        XCTAssertNotEqual(model.alert?.message, SendCopy.insufficientBalance)
    }

    func testMaxWithACachedBalanceSaysTheBalanceIsUpdating() async {
        service.maxSendable = 100 * ckb

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.alert?.message, SendCopy.balanceUpdating)
        XCTAssertTrue(service.maxRecipients.isEmpty, "no MAX request against a last known figure")
    }

    // MARK: - Cached, then live

    func testTheFormRecoversWhenTheBalanceTurnsLive() async {
        fillForm()
        await model.submit()
        XCTAssertEqual(model.alert?.message, SendCopy.balanceUpdating)
        model.dismissAlert()

        service.balanceIsLive = true
        service.availableIsCached = false

        XCTAssertTrue(model.isBalanceLive)
        XCTAssertFalse(model.isShowingLastKnownBalance)
        await model.submit()
        XCTAssertNil(model.alert)
        XCTAssertNotNil(model.review)
        XCTAssertEqual(service.previewCalls.count, 1)
    }

    func testMaxWorksOnceTheBalanceTurnsLive() async {
        service.maxSendable = 100 * ckb
        await model.setMaxAmount()
        XCTAssertEqual(model.alert?.message, SendCopy.balanceUpdating)
        model.dismissAlert()

        service.balanceIsLive = true
        service.availableIsCached = false
        await model.setMaxAmount()

        XCTAssertNil(model.alert)
        XCTAssertEqual(model.amount, "100")
    }

    // MARK: - Live

    func testALiveBalanceShowsNoLastKnownLabel() {
        service.balanceIsLive = true
        service.availableIsCached = false
        fillForm()

        XCTAssertFalse(model.isShowingLastKnownBalance)
        XCTAssertTrue(model.canSubmit)
    }

    /// A send already waiting on an unconfirmed one says so, as today, even
    /// while the figure is the last known one.
    func testWaitingForAPendingSendIsUnchangedWhileCached() async {
        service.spendableAnswer = 0
        await model.refreshSpendable()
        XCTAssertTrue(model.isWaitingForPendingSend)
        fillForm()

        await model.submit()

        XCTAssertEqual(model.alert?.message, SendCopy.waitingForLastSend)
    }

    /// With no reading at all the figure is not "last known", and Send still
    /// waits for a live one.
    func testNoReadingYetIsNotLastKnownButStillWaits() async {
        service.availableShannons = 0
        service.availableIsCached = false
        fillForm()

        XCTAssertFalse(model.isShowingLastKnownBalance)
        await model.submit()
        XCTAssertEqual(model.alert?.message, SendCopy.balanceUpdating)
    }

    // MARK: - Pending send unchanged

    func testWaitingForAPendingSendIsUnchangedOnceLive() async {
        service.balanceIsLive = true
        service.availableIsCached = false
        service.spendableAnswer = 0
        await model.refreshSpendable()
        XCTAssertTrue(model.isWaitingForPendingSend)
        XCTAssertTrue(model.isMaxEnabled)
        fillForm()

        await model.submit()

        XCTAssertEqual(model.alert?.message, SendCopy.waitingForLastSend)
        XCTAssertEqual(model.alert?.title, SendCopy.waitingTitle)
    }
}

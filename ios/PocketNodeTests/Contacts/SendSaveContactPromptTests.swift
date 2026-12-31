import XCTest

@testable import PocketNode

/// What Send does with the address book once a payment has gone out: count a
/// use for a saved recipient, offer to save one that is not, and do neither
/// for a payment that did not go through.
@MainActor
final class SendSaveContactPromptTests: XCTestCase {

    private var service: FakeSendService!
    private var book: FakeContactBook!
    private var model: SendViewModel!

    private let address = SendFixtures.testnetAddress

    override func setUp() async throws {
        service = FakeSendService()
        book = FakeContactBook()
        model = SendViewModel(service: service, amountLocale: .enUS, contacts: book)
    }

    override func tearDown() async throws {
        service = nil
        book = nil
        model = nil
    }

    private func send() async {
        model.updateRecipient(address)
        model.updateAmount("100")
        await model.submit()
        await model.confirm()
    }

    // MARK: - The name on the review sheet

    func testTheReviewNamesOnlyASavedRecipient() async {
        book.setStored([ContactFixtures.alice])

        let saved = await model.contactName(for: address)
        let unsaved = await model.contactName(for: ContactFixtures.bob.address)

        XCTAssertEqual(saved, ContactFixtures.alice.name)
        XCTAssertNil(unsaved)
    }

    func testABookThatCannotBeReadGivesNoNameAndStillOpensTheReview() async {
        book.setStored([ContactFixtures.alice])
        book.lookupError = NSError(domain: "db", code: 1)
        model.updateRecipient(address)
        model.updateAmount("100")
        await model.submit()

        let name = await model.contactName(for: address)
        XCTAssertNil(name)
        XCTAssertEqual(model.review?.recipient, address)
        XCTAssertNil(model.alert)
    }

    // MARK: - After a success

    func testASentPaymentToAnUnsavedAddressOffersToSaveIt() async {
        await send()

        XCTAssertEqual(model.saveContactPrompt, address)
        XCTAssertEqual(model.saveContactOffer, address)
        XCTAssertEqual(book.markedUsed, [address], "markUsed runs once and is a no-op for an unsaved address")
    }

    func testASentPaymentToASavedContactCountsAUseAndOffersNothing() async {
        book.setStored([ContactFixtures.alice])

        await send()

        XCTAssertEqual(book.markedUsed, [address])
        XCTAssertNil(model.saveContactPrompt)
    }

    func testTheOfferNeverBlocksTheSuccessState() async {
        await send()

        // The send is done and the form is cleared whether or not the offer
        // is answered.
        XCTAssertEqual(model.recipient, "")
        XCTAssertNil(model.alert)
        XCTAssertNotNil(model.saveContactPrompt)
        XCTAssertEqual(service.sendCalls.count, 1)
    }

    func testABookThatCannotBeReadOffersNothingButTheSendStillSucceeds() async {
        book.lookupError = NSError(domain: "db", code: 1)

        await send()

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertNil(model.alert)
        XCTAssertEqual(service.sendCalls.count, 1)
    }

    // MARK: - After a failure

    func testAFailedSendOffersNothingAndCountsNoUse() async {
        service.sendResult = .failure(SendError(message: "The network rejected this transaction."))

        await send()

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertTrue(book.markedUsed.isEmpty)
    }

    func testACancelledAuthenticationOffersNothingAndCountsNoUse() async {
        service.sendResult = .failure(.cancelled)

        await send()

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertTrue(book.markedUsed.isEmpty)
    }

    func testNothingIsCountedWhileTheBroadcastIsStillInFlight() async {
        let markedDuringSend = ValueBox<[String]>()
        service.onSend = { [book] in markedDuringSend.value = book?.markedUsed }

        await send()

        XCTAssertEqual(markedDuringSend.value, [], "a use is counted only after the broadcast result")
        XCTAssertEqual(book.markedUsed, [address])
    }

    func testTheOfferIsWithdrawnIfTheWatchedTransactionLaterFails() async {
        await send()
        XCTAssertEqual(model.saveContactOffer, address)

        service.status = SendStatus(phase: .failed, message: "Transaction failed", txHash: SendFixtures.txHash)

        XCTAssertNil(model.saveContactOffer)
    }

    func testTheOfferDoesNotComeBackAfterAnOnChainFailureAndClose() async {
        await send()
        XCTAssertEqual(model.saveContactOffer, address)

        // The poll reports the broadcast failed on chain; the sheet's Close
        // then resets the status to idle, which must not revive the offer.
        service.status = SendStatus(phase: .failed, message: "Transaction failed", txHash: SendFixtures.txHash, walletId: "test-wallet")
        model.dismissStatus()

        XCTAssertEqual(service.status.phase, .idle)
        XCTAssertNil(model.saveContactPrompt)
        XCTAssertNil(model.saveContactOffer, "a payment that failed is not one to save a recipient for")
    }

    func testTheScreensPhaseHookWithdrawsTheOfferAndItStaysWithdrawn() async {
        await send()

        service.status = SendStatus(phase: .failed, message: "Transaction failed", txHash: SendFixtures.txHash, walletId: "test-wallet")
        model.withdrawSaveContactOfferIfFailed()
        service.status = SendStatus()

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertNil(model.saveContactOffer)
    }

    func testAnOfferStaysWhileThePaymentIsPendingOrConfirmed() async {
        await send()

        service.status = SendStatus(phase: .pending, message: "Waiting", txHash: SendFixtures.txHash, walletId: "test-wallet")
        model.withdrawSaveContactOfferIfFailed()
        XCTAssertEqual(model.saveContactOffer, address)

        service.status = SendStatus(phase: .confirmed, message: "Done", txHash: SendFixtures.txHash, walletId: "test-wallet")
        model.withdrawSaveContactOfferIfFailed()
        XCTAssertEqual(model.saveContactOffer, address)
    }

    func testAnOlderOfferDoesNotOutliveALaterFailedSend() async {
        await send()
        XCTAssertEqual(model.saveContactPrompt, address)

        service.sendResult = .failure(SendError(message: "The network rejected this transaction."))
        await send()

        XCTAssertNil(model.saveContactPrompt, "the older send's offer is gone once a newer send starts")
    }

    func testAnOlderOfferDoesNotOutliveALaterCancelledSend() async {
        await send()
        XCTAssertEqual(model.saveContactPrompt, address)

        service.sendResult = .failure(.cancelled)
        await send()

        XCTAssertNil(model.saveContactPrompt)
    }

    // MARK: - Retry (Android has no rebroadcast path and runs this bookkeeping only after the first accepted send)

    func testASuccessfulRetryOffersNothingAndCountsNoUse() async {
        service.sendResult = .failure(SendError(message: "The network rejected this transaction."))
        await send()
        service.status = SendStatus(phase: .failed, message: "Transaction failed", txHash: SendFixtures.txHash, walletId: "test-wallet")
        service.retryResult = .success(SendFixtures.txHash)

        await model.retry()

        XCTAssertEqual(service.retryCalls, [SendFixtures.txHash])
        XCTAssertTrue(book.markedUsed.isEmpty)
        XCTAssertNil(model.saveContactPrompt)
    }

    // MARK: - Answering the offer

    func testNotNowClosesTheOfferAndItIsNotMadeAgainForThatAddress() async {
        await send()

        model.dismissSaveContactPrompt()
        XCTAssertNil(model.saveContactPrompt)

        await send()
        XCTAssertNil(model.saveContactPrompt, "a dismissed recipient is not asked about again")
        XCTAssertEqual(book.markedUsed.count, 2, "the use is still counted")
    }

    func testSavingStoresTheContactThroughTheValidatedAdd() async {
        await send()

        await model.saveContactFromPrompt(name: "Alice")

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertEqual(book.addCalls.count, 1)
        XCTAssertEqual(book.addCalls.first?.name, "Alice")
        XCTAssertEqual(book.addCalls.first?.address, address)
        XCTAssertNil(book.addCalls.first?.notes)
        XCTAssertEqual(book.stored.map(\.name), ["Alice"])
    }

    func testARefusedSaveKeepsTheOfferUpWithItsReason() async {
        await send()
        book.addOutcome = .failed(.invalidName)

        await model.saveContactFromPrompt(name: "")

        XCTAssertEqual(model.saveContactPrompt, address)
        XCTAssertEqual(model.saveContactError, "Name must be 1-64 characters")
    }

    func testAStorageErrorOnSaveKeepsTheOfferUp() async {
        await send()
        book.addError = NSError(domain: "db", code: 1)

        await model.saveContactFromPrompt(name: "Alice")

        XCTAssertEqual(model.saveContactPrompt, address)
        XCTAssertEqual(model.saveContactError, ContactsCopy.genericSave)
    }

    func testAContactSavedMeanwhileClosesTheOfferWithoutAnError() async {
        await send()
        book.addOutcome = .failed(.duplicate(existingId: "a"))

        await model.saveContactFromPrompt(name: "Alice")

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertNil(model.saveContactError)
    }

    func testSavingWithNoOfferUpDoesNothing() async {
        await model.saveContactFromPrompt(name: "Alice")

        XCTAssertTrue(book.addCalls.isEmpty)
    }

    // MARK: - No book

    func testWithoutABookASuccessfulSendBehavesAsBefore() async {
        model = SendViewModel(service: service, amountLocale: .enUS)

        await send()

        XCTAssertNil(model.saveContactPrompt)
        XCTAssertEqual(service.sendCalls.count, 1)
    }
}

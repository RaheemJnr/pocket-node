@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Honest amounts and honest messages on the Send form: what is spendable
/// while a send is unconfirmed, the change that cannot be kept, and which
/// refusals are a failed send and which are only a form to correct.
@MainActor
final class SendPolishTests: XCTestCase {

    private var service: FakeSendService!
    private var model: SendViewModel!
    private let ckb = SendFixtures.ckb

    override func setUp() async throws {
        service = FakeSendService()
        model = SendViewModel(service: service, amountLocale: .enUS)
    }

    override func tearDown() async throws {
        service = nil
        model = nil
    }

    // MARK: - Available excludes reserved coins

    func testAvailableExcludesCoinsReservedByAPendingSend() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 40 * ckb
        model = SendViewModel(service: service, amountLocale: .enUS)
        XCTAssertEqual(model.availableShannons, 125 * ckb, "until the cell selection answers, the balance")

        await model.refreshSpendable()

        XCTAssertEqual(model.availableShannons, 40 * ckb)
        XCTAssertEqual(model.availableText, "40.00")
    }

    func testAvailableNeverExceedsTheBalance() async {
        service.availableShannons = 50 * ckb
        service.spendableAnswer = 80 * ckb
        await model.refreshSpendable()

        XCTAssertEqual(model.availableShannons, 50 * ckb)
    }

    func testAFailedSpendableReadShowsNothingRatherThanAStaleReading() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        await model.refreshSpendable()
        XCTAssertTrue(model.isWaitingForPendingSend)

        service.spendableError = SendError(message: "node not ready")
        await model.refreshSpendable()

        XCTAssertFalse(model.isWaitingForPendingSend, "no stale waiting message")
        XCTAssertEqual(model.availableShannons, 125 * ckb, "back to the balance")
    }

    func testAReadingForAnotherWalletIsIgnored() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 40 * ckb
        await model.refreshSpendable()
        service.walletId = "another-wallet"
        XCTAssertEqual(model.availableShannons, 125 * ckb)
    }

    func testReadsAreCoalescedWhileOneIsRunning() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 40 * ckb
        service.onSpendable = { [unowned self] in self.service.onSpendable = nil; await self.model.refreshSpendable() }
        await model.refreshSpendable()
        service.onSpendable = nil
        // The nested request did not start a second walk inside the first; it
        // asked for one more run after it, so two reads in all.
        XCTAssertEqual(service.spendableCalls, 2)
    }

    // MARK: - Waiting needs a real pending send

    func testZeroSpendableWithNothingPendingIsNotWaitingForAnything() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        service.hasPendingBroadcast = false
        await model.refreshSpendable()

        XCTAssertFalse(model.isWaitingForPendingSend)
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()
        XCTAssertNotEqual(model.alert?.title, "Funds not available yet")
    }

    func testMaxWithOneMinimalCellLeftWhilePendingSaysWait() async {
        service.availableShannons = 500 * ckb
        service.spendableAnswer = 61 * ckb
        service.maxSendable = 60_99_999_000
        await model.refreshSpendable()

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.alert?.title, "Funds not available yet")
    }

    func testMaxUnderTheMinimumWithNothingPendingSaysNotEnough() async {
        service.availableShannons = 50 * ckb
        service.maxSendable = 50 * ckb
        model = SendViewModel(service: service, amountLocale: .enUS)

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.alert?.message, "Not enough to send. A transfer needs at least 61 CKB.")
    }

    // MARK: - MAX while everything is reserved

    func testMaxWithEverythingReservedFillsNothingAndSaysToWait() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        model = SendViewModel(service: service, amountLocale: .enUS)
        await model.refreshSpendable()
        XCTAssertTrue(model.isWaitingForPendingSend)
        XCTAssertTrue(model.isMaxEnabled, "the tap is answered, not silently dead")

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.alert?.message, "Waiting for your last send to confirm. You can send again once it does.")
        XCTAssertEqual(model.alert?.title, "Funds not available yet")
        XCTAssertTrue(service.maxRecipients.isEmpty, "no request is made for a number that is known to be 0")
    }

    /// Before the first reading lands there is no reservation to see, so MAX
    /// would get 0 and call it "Not enough to send". It asks first.
    func testMaxBeforeTheFirstReadingWithEverythingReservedSaysToWaitNotNotEnough() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        service.maxSendable = 0
        model = SendViewModel(service: service, amountLocale: .enUS)
        XCTAssertEqual(service.spendableCalls, 0, "no reading has landed yet")

        await model.setMaxAmount()

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.alert?.title, "Funds not available yet")
        XCTAssertEqual(model.alert?.message, "Waiting for your last send to confirm. You can send again once it does.")
        XCTAssertEqual(service.spendableCalls, 1, "asked once before deciding")
    }

    /// MAX tapped while a read is in flight does not decide on the older
    /// reading: the coins were released, and the read says so.
    func testMaxWhileAReadIsInFlightWaitsForTheFreshAnswer() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        await model.refreshSpendable()
        XCTAssertTrue(model.isWaitingForPendingSend, "the older reading says everything is reserved")

        // The send is dropped: the next read sees every coin free.
        service.spendableAnswer = nil
        service.maxSendable = 100 * ckb
        var gate: CheckedContinuation<Void, Never>?
        service.onSpendable = { [unowned self] in
            self.service.onSpendable = nil
            await withCheckedContinuation { gate = $0 }
        }
        let inFlight = Task { @MainActor in await self.model.refreshSpendable() }
        while gate == nil { await Task.yield() }

        let max = Task { @MainActor in await self.model.setMaxAmount() }
        for _ in 0..<20 { await Task.yield() }
        gate?.resume()
        await inFlight.value
        await max.value

        XCTAssertNil(model.alert, "no stale 'Funds not available yet'")
        XCTAssertEqual(model.amount, "100")
        XCTAssertFalse(model.isWaitingForPendingSend)
    }

    // MARK: - MAX waiting on a read

    private final class ReadGate {
        var continuation: CheckedContinuation<Void, Never>?
        func release() { continuation?.resume(); continuation = nil }
    }

    /// Starts a spendable read that parks until the returned gate is released.
    private func startParkedRead() async -> (gate: ReadGate, read: Task<Void, Never>) {
        let gate = ReadGate()
        service.onSpendable = { [unowned self] in
            self.service.onSpendable = nil
            await withCheckedContinuation { gate.continuation = $0 }
        }
        let read = Task { @MainActor in await self.model.refreshSpendable() }
        while gate.continuation == nil { await Task.yield() }
        return (gate, read)
    }

    /// The `spendableRunning` branch alone: the older reading does NOT say
    /// waiting, but the read in flight will. MAX must not fill from the older one.
    func testMaxWhileAReadIsInFlightThatWillSayWaitingDoesNotFillFromTheOlderReading() async {
        service.availableShannons = 125 * ckb
        service.maxSendable = 100 * ckb
        await model.refreshSpendable()
        XCTAssertFalse(model.isWaitingForPendingSend, "the older reading says nothing is reserved")

        service.spendableAnswer = 0
        let (gate, read) = await startParkedRead()
        let max = Task { @MainActor in await self.model.setMaxAmount() }
        for _ in 0..<20 { await Task.yield() }
        gate.release()
        await read.value
        await max.value

        XCTAssertEqual(model.amount, "")
        XCTAssertEqual(model.alert?.title, "Funds not available yet")
    }

    func testTypingWhileMaxWaitsIsNotOverwritten() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        await model.refreshSpendable()
        service.spendableAnswer = nil
        service.maxSendable = 100 * ckb
        let (gate, read) = await startParkedRead()

        let max = Task { @MainActor in await self.model.setMaxAmount() }
        for _ in 0..<20 { await Task.yield() }
        model.updateAmount("7")
        gate.release()
        await read.value
        await max.value

        XCTAssertEqual(model.amount, "7", "what the user typed during the wait stays")
        XCTAssertNil(model.alert)
    }

    func testAWalletSwitchWhileMaxWaitsShowsNoAlertAndFillsNothing() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        await model.refreshSpendable()
        let (gate, read) = await startParkedRead()

        let max = Task { @MainActor in await self.model.setMaxAmount() }
        for _ in 0..<20 { await Task.yield() }
        service.walletId = "another-wallet"
        gate.release()
        await read.value
        await max.value

        XCTAssertNil(model.alert, "the wait was for another wallet's form")
        XCTAssertEqual(model.amount, "")
    }

    func testMaxStopsWaitingAfterTheBoundAndSaysTheBalanceIsStillBeingWorkedOut() async {
        service.availableShannons = 125 * ckb
        service.maxSendable = 100 * ckb
        await model.refreshSpendable()
        model.spendableWaitTimeout = .milliseconds(100)
        let (gate, read) = await startParkedRead()

        await model.setMaxAmount()

        XCTAssertEqual(model.alert?.title, "Funds not available yet")
        XCTAssertEqual(model.amount, "")
        gate.release()
        await read.value
    }

    func testCancellingMaxEndsTheWaitAtOnceWithNoAlert() async {
        service.availableShannons = 125 * ckb
        service.maxSendable = 100 * ckb
        await model.refreshSpendable()
        let (gate, read) = await startParkedRead()

        let max = Task { @MainActor in await self.model.setMaxAmount() }
        for _ in 0..<20 { await Task.yield() }
        max.cancel()
        await max.value

        XCTAssertNil(model.alert)
        XCTAssertEqual(model.amount, "")
        gate.release()
        await read.value
    }

    func testSubmitWithEverythingReservedDoesNotBlameTheMinimum() async {
        service.availableShannons = 125 * ckb
        service.spendableAnswer = 0
        await model.refreshSpendable()
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")

        await model.submit()

        XCTAssertEqual(model.alert?.message, "Waiting for your last send to confirm. You can send again once it does.")
        XCTAssertNotEqual(model.alert?.message, "Minimum transfer is 61 CKB")
        XCTAssertTrue(service.previewCalls.isEmpty)
    }

    func testAnEmptyWalletIsNotWaitingForAnything() async {
        service.availableShannons = 0
        service.spendableAnswer = 0
        model = SendViewModel(service: service, amountLocale: .enUS)
        await model.refreshSpendable()

        XCTAssertFalse(model.isWaitingForPendingSend)
        XCTAssertFalse(model.isMaxEnabled)
    }

    // MARK: - Change that cannot be kept

    private var minCell: Int64 { SendCopyKt.MIN_CELL_SHANNONS }

    private func previewing(change: Int64, keepMax: Int64 = 59 * SendFixtures.ckb) async {
        service.previewChange = change
        service.keepChangeMax = keepMax
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("70")
        await model.submit()
    }

    func testChangeJustUnderOneCellIsRefusedAtReviewWithTheLimit() async {
        await previewing(change: minCell - 1)

        XCTAssertNil(model.review, "no review, so no authentication prompt can follow")
        XCTAssertEqual(model.alert?.title, "Amount not possible")
        let message = model.alert?.message(in: .enUS) ?? ""
        XCTAssertTrue(message.contains("Send at most 59 CKB, or send everything."), message)
        XCTAssertEqual(model.alert?.offersMaximum, true)
        XCTAssertEqual(service.keepChangeRecipients, [SendFixtures.testnetAddress])
        XCTAssertTrue(service.sendCalls.isEmpty)
    }

    func testChangeOfOneShannonIsRefused() async {
        await previewing(change: 1)

        XCTAssertNil(model.review)
        XCTAssertEqual(model.alert?.title, "Amount not possible")
    }

    func testChangeOfExactlyOneCellOpensTheReview() async {
        await previewing(change: minCell)

        XCTAssertNotNil(model.review)
        XCTAssertNil(model.alert)
        XCTAssertTrue(service.keepChangeRecipients.isEmpty)
    }

    func testNoChangeAtAllOpensTheReview() async {
        await previewing(change: 0)

        XCTAssertNotNil(model.review)
        XCTAssertNil(model.alert)
    }

    func testWhenNoSmallerAmountKeepsChangeTheMessageSaysEverythingOnly() async {
        await previewing(change: 1_000, keepMax: 0)

        XCTAssertEqual(
            model.alert?.message(in: .enUS),
            "This amount would leave less than 61 CKB as change, which CKB cannot keep. With your current coins you can only send everything."
        )
        XCTAssertEqual(model.alert?.offersMaximum, true)
    }

    func testTheLimitIsWordedInTheDevicesSymbols() async {
        await previewing(change: 1_000, keepMax: 59 * ckb + 50_000_000)

        XCTAssertTrue(model.alert?.message(in: .enUS).contains("59.5 CKB") == true)
        XCTAssertTrue(model.alert?.message(in: AmountLocale.from(Locale(identifier: "es_ES"))).contains("59,5 CKB") == true)
    }

    func testAFailedLimitLookupNeverClaimsOnlyEverythingCanBeSent() async {
        service.keepChangeError = SendError(message: "node not ready")
        await previewing(change: 1_000)

        let message = model.alert?.message(in: .enUS) ?? ""
        XCTAssertFalse(message.contains("only send everything"), message)
        XCTAssertTrue(message.contains("Try a different amount"), message)
        XCTAssertEqual(model.alert?.title, "Amount not possible")
        XCTAssertEqual(model.alert?.offersMaximum, true)
    }

    func testALimitNotBelowTheRefusedAmountIsNeverNamed() async {
        await previewing(change: 1_000, keepMax: 1_039 * ckb)

        let message = model.alert?.message(in: .enUS) ?? ""
        XCTAssertFalse(message.contains("1039"), message)
        XCTAssertTrue(message.contains("Try a different amount"), message)
    }

    func testUseMaximumFillsTheFieldWithEverything() async {
        service.availableShannons = 125 * ckb
        service.maxSendable = 12_499_900_000
        await previewing(change: 1_000)

        await model.useMaximumFromAlert()

        XCTAssertNil(model.alert)
        XCTAssertEqual(model.amount, "124.999")
    }

    // MARK: - Titles: a refused form is not a failed transaction

    func testFormRefusalsUseValidationTitlesAndNeverTransactionFailed() async {
        await model.submit()
        XCTAssertEqual(model.alert?.title, "Check the address")

        model.updateRecipient("not-an-address")
        model.updateAmount("100")
        await model.submit()
        XCTAssertEqual(model.alert?.title, "Check the address")

        model.updateRecipient(SendFixtures.mainnetAddress)
        await model.submit()
        XCTAssertEqual(model.alert?.title, "Check the address", "an address for the other network")

        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("")
        await model.submit()
        XCTAssertEqual(model.alert?.title, "Check the amount")

        model.updateAmount("10")
        await model.submit()
        XCTAssertEqual(model.alert?.title, "Check the amount", "too small")

        model.updateAmount("5000")
        await model.submit()
        XCTAssertEqual(model.alert?.title, "Check the amount", "too large")
    }

    func testAPreviewRefusalOfTheAmountIsNotATransactionFailure() async {
        service.previewError = SendError(message: "x", detail: "Insufficient balance: have 100, need at least 200")
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")

        await model.submit()

        XCTAssertEqual(model.alert?.title, "Check the amount")
    }

    func testARealFailureKeepsTheTransactionFailedTitle() async {
        service.sendResult = .failure(SendError(message: "boom", detail: "node said no"))
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()
        await model.confirm()

        XCTAssertEqual(model.alert?.title, "Transaction Failed")
    }

    // MARK: - Review path

    /// A review that was started with a wallet and then found none used to
    /// return without a word.
    func testNothingAttemptedIsNeverTitledTransactionFailed() async {
        service.fromAddress = nil
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()

        XCTAssertEqual(model.alert?.title, "Not ready yet")
    }

    func testAWalletThatVanishesBeforeTheReviewSaysSo() async {
        service.walletId = nil
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")

        await model.submit()

        XCTAssertEqual(model.alert?.message, "Wallet not initialized")
        XCTAssertNil(model.review)
    }
}

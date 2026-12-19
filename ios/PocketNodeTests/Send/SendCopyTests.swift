@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The copy the Send screens draw, and where it comes from.
///
/// The error messages and the sweep rule are the Kotlin core's, reached
/// through SKIE: these tests exist to prove that the Swift side is using that
/// mapping rather than a second copy of it, which is the whole point of
/// putting it in `commonMain`. The exhaustive branch coverage lives in
/// `SendCopyTest.kt`.
@MainActor
final class SendCopyTests: XCTestCase {

    private let ckb: Int64 = 100_000_000

    // MARK: - Error mapping

    func testTheSharedMappingNamesTheRealCauseOfARejection() {
        XCTAssertEqual(
            SendErrorCopy.message(forRaw: "Broadcast rejected: Resolve failed Unknown(OutPoint(0xabc))"),
            "This send depends on a previous transaction that hasn't confirmed yet. "
                + "Wait for it to confirm, or reopen the app and try again."
        )
        XCTAssertEqual(
            SendErrorCopy.message(forRaw: "Broadcast rejected: Resolve failed Dead(OutPoint(0xabc))"),
            "Some of the coins for this transaction were already spent. "
                + "Reopen the app to refresh your balance, then try again."
        )
    }

    /// The rejection-reason path end to end at the copy level: the bridge now hands the
    /// pipeline a real reason, the pipeline raises it as "Broadcast rejected",
    /// and this is what the user reads instead of "native returned null".
    func testABareNullAndARealReasonReadDifferently() {
        XCTAssertEqual(
            SendErrorCopy.message(forRaw: "Send failed - native returned null"),
            "Could not send the transaction. Please reopen the app and try again."
        )
        XCTAssertEqual(
            SendErrorCopy.message(forRaw: "Broadcast rejected: script verification failed"),
            "The network rejected this transaction. Reopen the app to refresh your wallet, then try again."
        )
    }

    func testAnUnrecognisedReasonIsCarriedThroughRatherThanSwallowed() {
        XCTAssertEqual(SendErrorCopy.message(forRaw: "kaboom"), "Transaction failed: kaboom")
    }

    // MARK: - Alert presentation

    func testTheRawReasonIsCappedBeforeItReachesTheDialog() {
        let long = String(repeating: "x", count: 500)
        let alert = SendAlert(message: "Transaction failed: x", detail: long, canRetry: false)

        XCTAssertEqual(alert.truncatedDetail?.count, SendAlert.detailLimit)
    }

    /// A detail that only repeats the message adds nothing and is dropped, the
    /// same rule the Android dialog applies.
    func testADetailThatRepeatsTheMessageIsNotShownTwice() {
        let alert = SendAlert(message: "Insufficient balance", detail: "Insufficient balance", canRetry: false)

        XCTAssertNil(alert.truncatedDetail)
    }

    /// Tips follow the cause, never the (translated) words of the message.
    func testTheTipsFollowTheCauseNotTheWords() {
        XCTAssertEqual(
            SendAlert(message: "Saldo insuficiente", detail: nil, canRetry: false, tips: [.coverAmountAndFee]).tips,
            ["Make sure you have enough CKB to cover the amount plus network fees."]
        )
        XCTAssertEqual(
            SendAlert(message: "La transferencia minima", detail: nil, canRetry: false, tips: [.minimumOutput]).tips,
            ["CKB requires a minimum of 61 CKB per transaction output."]
        )
        // English words with no cause behind them raise no tip any more.
        XCTAssertTrue(SendAlert(message: "Insufficient balance, minimum 61", detail: nil, canRetry: false).tips.isEmpty)
        XCTAssertTrue(SendAlert(message: "Transaction failed: kaboom", detail: nil, canRetry: false).tips.isEmpty)
    }

    /// A broadcast failure takes its tips from the shared classification of
    /// its raw detail, whatever the message says.
    func testABroadcastFailureTakesItsTipsFromTheClassifiedDetail() {
        let insufficient = SendAlert(message: "x", detail: "Insufficient balance: need 100 CKB, have 50 CKB", canRetry: false)
        XCTAssertEqual(insufficient.tipKinds, SendAlert.tips(for: classifySendError(raw: "Insufficient balance: need 100 CKB, have 50 CKB").key))
        XCTAssertEqual(SendAlert.tips(for: SendErrorKey.insufficientBalance), [.coverAmountAndFee])
        XCTAssertEqual(SendAlert.tips(for: SendErrorKey.belowMinimumCell), [.minimumOutput])
        XCTAssertEqual(SendAlert.tips(for: SendErrorKey.dustChange), [.minimumOutput])
        XCTAssertEqual(SendAlert.tips(for: SendErrorKey.sweepRefused), [.minimumOutput])
        XCTAssertEqual(SendAlert.tips(for: SendErrorKey.sendFailed), [])
        XCTAssertTrue(SendAlert(message: "x", detail: "some unknown node error", canRetry: false).tips.isEmpty)
    }

    /// The view model's own refusals carry their cause.
    func testTheValidationRefusalsCarryTheirTips() {
        XCTAssertEqual(SendAlert(message: SendCopy.insufficientBalance, detail: nil, canRetry: false, tips: [.coverAmountAndFee]).tipKinds, [.coverAmountAndFee])
    }

    // MARK: - Sweep rule

    func testTheSweepRuleComesFromTheSharedCore() {
        // 1% of the balance, which is above one minimal cell here.
        XCTAssertEqual(sweepThreshold(balanceShannons: 10_000 * ckb), 100 * ckb)
        // The floor, for a wallet where 1% is smaller.
        XCTAssertEqual(sweepThreshold(balanceShannons: 100 * ckb), 61 * ckb)

        XCTAssertNil(
            sweepWarning(balanceShannons: 10_000 * ckb, amountShannons: 100 * ckb, feeShannons: 1_000)
        )
        let warning = sweepWarning(
            balanceShannons: 200 * ckb,
            amountShannons: 150 * ckb,
            feeShannons: 1_000
        )
        XCTAssertEqual(warning?.remainingShannons, 50 * ckb - 1_000)
        XCTAssertEqual(warning?.belowMinCell, true)
    }

    /// A zero balance means "not read yet" far more often than "empty", so it
    /// must not fire the warning on every send made before the first tick.
    func testAnUnreadBalanceRaisesNoSweepWarning() {
        XCTAssertNil(sweepWarning(balanceShannons: 0, amountShannons: 61 * ckb, feeShannons: 0))
    }

    // MARK: - Status sheet copy

    func testTheStatusSheetTitlesMatchAndroidsExactly() {
        XCTAssertEqual(SendStatusSheet.title(for: .sending), "Sending...")
        XCTAssertEqual(SendStatusSheet.title(for: .pending), "Waiting for Confirmation")
        XCTAssertEqual(SendStatusSheet.title(for: .proposed), "Processing...")
        XCTAssertEqual(SendStatusSheet.title(for: .confirmed), "Transaction Confirmed!")
        XCTAssertEqual(SendStatusSheet.title(for: .failed), "Transaction Failed")
        XCTAssertEqual(SendStatusSheet.title(for: .idle), "Transaction Submitted")
        // iOS only: Android's own loop has no timed-out state.
        XCTAssertEqual(SendStatusSheet.title(for: .timedOut), "Not Confirmed Yet")
    }

    /// Only "Hide" leaves anything running, which is why the other two are
    /// worded as endings.
    func testTheDismissButtonSaysWhatItDoes() {
        XCTAssertEqual(SendStatusSheet.dismissLabel(for: .confirmed), "Done")
        XCTAssertEqual(SendStatusSheet.dismissLabel(for: .failed), "Close")
        XCTAssertEqual(SendStatusSheet.dismissLabel(for: .timedOut), "Close")
        XCTAssertEqual(SendStatusSheet.dismissLabel(for: .pending), "Hide")
        XCTAssertEqual(SendStatusSheet.dismissLabel(for: .sending), "Hide")
    }

    /// The sheet is swipe-dismissible only once there is an outcome.
    func testOnlyASettledSendCanBeDismissed() {
        XCTAssertFalse(SendStatus(phase: .sending).isSettled)
        XCTAssertFalse(SendStatus(phase: .pending).isSettled)
        XCTAssertFalse(SendStatus(phase: .proposed).isSettled)
        XCTAssertTrue(SendStatus(phase: .confirmed).isSettled)
        XCTAssertTrue(SendStatus(phase: .failed).isSettled)
        // The poll gave up: nothing is watching it here any more, so the
        // sheet must not be stuck on Hide over a poll that has stopped.
        XCTAssertTrue(SendStatus(phase: .timedOut).isSettled)
    }

    // MARK: - The Kotlin bridge

    func testTheSwiftPhaseMirrorsEveryKotlinState() {
        XCTAssertEqual(SendPhase(SendState.idle), .idle)
        XCTAssertEqual(SendPhase(SendState.sending), .sending)
        XCTAssertEqual(SendPhase(SendState.pending), .pending)
        XCTAssertEqual(SendPhase(SendState.proposed), .proposed)
        XCTAssertEqual(SendPhase(SendState.confirmed), .confirmed)
        XCTAssertEqual(SendPhase(SendState.failed), .failed)
        XCTAssertEqual(SendPhase(SendState.timedOut), .timedOut)
    }

    func testAKotlinProgressBecomesASwiftStatus() {
        let progress = SendProgress(
            state: SendState.pending,
            statusMessage: SendStatusPoller.companion.SUBMITTED,
            statusKey: SendStatusKey.submitted,
            confirmations: 0,
            txHash: SendFixtures.txHash
        )

        let status = SendStatus(progress)

        XCTAssertEqual(status.phase, .pending)
        XCTAssertEqual(status.message, "Transaction submitted. Waiting for confirmation...")
        XCTAssertEqual(status.txHash, SendFixtures.txHash)
        XCTAssertTrue(status.isActive)
    }

    /// The sheet words the line from the shared key, not from the Kotlin
    /// English, and the English it draws is the shared core's.
    func testTheStatusLineIsWordedFromItsKey() {
        let poller = SendStatusPoller.companion
        XCTAssertEqual(SendStatusLine(SendStatusKey.submitted), .submitted)
        XCTAssertEqual(SendStatus(line: .submitted).displayMessage, poller.SUBMITTED)
        XCTAssertEqual(SendStatus(line: .building).displayMessage, poller.BUILDING)
        XCTAssertEqual(SendStatus(line: .broadcasting).displayMessage, poller.BROADCASTING)
        XCTAssertEqual(SendStatus(line: .awaitingNetwork).displayMessage, poller.AWAITING_NETWORK)
        XCTAssertEqual(SendStatus(line: .pending).displayMessage, poller.PENDING)
        XCTAssertEqual(SendStatus(line: .proposed).displayMessage, poller.PROPOSED)
        XCTAssertEqual(SendStatus(line: .processing).displayMessage, poller.PROCESSING)
        XCTAssertEqual(SendStatus(line: .failed).displayMessage, poller.FAILED)
        XCTAssertEqual(SendStatus(line: .rejected).displayMessage, poller.REJECTED)
        XCTAssertEqual(SendStatus(line: .timedOut).displayMessage, poller.TIMED_OUT)
        XCTAssertEqual(SendStatus(confirmations: 1, line: .confirming).displayMessage, "1 confirmation (waiting for 2 more)...")
        XCTAssertEqual(SendStatus(confirmations: 2, line: .confirming).displayMessage, "2 confirmations (waiting for 1 more)...")
        XCTAssertEqual(SendStatus(confirmations: 3, line: .fullyConfirmed).displayMessage, "Fully confirmed with 3 confirmations")
        // A line wins over whatever English rode along with it.
        XCTAssertEqual(SendStatus(message: "anything", line: .pending).displayMessage, poller.PENDING)
        XCTAssertEqual(SendStatus(message: "hand built").displayMessage, "hand built")
    }

    /// The destination verdict is worded from its kind.
    func testTheDestinationVerdictIsWordedFromItsKind() {
        let policy = DestinationPolicy.shared
        XCTAssertEqual(SendCopy.destination(DestinationAssessment(kind: .custom, message: "x", invalidReason: nil), scanned: nil, selected: "testnet"), policy.CUSTOM_GUIDANCE)
        XCTAssertEqual(SendCopy.destination(DestinationAssessment(kind: .invalidFormat, message: "x", invalidReason: nil), scanned: nil, selected: "testnet"), policy.INVALID_FORMAT)
        XCTAssertEqual(SendCopy.destination(DestinationAssessment(kind: .recognized, message: "x", invalidReason: nil), scanned: nil, selected: "testnet"), policy.RECOGNIZED)
        XCTAssertEqual(SendCopy.destination(DestinationAssessment(kind: .knownInvalid, message: "x", invalidReason: .lockParameters), scanned: nil, selected: "testnet"), policy.INVALID_PARAMETERS)
        XCTAssertEqual(SendCopy.destination(DestinationAssessment(kind: .knownInvalid, message: "x", invalidReason: .otherNetworkLock), scanned: nil, selected: "testnet"), policy.OTHER_NETWORK_LOCK)
        let mainnetOnTestnet = policy.assess(address: SendFixtures.mainnetAddress, network: .testnet)
        XCTAssertEqual(SendCopy.destination(mainnetOnTestnet, scanned: "mainnet", selected: "testnet"), mainnetOnTestnet.message)
    }

}

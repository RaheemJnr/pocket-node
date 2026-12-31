import Foundation
@preconcurrency import PocketNodeCore

/// Every word the Send screen, its review sheet, its status sheet and its
/// failure dialog show that is not an address, an amount or a reason from
/// ``SendErrorCopy``.
enum SendCopy {
    // MARK: Form

    static var noPeers: String {
        String(localized: "send.no_peers_notice", defaultValue: "No peers connected. A transaction sent now will not reach the network until your phone is connected again.", comment: "Send screen notice while the light client has no peers. It does not block sending")
    }
    static var title: String {
        String(localized: "send.title", defaultValue: "Send CKB", comment: "Send screen title and its send button")
    }
    static var scanTitle: String {
        String(localized: "send.scan_title", defaultValue: "Scan", comment: "Send screen: title of the QR scanner sheet, and the scan button's accessibility label")
    }
    static var available: String {
        String(localized: "send.available", defaultValue: "Available", comment: "Send screen: label in front of the spendable balance")
    }
    static var recipientLabel: String {
        String(localized: "send.recipient_label", defaultValue: "Recipient Address", comment: "Send screen: label above the address field")
    }
    static var recipientPlaceholder: String {
        String(localized: "send.recipient_placeholder", defaultValue: "Enter CKB Address", comment: "Send screen: address field placeholder")
    }
    static var amountLabel: String {
        String(localized: "send.amount_label", defaultValue: "Amount", comment: "Send screen: label above the amount field")
    }
    static var amountPlaceholder: String {
        String(localized: "send.amount_placeholder", defaultValue: "Enter Amount", comment: "Send screen: amount field placeholder")
    }
    static var max: String {
        String(localized: "send.max", defaultValue: "MAX", comment: "Send screen: button that fills in the whole balance")
    }
    static var amountHint: String {
        String(localized: "send.amount_hint", defaultValue: "Min: 61 CKB · Max 8 decimal places", comment: "Send screen: hint under the amount field")
    }
    static var estimatedFee: String {
        String(localized: "send.estimated_fee", defaultValue: "Estimated Fee", comment: "Send screen: label in front of the fee estimate")
    }
    static var inProgress: String {
        String(localized: "send.in_progress", defaultValue: "Transaction in progress", comment: "Send screen: row that reopens the status of a send still running")
    }
    static var sending: String {
        String(localized: "send.sending", defaultValue: "Sending...", comment: "Send screen: the send button while a send runs, and the status sheet title")
    }
    static var preparing: String {
        String(localized: "send.preparing", defaultValue: "Preparing transaction...", comment: "Send screen: the send button while the transaction is priced")
    }

    // MARK: Address line

    static var invalidAddress: String {
        String(localized: "send.address.invalid", defaultValue: "Invalid address format", comment: "Send screen: line under the address field")
    }
    static func wrongNetwork(scanned: String, selected: String) -> String {
        String(localized: "send.address.wrong_network", defaultValue: "This is a \(scanned) address on \(selected)", comment: "Send screen: the address is for the other network. The arguments are the address's network and the wallet's network")
    }
    static var validAddress: String {
        String(localized: "send.address.valid", defaultValue: "Recognized address format", comment: "Send screen: line under the address field")
    }
    static var customLock: String {
        String(localized: "send.address.custom_lock", defaultValue: "Custom lock script. Verify the recipient supports this script before sending.", comment: "Send screen and review sheet: the address uses a lock script the wallet does not know")
    }
    static var invalidLockParameters: String {
        String(localized: "send.address.invalid_lock_parameters", defaultValue: "Invalid built-in lock parameters. Ask the recipient for a correct address.", comment: "Send refused: a known lock script with wrong arguments")
    }
    static var otherNetworkLock: String {
        String(localized: "send.address.other_network_lock", defaultValue: "This built-in lock belongs to another network. Ask the recipient for a correct address.", comment: "Send refused: a known lock script from the other network")
    }

    /// The shared `DestinationPolicy` verdict, worded from its kind (the
    /// Kotlin English stays for logs). `scanned` and `selected` are network
    /// names, already in words.
    static func destination(_ assessment: DestinationAssessment, scanned: String?, selected: String) -> String {
        switch assessment.kind {
        case DestinationKind.recognized: return validAddress
        case DestinationKind.custom: return customLock
        case DestinationKind.wrongNetwork:
            guard let scanned else { return ScannerCopy.unknownNetwork(selected: selected) }
            return wrongNetwork(scanned: scanned, selected: selected)
        case DestinationKind.knownInvalid:
            return assessment.invalidReason == KnownInvalidReason.otherNetworkLock ? otherNetworkLock : invalidLockParameters
        default: return invalidAddress
        }
    }

    // MARK: Warnings

    static func sweepBelowMinimum(remaining: String) -> String {
        String(localized: "send.sweep_below_minimum", defaultValue: "This sends nearly your whole balance. You will have \(remaining) CKB left, which is not enough for another transaction.", comment: "Review sheet warning. The argument is the already formatted amount left over")
    }
    static func sweep(remaining: String) -> String {
        String(localized: "send.sweep", defaultValue: "This sends nearly your whole balance. You will have \(remaining) CKB left.", comment: "Review sheet warning. The argument is the already formatted amount left over")
    }
    static func dustWarning(lost: String) -> String {
        String(localized: "send.dust_warning", defaultValue: "Heads up: this would leave \(lost) CKB change, below the 61 CKB minimum cell size. The send will be refused. Adjust the amount so the change is 0 or at least 61 CKB.", comment: "Send screen warning. The argument is the already formatted change amount")
    }
    static var tipInsufficient: String {
        String(localized: "send.tip.insufficient", defaultValue: "Make sure you have enough CKB to cover the amount plus network fees.", comment: "Send failure dialog tip")
    }
    static var tipMinimum: String {
        String(localized: "send.tip.minimum", defaultValue: "CKB requires a minimum of 61 CKB per transaction output.", comment: "Send failure dialog tip")
    }

    // MARK: Validation

    static var walletNotInitialized: String {
        String(localized: "send.wallet_not_initialized", defaultValue: "Wallet not initialized", comment: "Send refused: there is no wallet to send from")
    }
    static var sourceChanged: String {
        String(localized: "send.source_changed", defaultValue: "Send source changed. Review the payment again.", comment: "Send refused: the wallet changed while reviewing")
    }
    static var changedWhileSending: String {
        String(localized: "send.changed_while_sending", defaultValue: "Something changed while sending. Review and try again.", comment: "Send stopped because the wallet, network or draft changed while it was in progress")
    }
    static var walletUnreadable: String {
        String(localized: "send.wallet_unreadable", defaultValue: "Could not read your wallet file. Close the app and try again.", comment: "Send stopped because the wallet file could not be read")
    }
    static var enterRecipient: String {
        String(localized: "send.enter_recipient", defaultValue: "Please enter recipient address", comment: "Send refused: the address field is empty")
    }
    static var enterAmount: String {
        String(localized: "send.enter_amount", defaultValue: "Please enter amount", comment: "Send refused: the amount field is empty")
    }
    static var invalidAmount: String {
        String(localized: "send.invalid_amount", defaultValue: "Invalid amount", comment: "Send refused: the amount is not a number")
    }
    static var minimumTransfer: String {
        String(localized: "send.minimum_transfer", defaultValue: "Minimum transfer is 61 CKB", comment: "Send refused: the amount is under 61 CKB")
    }
    static var insufficientBalance: String {
        String(localized: "send.insufficient_balance", defaultValue: "Insufficient balance", comment: "Send refused: the amount is more than the balance")
    }

    // MARK: Send pipeline

    static var walletChanging: String {
        String(localized: "send.wallet_changing", defaultValue: "Switching wallets. Try again in a moment.", comment: "Send refused while the active wallet is switching")
    }
    static var switchBack: String {
        String(localized: "send.switch_back", defaultValue: "Switch back to this wallet to retry.", comment: "Retry refused: the transaction belongs to another wallet")
    }
    static var invalidPayment: String {
        String(localized: "send.invalid_payment", defaultValue: "Invalid payment. Review the payment again.", comment: "Send refused: the reviewed payment no longer matches")
    }
    static var keysUnreadable: String {
        String(localized: "send.keys_unreadable", defaultValue: "Could not read this wallet's keys.", comment: "Send failed: the wallet key could not be read")
    }
    static var keysInvalidated: String {
        String(localized: "send.keys_invalidated", defaultValue: "Could not read this wallet's keys. Restore it from your recovery phrase.", comment: "Send failed: the wallet key is gone for good")
    }
    static var authenticationFailed: String {
        String(localized: "send.authentication_failed", defaultValue: "Authentication failed: the wallet key was not unlocked.", comment: "Send failed: Face ID or the passcode did not unlock the key")
    }
    static var authReason: String {
        String(localized: "send.auth_reason", defaultValue: "Verify your identity to send CKB", comment: "Face ID and PIN prompt reason before a send")
    }
    static var keyReason: String {
        String(localized: "send.key_reason", defaultValue: "Unlock your wallet to sign this transaction", comment: "Face ID prompt reason when the wallet key is unwrapped to sign")
    }

    // MARK: Validation dialogs

    static var checkAddressTitle: String {
        String(localized: "send.check_address_title", defaultValue: "Check the address", comment: "Dialog title when the recipient address is missing or cannot be used. Nothing was sent")
    }
    static var checkAmountTitle: String {
        String(localized: "send.check_amount_title", defaultValue: "Check the amount", comment: "Dialog title when the amount is missing, too small or too large. Nothing was sent")
    }
    static var amountNotPossibleTitle: String {
        String(localized: "send.amount_not_possible_title", defaultValue: "Amount not possible", comment: "Dialog title when the amount would leave change too small to keep. Nothing was sent")
    }
    static var waitingTitle: String {
        String(localized: "send.waiting_title", defaultValue: "Funds not available yet", comment: "Dialog title when every coin is reserved by a send that has not confirmed")
    }
    static var waitingForLastSend: String {
        String(localized: "send.waiting_for_last_send", defaultValue: "Waiting for your last send to confirm. You can send again once it does.", comment: "Shown when the wallet's coins are all reserved by a send that has not confirmed yet")
    }
    static func changeNotPossible(max: String) -> String {
        String(localized: "send.change_not_possible", defaultValue: "This amount would leave less than 61 CKB as change, which CKB cannot keep. Send at most \(max) CKB, or send everything.", comment: "Dialog body when the change would be under 61 CKB. The argument is the largest amount that still leaves valid change, already formatted")
    }
    static var changeNotPossibleEverythingOnly: String {
        String(localized: "send.change_not_possible_everything", defaultValue: "This amount would leave less than 61 CKB as change, which CKB cannot keep. With your current coins you can only send everything.", comment: "Dialog body when the change would be under 61 CKB and no smaller amount keeps valid change")
    }
    static var changeNotPossibleGeneric: String {
        String(localized: "send.change_not_possible_generic", defaultValue: "This amount would leave less than 61 CKB as change, which CKB cannot keep. Try a different amount, or send everything.", comment: "Dialog body when the change would be under 61 CKB and the largest valid amount could not be worked out")
    }
    static var notEnoughToSend: String {
        String(localized: "send.not_enough_to_send", defaultValue: "Not enough to send. A transfer needs at least 61 CKB.", comment: "Shown when the most this wallet can send is under the 61 CKB minimum")
    }
    static var balanceUpdating: String {
        String(localized: "send.balance_updating", defaultValue: "Updating balance...", comment: "Send screen: the message for Send or MAX while the balance shown is the last known one and a verified read has not landed yet")
    }
    static var notReadyTitle: String {
        String(localized: "send.not_ready_title", defaultValue: "Not ready yet", comment: "Dialog title when the wallet is not ready to send. Nothing was sent")
    }
    static var sendStoppedTitle: String {
        String(localized: "send.stopped_title", defaultValue: "Send stopped", comment: "Dialog title when a send was stopped because something changed while it was in progress. Nothing was sent")
    }
    static var useMaximum: String {
        String(localized: "send.use_maximum", defaultValue: "Use maximum", comment: "Dialog button: fill the amount field with the largest amount that can be sent")
    }

    // MARK: Failure dialog

    static var failedTitle: String {
        String(localized: "send.failed_title", defaultValue: "Transaction Failed", comment: "Send failure dialog title, and the status sheet title after a failure")
    }

    // MARK: Review sheet

    static var reviewTitle: String {
        String(localized: "send.review.title", defaultValue: "Review transaction", comment: "Review sheet title")
    }
    static var reviewSubtitle: String {
        String(localized: "send.review.subtitle", defaultValue: "Check the details. This cannot be undone once confirmed.", comment: "Review sheet subtitle")
    }
    static var reviewRecipient: String {
        String(localized: "send.review.recipient", defaultValue: "Recipient", comment: "Review sheet row label")
    }
    static var reviewAmount: String {
        String(localized: "send.review.amount", defaultValue: "Amount", comment: "Review sheet row label")
    }
    static var reviewFee: String {
        String(localized: "send.review.fee", defaultValue: "Network fee", comment: "Review sheet row label")
    }
    static var reviewTotal: String {
        String(localized: "send.review.total", defaultValue: "Total", comment: "Review sheet row label")
    }
    static var confirm: String {
        String(localized: "send.review.confirm", defaultValue: "Confirm", comment: "Review sheet: button that signs and sends")
    }
    static var understand: String {
        String(localized: "send.review.understand", defaultValue: "I understand", comment: "Review sheet: checkbox acknowledging the whole-balance warning")
    }

    // MARK: Status sheet

    static func confirmations(_ count: Int) -> String {
        String(localized: "send.status.confirmations", defaultValue: "\(count) confirmations", comment: "Status sheet badge. The argument is the number of confirmations")
    }
    static var transactionHash: String {
        String(localized: "send.status.transaction_hash", defaultValue: "Transaction Hash", comment: "Status sheet: label above the transaction hash")
    }
    static var viewOnExplorer: String {
        String(localized: "send.status.view_on_explorer", defaultValue: "View on Explorer", comment: "Link that opens the transaction in the block explorer")
    }
    static var confirmedTitle: String {
        String(localized: "send.status.confirmed_title", defaultValue: "Transaction Confirmed!", comment: "Status sheet title")
    }
    static var timedOutTitle: String {
        String(localized: "send.status.timed_out_title", defaultValue: "Not Confirmed Yet", comment: "Status sheet title: polling stopped without an outcome")
    }
    static var pendingTitle: String {
        String(localized: "send.status.pending_title", defaultValue: "Waiting for Confirmation", comment: "Status sheet title")
    }
    static var proposedTitle: String {
        String(localized: "send.status.proposed_title", defaultValue: "Processing...", comment: "Status sheet title: the transaction is proposed in a block")
    }
    static var submittedTitle: String {
        String(localized: "send.status.submitted_title", defaultValue: "Transaction Submitted", comment: "Status sheet title")
    }
    /// The status sheet's line for `line`; nil for none. `confirmations` is
    /// the count so far, out of the shared core's required three.
    static func statusLine(_ line: SendStatusLine, confirmations: Int) -> String? {
        switch line {
        case .unset: return nil
        case .building: return String(localized: "send.status.line.building", defaultValue: "Building transaction...", comment: "Send status line")
        case .broadcasting: return String(localized: "send.status.line.broadcasting", defaultValue: "Broadcasting transaction...", comment: "Send status line")
        case .failed: return String(localized: "send.status.line.failed", defaultValue: "Transaction failed", comment: "Send status line")
        case .submitted: return String(localized: "send.status.line.submitted", defaultValue: "Transaction submitted. Waiting for confirmation...", comment: "Send status line")
        case .rejected: return String(localized: "send.status.line.rejected", defaultValue: "Transaction rejected by the node. Check Activity for details.", comment: "Send status line")
        case .timedOut: return String(localized: "send.status.line.timed_out", defaultValue: "We could not confirm this transaction yet. Check Activity for its status.", comment: "Send status line: polling stopped without an answer")
        case .awaitingNetwork: return String(localized: "send.status.line.awaiting_network", defaultValue: "Transaction broadcast. Waiting for network confirmation...", comment: "Send status line")
        case .pending: return String(localized: "send.status.line.pending", defaultValue: "Transaction pending...", comment: "Send status line")
        case .proposed: return String(localized: "send.status.line.proposed", defaultValue: "Transaction in proposal stage...", comment: "Send status line")
        case .processing: return String(localized: "send.status.line.processing", defaultValue: "Processing...", comment: "Send status line")
        case .fullyConfirmed:
            return String(localized: "send.status.line.fully_confirmed", defaultValue: "Fully confirmed with \(confirmations) confirmations", comment: "Send status line. The argument is the number of confirmations")
        case .confirming:
            let remaining = Swift.max(Int(SendStatusPoller.companion.REQUIRED_CONFIRMATIONS) - confirmations, 0)
            return String(localized: "send.status.line.confirming", defaultValue: "\(confirmations) confirmations (waiting for \(remaining) more)...", comment: "Send status line. The first argument is the confirmations so far, the second how many more are awaited")
        }
    }

    static var hide: String {
        String(localized: "send.status.hide", defaultValue: "Hide", comment: "Status sheet: hides the sheet while the send keeps running")
    }
    static var stepSubmitted: String {
        String(localized: "send.status.step_submitted", defaultValue: "Submitted", comment: "Status sheet progress step")
    }
    static var stepPending: String {
        String(localized: "send.status.step_pending", defaultValue: "Pending", comment: "Status sheet progress step")
    }
    static var stepConfirmed: String {
        String(localized: "send.status.step_confirmed", defaultValue: "Confirmed", comment: "Status sheet progress step")
    }
}

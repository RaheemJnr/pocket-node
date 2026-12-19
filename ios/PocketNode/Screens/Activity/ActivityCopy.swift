import Foundation
@preconcurrency import PocketNodeCore

/// Every word the activity list and the transaction detail sheet put on screen,
/// and the two format helpers that are not the shared core's job.
///
/// One file rather than string literals scattered through the views, for the
/// same reason Android keeps these in `strings.xml`: the copy is the part a
/// user actually reads, it was written once for #432 and #497, and the two
/// apps have to say the same thing. Every string below is the Android string
/// verbatim, minus the two em dashes Android uses as placeholders.
enum ActivityCopy {
    static var recoveryChecking: String {
        String(localized: "activity.recovery_checking", defaultValue: "Checking wallet history", comment: "Activity: progress label while wallet history is rechecked")
    }
    static var recoveryHide: String {
        String(localized: "activity.recovery_hide", defaultValue: "Hide retained records", comment: "Activity: collapses retained history records")
    }
    static var recoveryShow: String {
        String(localized: "activity.recovery_show", defaultValue: "Show retained records", comment: "Activity: expands retained history records")
    }
    static var noVerifiedActivity: String {
        String(localized: "activity.no_verified_activity", defaultValue: "No verified activity to show yet", comment: "Activity empty state while retained records exist but nothing is verified")
    }


    // MARK: - Status

    static func statusLabel(_ state: TxDisplayState) -> String {
        switch state {
        case TxDisplayState.broadcasting:
            return String(localized: "activity.status.broadcasting", defaultValue: "Broadcasting", comment: "Transaction status chip: being sent to the network")
        case TxDisplayState.confirmed:
            return String(localized: "activity.status.confirmed", defaultValue: "Confirmed", comment: "Transaction status chip: in a block")
        case TxDisplayState.failed:
            return String(localized: "activity.status.failed", defaultValue: "Failed", comment: "Transaction status chip: marked failed")
        default:
            return String(localized: "activity.status.pending", defaultValue: "Pending", comment: "Transaction status chip: waiting to be confirmed")
        }
    }

    /// `"Pending · 2 min"` while in flight, the bare label otherwise.
    static func statusLabel(_ state: TxDisplayState, elapsed: ElapsedBucket?) -> String {
        let label = statusLabel(state)
        guard showsElapsed(state: state), let elapsed else { return label }
        let time = elapsedText(elapsed)
        return String(localized: "activity.status_with_elapsed", defaultValue: "\(label) · \(time)", comment: "Transaction status with how long it has waited, e.g. Pending · 2 min. The arguments are the status and the elapsed time")
    }

    /// `"<1 min"`, `"2 min"`, `"3 hr"`, `"2 d"`. The bucketing itself is the
    /// shared core's `elapsedBucket`; only the words are here.
    static func elapsedText(_ bucket: ElapsedBucket?) -> String {
        guard let bucket else {
            return String(localized: "activity.elapsed.not_recorded", defaultValue: "Not recorded", comment: "Transaction detail: the submit time is unknown")
        }
        let value = bucket.value?.intValue ?? 0
        switch bucket.unit {
        case ElapsedUnit.minutes:
            return String(localized: "activity.elapsed.minutes", defaultValue: "\(value) min", comment: "Elapsed time in minutes, abbreviated. The argument is the number of minutes")
        case ElapsedUnit.hours:
            return String(localized: "activity.elapsed.hours", defaultValue: "\(value) hr", comment: "Elapsed time in hours, abbreviated. The argument is the number of hours")
        case ElapsedUnit.days:
            return String(localized: "activity.elapsed.days", defaultValue: "\(value) d", comment: "Elapsed time in days, abbreviated. The argument is the number of days")
        default:
            return String(localized: "activity.elapsed.under_minute", defaultValue: "<1 min", comment: "Elapsed time under one minute, abbreviated")
        }
    }

    // MARK: - Failure

    static func failureReason(_ reason: TxFailureReason?) -> String {
        switch reason {
        case TxFailureReason.dropped:
            return String(localized: "activity.failure.dropped", defaultValue: "This transaction was marked failed after it could not be found. Absence alone does not establish whether it was included. Check its current status before sending a new transaction.", comment: "Transaction detail: why a transaction is marked failed, it could not be found")
        case TxFailureReason.rejected:
            return String(localized: "activity.failure.rejected", defaultValue: "The wallet recorded a submission failure or rejection. Older records may have been marked failed after a long wait. Check the current status before sending a new transaction.", comment: "Transaction detail: why a transaction is marked failed, the network refused it")
        default:
            return String(localized: "activity.failure.unknown", defaultValue: "The wallet marked this transaction failed, but its current chain status is not known here. Check the current status before sending a new transaction.", comment: "Transaction detail: why a transaction is marked failed, cause unknown")
        }
    }

    // MARK: - Explainer

    static func explainerTitle(_ state: TxDisplayState) -> String {
        switch state {
        case TxDisplayState.broadcasting:
            return String(localized: "activity.explainer.broadcasting_title", defaultValue: "Sending to the network", comment: "Transaction status explainer title")
        case TxDisplayState.confirmed:
            return String(localized: "activity.explainer.confirmed_title", defaultValue: "Confirmed on chain", comment: "Transaction status explainer title")
        case TxDisplayState.failed:
            return String(localized: "activity.explainer.failed_title", defaultValue: "Marked failed", comment: "Transaction status explainer title")
        default:
            return String(localized: "activity.explainer.pending_title", defaultValue: "Waiting to be confirmed", comment: "Transaction status explainer title")
        }
    }

    /// The body of the explainer card, one paragraph per line.
    static func explainerBody(_ state: TxDisplayState, reason: TxFailureReason?) -> [String] {
        switch state {
        case TxDisplayState.broadcasting:
            return [String(localized: "activity.explainer.broadcasting_body", defaultValue: "The wallet recorded this transaction for submission. Network acceptance or inclusion has not yet been confirmed.", comment: "Transaction status explainer body, being sent")]
        case TxDisplayState.confirmed:
            return [String(localized: "activity.explainer.confirmed_body", defaultValue: "This transaction is in a block and counted in your balance. Every block added after it makes it harder to reverse.", comment: "Transaction status explainer body, confirmed")]
        case TxDisplayState.failed:
            return [
                failureReason(reason),
                String(localized: "activity.explainer.failed_retry", defaultValue: "Retry re-sends the exact same signed transaction, reusing the same coins, so it can never pay twice.", comment: "Transaction status explainer, failed: what Retry does"),
            ]
        default:
            return [
                String(localized: "activity.explainer.pending_body", defaultValue: "The wallet has not yet verified that this transaction is in a block. It may still be waiting, or the local node may need time to catch up.", comment: "Transaction status explainer body, pending, first paragraph"),
                String(localized: "activity.explainer.pending_body_2", defaultValue: "You do not need to send it again. The wallet checks for updates while the app is open, but checks may stop before a final status is available. A long wait or an unavailable status does not mean the transaction failed.", comment: "Transaction status explainer body, pending, second paragraph"),
            ]
        }
    }

    // MARK: - List

    /// A row's and the detail sheet's type label (a participle in most
    /// languages), apart from the filter tab below (often a noun).
    private static var receivedLabel: String {
        String(localized: "activity.type.received", defaultValue: "Received", comment: "Transaction type label on a row and in the detail sheet: CKB that came in")
    }

    private static var sentLabel: String {
        String(localized: "activity.type.sent", defaultValue: "Sent", comment: "Transaction type label on a row and in the detail sheet: CKB that went out")
    }

    /// The history failed to refresh. Fixed text: the technical reason (an
    /// out-of-memory error, a bridge failure) is logged, never shown.
    static func refreshFailed() -> String {
        String(localized: "activity.error.refresh_failed", defaultValue: "Could not refresh your transactions. Try again.", comment: "Activity error. Fixed text: the technical reason is logged, never shown")
    }

    /// A page of history could not be read. Fixed text, like [refreshFailed].
    static func pageFailed() -> String {
        String(localized: "activity.error.page_failed", defaultValue: "Could not load more transactions. Try again.", comment: "Activity error. Fixed text: the technical reason is logged, never shown")
    }

    static func filterLabel(_ filter: ActivityFilter) -> String {
        switch filter {
        case ActivityFilter.received:
            return String(localized: "activity.filter.received_tab", defaultValue: "Received", comment: "Activity filter tab: only incoming transactions")
        case ActivityFilter.sent:
            return String(localized: "activity.filter.sent_tab", defaultValue: "Sent", comment: "Activity filter tab: only outgoing transactions")
        default: return String(localized: "activity.filter.all_label", defaultValue: "All", comment: "Activity filter: every transaction")
        }
    }

    static func filterIdentifier(_ filter: ActivityFilter) -> String {
        switch filter {
        case ActivityFilter.received: return "activity.filter.received"
        case ActivityFilter.sent: return "activity.filter.sent"
        default: return "activity.filter.all"
        }
    }

    static func emptyMessage(_ filter: ActivityFilter) -> String {
        switch filter {
        case ActivityFilter.received:
            return String(localized: "activity.empty.received", defaultValue: "No received transactions", comment: "Activity list empty state, Received filter")
        case ActivityFilter.sent:
            return String(localized: "activity.empty.sent", defaultValue: "No sent transactions", comment: "Activity list empty state, Sent filter")
        default:
            return String(localized: "activity.empty.all", defaultValue: "No transactions yet", comment: "Activity list empty state")
        }
    }

    static var loadFailed: String {
        String(localized: "activity.load_failed", defaultValue: "Failed to load transactions", comment: "Activity: load failed")
    }
    static var retry: String {
        String(localized: "activity.retry", defaultValue: "Retry", comment: "Activity: retry")
    }
    static var retryTransaction: String {
        String(localized: "activity.retry_transaction", defaultValue: "Retry Transaction", comment: "Activity: retry transaction")
    }

    /// The alert a retry that did not go out raises over the list.
    static var retryFailedTitle: String {
        String(localized: "activity.retry_failed_title", defaultValue: "Retry failed", comment: "Activity: retry failed title. The alert a retry that did not go out raises over the list.")
    }
    /// Its message when the send path gave no reason of its own.
    static var retryFailed: String {
        String(localized: "activity.retry_failed", defaultValue: "The transaction could not be sent again. Check Activity and try later.", comment: "Activity: retry failed. Its message when the send path gave no reason of its own.")
    }
    static var ok: String {
        String(localized: "activity.ok", defaultValue: "OK", comment: "Activity: ok")
    }

    /// The Export button's accessibility label.
    static var exportButton: String {
        String(localized: "activity.export_button", defaultValue: "Export history as CSV", comment: "Activity: export button. The Export button's accessibility label.")
    }
    static var exportFailedTitle: String {
        String(localized: "activity.export_failed_title", defaultValue: "Export failed", comment: "Activity: export failed title")
    }
    static var exportFailed: String {
        String(localized: "activity.export_failed", defaultValue: "Could not prepare the export. Try again.", comment: "Activity: export failed")
    }
    static var exportSaveFailed: String {
        String(localized: "activity.export_save_failed", defaultValue: "Could not save the export. Try again.", comment: "Activity: export save failed")
    }
    static var notInABlock: String {
        String(localized: "activity.not_in_a_block", defaultValue: "Not in a block yet", comment: "Activity: not in a block")
    }
    static var submitted: String {
        String(localized: "activity.submitted", defaultValue: "Submitted", comment: "Activity: submitted")
    }
    static var feePending: String {
        String(localized: "activity.fee_pending", defaultValue: "Pending", comment: "Activity: fee pending")
    }

    /// Shown under the Retry button until the send path is wired to it.
    static var retryUnavailable: String {
        String(localized: "activity.retry_unavailable", defaultValue: "Retry needs the send path, which arrives with the next update.", comment: "Activity: retry unavailable. Shown under the Retry button until the send path is wired to it.")
    }

    // MARK: - Type labels

    /// The row's and the detail sheet's type label, e.g. "DAO Deposit".
    static func typeLabel(_ record: TransactionRecord) -> String {
        if let dao = daoLabel(record) { return dao }
        if record.isIncoming() { return receivedLabel }
        if record.isSelfTransfer() {
            return String(localized: "activity.type.self_transfer", defaultValue: "Self Transfer", comment: "Transaction type: sent from this wallet to itself")
        }
        return sentLabel
    }

    private static func daoLabel(_ record: TransactionRecord) -> String? {
        if record.isDaoDeposit() {
            return String(localized: "activity.type.dao_deposit", defaultValue: "DAO Deposit", comment: "Transaction type: a Nervos DAO deposit")
        }
        if record.isDaoWithdraw() {
            return String(localized: "activity.type.dao_withdraw", defaultValue: "DAO Withdraw", comment: "Transaction type: a Nervos DAO withdraw, step one of two")
        }
        if record.isDaoUnlock() {
            return String(localized: "activity.type.dao_unlock", defaultValue: "DAO Unlock", comment: "Transaction type: a Nervos DAO unlock, step two of two")
        }
        return nil
    }

    /// The amount card's caption. Differs from [typeLabel] in one place, and
    /// Android differs the same way: a self transfer has no direction worth
    /// naming above a number, so it reads "Amount".
    static func amountCaption(_ record: TransactionRecord) -> String {
        if let dao = daoLabel(record) { return dao }
        if record.isIncoming() { return receivedLabel }
        if record.isOutgoing() { return sentLabel }
        return String(localized: "activity.amount_caption", defaultValue: "Amount", comment: "Transaction detail: caption above the amount of a self transfer")
    }

    static var bulkBadge: String {
        String(localized: "activity.bulk_badge", defaultValue: "Bulk", comment: "Activity row badge: a transaction with several recipients")
    }

    static var blockNumber: String {
        String(localized: "activity.detail.block_number", defaultValue: "Block Number", comment: "Transaction detail row label")
    }
    static var blockHash: String {
        String(localized: "activity.detail.block_hash", defaultValue: "Block Hash", comment: "Transaction detail row label")
    }
    static var networkFee: String {
        String(localized: "activity.detail.network_fee", defaultValue: "Network fee", comment: "Transaction detail row label")
    }
    static var detailTitle: String {
        String(localized: "activity.detail.title", defaultValue: "Transaction Details", comment: "Transaction detail sheet title")
    }
    static var txHash: String {
        String(localized: "activity.detail.tx_hash", defaultValue: "TX Hash", comment: "Transaction detail: label above the transaction hash")
    }
    static var copyHash: String {
        String(localized: "activity.detail.copy_hash", defaultValue: "Copy transaction hash", comment: "Transaction detail: accessibility label of the copy button")
    }
    static var openExplorer: String {
        String(localized: "activity.detail.open_explorer", defaultValue: "Open in the block explorer", comment: "Transaction detail: accessibility label of the explorer button")
    }
    static var timeRow: String {
        String(localized: "activity.detail.time", defaultValue: "Time", comment: "Transaction detail row label: when the transaction landed")
    }
}

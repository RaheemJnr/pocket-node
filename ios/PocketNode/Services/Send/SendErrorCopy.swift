@preconcurrency import PocketNodeCore

/// What a send failure reads as.
///
/// The Kotlin core decides the cause (`classifySendError`) and answers with a
/// key; shared code cannot be localised, so the sentence for each key lives
/// here. The English is the same as Android's `send_error_*` strings.
enum SendErrorCopy {

    /// The sentence for a raw failure, through the shared classifier.
    static func message(forRaw raw: String?) -> String {
        message(for: classifySendError(raw: raw))
    }

    /// The sentence for a classified failure in `locale`. A refusal that names
    /// an amount (dust change, a refused sweep, the have and need of an
    /// insufficient balance or of a DAO withdraw's fee shortfall, a recipient's
    /// minimum) carries it as shannons and is written with
    /// `locale`'s symbols; the raw text has it in machine format ("60.123 CKB"
    /// reads as 60123 in es_ES) and is never the source. Every other failure
    /// reads as ``message(for:)``.
    static func message(for error: ClassifiedSendError, locale: AmountLocale) -> String {
        if error.key == SendErrorKey.insufficientBalance,
           let have = error.haveShannons?.int64Value,
           let need = error.needShannons?.int64Value {
            let haveCkb = formatCkbTrimmed(shannons: have, locale: locale)
            let needCkb = formatCkbTrimmed(shannons: need, locale: locale)
            return String(
                localized: "send.error.insufficient_balance_amounts",
                defaultValue: "Insufficient balance for this transaction. You have \(haveCkb) CKB; it needs at least \(needCkb) CKB.",
                comment: "Send error: the balance does not cover the amount and fee; the arguments are the balance and what the send needs, in CKB"
            )
        }
        if error.key == SendErrorKey.feeShortfall,
           let have = error.haveShannons?.int64Value,
           let fee = error.needShannons?.int64Value {
            let haveCkb = formatCkbTrimmed(shannons: have, locale: locale)
            let feeCkb = formatCkbTrimmed(shannons: fee, locale: locale)
            return String(
                localized: "dao.error.withdraw_fee_insufficient_amounts",
                defaultValue: "Not enough CKB outside your deposits to pay the network fee. You have \(haveCkb) CKB available; the fee is \(feeCkb) CKB.",
                comment: "Nervos DAO withdraw refused: the wallet's spare cells cannot pay the fee; the arguments are what they hold and the fee, in CKB"
            )
        }
        guard let amount = error.amountShannons?.int64Value else { return message(for: error) }
        let ckb = formatCkbTrimmed(shannons: amount, locale: locale)
        switch error.key {
        case SendErrorKey.dustChange:
            return String(
                localized: "send.error.dust_change_amount",
                defaultValue: "This exact amount would leave \(ckb) CKB of change, less than the 61 CKB minimum, which CKB cannot store as a separate output and the protocol would silently absorb into the transaction fee. Try sending a slightly different amount, or send your full balance minus the fee.",
                comment: "Send error: the change would be too small to be its own output; the argument is the change in CKB"
            )
        case SendErrorKey.sweepRefused:
            return String(
                localized: "send.error.sweep_refused_amount",
                defaultValue: "The funds found (\(ckb) CKB) are too small to move: after the network fee they would be below the 61 CKB minimum cell capacity.",
                comment: "Send error: a gap-limit sweep found too little to move; the argument is the funds found in CKB"
            )
        case SendErrorKey.recipientMinimum:
            return String(
                localized: "send.error.recipient_minimum_amount",
                defaultValue: "This recipient requires at least \(ckb) CKB to store the output.",
                comment: "Send error: the amount is below what this recipient's lock needs; the argument is that minimum in CKB"
            )
        default:
            return message(for: error)
        }
    }

    static func message(for error: ClassifiedSendError) -> String {
        switch error.key {
        case SendErrorKey.fetchCellsFailed:
            return String(
                localized: "send.error.fetch_cells_failed",
                defaultValue: "Could not fetch your available funds. Please ensure your wallet is synced and try again.",
                comment: "Send error: the cell fetch failed"
            )
        case SendErrorKey.noCellsAvailable:
            return String(
                localized: "send.error.no_cells_available",
                defaultValue: "Not enough funds available. Please wait for your wallet to fully sync.",
                comment: "Send error: no spendable cells indexed yet"
            )
        case SendErrorKey.walletTooLargeForMax:
            return String(
                localized: "send.error.wallet_too_large_for_max",
                defaultValue: "This wallet has too many coins to calculate the maximum. Enter an amount instead.",
                comment: "Send error: the wallet holds more coins than one read covers, so MAX cannot be computed"
            )
        case SendErrorKey.insufficientBalance:
            return String(
                localized: "send.error.insufficient_balance",
                defaultValue: "Insufficient balance for this transaction.",
                comment: "Send error: the balance does not cover the amount and fee"
            )
        case SendErrorKey.feeShortfall:
            return String(
                localized: "dao.error.withdraw_fee_insufficient",
                defaultValue: "Not enough CKB outside your deposits to pay the network fee.",
                comment: "Nervos DAO withdraw refused: the wallet's spare cells cannot pay the fee"
            )
        case SendErrorKey.recipientMinimum:
            return String(
                localized: "send.error.recipient_minimum",
                defaultValue: "This recipient requires a larger amount to store the output.",
                comment: "Send error: the amount is below what this recipient's lock needs"
            )
        case SendErrorKey.belowMinimumCell:
            return String(
                localized: "send.error.below_minimum_cell",
                defaultValue: "Minimum transfer amount is 61 CKB due to CKB's cell model.",
                comment: "Send error: the output is under the minimum cell size"
            )
        case SendErrorKey.dustChange:
            return String(
                localized: "send.error.dust_change",
                defaultValue: "This exact amount would leave less than 61 CKB of change, which CKB cannot store as a separate output and the protocol would silently absorb into the transaction fee. Try sending a slightly different amount, or send your full balance minus the fee.",
                comment: "Send error: the change would be too small to be its own output"
            )
        case SendErrorKey.sweepRefused:
            return String(
                localized: "send.error.sweep_refused",
                defaultValue: "The funds found are too small to move: after the network fee they would be below the 61 CKB minimum cell capacity.",
                comment: "Send error: a gap-limit sweep found too little to move"
            )
        case SendErrorKey.unconfirmedDependency:
            return String(
                localized: "send.error.unconfirmed_dependency",
                defaultValue: "This send depends on a previous transaction that hasn't confirmed yet. Wait for it to confirm, or reopen the app and try again.",
                comment: "Send error: an input is still unconfirmed"
            )
        case SendErrorKey.inputAlreadySpent:
            return String(
                localized: "send.error.input_already_spent",
                defaultValue: "Some of the coins for this transaction were already spent. Reopen the app to refresh your balance, then try again.",
                comment: "Send error: an input was already spent"
            )
        case SendErrorKey.nodeNotReady:
            return String(
                localized: "send.error.node_not_ready",
                defaultValue: "The wallet is still starting up. Please wait a moment and try again.",
                comment: "Send error: the light client has not started"
            )
        case SendErrorKey.verificationFailed:
            return String(
                localized: "send.error.verification_failed",
                defaultValue: "The network rejected this transaction. Reopen the app to refresh your wallet, then try again.",
                comment: "Send error: local verification failed on broadcast"
            )
        case SendErrorKey.broadcastRejected:
            return String(
                localized: "send.error.broadcast_rejected",
                defaultValue: "The network rejected this transaction. Please reopen the app and try again.",
                comment: "Send error: a broadcast rejection with no recognised cause"
            )
        case SendErrorKey.sendFailed:
            return String(
                localized: "send.error.send_failed",
                defaultValue: "Could not send the transaction. Please reopen the app and try again.",
                comment: "Send error: the broadcast itself failed"
            )
        case SendErrorKey.notSynced:
            return String(
                localized: "send.error.not_synced",
                defaultValue: "Wallet is still syncing. Please wait for sync to complete before sending.",
                comment: "Send error: the wallet has not finished syncing"
            )
        case SendErrorKey.internalDataError:
            return String(
                localized: "send.error.internal_data_error",
                defaultValue: "Internal error processing transaction data. Please try again or restart the app.",
                comment: "Send error: a parsing failure"
            )
        default:
            // `other`. The Kotlin enum reaches Swift as a class, so this switch
            // cannot be exhaustive: SendErrorCopyTests fails when a key is added
            // without its own sentence here.
            return other(error.rawDetail)
        }
    }

    private static func other(_ rawDetail: String?) -> String {
        guard let detail = rawDetail else {
            return String(
                localized: "send.error.other_unknown",
                defaultValue: "Transaction failed: Unknown error",
                comment: "Send error: nothing recognised and no message at all"
            )
        }
        return String(
                localized: "send.error.other",
                defaultValue: "Transaction failed: \(detail)",
                comment: "Send error: an unrecognised reason, carried through"
            )
    }
}

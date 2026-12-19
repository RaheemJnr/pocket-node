import Foundation
@preconcurrency import PocketNodeCore

/// Every string the Nervos DAO screen shows, in one place.
///
/// In the core layer rather than beside the screen because ``DaoService``
/// maps its failures through ``message(for:op:)``, and core code must not
/// reach into the screens. `DaoCopyTests` checks none of these carries an em
/// dash.
enum DaoCopy {

    /// Which operation an error came from, for the copy that differs by one.
    enum Operation: Equatable, Sendable { case deposit, withdraw, unlock }

    // MARK: - Screen

    static var title: String {
        String(localized: "dao.title", defaultValue: "Nervos DAO", comment: "Nervos DAO screen: title")
    }
    static var homeEntry: String {
        String(localized: "dao.home_entry", defaultValue: "Stake", comment: "Nervos DAO screen: home entry")
    }
    static var activeTab: String {
        String(localized: "dao.active_tab", defaultValue: "Active", comment: "Nervos DAO screen: active tab")
    }
    static var completedTab: String {
        String(localized: "dao.completed_tab", defaultValue: "Completed", comment: "Nervos DAO screen: completed tab")
    }
    static var depositButton: String {
        String(localized: "dao.deposit_button", defaultValue: "Deposit", comment: "Nervos DAO screen: deposit button")
    }
    static var withdrawButton: String {
        String(localized: "dao.withdraw_button", defaultValue: "Withdraw", comment: "Nervos DAO screen: withdraw button")
    }
    static var unlockButton: String {
        String(localized: "dao.unlock_button", defaultValue: "Unlock", comment: "Nervos DAO screen: unlock button")
    }
    static var confirming: String {
        String(localized: "dao.confirming", defaultValue: "Confirming...", comment: "Nervos DAO screen: confirming")
    }
    static var availableBalance: String {
        String(localized: "dao.available_balance", defaultValue: "Available Balance", comment: "Nervos DAO screen: available balance")
    }
    static var totalLocked: String {
        String(localized: "dao.total_locked", defaultValue: "Total locked", comment: "Nervos DAO screen: total locked")
    }

    static var emptyActiveTitle: String {
        String(localized: "dao.empty_active_title", defaultValue: "Earn rewards with Nervos DAO", comment: "Nervos DAO screen: empty active title")
    }
    static var emptyActiveBody: String {
        String(localized: "dao.empty_active_body", defaultValue: "Deposit CKB to earn about 2.5% a year. Deposits are locked in 180-epoch cycles (about 30 days).", comment: "Nervos DAO screen: empty active body")
    }
    static var emptyActiveAction: String {
        String(localized: "dao.empty_active_action", defaultValue: "Make First Deposit", comment: "Nervos DAO screen: empty active action")
    }
    static var emptyCompletedTitle: String {
        String(localized: "dao.empty_completed_title", defaultValue: "No completed deposits", comment: "Nervos DAO screen: empty completed title")
    }
    static var emptyCompletedBody: String {
        String(localized: "dao.empty_completed_body", defaultValue: "Fully unlocked deposits are spent on chain. Your activity list has the history.", comment: "Nervos DAO screen: empty completed body")
    }

    static var needsSyncMode: String {
        String(localized: "dao.needs_sync_mode", defaultValue: "Choose how this wallet syncs on Home first. Deposits appear once it does.", comment: "Nervos DAO screen: needs sync mode")
    }
    static var waitingForLightClient: String {
        String(localized: "dao.waiting_for_light_client", defaultValue: "Waiting for the light client. These deposits come from this device's records and cannot be changed until it is ready.", comment: "Nervos DAO screen: waiting for light client")
    }
    static var checkingWithNetwork: String {
        String(localized: "dao.checking_with_network", defaultValue: "Checking with the network", comment: "Nervos DAO screen: checking with network")
    }
    static var earlierTxNotConfirmed: String {
        String(localized: "dao.earlier_tx_not_confirmed", defaultValue: "The earlier transaction was not confirmed. You can try again.", comment: "Nervos DAO screen: earlier tx not confirmed")
    }
    static var readFailed: String {
        String(localized: "dao.read_failed", defaultValue: "Could not read deposits from the light client. Showing this device's records.", comment: "Nervos DAO screen: read failed")
    }
    static var scanIncomplete: String {
        String(localized: "dao.scan_incomplete", defaultValue: "This wallet has more history than one pass can read. Some deposits may be missing.", comment: "Nervos DAO screen: scan incomplete")
    }

    static var outsideWindow: String {
        String(localized: "dao.outside_window", defaultValue: "Made before this wallet's sync window. Run a deep rescan to act on it.", comment: "Nervos DAO screen: outside window")
    }
    static var awaitingIndex: String {
        String(localized: "dao.awaiting_index", defaultValue: "Waiting for sync to reach this deposit", comment: "Nervos DAO screen: awaiting index")
    }
    static var unlockTimeUnknown: String {
        String(localized: "dao.unlock_time_unknown", defaultValue: "Unlock time shows once sync catches up", comment: "Nervos DAO screen: unlock time unknown")
    }
    static var readyToUnlock: String {
        String(localized: "dao.ready_to_unlock", defaultValue: "Ready to unlock", comment: "Nervos DAO screen: ready to unlock")
    }
    static var statusUnknown: String {
        String(localized: "dao.status_unknown", defaultValue: "Status unknown. Pull to refresh.", comment: "Nervos DAO screen: status unknown")
    }
    static var deepRescanButton: String {
        String(localized: "dao.deep_rescan_button", defaultValue: "Deep rescan", comment: "Nervos DAO screen: deep rescan button")
    }
    static var deepRescanRunning: String {
        String(localized: "dao.deep_rescan_running", defaultValue: "Deep rescan running", comment: "Nervos DAO screen: deep rescan running")
    }

    /// The APC with the locale's decimal and digits, through the shared
    /// `formatPercent` Android uses too: HALF_UP on the decimal form the
    /// number prints as, so 1.005 reads "1.01", not the binary "1.00".
    static func apcLabel(_ apc: Double, locale: AmountLocale) -> String {
        let percent = formatPercent(percent: apc, locale: locale)
        return String(localized: "dao.apc_label", defaultValue: "APC about \(percent)%", comment: "Deposit card: the realized annual compensation rate. The argument is the already formatted number, followed by a percent sign")
    }
    static var apcInfoTitle: String {
        String(localized: "dao.apc_info_title", defaultValue: "About this APC", comment: "Nervos DAO screen: apc info title")
    }
    static var apcInfoBody: String {
        String(localized: "dao.apc_info_body", defaultValue: "This number is the realized annual compensation rate: the actual CKB earned on this deposit divided by the time it has been deposited.\n\nIt may differ from the APC shown by other CKB wallets such as Neuron. Neuron displays a theoretical APC computed from the protocol's tokenomics, a forward-looking projection assuming idealised conditions. Realized APC tracks what your specific deposit has earned, which fluctuates with actual on-chain participation.\n\nBoth numbers are valid. The realized number is the truth about your deposit; the theoretical number is an estimate of what a new deposit might earn.", comment: "Nervos DAO screen: apc info body")
    }
    static var gotIt: String {
        String(localized: "dao.got_it", defaultValue: "Got it", comment: "Nervos DAO screen: got it")
    }

    static func outsideWindowBanner(count: Int) -> String {
        String(localized: "dao.outside_window_banner", defaultValue: "\(count) deposits were made before this wallet's sync window.", comment: "Nervos DAO screen banner. The argument is how many deposits predate the wallet's sync start")
    }

    /// "Active (2)": a tab with how many deposits it holds.
    static func tab(_ label: String, count: Int) -> String {
        String(localized: "dao.tab_with_count", defaultValue: "\(label) (\(count))", comment: "Nervos DAO tab title. The first argument is Active or Completed, the second how many deposits are in it")
    }

    static func availableLine(_ amount: String) -> String {
        String(localized: "dao.available_line", defaultValue: "Available Balance: \(amount) CKB", comment: "Deposit sheet: spendable balance. The argument is the already formatted amount")
    }

    static func percentValue(_ percent: Int) -> String {
        String(localized: "dao.percent_value", defaultValue: "\(percent) percent", comment: "Accessibility value of the lock cycle progress bar. The argument is a whole number from 0 to 100")
    }

    /// "0x2b5e8c49...12e100f2": the first 10 and last 8 characters.
    static func shortHash(_ hash: String) -> String {
        hash.count <= 22 ? hash : "\(hash.prefix(10))...\(hash.suffix(8))"
    }

    static func pendingDeposit(amount: String) -> String {
        String(localized: "dao.pending_deposit", defaultValue: "Depositing \(amount) CKB. Confirming...", comment: "Nervos DAO screen: a deposit waiting to confirm. The argument is the already formatted amount")
    }

    /// "Unlock in 3d 4h", from the hours the shared core worked out.
    static func unlockCountdown(hours: Int) -> String {
        let days = hours / 24
        let rest = hours % 24
        if days > 0 {
            return String(localized: "dao.unlock_countdown_days", defaultValue: "Unlock in \(days)d \(rest)h", comment: "Deposit card: time until unlock. The arguments are days and hours; d and h abbreviate days and hours")
        }
        return String(localized: "dao.unlock_countdown_hours", defaultValue: "Unlock in \(rest)h", comment: "Deposit card: time until unlock. The argument is hours; h abbreviates hours")
    }

    // MARK: - Deep rescan

    static var deepRescanTitle: String {
        String(localized: "dao.deep_rescan_title", defaultValue: "Deep rescan for older deposits?", comment: "Nervos DAO screen: deep rescan title")
    }
    static var deepRescanMessage: String {
        String(localized: "dao.deep_rescan_message", defaultValue: "Your wallet will scan the chain again from just before your oldest deposit. On mainnet this can take hours, and it only runs while Pocket Node is open. Deposits stay listed but cannot be changed until the scan reaches them.", comment: "Nervos DAO screen: deep rescan message")
    }
    static var deepRescanConfirm: String {
        String(localized: "dao.deep_rescan_confirm", defaultValue: "Start rescan", comment: "Nervos DAO screen: deep rescan confirm")
    }
    static var cancel: String {
        String(localized: "dao.cancel", defaultValue: "Cancel", comment: "Nervos DAO screen: cancel")
    }

    static var deepRescanFailed: String {
        String(localized: "dao.deep_rescan_failed", defaultValue: "Deep rescan could not start. Try again when the light client is synced.", comment: "Nervos DAO screen: deep rescan failed")
    }

    static func deepRescanStarted(block: Int64) -> String {
        String(localized: "dao.deep_rescan_started", defaultValue: "Deep rescan started from block \(block). Keep Pocket Node open while it runs.", comment: "Nervos DAO screen: a deep rescan began. The argument is the block number it starts from")
    }

    // MARK: - Deposit sheet

    static var depositSheetTitle: String {
        String(localized: "dao.deposit_sheet_title", defaultValue: "Deposit to Nervos DAO", comment: "Nervos DAO screen: deposit sheet title")
    }
    static var amountLabel: String {
        String(localized: "dao.amount_label", defaultValue: "Amount (CKB)", comment: "Nervos DAO screen: amount label")
    }
    static var maxButton: String {
        String(localized: "dao.max_button", defaultValue: "MAX", comment: "Nervos DAO screen: max button")
    }
    static var continueButton: String {
        String(localized: "dao.continue_button", defaultValue: "Continue", comment: "Nervos DAO screen: continue button")
    }
    static var minimumDeposit: String {
        String(localized: "dao.minimum_deposit", defaultValue: "Minimum deposit is 102 CKB", comment: "Nervos DAO screen: minimum deposit")
    }
    static var exceedsBalance: String {
        String(localized: "dao.exceeds_balance", defaultValue: "Exceeds available balance", comment: "Nervos DAO screen: exceeds balance")
    }
    static var keepReserve: String {
        String(localized: "dao.keep_reserve", defaultValue: "Keep at least 62 CKB in your wallet for future fees", comment: "Nervos DAO screen: keep reserve")
    }
    static var estimatedRewards: String {
        String(localized: "dao.estimated_rewards", defaultValue: "Estimated rewards", comment: "Nervos DAO screen: estimated rewards")
    }
    static var rulesTitle: String {
        String(localized: "dao.rules_title", defaultValue: "Nervos DAO Rules", comment: "Nervos DAO screen: rules title")
    }
    /// Android's four rules, with its "~" spelled out.
    static var rules: [String] {
        [
            String(localized: "dao.rule_minimum", defaultValue: "Minimum deposit: 102 CKB", comment: "Nervos DAO rules list, item 1"),
            String(localized: "dao.rule_lock_period", defaultValue: "Lock period: 180 epochs (about 30 days)", comment: "Nervos DAO rules list, item 2"),
            String(localized: "dao.rule_withdraw_anytime", defaultValue: "You can withdraw anytime, but funds stay locked until the cycle ends", comment: "Nervos DAO rules list, item 3"),
            String(localized: "dao.rule_unlock_after_cycle", defaultValue: "Unlock becomes available after the full lock cycle completes", comment: "Nervos DAO rules list, item 4"),
        ]
    }

    static func estimatedReward(days: Int, amount: String) -> String {
        String(localized: "dao.estimated_reward", defaultValue: "\(days) days: about +\(amount) CKB", comment: "Deposit sheet: estimated reward for a period. The first argument is a number of days, the second the already formatted amount")
    }

    // MARK: - Review sheets

    static var depositReviewTitle: String {
        String(localized: "dao.deposit_review_title", defaultValue: "Review deposit", comment: "Nervos DAO screen: deposit review title")
    }
    static var depositReviewNote: String {
        String(localized: "dao.deposit_review_note", defaultValue: "Your CKB stays locked until you withdraw. Withdrawing takes two steps, and the second can only happen at the end of a 180-epoch cycle (about 30 days).", comment: "Nervos DAO screen: deposit review note")
    }
    static var withdrawReviewTitle: String {
        String(localized: "dao.withdraw_review_title", defaultValue: "Withdraw from DAO", comment: "Nervos DAO screen: withdraw review title")
    }
    static var withdrawReviewNote: String {
        String(localized: "dao.withdraw_review_note", defaultValue: "This is step one of two. Your CKB stays locked until the current 180-epoch cycle ends, then you can unlock it.", comment: "Nervos DAO screen: withdraw review note")
    }
    static var unlockReviewTitle: String {
        String(localized: "dao.unlock_review_title", defaultValue: "Unlock DAO deposit", comment: "Nervos DAO screen: unlock review title")
    }
    static var amountRow: String {
        String(localized: "dao.amount_row", defaultValue: "Amount", comment: "Nervos DAO screen: amount row")
    }
    static var depositRow: String {
        String(localized: "dao.deposit_row", defaultValue: "Deposit", comment: "Nervos DAO screen: deposit row")
    }
    static var earnedRow: String {
        String(localized: "dao.earned_row", defaultValue: "Earned so far", comment: "Nervos DAO screen: earned row")
    }
    static var compensationRow: String {
        String(localized: "dao.compensation_row", defaultValue: "Compensation", comment: "Nervos DAO screen: compensation row")
    }
    static var feeAboutRow: String {
        String(localized: "dao.fee_about_row", defaultValue: "Network fee (about)", comment: "Nervos DAO screen: fee about row")
    }
    static var feeRow: String {
        String(localized: "dao.fee_row", defaultValue: "Network fee", comment: "Nervos DAO screen: fee row")
    }
    static var totalAboutRow: String {
        String(localized: "dao.total_about_row", defaultValue: "Total (about)", comment: "Nervos DAO screen: total about row")
    }
    static var youReceiveRow: String {
        String(localized: "dao.you_receive_row", defaultValue: "You receive", comment: "Nervos DAO screen: you receive row")
    }

    // MARK: - Authentication

    static var depositAuthReason: String {
        String(localized: "dao.deposit_auth_reason", defaultValue: "Verify your identity to deposit into Nervos DAO", comment: "Nervos DAO screen: deposit auth reason")
    }
    static var withdrawAuthReason: String {
        String(localized: "dao.withdraw_auth_reason", defaultValue: "Verify your identity to withdraw from Nervos DAO", comment: "Nervos DAO screen: withdraw auth reason")
    }
    static var unlockAuthReason: String {
        String(localized: "dao.unlock_auth_reason", defaultValue: "Verify your identity to unlock your DAO deposit", comment: "Nervos DAO screen: unlock auth reason")
    }

    // MARK: - Refusals and failures

    static var busy: String {
        String(localized: "dao.busy", defaultValue: "Another Nervos DAO transaction is still being prepared.", comment: "Nervos DAO screen: busy")
    }
    static var noActiveWallet: String {
        String(localized: "dao.no_active_wallet", defaultValue: "No active wallet", comment: "Nervos DAO screen: no active wallet")
    }
    static var walletChanged: String {
        String(localized: "dao.wallet_changed", defaultValue: "The active wallet changed while you were confirming. Nothing was sent.", comment: "Nervos DAO screen: wallet changed")
    }
    static var walletChanging: String {
        String(localized: "dao.wallet_changing", defaultValue: "Switching wallets. Try again in a moment.", comment: "Nervos DAO screen: wallet changing")
    }
    static var conflictCheckFailed: String {
        String(localized: "dao.conflict_check_failed", defaultValue: "Could not check this deposit's status. Nothing was sent.", comment: "Nervos DAO screen: conflict check failed")
    }
    static var staleRow: String {
        String(localized: "dao.stale_row", defaultValue: "This deposit changed. Pull to refresh and try again.", comment: "Nervos DAO screen: stale row")
    }
    static var notLive: String {
        String(localized: "dao.not_live", defaultValue: "Deposits cannot be changed until the light client is ready. Nothing was sent.", comment: "Nervos DAO screen: not live")
    }
    static var keysUnreadable: String {
        String(localized: "dao.keys_unreadable", defaultValue: "Could not read this wallet's keys.", comment: "Nervos DAO screen: keys unreadable")
    }
    static var failureTitle: String {
        String(localized: "dao.failure_title", defaultValue: "Nervos DAO transaction not sent", comment: "Nervos DAO screen: failure title")
    }
    static var notInRecords: String {
        String(localized: "dao.not_in_records", defaultValue: "This deposit is no longer in your wallet's records. Pull to refresh.", comment: "Nervos DAO screen: not in records")
    }
    /// The deposit's own build refused the change after the dry run had
    /// passed (the wallet's cells changed in between). Distinct from
    /// ``depositChangeTooSmall``, which is said before any prompt.
    static var depositDust: String {
        String(localized: "dao.deposit_dust", defaultValue: "The deposit was not sent: by the time it was built, this amount would have left less than 61 CKB of change, which cannot be kept as its own cell. Enter a different amount or use MAX.", comment: "Nervos DAO screen: the deposit's build refused change under 61 CKB after the earlier check had passed; nothing was sent")
    }
    static var withdrawDust: String {
        String(localized: "dao.withdraw_dust", defaultValue: "Paying the network fee would leave less than 61 CKB of change. Add a little CKB to this wallet and try again.", comment: "Nervos DAO screen: withdraw dust")
    }
    static var notEnoughForDeposit: String {
        String(localized: "dao.not_enough_for_deposit", defaultValue: "Not enough CKB to cover this deposit and its network fee.", comment: "Nervos DAO screen: not enough for deposit")
    }
    /// The deposit dry run's dust refusal, said before any prompt.
    static var depositChangeTooSmall: String {
        String(localized: "dao.deposit_change_too_small", defaultValue: "This amount would leave change below 61 CKB. Enter a different amount or use MAX.", comment: "Nervos DAO screen: deposit change too small. The deposit dry run's dust refusal, said before any prompt.")
    }
    static var preparingDeposit: String {
        String(localized: "dao.preparing_deposit", defaultValue: "Preparing deposit...", comment: "Nervos DAO screen: preparing deposit")
    }
    /// The deposit dry run did not answer in time.
    static var lightClientNoAnswer: String {
        String(localized: "dao.light_client_no_answer", defaultValue: "The light client did not answer. Try again in a moment.", comment: "Nervos DAO screen: light client no answer. The deposit dry run did not answer in time.")
    }

    /// A refusal whose sentence names an amount: it is kept as the raw text and
    /// its operation, and worded when it is drawn, in the store's symbols at
    /// that moment (Android's `daoFailureMessage` returns a `UiMessage` resolved
    /// at render for the same reason). Nil for every refusal that names none.
    static func amountSource(for raw: String, op: Operation) -> DaoRefusalSource? {
        if gatewayRefusal(raw) != nil { return nil }
        let classified = classifySendError(raw: raw)
        let named = classified.key == SendErrorKey.feeShortfall
            || classified.key == SendErrorKey.insufficientBalance
        guard named, classified.namesAnAmount else { return nil }
        return DaoRefusalSource(raw: raw, op: op)
    }

    /// The deposit dry run's refusal, in words that say what to do.
    static func depositPreflightMessage(for raw: String, locale: AmountLocale = AmountLocale.companion.FALLBACK) -> String {
        if classifySendError(raw: raw).key == SendErrorKey.dustChange { return depositChangeTooSmall }
        return message(for: raw, op: .deposit, locale: locale)
    }

    /// A raw failure from the shared core, in words that say what to do.
    ///
    /// The gateway's own refusals are already written for the user and read
    /// as the same sentence from the catalog; a few builder errors get
    /// DAO-specific words; the rest go through the shared send mapping, so
    /// both screens say the same thing about the same rejection.
    ///
    /// An insufficient balance that names both figures, and a withdraw's fee
    /// shortfall, are written from the shannons with `locale`'s symbols, as
    /// Android's `daoFailureMessage` does; the fee shortfall says the figures
    /// are the fee, not what the transaction needs.
    static func message(for raw: String, op: Operation, locale: AmountLocale = AmountLocale.companion.FALLBACK) -> String {
        if let refusal = gatewayRefusal(raw) { return refusal }
        if raw.hasPrefix("Deposit not found") || raw.hasPrefix("Withdrawing cell not found") {
            return notInRecords
        }
        // Through the shared classifier, not a second English match. The
        // builder's text names the change in machine format ("49.99 CKB",
        // which reads as 4999 in es_ES); these sentences name no amount, and
        // the raw text is never shown on the DAO screen.
        let classified = classifySendError(raw: raw)
        if classified.key == SendErrorKey.dustChange {
            switch op {
            case .deposit: return depositDust
            case .withdraw, .unlock: return withdrawDust
            }
        }
        if classified.key == SendErrorKey.feeShortfall
            || (classified.key == SendErrorKey.insufficientBalance && classified.namesAnAmount) {
            return SendErrorCopy.message(for: classified, locale: locale)
        }
        if op == .deposit, classified.key == SendErrorKey.insufficientBalance {
            return notEnoughForDeposit
        }
        return SendErrorCopy.message(for: classified)
    }

    /// The shared gateway's refusals, written for the user in English by the
    /// Kotlin core, as catalog sentences. Nil for anything else.
    static func gatewayRefusal(_ raw: String) -> String? {
        let gateway = DaoGateway.companion
        if raw.hasPrefix(gateway.ALREADY_UNLOCKED_MESSAGE) {
            return String(localized: "dao.refusal.already_unlocked", defaultValue: "This deposit was already unlocked", comment: "Nervos DAO refusal: the deposit is already unlocked")
        }
        if raw.hasPrefix(gateway.ALREADY_UNLOCKING_MESSAGE) {
            // "... (tx 0x1234abcd...5678ef90)" when the gateway knows the unlock.
            let suffix = raw.dropFirst(gateway.ALREADY_UNLOCKING_MESSAGE.count)
            if suffix.hasPrefix(" (tx "), suffix.hasSuffix(")") {
                let tx = String(suffix.dropFirst(5).dropLast())
                return String(localized: "dao.refusal.already_unlocking_tx", defaultValue: "This deposit is already being unlocked (tx \(tx))", comment: "Nervos DAO refusal: an unlock is in flight. The argument is a shortened transaction hash")
            }
            return String(localized: "dao.refusal.already_unlocking", defaultValue: "This deposit is already being unlocked", comment: "Nervos DAO refusal: an unlock is in flight")
        }
        if raw.hasPrefix(gateway.ALREADY_WITHDRAWING_MESSAGE) {
            return String(localized: "dao.refusal.already_withdrawing", defaultValue: "This deposit is already being withdrawn", comment: "Nervos DAO refusal: a withdraw is in flight")
        }
        if raw.hasPrefix(gateway.AWAITING_INDEX_MESSAGE) {
            return String(localized: "dao.refusal.awaiting_index", defaultValue: "This deposit is still being re-read from the chain. Try again once sync catches up.", comment: "Nervos DAO refusal: the light client has not re-indexed the deposit")
        }
        if raw.hasPrefix(DaoConflict.companion.RESERVED_MESSAGE) {
            return String(localized: "dao.refusal.reserved", defaultValue: "A transaction for this deposit is already waiting to confirm.", comment: "Nervos DAO refusal: another transaction already spends this deposit")
        }
        if raw.hasPrefix("Minimum deposit is 102 CKB") { return minimumDeposit }
        if raw.hasPrefix("Deposit block hash unavailable. Please retry after sync.") {
            return String(localized: "dao.refusal.block_hash_unavailable", defaultValue: "Deposit block hash unavailable. Please retry after sync.", comment: "Nervos DAO refusal: the deposit's block is not known yet")
        }
        return nil
    }

    /// Every fixed string above, for the em-dash check.
    static var all: [String] {
        [
            title, homeEntry, activeTab, completedTab, depositButton, withdrawButton, unlockButton,
            confirming, availableBalance, totalLocked, emptyActiveTitle, emptyActiveBody, emptyActiveAction,
            emptyCompletedTitle, emptyCompletedBody, needsSyncMode, waitingForLightClient, readFailed,
            scanIncomplete, checkingWithNetwork, earlierTxNotConfirmed, outsideWindow, awaitingIndex, unlockTimeUnknown, readyToUnlock, deepRescanButton,
            deepRescanRunning, deepRescanTitle, deepRescanMessage, deepRescanConfirm, cancel,
            depositSheetTitle, amountLabel, maxButton, continueButton, minimumDeposit, exceedsBalance,
            keepReserve, estimatedRewards, rulesTitle, depositReviewTitle, depositReviewNote,
            withdrawReviewTitle, withdrawReviewNote, unlockReviewTitle, amountRow, depositRow, earnedRow,
            compensationRow, feeAboutRow, feeRow, totalAboutRow, youReceiveRow, depositAuthReason,
            withdrawAuthReason, unlockAuthReason, busy, noActiveWallet, walletChanged, walletChanging, conflictCheckFailed,
            staleRow, notLive, statusUnknown, keysUnreadable, failureTitle, notInRecords, depositDust, withdrawDust,
            notEnoughForDeposit, depositChangeTooSmall, preparingDeposit, lightClientNoAnswer, deepRescanFailed, apcLabel(2.5, locale: AmountLocale.companion.FALLBACK), apcInfoTitle, apcInfoBody, gotIt, outsideWindowBanner(count: 2), pendingDeposit(amount: "150"),
            unlockCountdown(hours: 76), deepRescanStarted(block: 1), estimatedReward(days: 30, amount: "1"),
        ] + rules
    }

    static var apcHint: String {
        String(localized: "dao.apc_hint", defaultValue: "Explains what this rate means", comment: "Accessibility hint of the APC label, which opens an explainer")
    }

    static var compensationCycle: String {
        String(localized: "dao.compensation_cycle", defaultValue: "Compensation cycle", comment: "Accessibility label of the deposit's lock cycle progress bar")
    }

    static var statusDepositing: String {
        String(localized: "dao.status.depositing", defaultValue: "Depositing", comment: "Deposit card status")
    }
    static var statusDeposited: String {
        String(localized: "dao.status.deposited", defaultValue: "Deposited", comment: "Deposit card status")
    }
    static var statusWithdrawing: String {
        String(localized: "dao.status.withdrawing", defaultValue: "Withdrawing", comment: "Deposit card status")
    }
    static var statusLocked: String {
        String(localized: "dao.status.locked", defaultValue: "Locked", comment: "Deposit card status: withdrawn, waiting for the cycle to end")
    }
    static var statusUnlockable: String {
        String(localized: "dao.status.unlockable", defaultValue: "Unlockable", comment: "Deposit card status")
    }
    static var statusUnlocking: String {
        String(localized: "dao.status.unlocking", defaultValue: "Unlocking", comment: "Deposit card status")
    }
    static var statusCompleted: String {
        String(localized: "dao.status.completed", defaultValue: "Completed", comment: "Deposit card status")
    }
    static var statusUnknownLabel: String {
        String(localized: "dao.status.unknown", defaultValue: "Unknown", comment: "Deposit card status")
    }

    static var tabsLabel: String {
        String(localized: "dao.tabs_label", defaultValue: "Deposits", comment: "Accessibility label of the Active and Completed picker")
    }
    static var networkTestnet: String {
        String(localized: "dao.network_testnet", defaultValue: "Testnet", comment: "Nervos DAO screen network badge")
    }
    static var networkMainnet: String {
        String(localized: "dao.network_mainnet", defaultValue: "Mainnet", comment: "Nervos DAO screen network badge")
    }
}

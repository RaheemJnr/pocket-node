import Foundation

/// Every word the Wallets screens show that is not a name or a number, in one
/// place so a test can pin the exact strings and the no-em-dash rule.
enum WalletsCopy {
    // MARK: Entry points

    static var settingsRowTitle: String {
        String(localized: "wallets.settings_row_title", defaultValue: "Wallets", comment: "Wallets screens: settings row title")
    }
    static var settingsRowSubtitle: String {
        String(localized: "wallets.settings_row_subtitle", defaultValue: "Manage wallets and accounts", comment: "Wallets screens: settings row subtitle")
    }
    static var screenTitle: String {
        String(localized: "wallets.screen_title", defaultValue: "Wallets", comment: "Wallets screens: screen title")
    }
    static var switcherTitle: String {
        String(localized: "wallets.switcher_title", defaultValue: "Switch wallet", comment: "Wallets screens: switcher title")
    }
    static var manage: String {
        String(localized: "wallets.manage", defaultValue: "Manage", comment: "Wallets screens: manage")
    }
    static var addWallet: String {
        String(localized: "wallets.add_wallet", defaultValue: "Add wallet", comment: "Wallets screens: add wallet")
    }
    static var activeBadge: String {
        String(localized: "wallets.active_badge", defaultValue: "Active", comment: "Wallets screens: active badge")
    }
    static var open: String {
        String(localized: "wallets.open", defaultValue: "Open", comment: "Wallets screens: open")
    }

    // MARK: Badges

    static var notBackedUp: String {
        String(localized: "wallets.not_backed_up", defaultValue: "Not backed up", comment: "Wallets screens: not backed up")
    }
    static var needsRestore: String {
        String(localized: "wallets.needs_restore", defaultValue: "Needs restore", comment: "Wallets screens: needs restore")
    }
    static var backUp: String {
        String(localized: "wallets.back_up", defaultValue: "Back up", comment: "Wallets screens: back up")
    }
    static var restore: String {
        String(localized: "wallets.restore", defaultValue: "Restore", comment: "Wallets screens: restore")
    }

    // MARK: Outcomes

    static var stale: String {
        String(localized: "wallets.stale", defaultValue: "The wallet list changed. Check it and try again.", comment: "Wallets screens: stale")
    }
    static var keysUnreadable: String {
        String(localized: "wallets.keys_unreadable", defaultValue: "Could not read that wallet's keys right now. Try again.", comment: "Wallets screens: keys unreadable")
    }
    static var listUnreadable: String {
        String(localized: "wallets.list_unreadable", defaultValue: "The wallet list could not be read.", comment: "Wallets screens: list unreadable")
    }
    static var addedNotOpened: String {
        String(localized: "wallets.added_not_opened", defaultValue: "Added. Open it from Wallets when the current action finishes.", comment: "Wallets screens: added not opened")
    }
    static var addedOpenFromWallets: String {
        String(localized: "wallets.added_open_from_wallets", defaultValue: "Added. Open it from Wallets.", comment: "Wallets screens: added open from wallets")
    }

    /// What to tell the user about a switch that did not happen. Nil for the
    /// outcomes that need no words: it worked, there was nothing to do, or a
    /// restore opened instead.
    static func switchMessage(for outcome: SwitchOutcome) -> String? {
        switch outcome {
        case .switched, .unchanged, .needsRestore: return nil
        case .busy(let reason): return reason.message
        case .stale: return stale
        case .refused: return keysUnreadable
        }
    }

    // MARK: Rename

    static var renameTitle: String {
        String(localized: "wallets.rename_title", defaultValue: "Name", comment: "Wallets screens: rename title")
    }
    static var renameSave: String {
        String(localized: "wallets.rename_save", defaultValue: "Save", comment: "Wallets screens: rename save")
    }
    static var renameInvalid: String {
        String(localized: "wallets.rename_invalid", defaultValue: "Enter a name between 1 and 40 characters.", comment: "Wallets screens: rename invalid")
    }
    static var renameDuplicate: String {
        String(localized: "wallets.rename_duplicate", defaultValue: "A wallet with this name already exists.", comment: "Wallets screens: rename duplicate")
    }
    static var renameRemoved: String {
        String(localized: "wallets.rename_removed", defaultValue: "That wallet was removed.", comment: "Wallets screens: rename removed")
    }
    static var renameFailed: String {
        String(localized: "wallets.rename_failed", defaultValue: "Could not save the name. Try again.", comment: "Wallets screens: rename failed")
    }

    static func renameMessage(for outcome: RenameOutcome) -> String? {
        switch outcome {
        case .renamed, .unchanged: return nil
        case .invalid: return renameInvalid
        case .duplicate: return renameDuplicate
        case .removed: return renameRemoved
        case .busy: return BusyReason.walletChange.message
        case .failed: return renameFailed
        }
    }

    // MARK: Detail

    static var detailsHeader: String {
        String(localized: "wallets.details_header", defaultValue: "Details", comment: "Wallets screens: details header")
    }
    static var backupHeader: String {
        String(localized: "wallets.backup_header", defaultValue: "Recovery phrase", comment: "Wallets screens: backup header")
    }
    static var accountsHeader: String {
        String(localized: "wallets.accounts_header", defaultValue: "Accounts", comment: "Wallets screens: accounts header")
    }
    static var sourceLabel: String {
        String(localized: "wallets.source_label", defaultValue: "Source", comment: "Wallets screens: source label")
    }
    static var derivationLabel: String {
        String(localized: "wallets.derivation_label", defaultValue: "Derivation path", comment: "Wallets screens: derivation label")
    }
    static var switchToWallet: String {
        String(localized: "wallets.switch_to_wallet", defaultValue: "Switch to this wallet", comment: "Wallets screens: switch to wallet")
    }
    static var backupRow: String {
        String(localized: "wallets.backup_row", defaultValue: "Back up recovery phrase", comment: "Wallets screens: backup row")
    }
    static var backedUp: String {
        String(localized: "wallets.backed_up", defaultValue: "Backed up", comment: "Wallets screens: backed up")
    }
    static var noPhraseKey: String {
        String(localized: "wallets.no_phrase_key", defaultValue: "This wallet was imported from a private key. It has no recovery phrase.", comment: "Wallets screens: no phrase key")
    }
    static var sourcePhrase: String {
        String(localized: "wallets.source_phrase", defaultValue: "Recovery phrase", comment: "Wallets screens: source phrase")
    }
    static var sourceKey: String {
        String(localized: "wallets.source_key", defaultValue: "Private key", comment: "Wallets screens: source key")
    }

    static func backedUpByParent(_ parentName: String) -> String {
        String(localized: "wallets.backed_up_by_parent", defaultValue: "Backed up by \(parentName)'s recovery phrase", comment: "Wallet detail, a sub-account's backup row. The argument is the parent wallet's name")
    }

    static var openParentBackup: String {
        String(localized: "wallets.open_parent_backup", defaultValue: "Open recovery phrase", comment: "Wallets screens: open parent backup")
    }
    static func sourceDerived(from parentName: String) -> String {
        String(localized: "wallets.source_derived", defaultValue: "Derived from \(parentName)'s recovery phrase", comment: "Wallet detail, a sub-account's source. The argument is the parent wallet's name")
    }

    static var sourceDerivedFromRemoved: String {
        String(localized: "wallets.source_derived_from_removed", defaultValue: "Derived from a removed wallet's recovery phrase", comment: "Wallets screens: source derived from removed")
    }
    static var orphanAccount: String {
        String(localized: "wallets.orphan_account", defaultValue: "Restore with the recovery phrase this account came from.", comment: "Wallets screens: orphan account")
    }

    // MARK: Found keys

    static var foundHeader: String {
        String(localized: "wallets.found_header", defaultValue: "Wallets found on this iPhone", comment: "Wallets screens: found header")
    }
    static var foundFooter: String {
        String(localized: "wallets.found_footer", defaultValue: "These wallets have keys on this iPhone but are not in your list. Bring one back to use it again.", comment: "Wallets screens: found footer")
    }
    static var foundRow: String {
        String(localized: "wallets.found_row", defaultValue: "Wallet found", comment: "Wallets screens: found row")
    }
    static var bringBack: String {
        String(localized: "wallets.bring_back", defaultValue: "Bring back", comment: "Wallets screens: bring back")
    }
    static var bringBackFailed: String {
        String(localized: "wallets.bring_back_failed", defaultValue: "Could not bring that wallet back. Try again.", comment: "Wallets screens: bring back failed")
    }
    static var bringBackLegacy: String {
        String(localized: "wallets.bring_back_legacy", defaultValue: "Not available yet: this iPhone still holds keys from an older version of Pocket Node.", comment: "Wallets screens: bring back legacy")
    }

    // MARK: Add

    static var addTitle: String {
        String(localized: "wallets.add_title", defaultValue: "Add wallet", comment: "Wallets screens: add title")
    }
    static var optionNewTitle: String {
        String(localized: "wallets.option_new_title", defaultValue: "New wallet", comment: "Wallets screens: option new title")
    }
    static var optionNewBody: String {
        String(localized: "wallets.option_new_body", defaultValue: "Create a new recovery phrase", comment: "Wallets screens: option new body")
    }
    static var optionPhraseTitle: String {
        String(localized: "wallets.option_phrase_title", defaultValue: "Import recovery phrase", comment: "Wallets screens: option phrase title")
    }
    static var optionPhraseBody: String {
        String(localized: "wallets.option_phrase_body", defaultValue: "Restore from a 12 or 24 word phrase", comment: "Wallets screens: option phrase body")
    }
    static var optionKeyTitle: String {
        String(localized: "wallets.option_key_title", defaultValue: "Import private key", comment: "Wallets screens: option key title")
    }
    static var optionKeyBody: String {
        String(localized: "wallets.option_key_body", defaultValue: "Import a raw private key (hex)", comment: "Wallets screens: option key body")
    }
    static var optionSubAccountTitle: String {
        String(localized: "wallets.option_sub_account_title", defaultValue: "Sub-account", comment: "Wallets screens: option sub account title")
    }
    static var optionSubAccountBody: String {
        String(localized: "wallets.option_sub_account_body", defaultValue: "Derive another account from a wallet you have", comment: "Wallets screens: option sub account body")
    }

    // MARK: Sub-accounts

    static var addAccount: String {
        String(localized: "wallets.add_account", defaultValue: "Add account", comment: "Wallets screens: add account")
    }
    static var subAccountTitle: String {
        String(localized: "wallets.sub_account_title", defaultValue: "Add account", comment: "Wallets screens: sub account title")
    }
    static var subAccountExplainer: String {
        String(localized: "wallets.sub_account_explainer", defaultValue: "A new account from a wallet's recovery phrase. It has its own address and balance, and needs no new backup. You will be asked to unlock.", comment: "Wallets screens: sub account explainer")
    }
    static var subAccountParent: String {
        String(localized: "wallets.sub_account_parent", defaultValue: "Wallet", comment: "Wallets screens: sub account parent")
    }
    static var subAccountName: String {
        String(localized: "wallets.sub_account_name", defaultValue: "Account name", comment: "Wallets screens: sub account name")
    }
    static var subAccountNamePlaceholder: String {
        String(localized: "wallets.sub_account_name_placeholder", defaultValue: "Optional", comment: "Wallets screens: sub account name placeholder")
    }
    static var subAccountNameHint: String {
        String(localized: "wallets.sub_account_name_hint", defaultValue: "Leave it empty for a name like \"Sub-account 1\".", comment: "Wallets screens: sub account name hint")
    }
    static var subAccountSubmit: String {
        String(localized: "wallets.sub_account_submit", defaultValue: "Add account", comment: "Wallets screens: sub account submit")
    }

    static func subAccountFrom(_ parentName: String) -> String {
        String(localized: "wallets.sub_account_from", defaultValue: "From \(parentName)", comment: "Wallet list, a sub-account's subtitle. The argument is the parent wallet's name")
    }

    // MARK: Discovery

    static func foundAccounts(count: Int, parent: String) -> String {
        String(localized: "wallets.found_accounts", defaultValue: "Found \(count) accounts with past activity in \(parent)", comment: "Account discovery prompt. The first argument is how many accounts, the second the wallet's name")
    }

    static var foundAccountsDetail: String {
        String(localized: "wallets.found_accounts_detail", defaultValue: "Restoring asks you to unlock once. The accounts are added without opening them.", comment: "Wallets screens: found accounts detail")
    }
    static var restoreAccounts: String {
        String(localized: "wallets.restore_accounts", defaultValue: "Restore", comment: "Wallets screens: restore accounts")
    }
    static var restoringAccounts: String {
        String(localized: "wallets.restoring_accounts", defaultValue: "Restoring...", comment: "Wallets screens: restoring accounts")
    }

    static func restoredAccounts(_ count: Int) -> String {
        String(localized: "wallets.restored_accounts", defaultValue: "Restored \(count) accounts. Open one from Wallets.", comment: "After restoring discovered accounts. The argument is how many were restored")
    }

    static var scanAccounts: String {
        String(localized: "wallets.scan_accounts", defaultValue: "Scan for accounts", comment: "Wallets screens: scan accounts")
    }
    static var scanAccountsFooter: String {
        String(localized: "wallets.scan_accounts_footer", defaultValue: "Look for accounts of this wallet that have past activity. You will be asked to unlock.", comment: "Wallets screens: scan accounts footer")
    }
    static var scanStarted: String {
        String(localized: "wallets.scan_started", defaultValue: "Scanning. Accounts with past activity will show up on the Wallets screen once this wallet has synced.", comment: "Wallets screens: scan started")
    }
    static var restoreAccountsFailed: String {
        String(localized: "wallets.restore_accounts_failed", defaultValue: "Could not restore the accounts. Try again.", comment: "Wallets screens: restore accounts failed")
    }
    static var scanAccountsFailed: String {
        String(localized: "wallets.scan_accounts_failed", defaultValue: "Could not scan for accounts. Try again.", comment: "Wallets screens: scan accounts failed")
    }

    /// What to tell the user about a restore or a scan. Nil for a dismissed prompt and for
    /// nothing to restore.
    @MainActor
    static func discoveryMessage(for outcome: DiscoveryOutcome, scanning: Bool) -> String? {
        switch outcome {
        case .restored(let count): return restoredAccounts(count)
        case .nothingToRestore, .cancelled: return nil
        case .scanned: return scanStarted
        case .busy: return BusyReason.walletChange.message
        case .failed(let error):
            return error.flatMap { OnboardingViewModel.message(for: $0) } ?? (scanning ? scanAccountsFailed : restoreAccountsFailed)
        }
    }

    // MARK: Remove

    static var removeEntry: String {
        String(localized: "wallets.remove_entry", defaultValue: "Remove this wallet", comment: "Wallets screens: remove entry")
    }
    static var removeConfirm: String {
        String(localized: "wallets.remove_confirm", defaultValue: "Remove wallet", comment: "Wallets screens: remove confirm")
    }
    static var removeCancel: String {
        String(localized: "wallets.remove_cancel", defaultValue: "Cancel", comment: "Wallets screens: remove cancel")
    }
    static var backUpFirst: String {
        String(localized: "wallets.back_up_first", defaultValue: "Back up first", comment: "Wallets screens: back up first")
    }
    static var removeBody: String {
        String(localized: "wallets.remove_body", defaultValue: "This deletes the wallet's keys from this iPhone. Your CKB stays on the blockchain, but the only way to get this wallet back is its recovery phrase, or its private key if you imported one.", comment: "Wallets screens: remove body")
    }
    static var removeNotBackedUp: String {
        String(localized: "wallets.remove_not_backed_up", defaultValue: "You have not backed up this wallet's recovery phrase. If you remove it now, it cannot be recovered and any CKB in it is lost.", comment: "Wallets screens: remove not backed up")
    }
    static var removeBlockedClose: String {
        String(localized: "wallets.remove_blocked_close", defaultValue: "Close", comment: "Wallets screens: remove blocked close")
    }

    static func removeTitle(_ name: String) -> String {
        String(localized: "wallets.remove_title", defaultValue: "Remove \u{201C}\(name)\u{201D} from this iPhone?", comment: "Remove wallet sheet title. The argument is the wallet's name, in quotation marks")
    }

    /// `network` is the English identifier ("testnet"); it is worded from the catalog.
    static func removeDao(ckb: String, network: String) -> String {
        let networkName = NetworkNames.title(network)
        return String(localized: "wallets.remove_dao", defaultValue: "This wallet has \(ckb) CKB in Nervos DAO on \(networkName). Removing the wallet does not withdraw it.", comment: "Remove wallet sheet warning. The first argument is the already formatted amount, the second Mainnet or Testnet")
    }

    static func removeOtherUnchecked(network: String) -> String {
        let networkName = NetworkNames.title(network)
        return String(localized: "wallets.remove_other_unchecked", defaultValue: "Pocket Node could not check this wallet's Nervos DAO deposits and unconfirmed transactions on \(networkName).", comment: "Remove wallet sheet warning: the records of the network the app is not running could not be read. The argument is Mainnet or Testnet")
    }

    static func removeConfirming(_ count: Int) -> String {
        String(localized: "wallets.remove_confirming", defaultValue: "\(count) transactions from this wallet are still confirming.", comment: "Remove wallet sheet warning. The argument is how many transactions are unconfirmed")
    }

    static func removeActive(next: String) -> String {
        String(localized: "wallets.remove_active", defaultValue: "Pocket Node will switch to \u{201C}\(next)\u{201D}.", comment: "Remove wallet sheet, removing the open wallet. The argument is the wallet that opens next, in quotation marks")
    }

    static var blockedLast: String {
        String(localized: "wallets.blocked_last", defaultValue: "This is the only wallet on this iPhone. To remove it, lock Pocket Node and use Forgot PIN to erase this iPhone's wallets.", comment: "Wallets screens: blocked last")
    }

    static func blockedSubAccounts(_ count: Int) -> String {
        String(localized: "wallets.blocked_sub_accounts", defaultValue: "Remove its \(count) accounts first. They come from this wallet's recovery phrase.", comment: "Remove wallet refused. The argument is how many sub-accounts the wallet still has")
    }

    static var blockedLegacy: String {
        String(localized: "wallets.blocked_legacy", defaultValue: "This wallet cannot be removed yet. This iPhone still holds keys from an older version of Pocket Node.", comment: "Wallets screens: blocked legacy")
    }
    static var blockedNoNext: String {
        String(localized: "wallets.blocked_no_next", defaultValue: "Restore another wallet first.", comment: "Wallets screens: blocked no next")
    }
    static var blockedReadOnly: String {
        String(localized: "wallets.blocked_read_only", defaultValue: "The wallet list cannot be changed right now.", comment: "Wallets screens: blocked read only")
    }
    static var removeFailed: String {
        String(localized: "wallets.remove_failed", defaultValue: "Could not remove the wallet. Try again.", comment: "Wallets screens: remove failed")
    }
    static var cleanupPending: String {
        String(localized: "wallets.cleanup_pending", defaultValue: "The wallet was removed. Some of its data will be cleared the next time you open Pocket Node.", comment: "Wallets screens: cleanup pending")
    }

    static func blockedMessage(for blocker: RemovalBlocker) -> String {
        switch blocker {
        case .lastWallet: return blockedLast
        case .hasSubAccounts(let count): return blockedSubAccounts(count)
        case .legacyKeysPresent: return blockedLegacy
        case .busy(let reason): return reason.message
        case .readOnlyList: return blockedReadOnly
        case .noUsableNext: return blockedNoNext
        }
    }

    /// What to tell the user about a removal that did not complete cleanly.
    /// Nil when it worked (or was cancelled, which is silent).
    static func removalMessage(for outcome: RemovalOutcome) -> String? {
        switch outcome {
        case .removed, .cancelled: return nil
        case .removedCleanupPending: return cleanupPending
        case .busy(let reason): return reason.message
        case .stale: return stale
        case .refused(let blocker): return blockedMessage(for: blocker)
        case .interrupted: return AuthCopy.interrupted
        case .verificationFailed: return AuthCopy.verificationFailed
        case .failed: return removeFailed
        }
    }

    // MARK: Restore in place

    static var restoreSheetClose: String {
        String(localized: "wallets.restore_sheet_close", defaultValue: "Close", comment: "Wallets screens: restore sheet close")
    }

    /// Every string above, for the copy guard.
    static var all: [String] {
        [
            settingsRowTitle, settingsRowSubtitle, screenTitle, switcherTitle, manage, addWallet, activeBadge, open,
            notBackedUp, needsRestore, backUp, restore, stale, keysUnreadable, listUnreadable, addedNotOpened, addedOpenFromWallets,
            renameTitle, renameSave, renameInvalid, renameDuplicate, renameRemoved, renameFailed,
            detailsHeader, backupHeader, accountsHeader, sourceLabel, derivationLabel,
            switchToWallet, backupRow, backedUp, noPhraseKey, sourcePhrase, sourceKey,
            backedUpByParent("Main"), openParentBackup, orphanAccount, sourceDerived(from: "Main"), sourceDerivedFromRemoved,
            foundHeader, foundFooter, foundRow, bringBack, bringBackFailed, bringBackLegacy,
            addTitle, optionNewTitle, optionNewBody, optionPhraseTitle, optionPhraseBody, optionKeyTitle, optionKeyBody,
            optionSubAccountTitle, optionSubAccountBody, addAccount, subAccountTitle, subAccountExplainer, subAccountParent,
            subAccountName, subAccountNamePlaceholder, subAccountNameHint, subAccountSubmit, subAccountFrom("Main"),
            restoreSheetClose,
            foundAccounts(count: 1, parent: "Main"), foundAccounts(count: 3, parent: "Main"), foundAccountsDetail,
            restoreAccounts, restoringAccounts, restoredAccounts(1), restoredAccounts(2),
            scanAccounts, scanAccountsFooter, scanStarted, restoreAccountsFailed, scanAccountsFailed,
            removeEntry, removeConfirm, removeCancel, backUpFirst, removeBody, removeNotBackedUp, removeBlockedClose,
            removeTitle("Main"), removeDao(ckb: "1", network: "testnet"), removeConfirming(2), removeActive(next: "Main"), removeConfirming(1), removeOtherUnchecked(network: "mainnet"), removeFailed,
            blockedLast, blockedSubAccounts(2), blockedLegacy, blockedNoNext, blockedReadOnly, cleanupPending,
        ]
    }
}

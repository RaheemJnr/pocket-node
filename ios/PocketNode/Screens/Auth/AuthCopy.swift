import Foundation

/// The strings both PIN surfaces show, in one place.
///
/// `LockView` gates the session and the challenge sheet in `RootView` gates a
/// single action, but the thing they report is identical: how many tries are
/// left, how long a lockout has to run, and what a permanent lock means. Kept
/// together so the two cannot drift, and so the precedence (permanent lock
/// first, then a store failure, then a timed lockout, then the count) is
/// decided once.
///
/// Copy follows the Android strings in `PinEntryScreen.kt` and
/// `res/values/strings.xml`.
enum AuthCopy {
    /// Shown whenever a send, reveal or unlock stopped without the user
    /// cancelling. Names no sensor: it also covers Touch ID, the PIN prompt and a
    /// Secure Enclave prompt on a PIN-only wallet.
    static var interrupted: String {
        String(localized: "auth.interrupted", defaultValue: "Authentication was interrupted. Try again.", comment: "A send, reveal or unlock stopped because Face ID, Touch ID or the PIN prompt was cancelled by the system or the app, not by the user. Neutral on purpose: the method may not be Face ID")
    }

    /// Shown when a system prompt appeared and then failed (the face was not
    /// recognised, biometrics locked out, an error after the UI). Not the
    /// system or app cancelling it, so not "interrupted".
    static var verificationFailed: String {
        String(localized: "auth.verification_failed", defaultValue: "Could not verify it is you. Try again.", comment: "A send, reveal or export stopped because the system prompt (Face ID, Touch ID or the device passcode) was shown and then failed, for example the face was not recognised. Not a cancel by the user or the system. Neutral on purpose: the method may not be Face ID")
    }

    static var permanentLockTitle: String {
        String(localized: "auth.permanent_lock_title", defaultValue: "Wallet locked", comment: "PIN and lock screen: permanent lock title")
    }

    static var permanentLockBody: String {
        String(localized: "auth.permanent_lock_body", defaultValue: "Too many incorrect PIN attempts. To regain access, erase this iPhone's wallets and restore them from their recovery phrases. Your funds are safe as long as you have your recovery phrases.", comment: "PIN and lock screen: permanent lock body")
    }

    static var permanentLockShort: String {
        String(localized: "auth.permanent_lock_short", defaultValue: "Too many attempts. Erase this iPhone's wallets and restore them from their recovery phrases to regain access.", comment: "PIN and lock screen: permanent lock short")
    }

    static var outOfAttempts: String {
        String(localized: "auth.out_of_attempts", defaultValue: "No attempts left right now. Wait for the timer, or erase this iPhone's wallets and restore them from their recovery phrases.", comment: "PIN and lock screen: out of attempts")
    }

    // MARK: - Forgot PIN

    /// The plain link under the pad.
    static var forgotPinLink: String {
        String(localized: "auth.forgot_pin_link", defaultValue: "Forgot PIN?", comment: "PIN and lock screen: forgot pin link. The plain link under the pad.")
    }

    /// The link once few attempts are left, and on the permanent lock.
    static var forgotPinProminent: String {
        String(localized: "auth.forgot_pin_prominent", defaultValue: "Forgot PIN? Erase and restore from recovery phrase", comment: "PIN and lock screen: forgot pin prominent. The link once few attempts are left, and on the permanent lock.")
    }

    static var forgotPinTitle: String {
        String(localized: "auth.forgot_pin_title", defaultValue: "Forgot your PIN?", comment: "PIN and lock screen: forgot pin title")
    }

    static var forgotPinBody: String {
        String(localized: "auth.forgot_pin_body", defaultValue: "Erasing removes every wallet on this iPhone, with its keys and its PIN. The only way to restore access afterwards is your recovery phrase, or the private key for a wallet imported from one.", comment: "PIN and lock screen: forgot pin body")
    }

    static var forgotPinWarning: String {
        String(localized: "auth.forgot_pin_warning", defaultValue: "A wallet whose recovery phrase you have not written down cannot be recovered after this.", comment: "PIN and lock screen: forgot pin warning")
    }

    static var forgotPinReassurance: String {
        String(localized: "auth.forgot_pin_reassurance", defaultValue: "Your CKB stays on the blockchain. Erasing removes the wallets, keys, PIN and transaction history stored on this iPhone.", comment: "PIN and lock screen: forgot pin reassurance")
    }

    static var forgotPinEraseButton: String {
        String(localized: "auth.forgot_pin_erase_button", defaultValue: "Erase all wallets and start over", comment: "PIN and lock screen: forgot pin erase button")
    }

    static var forgotPinCancel: String {
        String(localized: "auth.forgot_pin_cancel", defaultValue: "Cancel", comment: "PIN and lock screen: forgot pin cancel")
    }

    /// The system prompt's reason for the device owner check.
    static var forgotPinOwnerReason: String {
        String(localized: "auth.forgot_pin_owner_reason", defaultValue: "Confirm it is you before erasing every wallet on this iPhone", comment: "PIN and lock screen: forgot pin owner reason. The system prompt's reason for the device owner check.")
    }

    static var forgotPinOwnerFailed: String {
        String(localized: "auth.forgot_pin_owner_failed", defaultValue: "Could not confirm it is you. Nothing was removed.", comment: "PIN and lock screen: forgot pin owner failed")
    }

    static var forgotPinErasing: String {
        String(localized: "auth.forgot_pin_erasing", defaultValue: "Erasing…", comment: "PIN and lock screen: forgot pin erasing")
    }

    static var forgotPinConfirmErase: String {
        String(localized: "auth.forgot_pin_confirm_erase", defaultValue: "Erase", comment: "PIN and lock screen: forgot pin confirm erase")
    }

    static var forgotPinBusy: String {
        String(localized: "auth.forgot_pin_busy", defaultValue: "Erasing could not start. Nothing was removed. Try again.", comment: "PIN and lock screen: forgot pin busy")
    }

    static var forgotPinDeviceLocked: String {
        String(localized: "auth.forgot_pin_device_locked", defaultValue: "Unlock your iPhone and try again.", comment: "PIN and lock screen: forgot pin device locked")
    }

    static var forgotPinUnfinished: String {
        String(localized: "auth.forgot_pin_unfinished", defaultValue: "Erasing did not finish. Try again.", comment: "PIN and lock screen: forgot pin unfinished")
    }

    /// The confirmation's title when the count may fall short.
    static var forgotPinConfirmEveryWallet: String {
        String(localized: "auth.forgot_pin_confirm_every_wallet", defaultValue: "Erase every wallet on this iPhone?", comment: "PIN and lock screen: forgot pin confirm every wallet. The confirmation's title when the count may fall short.")
    }

    /// The confirmation's message when the count may fall short.
    static var forgotPinConfirmMaybeNotBackedUp: String {
        String(localized: "auth.forgot_pin_confirm_message_maybe_not_backed_up", defaultValue: "This cannot be undone. Some wallets may not be backed up.", comment: "Erase all wallets confirmation message, when the app could not count every wallet")
    }

    /// The confirmation's title for `summary`: how many when every wallet is
    /// known, otherwise every wallet on this iPhone. Never "0 wallets".
    static func forgotPinConfirmTitle(_ summary: LocalWalletReset.Summary) -> String {
        guard summary.isComplete, summary.walletCount > 0 else { return forgotPinConfirmEveryWallet }
        return forgotPinConfirmTitle(walletCount: summary.walletCount)
    }

    /// The confirmation's message for `summary`.
    static func forgotPinConfirmMessage(_ summary: LocalWalletReset.Summary) -> String {
        guard summary.isComplete, summary.walletCount > 0 else { return forgotPinConfirmMaybeNotBackedUp }
        return forgotPinConfirmMessage(walletCount: summary.walletCount, notBackedUp: summary.notBackedUp)
    }

    /// The confirmation's title: one wallet, or how many.
    static func forgotPinConfirmTitle(walletCount: Int) -> String {
        if walletCount == 1 {
            return String(localized: "auth.forgot_pin_confirm_title_one", defaultValue: "Erase this wallet?", comment: "Erase all wallets confirmation title when there is exactly one wallet on the phone")
        }
        return String(localized: "auth.forgot_pin_confirm_title_count", defaultValue: "Erase \(walletCount) wallets?", comment: "Erase all wallets confirmation title. The argument is the number of wallets (2 or more)")
    }

    /// The confirmation's message, with how many wallets were never backed up.
    static func forgotPinConfirmMessage(walletCount: Int, notBackedUp: Int) -> String {
        guard notBackedUp > 0 else {
            return String(localized: "auth.forgot_pin_confirm_message", defaultValue: "This cannot be undone.", comment: "Erase all wallets confirmation message when every wallet is backed up")
        }
        if walletCount == 1 {
            return String(localized: "auth.forgot_pin_confirm_message_one_not_backed_up", defaultValue: "This cannot be undone. This wallet has not been backed up.", comment: "Erase all wallets confirmation message: the only wallet was never backed up")
        }
        return String(localized: "auth.forgot_pin_confirm_message_some_not_backed_up", defaultValue: "This cannot be undone. \(notBackedUp) of them have not been backed up.", comment: "Erase all wallets confirmation message. The argument is how many of the wallets were never backed up")
    }

    static func forgotPinFailure(_ failure: LocalWalletReset.Failure) -> String {
        switch failure {
        case .busy: return forgotPinBusy
        case .deviceLocked: return forgotPinDeviceLocked
        case .keysRemain, .walletFileRemains, .pinRemains: return forgotPinUnfinished
        }
    }

    static func countdown(_ seconds: Int) -> String {
        String(localized: "auth.lockout_countdown", defaultValue: "Too many attempts. Try again in \(seconds)s", comment: "PIN lockout. The argument is the seconds left; the trailing s abbreviates seconds")
    }

    static func attemptsRemaining(_ count: Int) -> String {
        String(localized: "auth.attempts_remaining", defaultValue: "\(count) attempts remaining", comment: "Under the PIN pad. The argument is how many PIN attempts are left")
    }

    static func wrongPin(_ remaining: Int) -> String {
        String(localized: "auth.wrong_pin", defaultValue: "Wrong PIN. \(remaining) attempts remaining.", comment: "After a wrong PIN. The argument is how many PIN attempts are left")
    }

    // MARK: - PIN pad and setup

    static var enterPin: String {
        String(localized: "auth.enter_pin", defaultValue: "Enter PIN", comment: "PIN pad title on the lock screen and the PIN challenge")
    }
    static var createPin: String {
        String(localized: "auth.create_pin", defaultValue: "Create PIN", comment: "PIN setup title, first entry")
    }
    static var confirmPin: String {
        String(localized: "auth.confirm_pin", defaultValue: "Confirm PIN", comment: "PIN setup title, second entry")
    }
    static var choosePin: String {
        String(localized: "auth.choose_pin", defaultValue: "Choose a 6-digit PIN", comment: "PIN setup subtitle, first entry")
    }
    static var reenterPin: String {
        String(localized: "auth.reenter_pin", defaultValue: "Re-enter your PIN", comment: "PIN setup subtitle, second entry")
    }
    static var pinFootnote: String {
        String(localized: "auth.pin_footnote", defaultValue: "A 6-digit PIN that only you know.", comment: "PIN setup footnote")
    }
    static var pinsDoNotMatch: String {
        String(localized: "auth.pins_do_not_match", defaultValue: "PINs don't match. Try again.", comment: "PIN setup: the two entries differ")
    }
    static var pinSaveFailed: String {
        String(localized: "auth.pin_save_failed", defaultValue: "Could not save your PIN. Try again.", comment: "PIN setup: the PIN could not be stored")
    }
    static var pinAlreadySet: String {
        String(localized: "auth.pin_already_set", defaultValue: "Could not check your PIN. Close the app, open it again and unlock if asked.", comment: "PIN setup refused: the PIN store could not be read")
    }
    static func biometricOfferTitle(_ sensor: String) -> String {
        String(localized: "auth.biometric_offer_title", defaultValue: "Unlock with \(sensor)?", comment: "PIN setup, biometric offer title. The argument is Face ID, Touch ID or Biometrics")
    }
    static func biometricOfferBody(_ sensor: String) -> String {
        String(localized: "auth.biometric_offer_body", defaultValue: "Your PIN still works, and it is what you will use if \(sensor) fails.", comment: "PIN setup, biometric offer body. The argument is Face ID, Touch ID or Biometrics")
    }
    static func biometricTurnOn(_ sensor: String) -> String {
        String(localized: "auth.biometric_turn_on", defaultValue: "Turn on \(sensor)", comment: "PIN setup, biometric offer button. The argument is Face ID, Touch ID or Biometrics")
    }
    // MARK: - Change PIN

    static var changePinTitle: String {
        String(localized: "auth.change_pin_title", defaultValue: "Change PIN", comment: "Change PIN screen title and the Settings row that opens it")
    }
    static var enterCurrentPin: String {
        String(localized: "auth.change_pin_enter_current", defaultValue: "Enter current PIN", comment: "Change PIN, first step title")
    }
    static var chooseNewPin: String {
        String(localized: "auth.change_pin_choose_new", defaultValue: "Choose new PIN", comment: "Change PIN, second step title")
    }
    static var confirmNewPin: String {
        String(localized: "auth.change_pin_confirm_new", defaultValue: "Confirm new PIN", comment: "Change PIN, third step title")
    }
    static var pinChangedTitle: String {
        String(localized: "auth.change_pin_done_title", defaultValue: "PIN changed", comment: "Change PIN: success title")
    }
    static var pinChangedBody: String {
        String(localized: "auth.change_pin_done_body", defaultValue: "Use your new PIN the next time Pocket Node asks for it.", comment: "Change PIN: success body")
    }
    static var pinChangeNotSaved: String {
        String(localized: "auth.change_pin_not_saved", defaultValue: "Your PIN could not be changed. Your previous PIN is still in use. Try again.", comment: "Change PIN: the new PIN was not stored and the old one still works")
    }
    /// Shown on the lock screen after a change whose result could not be read back.
    static var pinChangeUncertain: String {
        String(localized: "auth.change_pin_uncertain", defaultValue: "Your PIN may not have changed. Unlock with your old or new PIN.", comment: "Lock screen: a PIN change could not be confirmed, so either PIN may be the one that works")
    }
    static var pinChangedWhileLocked: String {
        String(localized: "auth.change_pin_landed_locked", defaultValue: "Your PIN was changed. Unlock with your new PIN.", comment: "Lock screen: the PIN change finished after the app locked")
    }
    static var pinChangeInterrupted: String {
        String(localized: "auth.change_pin_interrupted", defaultValue: "Change interrupted. Unlock and start again.", comment: "Change PIN: the app locked part way through, so nothing was changed")
    }
    static var pinChangeSameAsCurrent: String {
        String(localized: "auth.change_pin_same", defaultValue: "Choose a PIN different from your current one.", comment: "Change PIN: the new PIN equals the current one")
    }
    static func currentPinWrong(_ remaining: Int) -> String {
        String(localized: "auth.change_pin_current_wrong", defaultValue: "Current PIN could not be verified. \(remaining) attempts remaining.", comment: "Change PIN: the current PIN was wrong. The argument is how many PIN attempts are left")
    }

    static var locked: String {
        String(localized: "auth.locked", defaultValue: "Locked", comment: "Lock screen: accessibility label of the lock icon")
    }
    static var walletLocked: String {
        String(localized: "auth.wallet_locked", defaultValue: "Wallet is locked", comment: "Lock screen subtitle")
    }
    static func digitsEntered(_ count: Int, of length: Int) -> String {
        String(localized: "auth.digits_entered", defaultValue: "\(count) of \(length) digits entered", comment: "PIN pad accessibility label. The arguments are how many digits are typed and how many the PIN has")
    }
    static var verifying: String {
        String(localized: "auth.verifying", defaultValue: "Verifying...", comment: "PIN pad while the PIN is checked")
    }
    static var deleteDigit: String {
        String(localized: "auth.delete_digit", defaultValue: "Delete", comment: "PIN pad: accessibility label of the delete key")
    }

    /// What to show after a PIN entry that did not unlock.
    ///
    /// A store failure outranks the attempt count because in that case nothing
    /// was checked and no attempt was spent, so "wrong PIN, 4 remaining" would
    /// be a lie. The permanent lock outranks everything, including a timed
    /// lockout that happens to still be running, because waiting will not help.
    @MainActor
    static func pinFailure(auth: AuthService) -> String {
        if auth.pin.isPermanentlyLocked { return permanentLockShort }
        if let storeMessage = auth.storeMessage { return storeMessage }
        if auth.pin.isLockedOut { return countdown(auth.pin.lockoutRemainingSeconds) }
        let remaining = auth.pin.remainingAttempts
        return remaining == 0 ? outOfAttempts : wrongPin(remaining)
    }
}

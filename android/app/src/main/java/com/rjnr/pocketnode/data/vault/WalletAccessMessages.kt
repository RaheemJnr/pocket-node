package com.rjnr.pocketnode.data.vault

import androidx.annotation.StringRes
import com.rjnr.pocketnode.R

/** The only place a wallet access cause becomes text. */
@StringRes fun WalletAccessCause.messageRes(): Int = when (this) {
    WalletAccessCause.WRONG_PASSPHRASE -> R.string.wallet_access_wrong_passphrase
    WalletAccessCause.WRONG_APP_PIN -> R.string.wallet_access_wrong_app_pin
    WalletAccessCause.DEVICE_KEY_LOST -> R.string.wallet_access_device_key_lost
    WalletAccessCause.NO_WAY_IN -> R.string.wallet_access_no_way_in
    WalletAccessCause.NO_USABLE_SCREEN_LOCK -> R.string.wallet_access_no_usable_screen_lock
    WalletAccessCause.FINGERPRINT_NEEDED -> R.string.wallet_access_fingerprint_needed
    WalletAccessCause.DEVICE_AUTH_TEMPORARILY_UNAVAILABLE -> R.string.wallet_access_try_again
    WalletAccessCause.RECORD_DAMAGED -> R.string.wallet_access_record_damaged
    WalletAccessCause.WALLET_MISMATCH -> R.string.wallet_access_wallet_mismatch
    WalletAccessCause.WALLET_CHANGED -> R.string.wallet_access_wallet_changed
    WalletAccessCause.NEEDS_ANOTHER_ROUTE -> R.string.wallet_access_needs_another_route
}

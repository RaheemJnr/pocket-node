package com.rjnr.pocketnode.data.vault

/** Why a wallet could not be unlocked. Closed set: each maps to exactly one message. */
enum class WalletAccessCause {
    /** The passphrase did not open the lock. */
    WRONG_PASSPHRASE,
    /** A pre-1.8.6 wallet asked for the app PIN, or an old backup asked for its PIN, and it was refused. */
    WRONG_APP_PIN,
    /** The phone-held key is gone or permanently invalid; the wallet has another way in. */
    DEVICE_KEY_LOST,
    /** Nothing on this phone can open the wallet: only recovery words or the private key remain. */
    NO_WAY_IN,
    /** The phone cannot hold a key right now, and this wallet never depended on one. */
    NO_USABLE_SCREEN_LOCK,
    /** Android 10 and older: the key exists but no fingerprint is enrolled or the app's biometric setting is off. */
    FINGERPRINT_NEEDED,
    /** Lockout or a transient error; trying again can work. */
    DEVICE_AUTH_TEMPORARILY_UNAVAILABLE,
    /** The stored record does not decode or verify. */
    RECORD_DAMAGED,
    /** Entered words or key do not match this wallet. */
    WALLET_MISMATCH,
    /** The wallet changed while the operation ran; trying again is safe. */
    WALLET_CHANGED,
    /** This route cannot unlock the wallet; a different recovery route must be chosen deliberately. */
    NEEDS_ANOTHER_ROUTE,
}

/** Pure mapping from the vault's failure kinds. The flags describe the locks on the record being opened. */
fun walletAccessCause(kind: VaultFailureKind, hasPassphraseLock: Boolean, hasDeviceLock: Boolean): WalletAccessCause = when (kind) {
    VaultFailureKind.CREDENTIAL_OR_WRAP_INTEGRITY -> WalletAccessCause.WRONG_PASSPHRASE
    VaultFailureKind.MISSING_DEVICE_KEY, VaultFailureKind.INVALIDATED_DEVICE_KEY ->
        if (hasPassphraseLock) WalletAccessCause.DEVICE_KEY_LOST else WalletAccessCause.NO_WAY_IN
    // Removing the screen lock destroys the phone-held key, so on a record that had one this is a lost key.
    VaultFailureKind.NO_DEVICE_LOCK -> when {
        hasDeviceLock && hasPassphraseLock -> WalletAccessCause.DEVICE_KEY_LOST
        hasDeviceLock -> WalletAccessCause.NO_WAY_IN
        else -> WalletAccessCause.NO_USABLE_SCREEN_LOCK
    }
    VaultFailureKind.UNSUPPORTED_DEVICE_AUTH -> WalletAccessCause.FINGERPRINT_NEEDED
    VaultFailureKind.NO_DEVICE_WRAP -> WalletAccessCause.NEEDS_ANOTHER_ROUTE
    VaultFailureKind.PAYLOAD_INTEGRITY, VaultFailureKind.MALFORMED_OR_UNSUPPORTED, VaultFailureKind.VERIFICATION_FAILED ->
        WalletAccessCause.RECORD_DAMAGED
    VaultFailureKind.TEMPORARY_DEVICE_FAILURE, VaultFailureKind.UNKNOWN -> WalletAccessCause.DEVICE_AUTH_TEMPORARILY_UNAVAILABLE
}

package com.rjnr.pocketnode.data.auth

/** One line of the security checklist. */
enum class SecurityCheck {
    /** An app PIN (or, on Android, biometric unlock) protects opening the app. */
    APP_PIN,

    /** The active wallet's recovery phrase has been written down. */
    RECOVERY_PHRASE,
}

data class SecurityCheckItem(val check: SecurityCheck, val complete: Boolean)

/**
 * The security checklist screen's rules, shared so both apps agree on what "secure" means.
 *
 * A raw-key wallet has no recovery phrase to back up, so its list has only [SecurityCheck.APP_PIN];
 * a mnemonic wallet also has [SecurityCheck.RECOVERY_PHRASE]. [mnemonicBackedUp] is ignored for a
 * raw-key wallet.
 *
 * Inputs are about the active wallet only (Android parity; see [SecurityBannerKind] for the Home
 * banner, which takes its backup input already resolved by the caller).
 */
data class SecurityChecklist(
    val pinPresent: Boolean,
    val isMnemonicWallet: Boolean,
    val mnemonicBackedUp: Boolean,
) {
    /** In display order. */
    val items: List<SecurityCheckItem> = buildList {
        add(SecurityCheckItem(SecurityCheck.APP_PIN, pinPresent))
        if (isMnemonicWallet) add(SecurityCheckItem(SecurityCheck.RECOVERY_PHRASE, mnemonicBackedUp))
    }

    val totalCount: Int get() = items.size
    val completedCount: Int get() = items.count { it.complete }
    val allComplete: Boolean get() = completedCount == totalCount
}

/**
 * What the Home security banner says, and whether it shows at all.
 *
 * [backupDone] is the caller's answer to "is there nothing left to back up for the active wallet":
 * Android counts a sub-account as backed up because its parent holds the phrase.
 */
enum class SecurityBannerKind {
    /** Everything is done: no banner. */
    NONE,

    /** Neither a PIN nor a backup: "secure your wallet". */
    SECURE_WALLET,

    /** Backed up, no PIN. */
    SET_UP_PIN,

    /** PIN set, not backed up. */
    BACK_UP_PHRASE;

    val isVisible: Boolean get() = this != NONE

    companion object {
        fun of(pinPresent: Boolean, backupDone: Boolean): SecurityBannerKind = when {
            !pinPresent && !backupDone -> SECURE_WALLET
            !pinPresent -> SET_UP_PIN
            !backupDone -> BACK_UP_PHRASE
            else -> NONE
        }
    }
}

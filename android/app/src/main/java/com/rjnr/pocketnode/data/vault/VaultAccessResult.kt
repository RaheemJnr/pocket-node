package com.rjnr.pocketnode.data.vault

import com.rjnr.pocketnode.data.crypto.KeyMaterial

sealed interface VaultAccessResult {
    /**
     * [cleanupPending] is true when the verified passphrase envelope is usable but retiring the old legacy copies
     * still needs proof. The key is released anyway; the pending flag stays set so Recovery can finish it later.
     */
    class Success(val material: KeyMaterial, val backupWitness: com.rjnr.pocketnode.data.wallet.WalletBackupWitness? = null,
        val cleanupPending: Boolean = false) : VaultAccessResult {
        override fun toString() = "VaultAccessResult.Success([redacted])"
    }
    data object Cancelled : VaultAccessResult
    data class Unavailable(val cause: WalletAccessCause, val kind: VaultFailureKind = VaultFailureKind.UNKNOWN) : VaultAccessResult
    data object NoVault : VaultAccessResult
    /**
     * The operation's whole purpose was retiring legacy copies and that part did not finish. It is only returned
     * after the passphrase envelope was committed, read back and verified, so the wallet works; the legacy copies
     * are kept and the vault row stays cleanup pending.
     */
    data object CleanupRequired : VaultAccessResult
}

sealed interface VaultMaintenanceResult {
    data class Completed(val completedWalletIds: Set<String>, val unrecoveredWalletIds: Set<String>) : VaultMaintenanceResult
    data object Cancelled : VaultMaintenanceResult
    data class Unavailable(val reason: String, val cause: VaultMaintenanceFailure = VaultMaintenanceFailure.GENERIC) : VaultMaintenanceResult
    /** Forgotten-passphrase reset needs a wallet with a device wrap and a usable screen lock; none is available. */
    data object NoDeviceReset : VaultMaintenanceResult
}

/** Lets the settings screen explain a failed passphrase operation without guessing. */
enum class VaultMaintenanceFailure { GENERIC, WRONG_PASSPHRASE, UNRECOVERED_WALLETS }

/** Explicit UI choice; cancellation never changes the selected route. */
enum class VaultReadPreference { DEFAULT, PASSPHRASE, BIOMETRIC_ONLY, CREDENTIAL_ONLY }

/** No category proves a lost seed. Recovery must still offer independent credentials and preserve sources. */
enum class VaultFailureKind {
    UNKNOWN, MISSING_DEVICE_KEY, INVALIDATED_DEVICE_KEY, NO_DEVICE_WRAP, NO_DEVICE_LOCK,
    UNSUPPORTED_DEVICE_AUTH, TEMPORARY_DEVICE_FAILURE, CREDENTIAL_OR_WRAP_INTEGRITY,
    PAYLOAD_INTEGRITY, MALFORMED_OR_UNSUPPORTED, VERIFICATION_FAILED,
}

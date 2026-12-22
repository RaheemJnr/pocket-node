package com.rjnr.pocketnode.data.vault

import org.junit.Assert.assertEquals
import org.junit.Test

class WalletAccessCauseTest {
    private fun cause(kind: VaultFailureKind, passphrase: Boolean = true, device: Boolean = true) =
        walletAccessCause(kind, hasPassphraseLock = passphrase, hasDeviceLock = device)

    @Test fun `a credential failure is a wrong passphrase`() =
        assertEquals(WalletAccessCause.WRONG_PASSPHRASE, cause(VaultFailureKind.CREDENTIAL_OR_WRAP_INTEGRITY))

    @Test fun `a destroyed phone key with a passphrase behind it is DEVICE_KEY_LOST`() {
        for (kind in listOf(VaultFailureKind.MISSING_DEVICE_KEY, VaultFailureKind.INVALIDATED_DEVICE_KEY, VaultFailureKind.NO_DEVICE_LOCK))
            assertEquals(WalletAccessCause.DEVICE_KEY_LOST, cause(kind, passphrase = true, device = true))
    }

    @Test fun `a destroyed phone key with nothing behind it is NO_WAY_IN`() {
        for (kind in listOf(VaultFailureKind.MISSING_DEVICE_KEY, VaultFailureKind.INVALIDATED_DEVICE_KEY, VaultFailureKind.NO_DEVICE_LOCK))
            assertEquals(WalletAccessCause.NO_WAY_IN, cause(kind, passphrase = false, device = true))
    }

    @Test fun `no screen lock on a wallet that never had a phone key is NO_USABLE_SCREEN_LOCK`() =
        assertEquals(WalletAccessCause.NO_USABLE_SCREEN_LOCK, cause(VaultFailureKind.NO_DEVICE_LOCK, passphrase = true, device = false))

    @Test fun `an unsupported prompt with the key still present asks for a fingerprint`() =
        assertEquals(WalletAccessCause.FINGERPRINT_NEEDED, cause(VaultFailureKind.UNSUPPORTED_DEVICE_AUTH))

    @Test fun `a route that needs a phone key the wallet does not have is NEEDS_ANOTHER_ROUTE`() =
        assertEquals(WalletAccessCause.NEEDS_ANOTHER_ROUTE, cause(VaultFailureKind.NO_DEVICE_WRAP, device = false))

    @Test fun `integrity and format failures are RECORD_DAMAGED`() {
        for (kind in listOf(VaultFailureKind.PAYLOAD_INTEGRITY, VaultFailureKind.MALFORMED_OR_UNSUPPORTED, VaultFailureKind.VERIFICATION_FAILED))
            assertEquals(WalletAccessCause.RECORD_DAMAGED, cause(kind))
    }

    @Test fun `temporary and unknown failures are temporary`() {
        for (kind in listOf(VaultFailureKind.TEMPORARY_DEVICE_FAILURE, VaultFailureKind.UNKNOWN))
            assertEquals(WalletAccessCause.DEVICE_AUTH_TEMPORARILY_UNAVAILABLE, cause(kind))
    }

    @Test fun `every kind maps for every lock combination`() {
        for (kind in VaultFailureKind.entries) for (p in listOf(true, false)) for (d in listOf(true, false))
            walletAccessCause(kind, p, d) // must not throw
    }
}

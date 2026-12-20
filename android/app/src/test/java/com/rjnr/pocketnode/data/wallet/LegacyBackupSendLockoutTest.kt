package com.rjnr.pocketnode.data.wallet

import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.crypto.WalletKeyBundle
import com.rjnr.pocketnode.data.crypto.writeBackup
import com.rjnr.pocketnode.data.vault.DeviceKeyWrap
import com.rjnr.pocketnode.data.vault.DeviceVaultResult
import com.rjnr.pocketnode.data.vault.LegacyBackupRecovery
import com.rjnr.pocketnode.data.vault.VaultAccessResult
import com.rjnr.pocketnode.data.vault.VaultDeviceAuthentication
import com.rjnr.pocketnode.data.vault.VaultDevicePromptMode
import com.rjnr.pocketnode.data.vault.WalletEnvelope
import com.rjnr.pocketnode.data.vault.WalletSecretValidator
import io.mockk.coEvery
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A wallet that came through the pre-1.8.6 upgrade route (V1 or V2 key row plus an old app-PIN backup file) must be
 * able to send once its wallet passphrase is saved and verified. A legacy cleanup that still lacks proof stays
 * pending, and the retained legacy copies are never deleted without that proof.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LegacyBackupSendLockoutTest {
    private val oldPin = "111111"

    /** A phone with a screen lock: wraps are kept in memory and unwrap returns them. */
    private class DeviceLock : VaultDeviceAuthentication {
        val keys = mutableMapOf<String, ByteArray>()
        var unwraps = 0
        override fun unavailableReason(): String? = null
        override suspend fun wrap(activity: FragmentActivity, envelope: WalletEnvelope, dataKey: ByteArray, mode: VaultDevicePromptMode): DeviceVaultResult<DeviceKeyWrap> {
            keys[envelope.walletId] = dataKey.copyOf()
            return DeviceVaultResult.Success(DeviceKeyWrap("test-" + envelope.walletId, ByteArray(48), ByteArray(12)))
        }
        override suspend fun unwrap(activity: FragmentActivity, envelope: WalletEnvelope, title: String, subtitle: String, mode: VaultDevicePromptMode): DeviceVaultResult<ByteArray> {
            unwraps++
            return keys[envelope.walletId]?.let { DeviceVaultResult.Success(it.copyOf()) } ?: DeviceVaultResult.Unavailable("missing-key")
        }
    }

    private suspend fun legacyV1WithPinBackup(f: WalletVaultIntegrationFixture) {
        f.wallet()
        f.legacy.migrateWallet("a", f.material.privateKey, null, "raw_key", false)
        f.backup.writeBackup("a", f.material, oldPin.toCharArray())
    }

    private suspend fun legacyV2WithPinBackup(f: WalletVaultIntegrationFixture) {
        f.wallet()
        f.v2.writeNewV2Row("a", WalletKeyBundle(f.material.privateKey, null), f.encryption.newEncryptCipherV2(), "raw_key", false).getOrThrow()
        f.backup.writeBackup("a", f.material, oldPin.toCharArray())
        coEvery { f.auth.authenticateForCipher(any(), any(), any(), any(), any(), any()) } coAnswers {
            AuthManager.CipherAuthResult.Success(secondArg())
        }
    }

    private suspend fun assertKey(f: WalletVaultIntegrationFixture, label: String) {
        val result = f.reader.readPrivateKey(f.activity, "a", "Authenticate to Send", "Verify")
        assertTrue("$label: expected the key, was $result", result is WalletKeyReader.Result.Success)
        val key = (result as WalletKeyReader.Result.Success).privateKey
        try { assertEquals(f.material.privateKey, key.joinToString("") { "%02x".format(it) }) } finally { key.fill(0) }
    }

    private suspend fun assertLegacyCopiesKept(f: WalletVaultIntegrationFixture) {
        assertEquals("cleanup stays pending for Recovery", listOf("a"), f.db.walletVaultDao().pendingCleanup())
        assertNotNull("legacy row is kept", f.db.walletVaultDao().legacy("a"))
        assertTrue("old backup file is kept", f.backup.hasBackup("a"))
    }

    @Test fun `V1 upgrade wallet sends after the passphrase is saved and again with the same passphrase`() = walletOperationTest {
        WalletVaultIntegrationFixture().use { f ->
            legacyV1WithPinBackup(f)
            f.phrase(); assertKey(f, "first send")
            assertEquals(3, f.db.keyMaterialDao().getByWalletId("a")!!.kdfVersion)
            assertLegacyCopiesKept(f)
            f.phrase(); assertKey(f, "second send")
            assertLegacyCopiesKept(f)
            f.phrase("not the wallet passphrase")
            assertTrue(f.reader.readPrivateKey(f.activity, "a", "Send", "Verify") !is WalletKeyReader.Result.Success)
        }
    }

    @Test fun `V2 upgrade wallet sends after the passphrase is saved and again with the same passphrase`() = walletOperationTest {
        WalletVaultIntegrationFixture().use { f ->
            legacyV2WithPinBackup(f)
            f.phrase(); assertKey(f, "first send")
            assertEquals(3, f.db.keyMaterialDao().getByWalletId("a")!!.kdfVersion)
            assertLegacyCopiesKept(f)
            f.phrase(); assertKey(f, "second send")
            assertLegacyCopiesKept(f)
        }
    }

    @Test fun `phone with a screen lock gets its device wrap even while cleanup is pending`() = walletOperationTest {
        val lock = DeviceLock()
        WalletVaultIntegrationFixture(deviceOverride = lock).use { f ->
            legacyV1WithPinBackup(f)
            f.phrase(); f.choices += true // set the passphrase, then "Use device authentication"
            assertKey(f, "first send")
            assertNotNull("device wrap is stored", f.store.get("a")!!.deviceWrap)
            assertLegacyCopiesKept(f)
            // Next send unlocks with the screen lock, no passphrase prompt.
            assertKey(f, "second send by device")
            assertEquals(1, lock.unwraps)
            assertLegacyCopiesKept(f)
        }
    }

    @Test fun `recovery phrase or private key in place returns the key and keeps cleanup pending`() = walletOperationTest {
        WalletVaultIntegrationFixture().use { f ->
            legacyV1WithPinBackup(f)
            f.phrase(); assertKey(f, "first send")
            f.choices += false; f.phrase() // "Use current passphrase"
            val result = f.coordinator.recoverExisting(f.activity, "a", f.material)
            assertTrue("was $result", result is VaultAccessResult.Success)
            assertTrue((result as VaultAccessResult.Success).cleanupPending)
            assertLegacyCopiesKept(f)
        }
    }

    @Test fun `only the exact old backup PIN retires the old copies`() = walletOperationTest {
        WalletVaultIntegrationFixture().use { f ->
            legacyV1WithPinBackup(f)
            f.phrase(); assertKey(f, "first send")
            val resolver = LegacyBackupRecovery(f.db, f.backup, f.coordinator, f.prompt,
                WalletSecretValidator(MnemonicManager()), f.keyManager, f.reader, f.legacy)

            f.phrase("222222") // the current app PIN, not the old backup PIN
            assertTrue(resolver.recover(f.activity, "a") is VaultAccessResult.Unavailable)
            assertLegacyCopiesKept(f)

            f.phrase(oldPin); f.phrase() // old PIN, then the current wallet passphrase
            val result = resolver.recover(f.activity, "a")
            assertTrue("old PIN route result was $result", result is VaultAccessResult.Success)
            assertTrue(f.db.walletVaultDao().pendingCleanup().isEmpty())
            f.phrase(); assertKey(f, "send after cleanup")
        }
    }

    @Test fun `a wrong old PIN stops at once and writes nothing`() = walletOperationTest {
        WalletVaultIntegrationFixture().use { f ->
            legacyV1WithPinBackup(f)
            f.phrase(); assertKey(f, "first send")
            val generation = f.db.walletVaultDao().get("a")!!.generation
            val resolver = LegacyBackupRecovery(f.db, f.backup, f.coordinator, f.prompt,
                WalletSecretValidator(MnemonicManager()), f.keyManager, f.reader, f.legacy)
            for (resume in listOf(false, true)) {
                f.phrase("222222"); f.phrase() // a passphrase that must stay unconsumed
                val result = if (resume) resolver.resumeCleanup(f.activity, "a") else resolver.recover(f.activity, "a")
                assertTrue("resume=$resume was $result", result is VaultAccessResult.Unavailable)
                assertEquals(generation, f.db.walletVaultDao().get("a")!!.generation)
                f.credentials.clear()
            }
            assertLegacyCopiesKept(f)
        }
    }

    @Test fun `a backup copy no PIN opens does not block recovery from the copy that opens and is kept`() = walletOperationTest {
        WalletVaultIntegrationFixture().use { f ->
            legacyV1WithPinBackup(f)
            // An older global copy under a different PIN: nothing the user can enter here opens it.
            f.backup.writeBackup("default", f.material, "999999".toCharArray())
            f.phrase(); assertKey(f, "first send")
            val resolver = LegacyBackupRecovery(f.db, f.backup, f.coordinator, f.prompt,
                WalletSecretValidator(MnemonicManager()), f.keyManager, f.reader, f.legacy)

            f.phrase(oldPin); f.phrase()
            val result = resolver.recover(f.activity, "a")
            // The copy that opened is proof, so recovery goes ahead; the copy that did not is kept, so cleanup stays pending.
            assertEquals(VaultAccessResult.CleanupRequired, result)
            assertTrue("the copy without proof is kept", f.backup.hasBackup("default"))
            assertTrue("the proven copy is not deleted while another copy is unproven", f.backup.hasBackup("a"))
            assertEquals(listOf("a"), f.db.walletVaultDao().pendingCleanup())
            f.phrase(); assertKey(f, "send")
        }
    }
}

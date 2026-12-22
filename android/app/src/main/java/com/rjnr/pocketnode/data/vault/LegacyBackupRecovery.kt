package com.rjnr.pocketnode.data.vault

import com.rjnr.pocketnode.R
import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.data.crypto.KeyBackupManager
import com.rjnr.pocketnode.data.database.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Owns foreground old-PIN input, exact ciphertext capture and proof lifetime; never caches secrets. */
class LegacyBackupRecovery @Inject constructor(
    private val db: AppDatabase,
    private val backup: KeyBackupManager,
    private val coordinator: WalletVaultCoordinator,
    private val prompt: VaultPrompt,
    private val validator: WalletSecretValidator,
    private val keyManager: com.rjnr.pocketnode.data.wallet.KeyManager,
    private val reader: com.rjnr.pocketnode.data.wallet.WalletKeyReader,
    private val legacy: com.rjnr.pocketnode.data.crypto.KeyStoreMigrationHelper,
) {
    suspend fun recover(activity: FragmentActivity, walletId: String): VaultAccessResult = recoverSources(activity, walletId, false)

    /** Fresh authentication and preservation of a retained scoped legacy archive, including when no backup remains. */
    suspend fun resumeCleanup(activity: FragmentActivity, walletId: String): VaultAccessResult = recoverSources(activity, walletId, true)

    private suspend fun recoverSources(activity: FragmentActivity, walletId: String, allowArchive: Boolean): VaultAccessResult = try {
        VaultOperationSession.run(activity) {
            val wallet = db.walletDao().getById(walletId) ?: return@run unavailable(allowArchive, activity)
            val original = db.walletVaultDao().get(walletId)
            val source = db.keyMaterialDao().getByWalletId(walletId)
            val legacySources = setOf(walletId, "default").associateWith {
                db.keyMaterialDao().getByWalletId(it) to db.walletVaultDao().legacy(it)?.source()
            }
            val preferenceSources = setOf(walletId, "default").associateWith { keyManager.preferenceCleanupSnapshot(it) }
            val captured = withContext(Dispatchers.IO) {
                setOf(walletId, "default").associateWith { backup.captureCopies(it) }
            }
            try {
                val hasBackup = captured.values.flatten().any { it != null }
                val scoped = legacySources.getValue(walletId)
                val v2Sources = listOfNotNull(scoped.first, scoped.second).distinct().filter { it.kdfVersion == 2 }
                if (!hasBackup && (!allowArchive || original == null || scoped.second?.kdfVersion !in 1..2)) return@run unavailable(allowArchive, activity)
                val copies: Map<String, List<LegacyBackupProof.Copy?>> = if (hasBackup) {
                    val pin = prompt.requestLegacyPin(activity, activity.getString(R.string.legacy_backup_recovery_old_backup_pin_for, wallet.name),
                        activity.getString(R.string.legacy_backup_recovery_enter_the_app_pin_used))
                        ?: return@run VaultAccessResult.Cancelled
                    try {
                        withContext(Dispatchers.IO) {
                            // Each copy is tried on its own: a copy this PIN opens is proof for that copy, and a
                            // copy it cannot open is kept without proof instead of failing the others.
                            captured.mapValues { (_, values) -> values.map { bytes -> bytes?.let {
                                LegacyBackupProof.Copy(LegacyBackupProof.fingerprint(it), backup.readCapturedBackup(it, pin))
                            } } }
                        }
                    } finally { pin.fill('\u0000') }
                } else captured.mapValues { (_, values) -> values.map { null } }
                // A PIN that opens no copy at all is a wrong PIN: stop here instead of carrying on to other prompts.
                if (hasBackup && copies.values.flatten().filterNotNull().all { it.material == null }) return@run unavailable(allowArchive, activity, WalletAccessCause.WRONG_APP_PIN)
                val backups = withContext(Dispatchers.IO) {
                    copies.values.flatten().filterNotNull().mapNotNull { it.material }.filter { validator.validate(it, wallet) }
                }
                if (hasBackup && backups.isEmpty() && !allowArchive) return@run unavailable(allowArchive, activity)
                val authenticated = mutableMapOf<com.rjnr.pocketnode.data.database.entity.KeyMaterialEntity, com.rjnr.pocketnode.data.crypto.KeyMaterial>()
                val inaccessible = mutableSetOf<com.rjnr.pocketnode.data.database.entity.KeyMaterialEntity>()
                // Authenticate exact bundles, including archived copies, before any raw activation.
                for (row in v2Sources) {
                    when (val extracted = reader.authenticateCapturedV2Source(activity, row)) {
                        is com.rjnr.pocketnode.data.wallet.WalletKeyReader.MaterialResult.Success -> try {
                            val value = com.rjnr.pocketnode.data.crypto.KeyMaterial(
                                extracted.privateKey.joinToString("") { "%02x".format(it) }, extracted.mnemonic,
                                if (extracted.mnemonic == null) "raw_key" else "mnemonic", extracted.mnemonicBackedUp)
                            if (!validator.validate(value, wallet) || backups.firstOrNull()?.let { it.privateKey != value.privateKey } == true) return@run unavailable(allowArchive, activity)
                            authenticated[row] = value
                        } finally { extracted.privateKey.fill(0) }
                        com.rjnr.pocketnode.data.wallet.WalletKeyReader.MaterialResult.Cancelled -> return@run VaultAccessResult.Cancelled
                        com.rjnr.pocketnode.data.wallet.WalletKeyReader.MaterialResult.KeyInvalidated -> inaccessible += row
                        else -> return@run VaultAccessResult.Unavailable(WalletAccessCause.DEVICE_AUTH_TEMPORARILY_UNAVAILABLE)
                    }
                }
                val readableArchived = if (allowArchive && original != null) scoped.second?.takeIf { it.kdfVersion == 1 }?.let { row ->
                    legacy.legacySourceForVaultCleanup(row)?.let { data ->
                        com.rjnr.pocketnode.data.crypto.KeyMaterial(data.privateKeyHex, data.mnemonic,
                            if (data.mnemonic == null) "raw_key" else "mnemonic", data.mnemonicBackedUp)
                    }?.takeIf { validator.validate(it, wallet) }
                } else null
                val independentlyAuthenticated = backups + authenticated.values
                val authority = if (independentlyAuthenticated.isNotEmpty()) LegacyRecoveryAuthority.FRESH_SOURCE_AUTHENTICATED
                    else LegacyRecoveryAuthority.CURRENT_PROFILE_REQUIRED
                val matchingMaterials = independentlyAuthenticated + listOfNotNull(readableArchived)
                if (matchingMaterials.isEmpty()) return@run unavailable(allowArchive, activity)
                // Internal V1/ESP can add capabilities, but the coordinator must authenticate the
                // current profile and vault before using it; only fresh PIN/V2 proof grants reset.
                val globalFiles = preferenceSources.getValue("default")
                val preferences = preferenceSources.mapValues { (id, capturedFiles) ->
                    if (keyManager.preferenceCleanupSnapshot(id) != capturedFiles) return@run unavailable(allowArchive, activity)
                    val data = keyManager.preferencesForVaultCleanup(id)
                    if (keyManager.preferenceCleanupSnapshot(id) != capturedFiles) return@run unavailable(allowArchive, activity)
                    data
                }
                LegacyBackupProof(wallet, original, source, legacySources, globalFiles, copies, authority).use { proof ->
                    // The authenticated source proves the private key. Preserve any richer readable
                    // V1 source for that exact key and path, including an archive from an earlier attempt.
                    proof.preferenceSources = preferenceSources
                    val preferenceSeeds = preferences.values.mapNotNull { data -> data?.takeIf { it.mnemonic != null }?.let {
                        com.rjnr.pocketnode.data.crypto.KeyMaterial(it.privateKeyHex, it.mnemonic, "mnemonic", it.mnemonicBackedUp)
                    }?.takeIf { it.privateKey == matchingMaterials.first().privateKey && validator.validate(it, wallet) } }
                    val matches = matchingMaterials + preferenceSeeds + withContext(Dispatchers.IO) {
                        legacySources.values.flatMap { listOfNotNull(it.first, it.second) }.mapNotNull { row ->
                            val data = legacy.legacySourceForVaultCleanup(row) ?: return@mapNotNull null
                            if (data.mnemonic == null) return@mapNotNull null
                            com.rjnr.pocketnode.data.crypto.KeyMaterial(data.privateKeyHex, data.mnemonic, "mnemonic", row.mnemonicBackedUp)
                                .takeIf { it.privateKey == matchingMaterials.first().privateKey && validator.validate(it, wallet) }
                        }
                    }
                    // Only permanent key loss may offer deliberate spending-only recovery, after
                    // every readable source and every actual backup copy has been authenticated.
                    if (inaccessible.isNotEmpty() && prompt.choose(activity, activity.getString(R.string.legacy_backup_recovery_recover_without_the_inaccessible_source),
                            activity.getString(R.string.legacy_backup_recovery_the_existing_device_key_is),
                            activity.getString(R.string.recovered_key_restorer_recover_spending_only), activity.getString(R.string.legacy_backup_recovery_cancel)) != true) return@run VaultAccessResult.Cancelled
                    proof.authenticatedSources = authenticated
                    proof.acknowledgedInaccessibleSources = inaccessible.map { LegacySourceAcknowledgment(wallet, it, original) }.toSet()
                    // Keep the actual seed whenever any authenticated copy contains it.
                    val material = matches.firstOrNull { it.mnemonic != null } ?: matches.first()
                    if (matches.any { it.mnemonic != null && it.mnemonic != material.mnemonic }) return@run unavailable(allowArchive, activity)
                    coordinator.recoverWithLegacyProof(activity, walletId, material, proof)
                }
            } finally { captured.values.flatten().forEach { it?.fill(0) } }
        }
    } catch (error: CancellationException) { throw error }
      catch (_: Exception) { unavailable(allowArchive, activity) }

    /** [cause] is WRONG_APP_PIN only where a backup existed and no copy opened with the entered PIN. */
    @Suppress("UNUSED_PARAMETER")
    private fun unavailable(resume: Boolean, activity: androidx.fragment.app.FragmentActivity,
        cause: WalletAccessCause = WalletAccessCause.NEEDS_ANOTHER_ROUTE) = VaultAccessResult.Unavailable(cause)
}

package com.rjnr.pocketnode.data.vault

import com.rjnr.pocketnode.R
import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.data.wallet.stableWalletIdentity
import com.rjnr.pocketnode.data.crypto.KeyMaterial
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.KeyMaterialEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** No caller-owned Room transaction may surround these entry points. Credentials are operation scoped. */
class WalletVaultCoordinator(
    private val db: AppDatabase,
    private val store: WalletVaultStore,
    private val crypto: WalletEnvelopeCrypto,
    private val validator: WalletSecretValidator,
    private val prompt: VaultPrompt,
    private val device: VaultDeviceAuthentication,
    private val cleanup: VaultLegacyCleanup,
) {
    private val json = Json { encodeDefaults = true }

    suspend fun read(activity: FragmentActivity, walletId: String, title: String, subtitle: String, preference: VaultReadPreference = VaultReadPreference.DEFAULT): VaultAccessResult =
        readAuthenticated(activity, walletId, title, subtitle, preference, true)

    private suspend fun readAuthenticated(activity: FragmentActivity, walletId: String, title: String, subtitle: String,
        preference: VaultReadPreference, allowPhraseFallback: Boolean): VaultAccessResult = access(activity) { session ->
        val backupWallet = db.walletDao().getById(walletId)
        val backupMarker = db.keyMaterialDao().getByWalletId(walletId)
        var backupRow = db.walletVaultDao().get(walletId)
        val backupProfile = db.walletVaultDao().profile()
        var envelope = store.get(walletId) ?: return@access VaultAccessResult.NoVault
        val material = unlock(activity, session, envelope, title, subtitle, preference, allowPhraseFallback) ?: return@access VaultAccessResult.Cancelled
        validateExisting(walletId, material)
        if (walletId in store.snapshot().unrecoveredWalletIds) {
            val replacementProfile = db.walletVaultDao().profile() ?: throw VaultFailure()
            // Replacing an authenticated envelope cannot authorize state that changed since capture.
            val capturedSourceMatches = backupRow?.let { row ->
                row.walletId == envelope.walletId && row.generation == envelope.generation &&
                    row.envelope.contentEquals(WalletEnvelopeCodec.encode(envelope))
            } == true && backupProfile?.let { profile ->
                profile.id == replacementProfile.id && profile.envelope.contentEquals(replacementProfile.envelope)
            } == true
            val current = credential(activity, false) ?: return@access VaultAccessResult.Cancelled
            try {
                checkPhrase(current)
                val replacement = create(walletId, nextGeneration(envelope), material, current)
                store.replaceAuthenticatedWallet(walletId, envelope.generation, replacement, current, backupWallet,
                    expectedEnvelope = envelope, expectedProfile = replacementProfile)
                // Advance only a capture bound to the original authenticated source and profile.
                backupRow = if (capturedSourceMatches) backupRow?.copy(generation = replacement.generation,
                    profileGeneration = WalletEnvelopeCodec.decode(replacementProfile.envelope).generation,
                    envelope = WalletEnvelopeCodec.encode(replacement)) else null
                envelope = replacement
            } finally { current.fill('\u0000') }
        }
        // The verified passphrase envelope is enough to release the key. A cleanup that still lacks proof stays
        // pending (the legacy copies are kept) but must never lock the owner out of their own wallet.
        if (!finishCleanup(walletId, envelope.generation, material)) VaultAccessResult.Success(material, cleanupPending = true)
        else VaultAccessResult.Success(material, backupWitness(backupWallet, backupMarker, backupRow, backupProfile, envelope, material))
    }

    private fun backupWitness(
        wallet: com.rjnr.pocketnode.data.database.entity.WalletEntity?,
        marker: KeyMaterialEntity?,
        row: com.rjnr.pocketnode.data.database.entity.WalletVaultEntity?,
        profile: com.rjnr.pocketnode.data.database.entity.WalletPassphraseProfileEntity?,
        authenticated: WalletEnvelope,
        material: KeyMaterial,
    ): com.rjnr.pocketnode.data.wallet.WalletBackupWitness? {
        if (material.mnemonic.isNullOrBlank() || wallet == null || marker == null || row == null || profile == null ||
            marker.kdfVersion != 3 || wallet.walletId != authenticated.walletId || marker.walletId != wallet.walletId ||
            row.walletId != wallet.walletId || row.generation != authenticated.generation ||
            !row.envelope.contentEquals(WalletEnvelopeCodec.encode(authenticated))) return null
        return com.rjnr.pocketnode.data.wallet.WalletBackupWitness(wallet, marker, row, profile)
    }

    /** Recovery-only first attempt: classification must not silently imply consent to another route. */
    suspend fun readForRecovery(activity: FragmentActivity, walletId: String): VaultAccessResult =
        readAuthenticated(activity, walletId, activity.getString(R.string.recovered_key_restorer_preserve_recovery_phrase), activity.getString(R.string.wallet_vault_coordinator_authenticate_the_existing_wallet_before), VaultReadPreference.DEFAULT, false)

    internal suspend fun persistCreation(activity: FragmentActivity,
        creation: com.rjnr.pocketnode.data.wallet.WalletRepository.Creation, material: KeyMaterial): VaultAccessResult =
        enroll(activity, creation.walletId, material, Enrollment.NEW, creation = creation)

    /** Caller must supply freshly authenticated legacy material, never a cached/dashboard-unlocked key. */
    suspend fun protectLegacy(activity: FragmentActivity, walletId: String, material: KeyMaterial, expectedLegacyIv: ByteArray): VaultAccessResult =
        enroll(activity, walletId, material, Enrollment.LEGACY, expectedLegacyIv.copyOf())

    /** External recovery must match existing metadata, including both addresses and derivation. */
    suspend fun recoverExisting(activity: FragmentActivity, walletId: String, material: KeyMaterial): VaultAccessResult =
        enroll(activity, walletId, material, Enrollment.RECOVERY)

    internal suspend fun recoverWithLegacyProof(activity: FragmentActivity, walletId: String, material: KeyMaterial, proof: LegacyBackupProof): VaultAccessResult =
        enroll(activity, walletId, material, if (proof.recoveryAuthority == LegacyRecoveryAuthority.FRESH_SOURCE_AUTHENTICATED)
            Enrollment.RECOVERY else Enrollment.INTERNAL_CLEANUP, proof = proof)

    internal suspend fun recoverWithAcknowledgedSource(activity: FragmentActivity, walletId: String,
        material: KeyMaterial, acknowledgment: LegacySourceAcknowledgment): VaultAccessResult =
        enroll(activity, walletId, material, Enrollment.RECOVERY, acknowledgment = acknowledgment)

    internal suspend fun recoverWithAuthenticatedSource(activity: FragmentActivity, walletId: String,
        material: KeyMaterial, authentication: LegacySourceAuthentication): VaultAccessResult =
        enroll(activity, walletId, material, Enrollment.RECOVERY, authentication = authentication)

    private suspend fun checkSourceWitness(id: String, wallet: com.rjnr.pocketnode.data.database.entity.WalletEntity,
        source: KeyMaterialEntity, original: com.rjnr.pocketnode.data.database.entity.WalletVaultEntity?) {
        if (source.kdfVersion != 2 || source.walletId != id || wallet.walletId != id ||
            db.walletDao().getById(id)?.let(::stableWalletIdentity) != stableWalletIdentity(wallet) ||
            !LegacyBackupProof.sameEnvelope(db.walletVaultDao().get(id), original) ||
            (db.keyMaterialDao().getByWalletId(id) != source && db.walletVaultDao().legacy(id)?.source() != source)) throw VaultFailure(WalletAccessCause.WALLET_CHANGED)
    }

    private suspend fun checkAcknowledgment(id: String, acknowledgment: LegacySourceAcknowledgment) =
        checkSourceWitness(id, acknowledgment.wallet, acknowledgment.source, acknowledgment.original)

    private suspend fun checkProofSource(id: String, proof: LegacyBackupProof) {
        if (!proof.active || proof.wallet.walletId != id || db.walletDao().getById(id) != proof.wallet ||
            db.keyMaterialDao().getByWalletId(id) != proof.source ||
            !LegacyBackupProof.sameEnvelope(db.walletVaultDao().get(id), proof.original)) throw VaultFailure(WalletAccessCause.WALLET_CHANGED)
        proof.acknowledgedInaccessibleSources.forEach { checkAcknowledgment(id, it) }
        for ((sourceId, captured) in proof.legacySources) {
            if (db.keyMaterialDao().getByWalletId(sourceId) != captured.first ||
                db.walletVaultDao().legacy(sourceId)?.source() != captured.second) throw VaultFailure(WalletAccessCause.WALLET_CHANGED)
        }
    }

    private enum class Enrollment { NEW, LEGACY, RECOVERY, INTERNAL_CLEANUP }
    private suspend fun enroll(activity: FragmentActivity, id: String, material: KeyMaterial, mode: Enrollment, expectedLegacyIv: ByteArray? = null, proof: LegacyBackupProof? = null, acknowledgment: LegacySourceAcknowledgment? = null, creation: com.rjnr.pocketnode.data.wallet.WalletRepository.Creation? = null, authentication: LegacySourceAuthentication? = null): VaultAccessResult = access(activity) { session ->
        proof?.let { checkProofSource(id, it) }
        acknowledgment?.let { checkAcknowledgment(id, it) }
        authentication?.let { checkSourceWitness(id, it.wallet, it.source, it.original) }
        val existingWallet = db.walletDao().getById(id)
        if (creation != null && (mode != Enrollment.NEW || existingWallet != null || creation.walletId != id)) throw VaultFailure()
        val wallet = creation?.wallet ?: existingWallet
        if (mode != Enrollment.NEW && wallet == null) throw VaultFailure()
        // Only recovery material is typed or chosen by the user; for any other mode a mismatch is a damaged record.
        if (!validate(material, wallet)) throw VaultFailure(if (mode == Enrollment.RECOVERY) WalletAccessCause.WALLET_MISMATCH else WalletAccessCause.RECORD_DAMAGED)
        val replacementSource = acknowledgment?.replacementSource ?: authentication?.replacementSource
        val old = store.get(id)
        if (old != null && mode != Enrollment.RECOVERY && mode != Enrollment.INTERNAL_CLEANUP) throw VaultFailure(WalletAccessCause.WALLET_CHANGED)
        val source = db.keyMaterialDao().getByWalletId(id)
        if (mode == Enrollment.LEGACY && (source == null || source.kdfVersion !in 1..2 || expectedLegacyIv == null || !source.iv.contentEquals(expectedLegacyIv))) throw VaultFailure(WalletAccessCause.WALLET_CHANGED)
        if (mode == Enrollment.NEW && source != null) throw VaultFailure()
        val hasProfile = store.hasProfile()
        if (mode == Enrollment.INTERNAL_CLEANUP && (old == null || !hasProfile)) throw VaultFailure()
        val reset = if (mode == Enrollment.RECOVERY && hasProfile) {
            val snapshot = store.snapshot()
            when (prompt.choose(activity, activity.getString(R.string.wallet_vault_coordinator_reset_wallet_passphrase),
                activity.getString(R.string.wallet_vault_coordinator_use_the_current_wallet_passphrase),
                activity.getString(R.string.wallet_vault_coordinator_reset_passphrase), activity.getString(R.string.wallet_vault_coordinator_use_current_passphrase))) {
                true -> snapshot
                false -> null
                null -> return@access VaultAccessResult.Cancelled
            }
        } else null
        val phrase = credential(activity, !hasProfile || reset != null) ?: return@access VaultAccessResult.Cancelled
        try {
            checkPhrase(phrase)
            if (mode == Enrollment.INTERNAL_CLEANUP) {
                if (!store.verifyPassphrase(phrase)) throw VaultFailure(WalletAccessCause.WRONG_PASSPHRASE)
                val previous = decrypt(old ?: throw VaultFailure(), phrase)
                if (!validate(previous, wallet) || previous.privateKey != material.privateKey) throw VaultFailure()
            }
            val protectedMaterial = preserveAccessibleMnemonic(old, material, wallet, phrase)
            val candidate = create(id, old?.let(::nextGeneration) ?: 0, protectedMaterial, phrase)
            proof?.let { checkProofSource(id, it) }
            acknowledgment?.let { checkAcknowledgment(id, it) }
            authentication?.let { checkSourceWitness(id, it.wallet, it.source, it.original) }
            if (old == null) {
                val metadata = source ?: KeyMaterialEntity(id, byteArrayOf(), null, byteArrayOf(), creation?.wallet?.type ?: material.walletType,
                    material.mnemonicBackedUp, System.currentTimeMillis())
                store.activate(metadata, if (mode == Enrollment.LEGACY) expectedLegacyIv else source?.iv, candidate, phrase, creation, wallet, reset)
            } else if (reset != null) {
                store.replaceAfterAuthenticatedReset(reset, listOf(candidate), phrase, mapOf(id to (wallet ?: throw VaultFailure())), replacementSource)
            } else {
                store.replaceAuthenticatedWallet(id, old.generation, candidate, phrase, wallet, replacementSource)
            }
            val committed = store.get(id) ?: throw VaultFailure()
            // Verify persisted material rather than the candidate held in memory.
            val verified = decrypt(committed, phrase)
            if (!validate(verified, wallet) || verified.privateKey != protectedMaterial.privateKey || verified.mnemonic != protectedMaterial.mnemonic) throw VaultFailure()
            val committedRow = db.walletVaultDao().get(id) ?: throw VaultFailure()
            val backupMarker = db.keyMaterialDao().getByWalletId(id)
            val backupProfile = db.walletVaultDao().profile()
            val cleanupDone = creation != null || finishCleanup(id, committed.generation, verified, proof?.let { BoundLegacyBackupProof(it, committedRow) },
                when {
                    mode == Enrollment.LEGACY -> source?.let { BoundLegacySourceProof(it, committedRow, LegacySourceAuthority.AUTHENTICATED) }
                    acknowledgment != null -> BoundLegacySourceProof(acknowledgment.source, committedRow, LegacySourceAuthority.ACKNOWLEDGED_INACCESSIBLE)
                    authentication != null -> BoundLegacySourceProof(authentication.source, committedRow, LegacySourceAuthority.AUTHENTICATED)
                    else -> null
                })
            // Only an operation whose whole purpose is retiring the legacy copies reports the pending cleanup as a stop.
            val cleanupIsTheOperation = proof != null || acknowledgment != null || authentication != null || mode == Enrollment.INTERNAL_CLEANUP
            var backupEnvelope = committed
            if (device.unavailableReason() == null && prompt.choose(activity, activity.getString(R.string.wallet_vault_coordinator_use_device_authentication),
                    activity.getString(R.string.wallet_vault_coordinator_your_wallet_passphrase_remains_required), activity.getString(R.string.wallet_vault_coordinator_enable), activity.getString(R.string.wallet_vault_coordinator_passphrase_only)) == true) {
                var ownedKey: ByteArray? = null
                try {
                    withContext(Dispatchers.IO) { ownedKey = crypto.unwrapDataKey(committed, id, phrase) }
                    val key = ownedKey ?: throw VaultFailure()
                    phrase.fill('\u0000')
                    when (val result = authenticateDevice(session) { mode -> device.wrap(activity, committed, key, mode) }) {
                        is DeviceVaultResult.Success -> {
                            store.updateDeviceWrap(id, committed.generation, result.value, expectedEnvelope = committed)
                            backupEnvelope = committed.copy(deviceWrap = result.value)
                        }
                        else -> Unit // Independent protection is already committed and verified.
                    }
                } finally { ownedKey?.fill(0) }
            }
            if (!cleanupDone && cleanupIsTheOperation) VaultAccessResult.CleanupRequired
            else if (!cleanupDone) VaultAccessResult.Success(verified, cleanupPending = true)
            else VaultAccessResult.Success(verified, backupWitness(wallet, backupMarker, committedRow.copy(envelope = WalletEnvelopeCodec.encode(backupEnvelope)), backupProfile, backupEnvelope, verified))
        } finally { phrase.fill('\u0000') }
    }

    /** Explicit user-requested re-enrollment; never invoked automatically by a read. */
    suspend fun enrollDevice(activity: FragmentActivity, walletId: String, promptMode: VaultDevicePromptMode? = null): VaultAccessResult = access(activity) { session ->
        val envelope = store.get(walletId) ?: return@access VaultAccessResult.NoVault
        if (walletId in store.snapshot().unrecoveredWalletIds) throw VaultFailure(WalletAccessCause.NEEDS_ANOTHER_ROUTE)
        val phrase = credential(activity, false) ?: return@access VaultAccessResult.Cancelled
        var ownedKey: ByteArray? = null
        try {
            if (!store.verifyPassphrase(phrase)) throw VaultFailure(WalletAccessCause.WRONG_PASSPHRASE)
            val material = decrypt(envelope, phrase)
            validateExisting(walletId, material)
            val cleanupDone = finishCleanup(walletId, envelope.generation, material) // a pending cleanup never blocks enrolment
            device.unavailableReason()?.let { return@access deviceUnavailable(it, envelope.deviceWrap != null) }
            withContext(Dispatchers.IO) { ownedKey = crypto.unwrapDataKey(envelope, walletId, phrase) }
            val key = ownedKey ?: throw VaultFailure()
            phrase.fill('\u0000')
            when (val result = authenticateDevice(session, promptMode) { mode -> device.wrap(activity, envelope, key, mode) }) {
                is DeviceVaultResult.Success -> {
                    store.updateDeviceWrap(walletId, envelope.generation, result.value)
                    VaultAccessResult.Success(material, cleanupPending = !cleanupDone)
                }
                DeviceVaultResult.Cancelled -> VaultAccessResult.Cancelled
                is DeviceVaultResult.Unavailable -> deviceUnavailable(result.reason, envelope.deviceWrap != null)
            }
        } finally { phrase.fill('\u0000'); ownedKey?.fill(0) }
    }

    suspend fun changePassphrase(activity: FragmentActivity): VaultMaintenanceResult = maintenance(activity) { _ ->
        // A previous forgotten-passphrase reset can leave wallets under an older passphrase; rotation cannot cover them.
        if (store.snapshot().unrecoveredWalletIds.isNotEmpty()) return@maintenance unavailable(activity, VaultMaintenanceFailure.UNRECOVERED_WALLETS)
        val old = credential(activity, false) ?: return@maintenance VaultMaintenanceResult.Cancelled
        try {
            if (!store.verifyPassphrase(old)) return@maintenance unavailable(activity, VaultMaintenanceFailure.WRONG_PASSPHRASE)
            val next = credential(activity, true) ?: return@maintenance VaultMaintenanceResult.Cancelled
            try {
                checkPhrase(next)
                // Validate every wallet before rotating the authenticated set.
                for (envelope in store.listActive()) validateExisting(envelope.walletId, decrypt(envelope, old))
                store.rotate(old, next)
                val snapshot = store.snapshot()
                VaultMaintenanceResult.Completed(snapshot.envelopes.map { it.walletId }.toSet(), snapshot.unrecoveredWalletIds)
            } finally { next.fill('\u0000') }
        } finally { old.fill('\u0000') }
    }

    /**
     * Device authentication runs first, for every wallet that has a device wrap. The new passphrase is only requested
     * once at least one wallet has been authenticated, so a phone that cannot reset anything never asks for it.
     */
    suspend fun resetPassphrase(activity: FragmentActivity, promptMode: VaultDevicePromptMode? = null): VaultMaintenanceResult = maintenance(activity) { session ->
        val snapshot = store.snapshot()
        if (snapshot.profile == null) throw VaultFailure()
        val wallets = snapshot.envelopes.associate { it.walletId to (db.walletDao().getById(it.walletId) ?: throw VaultFailure()) }
        val resettable = snapshot.envelopes.filter { it.deviceWrap != null }
        if (resettable.isEmpty() || device.unavailableReason() != null) return@maintenance VaultMaintenanceResult.NoDeviceReset
        if (prompt.choose(activity, activity.getString(R.string.wallet_vault_coordinator_reset_forgotten_wallet_passphrase),
                activity.getString(R.string.wallet_vault_coordinator_each_wallet_requires_fresh_device),
                activity.getString(R.string.wallet_vault_coordinator_continue), activity.getString(R.string.wallet_vault_coordinator_cancel)) != true) return@maintenance VaultMaintenanceResult.Cancelled
        val authenticated = mutableListOf<Pair<WalletEnvelope, KeyMaterial>>()
        for (envelope in resettable) {
            when (val result = authenticateDevice(session, promptMode, discard = { value: DeviceVaultResult<ByteArray> ->
                if (value is DeviceVaultResult.Success) value.value.fill(0)
            }) { mode -> device.unwrap(activity, envelope, activity.getString(R.string.wallet_vault_coordinator_authenticate_wallet), activity.getString(R.string.wallet_vault_coordinator_reset_this_wallets_passphrase), mode) }) {
                is DeviceVaultResult.Success -> {
                    val material = decryptDevice(envelope, result.value)
                    if (!validate(material, wallets.getValue(envelope.walletId))) throw VaultFailure()
                    authenticated += envelope to material
                }
                DeviceVaultResult.Cancelled -> return@maintenance VaultMaintenanceResult.Cancelled
                is DeviceVaultResult.Unavailable -> Unit
            }
        }
        // Every prompt failed (for example a biometric lockout): that is a failure, not "no wallet can be reset by device".
        if (authenticated.isEmpty()) return@maintenance unavailable(activity, VaultMaintenanceFailure.GENERIC)
        val next = credential(activity, true) ?: return@maintenance VaultMaintenanceResult.Cancelled
        try {
            checkPhrase(next)
            val replacements = authenticated.map { (envelope, material) -> create(envelope.walletId, nextGeneration(envelope), material, next) }
            store.replaceAfterAuthenticatedReset(snapshot, replacements, next, wallets)
            val completed = replacements.map { it.walletId }.toSet()
            val unrecovered = store.snapshot().unrecoveredWalletIds
            prompt.notify(activity, activity.getString(R.string.wallet_vault_coordinator_passphrase_reset), activity.resources.getQuantityString(R.plurals.wallet_vault_coordinator_wallets_updated, completed.size, completed.size) + " " + activity.resources.getQuantityString(R.plurals.wallet_vault_coordinator_wallets_need_recovery, unrecovered.size, unrecovered.size))
            VaultMaintenanceResult.Completed(completed, unrecovered)
        } finally { next.fill('\u0000') }
    }

    private suspend fun unlock(activity: FragmentActivity, session: VaultOperationSession, envelope: WalletEnvelope, title: String, subtitle: String, preference: VaultReadPreference, allowPhraseFallback: Boolean): KeyMaterial? {
        if (envelope.deviceWrap != null && preference != VaultReadPreference.PASSPHRASE) {
            val promptMode = when (preference) {
                VaultReadPreference.BIOMETRIC_ONLY -> VaultDevicePromptMode.BIOMETRIC_ONLY
                VaultReadPreference.CREDENTIAL_ONLY -> VaultDevicePromptMode.CREDENTIAL_ONLY
                else -> null
            }
            when (val result = authenticateDevice(session, promptMode, discard = { value: DeviceVaultResult<ByteArray> ->
                if (value is DeviceVaultResult.Success) value.value.fill(0)
            }) { mode -> device.unwrap(activity, envelope, title, subtitle, mode) }) {
                is DeviceVaultResult.Success -> {
                    return decryptDevice(envelope, result.value)
                }
                DeviceVaultResult.Cancelled -> return null
                is DeviceVaultResult.Unavailable -> if (!allowPhraseFallback) deviceFailureKind(result.reason).let { kind -> throw VaultAccessFailure(kind, walletAccessCause(kind, true, envelope.deviceWrap != null)) }
            }
        }
        if (!allowPhraseFallback) throw VaultAccessFailure(VaultFailureKind.NO_DEVICE_WRAP,
            walletAccessCause(VaultFailureKind.NO_DEVICE_WRAP, true, envelope.deviceWrap != null))
        val phrase = credential(activity, false) ?: return null
        try { return decrypt(envelope, phrase) } finally { phrase.fill('\u0000') }
    }

    private suspend fun <T> authenticateDevice(
        session: VaultOperationSession,
        requested: VaultDevicePromptMode? = null,
        discard: (DeviceVaultResult<T>) -> Unit = {},
        block: suspend (VaultDevicePromptMode) -> DeviceVaultResult<T>,
    ): DeviceVaultResult<T> {
        val available = device.availablePromptModes()
        val mode = requested ?: when {
            VaultDevicePromptMode.BIOMETRIC_ONLY in available -> VaultDevicePromptMode.BIOMETRIC_ONLY
            VaultDevicePromptMode.CREDENTIAL_ONLY in available -> VaultDevicePromptMode.CREDENTIAL_ONLY
            else -> return DeviceVaultResult.Unavailable(device.unavailableReason() ?: "unsupported-device-authentication")
        }
        if (mode !in available) return DeviceVaultResult.Unavailable("unsupported-device-authentication")
        // Capture once. The exact mode authorizes lifecycle handoff and the actual CryptoObject prompt.
        return session.systemAuthentication(mode, discard) { block(mode) }
    }

    private suspend fun preserveAccessibleMnemonic(
        old: WalletEnvelope?, material: KeyMaterial,
        wallet: com.rjnr.pocketnode.data.database.entity.WalletEntity?, phrase: CharArray,
    ): KeyMaterial {
        if (old == null || material.walletType != "raw_key") return material
        val previous = try { decrypt(old, phrase) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { return material }
        return if (previous.mnemonic != null && validate(previous, wallet)) previous else material
    }

    private suspend fun credential(activity: FragmentActivity, setup: Boolean) = prompt.request(activity,
        if (setup) activity.getString(R.string.wallet_passphrase_dialog_set_wallet_passphrase) else activity.getString(R.string.wallet_protection_settings_wallet_passphrase),
        if (setup) activity.getString(R.string.wallet_vault_coordinator_create_an_independent_wallet_passphrase)
        else activity.getString(R.string.wallet_vault_coordinator_enter_your_wallet_passphrase_to), setup)
    private fun checkPhrase(phrase: CharArray) { if (!WalletPassphrasePolicy.validate(phrase)) throw VaultFailure(WalletAccessCause.WRONG_PASSPHRASE) }
    private suspend fun validateExisting(id: String, material: KeyMaterial) {
        val wallet = db.walletDao().getById(id) ?: throw VaultFailure()
        if (!validate(material, wallet)) throw VaultFailure()
    }
    private suspend fun validate(material: KeyMaterial, wallet: com.rjnr.pocketnode.data.database.entity.WalletEntity?) =
        withContext(Dispatchers.IO) { validator.validate(material, wallet) }
    private suspend fun create(id: String, generation: Long, material: KeyMaterial, phrase: CharArray): WalletEnvelope = withContext(Dispatchers.IO) {
        val bytes = json.encodeToString(material).toByteArray()
        try { crypto.create(id, generation, bytes, phrase) } finally { bytes.fill(0) }
    }
    private suspend fun decrypt(envelope: WalletEnvelope, phrase: CharArray): KeyMaterial = withContext(Dispatchers.IO) {
        val key = crypto.unwrapDataKey(envelope, envelope.walletId, phrase)
        try {
            try { decode(crypto.decryptWithDataKey(envelope, envelope.walletId, key)) }
            catch (_: WalletEnvelopeAuthenticationException) { throw VaultAccessFailure(VaultFailureKind.PAYLOAD_INTEGRITY, WalletAccessCause.RECORD_DAMAGED) }
        } finally { key.fill(0) }
    }
    private suspend fun decryptDevice(envelope: WalletEnvelope, ownedKey: ByteArray): KeyMaterial = try {
        withContext(Dispatchers.IO) {
            try { decode(crypto.decryptWithDataKey(envelope, envelope.walletId, ownedKey)) }
            catch (_: WalletEnvelopeAuthenticationException) { throw VaultAccessFailure(VaultFailureKind.PAYLOAD_INTEGRITY, WalletAccessCause.RECORD_DAMAGED) }
        }
    } finally { ownedKey.fill(0) }
    private fun decode(bytes: ByteArray): KeyMaterial = try { json.decodeFromString<KeyMaterial>(bytes.toString(Charsets.UTF_8)) }
        catch (_: Exception) { throw VaultFailure() } finally { bytes.fill(0) }
    private fun nextGeneration(envelope: WalletEnvelope): Long {
        if (envelope.generation == Long.MAX_VALUE) throw VaultFailure()
        return envelope.generation + 1
    }
    private suspend fun finishCleanup(id: String, generation: Long, material: KeyMaterial, proof: BoundLegacyBackupProof? = null, sourceAuthorization: BoundLegacySourceProof? = null): Boolean = try {
        if (id !in store.pendingLegacyCleanup()) true
        else if (!(when {
            proof != null -> cleanup.cleanWithProof(id, generation, material, proof)
            sourceAuthorization != null -> cleanup.cleanWithSource(id, generation, material, sourceAuthorization)
            else -> cleanup.clean(id, generation, material)
        })) false
        else {
            store.markLegacyCleanupComplete(id, generation)
            true
        }
    } catch (error: CancellationException) { throw error }
      catch (_: Exception) { false }

    private suspend fun access(activity: FragmentActivity, block: suspend (VaultOperationSession) -> VaultAccessResult): VaultAccessResult = try {
        VaultOperationSession.run(activity, block)
    } catch (e: CancellationException) { throw e }
      catch (error: VaultAccessFailure) { VaultAccessResult.Unavailable(error.accessCause, error.kind) }
      catch (_: WalletEnvelopeFormatException) { VaultAccessResult.Unavailable(WalletAccessCause.RECORD_DAMAGED, VaultFailureKind.MALFORMED_OR_UNSUPPORTED) }
      catch (_: WalletEnvelopeAuthenticationException) { VaultAccessResult.Unavailable(WalletAccessCause.WRONG_PASSPHRASE, VaultFailureKind.CREDENTIAL_OR_WRAP_INTEGRITY) }
      catch (error: VaultFailure) { VaultAccessResult.Unavailable(error.accessCause, VaultFailureKind.VERIFICATION_FAILED) }
      catch (_: WalletVaultConflictException) { VaultAccessResult.Unavailable(WalletAccessCause.WALLET_CHANGED) }
      catch (_: Exception) { VaultAccessResult.Unavailable(WalletAccessCause.DEVICE_AUTH_TEMPORARILY_UNAVAILABLE) }
    /** A device result code (never UI text) becomes a named cause; the wallet always has a passphrase lock. */
    private fun deviceUnavailable(code: String, hasDeviceLock: Boolean): VaultAccessResult.Unavailable {
        val kind = deviceFailureKind(code)
        return VaultAccessResult.Unavailable(walletAccessCause(kind, true, hasDeviceLock), kind)
    }
    private fun unavailable(activity: FragmentActivity, cause: VaultMaintenanceFailure) =
        VaultMaintenanceResult.Unavailable(activity.getString(R.string.wallet_vault_coordinator_wallet_passphrase_operation_could_not), cause)
    private suspend fun maintenance(activity: FragmentActivity, block: suspend (VaultOperationSession) -> VaultMaintenanceResult): VaultMaintenanceResult = try {
        VaultOperationSession.run(activity, block)
    } catch (e: CancellationException) { throw e }
      catch (_: Exception) { VaultMaintenanceResult.Unavailable(activity.getString(R.string.wallet_vault_coordinator_wallet_passphrase_operation_could_not)) }
    private class VaultAccessFailure(val kind: VaultFailureKind, val accessCause: WalletAccessCause) : Exception("Wallet access unavailable")
    private class VaultFailure(val accessCause: WalletAccessCause = WalletAccessCause.RECORD_DAMAGED) : Exception("Wallet verification failed")
}

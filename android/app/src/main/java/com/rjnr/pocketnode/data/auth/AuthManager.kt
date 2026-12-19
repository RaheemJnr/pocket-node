package com.rjnr.pocketnode.data.auth

import android.app.KeyguardManager
import com.rjnr.pocketnode.R
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.crypto.Cipher
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

@Singleton
class AuthManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    @VisibleForTesting
    internal var testPrefs: SharedPreferences? = null

    private val walletStorage = com.rjnr.pocketnode.data.wallet.WalletStorageBoundary(context)
    // In-memory revocation must not wait for a PIN KDF or filesystem work. Publication
    // alone takes both locks, always files -> session; never acquire files under session.
    private val sessionLock = Any()
    private var sessionPin: CharArray? = null
    private var generation = 0L

    fun setSessionPin(pin: CharArray) = walletStorage.readOrWriteFiles {
        synchronized(sessionLock) { replaceSessionPinLocked(pin) }
    }

    internal fun sessionGeneration(): Long = synchronized(sessionLock) { generation }

    /** Atomically reject an authentication result started before session revocation. */
    internal fun setSessionPinIfCurrent(pin: CharArray, expectedGeneration: Long): Boolean =
        setSessionPinAndGetGenerationIfCurrent(pin, expectedGeneration) != null

    /** The credential check runs under the files fence, before taking the short session lock. */
    internal fun setSessionPinAndGetGenerationIfCurrent(
        pin: CharArray,
        expectedGeneration: Long,
        isCredentialCurrent: () -> Boolean = { true },
    ): Long? = walletStorage.readOrWriteFiles {
        if (!isCredentialCurrent()) return@readOrWriteFiles null
        synchronized(sessionLock) {
            if (generation != expectedGeneration) null else {
                replaceSessionPinLocked(pin)
                generation
            }
        }
    }

    internal fun isSessionCurrent(expectedGeneration: Long): Boolean = synchronized(sessionLock) {
        generation == expectedGeneration && sessionPin != null
    }

    /** Called under the files fence after staging a replacement verifier. Never runs disk/KDF work. */
    internal fun claimPinChange(expectedGeneration: Long): Boolean = synchronized(sessionLock) {
        if (generation != expectedGeneration || sessionPin == null) false else {
            clearSessionLocked()
            true
        }
    }

    fun getSessionPin(): CharArray? = synchronized(sessionLock) { sessionPin?.copyOf() }

    fun hasSessionPin(): Boolean = synchronized(sessionLock) { sessionPin != null }

    fun clearSession() = synchronized(sessionLock) { clearSessionLocked() }

    /** Caller holds sessionLock, and the installation fence when publishing. */
    private fun replaceSessionPinLocked(pin: CharArray) {
        clearSessionLocked()
        sessionPin = pin.copyOf()
    }

    private fun clearSessionLocked() {
        generation++
        sessionPin?.fill('\u0000')
        sessionPin = null
    }

    private val prefs: SharedPreferences
        get() = testPrefs ?: defaultPrefs

    private val defaultPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @VisibleForTesting
    internal var testBiometricManager: BiometricManager? = null

    private val biometricMgr: BiometricManager
        get() = testBiometricManager ?: BiometricManager.from(context)

    enum class BiometricStatus {
        AVAILABLE,
        NO_HARDWARE,
        NOT_ENROLLED,
        UNAVAILABLE
    }

    fun isBiometricAvailable(): BiometricStatus {
        return when (biometricMgr.canAuthenticate(Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricStatus.AVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> BiometricStatus.NO_HARDWARE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricStatus.NOT_ENROLLED
            else -> BiometricStatus.UNAVAILABLE
        }
    }

    fun isBiometricEnrolled(): Boolean =
        isBiometricAvailable() == BiometricStatus.AVAILABLE

    fun isBiometricEnabled(): Boolean =
        prefs.getBoolean(KEY_BIOMETRIC_ENABLED, false)

    fun setBiometricEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, enabled).apply()
    }

    fun isAuthBeforeSendEnabled(): Boolean =
        prefs.getBoolean(KEY_AUTH_BEFORE_SEND, false)

    fun setAuthBeforeSendEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTH_BEFORE_SEND, enabled).apply()
    }

    fun hasDeviceCredential(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            biometricMgr.canAuthenticate(Authenticators.DEVICE_CREDENTIAL) ==
                BiometricManager.BIOMETRIC_SUCCESS
        } else {
            val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            keyguard.isDeviceSecure
        }
    }

    fun getAllowedAuthenticators(): Int {
        return if (isBiometricEnrolled() && isBiometricEnabled()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
            } else {
                Authenticators.BIOMETRIC_STRONG
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Authenticators.DEVICE_CREDENTIAL
        } else {
            Authenticators.BIOMETRIC_STRONG
        }
    }

    /**
     * Outcome of a BiometricPrompt CryptoObject-bound authentication.
     *
     * `Success` carries the same [Cipher] the caller passed in, now unlocked
     * by the Android Keystore. The caller must run `cipher.doFinal(...)`
     * before any process boundary — Keystore will not honor it for a fresh
     * `doFinal` later because V2 keys are configured with
     * `setUserAuthenticationParameters(0, ...)` (per-operation auth).
     *
     * `Cancelled` is returned on user-cancel and negative-button press. The
     * caller is responsible for routing to a fallback (PIN, navigation).
     *
     * `Error` carries the BiometricPrompt error code and message. The auth
     * was rejected by the framework — distinguished from cancel so the UI
     * can show a transient error (e.g. "Too many attempts, try again later").
     */
    sealed class CipherAuthResult {
        data class Success(val cipher: Cipher) : CipherAuthResult()
        object Cancelled : CipherAuthResult()
        data class Error(val errorCode: Int, val errString: CharSequence) : CipherAuthResult()
    }

    enum class CipherPromptMode { DEFAULT, BIOMETRIC_ONLY, CREDENTIAL_ONLY }

    internal fun allowedCipherAuthenticators(mode: CipherPromptMode): Int? = when (mode) {
        CipherPromptMode.DEFAULT -> getAllowedAuthenticators()
        CipherPromptMode.BIOMETRIC_ONLY -> Authenticators.BIOMETRIC_STRONG
        CipherPromptMode.CREDENTIAL_ONLY -> if (Build.VERSION.SDK_INT >= 30) Authenticators.DEVICE_CREDENTIAL else null
    }

    /**
     * Prompt the user via BiometricPrompt and return the same [cipher] back
     * once Keystore has authorized it. Used by the V2 (auth-bound) wallet
     * key path: the caller obtains an uninitialized-for-`doFinal` Cipher
     * via `KeystoreEncryptionManager.newEncryptCipherV2` /
     * `newDecryptCipherV2`, runs it through this helper, and only then
     * passes it to `encryptWithCipher` / `decryptWithCipher`.
     *
     * By default the prompt uses [getAllowedAuthenticators]. Vault callers select
     * an explicit biometric-only or API30+ credential-only mode so lifecycle
     * handoff policy matches the actual system prompt. Other callers retain the
     * existing combined/default policy. Negative-button text is only shown for biometric-only
     * prompts; [Authenticators.DEVICE_CREDENTIAL] disallows it.
     *
     * Suspending: the coroutine is resumed when the framework callback
     * fires. Cancelling the coroutine cancels the in-flight prompt.
     */
    suspend fun authenticateForCipher(
        activity: FragmentActivity,
        cipher: Cipher,
        title: String,
        subtitle: String,
        negativeButtonText: String? = null,
        promptMode: CipherPromptMode = CipherPromptMode.DEFAULT,
    ): CipherAuthResult = suspendCancellableCoroutine { cont ->
        val allowed = allowedCipherAuthenticators(promptMode)
        if (allowed == null) {
            cont.resume(CipherAuthResult.Error(BiometricPrompt.ERROR_VENDOR, "Unsupported cryptographic authenticator"))
            return@suspendCancellableCoroutine
        }
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher != null) {
                        cont.resume(CipherAuthResult.Success(authedCipher))
                    } else {
                        // Defensive: framework returned success without a
                        // CryptoObject. Should not happen when we pass one
                        // in, but treat it as an error rather than silently
                        // forging a Success with the un-authenticated cipher
                        // (which would fail later at doFinal).
                        cont.resume(
                            CipherAuthResult.Error(
                                BiometricPrompt.ERROR_VENDOR,
                                "Authenticator returned no CryptoObject"
                            )
                        )
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val outcome = when (errorCode) {
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED -> CipherAuthResult.Cancelled
                        else -> CipherAuthResult.Error(errorCode, errString)
                    }
                    cont.resume(outcome)
                }
            }
        )

        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(allowed)
        // DEVICE_CREDENTIAL cannot coexist with a negative button — the
        // framework throws IllegalArgumentException. The fallback button is
        // only meaningful for biometric-only prompts.
        if ((allowed and Authenticators.DEVICE_CREDENTIAL) == 0) {
            builder.setNegativeButtonText(negativeButtonText ?: activity.getString(R.string.common_cancel))
        }

        try {
            prompt.authenticate(builder.build(), BiometricPrompt.CryptoObject(cipher))
        } catch (e: IllegalStateException) {
            // The framework rejects authenticate() (e.g. fragment already
            // destroyed). Surface as Error so the caller sees a deterministic
            // failure rather than a hung coroutine.
            cont.resume(CipherAuthResult.Error(BiometricPrompt.ERROR_VENDOR, e.message ?: "prompt failed"))
        }

        cont.invokeOnCancellation {
            try { prompt.cancelAuthentication() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val PREFS_NAME = "ckb_auth_settings"
        private const val KEY_BIOMETRIC_ENABLED = "biometric_enabled"
        private const val KEY_AUTH_BEFORE_SEND = "auth_before_send"
    }
}

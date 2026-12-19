package com.rjnr.pocketnode.ui.security

import com.rjnr.pocketnode.R
import android.view.WindowManager
import android.widget.EditText
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.rjnr.pocketnode.ui.screens.auth.onEachReauthLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

import javax.inject.Inject

/** Foreground-only native input. The caller owns and wipes the returned buffer. */
class RecoverySecretDialog @Inject constructor() {
    suspend fun requestImport(activity: FragmentActivity, privateKey: Boolean): CharArray? = request(activity, privateKey, true)
    suspend fun request(activity: FragmentActivity, privateKey: Boolean): CharArray? = request(activity, privateKey, false)

    private suspend fun request(activity: FragmentActivity, privateKey: Boolean, importing: Boolean): CharArray? = withContext(Dispatchers.Main.immediate) {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@withContext null
        suspendCancellableCoroutine { continuation ->
            val dialog = SecureWalletSheet(activity,
                if (importing) { if (privateKey) activity.getString(R.string.recovery_secret_dialog_import_private_key) else activity.getString(R.string.recovery_secret_dialog_import_recovery_phrase) }
                else if (privateKey) activity.getString(R.string.recovery_secret_dialog_recover_with_private_key) else activity.getString(R.string.recovery_secret_dialog_recover_with_recovery_phrase),
                if (importing) activity.getString(R.string.recovery_secret_dialog_enter_or_paste_your_recovery)
                else if (privateKey) activity.getString(R.string.recovery_secret_dialog_this_restores_spending_for_this)
                else activity.getString(R.string.recovery_secret_dialog_enter_your_external_recovery_phrase),
                if (importing) activity.getString(R.string.recovery_secret_dialog_import_wallet) else activity.getString(R.string.recovery_secret_dialog_verify_recovery_material))
            val fields = listOf(dialog.credential(if (privateKey) activity.getString(R.string.recovery_secret_dialog_private_key_64_hex_characters) else activity.getString(R.string.security_checklist_recovery_phrase),
                if (privateKey) 128 else 2048))
            dialog.education(activity.getString(R.string.recovery_secret_dialog_keep_your_recovery_material_private), activity.getString(R.string.recovery_secret_dialog_never_share_these_words_or))
            var finished = false
            var lockJob: Job? = null
            lateinit var observer: LifecycleEventObserver
            fun wipe() { fields.forEach { it.text?.clear(); it.clearFocus() } }
            fun finish(value: CharArray?) {
                if (finished) { value?.fill('\u0000'); return }
                finished = true
                lockJob?.cancel()
                wipe(); activity.lifecycle.removeObserver(observer); dialog.dismiss()
                if (continuation.isActive) continuation.resume(value) { _, owned, _ -> owned?.fill('\u0000') }
                else value?.fill('\u0000')
            }
            observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) finish(null)
            }
            activity.lifecycle.addObserver(observer)
            lockJob = this@withContext.onEachReauthLock { finish(null) }
            dialog.setOnCancelListener { finish(null) }
            dialog.setOnDismissListener { if (!finished) finish(null) }
            continuation.invokeOnCancellation { activity.runOnUiThread { finish(null) } }
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.negative!!.setOnClickListener { finish(null) }
            dialog.positive.setOnClickListener {
                fun owned(field: EditText): CharArray = CharArray(field.length()) { field.text[it] }
                val first = owned(fields[0])
                val valid = first.any { !it.isWhitespace() }
                if (valid) finish(first)
                else {
                    first.fill('\u0000')
                    dialog.showError(fields.last(), activity.getString(R.string.recovery_secret_dialog_enter_your_recovery_secret))
                }
            }
        }
    }

}

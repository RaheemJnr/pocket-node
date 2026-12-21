package com.rjnr.pocketnode.data.wallet

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent state of a Recovery screen restore that has not finished.
 *
 * Wallet ids remain unverified after missing keys or failed authentication. An
 * authenticated, verified read of the wallet's key removes its id, as does removing the
 * wallet or completing recovery; merely entering the dashboard in read-only mode does
 * not clear this state. Pending legacy cleanup is
 * tracked by the vault row, not here: a wallet that works but still has old backup
 * copies is listed in Recovery without being unverified.
 *
 * Plain (not encrypted) app prefs: it holds only wallet ids and a flag.
 */
@Singleton
class RecoveryStateStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun isIncomplete(): Boolean = prefs.getBoolean(KEY_INCOMPLETE, false)

    fun markIncomplete() {
        prefs.edit().putBoolean(KEY_INCOMPLETE, true).commit()
    }

    /** Wallets whose key rows were written by the restore but not verified yet. */
    fun unverifiedWalletIds(): Set<String> =
        prefs.getStringSet(KEY_UNVERIFIED, emptySet())?.toSet() ?: emptySet()

    fun addUnverified(walletId: String) {
        prefs.edit().putStringSet(KEY_UNVERIFIED, unverifiedWalletIds() + walletId).commit()
    }

    fun removeUnverified(walletId: String) {
        if (walletId !in unverifiedWalletIds()) return
        prefs.edit().putStringSet(KEY_UNVERIFIED, unverifiedWalletIds() - walletId).commit()
    }

    /** Recovery is complete: drop the marker and the unverified set. */
    fun clear() {
        prefs.edit().remove(KEY_INCOMPLETE).remove(KEY_UNVERIFIED).commit()
    }

    private companion object {
        const val PREFS_NAME = "recovery_state"
        const val KEY_INCOMPLETE = "recovery_incomplete"
        const val KEY_UNVERIFIED = "unverified_wallet_ids"
    }
}

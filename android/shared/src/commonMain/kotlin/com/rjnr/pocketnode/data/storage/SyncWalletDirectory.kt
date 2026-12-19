package com.rjnr.pocketnode.data.storage

import kotlin.concurrent.Volatile

/**
 * The iOS wallet list as the shared sync code sees it: a snapshot Swift pushes
 * in, never a store of its own.
 *
 * iOS keeps its wallet list in `wallet.json` (`Services/Wallet/WalletStore.swift`),
 * the one source of truth, including which wallet is active. Swift cannot
 * implement [WalletRegistry.allWallets] itself (a Swift type cannot satisfy a
 * `suspend` member), so after every successful read of that file it hands the
 * whole list here through [replace], and the registry answers from it.
 *
 * One instance is shared by `SyncCoordinator`, `LedgerReader` and
 * `SingleWalletSyncService`, so registration, the self-transfer and gap-limit
 * reads, and the poll's progress fan-out all see the same wallets.
 *
 * [allWallets] answers EVERY wallet. Which of them take part in a registration
 * is the registration context's decision (`SyncContext.includeWallet`), not
 * this class's.
 *
 * No locks: the snapshot is one immutable value behind a `@Volatile`
 * reference, replaced wholesale, so a reader sees the previous list or the
 * next one and never half of each. That also keeps it safe to read under the
 * coordinator's registration lock, which must stay a leaf.
 *
 * Android never uses this; `RoomWalletRegistry` reads the real `wallets` table.
 */
class SyncWalletDirectory : WalletRegistry {

    /** The wallets and the id of the active one, as of the last [replace]. */
    data class Snapshot(
        val wallets: List<WalletRecord>,
        val activeWalletId: String,
    )

    @Volatile
    private var snapshot = Snapshot(emptyList(), "")

    /**
     * Replace the whole list.
     *
     * Refuses (answers false and keeps the previous snapshot) a list with an
     * empty or blank id, a duplicate id, or an [activeWalletId] that is not in
     * it. Never throws: Swift calls it, and a Kotlin exception crossing into
     * Swift from a non-`@Throws` function terminates the app.
     */
    fun replace(wallets: List<WalletRecord>, activeWalletId: String): Boolean {
        val ids = wallets.map { it.walletId }
        if (ids.any { it.isBlank() }) return false
        if (ids.toSet().size != ids.size) return false
        if (activeWalletId !in ids) return false
        snapshot = Snapshot(wallets.toList(), activeWalletId)
        return true
    }

    /**
     * Forget every wallet: the snapshot an iOS erase leaves (Forgot PIN).
     * The next [replace] is a first list again. Android never calls it.
     */
    fun clear() {
        snapshot = Snapshot(emptyList(), "")
    }

    /** The current snapshot. */
    fun current(): Snapshot = snapshot

    /** Whether [walletId] is in the current list. Exact match, never case-folded. */
    fun contains(walletId: String): Boolean = snapshot.wallets.any { it.walletId == walletId }

    override suspend fun allWallets(): List<WalletRecord> = snapshot.wallets
}

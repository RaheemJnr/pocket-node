package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.storage.ContactRow
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.util.redactAddress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf

/**
 * Validation and lifecycle wrapper around [ContactStore] for the address book
 * (#191).
 *
 * ## Responsibilities
 *
 * - Normalize and validate user input (name length, address parseability,
 *   network agreement with the active wallet, duplicate detection).
 * - Report validation outcomes as a sealed [ContactWriteResult] carrying a
 *   [ContactError], so call-site error handling stays exhaustive and bridges
 *   to Swift (Kotlin `Result` does not).
 * - Bump `lastUsedAt` / `useCount` after a successful send via
 *   [markUsed], driving the smart-suggestion ranking that the Send
 *   picker reads through [recentlyUsed].
 *
 * The repository is wallet-aware: scope decisions are made from
 * [activeWalletId]. Callers do not need to supply walletId.
 *
 * Constructor params only, so both platforms wire it by hand: Android over
 * `RoomContactStore`, iOS over [RoomKmpContactStore].
 */
class ContactRepository(
    private val store: ContactStore,
    private val activeWalletId: () -> String?,
    private val logger: Logger,
    private val clock: Clock,
    private val newId: () -> String,
) {

    sealed class ContactError(message: String) : Exception(message) {
        object InvalidAddress : ContactError("Address cannot be decoded")
        data class WrongNetwork(val expected: NetworkType, val actual: NetworkType) :
            ContactError("Address is on $actual but active network is $expected")
        data class DuplicateAddress(val existingId: String) :
            ContactError("Address already saved as contact $existingId")
        object InvalidName : ContactError("Name must be 1-64 characters")
        object NotesTooLong : ContactError("Notes must be 256 characters or fewer")
        object NoActiveWallet : ContactError("No active wallet to scope contact to")
        data class NotFound(val id: String) : ContactError("Contact $id not found")
    }

    fun observe(): Flow<List<ContactRow>> {
        val walletId = activeWalletId()
        return if (walletId.isNullOrEmpty()) flowOf(emptyList())
        else store.observeAll(walletId)
    }

    /**
     * Snapshot of every contact visible to the active wallet, sorted by
     * name. Differs from [observe] in that callers get a single
     * suspending read rather than a Flow, useful for one-shot UI
     * loads like the Send picker sheet.
     */
    @Throws(Throwable::class)
    suspend fun listAll(): List<ContactRow> {
        val walletId = activeWalletId()?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        return store.observeAll(walletId).firstOrNull() ?: emptyList()
    }

    @Throws(Throwable::class)
    suspend fun get(id: String): ContactRow? = store.getById(id)

    @Throws(Throwable::class)
    suspend fun getByAddress(address: String): ContactRow? =
        store.getByAddress(address)

    /**
     * Add a new contact. Validation order:
     *
     * 1. Name length (cheapest)
     * 2. Notes length
     * 3. Address parseability via [AddressUtils.getNetwork] (canonical
     *    bech32 check)
     * 4. Network agreement with the active wallet's network: refuses a
     *    mainnet address on testnet and vice versa
     * 5. Duplicate-address check across the user's contacts (regardless
     *    of wallet scope). If a contact already exists for this
     *    address, the UI offers an "update existing" flow rather than
     *    silently shadowing it.
     * 6. Wallet scope: a scoped contact needs an active wallet.
     */
    @Throws(Throwable::class)
    suspend fun add(
        name: String,
        address: String,
        notes: String? = null,
        tags: List<String>? = null,
        scopedToActiveWallet: Boolean = true,
        activeNetwork: NetworkType,
    ): ContactWriteResult {
        return try {
            val trimmedName = name.trim()
            if (trimmedName.isEmpty() || trimmedName.length > 64) throw ContactError.InvalidName
            val trimmedNotes = notes?.trim()?.ifEmpty { null }
            if (trimmedNotes != null && trimmedNotes.length > 256) throw ContactError.NotesTooLong

            // getNetwork wraps the full bech32m decode. If it returns a
            // non-null NetworkType, the payload + checksum are valid; we
            // don't need a second decode pass.
            val addressNetwork = AddressUtils.getNetwork(address)
                ?: throw ContactError.InvalidAddress
            if (addressNetwork != activeNetwork) {
                throw ContactError.WrongNetwork(expected = activeNetwork, actual = addressNetwork)
            }

            store.getByAddress(address)?.let { existing ->
                throw ContactError.DuplicateAddress(existing.id)
            }

            val walletId = if (scopedToActiveWallet) {
                activeWalletId()?.takeIf { it.isNotEmpty() }
                    ?: throw ContactError.NoActiveWallet
            } else null

            val stamp = clock.nowMs()
            val row = ContactRow(
                id = newId(),
                walletId = walletId,
                name = trimmedName,
                address = address,
                network = addressNetwork.name.lowercase(),
                notes = trimmedNotes,
                tags = tags?.joinToString(","),
                createdAt = stamp,
                updatedAt = stamp,
                lastUsedAt = null,
                useCount = 0,
            )
            store.insert(row)
            ContactWriteResult.Success(row)
        } catch (e: ContactError) {
            ContactWriteResult.Failure(e)
        }
    }

    /**
     * Update mutable fields on an existing contact. Address and walletId
     * are immutable: to change either, delete and re-create. This
     * keeps `useCount` / `lastUsedAt` history pegged to the address
     * rather than the label.
     *
     * Notes contract: `null` keeps the existing notes; a non-null value is
     * trimmed and replaces them, and a blank value clears the note (stored as
     * null). `name` and `tags`: `null` keeps the existing value.
     */
    @Throws(Throwable::class)
    suspend fun update(
        id: String,
        name: String?,
        notes: String?,
        tags: List<String>?,
    ): ContactWriteResult {
        return try {
            val existing = store.getById(id) ?: throw ContactError.NotFound(id)
            val newName = name?.trim() ?: existing.name
            if (newName.isEmpty() || newName.length > 64) throw ContactError.InvalidName
            val newNotes = if (notes == null) existing.notes else notes.trim().ifEmpty { null }
            if (newNotes != null && newNotes.length > 256) throw ContactError.NotesTooLong

            val updated = existing.copy(
                name = newName,
                notes = newNotes,
                tags = tags?.joinToString(",") ?: existing.tags,
                updatedAt = clock.nowMs(),
            )
            store.update(updated)
            ContactWriteResult.Success(updated)
        } catch (e: ContactError) {
            ContactWriteResult.Failure(e)
        }
    }

    @Throws(Throwable::class)
    suspend fun delete(id: String): ContactWriteResult {
        return try {
            val existing = store.getById(id) ?: throw ContactError.NotFound(id)
            store.delete(existing)
            ContactWriteResult.Success(existing)
        } catch (e: ContactError) {
            ContactWriteResult.Failure(e)
        }
    }

    /**
     * Substring search (case-insensitive, infix). Empty query returns
     * empty list: the UI shows recent contacts in that state instead.
     */
    @Throws(Throwable::class)
    suspend fun search(query: String): List<ContactRow> {
        val walletId = activeWalletId()?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return store.search(walletId, "%${trimmed}%")
    }

    @Throws(Throwable::class)
    suspend fun recentlyUsed(): List<ContactRow> {
        val walletId = activeWalletId()?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        return store.recentlyUsed(walletId)
    }

    /**
     * Bump usage counters for the contact at [address] if one exists.
     * Silent no-op for unsaved recipients: the post-send "save?"
     * prompt covers that path.
     */
    suspend fun markUsed(address: String) {
        try {
            val match = store.getByAddress(address) ?: return
            store.markUsed(match.id, clock.nowMs())
        } catch (e: Exception) {
            logger.w(TAG, "markUsed failed for address=${address.redactAddress()}", e)
        }
    }

    companion object {
        private const val TAG = "ContactRepository"
    }
}

package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.storage.ContactRow

/**
 * Android-side `Result` views over the shared repository's [ContactWriteResult]
 * writes. A validation failure becomes `Result.failure(ContactError)`, and so
 * does a thrown storage failure, which is what the call sites got before the
 * repository moved to the shared core.
 */
fun ContactWriteResult.toResult(): Result<ContactRow> = when (this) {
    is ContactWriteResult.Success -> Result.success(row)
    is ContactWriteResult.Failure -> Result.failure(error)
}

suspend fun ContactRepository.addResult(
    name: String,
    address: String,
    notes: String? = null,
    tags: List<String>? = null,
    scopedToActiveWallet: Boolean = true,
    activeNetwork: NetworkType,
): Result<ContactRow> = runCatching {
    add(name, address, notes, tags, scopedToActiveWallet, activeNetwork)
}.mapCatching { it.toResult().getOrThrow() }

suspend fun ContactRepository.updateResult(
    id: String,
    name: String?,
    notes: String?,
    tags: List<String>?,
): Result<ContactRow> = runCatching { update(id, name, notes, tags) }
    .mapCatching { it.toResult().getOrThrow() }

suspend fun ContactRepository.deleteResult(id: String): Result<ContactRow> =
    runCatching { delete(id) }.mapCatching { it.toResult().getOrThrow() }

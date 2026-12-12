package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.JniSearchKey
import com.rjnr.pocketnode.data.gateway.models.JniTransactionWithStatus
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.Transaction
import com.rjnr.pocketnode.data.storage.PendingBroadcastRecord
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A different transaction that spent one of a row's inputs, buried deep enough to be final. */
data class InputConflict(val spenderTxHash: String, val blockNumber: Long)

/**
 * Looks for proof that a stuck row can never commit. The only proof accepted is a conflict:
 * one of its input outpoints was spent by ANOTHER transaction that the light client holds as
 * committed, at least [MIN_DEPTH] blocks below the tip, in a range the light client has
 * filtered. Any failure to establish that, for any reason, answers null: absence of proof is
 * never evidence.
 */
fun interface InputConflictProbe {
    suspend fun findConflict(row: PendingBroadcastRecord): InputConflict?

    companion object {
        const val MIN_DEPTH = 24L
    }
}

/**
 * Evidence chain over the reads the light client already exposes (`bridge_core/query.rs`):
 *  1. `get_transaction(prevTxHash)` answers a stored tx; its `outputs[index].lock` is the lock
 *     script of the spent cell (the row only keeps outpoints).
 *  2. `get_scripts` shows how far the light client has filtered that lock script
 *     (`block_number`); the spender must be at or below it.
 *  3. `get_tip_header` gives the tip; the spender must be at least [InputConflictProbe.MIN_DEPTH]
 *     blocks below it.
 *  4. `get_transactions(lock, "desc")` returns only transactions `filter_block` stored from
 *     committed blocks, as `Tx::Ungrouped` entries carrying the full transaction and its
 *     `block_number`. An entry whose transaction is not the row's own and whose inputs contain
 *     the outpoint is the spender.
 */
class LightClientInputConflictProbe(
    private val lightClient: LightClientApi,
    private val queryContext: CoroutineContext,
    private val logger: Logger,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) : InputConflictProbe {

    override suspend fun findConflict(row: PendingBroadcastRecord): InputConflict? = withContext(queryContext) {
        try {
            probe(row)
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            logger.w(TAG, "Conflict probe for ${row.txHash} unavailable: ${e.message.orEmpty().take(200)}")
            null
        }
    }

    private fun probe(row: PendingBroadcastRecord): InputConflict? {
        val tx = json.decodeFromString<Transaction>(row.signedTxJson)
        val tip = lightClient.getTipHeader()?.let { json.decodeFromString<JniHeaderView>(it).number.hexToLong() } ?: return null
        val filtered = lightClient.getScripts()?.let { json.decodeFromString<List<JniScriptStatus>>(it) } ?: return null
        for (input in tx.cellInputs) {
            val out = input.previousOutput
            val prev = lightClient.getTransaction(out.txHash)
                ?.let { json.decodeFromString<JniTransactionWithStatus>(it) }?.transaction ?: continue
            val lock = prev.outputs.getOrNull(out.index.hexToInt() ?: continue)?.lock ?: continue
            val progress = filtered.firstOrNull { it.scriptType == "lock" && it.script == lock }
                ?.blockNumber?.hexToLong() ?: continue
            val searchKey = json.encodeToString(JniSearchKey(script = lock, withData = false))
            var cursor: String? = null
            pages@ for (page in 0 until MAX_PAGES) {
                val raw = lightClient.getTransactions(searchKey, "desc", PAGE_SIZE, cursor) ?: break
                val result = json.decodeFromString<JniPagination<JniTxWithCell>>(raw)
                for (entry in result.objects) {
                    val block = entry.blockNumber.hexToLong() ?: continue
                    if (block < row.submittedAtTipBlock - SCAN_BACK_BLOCKS) break@pages
                    if (entry.ioType != "input" || entry.transaction.hash.equals(row.txHash, ignoreCase = true)) continue
                    val spends = entry.transaction.inputs.any {
                        it.previousOutput.txHash.equals(out.txHash, ignoreCase = true) && it.previousOutput.index.hexToInt() == out.index.hexToInt()
                    }
                    if (spends && block <= progress && block + InputConflictProbe.MIN_DEPTH <= tip) {
                        return InputConflict(entry.transaction.hash, block)
                    }
                }
                if (result.objects.size < PAGE_SIZE) break
                cursor = result.lastCursor?.takeIf { it.isNotEmpty() } ?: break
            }
        }
        return null
    }

    private fun String.hexToLong(): Long? = removePrefix("0x").toLongOrNull(16)
    private fun String.hexToInt(): Int? = removePrefix("0x").toIntOrNull(16)

    companion object {
        private const val TAG = "InputConflictProbe"
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 5
        /** Spenders far older than the send are not searched; not finding one is just no proof. */
        private const val SCAN_BACK_BLOCKS = 1_000L
    }
}

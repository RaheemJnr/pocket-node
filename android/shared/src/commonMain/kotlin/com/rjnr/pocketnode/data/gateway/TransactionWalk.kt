package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Shared, unit-testable core of the light-client paginated read paths.
 *
 * The #386/#388 bug class — verified independently by a Nervos tester
 * (yanli): "the actual trigger is the fixed first-page limit of 100
 * cells/transactions; a 200-cell mock reproduces it deterministically" — was
 * computing balance / spent-set / transaction net from a SINGLE page. A
 * transaction whose cell interactions straddle the 100-item boundary was then
 * scored from partial data: wrong amount, sometimes wrong direction.
 *
 * The fix is the discipline these helpers encode: walk every page to
 * completion FIRST ([walkAllPages]), then compute over the complete set
 * ([netShannonsByTx], [spentOutpointsOf]). Kept free of JNI/Room so the walk
 * and the computations can be tested with a mock page source (TransactionWalkTest)
 * rather than only through the ~20-dependency GatewayRepository.
 */

/** Transport outcome only. [complete] never proves canonical membership or restore coverage. */
data class WalkResult<T>(
    val items: List<T>,
    val pagesWalked: Int,
    val hitCap: Boolean,
    /** Transport exhaustion only; never canonical chain or restore-horizon evidence. */
    val complete: Boolean = false,
)

/**
 * Walk a cursor-paginated light-client read to completion. [fetchPage] returns
 * one decoded page for the given cursor (null on JNI failure). Stops on: null
 * page, empty page, a short page (`size < pageLimit` ⇒ last page), an empty
 * cursor, or the [maxPages] runaway guard.
 */
suspend fun <T> walkAllPages(
    pageLimit: Int,
    maxPages: Int,
    /** When true, a null page (the first included) throws [PartialLedgerReadException]: an empty or partial set must not be mistaken for a complete one. */
    failOnLostPage: Boolean = false,
    fetchPage: suspend (cursor: String?) -> JniPagination<T>?,
): WalkResult<T> {
    val all = mutableListOf<T>()
    var cursor: String? = null
    var pages = 0
    while (pages < maxPages) {
        // A page is a blocking native read that does not itself check for
        // cancellation: stop between pages so a cancelled caller (shutdown,
        // a closed screen) never waits out the remaining pages.
        currentCoroutineContext().ensureActive()
        val page = fetchPage(cursor) ?: if (failOnLostPage) {
            throw PartialLedgerReadException("transaction history")
        } else break
        all.addAll(page.objects)
        pages++
        if (page.objects.size < pageLimit) return WalkResult(all, pages, false, true)
        if (page.lastCursor.isNullOrEmpty()) return WalkResult(all, pages, false, false)
        cursor = page.lastCursor
    }
    return WalkResult(all, pages, pages >= maxPages)
}

/**
 * Walk a NEWEST-FIRST (`desc`) light-client read only as far as [watermark]: stop at the first row
 * whose block is at or below it, and keep just the rows above it. Rows come back ordered by
 * (block, tx index, io index), so every row of a block sits together and every row at or below the
 * watermark sits after every row above it.
 *
 * The result never splits a block. Rows are only ever dropped from the tail by whole blocks:
 * - reaching a row at or below the watermark ends the walk with [WalkResult.complete] true and
 *   every row of every block above it;
 * - a short page ends it the same way (the whole history is shorter than the watermark reaches);
 * - a failed page, a row whose block number is unreadable ([blockOf] answers a negative number), an
 *   empty cursor on a full page, or the [maxPages] cap ends it with `complete` false, and the last block read is dropped because its remaining rows may be on the next page
 *   ([WalkResult.hitCap] is true only for the cap).
 *
 * A caller that needs a transaction's complete interaction set must treat an incomplete result as
 * "no answer", not as a short list.
 */
suspend fun <T> walkUntil(
    pageLimit: Int,
    maxPages: Int,
    watermark: Long,
    blockOf: (T) -> Long,
    fetchPage: suspend (cursor: String?) -> JniPagination<T>?,
): WalkResult<T> {
    val kept = mutableListOf<T>()
    var cursor: String? = null
    var pages = 0

    fun withoutLastBlock(): List<T> {
        if (kept.isEmpty()) return kept
        val last = blockOf(kept.last())
        return kept.dropLastWhile { blockOf(it) == last }
    }

    while (pages < maxPages) {
        val page = fetchPage(cursor) ?: return WalkResult(withoutLastBlock(), pages, false, false)
        pages++
        for (item in page.objects) {
            val block = blockOf(item)
            // An unreadable block number must not read as "at or below the watermark".
            if (block < 0) return WalkResult(withoutLastBlock(), pages, false, false)
            if (block <= watermark) return WalkResult(kept, pages, false, true)
            kept.add(item)
        }
        if (page.objects.size < pageLimit) return WalkResult(kept, pages, false, true)
        if (page.lastCursor.isNullOrEmpty()) return WalkResult(withoutLastBlock(), pages, false, false)
        cursor = page.lastCursor
    }
    return WalkResult(withoutLastBlock(), pages, true, false)
}

/**
 * The light client returns one entry per cell interaction, each carrying the
 * FULL transaction, so a tx spending K of our cells arrives K times and used to
 * cost ~K^2 once every page was retained. This makes every interaction of one
 * tx point at a single shared object, and drops the fields no history reader
 * looks at (witnesses, outputs_data, cell_deps). Inputs, outputs and
 * header_deps, the only fields read on these paths, are kept as-is. [seen] is
 * local to one walk.
 */
fun JniPagination<JniTxWithCell>.sharingTransactions(
    seen: MutableMap<String, JniTransactionView>,
): JniPagination<JniTxWithCell> = copy(
    objects = objects.map { i ->
        i.copy(
            transaction = seen.getOrPut(i.transaction.hash) {
                i.transaction.copy(cellDeps = emptyList(), outputsData = emptyList(), witnesses = emptyList())
            },
        )
    },
)

/**
 * Walk every page like [walkAllPages] but fold each page into [onPage] and drop
 * it, so only a per-interaction placeholder is retained. Same stop rules.
 */
suspend fun walkAllPagesStreaming(
    pageLimit: Int,
    maxPages: Int,
    onPage: (List<JniTxWithCell>) -> Unit,
    failOnLostPage: Boolean = false,
    fetchPage: suspend (cursor: String?) -> JniPagination<JniTxWithCell>?,
): WalkResult<Unit> = walkAllPages(pageLimit, maxPages, failOnLostPage) { c ->
    fetchPage(c)?.let { page ->
        onPage(page.objects)
        JniPagination(objects = page.objects.map { }, lastCursor = page.lastCursor)
    }
}

/**
 * Net shannon flow per transaction hash over a COMPLETE interaction set:
 * Σ(our output capacities) − Σ(our input capacities). Positive = received,
 * negative = sent. Correct only when [interactions] is the full walk — the
 * whole point of the #388 fix.
 */
fun netShannonsByTx(interactions: List<JniTxWithCell>): Map<String, Long> {
    val sums = HashMap<String, Long>()
    interactions.forEach { i ->
        val cap = i.ioCapacity.removePrefix("0x").toLongOrNull(16) ?: 0L
        val delta = if (i.ioType == "output") cap else -cap
        sums[i.transaction.hash] = (sums[i.transaction.hash] ?: 0L) + delta
    }
    return sums
}

/** Every spent outpoint referenced by the inputs across a complete interaction set. */
fun spentOutpointsOf(interactions: List<JniTxWithCell>): Set<String> = buildSet {
    interactions.forEach { txWithCell ->
        txWithCell.transaction.inputs.forEach { input ->
            add("${input.previousOutput.txHash}:${input.previousOutput.index}")
        }
    }
}

package com.rjnr.pocketnode.data.gateway

/**
 * Read-path null classification (#365 follow-up).
 *
 * The light client returns `null` from a query for two very different
 * reasons, and the caller can't tell them apart from the null alone:
 *
 *  1. It hasn't reported a tip header yet — cold start, still starting up,
 *     or mid-restart. Any read is expected to be empty; the user just needs
 *     to wait.
 *  2. It IS up (a tip is present) but this one read came back empty — a
 *     transient RPC hiccup worth a retry.
 *
 * Before this, both threw the same "native returned null" text, which
 * `mapSendErrorMessage` fell through to the reopen-the-app copy — actionable,
 * but wrong when the node was merely still syncing. This produces a message
 * whose wording routes correctly:
 *  - not ready -> contains "light client not ready" -> "still starting up"
 *  - ready     -> names the [operation] so the next bug report is diagnosable.
 *
 * Pure so it's unit-testable without JNI; the readiness probe stays at the
 * call site.
 */
fun readPathNullMessage(operation: String, lightClientReady: Boolean): String =
    if (!lightClientReady) {
        "light client not ready (no tip yet) while trying to $operation"
    } else {
        "Failed to $operation - light client returned no data (transient); please try again"
    }

/**
 * A cursor walk lost a page AFTER its first one (a busy or restarting bridge).
 * The pages already read are a partial set, and planning a send or quoting a
 * balance over a partial set gives a false "insufficient balance" or a wrong
 * fee, so the walk throws instead of returning what it has. Nothing is marked
 * Failed because of it; callers show the same transient "try again" copy as a
 * null first page.
 */
class PartialLedgerReadException(operation: String) :
    Exception(readPathNullMessage(operation, lightClientReady = true))

/**
 * A user-facing read (Review, MAX) waited longer than its bound for the shared
 * spendable-cells walk. The walk keeps running for other waiters; this caller
 * gets the transient "try again" copy and nothing is marked Failed.
 */
class SpendableReadTimeoutException :
    Exception(readPathNullMessage("read your spendable cells in time", lightClientReady = true))

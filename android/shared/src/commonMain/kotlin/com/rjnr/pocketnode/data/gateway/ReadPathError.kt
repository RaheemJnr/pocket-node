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
 * `classifySendError` fell through to the reopen-the-app copy, which is actionable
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
 * A cursor walk lost a page (a busy or restarting bridge), or hit its page cap
 * before the end. The pages already read are a partial set, and planning a send or quoting a
 * balance over a partial set gives a false "insufficient balance" or a wrong
 * fee, so the walk throws instead of returning what it has. Nothing is marked
 * Failed because of it. The text starts with "Failed to get cells" so both
 * send-error mappers show the existing "could not fetch your available funds"
 * copy.
 */
class PartialLedgerReadException(what: String) :
    Exception("Failed to get cells - the $what read was cut short (transient); please try again")

/**
 * The wallet holds more cells than one walk reads, so a "maximum" computed from them would be a partial figure
 * with no warning. Ordinary sends still work on the partial live set; only MAX-style quotes refuse. The
 * shared classifier maps this text to `SendErrorKey.WALLET_TOO_LARGE_FOR_MAX`, which each platform shows localized.
 */
class WalletTooLargeForMaxException :
    Exception("This wallet has too many coins to calculate the maximum. Enter an amount instead.")

/**
 * A user-facing read (Review, MAX) waited longer than its bound for the shared
 * spendable-cells walk. The walk keeps running for other waiters; this caller
 * gets the transient copy and nothing is marked Failed. The text contains
 * "sync" so both send-error mappers show the existing "wallet is still
 * syncing, please wait" copy.
 */
class SpendableReadTimeoutException :
    Exception("Still syncing: your spendable cells were not read in time (transient); please try again")

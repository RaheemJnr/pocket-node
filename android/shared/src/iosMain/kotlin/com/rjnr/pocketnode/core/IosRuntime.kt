package com.rjnr.pocketnode.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlin.coroutines.CoroutineContext

/**
 * The iOS context for blocking calls: light-client reads and the price request.
 *
 * `Dispatchers.IO` exists on Kotlin/Native (kotlinx-coroutines 1.7 and later, as the
 * `kotlinx.coroutines.IO` extension) but
 * not in `commonMain`, so the shared classes take it as a `queryContext`
 * parameter; Android passes it from `SharedModule`, and this is the iOS
 * counterpart for Swift, which cannot spell it.
 *
 * Without it every blocking native call (`get_cells`, `get_transactions`, ...)
 * parks one of the roughly core-count threads of `Dispatchers.Default`, which
 * also runs Room and coroutine resumption, and starves them.
 *
 * Use it for blocking calls only. Room's own query context and the UI-facing
 * scopes stay on [SharedRuntime.defaultContext].
 */
object IosRuntime {

    /** `Dispatchers.IO`, for `queryContext` parameters. */
    val ioContext: CoroutineContext = Dispatchers.IO

    /** The same dispatcher, typed as one, for `BroadcastWatchdog`. */
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
}

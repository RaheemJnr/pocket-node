package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.HistoryRecoveryRoomDao
import com.rjnr.pocketnode.data.storage.SyncStartStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.storage.WalletBlockHint
import com.rjnr.pocketnode.data.storage.walletOwnStarts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/**
 * The block a wallet resumes syncing from, and why ([reason] is one of the
 * `REASON_` constants on [SyncPositions]).
 */
data class ResumeStart(val block: Long, val reason: String)

/**
 * How a mode start was arrived at, which decides whether it may go below the
 * start a wallet has recorded.
 */
enum class ModeStartKind {
    /** Full history or a chosen height: the lower of it and the recorded start wins. */
    CHOSEN,

    /** Counted back from the tip (Recent, New): used only when no start is recorded. */
    FROM_TIP,

    /** [FROM_TIP] before any tip is known, so only a stand-in (0 on testnet): used only when nothing else is. */
    NO_TIP,
}

/**
 * What a resume decision means for the wallet's recorded start. [seed] is the
 * start to record for a wallet that has none (null: record nothing). Unless
 * [genesisAllowed] (Full history, or a chosen height of 0) a resume from 0 or 1
 * never lowers a recorded start.
 */
data class ResumePlan(val seed: Long?, val genesisAllowed: Boolean)

/**
 * The one rule for where a wallet resumes syncing (sync diet step 4, K2).
 * Every registration path, the BALANCED filter, the upgrade rescan check and
 * the sub-account adopt use it, in this order:
 *
 *  1. the light client's sync record, when proven (a floor and a `synced_to`):
 *     the lower of `synced_to` and the script's `get_scripts` cursor, or
 *     `synced_to` alone when the script is not registered;
 *  2. the cursor, when there is no proven record;
 *  3. the wallet's own start: the lowest of its start choice
 *     ([SyncStartStore]), its earliest archived or cached transaction and its
 *     earliest archived DAO deposit (each minus a margin), and its mode start
 *     when that start was chosen ([ModeStartKind]);
 *  4. the mode start, when nothing above is known.
 *
 * A mode start counted back from the tip is left out of step 3 once a start is
 * recorded: the recorded start wins, so a wallet synced near the tip does not
 * rescan the whole window. Transaction and deposit hints still lower it. Before
 * any tip is known it is only a stand-in and is used in step 4 alone.
 *
 * There is no saved sync point any more (sync diet step 4, K4): the migration
 * that dropped it folded it into the start choice, so its coverage is kept as
 * a start, never as a resume position.
 *
 * Too low only costs a slower rescan, too high hides funds. The record, the
 * cursor, the history hints and a chosen mode start can only lower a start.
 * The one exception to "lowest wins" is a mode start counted from the tip: a
 * recorded start above it wins, because that start is what the wallet was
 * really registered from.
 *
 * The record is read fresh at decision time (one `get_sync_state`
 * call), never from [SyncStateCache], which can be higher than the truth after
 * a reorg lowering or a rescan the user asked for. A read that fails or is
 * unproven falls through to the next step and is never retried.
 *
 * A script the light client reports `history_unseeded` claims no coverage, so
 * neither its record nor its cursor count: it registers from
 * its own start, never above its cursor.
 *
 * Log lines carry the wallet's internal id only, never a script or address.
 */
class SyncPositions(
    private val lightClient: LightClientApi,
    private val syncStartStore: SyncStartStore,
    private val transactionStore: TransactionStore,
    private val historyRecovery: HistoryRecoveryRoomDao?,
    private val logger: Logger,
    private val queryContext: CoroutineContext = Dispatchers.Default,
    // The caller's reader (SyncCoordinator passes its own), so an old native
    // library without get_sync_state is probed and logged once per process.
    private val reader: SyncStateReader = SyncStateReader(lightClient, logger, queryContext),
) {

    private val json = Json { ignoreUnknownKeys = true }

    @OptIn(ExperimentalAtomicApi::class)
    private val loggedFallbacks = AtomicReference(emptySet<String>())

    /**
     * Where [walletId], whose lock script is [script], resumes on [network].
     * Reads the script's cursor and its sync record now. [modeStart] is the
     * start its sync mode gives (0 for Full history) and [modeStartKind] how it
     * was arrived at. Logs the decision once.
     */
    @Throws(Throwable::class)
    suspend fun resumeStart(
        walletId: String,
        network: NetworkType,
        script: Script,
        modeStart: Long,
        modeStartKind: ModeStartKind = ModeStartKind.CHOSEN,
    ): ResumeStart =
        when (val registration = readRegistration(script)) {
            RegistrationRead.Failed ->
                resumeStartWithoutScripts(walletId, network, script, modeStart, modeStartKind)
            RegistrationRead.NotRegistered -> resumeStartFrom(
                walletId, network, script, modeStart, freshRead = null, cursor = null, unseeded = false,
                modeStartKind = modeStartKind,
            )
            is RegistrationRead.Registered -> resumeStartFrom(
                walletId, network, script, modeStart,
                freshRead = null,
                cursor = registration.cursor,
                unseeded = registration.unseeded,
                modeStartKind = modeStartKind,
            )
        }

    /**
     * [resumeStart] when the `get_scripts` read failed: no cursor to cap the
     * record with, and no way to tell whether the script is unseeded. Resumes
     * from the proven `synced_to`; own start when it is not known.
     */
    private suspend fun resumeStartWithoutScripts(
        walletId: String,
        network: NetworkType,
        script: Script,
        modeStart: Long,
        modeStartKind: ModeStartKind,
    ): ResumeStart {
        val syncedTo = provenSyncedTo(walletId, script.args, reader.readLock(script.args))
        val chosen = if (syncedTo != null) {
            // A genesis record: same rule as in [resumeStartFrom].
            ResumeStart(
                if (syncedTo == 0L && !genesisAllowed(modeStart, modeStartKind)) 1L else syncedTo,
                REASON_RECORD,
            )
        } else {
            ownStart(walletId, network, modeStart, modeStartKind, cap = null)
        }
        logger.i(TAG, "resume start wallet=$walletId reason=${chosen.reason} block=${chosen.block} get_scripts=failed")
        return chosen
    }

    /**
     * [resumeStart] for a caller that already read, in this same decision,
     * the script's [cursor] (null when not registered, never a transient 0)
     * and possibly the sync record ([freshRead]: a `get_sync_state` read made
     * for this decision, never a cached one; null reads it here). [unseeded]
     * when the light client reports the script `history_unseeded`; [cursor] is
     * then its native cursor and caps the start.
     */
    @Throws(Throwable::class)
    suspend fun resumeStartFrom(
        walletId: String,
        network: NetworkType,
        script: Script,
        modeStart: Long,
        freshRead: SyncStateResult?,
        cursor: Long?,
        unseeded: Boolean,
        modeStartKind: ModeStartKind = ModeStartKind.CHOSEN,
        onPlan: (ResumePlan) -> Unit = {},
    ): ResumeStart {
        val read = if (unseeded) null else freshRead ?: reader.readLock(script.args)
        val position = if (unseeded) null else position(walletId, script.args, read, cursor)
        val genesisAllowed = genesisAllowed(modeStart, modeStartKind)
        val chosen = if (position != null) {
            // A proven record at genesis (nothing scanned yet):
            // a 0 is "no progress" to every caller, which would resolve it to
            // the mode start. Any other mode resumes from block 1 instead.
            if (position.block == 0L && !genesisAllowed) position.copy(block = 1L) else position
        } else {
            ownStart(walletId, network, modeStart, modeStartKind, cap = if (unseeded) cursor else null)
        }
        logger.i(TAG, "resume start wallet=$walletId reason=${chosen.reason} block=${chosen.block}")
        val floor = (read as? SyncStateResult.Ok)?.state?.lockRecord(script.args)?.floor
        onPlan(ResumePlan(seedStart(floor, modeStart, modeStartKind, chosen.block), genesisAllowed))
        return chosen
    }

    private fun genesisAllowed(modeStart: Long, modeStartKind: ModeStartKind): Boolean =
        modeStartKind == ModeStartKind.CHOSEN && modeStart == 0L

    /**
     * The start to record for a wallet with none: where its coverage begins,
     * never where it resumes. That is the record's [floor], else the mode
     * start once known. Never above [resume] (a New wallet's mode start is the
     * tip), except that a resume from 0 or 1 is no evidence against the mode
     * start.
     */
    private fun seedStart(floor: Long?, modeStart: Long, modeStartKind: ModeStartKind, resume: Long): Long? {
        val start = when {
            floor != null -> minOf(floor, resume)
            modeStartKind == ModeStartKind.NO_TIP -> return null
            else -> minOf(modeStart, if (resume > 1L) resume else modeStart)
        }
        return if (start == 0L && !genesisAllowed(modeStart, modeStartKind)) 1L else start
    }

    /**
     * How far [walletId] has really synced on [network]: steps 1 and 2 of the
     * rule (record, cursor), reading the cursor and the
     * record now. Null when none of them is known, and for a script the light
     * client reports `history_unseeded`: it claims no coverage, exactly as in
     * [resumeStartFrom]. Also null when the `get_scripts` read failed: a
     * record with no cursor to cap it could claim more than the scan covers.
     * A script that is simply not registered is measured by its record alone.
     * Does not log the decision.
     */
    @Throws(Throwable::class)
    suspend fun syncPosition(walletId: String, network: NetworkType, script: Script): ResumeStart? {
        val cursor = when (val registration = readRegistration(script)) {
            RegistrationRead.Failed -> return null
            RegistrationRead.NotRegistered -> null
            is RegistrationRead.Registered -> if (registration.unseeded) return null else registration.cursor
        }
        return position(walletId, script.args, reader.readLock(script.args), cursor)
    }

    /**
     * Steps 1 and 2 for a caller holding this decision's fresh [read] and
     * [cursor]. Null when neither is known.
     */
    internal fun position(
        walletId: String,
        scriptArgs: String?,
        read: SyncStateResult?,
        cursor: Long?,
    ): ResumeStart? {
        val syncedTo = scriptArgs?.let { provenSyncedTo(walletId, it, read) }
        if (syncedTo != null) {
            return ResumeStart(if (cursor != null) minOf(syncedTo, cursor) else syncedTo, REASON_RECORD)
        }
        return if (cursor != null && cursor > 0L) ResumeStart(cursor, REASON_CURSOR) else null
    }

    /**
     * Step 3, then 4: the lowest of the start choice, the archived and cached
     * transaction hints, the archived DAO deposit hint and [modeStart], never
     * above [cap]. 0 only for Full history; any other genesis start is 1.
     * A [modeStart] counted from the tip stays out once a start is recorded, or
     * while there is no tip; it is then used only when nothing else counts.
     */
    private suspend fun ownStart(
        walletId: String,
        network: NetworkType,
        modeStart: Long,
        modeStartKind: ModeStartKind,
        cap: Long?,
    ): ResumeStart {
        val intent = syncStartStore.get(walletId, network.name)
        val txHints = historyRecovery?.archiveBlockHints(network.name).orEmpty().filter { it.walletId == walletId } +
            listOfNotNull(earliestCachedTxBlock(walletId, network.name)?.let { WalletBlockHint(walletId, "0x" + it.toString(16)) })
        val daoHint = historyRecovery?.daoDepositHints(network.name).orEmpty().firstOrNull { it.walletId == walletId }
        val competes = when (modeStartKind) {
            ModeStartKind.CHOSEN -> true
            ModeStartKind.FROM_TIP -> intent == null
            ModeStartKind.NO_TIP -> false
        }
        val own = walletOwnStarts(
            recordedStarts = intent?.let { mapOf(walletId to it) }.orEmpty(),
            archiveHints = txHints,
            daoHints = daoHint?.let { mapOf(walletId to it.height) }.orEmpty(),
            modeStarts = if (competes) mapOf(walletId to modeStart) else emptyMap(),
        )[walletId] ?: if (competes) 0L else modeStart
        val capped = if (cap != null) minOf(own, cap) else own
        val block = if (capped == 0L && !genesisAllowed(modeStart, modeStartKind)) 1L else capped
        // REASON_MODE means exactly the mode start: a block the cursor cap or
        // the genesis rule moved off it is never labelled mode, so no caller
        // can swap it back for the (higher) mode start.
        return ResumeStart(block, if (block == modeStart) REASON_MODE else REASON_START_CHOICE)
    }

    private suspend fun earliestCachedTxBlock(walletId: String, network: String): Long? = try {
        transactionStore.getBlockNumbers(walletId, network)
            .mapNotNull { it.removePrefix("0x").toLongOrNull(16) }
            .filter { it > 0L }
            .minOrNull()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    @Serializable
    private data class Registered(
        val script: Script,
        @SerialName("script_type") val scriptType: String = "lock",
        @SerialName("block_number") val blockNumber: String = "0x0",
        @SerialName("history_unseeded") val historyUnseeded: Boolean = false,
    )

    /** What one `get_scripts` read says about a script. */
    private sealed interface RegistrationRead {
        /** The read threw, answered null or did not decode: nothing is known. */
        data object Failed : RegistrationRead

        /** The read worked and the script is not in the registered set. */
        data object NotRegistered : RegistrationRead

        /**
         * The script's entry. For an unseeded script [cursor] is its native
         * cursor as reported (it only caps the start); otherwise it is null
         * for a reported 0 (transient: a genesis pass pending).
         */
        class Registered(val cursor: Long?, val unseeded: Boolean) : RegistrationRead
    }

    private suspend fun readRegistration(script: Script): RegistrationRead {
        val raw = try {
            withContext(queryContext) { lightClient.getScripts() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return RegistrationRead.Failed
        return try {
            val entry = json.decodeFromString<List<Registered>>(raw).firstOrNull {
                it.scriptType == "lock" &&
                    it.script.codeHash.equals(script.codeHash, ignoreCase = true) &&
                    it.script.hashType == script.hashType &&
                    it.script.args.equals(script.args, ignoreCase = true)
            } ?: return RegistrationRead.NotRegistered
            val block = entry.blockNumber.removePrefix("0x").toLongOrNull(16)
            if (entry.historyUnseeded) {
                RegistrationRead.Registered(block ?: 0L, unseeded = true)
            } else {
                RegistrationRead.Registered(block?.takeIf { it > 0L }, unseeded = false)
            }
        } catch (e: Exception) {
            RegistrationRead.Failed
        }
    }

    /** `synced_to` of the wallet's proven record, or null (after logging why) when there is none. */
    private fun provenSyncedTo(walletId: String, scriptArgs: String, read: SyncStateResult?): Long? {
        val reason = when (read) {
            null -> FALLBACK_UNAVAILABLE
            is SyncStateResult.RpcError ->
                if (read.code == SyncStateParser.METHOD_NOT_FOUND) FALLBACK_METHOD_MISSING else FALLBACK_RPC_ERROR
            is SyncStateResult.Unavailable -> FALLBACK_UNAVAILABLE
            is SyncStateResult.Ok -> {
                val record = read.state.lockRecord(scriptArgs)
                when {
                    record == null -> FALLBACK_SCRIPT_MISSING
                    record.floor == null -> FALLBACK_FLOOR_NULL
                    record.syncedTo == null -> FALLBACK_SYNCED_TO_NULL
                    else -> return record.syncedTo
                }
            }
        }
        logFallbackOnce(walletId, reason)
        return null
    }

    @OptIn(ExperimentalAtomicApi::class)
    private fun logFallbackOnce(walletId: String, reason: String) {
        val key = "$walletId|$reason"
        while (true) {
            val current = loggedFallbacks.load()
            if (key in current) return
            if (loggedFallbacks.compareAndSet(current, current + key)) break
        }
        logger.i(TAG, "sync record not used wallet=$walletId reason=$reason")
    }

    companion object {
        private const val TAG = "SyncPositions"

        const val REASON_RECORD = "record"
        const val REASON_CURSOR = "cursor"
        const val REASON_START_CHOICE = "start_choice"
        const val REASON_MODE = "mode"

        const val FALLBACK_RPC_ERROR = "rpc_error"
        const val FALLBACK_METHOD_MISSING = "method_missing"
        const val FALLBACK_UNAVAILABLE = "unavailable"
        const val FALLBACK_SCRIPT_MISSING = "script_missing"
        const val FALLBACK_FLOOR_NULL = "floor_null"
        const val FALLBACK_SYNCED_TO_NULL = "synced_to_null"
    }
}

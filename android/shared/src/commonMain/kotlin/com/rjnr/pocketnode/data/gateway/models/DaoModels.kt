package com.rjnr.pocketnode.data.gateway.models

import kotlinx.serialization.Serializable

// -- 7-state enum (modeled after Neuron's getDAOCellStatus.ts) --

enum class DaoCellStatus {
    DEPOSITING,    // deposit tx sent, awaiting confirmation
    DEPOSITED,     // confirmed on-chain, withdraw available
    WITHDRAWING,   // phase 1 tx sent, awaiting confirmation
    LOCKED,        // phase 1 confirmed, lock period not met
    UNLOCKABLE,    // lock period met, ready to unlock
    UNLOCKING,     // phase 2 tx sent, awaiting confirmation
    COMPLETED      // fully unlocked, funds returned
}

// -- Epoch arithmetic --

data class EpochInfo(
    val number: Long,
    val index: Long,
    val length: Long
) {
    val value: Double get() = number + index.toDouble() / length

    companion object {
        /** Parse CKB epoch hex (e.g. "0x7080018000001") into EpochInfo */
        fun fromHex(epochHex: String): EpochInfo {
            val epoch = epochHex.removePrefix("0x").toLong(16)
            val number = epoch and 0xFFFFFFL
            val index = (epoch shr 24) and 0xFFFFL
            val length = (epoch shr 40) and 0xFFFFL
            return EpochInfo(number = number, index = index, length = length)
        }
    }
}

// -- Cycle phase for compensation progress bar --

enum class CyclePhase {
    NORMAL,     // 0-80%
    SUGGESTED,  // 80-95%
    ENDING      // 95-100%
}

fun cyclePhaseFromProgress(progress: Float): CyclePhase = when {
    progress >= 0.95f -> CyclePhase.ENDING
    progress >= 0.80f -> CyclePhase.SUGGESTED
    else -> CyclePhase.NORMAL
}

// -- Per-deposit record --

data class DaoDeposit(
    val outPoint: OutPoint,
    val capacity: Long,                   // deposited shannons
    val status: DaoCellStatus,
    val depositBlockNumber: Long,
    val depositBlockHash: String = "",
    val depositEpoch: EpochInfo? = null,
    val withdrawBlockNumber: Long? = null,
    val withdrawBlockHash: String? = null,
    val withdrawEpoch: EpochInfo? = null,
    val compensation: Long = 0L,          // earned shannons
    val unlockEpoch: EpochInfo? = null,   // earliest epoch for phase 2
    val lockRemainingHours: Int? = null,
    val compensationCycleProgress: Float = 0f,
    val cyclePhase: CyclePhase = CyclePhase.NORMAL,
    val depositTimestamp: Long = 0L,  // Unix millis from block header
    val apc: Double = 0.0,            // annualized per-deposit APC %
    // #332: deposit known from the Room cache but created BEFORE the script's
    // current sync window — the light client cannot see it, so compensation/
    // status may be stale until the user runs a deeper rescan.
    val outsideSyncWindow: Boolean = false,
    // #357: for a WITHDRAWING cell, the outpoints its phase-1 tx consumed. Used
    // to drop the original deposit's stale DEPOSITED entry that the light client
    // still lists for a short window after the withdraw commits (get_cells
    // surfaces the new withdrawing cell before the spent-outpoint filter catches
    // up). Transient — never persisted to dao_cells.
    val recoveryReceiptId: String? = null, // Process-local selection stamp; never stored as authorization.
    val consumedDepositOutPoints: List<OutPoint> = emptyList(),
    // A cached deposit the live read cannot see YET: the scan was incomplete,
    // the sync head is unknown, or the head has not reached the cell's block
    // (a deep rescan rewound it). Listed from this device's records and not
    // actionable until the light client indexes it again. Transient, never
    // persisted to dao_cells.
    val awaitingIndex: Boolean = false,
    // The position was handed back after an earlier withdraw or unlock
    // transaction left the pool and was never confirmed, so the screen shows
    // its normal action plus a line saying it can be tried again. Held in
    // memory for the process, never persisted to dao_cells.
    val earlierTxNotConfirmed: Boolean = false,
    // Listed from this device's saved records before the network has verified
    // them, for display only: no action may ever be offered on it.
    val savedUnverified: Boolean = false,
)

// -- Aggregate overview --

data class DaoOverview(
    val totalLocked: Long = 0L,
    val totalCompensation: Long = 0L,
    val currentApc: Double = 0.0,
    val activeCount: Int = 0,
    val completedCount: Int = 0
)

// -- DAO header field extraction result --

@Serializable
data class DaoFields(
    val c: String,   // total capacity
    val ar: String,  // accumulated rate
    val s: String,   // secondary issuance
    val u: String    // occupied capacity
)

// -- Status determination function --

fun determineDaoStatus(
    isWithdrawingCell: Boolean,
    hasPendingWithdraw: Boolean,
    hasPendingUnlock: Boolean,
    hasPendingDeposit: Boolean,
    currentEpoch: EpochInfo?,
    unlockEpoch: EpochInfo?
): DaoCellStatus = when {
    hasPendingUnlock -> DaoCellStatus.UNLOCKING
    isWithdrawingCell && unlockEpoch != null && currentEpoch != null
        && currentEpoch.value >= unlockEpoch.value -> DaoCellStatus.UNLOCKABLE
    isWithdrawingCell -> DaoCellStatus.LOCKED
    hasPendingWithdraw -> DaoCellStatus.WITHDRAWING
    hasPendingDeposit -> DaoCellStatus.DEPOSITING
    else -> DaoCellStatus.DEPOSITED
}

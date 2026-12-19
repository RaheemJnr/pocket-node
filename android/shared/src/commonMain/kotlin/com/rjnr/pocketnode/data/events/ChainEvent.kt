package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint

/**
 * Something that happened on chain that the user should be told about. A [ChainEventDetector]
 * pass answers the events to post; each one has already been claimed in the store, so posting it
 * is at-most-once.
 *
 * [claimKey] is also the platform notification id, so a repost replaces the earlier notification
 * instead of adding to it. The amounts and outpoints are for tests and logs only: no user-facing
 * text may carry an amount or a wallet name.
 */
sealed class ChainEvent {
    abstract val claimKey: String
    abstract val walletId: String
    abstract val network: NetworkType

    /**
     * CKB arrived. One event folds every new receipt a wallet had in one pass: [txCount]
     * payments totalling [amountShannons]. [claimKey] is the key of the newest receipt in the
     * fold, and [claimKeys] lists all of them.
     */
    data class Received(
        override val claimKey: String,
        override val walletId: String,
        override val network: NetworkType,
        val amountShannons: Long,
        val txCount: Int,
        val claimKeys: List<String>,
    ) : ChainEvent()

    /** A Nervos DAO withdrawal whose lock period has ended and whose cell is still unspent. */
    data class DaoUnlockReady(
        override val claimKey: String,
        override val walletId: String,
        override val network: NetworkType,
        val outPoint: OutPoint,
    ) : ChainEvent()
}

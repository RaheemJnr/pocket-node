package com.rjnr.pocketnode.data.storage

/**
 * The statements that move each wallet's start out of `sync_progress` into
 * `sync_start` and drop `sync_progress` (sync diet step 4, K4). The same text
 * runs in both databases: the Android app's `MIGRATION_22_23` and the shared
 * database's `CORE_MIGRATION_5_6`. Room runs each migration in one
 * transaction.
 *
 * Safe on a database where it half ran or where `sync_progress` is missing:
 * the table is created only if missing, the copy runs only when
 * `sync_progress` exists ([HAS_PROGRESS] answers a row), a start already in
 * `sync_start` is only ever lowered to the copied value ([LOWER_FROM_PROGRESS]),
 * never replaced or raised, and the drop is `IF EXISTS`.
 *
 * The copied start is the lower of the old start choice and the old saved
 * point, so the saved point's coverage is kept as a start (it replaces the
 * resume rule's old legacy step). A saved point of 0 means "unknown" and must
 * not pull the start to genesis; a bare `MIN` with a NULL answers NULL in
 * SQLite, hence the `COALESCE(NULLIF(...))`.
 */
object SyncStartMigration {

    /** Character for character what Room generates for [SyncStartRow]. */
    const val CREATE_TABLE =
        "CREATE TABLE IF NOT EXISTS `sync_start` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `startBlock` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))"

    /** Answers one row when `sync_progress` exists. */
    const val HAS_PROGRESS =
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'sync_progress'"

    const val COPY_FROM_PROGRESS =
        "INSERT OR IGNORE INTO sync_start (walletId, network, startBlock, updatedAt) " +
            "SELECT walletId, network, " +
            "MIN(lightStartBlockNumber, COALESCE(NULLIF(localSavedBlockNumber, 0), lightStartBlockNumber)), " +
            "updatedAt FROM sync_progress"

    /**
     * Lowers a start that was already in `sync_start` (so the copy above left
     * it) to the copied value when that is lower. The `EXISTS` guard keeps a
     * row with no `sync_progress` match out: `MIN` with a NULL answers NULL.
     */
    const val LOWER_FROM_PROGRESS =
        "UPDATE sync_start SET startBlock = MIN(startBlock, (" +
            "SELECT MIN(p.lightStartBlockNumber, COALESCE(NULLIF(p.localSavedBlockNumber, 0), p.lightStartBlockNumber)) " +
            "FROM sync_progress p WHERE p.walletId = sync_start.walletId AND p.network = sync_start.network)) " +
            "WHERE EXISTS (SELECT 1 FROM sync_progress p WHERE p.walletId = sync_start.walletId AND p.network = sync_start.network)"

    const val DROP_PROGRESS = "DROP TABLE IF EXISTS sync_progress"
}

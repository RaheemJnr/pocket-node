package com.rjnr.pocketnode.data.storage

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Manual migrations for [PocketNodeCoreDatabase] from v3.
 *
 * Two different files carry `user_version = 3`, because this branch and public main each
 * added a "v3" while the other did not know:
 *
 * - **ios/m4 v3** (TestFlight builds from this branch): `dao_cells`, `header_cache`,
 *   `pending_dao_unlocks`, `pending_dao_withdraws`, `wallets`, `sub_account_candidates` and
 *   `contacts` on top of the v2 tables, with no archive tables.
 * - **public main v3** (iOS builds from public main since 2026-12-06): the v2 tables plus the
 *   five history archive and recovery tables, with none of the seven tables above.
 *
 * An `@AutoMigration` from 3 cannot serve both: it would either create tables that already
 * exist or skip ones that do not, and Room would then refuse to open the file. So 3->4 and 4->5
 * are written by hand and are idempotent: every statement is `CREATE ... IF NOT EXISTS`, taken
 * verbatim from the exported v5 schema, and the one table shape the two lines share
 * (the archive tables) is identical on both sides (checked against both schema JSONs), so an
 * existing archive table is already exactly what v5 expects. Nothing here drops, rewrites or
 * deletes a row, so sync checkpoints, balances and transactions on either file are untouched.
 */
internal val CORE_MIGRATION_3_4: Migration = object : Migration(3, 4) {
    override fun migrate(connection: SQLiteConnection) {
        // The wallet, DAO, contact and cache tables a public main v3 file lacks. A no-op on an
        // ios/m4 v3 file, which already has them.
        for (statement in V3_ADDITIONS) connection.execSQL(statement)
        // v4 itself: the event detector tables, new on both files.
        for (statement in EVENT_TABLES) connection.execSQL(statement)
    }
}

internal val CORE_MIGRATION_4_5: Migration = object : Migration(4, 5) {
    override fun migrate(connection: SQLiteConnection) {
        // A no-op on a public main v3 file, which already has them with the same shapes.
        for (statement in ARCHIVE_TABLES) connection.execSQL(statement)
    }
}

/**
 * v6: each wallet's start moves from `sync_progress` into `sync_start`, and
 * `sync_progress` is dropped (sync diet step 4, K4). The same statements as
 * the Android app's `MIGRATION_22_23`; see [SyncStartMigration]. Safe to run
 * again, and on a file that has no `sync_progress`.
 */
internal val CORE_MIGRATION_5_6: Migration = object : Migration(5, 6) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(SyncStartMigration.CREATE_TABLE)
        val hasProgress = connection.prepare(SyncStartMigration.HAS_PROGRESS).use { it.step() }
        if (hasProgress) {
            connection.execSQL(SyncStartMigration.COPY_FROM_PROGRESS)
            connection.execSQL(SyncStartMigration.LOWER_FROM_PROGRESS)
        }
        connection.execSQL(SyncStartMigration.DROP_PROGRESS)
    }
}

/** The manual migrations, in the order [createPocketNodeCoreDatabase] registers them. */
internal val CORE_MANUAL_MIGRATIONS: Array<Migration> = arrayOf(CORE_MIGRATION_3_4, CORE_MIGRATION_4_5, CORE_MIGRATION_5_6)

/** `dao_cells` ... `contacts`, from the v5 schema JSON, every statement `IF NOT EXISTS`. */
private val V3_ADDITIONS = listOf(
        "CREATE TABLE IF NOT EXISTS `dao_cells` (`txHash` TEXT NOT NULL, `index` TEXT NOT NULL, `capacity` INTEGER NOT NULL, `status` TEXT NOT NULL, `depositBlockNumber` INTEGER NOT NULL, `depositBlockHash` TEXT NOT NULL, `depositEpochHex` TEXT, `withdrawBlockNumber` INTEGER, `withdrawBlockHash` TEXT, `withdrawEpochHex` TEXT, `compensation` INTEGER NOT NULL, `unlockEpochHex` TEXT, `depositTimestamp` INTEGER NOT NULL, `network` TEXT NOT NULL, `lastUpdatedAt` INTEGER NOT NULL, `walletId` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`txHash`, `index`))",
        "CREATE INDEX IF NOT EXISTS `idx_dao_wallet_network` ON `dao_cells` (`walletId`, `network`)",
        "CREATE TABLE IF NOT EXISTS `header_cache` (`blockHash` TEXT NOT NULL, `number` TEXT NOT NULL, `epoch` TEXT NOT NULL, `timestamp` TEXT NOT NULL, `dao` TEXT NOT NULL, `network` TEXT NOT NULL, `cachedAt` INTEGER NOT NULL, PRIMARY KEY(`blockHash`))",
        "CREATE INDEX IF NOT EXISTS `idx_header_network_number` ON `header_cache` (`network`, `number`)",
        "CREATE TABLE IF NOT EXISTS `pending_dao_unlocks` (`withdrawingTxHash` TEXT NOT NULL, `withdrawingIndex` TEXT NOT NULL, `unlockTxHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`withdrawingTxHash`, `withdrawingIndex`))",
        "CREATE INDEX IF NOT EXISTS `idx_pending_unlock_wallet_network` ON `pending_dao_unlocks` (`walletId`, `network`)",
        "CREATE TABLE IF NOT EXISTS `pending_dao_withdraws` (`depositTxHash` TEXT NOT NULL, `depositIndex` TEXT NOT NULL, `withdrawTxHash` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`depositTxHash`, `depositIndex`))",
        "CREATE INDEX IF NOT EXISTS `idx_pending_withdraw_wallet_network` ON `pending_dao_withdraws` (`walletId`, `network`)",
        "CREATE TABLE IF NOT EXISTS `wallets` (`walletId` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `derivationPath` TEXT, `parentWalletId` TEXT, `accountIndex` INTEGER NOT NULL, `mainnetAddress` TEXT NOT NULL, `testnetAddress` TEXT NOT NULL, `isActive` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `lastActiveAt` INTEGER NOT NULL, `colorIndex` INTEGER NOT NULL, PRIMARY KEY(`walletId`))",
        "CREATE TABLE IF NOT EXISTS `sub_account_candidates` (`parentWalletId` TEXT NOT NULL, `derivationPath` TEXT NOT NULL, `accountIndex` INTEGER NOT NULL, `scriptArgs` TEXT NOT NULL, `state` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `registeredFromBlock` INTEGER NOT NULL, PRIMARY KEY(`parentWalletId`, `derivationPath`))",
        "CREATE TABLE IF NOT EXISTS `contacts` (`id` TEXT NOT NULL, `walletId` TEXT, `name` TEXT NOT NULL, `address` TEXT NOT NULL, `network` TEXT NOT NULL, `notes` TEXT, `tags` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastUsedAt` INTEGER DEFAULT NULL, `useCount` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
        "CREATE INDEX IF NOT EXISTS `idx_contacts_address` ON `contacts` (`address`)",
        "CREATE INDEX IF NOT EXISTS `idx_contacts_walletId` ON `contacts` (`walletId`)",
)

/** `event_watch` and `event_claims`. */
private val EVENT_TABLES = listOf(
        "CREATE TABLE IF NOT EXISTS `event_watch` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `lockArgs` TEXT NOT NULL, `baselineBlock` INTEGER, `scannedBlock` INTEGER NOT NULL, `retired` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `event_claims` (`claimKey` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `kind` TEXT NOT NULL, `blockNumber` INTEGER NOT NULL, `claimedAt` INTEGER NOT NULL, PRIMARY KEY(`claimKey`))",
        "CREATE INDEX IF NOT EXISTS `idx_event_claims_wallet_network` ON `event_claims` (`walletId`, `network`)",
)

/** `history_archive` and the four recovery tables. */
private val ARCHIVE_TABLES = listOf(
        "CREATE TABLE IF NOT EXISTS `history_archive` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `txHash` TEXT NOT NULL, `blockNumberHint` TEXT, `timestampHint` INTEGER, `balanceChangeHint` TEXT, `directionHint` TEXT, `feeHint` TEXT, PRIMARY KEY(`walletId`, `network`, `txHash`))",
        "CREATE TABLE IF NOT EXISTS `dao_history_archive` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `txHash` TEXT NOT NULL, `outputIndex` TEXT NOT NULL, `depositBlockHint` INTEGER, `withdrawBlockHint` INTEGER, `capacityHint` INTEGER, `statusHint` TEXT, PRIMARY KEY(`walletId`, `network`, `txHash`, `outputIndex`))",
        "CREATE TABLE IF NOT EXISTS `history_recovery_jobs` (`walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `generation` TEXT NOT NULL, `startBlock` INTEGER NOT NULL, `previousLightStart` INTEGER, `previousSavedBlock` INTEGER, `targetBlock` INTEGER, `scriptJson` TEXT, `status` TEXT NOT NULL, PRIMARY KEY(`walletId`, `network`))",
        "CREATE TABLE IF NOT EXISTS `history_recovery_epochs` (`network` TEXT NOT NULL, `generation` TEXT NOT NULL, PRIMARY KEY(`network`))",
        "CREATE TABLE IF NOT EXISTS `history_script_recovery_jobs` (`parentWalletId` TEXT NOT NULL, `network` TEXT NOT NULL, `scriptJson` TEXT NOT NULL, `generation` TEXT NOT NULL, `targetBlock` INTEGER, `status` TEXT NOT NULL, PRIMARY KEY(`parentWalletId`, `network`, `scriptJson`))",
)

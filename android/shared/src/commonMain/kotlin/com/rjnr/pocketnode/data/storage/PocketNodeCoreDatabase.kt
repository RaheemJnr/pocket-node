package com.rjnr.pocketnode.data.storage

import androidx.room.AutoMigration
import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor

/**
 * The shared-core database.
 *
 * Deliberately separate from the Android app's `AppDatabase` (`pocket_node.db`), which versions
 * independently (v23 today): only iOS opens this one, so the Android schema is untouched and
 * needs no migration.
 *
 * ## Versions
 *
 * v1: `sync_progress` only (the Room KMP spike).
 *
 * v2: adds `transactions`, `pending_broadcasts` and `balance_cache`, the three tables
 * the activity list and the balance read work from. Three pure additions with no change to
 * `sync_progress`, so an `@AutoMigration` covers it: Room generates the three `CREATE TABLE`
 * statements and their indices from the exported v1 and v2 schema JSON. A device that
 * installed the v1 build keeps the checkpoints it has already recorded rather than
 * resyncing from its mode's start block.
 *
 * v3: adds `dao_cells`, `header_cache`, `pending_dao_unlocks`, `pending_dao_withdraws`,
 * `wallets`, `sub_account_candidates` and `contacts`. Seven pure additions with no change to
 * an existing table, so an `@AutoMigration` covers it. Each table mirrors the Android app's
 * entity of the same name column for column, so later work adds stores and queries without
 * another schema bump.
 *
 * The `wallets` table is never written on iOS: the wallet list lives in `wallet.json`
 * (`Services/Wallet/WalletStore.swift`), which is also the reinstall signal and keeps its
 * stricter file protection. See [WalletRow]. The schema stays at v3.
 *
 * v4: adds `event_watch` and `event_claims`, the background event detector's wallet list,
 * scan watermarks and at-most-once claims.
 *
 * v5: adds the history archive and recovery tables (`history_archive`, `dao_history_archive`,
 * `history_recovery_jobs`, `history_recovery_epochs`, `history_script_recovery_jobs`).
 *
 * 3->4 and 4->5 are manual, idempotent migrations ([CORE_MIGRATION_3_4], [CORE_MIGRATION_4_5]),
 * not auto-migrations, because two different files are both "v3": this branch's (wallet, DAO and
 * contact tables) and public main's (archive tables, shipped to iOS devices since 2026-12-06).
 * Both reach the same v5 with every row intact; see CoreDatabaseMigrations.kt.
 *
 * v6: `sync_start` replaces `sync_progress` (sync diet step 4, K4). Each wallet's start moves
 * across, lowered to its old saved point when that is known, and `sync_progress` is dropped.
 * Manual ([CORE_MIGRATION_5_6]), the same statements as the Android app's 22 -> 23.
 */
@Database(
    entities = [
        HistoryArchiveRow::class, DaoHistoryArchiveRow::class, HistoryRecoveryJob::class, HistoryRecoveryEpoch::class, HistoryScriptRecoveryJob::class,
        SyncStartRow::class,
        TransactionRow::class,
        PendingBroadcastRow::class,
        BalanceCacheRow::class,
        DaoCellRow::class,
        HeaderCacheRow::class,
        PendingDaoUnlockRow::class,
        PendingDaoWithdrawRow::class,
        WalletRow::class,
        SubAccountCandidateRow::class,
        ContactRow::class,
        EventWatchRow::class,
        EventClaimRow::class,
    ],
    version = 6,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
    ],
)
@ConstructedBy(PocketNodeCoreDatabaseConstructor::class)
abstract class PocketNodeCoreDatabase : RoomDatabase() {
    abstract fun historyRecovery(): HistoryRecoveryRoomDao
    abstract fun verificationCache(): VerificationCacheRoomDao
    abstract fun syncStart(): SyncStartRoomDao
    abstract fun transactions(): TransactionRoomDao
    abstract fun pendingBroadcasts(): PendingBroadcastRoomDao
    abstract fun balanceCache(): BalanceCacheRoomDao
    abstract fun daoCells(): DaoCellRoomDao
    abstract fun headerCache(): HeaderCacheRoomDao
    abstract fun pendingDaoUnlocks(): PendingDaoUnlockRoomDao
    abstract fun pendingDaoWithdraws(): PendingDaoWithdrawRoomDao
    abstract fun wallets(): WalletRoomDao
    abstract fun subAccountCandidates(): SubAccountCandidateRoomDao
    abstract fun contacts(): ContactRoomDao
    abstract fun chainEvents(): ChainEventRoomDao

    /** DELETE-only maintenance queries for the iOS erase; see [LocalWalletDataEraser]. */
    abstract fun walletDataMaintenance(): WalletDataMaintenanceDao
}

/**
 * The one `expect` declaration permitted in the shared module.
 *
 * "Prefer interfaces + DI over expect/actual" is the module's standing rule, but Room KMP
 * leaves no choice here: the compiler plugin generates the `actual object` per target, and
 * `@ConstructedBy` requires the expect side to be written by hand. There is no interface
 * seam that avoids it, and no hand-written `actual` accompanies this declaration, which is
 * exactly why the two suppressions below are needed.
 *
 * See https://developer.android.com/kotlin/multiplatform/room#defining-database
 */
@Suppress("KotlinNoActualForExpect", "NO_ACTUAL_FOR_EXPECT")
expect object PocketNodeCoreDatabaseConstructor : RoomDatabaseConstructor<PocketNodeCoreDatabase> {
    override fun initialize(): PocketNodeCoreDatabase
}

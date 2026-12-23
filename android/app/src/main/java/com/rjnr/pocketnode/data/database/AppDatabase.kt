package com.rjnr.pocketnode.data.database

import androidx.room.Database
import androidx.room.RoomDatabase
import com.rjnr.pocketnode.data.database.dao.BalanceCacheDao
import com.rjnr.pocketnode.data.database.dao.ContactDao
import com.rjnr.pocketnode.data.database.dao.DaoCellDao
import com.rjnr.pocketnode.data.database.dao.EventDao
import com.rjnr.pocketnode.data.database.dao.HeaderCacheDao
import com.rjnr.pocketnode.data.database.dao.KeyMaterialDao
import com.rjnr.pocketnode.data.database.dao.PendingBroadcastDao
import com.rjnr.pocketnode.data.database.dao.PendingDaoUnlockDao
import com.rjnr.pocketnode.data.database.dao.PendingDaoWithdrawDao
import com.rjnr.pocketnode.data.database.dao.SyncStartDao
import com.rjnr.pocketnode.data.database.dao.TransactionDao
import com.rjnr.pocketnode.data.database.dao.WalletVaultDao
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity
import com.rjnr.pocketnode.data.database.entity.ContactEntity
import com.rjnr.pocketnode.data.database.entity.PendingDaoWithdrawEntity
import com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity
import com.rjnr.pocketnode.data.database.entity.DaoCellEntity
import com.rjnr.pocketnode.data.database.entity.EventClaimEntity
import com.rjnr.pocketnode.data.database.entity.EventWatchEntity
import com.rjnr.pocketnode.data.database.entity.HeaderCacheEntity
import com.rjnr.pocketnode.data.database.entity.KeyMaterialEntity
import com.rjnr.pocketnode.data.database.entity.PendingBroadcastEntity
import com.rjnr.pocketnode.data.database.entity.PendingDaoUnlockEntity
import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import com.rjnr.pocketnode.data.database.entity.WalletVaultEntity
import com.rjnr.pocketnode.data.database.entity.WalletVaultLegacyEntity
import com.rjnr.pocketnode.data.database.entity.WalletPassphraseProfileEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity

@Database(
    entities = [
        com.rjnr.pocketnode.data.storage.HistoryArchiveRow::class,
        com.rjnr.pocketnode.data.storage.DaoHistoryArchiveRow::class,
        com.rjnr.pocketnode.data.storage.HistoryRecoveryJob::class,
        com.rjnr.pocketnode.data.storage.HistoryRecoveryEpoch::class,
        com.rjnr.pocketnode.data.storage.HistoryScriptRecoveryJob::class,
        com.rjnr.pocketnode.data.database.entity.WalletPendingCleanupEntity::class,
        WalletVaultEntity::class,
        WalletPassphraseProfileEntity::class,
        WalletVaultLegacyEntity::class,
        TransactionEntity::class,
        BalanceCacheEntity::class,
        HeaderCacheEntity::class,
        DaoCellEntity::class,
        com.rjnr.pocketnode.data.database.entity.DaoRecoveryEntity::class,
        com.rjnr.pocketnode.data.database.entity.DaoRecoveryRetryEntity::class,
        WalletEntity::class,
        KeyMaterialEntity::class,
        com.rjnr.pocketnode.data.storage.SyncStartRow::class,
        PendingBroadcastEntity::class,
        ContactEntity::class,
        PendingDaoWithdrawEntity::class,
        SubAccountCandidateEntity::class,
        PendingDaoUnlockEntity::class,
        EventWatchEntity::class,
        EventClaimEntity::class,
    ],
    // Bumped from 8 to 9 in v1.5.2 because TransactionEntity / BalanceCacheEntity
    // / DaoCellEntity gained @Index(idx_tx_pending) + @ColumnInfo(defaultValue)
    // annotations. The DB shape is unchanged (the migrations 1→8 already
    // produced this exact shape; the annotations just declare it correctly),
    // so MIGRATION_8_9 is a no-op. Version bump alone is needed to refresh
    // Room's stored identity hash after the entity declarations changed. (#90 / #141)
    //
    // Bumped from 9 to 10 for v1.7.0 because KeyMaterialEntity gained the
    // `kdfVersion` column (default 1). Existing rows are tagged version 1
    // (legacy unrestricted V1 keystore key); the v1.6.x → v1.7.0 migration
    // re-encrypts them under the auth-bound V2 keystore key and bumps each
    // row to version 2. See `KeystoreV2MigrationHelper` and #213.
    //
    // Bumped from 10 to 11 for the M4 Phase 2 address book (#189). Adds
    // the `contacts` table with indices on address and walletId. No
    // existing column changed; MIGRATION_10_11 is a single CREATE TABLE
    // + 2 CREATE INDEX.
    //
    // Bumped from 11 to 12 for #347: adds the `pending_dao_withdraws` table —
    // durable marker for an in-flight DAO phase-1 withdraw. MIGRATION_11_12 is
    // a single CREATE TABLE + 1 CREATE INDEX.
    //
    // Bumped from 12 to 13 for #82 phase 1: adds `sub_account_candidates`
    // (HD discovery slots recorded at parent import). MIGRATION_12_13 is a
    // single CREATE TABLE.
    //
    // Bumped from 13 to 14: sub_account_candidates gains registeredFromBlock
    // (#82 coverage gate). MIGRATION_13_14 is a single ALTER TABLE.
    //
    // Bumped from 14 to 15 for #382 Tier 2: sub_account_candidates re-keyed
    // on (parentWalletId, derivationPath) so chain-axis gap-limit slots can
    // coexist with account-axis slots. MIGRATION_14_15 recreates the table
    // and backfills derivationPath from accountIndex.
    //
    // Bumped from 15 to 16 for #497: `transactions` gains the nullable
    // `fee_shannons` column so the detail sheet can render the network fee
    // from cache. MIGRATION_15_16 is a single ALTER TABLE; existing rows
    // backfill to null ("fee not known yet") and are repopulated by the next
    // activity walk.
    //
    // Bumped from 16 to 17 for #529: adds the `pending_dao_unlocks` table,
    // the phase-2 twin of `pending_dao_withdraws`, the durable marker for an
    // in-flight DAO unlock. Without it a just-unlocked position kept offering
    // "Unlock" until the spend was indexed, and the cached dao_cells row was
    // never retired. MIGRATION_16_17 is a single CREATE TABLE + 1 CREATE INDEX.
    // Version 18 adds verified wallet envelopes, the installation passphrase profile,
    // and retained legacy ciphertext. No existing row is converted by the SQL migration.
    // Version 19 records retryable file cleanup atomically with ordinary wallet deletion.
    // Version 21 (public 1.8.10) adds the history archive tables. Version 22 adds `event_watch` and `event_claims`, the background event detector wallet
    // list, scan watermarks and at-most-once claims. MIGRATION_21_22 is two CREATE TABLEs and
    // one CREATE INDEX; no existing table changes.
    // Version 23 (sync diet step 4, K4) replaces `sync_progress` with `sync_start`, the
    // wallets' start choices. MIGRATION_22_23 copies each start across (lowered to the old
    // saved point when that is known) and drops `sync_progress`.
    version = 23,
    // Schema export re-enabled (#149). It was OFF because Room 2.8.4's
    // bundled kotlinx-serialization-core crashed KSP with an AbstractMethodError
    // against the project's kotlinx-serialization-json:1.8.0. Verified clean
    // on Kotlin 2.3.10 / KSP 2.3.10 / Room 2.8.4 — JSON schemas land under
    // app/schemas/, reviewable in PR diffs alongside migrations.
    //
    // The walking-migration test under src/test/ still does the runtime
    // schema-validation work (#142's regression-guard); this restores the
    // JSON diff in PR review on top of that.
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    lateinit var walletStorage: com.rjnr.pocketnode.data.wallet.WalletStorageBoundary
        private set

    override fun init(configuration: androidx.room.DatabaseConfiguration) {
        super.init(configuration)
        walletStorage = com.rjnr.pocketnode.data.wallet.WalletStorageBoundary(configuration.context)
    }

    abstract fun historyRecovery(): com.rjnr.pocketnode.data.database.dao.AndroidHistoryRecoveryDao
    abstract fun walletPendingCleanupDao(): com.rjnr.pocketnode.data.database.dao.WalletPendingCleanupDao
    abstract fun walletVaultDao(): WalletVaultDao
    abstract fun transactionDao(): TransactionDao
    abstract fun balanceCacheDao(): BalanceCacheDao
    abstract fun headerCacheDao(): HeaderCacheDao
    abstract fun daoRecoveryDao(): com.rjnr.pocketnode.data.database.dao.DaoRecoveryDao
    abstract fun daoCellDao(): DaoCellDao
    abstract fun walletDao(): WalletDao
    abstract fun keyMaterialDao(): KeyMaterialDao
    abstract fun syncStartDao(): SyncStartDao
    abstract fun pendingBroadcastDao(): PendingBroadcastDao
    abstract fun contactDao(): ContactDao
    abstract fun pendingDaoWithdrawDao(): PendingDaoWithdrawDao
    abstract fun pendingDaoUnlockDao(): PendingDaoUnlockDao
    abstract fun eventDao(): EventDao
    abstract fun subAccountCandidateDao(): com.rjnr.pocketnode.data.database.dao.SubAccountCandidateDao
}

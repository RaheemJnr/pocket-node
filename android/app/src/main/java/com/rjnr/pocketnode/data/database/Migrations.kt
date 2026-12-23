package com.rjnr.pocketnode.data.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.rjnr.pocketnode.data.storage.SyncStartMigration

/**
 * v1 → v2: Add header_cache and dao_cells tables (Phase 2 of Issue #40).
 * Purely additive — existing transactions and balance_cache tables are untouched.
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `header_cache` (
                `blockHash` TEXT NOT NULL,
                `number` TEXT NOT NULL,
                `epoch` TEXT NOT NULL,
                `timestamp` TEXT NOT NULL,
                `dao` TEXT NOT NULL,
                `network` TEXT NOT NULL,
                `cachedAt` INTEGER NOT NULL,
                PRIMARY KEY(`blockHash`)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `dao_cells` (
                `txHash` TEXT NOT NULL,
                `index` TEXT NOT NULL,
                `capacity` INTEGER NOT NULL,
                `status` TEXT NOT NULL,
                `depositBlockNumber` INTEGER NOT NULL,
                `depositBlockHash` TEXT NOT NULL,
                `depositEpochHex` TEXT,
                `withdrawBlockNumber` INTEGER,
                `withdrawBlockHash` TEXT,
                `withdrawEpochHex` TEXT,
                `compensation` INTEGER NOT NULL,
                `unlockEpochHex` TEXT,
                `depositTimestamp` INTEGER NOT NULL,
                `network` TEXT NOT NULL,
                `lastUpdatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`txHash`, `index`)
            )
            """.trimIndent()
        )
    }
}

/**
 * v2 -> v3: Add wallets table and walletId column to existing tables for multi-wallet support (M3).
 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 1. Create wallets table
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `wallets` (
                `walletId` TEXT NOT NULL,
                `name` TEXT NOT NULL,
                `type` TEXT NOT NULL,
                `derivationPath` TEXT,
                `parentWalletId` TEXT,
                `accountIndex` INTEGER NOT NULL DEFAULT 0,
                `mainnetAddress` TEXT NOT NULL DEFAULT '',
                `testnetAddress` TEXT NOT NULL DEFAULT '',
                `isActive` INTEGER NOT NULL DEFAULT 0,
                `createdAt` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`walletId`)
            )
            """.trimIndent()
        )

        // 2. Add walletId column to transactions
        db.execSQL(
            "ALTER TABLE `transactions` ADD COLUMN `walletId` TEXT NOT NULL DEFAULT ''"
        )
        // Create the index Room expects
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_tx_wallet_network_time` ON `transactions` (`walletId`, `network`, `timestamp` DESC)"
        )

        // 3. Recreate balance_cache with composite PK (walletId, network)
        // SQLite can't alter primary keys, so we must recreate the table
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `balance_cache_new` (
                `walletId` TEXT NOT NULL DEFAULT '',
                `network` TEXT NOT NULL,
                `address` TEXT NOT NULL DEFAULT '',
                `capacity` TEXT NOT NULL DEFAULT '0',
                `capacityCkb` TEXT NOT NULL DEFAULT '0',
                `blockNumber` TEXT NOT NULL DEFAULT '0',
                `cachedAt` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`walletId`, `network`)
            )
            """.trimIndent()
        )
        db.execSQL("INSERT INTO `balance_cache_new` SELECT '', `network`, `address`, `capacity`, `capacityCkb`, `blockNumber`, `cachedAt` FROM `balance_cache`")
        db.execSQL("DROP TABLE `balance_cache`")
        db.execSQL("ALTER TABLE `balance_cache_new` RENAME TO `balance_cache`")

        // 4. Add walletId column to dao_cells
        db.execSQL(
            "ALTER TABLE `dao_cells` ADD COLUMN `walletId` TEXT NOT NULL DEFAULT ''"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_dao_wallet_network` ON `dao_cells` (`walletId`, `network`)"
        )

        // 5. Add index to header_cache (entity annotation added in M3 but never created in v1→v2)
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_header_network_number` ON `header_cache` (`network`, `number`)"
        )
    }
}

/**
 * v3 → v4: Fix balance_cache PK for users who ran the broken v2→v3 migration,
 * and add Phase 2 columns (lastActiveAt, colorIndex) to wallets table.
 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 1. Fix balance_cache PK for users who ran broken v2→v3
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `balance_cache_new` (
                `walletId` TEXT NOT NULL DEFAULT '',
                `network` TEXT NOT NULL,
                `address` TEXT NOT NULL DEFAULT '',
                `capacity` TEXT NOT NULL DEFAULT '0',
                `capacityCkb` TEXT NOT NULL DEFAULT '0',
                `blockNumber` TEXT NOT NULL DEFAULT '0',
                `cachedAt` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`walletId`, `network`)
            )
            """.trimIndent()
        )
        db.execSQL("INSERT OR IGNORE INTO `balance_cache_new` SELECT `walletId`, `network`, `address`, `capacity`, `capacityCkb`, `blockNumber`, `cachedAt` FROM `balance_cache`")
        db.execSQL("DROP TABLE `balance_cache`")
        db.execSQL("ALTER TABLE `balance_cache_new` RENAME TO `balance_cache`")

        // 2. Add Phase 2 columns to wallets
        db.execSQL("ALTER TABLE `wallets` ADD COLUMN `lastActiveAt` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `wallets` ADD COLUMN `colorIndex` INTEGER NOT NULL DEFAULT 0")
    }
}

/**
 * v4 -> v5: Add key_material table for encrypted key storage (Phase 2 of key storage redesign).
 * Key material moves from EncryptedSharedPreferences to Room, encrypted with Android Keystore AES key.
 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `key_material` (
                `walletId` TEXT NOT NULL,
                `encryptedPrivateKey` BLOB NOT NULL,
                `encryptedMnemonic` BLOB,
                `iv` BLOB NOT NULL,
                `walletType` TEXT NOT NULL,
                `mnemonicBackedUp` INTEGER NOT NULL DEFAULT 0,
                `updatedAt` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`walletId`)
            )
            """.trimIndent()
        )
    }
}

/**
 * v5 -> v6: Partial index on PENDING transactions to speed up the
 * "pending-first" sort used by ActivityScreen paging
 * (TransactionDao.getTransactionsPaged / getByWalletAndNetwork).
 *
 * The existing composite index covers (walletId, network, timestamp DESC) but
 * the `CASE WHEN status = 'PENDING'` ORDER BY clause forces a full scan when
 * pending rows are sparse; a partial index keyed only on PENDING rows lets
 * SQLite jump straight to them.
 *
 * Defined in raw SQL because Room's `@Index` annotation does not support
 * WHERE clauses. Room schema validation ignores indices it didn't create.
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_tx_pending` " +
                "ON `transactions` (`walletId`, `network`, `timestamp` DESC) " +
                "WHERE `status` = 'PENDING'"
        )
    }
}

/**
 * v6 -> v7: Add sync_progress table for per-wallet sync block tracking (#105).
 * Replaces SharedPreferences storage of lastSyncedBlock. The data copy from
 * SharedPrefs to this table happens at app start via WalletMigrationHelper —
 * this migration only creates the empty table.
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `sync_progress` (
                `walletId` TEXT NOT NULL,
                `network` TEXT NOT NULL,
                `lightStartBlockNumber` INTEGER NOT NULL,
                `localSavedBlockNumber` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`walletId`, `network`)
            )
            """.trimIndent()
        )
    }
}

/**
 * v7 -> v8: Add pending_broadcasts table for the broadcast state machine (#115).
 *
 * Broadcast-state side of the send-reliability fix; the `transactions`
 * table continues to be the user-facing ledger.
 */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `pending_broadcasts` (
                `txHash` TEXT NOT NULL,
                `walletId` TEXT NOT NULL,
                `network` TEXT NOT NULL,
                `signedTxJson` TEXT NOT NULL,
                `reservedInputs` TEXT NOT NULL,
                `state` TEXT NOT NULL,
                `submittedAtTipBlock` INTEGER NOT NULL,
                `nullCount` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `lastCheckedAt` INTEGER NOT NULL,
                PRIMARY KEY(`txHash`)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_pb_wallet_net_state` " +
                "ON `pending_broadcasts` (`walletId`, `network`, `state`)"
        )
    }
}

/**
 * v8 -> v9: Converge two divergent v8 schemas (#141 / v1.5.2).
 *
 * v1.5.1 had broken entity declarations on TransactionEntity /
 * BalanceCacheEntity / DaoCellEntity (missing @Index(idx_tx_pending) +
 * @ColumnInfo(defaultValue = "''") on walletId). Two distinct shapes ended up
 * in the wild at "v8":
 *
 * 1. Upgrade-from-v1.5.0 path: ran MIGRATION_2_3 (which adds walletId with
 *    `DEFAULT ''`) and MIGRATION_5_6 (which creates a partial idx_tx_pending).
 *    Both are present on disk.
 *
 * 2. Fresh-install-on-v1.5.1 path: Room created the v8 schema directly from
 *    the v1.5.1 entity declarations, which had neither the column default
 *    nor the index. So neither is present on disk.
 *
 * The v1.5.2 entity declarations (annotated correctly) only validate against
 * shape 1. Shape 2 users crash with a TableInfo mismatch.
 *
 * This migration recreates the three affected tables with the canonical
 * column DEFAULTs and (re)creates `idx_tx_pending` as a regular index. It is
 * idempotent against both paths: shape 1 users get the same shape back; shape
 * 2 users get the missing pieces.
 */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // --- transactions -------------------------------------------------
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `transactions_new` (
                `txHash` TEXT NOT NULL,
                `blockNumber` TEXT NOT NULL,
                `blockHash` TEXT NOT NULL,
                `timestamp` INTEGER NOT NULL,
                `balanceChange` TEXT NOT NULL,
                `direction` TEXT NOT NULL,
                `fee` TEXT NOT NULL,
                `confirmations` INTEGER NOT NULL,
                `blockTimestampHex` TEXT,
                `network` TEXT NOT NULL,
                `status` TEXT NOT NULL,
                `isLocal` INTEGER NOT NULL,
                `cachedAt` INTEGER NOT NULL,
                `walletId` TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(`txHash`)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `transactions_new` (
                `txHash`, `blockNumber`, `blockHash`, `timestamp`,
                `balanceChange`, `direction`, `fee`, `confirmations`,
                `blockTimestampHex`, `network`, `status`, `isLocal`,
                `cachedAt`, `walletId`
            )
            SELECT `txHash`, `blockNumber`, `blockHash`, `timestamp`,
                   `balanceChange`, `direction`, `fee`, `confirmations`,
                   `blockTimestampHex`, `network`, `status`, `isLocal`,
                   `cachedAt`, `walletId`
            FROM `transactions`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `transactions`")
        db.execSQL("ALTER TABLE `transactions_new` RENAME TO `transactions`")
        // Recreate both indices to match what TransactionEntity declares.
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_tx_wallet_network_time` " +
                "ON `transactions` (`walletId`, `network`, `timestamp` DESC)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_tx_pending` " +
                "ON `transactions` (`walletId`, `network`, `timestamp` DESC)"
        )

        // --- balance_cache ------------------------------------------------
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `balance_cache_new` (
                `walletId` TEXT NOT NULL DEFAULT '',
                `network` TEXT NOT NULL,
                `address` TEXT NOT NULL,
                `capacity` TEXT NOT NULL,
                `capacityCkb` TEXT NOT NULL,
                `blockNumber` TEXT NOT NULL,
                `cachedAt` INTEGER NOT NULL,
                PRIMARY KEY(`walletId`, `network`)
            )
            """.trimIndent()
        )
        db.execSQL(
            "INSERT INTO `balance_cache_new` " +
                "SELECT `walletId`, `network`, `address`, `capacity`, " +
                "`capacityCkb`, `blockNumber`, `cachedAt` FROM `balance_cache`"
        )
        db.execSQL("DROP TABLE `balance_cache`")
        db.execSQL("ALTER TABLE `balance_cache_new` RENAME TO `balance_cache`")

        // --- dao_cells ----------------------------------------------------
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `dao_cells_new` (
                `txHash` TEXT NOT NULL,
                `index` TEXT NOT NULL,
                `capacity` INTEGER NOT NULL,
                `status` TEXT NOT NULL,
                `depositBlockNumber` INTEGER NOT NULL,
                `depositBlockHash` TEXT NOT NULL,
                `depositEpochHex` TEXT,
                `withdrawBlockNumber` INTEGER,
                `withdrawBlockHash` TEXT,
                `withdrawEpochHex` TEXT,
                `compensation` INTEGER NOT NULL,
                `unlockEpochHex` TEXT,
                `depositTimestamp` INTEGER NOT NULL,
                `network` TEXT NOT NULL,
                `lastUpdatedAt` INTEGER NOT NULL,
                `walletId` TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(`txHash`, `index`)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `dao_cells_new` (
                `txHash`, `index`, `capacity`, `status`,
                `depositBlockNumber`, `depositBlockHash`, `depositEpochHex`,
                `withdrawBlockNumber`, `withdrawBlockHash`, `withdrawEpochHex`,
                `compensation`, `unlockEpochHex`, `depositTimestamp`,
                `network`, `lastUpdatedAt`, `walletId`
            )
            SELECT `txHash`, `index`, `capacity`, `status`,
                   `depositBlockNumber`, `depositBlockHash`, `depositEpochHex`,
                   `withdrawBlockNumber`, `withdrawBlockHash`, `withdrawEpochHex`,
                   `compensation`, `unlockEpochHex`, `depositTimestamp`,
                   `network`, `lastUpdatedAt`, `walletId`
            FROM `dao_cells`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `dao_cells`")
        db.execSQL("ALTER TABLE `dao_cells_new` RENAME TO `dao_cells`")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_dao_wallet_network` " +
                "ON `dao_cells` (`walletId`, `network`)"
        )
    }
}

/**
 * 9 → 10: add `kdfVersion` column to `key_material` for the v1.6.x → v1.7.0
 * Keystore auth-binding migration (#213).
 *
 * All existing rows are tagged version 1 (legacy unrestricted V1 Keystore
 * key). `KeystoreV2MigrationHelper` re-encrypts each row under the new
 * auth-bound V2 Keystore key and bumps the column to 2.
 *
 * `ALTER TABLE ADD COLUMN` is safe: SQLite appends the column with the
 * declared default value for every existing row in one statement. No
 * table recreate is needed since the rest of the schema is unchanged.
 */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `key_material` ADD COLUMN `kdfVersion` INTEGER NOT NULL DEFAULT 1"
        )
    }
}

/**
 * Adds the `contacts` table for the M4 Phase 2 address book (#189).
 *
 * The schema mirrors the [com.rjnr.pocketnode.data.database.entity.ContactEntity]
 * declaration exactly: PK on `id`, two single-column indices on
 * `address` and `walletId`, and defaults for `lastUsedAt` / `useCount`
 * so smart-suggestion ranking has stable starting values. Existing
 * rows are unaffected — this is a pure additive migration.
 */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `pending_dao_withdraws` (
                `depositTxHash` TEXT NOT NULL,
                `depositIndex` TEXT NOT NULL,
                `withdrawTxHash` TEXT NOT NULL,
                `walletId` TEXT NOT NULL,
                `network` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`depositTxHash`, `depositIndex`)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_pending_withdraw_wallet_network` ON `pending_dao_withdraws` (`walletId`, `network`)")
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `contacts` (
                `id` TEXT NOT NULL,
                `walletId` TEXT,
                `name` TEXT NOT NULL,
                `address` TEXT NOT NULL,
                `network` TEXT NOT NULL,
                `notes` TEXT,
                `tags` TEXT,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                `lastUsedAt` INTEGER DEFAULT NULL,
                `useCount` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_contacts_address` ON `contacts` (`address`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_contacts_walletId` ON `contacts` (`walletId`)")
    }
}

/**
 * v13 (#82 phase 1): `sub_account_candidates` — derivable-but-unrestored HD
 * sub-account slots recorded at parent mnemonic import. Public script args
 * only; no key material. Single CREATE TABLE, no existing shape touched.
 */
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `sub_account_candidates` (
                `parentWalletId` TEXT NOT NULL,
                `accountIndex` INTEGER NOT NULL,
                `scriptArgs` TEXT NOT NULL,
                `state` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`parentWalletId`, `accountIndex`)
            )
            """.trimIndent()
        )
    }
}

/**
 * v14: `registeredFromBlock` on sub_account_candidates — lowest block a
 * candidate's script was registered to scan from; gates the reconciler's
 * EMPTY verdict on real coverage (#82). A proper version bump: amending
 * v13 in place broke build-over-build upgrades (Room identity-hash crash
 * caught by upgrade-smoke) even though no RELEASE shipped v13.
 */
val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `sub_account_candidates` ADD COLUMN `registeredFromBlock` INTEGER NOT NULL DEFAULT 0"
        )
    }
}

/**
 * v15 (#382 Tier 2): re-key `sub_account_candidates` on
 * (parentWalletId, derivationPath) so gap-limit candidates along account 0's
 * receiving/change chains (m/44'/309'/0'/{0|1}/{i}) can coexist with the
 * account-axis slots (m/44'/309'/N'/0/0). Recreate-and-copy: the PK change
 * cannot be expressed with ALTER, and recreating to the exact entity shape
 * converges upgraders and fresh installs onto one schema (the v9 lesson).
 * Existing rows are all account-axis; their path is backfilled from
 * accountIndex.
 */
val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `sub_account_candidates_new` (
                `parentWalletId` TEXT NOT NULL,
                `derivationPath` TEXT NOT NULL,
                `accountIndex` INTEGER NOT NULL,
                `scriptArgs` TEXT NOT NULL,
                `state` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                `registeredFromBlock` INTEGER NOT NULL,
                PRIMARY KEY(`parentWalletId`, `derivationPath`)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `sub_account_candidates_new`
                (parentWalletId, derivationPath, accountIndex, scriptArgs, state, createdAt, registeredFromBlock)
            SELECT parentWalletId,
                   'm/44''/309''/' || accountIndex || '''/0/0',
                   accountIndex, scriptArgs, state, createdAt, registeredFromBlock
            FROM `sub_account_candidates`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `sub_account_candidates`")
        db.execSQL("ALTER TABLE `sub_account_candidates_new` RENAME TO `sub_account_candidates`")
    }
}

/**
 * v16 (#497): `transactions.fee_shannons` — the network fee (Σ inputs − Σ
 * outputs) so the detail sheet can show it without refetching the tx.
 *
 * Nullable with no default, unlike the non-null `fee` hex column it
 * supersedes: null must mean "not known yet" (inputs unresolved) so the
 * sheet can say "Pending" instead of claiming a 0 fee, which no real
 * transaction has. Every pre-v16 row therefore backfills to null and is
 * repopulated the next time the activity walk scores it.
 */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `transactions` ADD COLUMN `fee_shannons` INTEGER")
    }
}

/**
 * v17 (#529): the `pending_dao_unlocks` table, the phase-2 twin of
 * `pending_dao_withdraws`.
 *
 * Keyed by the WITHDRAWING cell's outpoint, it marks an unlock that has been
 * broadcast but not yet indexed. Until it existed, the withdrawing cell kept
 * scanning UNLOCKABLE for the minutes between broadcast and commit, so the
 * card still offered "Unlock" and the cached dao_cells row survived the spend
 * as a phantom deposit. Pure additive migration: one CREATE TABLE, one index.
 */
val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `pending_dao_unlocks` (
                `withdrawingTxHash` TEXT NOT NULL,
                `withdrawingIndex` TEXT NOT NULL,
                `unlockTxHash` TEXT NOT NULL,
                `walletId` TEXT NOT NULL,
                `network` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`withdrawingTxHash`, `withdrawingIndex`)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_pending_unlock_wallet_network` " +
                "ON `pending_dao_unlocks` (`walletId`, `network`)"
        )
    }
}

/** Additive only: legacy ciphertext and wallet metadata remain untouched until verified activation. */
val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS `wallet_vault` (
                `walletId` TEXT NOT NULL,
                `generation` INTEGER NOT NULL,
                `profileGeneration` INTEGER NOT NULL,
                `envelope` BLOB NOT NULL,
                `cleanupPending` INTEGER NOT NULL,
                PRIMARY KEY(`walletId`)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS `wallet_passphrase_profile` (
                `id` INTEGER NOT NULL,
                `envelope` BLOB NOT NULL,
                PRIMARY KEY(`id`)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS `wallet_vault_legacy` (
                `walletId` TEXT NOT NULL,
                `encryptedPrivateKey` BLOB NOT NULL,
                `encryptedMnemonic` BLOB,
                `iv` BLOB NOT NULL,
                `walletType` TEXT NOT NULL,
                `mnemonicBackedUp` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                `kdfVersion` INTEGER NOT NULL,
                PRIMARY KEY(`walletId`)
            )
        """.trimIndent())
    }
}

/** Records future explicit deletion intent only; never guesses ownership of existing orphan files. */
val MIGRATION_18_19 = object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `wallet_pending_cleanup` (`walletId` TEXT NOT NULL, `keepBackup` INTEGER NOT NULL, PRIMARY KEY(`walletId`))")
    }
}

/** Recovery obligations and scheduler budgets survive ordinary chain-cache cleanup. */
val MIGRATION_19_20 = object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS dao_recovery_guards (
            walletId TEXT NOT NULL, network TEXT NOT NULL, genesisHash TEXT NOT NULL,
            transactionHash TEXT NOT NULL, outputIndex INTEGER NOT NULL,
            capacity INTEGER NOT NULL, depositBlockNumber INTEGER NOT NULL, scriptJson TEXT NOT NULL,
            withdrawBlockNumber INTEGER NOT NULL, withdrawBlockHash TEXT NOT NULL,
            storeGeneration TEXT NOT NULL, runNonce TEXT NOT NULL, proofVersion INTEGER NOT NULL,
            PRIMARY KEY(walletId, network, genesisHash, transactionHash, outputIndex))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS dao_recovery_retry_budget (
            walletId TEXT NOT NULL, network TEXT NOT NULL, genesisHash TEXT NOT NULL,
            transactionHash TEXT NOT NULL, outputIndex INTEGER NOT NULL,
            attempts INTEGER NOT NULL, cycleStartedAt INTEGER NOT NULL, lastAttemptAt INTEGER NOT NULL,
            nextEligibleAt INTEGER NOT NULL,
            PRIMARY KEY(walletId, network, genesisHash, transactionHash, outputIndex))""")
    }
}

/**
 * The background event detector tables: the watched wallets with their scan watermarks, and the
 * at-most-once event claims. Two new tables and one index; nothing existing is touched.
 *
 * This was the ios/m4 branch's own 20 -> 21 before public main shipped a different 21 (the history
 * archive). It is renumbered to 21 -> 22 so a device that took public 1.8.10 (main's 21) and a
 * device on the last ios/m4 build (event tables at 21, no archive tables) both land on the same 22.
 * A device that already has the archive tables keeps its archive rows untouched; a device without
 * them runs main's 20 -> 21 step, which is the only step that writes the archive copy. No step
 * touches sync_progress or the balance cache, so every wallet keeps its sync point and balance.
 */
val MIGRATION_21_22 = object : Migration(21, 22) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val hasArchive = db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'history_archive'")
            .use { it.moveToFirst() }
        if (!hasArchive) MIGRATION_20_21.migrate(db)
        db.execSQL("""CREATE TABLE IF NOT EXISTS `event_watch` (
            `walletId` TEXT NOT NULL, `network` TEXT NOT NULL, `lockArgs` TEXT NOT NULL,
            `baselineBlock` INTEGER, `scannedBlock` INTEGER NOT NULL, `retired` INTEGER NOT NULL,
            `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`walletId`, `network`))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `event_claims` (
            `claimKey` TEXT NOT NULL, `walletId` TEXT NOT NULL, `network` TEXT NOT NULL,
            `kind` TEXT NOT NULL, `blockNumber` INTEGER NOT NULL, `claimedAt` INTEGER NOT NULL,
            PRIMARY KEY(`claimKey`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_event_claims_wallet_network` ON `event_claims` (`walletId`, `network`)")
    }
}

/** Preserve legacy history before any verifier cleanup can erase display fields. */
val MIGRATION_20_21 = object : Migration(20, 21) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS history_script_recovery_jobs (parentWalletId TEXT NOT NULL, network TEXT NOT NULL, scriptJson TEXT NOT NULL, generation TEXT NOT NULL, targetBlock INTEGER, status TEXT NOT NULL, PRIMARY KEY(parentWalletId, network, scriptJson))")
        db.execSQL("CREATE TABLE IF NOT EXISTS dao_history_archive (walletId TEXT NOT NULL, network TEXT NOT NULL, txHash TEXT NOT NULL, outputIndex TEXT NOT NULL, depositBlockHint INTEGER, withdrawBlockHint INTEGER, capacityHint INTEGER, statusHint TEXT, PRIMARY KEY(walletId, network, txHash, outputIndex))")
        db.execSQL("INSERT OR IGNORE INTO dao_history_archive SELECT walletId, network, txHash, `index`, depositBlockNumber, withdrawBlockNumber, capacity, status FROM dao_cells")
        db.execSQL("CREATE TABLE IF NOT EXISTS history_archive (walletId TEXT NOT NULL, network TEXT NOT NULL, txHash TEXT NOT NULL, blockNumberHint TEXT, timestampHint INTEGER, balanceChangeHint TEXT, directionHint TEXT, feeHint TEXT, PRIMARY KEY(walletId, network, txHash))")
        db.execSQL("CREATE TABLE IF NOT EXISTS history_recovery_jobs (walletId TEXT NOT NULL, network TEXT NOT NULL, generation TEXT NOT NULL, startBlock INTEGER NOT NULL, previousLightStart INTEGER, previousSavedBlock INTEGER, targetBlock INTEGER, scriptJson TEXT, status TEXT NOT NULL, PRIMARY KEY(walletId, network))")
        db.execSQL("CREATE TABLE IF NOT EXISTS history_recovery_epochs (network TEXT NOT NULL, generation TEXT NOT NULL, PRIMARY KEY(network))")
        db.execSQL("INSERT OR IGNORE INTO history_archive SELECT walletId, network, txHash, CASE WHEN status = 'UNVERIFIED' THEN NULL ELSE blockNumber END, CASE WHEN timestamp > 0 THEN timestamp ELSE NULL END, CASE WHEN status = 'UNVERIFIED' THEN NULL ELSE balanceChange END, NULLIF(direction, ''), CASE WHEN status = 'UNVERIFIED' THEN NULL ELSE fee END FROM transactions WHERE NOT (isLocal = 1 AND status IN ('PENDING', 'FAILED'))")
        // No recovery jobs: an upgrade keeps every wallet's sync point. The
        // archive copies above are the only data this step writes; a later
        // chain-cache handoff reads them to find each wallet's own start.
    }
}

/**
 * Sync diet step 4 (K4): `sync_start` replaces `sync_progress`. Each wallet's start moves across,
 * lowered to its old saved point when that is known (a saved point of 0 means "unknown" and is
 * ignored), and `sync_progress` is dropped. The statements are the shared database's 5 -> 6 ones
 * ([SyncStartMigration]). Room runs the migration in one transaction; it is safe on a database
 * where it half ran (the table is created only if missing, an existing start is only ever lowered)
 * and on one with no `sync_progress` at all.
 */
val MIGRATION_22_23 = object : Migration(22, 23) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(SyncStartMigration.CREATE_TABLE)
        val hasProgress = db.query(SyncStartMigration.HAS_PROGRESS).use { it.moveToFirst() }
        if (hasProgress) {
            db.execSQL(SyncStartMigration.COPY_FROM_PROGRESS)
            db.execSQL(SyncStartMigration.LOWER_FROM_PROGRESS)
        }
        db.execSQL(SyncStartMigration.DROP_PROGRESS)
    }
}

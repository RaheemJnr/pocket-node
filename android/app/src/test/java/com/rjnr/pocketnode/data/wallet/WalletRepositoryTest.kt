package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.data.crypto.writeBackup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.crypto.KeystoreEncryptionManager
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.MIGRATION_1_2
import com.rjnr.pocketnode.data.database.MIGRATION_2_3
import com.rjnr.pocketnode.data.database.MIGRATION_3_4
import com.rjnr.pocketnode.data.database.MIGRATION_4_5
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.database.entity.PendingDaoUnlockEntity
import com.rjnr.pocketnode.data.database.entity.PendingDaoWithdrawEntity
import com.rjnr.pocketnode.data.crypto.KeyStoreMigrationHelper
import com.rjnr.pocketnode.data.crypto.KeystoreV2MigrationHelper
import com.rjnr.pocketnode.data.crypto.WalletKeyBundle
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WalletRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var walletDao: WalletDao
    private lateinit var keyManager: KeyManager
    private lateinit var walletPreferences: WalletPreferences
    private lateinit var mnemonicManager: MnemonicManager
    private lateinit var encryptionManager: KeystoreEncryptionManager
    private lateinit var v2Helper: KeystoreV2MigrationHelper
    private lateinit var repo: WalletRepository

    private suspend fun fakePersistV2(
        walletId: WalletRepository.Creation,
        bundle: WalletKeyBundle,
        walletType: String = KeyManager.WALLET_TYPE_MNEMONIC,
    ): WalletKeyWriter.Result = persistVerifiedFixture(db, walletId, bundle)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        walletDao = db.walletDao()
        mnemonicManager = MnemonicManager()
        keyManager = KeyManager(context, mnemonicManager, NoopLogger)
        encryptionManager = KeystoreEncryptionManager.createForTest()
        val migrationPrefs = context.getSharedPreferences("test_repo_migration", Context.MODE_PRIVATE)
        migrationPrefs.edit().clear().commit()
        keyManager.keyStoreMigrationHelper = KeyStoreMigrationHelper(db.keyMaterialDao(), encryptionManager, migrationPrefs, NoopLogger, database = db)
        v2Helper = KeystoreV2MigrationHelper(db.keyMaterialDao(), encryptionManager, migrationPrefs, logger = NoopLogger, database = db)
        walletPreferences = WalletPreferences(context, NoopLogger)
        repo = WalletRepository(
            walletDao, keyManager, walletPreferences, walletPreferences, mnemonicManager, db,
            db.transactionDao(), db.balanceCacheDao(), db.daoCellDao(),
            db.pendingDaoWithdrawDao(), db.pendingDaoUnlockDao(), db.keyMaterialDao(),
            db.subAccountCandidateDao(), SubAccountDiscovery(mnemonicManager, keyManager), walletPreferences, NoopLogger, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime()
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun newRepo(dao: WalletDao = walletDao, km: KeyManager = keyManager, keys: com.rjnr.pocketnode.data.database.dao.KeyMaterialDao = db.keyMaterialDao(), mnemonics: MnemonicManager = mnemonicManager, housekeepingPrefs: WalletPreferences = walletPreferences, eventCleanup: com.rjnr.pocketnode.data.events.WalletEventCleanup = com.rjnr.pocketnode.data.events.WalletEventCleanup.None) = WalletRepository(
        dao, km, walletPreferences, walletPreferences, mnemonics, db,
        db.transactionDao(), db.balanceCacheDao(), db.daoCellDao(),
        db.pendingDaoWithdrawDao(), db.pendingDaoUnlockDao(), keys,
        db.subAccountCandidateDao(), SubAccountDiscovery(mnemonics, km), housekeepingPrefs, NoopLogger, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(),
        eventCleanup = eventCleanup,
    )

    @Test
    fun `verified backup witness marks exact protected record without legacy backup fallback`() = runTest {
        val created = repo.createWallet("Backup", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow().let { walletDao.getById(it.walletId)!! }
        val marker = db.keyMaterialDao().getByWalletId(created.walletId)!!
        val vault = db.walletVaultDao().get(created.walletId)!!
        val profile = db.walletVaultDao().profile()!!
        val witness = WalletBackupWitness(created, marker, vault, profile)
        val noLegacy = io.mockk.spyk(keyManager)
        io.mockk.coEvery { noLegacy.setMnemonicBackedUpForWallet(any(), any()) } throws AssertionError("Legacy backup writer must never run")
        assertTrue(newRepo(km = noLegacy).markVerifiedMnemonicBackup(witness))
        assertTrue(db.keyMaterialDao().getMnemonicBackedUp(created.walletId)!!)
        assertArrayEquals(vault.envelope, db.walletVaultDao().get(created.walletId)!!.envelope)
    }

    @Test
    fun `verified backup witness refuses changed identity marker generation envelope profile and pending cleanup`() = runTest {
        val created = repo.createWallet("Backup", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow().let { walletDao.getById(it.walletId)!! }
        val marker = db.keyMaterialDao().getByWalletId(created.walletId)!!
        val vault = db.walletVaultDao().get(created.walletId)!!
        val profile = db.walletVaultDao().profile()!!
        val witness = WalletBackupWitness(created, marker, vault, profile)
        val changes: List<suspend () -> Unit> = listOf(
            { walletDao.update(created.copy(name = "Replacement")) },
            { db.keyMaterialDao().delete(created.walletId) },
            { db.keyMaterialDao().upsert(marker.copy(kdfVersion = 1)) },
            { db.keyMaterialDao().upsert(marker.copy(updatedAt = marker.updatedAt + 1)) },
            { db.walletVaultDao().update(vault.copy(generation = vault.generation + 1)) },
            { db.walletVaultDao().update(vault.copy(envelope = vault.envelope.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })) },
            { db.walletVaultDao().update(vault.copy(profileGeneration = vault.profileGeneration + 1)) },
            { db.walletVaultDao().update(vault.copy(cleanupPending = true)) },
            { db.walletVaultDao().updateProfile(profile.copy(envelope = profile.envelope.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })) },
        )
        for (change in changes) {
            change()
            assertFalse(repo.markVerifiedMnemonicBackup(witness))
            assertFalse(db.keyMaterialDao().getMnemonicBackedUp(created.walletId) ?: false)
            walletDao.update(created); db.keyMaterialDao().upsert(marker)
            db.walletVaultDao().update(vault); db.walletVaultDao().updateProfile(profile)
        }
    }

    /** #563 review F3: a switch that fails part-way leaves the old wallet active, never none. */
    @Test
    fun `cancelled creation clears derived seed and key after consumer returns`() = runTest {
        val watched = io.mockk.spyk(mnemonicManager)
        lateinit var seed: ByteArray
        lateinit var key: ByteArray
        io.mockk.every { watched.mnemonicToSeed(any(), any()) } answers { callOriginal().also { seed = it } }
        io.mockk.every { watched.mnemonicToPrivateKey(any(), any()) } answers { callOriginal().also { key = it } }
        val result = newRepo(mnemonics = watched).createWallet("Cancelled", { _, _ ->
            assertTrue("key must survive until its consumer finishes", key.any { it != 0.toByte() })
            WalletKeyWriter.Result.Cancelled
        })
        assertTrue(result.isFailure)
        assertTrue("derived key cleared", key.all { it == 0.toByte() })
        assertTrue("intermediate seed cleared", seed.all { it == 0.toByte() })
        assertEquals(0, walletDao.count())
        assertTrue(db.walletVaultDao().all().isEmpty())
    }

    @Test
    fun `rollback refuses a newer protection generation`() = runTest {
        val previous = repo.createWallet("Previous", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val added = repo.createWallet("Added", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val crypto = com.rjnr.pocketnode.data.vault.WalletEnvelopeCrypto()
        val store = com.rjnr.pocketnode.data.vault.WalletVaultStore(db, crypto, kotlinx.coroutines.Dispatchers.Unconfined)
        store.rotate("public test wallet passphrase".toCharArray(), "rotated test wallet passphrase".toCharArray())
        val rotated = db.walletVaultDao().get(added.walletId)!!
        assertTrue(runCatching { repo.rollbackAddedWallet(added, previous.walletId) }.isFailure)
        assertNotNull(walletDao.getById(added.walletId))
        assertArrayEquals(rotated.envelope, db.walletVaultDao().get(added.walletId)!!.envelope)
    }

    @Test
    fun `selection failure after commit retains referenced wallet and previous selection`() = runTest {
        val previous = repo.createWallet("Previous", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val failing = object : WalletDao by walletDao {
            override suspend fun activate(walletId: String) = throw IllegalStateException("disk I/O error")
        }
        assertTrue(newRepo(dao = failing).createWallet("New", { id, bundle -> fakePersistV2(id, bundle) }).isFailure)
        assertEquals(previous.walletId, walletDao.getActive()?.walletId)
        val retained = walletDao.getAll().single { it.walletId != previous.walletId }
        assertNotNull(db.walletVaultDao().get(retained.walletId))
        assertEquals(3, db.keyMaterialDao().getKdfVersion(retained.walletId))
    }

    @Test
    fun `rollback refuses a replaced wallet identity`() = runTest {
        val previous = repo.createWallet("Previous", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val added = repo.createWallet("Added", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val replacement = added.copy(mainnetAddress = "a different identity")
        walletDao.update(replacement)
        assertTrue(runCatching { repo.rollbackAddedWallet(added, previous.walletId) }.isFailure)
        assertEquals(replacement, walletDao.getById(added.walletId))
        assertNotNull(db.walletVaultDao().get(added.walletId))
        assertEquals(added.walletId, walletDao.getActive()?.walletId)
    }

    @Test
    fun `a switch that fails part-way leaves the previous wallet active`() = runTest {
        val first = repo.createWallet(
            name = "First",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val second = repo.createWallet(
            name = "Second",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        assertEquals(second.walletId, walletDao.getActive()?.walletId)
        val failing = object : WalletDao by walletDao {
            override suspend fun activate(walletId: String) = throw IllegalStateException("disk I/O error")
        }

        val error = runCatching { newRepo(dao = failing).switchActiveWallet(first.walletId) }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(second.walletId, walletDao.getActive()?.walletId)
        assertEquals(second.walletId, walletPreferences.getActiveWalletId())
    }

    /** #563 review F3: the same holds for the switch inside a rollback. */
    @Test
    fun `a rollback whose switch fails part-way keeps the added wallet active`() = runTest {
        val previous = repo.createWallet(
            name = "Previous",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val added = repo.createWallet(
            name = "Added",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val failing = object : WalletDao by walletDao {
            override suspend fun activate(walletId: String) = throw IllegalStateException("disk I/O error")
        }

        val error = runCatching { newRepo(dao = failing).rollbackAddedWallet(added, previous.walletId) }
            .exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(added.walletId, walletDao.getActive()?.walletId)
        assertNotNull(walletDao.getById(added.walletId))
        assertNotNull(walletDao.getById(previous.walletId))
    }

    /** #563 review F4: a transient key-deletion failure is retried once. */
    @Test
    fun `deleteWallet retries a failed key deletion once`() = runTest {
        val gone = repo.createWallet(
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.createWallet(
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val km = io.mockk.spyk(keyManager)
        var calls = 0
        io.mockk.coEvery { km.deleteWalletKeys(any()) } coAnswers {
            assertTrue("Room must exclude replacement commits through file cleanup", db.inTransaction())
            calls++
            if (calls == 1) throw IllegalStateException("keystore busy")
            keyManager.deleteWalletKeys(firstArg())
        }

        newRepo(km = km).deleteWallet(gone.walletId)

        assertEquals(2, calls)
        assertNull(walletDao.getById(gone.walletId))
        assertNull(db.keyMaterialDao().getByWalletId(gone.walletId))
    }

    /** #563 review F4: the rows are gone, so a key deletion that keeps failing does not fail the delete. */
    @Test
    fun `deleteWallet whose key cleanup keeps failing reports removed wallet with pending cleanup`() = runTest {
        val gone = repo.createWallet(
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.createWallet(
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val km = io.mockk.spyk(keyManager)
        io.mockk.coEvery { km.deleteWalletKeys(any()) } throws IllegalStateException("keystore gone")

        val failure = runCatching { newRepo(km = km).deleteWallet(gone.walletId) }.exceptionOrNull()

        assertNotNull("Post-commit cleanup failure must not be silently swallowed", failure)
        io.mockk.coVerify(exactly = 2) { km.deleteWalletKeys(gone.walletId) }
        assertNull(walletDao.getById(gone.walletId))
    }

    @Test
    fun `createWallet inserts entity and sets active`() = runTest {
        val wallet = repo.createWallet(
            name = "Test Wallet",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        assertEquals("Test Wallet", wallet.name)
        assertEquals("mnemonic", wallet.type)
        assertTrue(wallet.isActive)
        assertTrue(wallet.mainnetAddress.startsWith("ckb1"))
        assertTrue(wallet.testnetAddress.startsWith("ckt1"))
        assertEquals("m/44'/309'/0'/0/0", wallet.derivationPath)

        // Verify stored in DB
        val fromDb = walletDao.getById(wallet.walletId)
        assertNotNull(fromDb)
        assertEquals(wallet.walletId, fromDb!!.walletId)

        // Verify a key_material row exists at kdfVersion=2.
        val keyEntity = db.keyMaterialDao().getByWalletId(wallet.walletId)
        assertNotNull(keyEntity)
        assertEquals(3, keyEntity!!.kdfVersion)

        // Verify active wallet pref
        assertEquals(wallet.walletId, walletPreferences.getActiveWalletId())
    }

    @Test
    fun `switchActiveWallet deactivates old and activates new`() = runTest {
        val wallet1 = repo.createWallet(
            name = "Wallet 1",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val wallet2 = repo.createWallet(
            name = "Wallet 2",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        // Wallet 2 is active after creation
        assertFalse(walletDao.getById(wallet1.walletId)!!.isActive)
        assertTrue(walletDao.getById(wallet2.walletId)!!.isActive)

        // Switch back to wallet 1
        repo.switchActiveWallet(wallet1.walletId)
        assertTrue(walletDao.getById(wallet1.walletId)!!.isActive)
        assertFalse(walletDao.getById(wallet2.walletId)!!.isActive)
        assertEquals(wallet1.walletId, walletPreferences.getActiveWalletId())
    }

    @Test
    fun `deleteWallet removes entity and key material`() = runTest {
        val wallet1 = repo.createWallet(
            name = "Wallet 1",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val wallet2 = repo.createWallet(
            name = "Wallet 2",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        // wallet1 is no longer active, so we can delete it
        repo.deleteWallet(wallet1.walletId)

        assertNull(walletDao.getById(wallet1.walletId))
        assertNull(db.keyMaterialDao().getByWalletId(wallet1.walletId))
        assertNull(db.walletVaultDao().get(wallet1.walletId))

        // wallet2 should still exist
        assertNotNull(walletDao.getById(wallet2.walletId))
    }

    @Test
    fun `deleteWallet clears the in-flight DAO markers of that wallet only`() = runTest {
        val wallet1 = repo.createWallet(
            name = "Wallet 1",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val wallet2 = repo.createWallet(
            name = "Wallet 2",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        // Distinct outpoints per wallet: both marker tables are keyed by the
        // outpoint alone, so reusing one would just overwrite the other's row
        // and the scoping assertion below would prove nothing.
        listOf(wallet1 to "aa", wallet2 to "bb").forEach { (wallet, tag) ->
            db.pendingDaoWithdrawDao().upsert(
                PendingDaoWithdrawEntity(
                    depositTxHash = "0x" + tag.repeat(32),
                    depositIndex = "0x0",
                    withdrawTxHash = "0x" + "22".repeat(32),
                    walletId = wallet.walletId,
                    network = "TESTNET",
                    createdAt = 0L,
                )
            )
            db.pendingDaoUnlockDao().upsert(
                PendingDaoUnlockEntity(
                    withdrawingTxHash = "0x" + tag.repeat(32),
                    withdrawingIndex = "0x1",
                    unlockTxHash = "0x" + "44".repeat(32),
                    walletId = wallet.walletId,
                    network = "TESTNET",
                    createdAt = 0L,
                )
            )
        }
        for (wallet in listOf(wallet1, wallet2)) {
            db.daoRecoveryDao().putGuard(com.rjnr.pocketnode.data.database.entity.DaoRecoveryEntity(
                wallet.walletId, "TESTNET", "genesis", wallet.walletId, 16, 1000, 100, "script", 200, "block", "store", "run", 1))
            db.daoRecoveryDao().putBudget(com.rjnr.pocketnode.data.database.entity.DaoRecoveryRetryEntity(
                wallet.walletId, "TESTNET", "genesis", wallet.walletId, 16, 3, 1000, 1050, 601050))
        }
        assertEquals(1, db.pendingDaoUnlockDao().getByWalletAndNetwork(wallet1.walletId, "TESTNET").size)

        repo.deleteWallet(wallet1.walletId)
        assertTrue(db.daoRecoveryDao().guards("TESTNET", wallet1.walletId, 16).isEmpty())
        assertNull(db.daoRecoveryDao().budget(wallet1.walletId, "TESTNET", "genesis", wallet1.walletId, 16))
        assertEquals(1, db.daoRecoveryDao().guards("TESTNET", wallet2.walletId, 16).size)
        assertNotNull(db.daoRecoveryDao().budget(wallet2.walletId, "TESTNET", "genesis", wallet2.walletId, 16))

        // Left behind, a marker re-attaches to a wallet re-imported under the
        // same id and overlays a confirming state on a position with nothing
        // in flight.
        assertTrue(db.pendingDaoWithdrawDao().getByWalletAndNetwork(wallet1.walletId, "TESTNET").isEmpty())
        assertTrue(db.pendingDaoUnlockDao().getByWalletAndNetwork(wallet1.walletId, "TESTNET").isEmpty())
        assertEquals(1, db.pendingDaoWithdrawDao().getByWalletAndNetwork(wallet2.walletId, "TESTNET").size)
        assertEquals(1, db.pendingDaoUnlockDao().getByWalletAndNetwork(wallet2.walletId, "TESTNET").size)
    }

    @Test
    fun `importRawKey creates raw_key wallet`() = runTest {
        @Suppress("SpellCheckingInspection")
        val privateKeyHex = "a".repeat(64) // 32 bytes of 0xaa

        val wallet = repo.importRawKey(
            privateKeyHex = privateKeyHex,
            name = "Raw Key Wallet",
            persistKeys = { walletId, bundle ->
                fakePersistV2(walletId, bundle, walletType = KeyManager.WALLET_TYPE_RAW_KEY)
            },
        ).getOrThrow()

        assertEquals("Raw Key Wallet", wallet.name)
        assertEquals("raw_key", wallet.type)
        assertNull(wallet.derivationPath)
        assertTrue(wallet.isActive)
        assertTrue(wallet.mainnetAddress.startsWith("ckb1"))
    }

    @Test
    fun `createSubAccount derives from parent mnemonic`() = runTest {
        // Generate a fresh mnemonic; we need to feed it back in as parentMnemonic
        // since the repo no longer reads from V1 storage.
        val parentWords = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val parent = repo.importFromMnemonic(
            words = parentWords,
            name = "Parent",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        val sub = repo.createSubAccount(
            parentWalletId = parent.walletId,
            name = "Sub Account",
            parentMnemonic = parentWords,
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        assertEquals("Sub Account", sub.name)
        assertEquals(parent.walletId, sub.parentWalletId)
        assertTrue(sub.accountIndex > 0)
        assertTrue(sub.isActive)
        // Sub-account should have different address than parent
        assertNotEquals(parent.mainnetAddress, sub.mainnetAddress)
    }

    /**
     * Discovery restore (#82 phase 2): explicitIndex recreates the account
     * at the EXACT index whose script had history, not max+1. Same index
     * must derive the same address a manual creation would have, and a
     * taken index must be refused rather than silently shifted.
     */
    @Test
    fun `createSubAccount explicitIndex restores the requested index`() = runTest {
        val parentWords = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val parent = repo.importFromMnemonic(
            words = parentWords,
            name = "Parent",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        // Restore index 3 directly (indices 1-2 not yet restored).
        val sub3 = repo.createSubAccount(
            parentWalletId = parent.walletId,
            name = "Sub 3",
            parentMnemonic = parentWords,
            explicitIndex = 3,
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        assertEquals(3, sub3.accountIndex)
        assertEquals("m/44'/309'/3'/0/0", sub3.derivationPath)

        // Same index again: refused.
        val dup = repo.createSubAccount(
            parentWalletId = parent.walletId,
            name = "Sub 3 again",
            parentMnemonic = parentWords,
            explicitIndex = 3,
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        )
        assertTrue(dup.isFailure)

        // Address parity with the derivation contract: restoring index 3
        // yields the address the discovery candidate's args imply.
        val expectedArgs = SubAccountDiscovery(mnemonicManager, keyManager)
            .deriveCandidates(parentWords).first { it.accountIndex == 3 }.scriptArgs
        val restoredArgs = keyManager.deriveLockScriptFromAddress(sub3.testnetAddress).args
        assertEquals(expectedArgs, restoredArgs)

        // Default max+1 path still works around the explicit row: next
        // auto-create lands at 4 (max existing is 3).
        val sub4 = repo.createSubAccount(
            parentWalletId = parent.walletId,
            name = "Sub 4",
            parentMnemonic = parentWords,
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        assertEquals(4, sub4.accountIndex)
    }

    /**
     * #623: a restored candidate must start at the lower of the parent's saved
     * height and its own scan progress, never above its own cursor.
     */
    private suspend fun restoreWithProgress(
        parentSaved: Long?,
        registeredFrom: Long,
        cursor: Long?,
        parentStart: Long = parentSaved ?: 0L,
        switchTo: NetworkType? = null,
        snapshot: CursorSnapshot? = null,
    ): com.rjnr.pocketnode.data.storage.SyncStartRow? {
        val words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val parent = repo.importFromMnemonic(
            words = words,
            name = "Parent",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val path = SubAccountDiscovery.accountPath(2)
        db.subAccountCandidateDao().updateRegisteredFrom(parent.walletId, path, registeredFrom)
        db.subAccountCandidateDao().updateState(
            parent.walletId, path,
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity.STATE_FOUND,
        )
        lastCandidateArgs = db.subAccountCandidateDao().getForParent(parent.walletId)
            .first { it.derivationPath == path }.scriptArgs
        for (net in listOf("MAINNET", "TESTNET")) {
            db.syncStartDao().seed(parent.walletId, net, parentStart, 0L)
        }
        if (parentSaved != null) parentAt(parent, parentSaved) else parentLock = null
        walletPreferences.setSelectedNetwork(NetworkType.TESTNET)
        val sub = newRepoWithCursor(ScriptCursorProbe { args ->
            // A network switch committed between the cursor read and the write.
            switchTo?.let { walletPreferences.setSelectedNetwork(it) }
            if (cursor == null) emptyMap() else args.associateWith { cursor }
        }).createSubAccount(
            parentWalletId = parent.walletId,
            name = "Sub 2",
            parentMnemonic = words,
            explicitIndex = 2,
            cursorSnapshot = snapshot?.let { it.copy(cursors = it.cursors.mapKeys { lastCandidateArgs!! }) },
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        lastRestoredWalletId = sub.walletId
        return db.syncStartDao().get(sub.walletId, (switchTo ?: NetworkType.TESTNET).name)
    }

    private var lastRestoredWalletId: String? = null
    private var lastCandidateArgs: String? = null

    /** The parent lock script the light client reports, and its cursor. */
    private var parentLock: com.rjnr.pocketnode.data.gateway.models.Script? = null
    private var parentCursor: Long? = null

    /** The light client lists [parent]'s lock with its cursor at [block]. */
    private fun parentAt(parent: com.rjnr.pocketnode.data.database.entity.WalletEntity, block: Long) {
        parentLock = WalletDerivation.lockScriptFromAddress(parent.testnetAddress.ifBlank { parent.mainnetAddress })
        parentCursor = block
    }

    private fun newRepoWithCursor(probe: ScriptCursorProbe) = WalletRepository(
        walletDao, keyManager, walletPreferences, walletPreferences, mnemonicManager, db,
        db.transactionDao(), db.balanceCacheDao(), db.daoCellDao(),
        db.pendingDaoWithdrawDao(), db.pendingDaoUnlockDao(), db.keyMaterialDao(),
        db.subAccountCandidateDao(), SubAccountDiscovery(mnemonicManager, keyManager), walletPreferences, NoopLogger, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(),
        scriptCursorProbe = probe,
        parentSyncPosition = parentPosition(),
    )

    /**
     * The production rule (SyncPositions) over this test's database, with a
     * light client that knows no record: the parent's position is its cursor
     * (see [parentAt]), or none.
     */
    private fun parentPosition(): ParentSyncPosition {
        val store = com.rjnr.pocketnode.data.storage.RoomKmpSyncStartStore(db.syncStartDao())
        // get_scripts lists the parent's lock at its cursor; the record read is unavailable.
        val light = io.mockk.mockk<com.rjnr.pocketnode.data.gateway.LightClientApi>(relaxed = true) {
            io.mockk.every { getScripts() } answers {
                val lock = parentLock
                val cursor = parentCursor
                if (lock == null || cursor == null) "[]" else {
                    val script = kotlinx.serialization.json.Json.encodeToString(
                        com.rjnr.pocketnode.data.gateway.models.Script.serializer(), lock,
                    )
                    """[{"script":$script,"script_type":"lock","block_number":"0x${cursor.toString(16)}"}]"""
                }
            }
        }
        val positions = com.rjnr.pocketnode.data.sync.state.SyncPositions(
            light, store,
            com.rjnr.pocketnode.data.storage.EmptyTransactionStore, null, NoopLogger,
            kotlin.coroutines.EmptyCoroutineContext,
        )
        return ParentSyncPosition { id, net, lock -> positions.syncPosition(id, net, lock)?.block }
    }

    @Test
    fun `restored candidate starts at its live cursor when below parent`() = runTest {
        val row = restoreWithProgress(parentSaved = 299_000L, registeredFrom = 100_000L, cursor = 120_000L)!!
        assertEquals(120_000L, row.startBlock)
        // Heights are chain-specific: the non-active network gets no row.
        assertNull(db.syncStartDao().get(lastRestoredWalletId!!, "MAINNET"))
    }

    @Test
    fun `restored candidate starts at the parent's start when the parent has no sync position`() = runTest {
        // No record and no cursor for the parent: its start choice stands in,
        // and is never above the old saved point the migration folded into it.
        val row = restoreWithProgress(parentSaved = null, registeredFrom = 0L, cursor = 400_000L, parentStart = 250_000L)!!
        assertEquals(250_000L, row.startBlock)
    }

    @Test
    fun `restored candidate copies no row when cursor unavailable`() = runTest {
        // registeredFromBlock has no network column and the parent's
        // lightStartBlockNumber is its last re-registration point, not its
        // coverage, so neither is a fallback.
        assertNull(
            restoreWithProgress(
                parentSaved = 299_000L, registeredFrom = 100_000L, cursor = null, parentStart = 150_000L,
            )
        )
    }

    @Test
    fun `cursor read before a network switch is not applied to the new network`() = runTest {
        assertNull(
            restoreWithProgress(
                parentSaved = 299_000L, registeredFrom = 0L, cursor = 280_000L,
                parentStart = 150_000L, switchTo = NetworkType.MAINNET,
            )
        )
        assertNull(db.syncStartDao().get(lastRestoredWalletId!!, "TESTNET"))
    }

    @Test
    fun `batch restore uses the snapshot taken before the first activation`() = runTest {
        // The live probe no longer sees the candidate (the first restored child
        // replaced the script set); the snapshot still carries its cursor.
        val row = restoreWithProgress(
            parentSaved = 299_000L, registeredFrom = 0L, cursor = null,
            snapshot = CursorSnapshot(NetworkType.TESTNET, mapOf("any" to 130_000L)),
        )!!
        assertEquals(130_000L, row.startBlock)
    }

    @Test
    fun `snapshot read on another network is not applied`() = runTest {
        assertNull(
            restoreWithProgress(
                parentSaved = 299_000L, registeredFrom = 0L, cursor = 280_000L,
                snapshot = CursorSnapshot(NetworkType.MAINNET, mapOf("any" to 130_000L)),
            )
        )
    }

    /**
     * Review r2 L2: restoring a candidate through createSubAccount marks it
     * restored, and the restored child then registers from the start #624
     * seeded, not from genesis with historyRecovery.
     */
    @Test
    fun `createSubAccount restores the candidate and the child registers at its seeded start`() = runTest {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val parent = repo.importFromMnemonic(
            words = words,
            name = "Parent",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val path = SubAccountDiscovery.accountPath(2)
        db.subAccountCandidateDao().updateState(
            parent.walletId, path, com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity.STATE_FOUND,
        )
        val args = db.subAccountCandidateDao().getForParent(parent.walletId).first { it.derivationPath == path }.scriptArgs
        val childScript = keyManager.deriveLockScriptFromAddress(parent.testnetAddress).copy(args = args)
        val childScriptJson = json.encodeToString(com.rjnr.pocketnode.data.gateway.models.Script.serializer(), childScript)
        val generation = "a".repeat(32)
        db.historyRecovery().recordEpoch("TESTNET", generation)
        db.syncStartDao().seed(parent.walletId, "TESTNET", 299_000L, 0L)
        parentAt(parent, 299_000L)
        walletPreferences.setSelectedNetwork(NetworkType.TESTNET)

        val child = newRepoWithCursor(ScriptCursorProbe { a -> a.associateWith { 120_000L } }).createSubAccount(
            parentWalletId = parent.walletId,
            name = "Sub 2",
            parentMnemonic = words,
            explicitIndex = 2,
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        assertEquals(
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity.STATE_RESTORED,
            db.subAccountCandidateDao().getForParent(parent.walletId).first { it.derivationPath == path }.state,
        )
        val seeded = db.syncStartDao().get(child.walletId, "TESTNET")!!.startBlock
        assertEquals(120_000L, seeded)

        val payloads = mutableListOf<String>()
        val api = io.mockk.mockk<com.rjnr.pocketnode.data.gateway.LightClientApi>(relaxed = true) {
            io.mockk.every { setScripts(capture(payloads), any()) } returns true
        }
        val registry = object : com.rjnr.pocketnode.data.storage.WalletRegistry {
            override suspend fun allWallets() = listOf(
                com.rjnr.pocketnode.data.storage.WalletRecord(parent.walletId, parent.mainnetAddress, parent.testnetAddress, 1),
                com.rjnr.pocketnode.data.storage.WalletRecord(child.walletId, child.mainnetAddress, child.testnetAddress, 2),
            )
        }
        val coordinator = com.rjnr.pocketnode.data.gateway.SyncCoordinator(
            registry, io.mockk.mockk(relaxed = true),
            com.rjnr.pocketnode.data.storage.RoomSubAccountCandidateStore(db.subAccountCandidateDao()),
            io.mockk.mockk(relaxed = true), api, io.mockk.mockk(relaxed = true), json, NoopLogger,
            historyRecovery = db.historyRecovery(),
        )
        assertTrue(coordinator.setScriptsAndRecord(
            listOf(com.rjnr.pocketnode.data.gateway.models.JniScriptStatus(childScript, "lock", "0x" + seeded.toString(16))),
            listOf(child.walletId),
            com.rjnr.pocketnode.data.gateway.SyncCoordinator.CMD_SET_SCRIPTS_ALL,
            NetworkType.TESTNET,
        ))
        val sent = json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(com.rjnr.pocketnode.data.gateway.models.JniScriptStatus.serializer()),
            payloads.single(),
        ).single { it.script == childScript }
        assertEquals("0x" + seeded.toString(16), sent.blockNumber)
        assertFalse(sent.historyRecovery)
    }

    @Test
    fun `snapshotCandidateCursors reads all scripts in one call and records the network`() = runTest {
        walletPreferences.setSelectedNetwork(NetworkType.TESTNET)
        var calls = 0
        val snap = newRepoWithCursor(ScriptCursorProbe { args ->
            calls++
            args.filter { it != "0xcc" }.associateWith { 7L }
        }).snapshotCandidateCursors(listOf("0xaa", "0xbb", "0xcc"))
        assertEquals(1, calls)
        assertEquals(NetworkType.TESTNET, snap.network)
        assertEquals(mapOf("0xaa" to 7L, "0xbb" to 7L), snap.cursors)

        val failed = newRepoWithCursor(ScriptCursorProbe { error("jni") })
            .snapshotCandidateCursors(listOf("0xaa"))
        assertTrue(failed.cursors.isEmpty())
    }

    /**
     * #382 Tier 2: importing a seed must also record gap-limit candidates
     * along account 0's receiving/change chains, the paths Neuron spreads
     * funds across, so the auto-scan can register them for sync.
     */
    @Test
    fun `importFromMnemonic records chain-axis gap-limit candidates`() = runTest {
        val words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val parent = repo.importFromMnemonic(
            words = words,
            name = "Neuron Import",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        val candidates = db.subAccountCandidateDao().getForParent(parent.walletId)
        val chain = candidates.filter { it.accountIndex == 0 }
        val account = candidates.filter { it.accountIndex >= 1 }

        // chains {0,1} x {0..20} minus the parent's own 0/0 slot
        assertEquals(41, chain.size)
        assertTrue(chain.all { it.state == com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity.STATE_PENDING })
        assertTrue(chain.any { it.derivationPath == "m/44'/309'/0'/1/0" })
        assertTrue(chain.any { it.derivationPath == "m/44'/309'/0'/0/20" })
        assertTrue(chain.none { it.derivationPath == "m/44'/309'/0'/0/0" })

        // the parent's own args never appear as a candidate
        val parentArgs = keyManager.deriveLockScriptFromAddress(parent.testnetAddress).args
        assertTrue(chain.none { it.scriptArgs == parentArgs })

        // account-axis discovery (#82) is untouched
        assertEquals(SubAccountDiscovery.CANDIDATE_WINDOW, account.size)
    }

    /**
     * Chain-axis slots are scan targets, not wallets. createWallet (a fresh
     * seed that never existed elsewhere) must NOT record them, auto-scan is
     * an import-time behavior.
     */
    @Test
    fun `createWallet does not record chain-axis candidates`() = runTest {
        val wallet = repo.createWallet(
            name = "Fresh",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val chain = db.subAccountCandidateDao().getForParent(wallet.walletId)
            .filter { it.accountIndex == 0 }
        assertEquals(0, chain.size)
    }

    @Test
    fun `deleteWallet clears that wallet's sync progress and discovery slots only`() = runTest {
        val words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val keep = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val gone = repo.importFromMnemonic(
            words = words,
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        for (id in listOf(keep.walletId, gone.walletId)) {
            db.syncStartDao().seed(id, "TESTNET", 1L, 0L)
        }
        val keepSlots = db.subAccountCandidateDao().getForParent(keep.walletId).size
        assertTrue(keepSlots > 0)
        repo.switchActiveWallet(keep.walletId)

        repo.deleteWallet(gone.walletId)

        assertTrue(db.subAccountCandidateDao().getForParent(gone.walletId).isEmpty())
        assertNull(db.syncStartDao().get(gone.walletId, "TESTNET"))
        assertEquals(keepSlots, db.subAccountCandidateDao().getForParent(keep.walletId).size)
        assertNotNull(db.syncStartDao().get(keep.walletId, "TESTNET"))
    }

    @Test
    fun `rollbackAddedWallet removes only the added wallet and reactivates the previous one`() = runTest {
        val previous = repo.createWallet(
            name = "Previous",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val added = repo.createWallet(
            name = "Added",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        assertEquals(added.walletId, walletDao.getActive()?.walletId)

        val active = repo.rollbackAddedWallet(added, previous.walletId)

        assertEquals(previous.walletId, active.walletId)
        assertTrue(active.isActive)
        assertEquals(previous.walletId, walletDao.getActive()?.walletId)
        assertEquals(previous.walletId, walletPreferences.getActiveWalletId())
        assertNull(walletDao.getById(added.walletId))
        assertNull(db.keyMaterialDao().getByWalletId(added.walletId))
        assertNotNull(db.keyMaterialDao().getByWalletId(previous.walletId))
        assertEquals(1, walletDao.count())
    }

    @Test
    fun `rollbackAddedWallet with a missing previous wallet changes nothing`() = runTest {
        val added = repo.createWallet(
            name = "Added",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        val error = runCatching { repo.rollbackAddedWallet(added, "no-such-wallet") }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(added.walletId, walletDao.getActive()?.walletId)
        assertNotNull(db.keyMaterialDao().getByWalletId(added.walletId))
    }

    @Test
    fun `deleteWallet refuses to delete active wallet`() = runTest {
        val wallet1 = repo.createWallet(
            name = "Wallet 1",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        // wallet1 is still active
        val error = try {
            repo.deleteWallet(wallet1.walletId)
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertNotNull("Expected IllegalStateException", error)
        assertNotNull(walletDao.getById(wallet1.walletId))
    }

    @Test
    fun `importFromMnemonic rejects duplicate mnemonic by address`() = runTest {
        val words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        repo.importFromMnemonic(
            words = words,
            name = "Original",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        val result = repo.importFromMnemonic(
            words = words,
            name = "Duplicate",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        )
        val error = result.exceptionOrNull()
        assertNotNull("Expected IllegalArgumentException", error)
        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("already imported"))
    }

    @Test
    fun `importRawKey rejects duplicate key by address`() = runTest {
        @Suppress("SpellCheckingInspection")
        val pk = "b".repeat(64)
        repo.importRawKey(
            privateKeyHex = pk,
            name = "First",
            persistKeys = { walletId, bundle ->
                fakePersistV2(walletId, bundle, walletType = KeyManager.WALLET_TYPE_RAW_KEY)
            },
        ).getOrThrow()

        val result = repo.importRawKey(
            privateKeyHex = pk,
            name = "Second",
            persistKeys = { walletId, bundle ->
                fakePersistV2(walletId, bundle, walletType = KeyManager.WALLET_TYPE_RAW_KEY)
            },
        )
        val error = result.exceptionOrNull()
        assertNotNull("Expected IllegalArgumentException", error)
        assertTrue(error is IllegalArgumentException)
    }

    /**
     * #431: restored wallets used to start at the tip and show no history
     * because import left the sync mode unset, which defaults to NEW_WALLET.
     * Imports must now record RECENT explicitly, on both networks, so the
     * wallet's history window is fetched even if the post-import sheet is
     * dismissed.
     */
    @Test
    fun `importFromMnemonic defaults sync mode to RECENT on both networks`() = runTest {
        val words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE)
        val wallet = repo.importFromMnemonic(
            words = words,
            name = "Restored",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        assertEquals(
            SyncMode.RECENT,
            walletPreferences.getSyncMode(NetworkType.MAINNET, wallet.walletId)
        )
        assertEquals(
            SyncMode.RECENT,
            walletPreferences.getSyncMode(NetworkType.TESTNET, wallet.walletId)
        )
    }

    @Test
    fun `importRawKey defaults sync mode to RECENT on both networks`() = runTest {
        @Suppress("SpellCheckingInspection")
        val privateKeyHex = "c".repeat(64)

        val wallet = repo.importRawKey(
            privateKeyHex = privateKeyHex,
            name = "Restored Raw Key",
            persistKeys = { walletId, bundle ->
                fakePersistV2(walletId, bundle, walletType = KeyManager.WALLET_TYPE_RAW_KEY)
            },
        ).getOrThrow()

        assertEquals(
            SyncMode.RECENT,
            walletPreferences.getSyncMode(NetworkType.MAINNET, wallet.walletId)
        )
        assertEquals(
            SyncMode.RECENT,
            walletPreferences.getSyncMode(NetworkType.TESTNET, wallet.walletId)
        )
    }

    @Test
    fun `createWallet still defaults sync mode to NEW_WALLET on both networks`() = runTest {
        val wallet = repo.createWallet(
            name = "Fresh Wallet",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        assertEquals(
            SyncMode.NEW_WALLET,
            walletPreferences.getSyncMode(NetworkType.MAINNET, wallet.walletId)
        )
        assertEquals(
            SyncMode.NEW_WALLET,
            walletPreferences.getSyncMode(NetworkType.TESTNET, wallet.walletId)
        )
    }

    @Test
    fun `only one wallet is active at a time`() = runTest {
        repo.createWallet(
            name = "W1",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.createWallet(
            name = "W2",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.createWallet(
            name = "W3",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()

        val allWallets = walletDao.getAllWallets().first()
        val activeCount = allWallets.count { it.isActive }
        assertEquals(1, activeCount)
    }

    private fun failedBroadcast(hash: String, walletId: String) =
        com.rjnr.pocketnode.data.database.entity.PendingBroadcastEntity(
            txHash = hash,
            walletId = walletId,
            network = "TESTNET",
            signedTxJson = "{}",
            reservedInputs = "[]",
            state = "FAILED",
            submittedAtTipBlock = 0L,
            nullCount = 0,
            createdAt = 0L,
            lastCheckedAt = 0L,
        )

    @Test
    fun `deleteWallet removes that wallet's pending broadcasts only`() = runTest {
        val gone = repo.createWallet(
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val keep = repo.createWallet(
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val goneHash = "0x" + "aa".repeat(32)
        val keepHash = "0x" + "bb".repeat(32)
        db.pendingBroadcastDao().insert(failedBroadcast(goneHash, gone.walletId))
        db.pendingBroadcastDao().insert(failedBroadcast(keepHash, keep.walletId))

        repo.deleteWallet(gone.walletId)

        assertNull(db.pendingBroadcastDao().getFailedRow(goneHash))
        assertNotNull(db.pendingBroadcastDao().getFailedRow(keepHash))
    }

    private fun pinManagerWithPin(): com.rjnr.pocketnode.data.auth.PinManager {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return com.rjnr.pocketnode.data.auth.PinManager(
            ctx, com.rjnr.pocketnode.data.crypto.Blake2b(), NoopLogger,
        ).apply {
            testPrefs = ctx.getSharedPreferences("test_local_reset_pin", Context.MODE_PRIVATE)
            testPrefs!!.edit().clear().commit()
            argon2Iterations = 1
            argon2MemoryKb = 8
            argon2Parallelism = 1
            setBackupChecker { true }
            setPin("123456")
        }
    }

    private val backups by lazy {
        com.rjnr.pocketnode.data.crypto.KeyBackupManager(
            java.nio.file.Files.createTempDirectory("reset_backups").toFile(), NoopLogger, com.rjnr.pocketnode.data.wallet.WalletStorageBoundary(androidx.test.core.app.ApplicationProvider.getApplicationContext())).apply {
            argon2Iterations = 1
            argon2MemoryKb = 8
            argon2Parallelism = 1
        }
    }

    /** The legacy single-wallet key store, as plain prefs (no KeyStore in unit tests). */
    private val legacyPrefs by lazy {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("test_local_reset_legacy", Context.MODE_PRIVATE).also {
            it.edit().clear().commit()
            keyManager.testPrefs = it
        }
    }

    private fun localReset(
        repository: WalletRepository = repo,
        pinManager: com.rjnr.pocketnode.data.auth.PinManager,
        cacheManager: com.rjnr.pocketnode.data.gateway.CacheManager = io.mockk.mockk(relaxed = true),
        daoSyncManager: com.rjnr.pocketnode.data.gateway.DaoSyncManager = io.mockk.mockk(relaxed = true),
    ): com.rjnr.pocketnode.data.gateway.LocalWalletReset {
        legacyPrefs
        return com.rjnr.pocketnode.data.gateway.LocalWalletReset(
            repository, keyManager, db.keyMaterialDao(), backups, cacheManager, daoSyncManager, pinManager,
            recoveryState,
        )
    }

    private val recoveryState by lazy {
        RecoveryStateStore(androidx.test.core.app.ApplicationProvider.getApplicationContext())
    }

    private fun backupMaterial() = com.rjnr.pocketnode.data.crypto.KeyMaterial(
        privateKey = "a".repeat(64),
        walletType = "raw_key",
        mnemonicBackedUp = true,
    )

    private suspend fun seedEventRows(id: String) {
        for (network in listOf("MAINNET", "TESTNET")) {
            db.eventDao().upsertWatch(id, network, "0xargs-$id", 1L)
            db.eventDao().commitScan(
                id, network,
                listOf(com.rjnr.pocketnode.data.database.entity.EventClaimEntity("rx:$network:$id:0xtx", id, network, "rx", 5L, 1L)),
                5L, 2L,
            )
        }
    }

    @Test
    fun `a stale seed after deleteWallet cannot bring the wallet back`() = runTest {
        val keep = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val gone = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.switchActiveWallet(keep.walletId)
        val store = com.rjnr.pocketnode.data.storage.RoomChainEventStore(db.eventDao())
        val detector = com.rjnr.pocketnode.data.events.ChainEventDetector(
            store, io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(),
            kotlinx.serialization.json.Json, NoopLogger, com.rjnr.pocketnode.core.time.SystemClock,
        )
        val seed = listOf(
            com.rjnr.pocketnode.data.events.WatchedWallet(keep.walletId, "0x" + "11".repeat(20)),
            com.rjnr.pocketnode.data.events.WatchedWallet(gone.walletId, "0x" + "22".repeat(20)),
        )
        detector.watch(seed, NetworkType.TESTNET)
        val cleanup = com.rjnr.pocketnode.data.events.DefaultWalletEventCleanup(detector, io.mockk.mockk(relaxed = true))

        newRepo(eventCleanup = cleanup).deleteWallet(gone.walletId)
        // A pass that read its wallet list before the removal seeds that stale list.
        detector.watch(seed, NetworkType.TESTNET)

        assertEquals(listOf(keep.walletId), store.activeWatches("TESTNET").map { it.walletId })
    }

    @Test
    fun `factoryReset turns wallet notifications off and clears the shown ones`() = runTest {
        walletPreferences.setEventNotificationsEnabled(true)
        walletPreferences.markEventNotificationsAsked()
        walletPreferences.dismissEventNotificationsCard()
        var cancelledAll = 0
        val cleanup = object : com.rjnr.pocketnode.data.events.WalletEventCleanup {
            override suspend fun retire(walletId: String) = Unit
            override fun cancelNotifications(walletId: String) = Unit
            override fun cancelAllNotifications() { cancelledAll++ }
        }

        newRepo(eventCleanup = cleanup).factoryReset()

        assertFalse(walletPreferences.isEventNotificationsEnabled())
        assertFalse(walletPreferences.hasAskedEventNotifications())
        assertFalse(walletPreferences.isEventNotificationsCardDismissed())
        assertEquals(1, cancelledAll)
    }

    @Test
    fun deleteRetiresWatchAndCancelsNotifications() = runTest {
        val keep = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val gone = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.switchActiveWallet(keep.walletId)
        val log = mutableListOf<String>()
        val cleanup = object : com.rjnr.pocketnode.data.events.WalletEventCleanup {
            override suspend fun retire(walletId: String) {
                // Still inside the removal transaction, with the wallet's row not yet deleted.
                log += "retire:$walletId:rowPresent=${walletDao.getById(walletId) != null}" +
                    ":inTransaction=${db.openHelper.writableDatabase.inTransaction()}"
            }

            override fun cancelAllNotifications() = Unit

            override fun cancelNotifications(walletId: String) {
                log += "cancel:$walletId:rowPresent=${runBlocking { walletDao.getById(walletId) != null }}"
            }
        }

        newRepo(eventCleanup = cleanup).deleteWallet(gone.walletId)

        assertEquals(
            listOf(
                "retire:${gone.walletId}:rowPresent=true:inTransaction=true",
                "cancel:${gone.walletId}:rowPresent=false",
            ),
            log,
        )
    }

    @Test
    fun `deleteWallet that fails before committing neither cancels notifications nor keeps the retire`() = runTest {
        val keep = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val cancelled = mutableListOf<String>()
        val cleanup = object : com.rjnr.pocketnode.data.events.WalletEventCleanup {
            override suspend fun retire(walletId: String) = Unit
            override fun cancelNotifications(walletId: String) { cancelled += walletId }
            override fun cancelAllNotifications() = Unit
        }

        // The active wallet cannot be deleted: the guard throws before any cleanup.
        val failure = runCatching { newRepo(eventCleanup = cleanup).deleteWallet(keep.walletId) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun `deleteWallet retires that wallet's event watch rows and clears its claims on both networks only`() = runTest {
        val keep = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Keep",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val gone = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        seedEventRows(keep.walletId)
        seedEventRows(gone.walletId)
        repo.switchActiveWallet(keep.walletId)

        val detector = com.rjnr.pocketnode.data.events.ChainEventDetector(
            com.rjnr.pocketnode.data.storage.RoomChainEventStore(db.eventDao()), io.mockk.mockk(), io.mockk.mockk(), io.mockk.mockk(),
            kotlinx.serialization.json.Json, NoopLogger, com.rjnr.pocketnode.core.time.SystemClock,
        )
        val cleanup = com.rjnr.pocketnode.data.events.DefaultWalletEventCleanup(detector, io.mockk.mockk(relaxed = true))

        newRepo(eventCleanup = cleanup).deleteWallet(gone.walletId)

        for (network in listOf("MAINNET", "TESTNET")) {
            // The watch row stays as a retired tombstone; the claims go.
            assertEquals(true, db.eventDao().getWatch(gone.walletId, network)?.retired)
            assertTrue(db.eventDao().getClaims(gone.walletId, network).isEmpty())
            assertNotNull(db.eventDao().getWatch(keep.walletId, network))
            assertEquals(1, db.eventDao().getClaims(keep.walletId, network).size)
        }
    }

    @Test
    fun `LocalWalletReset removes every wallet's rows and keys, then the PIN`() = runTest {
        val first = repo.importFromMnemonic(
            words = mnemonicManager.generateMnemonic(MnemonicManager.WordCount.TWELVE),
            name = "First",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val second = repo.createWallet(
            name = "Second",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        val ids = listOf(first.walletId, second.walletId)
        ids.forEachIndexed { i, id ->
            db.syncStartDao().seed(id, "TESTNET", 1L, 0L)
            db.pendingBroadcastDao().insert(failedBroadcast("0x" + "c$i".repeat(32), id))
            seedEventRows(id)
        }
        assertTrue(db.subAccountCandidateDao().getForParent(first.walletId).isNotEmpty())
        assertEquals(2, db.keyMaterialDao().count())
        val pinManager = pinManagerWithPin()
        val cacheManager = io.mockk.mockk<com.rjnr.pocketnode.data.gateway.CacheManager>(relaxed = true)
        val daoSyncManager = io.mockk.mockk<com.rjnr.pocketnode.data.gateway.DaoSyncManager>(relaxed = true)

        localReset(pinManager = pinManager, cacheManager = cacheManager, daoSyncManager = daoSyncManager)
            .removeAllWalletsAndPin()

        assertEquals(0, walletDao.count())
        assertEquals(0, db.keyMaterialDao().count())
        ids.forEachIndexed { i, id ->
            assertNull(db.syncStartDao().get(id, "TESTNET"))
            assertTrue(db.subAccountCandidateDao().getForParent(id).isEmpty())
            assertNull(db.pendingBroadcastDao().getFailedRow("0x" + "c$i".repeat(32)))
            for (network in listOf("MAINNET", "TESTNET")) {
                assertNull(db.eventDao().getWatch(id, network))
                assertTrue(db.eventDao().getClaims(id, network).isEmpty())
            }
        }
        io.mockk.coVerify { cacheManager.clearAll() }
        io.mockk.coVerify { daoSyncManager.clearAll() }
        assertFalse(pinManager.hasPin())
    }

    @Test
    fun `LocalWalletReset removes every backup file and the legacy key before the PIN`() = runTest {
        repo.createWallet(
            name = "Only",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        backups.writeBackup("default", backupMaterial(), "123456".toCharArray())
        backups.writeBackup("orphan-backup", backupMaterial(), "123456".toCharArray())
        legacyPrefs.edit().putString("private_key", "a".repeat(64)).commit()
        val pinManager = pinManagerWithPin()
        recoveryState.markIncomplete()

        localReset(pinManager = pinManager).removeAllWalletsAndPin()

        // Start fresh: the restarted app must not reopen on Recovery.
        assertFalse(recoveryState.isIncomplete())
        assertTrue(backups.listBackupWalletIds().isEmpty())
        assertFalse(legacyPrefs.contains("private_key"))
        assertFalse(keyManager.hasWallet())
        assertFalse(pinManager.hasPin())
    }

    @Test
    fun `LocalWalletReset keeps the PIN when a wallet could not be removed`() = runTest {
        repo.createWallet(
            name = "Stuck",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER refuse_wallet_delete BEFORE DELETE ON wallets BEGIN SELECT RAISE(ABORT, 'disposable I/O failure'); END")
        val pinManager = pinManagerWithPin()

        val error = runCatching {
            localReset(pinManager = pinManager).removeAllWalletsAndPin()
        }.exceptionOrNull()

        assertNotNull(error)
        assertEquals(1, walletDao.count())
        assertTrue(pinManager.hasPin())
    }

    @Test
    fun `LocalWalletReset keeps the PIN when a wallet's keys could not be removed`() = runTest {
        val stuck = repo.createWallet(
            name = "Stuck keys",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER refuse_key_delete BEFORE DELETE ON key_material BEGIN SELECT RAISE(ABORT, 'disposable I/O failure'); END")
        val pinManager = pinManagerWithPin()

        val error = runCatching {
            localReset(pinManager = pinManager).removeAllWalletsAndPin()
        }.exceptionOrNull()

        // Atomic deletion rolled back metadata and protection together; the PIN stays.
        assertNotNull(error)
        assertEquals(1, walletDao.count())
        assertNotNull(db.keyMaterialDao().getByWalletId(stuck.walletId))
        assertNotNull(db.walletVaultDao().get(stuck.walletId))
        assertTrue(pinManager.hasPin())
    }

    @Test
    fun `LocalWalletReset keeps the PIN when a backup file is left`() = runTest {
        legacyPrefs
        val stuckBackups = io.mockk.spyk(backups)
        io.mockk.every { stuckBackups.deleteAllChecked() } returns Unit
        backups.writeBackup("default", backupMaterial(), "123456".toCharArray())
        val pinManager = pinManagerWithPin()
        recoveryState.markIncomplete()

        val error = runCatching {
            com.rjnr.pocketnode.data.gateway.LocalWalletReset(
                repo, keyManager, db.keyMaterialDao(), stuckBackups,
                io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true), pinManager, recoveryState,
            ).removeAllWalletsAndPin()
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertTrue(pinManager.hasPin())
        // Something is left: recovery is not over.
        assertTrue(recoveryState.isIncomplete())
    }

    @Test fun `factory reset removes orphan recovery obligations and retry budgets`() = runTest {
        db.daoRecoveryDao().putGuard(com.rjnr.pocketnode.data.database.entity.DaoRecoveryEntity(
            "orphan", "TESTNET", "genesis", "hash", 16, 1000, 100, "script", 200, "block", "store", "run", 1))
        db.daoRecoveryDao().putBudget(com.rjnr.pocketnode.data.database.entity.DaoRecoveryRetryEntity(
            "orphan", "TESTNET", "genesis", "hash", 16, 3, 1000, 1050, 601050))
        repo.factoryReset()
        assertTrue(db.daoRecoveryDao().guards("TESTNET", "hash", 16).isEmpty())
        assertNull(db.daoRecoveryDao().budget("orphan", "TESTNET", "genesis", "hash", 16))
    }

    @Test
    fun `factoryReset removes orphaned default preferences without wallet rows`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacy = context.getSharedPreferences("ckb_wallet_keys", Context.MODE_PRIVATE)
        legacy.edit().putString("private_key", "00".repeat(31) + "02").commit()
        keyManager.testPrefs = legacy
        assertTrue(keyManager.hasWallet())
        assertEquals(0, walletDao.count())
        repo.factoryReset()
        val fresh = KeyManager(context, mnemonicManager, NoopLogger).also { it.testPrefs = legacy }
        assertFalse("reset must remove legacy fallback even without a wallet row", fresh.hasWallet())
        assertFalse(legacy.contains("private_key"))
    }

    @Test
    fun `factoryReset removes orphaned unreadable preference and backup copies`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val copies = listOf(
            java.io.File(context.filesDir.parentFile, "shared_prefs/ckb_wallet_keys_default.xml.bak"),
            java.io.File(context.filesDir.parentFile, "shared_prefs/ckb_wallet_keys_orphan.xml"),
            java.io.File(context.filesDir, "key_backups/orphan.enc.tmp"),
        )
        copies.forEach { it.parentFile!!.mkdirs(); it.writeText("unreadable disposable fixture") }
        repo.factoryReset()
        copies.forEach { assertFalse("reset left an app-owned copy: ${it.name}", it.exists()) }
    }

    @Test
    fun `factoryReset also removes a sub-account whose parent row is gone`() = runTest {
        val parent = repo.createWallet(
            name = "Parent",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        walletDao.insert(
            com.rjnr.pocketnode.data.database.entity.WalletEntity(
                walletId = "orphan-sub",
                name = "Orphan",
                type = KeyManager.WALLET_TYPE_MNEMONIC,
                derivationPath = "m/44'/309'/1'/0/0",
                parentWalletId = "parent-gone",
                accountIndex = 1,
            )
        )

        repo.factoryReset()

        assertNull(db.walletVaultDao().profile())
        assertNull(walletDao.getById("orphan-sub"))
        assertNull(walletDao.getById(parent.walletId))
        assertEquals(0, walletDao.count())
    }

    @Test
    fun `deleteWallet with keepBackupFile removes the wallet and its keys but keeps the backup`() = runTest {
        val gone = repo.createWallet(
            name = "Gone",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        repo.createWallet(
            name = "Stays",
            persistKeys = { walletId, bundle -> fakePersistV2(walletId, bundle) },
        ).getOrThrow()
        backups.writeBackup(gone.walletId, backupMaterial(), "123456".toCharArray())

        repo.deleteWallet(gone.walletId, keepBackupFile = true)

        assertNull(walletDao.getById(gone.walletId))
        assertNull(db.keyMaterialDao().getByWalletId(gone.walletId))
        assertTrue(backups.hasBackup(gone.walletId))
    }
    @Test
    fun `failed ordinary deletion persists cleanup and preserves its intent through repository recreation`() = runTest {
        val gone = repo.createWallet("Gone", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        repo.createWallet("Keep", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val directory = java.nio.file.Files.createTempDirectory("ordinary-delete").toFile()
        try {
            val backup = com.rjnr.pocketnode.data.crypto.KeyBackupManager(directory, NoopLogger, keyManager.walletStorage)
            keyManager.setBackupManager(backup)
            val pending = java.io.File(directory, "${gone.walletId}.enc.tmp").apply { mkdir() }
            java.io.File(pending, "blocker").writeText("synthetic")
            val failure = runCatching { repo.deleteWallet(gone.walletId) }.exceptionOrNull()
            assertNotNull("Wallet removal must report cleanup remains", failure)
            assertNull(walletDao.getById(gone.walletId))
            db.openHelper.readableDatabase.query("SELECT keepBackup FROM wallet_pending_cleanup WHERE walletId = ?", arrayOf(gone.walletId)).use {
                assertTrue("Deletion intent must survive", it.moveToFirst()); assertEquals(0, it.getInt(0))
            }
            assertFalse(newRepo().retryPendingWalletCleanup())
            assertNotNull(db.walletPendingCleanupDao().get(gone.walletId))
            pending.deleteRecursively()
            assertTrue(newRepo().retryPendingWalletCleanup())
            assertNull(db.walletPendingCleanupDao().get(gone.walletId))
            assertFalse(backup.hasAnyBackups())
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun `pending cleanup refuses reused wallet identity and leaves replacement files`() = runTest {
        val replacement = repo.createWallet("Replacement", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val intent = com.rjnr.pocketnode.data.database.entity.WalletPendingCleanupEntity(replacement.walletId, false)
        db.walletPendingCleanupDao().insert(intent)
        val directory = java.nio.file.Files.createTempDirectory("replacement-cleanup").toFile()
        try {
            val backup = com.rjnr.pocketnode.data.crypto.KeyBackupManager(directory, NoopLogger, keyManager.walletStorage)
            keyManager.setBackupManager(backup)
            val copy = java.io.File(directory, "${replacement.walletId}.enc").apply { writeText("replacement synthetic ciphertext") }
            assertFalse(repo.retryPendingWalletCleanup())
            assertTrue(copy.exists())
            assertNotNull(walletDao.getById(replacement.walletId))
            assertEquals(intent, db.walletPendingCleanupDao().get(replacement.walletId))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `replacement removal supersedes stale cleanup with keep backup`() = replacementRemoval(true)
    @Test fun `replacement removal supersedes stale cleanup with delete backup`() = replacementRemoval(false)
    @Test fun `replacement removal rollback restores stale cleanup intent`() = replacementRemoval(true, rollback = true)

    private fun replacementRemoval(keepBackup: Boolean, rollback: Boolean = false) = runTest {
        val replacement = repo.createWallet("Replacement", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        repo.createWallet("Keep", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val oldIntent = com.rjnr.pocketnode.data.database.entity.WalletPendingCleanupEntity(replacement.walletId, !keepBackup)
        db.walletPendingCleanupDao().insert(oldIntent)
        val directory = java.nio.file.Files.createTempDirectory("replacement-removal").toFile()
        try {
            keyManager.setBackupManager(com.rjnr.pocketnode.data.crypto.KeyBackupManager(directory, NoopLogger, keyManager.walletStorage))
            val copies = listOf("enc", "enc.tmp").map { suffix ->
                java.io.File(directory, "${replacement.walletId}.$suffix").apply { writeText("synthetic $suffix") }
            }
            assertFalse(repo.retryPendingWalletCleanup())
            assertEquals(oldIntent, db.walletPendingCleanupDao().get(replacement.walletId))
            assertNotNull(walletDao.getById(replacement.walletId))
            assertTrue(copies.all { it.exists() })
            if (rollback) {
                val failure = IllegalStateException("synthetic removal failure")
                val failingDao = object : WalletDao by walletDao {
                    override suspend fun delete(walletId: String) { throw failure }
                }
                val observed = runCatching {
                    newRepo(dao = failingDao).deleteWallet(replacement.walletId, keepBackupFile = keepBackup)
                }.exceptionOrNull()
                // Coroutine stack recovery may copy the exception across the Room dispatcher.
                assertEquals(failure.javaClass, observed?.javaClass)
                assertEquals(failure.message, observed?.message)
                assertEquals(oldIntent, db.walletPendingCleanupDao().get(replacement.walletId))
                assertNotNull(walletDao.getById(replacement.walletId))
                assertNotNull(db.keyMaterialDao().getByWalletId(replacement.walletId))
                assertNotNull(db.walletVaultDao().get(replacement.walletId))
                assertTrue(copies.all { it.exists() })
            } else {
                repo.deleteWallet(replacement.walletId, keepBackupFile = keepBackup)
                assertNull(walletDao.getById(replacement.walletId))
                assertNull(db.keyMaterialDao().getByWalletId(replacement.walletId))
                assertNull(db.walletVaultDao().get(replacement.walletId))
                assertNull(db.walletPendingCleanupDao().get(replacement.walletId))
                copies.forEach { assertEquals(keepBackup, it.exists()) }
                if (keepBackup) copies.zip(listOf("enc", "enc.tmp")).forEach { (copy, suffix) -> assertEquals("synthetic $suffix", copy.readText()) }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun `recovery cleanup retry preserves committed and interrupted backups`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = java.nio.file.Files.createTempDirectory("keep-backups").toFile()
        val id = "lost"
        val xml = java.io.File(context.applicationInfo.dataDir, "shared_prefs/ckb_wallet_keys_$id.xml")
        try {
            val backup = com.rjnr.pocketnode.data.crypto.KeyBackupManager(directory, NoopLogger, keyManager.walletStorage)
            keyManager.setBackupManager(backup)
            val enc = java.io.File(directory, "$id.enc").apply { writeText("synthetic committed") }
            val tmp = java.io.File(directory, "$id.enc.tmp").apply { writeText("synthetic interrupted") }
            xml.parentFile!!.mkdirs(); xml.mkdir(); java.io.File(xml, "blocker").writeText("synthetic")
            db.walletPendingCleanupDao().insert(com.rjnr.pocketnode.data.database.entity.WalletPendingCleanupEntity(id, true))
            assertFalse(repo.retryPendingWalletCleanup())
            assertTrue(db.walletPendingCleanupDao().get(id)!!.keepBackup)
            xml.deleteRecursively()
            assertTrue(newRepo().retryPendingWalletCleanup())
            assertEquals("synthetic committed", enc.readText()); assertEquals("synthetic interrupted", tmp.readText())
            assertNull(db.walletPendingCleanupDao().get(id))
        } finally { xml.deleteRecursively(); directory.deleteRecursively() }
    }

    @Test
    fun `installation reset clears pending ordinary deletion intent`() = runTest {
        db.walletPendingCleanupDao().insert(com.rjnr.pocketnode.data.database.entity.WalletPendingCleanupEntity("gone", false))
        repo.factoryReset()
        assertTrue(db.walletPendingCleanupDao().all().isEmpty())
        assertTrue(runCatching { repo.retryPendingWalletCleanup() }.isFailure)
    }

    @Test fun `vacuum failure preserves committed pending cleanup outcome`() = postcommitMaintenanceFailure(pending = true, sweep = false)
    @Test fun `vacuum failure preserves committed clean outcome`() = postcommitMaintenanceFailure(pending = false, sweep = false)
    @Test fun `sweep failure preserves committed pending cleanup outcome`() = postcommitMaintenanceFailure(pending = true, sweep = true)
    @Test fun `sweep failure preserves committed clean outcome`() = postcommitMaintenanceFailure(pending = false, sweep = true)

    @Test fun `vacuum cancellation propagates and retains committed pending intent`() = postcommitMaintenanceFailure(pending = true, sweep = false, cancelled = true)
    @Test fun `sweep cancellation propagates and retains committed pending intent`() = postcommitMaintenanceFailure(pending = true, sweep = true, cancelled = true)

    private fun postcommitMaintenanceFailure(pending: Boolean, sweep: Boolean, cancelled: Boolean = false) = runTest {
        val gone = repo.createWallet("Gone", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        repo.createWallet("Keep", { id, bundle -> fakePersistV2(id, bundle) }).getOrThrow()
        val directory = java.nio.file.Files.createTempDirectory("housekeeping-failure").toFile()
        val backup = com.rjnr.pocketnode.data.crypto.KeyBackupManager(directory, NoopLogger, keyManager.walletStorage)
        keyManager.setBackupManager(backup)
        val obstruction = java.io.File(directory, "${gone.walletId}.enc.tmp")
        val maintenancePrefs = io.mockk.spyk(walletPreferences)
        if (pending) { obstruction.mkdir(); java.io.File(obstruction, "blocker").writeText("synthetic") }
        val maintenanceFailure = if (cancelled) kotlinx.coroutines.CancellationException("synthetic cancellation")
            else android.database.sqlite.SQLiteFullException("private diagnostic sentinel")
        io.mockk.mockkObject(com.rjnr.pocketnode.data.database.DatabaseMaintenanceUtil)
        try {
            if (sweep) {
                io.mockk.every { maintenancePrefs.clearSweepTxHashes(gone.walletId) } throws maintenanceFailure
            } else {
                io.mockk.every { com.rjnr.pocketnode.data.database.DatabaseMaintenanceUtil.vacuum(db) } throws maintenanceFailure
            }
            val failure = runCatching { newRepo(housekeepingPrefs = maintenancePrefs).deleteWallet(gone.walletId) }.exceptionOrNull()
            if (cancelled) assertSame(maintenanceFailure, failure)
            else if (pending) assertTrue("Must report pending cleanup, not maintenance failure", failure is WalletCleanupPendingException)
            else assertNull("Committed clean removal must succeed despite housekeeping failure", failure)
            assertNull(walletDao.getById(gone.walletId))
            assertNull(db.keyMaterialDao().getByWalletId(gone.walletId))
            assertEquals(pending, db.walletPendingCleanupDao().get(gone.walletId) != null)
            assertEquals(pending, obstruction.exists())
        } finally {
            io.mockk.unmockkObject(com.rjnr.pocketnode.data.database.DatabaseMaintenanceUtil)
            directory.deleteRecursively()
        }
    }

}

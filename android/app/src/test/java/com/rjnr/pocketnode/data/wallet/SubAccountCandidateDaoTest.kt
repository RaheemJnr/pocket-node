package com.rjnr.pocketnode.data.wallet

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.dao.SubAccountCandidateDao
import com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Room-only half of what used to be `SubAccountReconcilerTest`. The
 * reconciler's state machine moved to `shared` with the reconciler (it runs
 * against the candidate store seam there); the re-arm statement is a DAO
 * query, so it stays here.
 */
@RunWith(RobolectricTestRunner::class)
class SubAccountCandidateDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SubAccountCandidateDao

    private val parent = "parent-1"

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.subAccountCandidateDao()
    }

    @After
    fun teardown() = db.close()

    /**
     * #382 explicit re-scan: EMPTY chain slots (accountIndex 0) re-arm to
     * PENDING; account-axis EMPTY stays retired (still gates the restore
     * banner). Without re-arm, "Scan Other Addresses" was a silent no-op
     * after any completed pass (device-verification, 2026-07).
     */
    @Test
    fun `explicit re-scan re-arms EMPTY chain slots only`() = runTest {
        dao.insertAll(
            listOf(
                SubAccountCandidateEntity(
                    parentWalletId = parent,
                    derivationPath = "m/44'/309'/0'/1/3",
                    accountIndex = 0,
                    scriptArgs = "0xchain",
                    state = SubAccountCandidateEntity.STATE_EMPTY,
                    createdAt = 1L,
                ),
                SubAccountCandidateEntity(
                    parentWalletId = parent,
                    derivationPath = SubAccountDiscovery.accountPath(2),
                    accountIndex = 2,
                    scriptArgs = "0xacct",
                    state = SubAccountCandidateEntity.STATE_EMPTY,
                    createdAt = 1L,
                ),
            )
        )
        val reArmed = dao.reArmEmptyChainSlots(parent)
        assertEquals(1, reArmed)
        val rows = dao.getForParent(parent)
        assertEquals(
            SubAccountCandidateEntity.STATE_PENDING,
            rows.first { it.accountIndex == 0 }.state,
        )
        assertEquals(
            SubAccountCandidateEntity.STATE_EMPTY,
            rows.first { it.accountIndex == 2 }.state,
        )
    }
}

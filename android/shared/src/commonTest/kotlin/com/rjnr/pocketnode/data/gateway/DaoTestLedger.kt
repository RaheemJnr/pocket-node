package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeTransactionRoomDao
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import com.rjnr.pocketnode.data.storage.RoomKmpTransactionStore
import kotlinx.serialization.json.Json

/**
 * A [LedgerReader] over [api] for tests that build a `DaoDepositReader`. It only supplies
 * `needsSpentWalk`: a fake whose `getScripts` carries no repair status keeps the spent walk on,
 * which is what these tests exercise.
 */
internal fun daoTestLedger(api: LightClientApi): LedgerReader = LedgerReader(
    api, FakeBalanceCache(), RoomKmpTransactionStore(FakeTransactionRoomDao()), FakeHeaderCache(),
    FakeWalletRegistry(), FakeSubAccountCandidateStore(), FakeSyncPreferences(), FakeUiPreferences(),
    Json { ignoreUnknownKeys = true }, NoopLogger,
)

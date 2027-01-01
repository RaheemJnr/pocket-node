package com.rjnr.pocketnode.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSyncChipTest {
    @Test fun `losing every peer in the middle of a scan says offline, not syncing`() {
        assertEquals(HomeSyncChip.OFFLINE, homeSyncChip(HomeUiState(isSyncing = true, isOffline = true)))
    }

    @Test fun `a scan or a first look for peers says syncing`() {
        assertEquals(HomeSyncChip.SYNCING, homeSyncChip(HomeUiState(isSyncing = true)))
        assertEquals(HomeSyncChip.SYNCING, homeSyncChip(HomeUiState(isFindingPeers = true)))
    }

    @Test fun `synced only when caught up with peers`() {
        assertEquals(HomeSyncChip.OFFLINE, homeSyncChip(HomeUiState(isOffline = true)))
        assertEquals(HomeSyncChip.SYNCED, homeSyncChip(HomeUiState()))
    }
}

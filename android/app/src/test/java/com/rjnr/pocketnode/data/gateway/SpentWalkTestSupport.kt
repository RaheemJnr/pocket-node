package com.rjnr.pocketnode.data.gateway

import io.mockk.coEvery
import io.mockk.mockk

/** A [LedgerReader] that reports the spent-cell repair as pending, so readers keep walking history. */
internal fun ledgerNeedingSpentWalk(): LedgerReader =
    mockk<LedgerReader>().also { coEvery { it.needsSpentWalk(any()) } returns true }

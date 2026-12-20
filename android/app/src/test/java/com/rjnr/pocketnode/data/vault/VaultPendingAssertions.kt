package com.rjnr.pocketnode.data.vault

import org.junit.Assert.assertTrue

/** A verified passphrase envelope releases the key even while legacy cleanup still lacks proof. */
fun assertCleanupPending(result: VaultAccessResult) {
    assertTrue("expected the key with cleanup pending, was $result", result is VaultAccessResult.Success && result.cleanupPending)
}

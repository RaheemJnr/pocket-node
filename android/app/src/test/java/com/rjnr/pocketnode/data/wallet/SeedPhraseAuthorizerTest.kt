package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.data.vault.WalletAccessCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The V2 gap-limit scan/sweep bug (#408): reading the seed for an auth-bound
 * (kdfVersion=2) wallet needs an authenticated Cipher from a BiometricPrompt.
 * [SeedPhraseAuthorizer] wraps [WalletKeyReader.readKeyMaterial] (which drives
 * that prompt) and maps its result to a small outcome the scan/sweep call sites
 * can act on. These lock in that mapping — the one piece of the fix that is pure
 * and testable without an Activity or the biometric stack.
 */
class SeedPhraseAuthorizerTest {
    private fun toSeed(material: WalletKeyReader.MaterialResult, unavailableMessage: String = "unavailable") =
        SeedPhraseAuthorizer.toSeedResult(material, unavailableMessage, accessMessage = { "message for $it" })


    private fun success(mnemonic: String?) = WalletKeyReader.MaterialResult.Success(
        privateKey = ByteArray(32),
        mnemonic = mnemonic,
        walletType = "mnemonic",
        mnemonicBackedUp = true,
    )

    @Test
    fun `seed extraction clears unused private key on success and absent seed`() {
        for (mnemonic in listOf("alpha beta gamma", null)) {
            val material = success(mnemonic)
            material.privateKey.fill(9)
            toSeed(material)
            assertTrue("seed-only caller must release the unused private key", material.privateKey.all { it == 0.toByte() })
        }
    }

    @Test
    fun `success with a mnemonic yields the split words`() {
        val r = toSeed(
            success("angle bonus strike comic jelly mom decrease galaxy error tackle together woman")
        )
        assertTrue(r is SeedPhraseAuthorizer.SeedResult.Words)
        assertEquals(12, (r as SeedPhraseAuthorizer.SeedResult.Words).words.size)
        assertEquals("angle", r.words.first())
        assertEquals("woman", r.words.last())
    }

    @Test
    fun `extra whitespace between words is collapsed`() {
        val r = toSeed(success("  alpha   beta \n gamma  "))
        assertEquals(listOf("alpha", "beta", "gamma"), (r as SeedPhraseAuthorizer.SeedResult.Words).words)
    }

    @Test
    fun `raw-key wallet (null mnemonic) fails, not empty words`() {
        // Imported private-key wallets have no seed to derive sub-accounts from.
        val r = toSeed(success(null))
        assertTrue(r is SeedPhraseAuthorizer.SeedResult.Failed)
    }

    @Test
    fun `blank mnemonic fails rather than producing empty words`() {
        val r = toSeed(success("   "))
        assertTrue(r is SeedPhraseAuthorizer.SeedResult.Failed)
    }

    @Test
    fun `user cancel maps to Cancelled`() {
        val r = toSeed(WalletKeyReader.MaterialResult.Cancelled)
        assertTrue(r is SeedPhraseAuthorizer.SeedResult.Cancelled)
    }

    @Test
    fun `biometric enrollment change maps to KeyInvalidated`() {
        val r = toSeed(WalletKeyReader.MaterialResult.KeyInvalidated)
        assertTrue(r is SeedPhraseAuthorizer.SeedResult.KeyInvalidated)
    }

    @Test
    fun `auth error carries its message into Failed`() {
        val r = toSeed(
            WalletKeyReader.MaterialResult.AuthError(7, "Too many attempts")
        )
        assertEquals("Too many attempts", (r as SeedPhraseAuthorizer.SeedResult.Failed).reason)
    }

    @Test
    fun `not-available carries the message for its cause into Failed`() {
        val r = toSeed(
            WalletKeyReader.MaterialResult.NotAvailable(WalletAccessCause.NO_WAY_IN),
        )
        assertEquals("message for NO_WAY_IN", (r as SeedPhraseAuthorizer.SeedResult.Failed).reason)
    }
}

package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.send.DestinationAssessment
import com.rjnr.pocketnode.data.send.DestinationKind
import com.rjnr.pocketnode.data.send.DestinationPolicy
import com.rjnr.pocketnode.data.send.KnownInvalidReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The destination verdict reaches the screen through resources, worded from its
 * kind and reason, never from the shared English `message`. The English stays the
 * shared policy's own words, so a translation can be checked against it.
 */
class DestinationCopyTest {

    private val mainnetAddress =
        "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"
    private val testnetAddress = com.rjnr.pocketnode.data.wallet.AddressUtils.encode(
        requireNotNull(com.rjnr.pocketnode.data.wallet.AddressUtils.parseAddress(mainnetAddress)),
        NetworkType.TESTNET,
    )

    private fun text(assessment: DestinationAssessment, selected: NetworkType = NetworkType.TESTNET) =
        UiMessageText.resolve(destinationMessage(assessment, selected))

    private fun fake(kind: DestinationKind, reason: KnownInvalidReason? = null) =
        DestinationAssessment(kind, "RAW ENGLISH", reason)

    @Test
    fun `every kind and reason reads as the shared English, never the raw message`() {
        assertEquals(DestinationPolicy.RECOGNIZED, text(fake(DestinationKind.RECOGNIZED)))
        assertEquals(DestinationPolicy.CUSTOM_GUIDANCE, text(fake(DestinationKind.CUSTOM)))
        assertEquals(DestinationPolicy.INVALID_FORMAT, text(fake(DestinationKind.INVALID_FORMAT)))
        assertEquals(
            DestinationPolicy.INVALID_PARAMETERS,
            text(fake(DestinationKind.KNOWN_INVALID, KnownInvalidReason.LOCK_PARAMETERS)),
        )
        assertEquals(
            DestinationPolicy.OTHER_NETWORK_LOCK,
            text(fake(DestinationKind.KNOWN_INVALID, KnownInvalidReason.OTHER_NETWORK_LOCK)),
        )
    }

    @Test
    fun `a wrong-network address names both networks as the shared policy does`() {
        val onTestnet = DestinationPolicy.assess(mainnetAddress, NetworkType.TESTNET)
        assertEquals(DestinationKind.WRONG_NETWORK, onTestnet.kind)
        assertEquals(onTestnet.message, text(onTestnet, NetworkType.TESTNET))
        assertEquals("This is a mainnet address on testnet", text(onTestnet, NetworkType.TESTNET))

        val onMainnet = DestinationPolicy.assess(testnetAddress, NetworkType.MAINNET)
        assertEquals(DestinationKind.WRONG_NETWORK, onMainnet.kind)
        assertEquals(onMainnet.message, text(onMainnet, NetworkType.MAINNET))
    }

    @Test
    fun `the real policy verdicts read the same through resources`() {
        listOf(
            DestinationPolicy.assess(testnetAddress, NetworkType.TESTNET),
            DestinationPolicy.assess("not an address", NetworkType.TESTNET),
        ).forEach { assertEquals(it.message, text(it)) }
    }

    @Test
    fun `a bulk line nests the localized reason`() {
        val line = UiMessage.Resource(
            R.string.send_line,
            listOf(3, destinationMessage(fake(DestinationKind.KNOWN_INVALID, KnownInvalidReason.LOCK_PARAMETERS), NetworkType.TESTNET)),
        )
        assertEquals("Line 3: ${DestinationPolicy.INVALID_PARAMETERS}", UiMessageText.resolve(line))
    }
}

package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.send.DestinationAssessment
import com.rjnr.pocketnode.data.send.DestinationKind
import com.rjnr.pocketnode.data.send.KnownInvalidReason

/**
 * The shared `DestinationPolicy` verdict in the user's language, worded from its
 * kind and reason (the Kotlin English in [DestinationAssessment.message] stays for
 * logs). Both `when`s are exhaustive with no `else`, so a new kind or reason does
 * not compile until it has its own sentence here. Same English as the iOS
 * `SendCopy.destination`.
 *
 * [selected] is the wallet's network. A wrong-network address is always for the
 * other one, which is what the policy compared against.
 */
internal fun destinationMessage(assessment: DestinationAssessment, selected: NetworkType): UiMessage =
    UiMessage.Resource(
        when (assessment.kind) {
            DestinationKind.RECOGNIZED -> R.string.send_address_valid
            DestinationKind.CUSTOM -> R.string.send_address_custom_lock
            DestinationKind.INVALID_FORMAT -> R.string.send_address_invalid
            DestinationKind.WRONG_NETWORK -> when (selected) {
                NetworkType.TESTNET -> R.string.send_address_mainnet_on_testnet
                NetworkType.MAINNET -> R.string.send_address_testnet_on_mainnet
            }
            DestinationKind.KNOWN_INVALID -> when (assessment.invalidReason) {
                KnownInvalidReason.LOCK_PARAMETERS, null -> R.string.send_address_invalid_lock_parameters
                KnownInvalidReason.OTHER_NETWORK_LOCK -> R.string.send_address_other_network_lock
            }
        },
    )

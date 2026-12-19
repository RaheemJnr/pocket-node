package com.rjnr.pocketnode.ui.util

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.models.NetworkType

/**
 * The network's name as a screen shows it ("Mainnet", "Testnet"), from
 * resources. The shared `NetworkType.displayName` is English and stays for logs.
 */
@StringRes
internal fun NetworkType.nameRes(): Int = when (this) {
    NetworkType.MAINNET -> R.string.dao_mainnet
    NetworkType.TESTNET -> R.string.dao_testnet
}

@Composable
internal fun NetworkType.localizedName(): String = stringResource(nameRes())

/**
 * The network's name inside a sentence ("This address is for mainnet"), lowercase in
 * English, as a nested [UiMessage] argument. Replaces `NetworkType.name.lowercase()`,
 * which put the enum's English into translated sentences.
 */
internal fun NetworkType.inSentence(): UiMessage = UiMessage.Resource(
    when (this) {
        NetworkType.MAINNET -> R.string.common_network_mainnet_in_sentence
        NetworkType.TESTNET -> R.string.common_network_testnet_in_sentence
    },
)

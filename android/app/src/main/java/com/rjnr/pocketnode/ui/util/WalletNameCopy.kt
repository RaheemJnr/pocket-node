package com.rjnr.pocketnode.ui.util

import androidx.compose.runtime.Composable
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.wallet.SubAccountNames

/**
 * A stored wallet name as a screen shows it: the localized "Sub-account %d" when
 * the stored name is exactly the app's English auto name, otherwise the name as
 * stored. The rename field keeps showing the stored value.
 */
internal fun walletNameMessage(name: String): UiMessage =
    SubAccountNames.autoIndex(name)
        ?.let { UiMessage.Resource(R.string.wallet_sub_account_default_name, listOf(it)) }
        ?: UiMessage.Raw(name)

/** [walletNameMessage], resolved. */
@Composable
internal fun walletDisplayName(name: String): String = walletNameMessage(name).resolve()

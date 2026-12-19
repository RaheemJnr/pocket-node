package com.rjnr.pocketnode.ui.screens.dao.components

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.formatPercent
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Info
import com.composables.icons.lucide.Lucide

/**
 * APC label with a tap-to-explain affordance. Reused by both the DAO
 * overview header and the per-deposit cards so the explanation lives
 * in one place.
 *
 * Why a tooltip exists: Pocket Node shows *realized* APC (the actual
 * compensation accrued on this specific deposit divided by elapsed
 * time), while the Neuron desktop wallet shows *theoretical* APC (a
 * forward-looking projection from CKB tokenomics). Users who compare
 * the two numbers will see different values and reasonably assume one
 * is wrong. The tooltip explains the difference so the user can act
 * on the right mental model.
 */
@Composable
fun ApcLabel(
    apc: Double,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodySmall,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    prefix: String = "APC",
    modifier: Modifier = Modifier,
) {
    var showInfo by remember { mutableStateOf(false) }

    Row(
        modifier = modifier.clickable { showInfo = true },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.apc_label_value, prefix, formatApcPercent(apc, LocalAmountLocale.current)),
            style = style,
            color = color,
            textDecoration = TextDecoration.Underline,
        )
        Icon(
            imageVector = Lucide.Info,
            contentDescription = stringResource(R.string.apc_label_what_is_apc),
            tint = color,
            modifier = Modifier.size(12.dp),
        )
    }

    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(stringResource(R.string.apc_label_about_this_apc)) },
            text = {
                Text(
                    text = stringResource(R.string.apc_label_this_number_is_the_realized),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { showInfo = false }) {
                    Text(stringResource(R.string.edu_got_it))
                }
            },
        )
    }
}

/**
 * The APC percentage with two fraction digits in [locale]'s decimal separator and digits,
 * through the shared [formatPercent] (iOS calls the same function), so the APC reads with the
 * same symbols as every amount beside it. Rounding is HALF_UP on the decimal form the APC
 * prints as (1.005 -> "1.01"), not on the binary product. A NaN or infinite APC (not loaded)
 * reads as zero.
 */
internal fun formatApcPercent(apc: Double, locale: AmountLocale): String = formatPercent(apc, locale)

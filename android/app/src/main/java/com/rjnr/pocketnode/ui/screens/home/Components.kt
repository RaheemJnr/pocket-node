package com.rjnr.pocketnode.ui.screens.home

import androidx.compose.ui.res.pluralStringResource
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.formatCkbBalanceNeverUp
import com.rjnr.pocketnode.core.format.formatFiatCents
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ArrowDownLeft
import com.composables.icons.lucide.ArrowLeftRight
import com.composables.icons.lucide.ArrowUpRight
import com.composables.icons.lucide.CircleHelp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Download
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.Landmark
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Send
import com.composables.icons.lucide.Users
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import com.rjnr.pocketnode.ui.theme.ErrorRed
import com.rjnr.pocketnode.ui.theme.PendingAmber
import com.rjnr.pocketnode.ui.theme.SuccessGreen
import com.rjnr.pocketnode.ui.transaction.BroadcastInfo
import com.rjnr.pocketnode.ui.transaction.TransactionStatusChip
import com.rjnr.pocketnode.ui.transaction.TransactionStatusUi
import com.rjnr.pocketnode.ui.transaction.TxDisplayState
import com.rjnr.pocketnode.ui.transaction.statusColors
import com.rjnr.pocketnode.ui.util.uaTestTag
import com.rjnr.pocketnode.util.formatBlockTimestamp

@Composable
fun WalletBalanceCard(
    balanceShannons: Long,
    /** Fiat value in cents ([com.rjnr.pocketnode.core.format.fiatCents]), null while there is no price. */
    hasBalance: Boolean = true,
    // The saved balance is on screen and a live read has not landed yet.
    isBalanceUpdating: Boolean = false,
    fiatCents: Long?,
    // #531: when the "Fiat price" network service is off, hide the line
    // entirely instead of falling back to a placeholder or a stale value.
    // Also false on testnet: callers pass the shared isFiatShown rule.
    isFiatEnabled: Boolean = true,
    address: String,
    peerCount: Int,
    /** Set while there are no peers: the formatted block the balance on screen was read at (#657). */
    lastKnownAtBlock: String? = null,
    isBalanceHidden: Boolean = false,
    onToggleVisibility: () -> Unit = {},
    onCopyAddress: () -> Unit,
    onPeersClick: () -> Unit = {}
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.uaTestTag("home-balance-row")
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.components_wallet_balance),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                IconButton(
                    onClick = onToggleVisibility,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        if (isBalanceHidden) Lucide.EyeOff else Lucide.Eye,
                        contentDescription = if (isBalanceHidden) stringResource(R.string.components_show_balance) else stringResource(R.string.components_hide_balance),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            val amountLocale = LocalAmountLocale.current
            Text(
                text = if (isBalanceHidden) "••••••" else if (!hasBalance) stringResource(R.string.home_balance_loading) else stringResource(R.string.common_ckb_amount, formatCkbBalanceNeverUp(balanceShannons, amountLocale)),
                color = MaterialTheme.colorScheme.primary,
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold
            )
            if (hasBalance && isBalanceUpdating && lastKnownAtBlock == null) {
                Text(
                    text = stringResource(R.string.home_balance_updating_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.uaTestTag("home-balance-updating")
                )
            }
            if (hasBalance && lastKnownAtBlock != null) {
                Text(
                    text = stringResource(R.string.home_balance_last_known_label, lastKnownAtBlock),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.uaTestTag("home-balance-last-known")
                )
            }
            if (isFiatEnabled && hasBalance) {
                Text(
                    text = if (isBalanceHidden) {
                        "••••"
                    } else if (fiatCents != null) {
                        stringResource(R.string.components_fiat_usd, formatFiatCents(fiatCents, amountLocale))
                    } else {
                        stringResource(R.string.components_usd)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(vertical = 12.dp)
            )
            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.05f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(onClick = onCopyAddress)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (address.length > 12) {
                                "${address.take(6)}...${address.takeLast(4)}"
                            } else address,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            Lucide.Copy,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                // Tappable shortcut to NodeStatus — same affordance shape as
                // the address copy chip so the row reads as two parallel
                // actions (#131).
                Surface(
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.05f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(onClick = onPeersClick)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .uaTestTag("home-peers-shortcut"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Lucide.Users,
                            contentDescription = null,
                            tint = if (peerCount > 0) MaterialTheme.colorScheme.primary else PendingAmber,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = pluralStringResource(R.plurals.home_peers_connected, peerCount, peerCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}


@Composable
fun ActionRow(
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onStake: () -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        ActionButton(
            icon = Lucide.Send,
            label = stringResource(R.string.components_send),
            variant = ActionVariant.Primary,
            modifier = Modifier.weight(1f),
            onAction = onSend
        )
        ActionButton(
            icon = Lucide.Download,
            label = stringResource(R.string.components_receive),
            variant = ActionVariant.Outline,
            modifier = Modifier.weight(1f),
            onAction = onReceive
        )
        ActionButton(
            icon = Lucide.Landmark,
            label = stringResource(R.string.components_stake),
            variant = ActionVariant.Outline,
            modifier = Modifier.weight(1f),
            onAction = onStake
        )
    }
}

enum class ActionVariant { Primary, Outline, Disabled }

@Composable
fun ActionButton(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    variant: ActionVariant,
    badge: String? = null,
    onAction: () -> Unit
) {
    Box(
        modifier = modifier.then(
            if (variant != ActionVariant.Disabled) Modifier.clickable { onAction() } else Modifier
        )
    ) {
        Surface(
            color = when (variant) {
                ActionVariant.Primary -> MaterialTheme.colorScheme.primary
                ActionVariant.Outline -> Color.Transparent
                ActionVariant.Disabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
            },
            shape = RoundedCornerShape(24.dp),
            border = if (variant == ActionVariant.Outline) BorderStroke(
                2.dp,
                MaterialTheme.colorScheme.primary
            ) else null,
            modifier = Modifier
                .height(100.dp)
                .fillMaxWidth()
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = when (variant) {
                        ActionVariant.Primary -> Color.Black
                        ActionVariant.Disabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = 0.8f
                        )

                        else -> MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    label,
                    color = when (variant) {
                        ActionVariant.Primary -> Color.Black
                        ActionVariant.Disabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(
                            alpha = 0.8f
                        )

                        else -> MaterialTheme.colorScheme.primary
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        if (badge != null) {
            Surface(
                color = Color(0xFF333333),
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.1f)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-4).dp)
            ) {
                Text(
                    badge,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
fun TransactionItems(
    transaction: TransactionRecord,
    onClick: () -> Unit,
    onRetry: (() -> Unit)? = null,
    broadcast: BroadcastInfo? = null,
    nowMillis: Long = System.currentTimeMillis(),
) {
    val displayState = TransactionStatusUi.displayState(
        status = transaction.status,
        confirmations = transaction.confirmations,
        broadcast = broadcast,
    )
    val isFailed = displayState == TxDisplayState.FAILED
    val inFlight = TransactionStatusUi.showsElapsed(displayState)
    val sinceMillis = TransactionStatusUi.pendingSince(transaction.timestamp, broadcast)
    val daoColor = MaterialTheme.colorScheme.primary

    val statusColors = statusColors(displayState)
    // In-flight and failed rows get a tinted ground in their own status colour,
    // so the row itself reads as "needs attention" before the chip is read (#432).
    val backgroundColor by animateColorAsState(
        targetValue = when {
            inFlight || isFailed -> statusColors.background.copy(alpha = 0.10f)
            else -> MaterialTheme.colorScheme.surface
        },
        // i18n-allow: animation label, not shown
        label = "bgColor"
    )

    val (icon, iconBgColor, amountColor) = when {
        transaction.isDaoDeposit() -> Triple(
            Lucide.Landmark,
            daoColor.copy(alpha = 0.15f),
            daoColor
        )

        transaction.isDaoWithdraw() -> Triple(
            Lucide.Landmark,
            PendingAmber.copy(alpha = 0.15f),
            PendingAmber
        )

        transaction.isDaoUnlock() -> Triple(
            Lucide.ArrowDownLeft,
            SuccessGreen.copy(alpha = 0.15f),
            SuccessGreen
        )

        transaction.isIncoming() -> Triple(
            Lucide.ArrowDownLeft,
            SuccessGreen.copy(alpha = 0.15f),
            SuccessGreen
        )

        transaction.isOutgoing() -> Triple(
            Lucide.ArrowUpRight,
            ErrorRed.copy(alpha = 0.15f),
            ErrorRed
        )

        transaction.isSelfTransfer() -> Triple(
            Lucide.ArrowLeftRight,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
            MaterialTheme.colorScheme.onSurface
        )

        else -> Triple(
            Lucide.CircleHelp,
            Color(0xFFF2994A).copy(alpha = 0.15f),
            Color(0xFFF2994A)
        )
    }
    Surface(
        color = backgroundColor,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            1.dp,
            if (inFlight || isFailed) {
                statusColors.foreground.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier
            .clickable { onClick() }
            .fillMaxWidth()
            .padding(bottom = 12.dp)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(iconBgColor),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = amountColor
                    )
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text(
                        text = transaction.formattedAmount(LocalAmountLocale.current),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = amountColor
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = transaction.shorterTxHash(),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        )
                        // An in-flight tx has no block timestamp yet; the
                        // placeholder dash read as missing data. Its elapsed
                        // time is on the status chip instead.
                        if (!inFlight) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                            Text(
                                text = formatBlockTimestamp(transaction.blockTimestampHex),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                }
            }
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (transaction.isDaoTransaction()) {
                    val badgeLabel = when {
                        transaction.isDaoDeposit() -> stringResource(R.string.components_dao_deposit)
                        transaction.isDaoWithdraw() -> stringResource(R.string.components_dao_withdraw)
                        transaction.isDaoUnlock() -> stringResource(R.string.components_dao_unlock)
                        else -> stringResource(R.string.components_dao_badge)
                    }
                    Surface(
                        color = daoColor.copy(alpha = 0.1f),
                        shape = CircleShape
                    ) {
                        Text(
                            badgeLabel,
                            color = daoColor,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (transaction.isBulk) {
                    Surface(
                        color = daoColor.copy(alpha = 0.1f),
                        shape = CircleShape
                    ) {
                        Text(
                            stringResource(R.string.send_mode_bulk),
                            color = daoColor,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                // Status chip — distinct visuals for Failed / Broadcasting /
                // Pending / Confirmed, with the elapsed time while in flight.
                // Failed is tappable; the parent renders the confirm dialog and
                // routes the retry through HomeViewModel.
                TransactionStatusChip(
                    state = displayState,
                    sinceMillis = sinceMillis,
                    nowMillis = nowMillis,
                    onClick = if (isFailed) onRetry else null,
                    textStyle = MaterialTheme.typography.labelMedium,
                    horizontalPadding = 12.dp,
                    verticalPadding = 4.dp,
                )
            }
        }
    }
}

@Preview
@Composable
private fun WalletBalanceCardPreview() {
    WalletBalanceCard(
        balanceShannons = 123_456_000_000L,
        fiatCents = 12_345_678L,
        address = "ckb1234567890abcdef",
        peerCount = 4,
        onCopyAddress = {}
    )
}

@Preview(showBackground = true)
@Composable
private fun ActionRowPreview() {
    ActionRow(
        onSend = {},
        onReceive = {},
        onStake = {}
    )
}

@Preview(showBackground = true)
@Composable
private fun TransactionItemPreview() {
    TransactionItems(
        transaction = TransactionRecord(
            txHash = "0x1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef",
            blockNumber = "0x123456",
            blockHash = "0xabcdef1234567890abcdef1234567890abcdef1234567890abcdef12345678",
            timestamp = System.currentTimeMillis() - 3600000,
            balanceChange = "0x3b9aca00", // 10 CKB in shannons (0x3b9aca00 = 1000000000)
            direction = "in",
            fee = "0x2710",
            confirmations = 12,
            blockTimestampHex = "0x18c8d0a7a00"
        ),
        onClick = {}


    )
}
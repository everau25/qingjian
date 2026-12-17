/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatTimeOnly
import com.evenau25.qingjian.ui.state.sourceBadgeLabel
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyRow
import java.time.ZoneId

/**
 * Single receipt-style transaction row supporting tap, optional long-press, multi-select mode,
 * partial/full refund net annotations, and orphaned refund parent labels.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TransactionRow(
    transaction: Transaction,
    category: Category?,
    account: Account?,
    toAccount: Account?,
    zoneId: ZoneId,
    privacyMask: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    refundedCents: Long = 0L,
    isOrphanedRefund: Boolean = false,
    showFullDate: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    val jade = LocalJadeColors.current
    val (badgeIcon, badgeTint, badgeContainer) = resolveBadgeVisual(transaction, category)
    val titleText = transaction.merchant.ifBlank {
        when (transaction.type) {
            TransactionKind.TRANSFER -> "账户转账"
            TransactionKind.REFUND -> category?.name?.let { "$it · 退款" } ?: "退款"
            else -> category?.name ?: "未分类"
        }
    }
    val timeText = formatRowTimestamp(transaction, zoneId, showFullDate)
    val subtitleText = buildRowSubtitle(transaction, category, account, toAccount, timeText)
    val (amountText, amountColor) = resolveAmountVisual(transaction, privacyMask)
    val amountSubline = resolveAmountSubline(transaction, refundedCents, isOrphanedRefund, privacyMask, account, toAccount)
    val rowBg = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else Color.Transparent

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(rowBg)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .heightIn(min = 60.dp)
            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectionMode) {
            Icon(
                imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = if (selected) "已选" else "未选",
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(JadeSpacing.md))
        }
        GlyphBadge(
            icon = badgeIcon,
            tint = badgeTint,
            containerColor = badgeContainer,
            size = 40.dp,
        )
        Spacer(modifier = Modifier.width(JadeSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val sourceTag = sourceBadgeLabel(transaction.source)
                if (sourceTag != null) {
                    StatusPill(
                        text = sourceTag,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    )
                }
                if (transaction.type == TransactionKind.REFUND) {
                    StatusPill(
                        text = "退款",
                        tint = jade.refund,
                        containerColor = jade.refundContainer,
                    )
                }
            }
            if (subtitleText.isNotEmpty()) {
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.width(JadeSpacing.md))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = amountText,
                style = MoneyRow,
                color = amountColor,
                maxLines = 1,
            )
            if (amountSubline != null) {
                Text(
                    text = amountSubline,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Wraps [TransactionRow] in a bidirectional swipe box (swipe right = quick edit, swipe left = delete).
 * Returning `false` from `confirmValueChange` snaps cleanly back so Room-driven state remains authoritative.
 */
@Composable
fun SwipeableTransactionRow(
    transaction: Transaction,
    category: Category?,
    account: Account?,
    toAccount: Account?,
    zoneId: ZoneId,
    privacyMask: Boolean,
    refundedCents: Long = 0L,
    isOrphanedRefund: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onSwipeEdit: () -> Unit,
    onSwipeDelete: () -> Unit,
) {
    if (selectionMode) {
        TransactionRow(
            transaction = transaction,
            category = category,
            account = account,
            toAccount = toAccount,
            zoneId = zoneId,
            privacyMask = privacyMask,
            refundedCents = refundedCents,
            isOrphanedRefund = isOrphanedRefund,
            selectionMode = true,
            selected = selected,
            onClick = onClick,
            onLongClick = onLongClick,
        )
        return
    }
    val jade = LocalJadeColors.current
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> onSwipeEdit()
                SwipeToDismissBoxValue.EndToStart -> onSwipeDelete()
                SwipeToDismissBoxValue.Settled -> Unit
            }
            false
        },
        positionalThreshold = { totalDistance -> totalDistance * 0.35f },
    )
    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {
            val dir = dismissState.dismissDirection
            val (bg, align, icon, tint, label) = when (dir) {
                SwipeToDismissBoxValue.StartToEnd -> SwipeVisual(
                    MaterialTheme.colorScheme.primaryContainer,
                    Alignment.CenterStart,
                    Icons.Rounded.Edit,
                    MaterialTheme.colorScheme.onPrimaryContainer,
                    "编辑",
                )
                SwipeToDismissBoxValue.EndToStart -> SwipeVisual(
                    jade.expenseContainer,
                    Alignment.CenterEnd,
                    Icons.Rounded.DeleteOutline,
                    jade.expense,
                    "删除",
                )
                SwipeToDismissBoxValue.Settled -> SwipeVisual(
                    Color.Transparent,
                    Alignment.CenterEnd,
                    Icons.Rounded.DeleteOutline,
                    Color.Transparent,
                    "",
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .padding(horizontal = JadeSpacing.xl),
                contentAlignment = align,
            ) {
                if (label.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = Modifier.size(18.dp))
                        Text(text = label, style = MaterialTheme.typography.labelLarge, color = tint)
                    }
                }
            }
        },
        content = {
            Box(modifier = Modifier.background(MaterialTheme.colorScheme.surface)) {
                TransactionRow(
                    transaction = transaction,
                    category = category,
                    account = account,
                    toAccount = toAccount,
                    zoneId = zoneId,
                    privacyMask = privacyMask,
                    refundedCents = refundedCents,
                    isOrphanedRefund = isOrphanedRefund,
                    selectionMode = false,
                    selected = false,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
            }
        },
    )
}

private data class SwipeVisual(
    val bg: Color,
    val alignment: Alignment,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: Color,
    val label: String,
)

@Composable
private fun resolveBadgeVisual(
    tx: Transaction,
    category: Category?,
): Triple<androidx.compose.ui.graphics.vector.ImageVector, Color, Color> {
    val jade = LocalJadeColors.current
    return when (tx.type) {
        TransactionKind.TRANSFER -> Triple(Icons.Rounded.SwapHoriz, jade.transfer, jade.transferContainer)
        TransactionKind.REFUND -> Triple(Icons.Rounded.Replay, jade.refund, jade.refundContainer)
        else -> {
            val baseColor = parseColorHex(category?.colorHex.orEmpty(), MaterialTheme.colorScheme.primary)
            val icon = iconForKey(category?.iconKey ?: "category_other")
            Triple(icon, baseColor, baseColor.copy(alpha = 0.13f))
        }
    }
}

@Composable
private fun resolveAmountVisual(tx: Transaction, privacyMask: Boolean): Pair<String, Color> {
    val jade = LocalJadeColors.current
    val formatted = formatDisplayMoney(tx.amountCents, privacyMask, includeSymbol = true)
    return when (tx.type) {
        TransactionKind.EXPENSE -> (if (privacyMask) formatted else "-$formatted") to jade.expense
        TransactionKind.INCOME -> (if (privacyMask) formatted else "+$formatted") to jade.income
        TransactionKind.TRANSFER -> formatted to jade.transfer
        TransactionKind.REFUND -> (if (privacyMask) formatted else "+$formatted") to jade.refund
    }
}

private fun resolveAmountSubline(
    tx: Transaction,
    refundedCents: Long,
    isOrphanedRefund: Boolean,
    privacyMask: Boolean,
    account: Account?,
    toAccount: Account?,
): String? = when (tx.type) {
    TransactionKind.TRANSFER -> {
        val from = account?.name ?: "未知"
        val to = toAccount?.name ?: "未知"
        "$from → $to"
    }
    TransactionKind.REFUND -> when {
        isOrphanedRefund -> "原账单已删除"
        tx.refundOfId != null -> "关联原单"
        else -> null
    }
    TransactionKind.EXPENSE -> {
        if (refundedCents <= 0L) {
            null
        } else {
            val net = (tx.amountCents - refundedCents).coerceAtLeast(0L)
            if (net == 0L) "已全额退款" else "净 ${formatDisplayMoney(net, privacyMask)}"
        }
    }
    TransactionKind.INCOME -> null
}

private fun formatRowTimestamp(tx: Transaction, zoneId: ZoneId, showFullDate: Boolean): String {
    if (!showFullDate) return formatTimeOnly(tx, zoneId)
    val zdt = java.time.Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId)
    return if (tx.timeExplicit) {
        String.format(java.util.Locale.ROOT, "%d/%d %02d:%02d", zdt.monthValue, zdt.dayOfMonth, zdt.hour, zdt.minute)
    } else {
        "${zdt.monthValue}/${zdt.dayOfMonth}"
    }
}

private fun buildRowSubtitle(
    tx: Transaction,
    category: Category?,
    account: Account?,
    toAccount: Account?,
    timeText: String,
): String {
    val parts = ArrayList<String>(4)
    parts += timeText
    if (tx.type == TransactionKind.TRANSFER) {
        if (account != null || toAccount != null) {
            parts += "${account?.name ?: "?"} → ${toAccount?.name ?: "?"}"
        }
    } else {
        account?.name?.let { parts += it }
        if (tx.merchant.isNotBlank()) {
            category?.name?.let { parts += it }
        }
    }
    if (tx.note.isNotBlank() && tx.note != tx.merchant) {
        parts += tx.note
    }
    return parts.joinToString(" · ")
}

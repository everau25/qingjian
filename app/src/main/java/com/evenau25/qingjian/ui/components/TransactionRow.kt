/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyRow
import kotlinx.coroutines.launch
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Zero-truncation 2-line receipt row:
 * - Left: 42dp squircle illustrated category badge.
 * - Line 1: Category primary title (+ optional `退款` / `待核对` / `惠 ¥x.xx` pill) | strikethrough original + bold actual amount.
 * - Line 2: `time · merchantOrNote` (no redundant date when inside day headers) | concise account name + low-key source chip.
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
    val badge = resolveTransactionBadgeSpec(transaction, category, jade, MaterialTheme.colorScheme.primary)
    val titleText = resolveRowTitle(transaction, category)
    val subtitleText = resolveRowSubtitle(transaction, category, account, toAccount, zoneId, showFullDate)
    val accountLabel = resolveRowAccountLabel(transaction, account)
    val sourceLabel = resolveRowSourceLabel(transaction)
    val discountPill = resolveRowDiscountPillText(transaction, privacyMask)
    val originalPriceText = resolveRowOriginalPriceText(transaction, privacyMask)
    val refundAnnotation = resolveRowRefundAnnotation(transaction, refundedCents, isOrphanedRefund, privacyMask)
    val (amountText, amountColor) = resolveAmountVisual(transaction, privacyMask)
    val rowBg = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else Color.Transparent

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(rowBg)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .heightIn(min = 66.dp)
            .padding(horizontal = JadeSpacing.lg, vertical = 11.dp),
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
            icon = badge.icon,
            tint = badge.tint,
            containerColor = badge.container,
            containerBottomColor = badge.containerBottom,
            borderColor = badge.border,
            artworkRes = badge.artworkRes,
            size = 42.dp,
        )
        Spacer(modifier = Modifier.width(JadeSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (transaction.type == TransactionKind.REFUND) {
                        StatusPill(
                            text = "退款",
                            tint = jade.refund,
                            containerColor = jade.refundContainer,
                        )
                    }
                    if (shouldShowReviewPill(transaction)) {
                        StatusPill(
                            text = "待核对",
                            tint = jade.statusWarn,
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        )
                    }
                    if (discountPill != null) {
                        RowDiscountPill(
                            text = discountPill,
                            tint = jade.discount,
                            containerColor = jade.discountContainer,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(JadeSpacing.sm))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (originalPriceText != null) {
                        Text(
                            text = originalPriceText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.5.sp,
                                textDecoration = TextDecoration.LineThrough,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = amountText,
                        style = MoneyRow,
                        color = amountColor,
                        maxLines = 1,
                    )
                }
            }
            val hasLine2Right = refundAnnotation != null || accountLabel != null || sourceLabel != null
            if (subtitleText.isNotEmpty() || hasLine2Right) {
                Spacer(modifier = Modifier.height(3.dp))
                TransactionLine2Layout(
                    gap = JadeSpacing.sm,
                    leftContent = {
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    rightContent = if (hasLine2Right) {
                        {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (refundAnnotation != null) {
                                    Text(
                                        text = refundAnnotation,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (transaction.type == TransactionKind.EXPENSE) {
                                            jade.refund
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                    )
                                }
                                if (accountLabel != null) {
                                    Row(
                                        modifier = Modifier.weight(1f, fill = false),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        AccountMiniIcon(account = account, size = 14.dp)
                                        Text(
                                            text = accountLabel,
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (sourceLabel != null) {
                                    RowSourceChip(text = sourceLabel)
                                }
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

@Composable
private fun RowDiscountPill(
    text: String,
    tint: Color,
    containerColor: Color,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(containerColor)
            .padding(horizontal = 5.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = tint,
            maxLines = 1,
        )
    }
}

@Composable
private fun RowSourceChip(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                lineHeight = 12.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * Wraps [TransactionRow] in a left-swipe reveal tray (`编辑` + `删除`) that NEVER deletes or edits
 * on swipe release alone — the user must explicitly tap a revealed button.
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
    showFullDate: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    isRevealed: Boolean = false,
    hasOtherRevealedRow: Boolean = false,
    onRevealChange: (Boolean) -> Unit = {},
    onCloseAnyRevealed: () -> Unit = {},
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
            showFullDate = showFullDate,
            selectionMode = true,
            selected = selected,
            onClick = onClick,
            onLongClick = onLongClick,
        )
        return
    }
    val jade = LocalJadeColors.current
    val actionButtonWidth = 68.dp
    val revealWidthPx = with(LocalDensity.current) { (actionButtonWidth * 2).toPx() }
    val offsetAnim = remember { Animatable(initialSwipeRevealOffsetPx(isRevealed, revealWidthPx)) }
    val scope = rememberCoroutineScope()
    val currentIsRevealed by rememberUpdatedState(isRevealed)
    val currentHasOtherRevealed by rememberUpdatedState(hasOtherRevealedRow)
    val currentOnRevealChange by rememberUpdatedState(onRevealChange)
    val currentOnCloseAnyRevealed by rememberUpdatedState(onCloseAnyRevealed)
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val currentOnSwipeEdit by rememberUpdatedState(onSwipeEdit)
    val currentOnSwipeDelete by rememberUpdatedState(onSwipeDelete)

    LaunchedEffect(isRevealed, revealWidthPx) {
        val target = if (isRevealed) -revealWidthPx else 0f
        if (offsetAnim.targetValue != target) {
            offsetAnim.animateTo(target, spring(stiffness = Spring.StiffnessMediumLow))
        }
    }

    Box(modifier = Modifier.fillMaxWidth().clipToBounds()) {
        if (offsetAnim.value < -0.5f) {
            Row(
                modifier = Modifier.matchParentSize(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SwipeTrayActionButton(
                    width = actionButtonWidth,
                    backgroundColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    icon = Icons.Rounded.Edit,
                    label = "编辑",
                    enabled = isRevealed,
                    onClick = {
                        dispatchRevealedSwipeButton(
                            revealState = if (currentIsRevealed) {
                                TransactionSwipeRevealState.REVEALED
                            } else {
                                TransactionSwipeRevealState.CLOSED
                            },
                            button = TransactionSwipeButton.EDIT,
                            onCloseTray = { currentOnRevealChange(false) },
                            onEdit = { currentOnSwipeEdit() },
                            onDelete = { currentOnSwipeDelete() },
                        )
                    },
                )
                SwipeTrayActionButton(
                    width = actionButtonWidth,
                    backgroundColor = jade.expenseContainer,
                    contentColor = jade.expense,
                    icon = Icons.Rounded.DeleteOutline,
                    label = "删除",
                    enabled = isRevealed,
                    onClick = {
                        dispatchRevealedSwipeButton(
                            revealState = if (currentIsRevealed) {
                                TransactionSwipeRevealState.REVEALED
                            } else {
                                TransactionSwipeRevealState.CLOSED
                            },
                            button = TransactionSwipeButton.DELETE,
                            onCloseTray = { currentOnRevealChange(false) },
                            onEdit = { currentOnSwipeEdit() },
                            onDelete = { currentOnSwipeDelete() },
                        )
                    },
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetAnim.value.roundToInt(), 0) }
                .background(MaterialTheme.colorScheme.surface)
                .draggable(
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { delta ->
                        if (currentHasOtherRevealed && !currentIsRevealed) {
                            currentOnCloseAnyRevealed()
                        }
                        val next = clampSwipeRevealOffset(offsetAnim.value + delta, revealWidthPx)
                        scope.launch { offsetAnim.snapTo(next) }
                    },
                    onDragStopped = { velocity ->
                        val settled = resolveSwipeSettleTarget(
                            offsetPx = offsetAnim.value,
                            velocityPxPerSec = velocity,
                            revealWidthPx = revealWidthPx,
                        )
                        val nextRevealed = settled == TransactionSwipeRevealState.REVEALED
                        currentOnRevealChange(nextRevealed)
                        val target = if (nextRevealed) -revealWidthPx else 0f
                        scope.launch {
                            offsetAnim.animateTo(target, spring(stiffness = Spring.StiffnessMediumLow))
                        }
                    },
                ),
        ) {
            TransactionRow(
                transaction = transaction,
                category = category,
                account = account,
                toAccount = toAccount,
                zoneId = zoneId,
                privacyMask = privacyMask,
                refundedCents = refundedCents,
                isOrphanedRefund = isOrphanedRefund,
                showFullDate = showFullDate,
                selectionMode = false,
                selected = false,
                onClick = {
                    when (resolveSwipeRowTap(currentIsRevealed, currentHasOtherRevealed)) {
                        SwipeRowTapAction.CLOSE_TRAY -> currentOnCloseAnyRevealed()
                        SwipeRowTapAction.OPEN_DETAIL -> currentOnClick()
                    }
                },
                onLongClick = {
                    if (currentIsRevealed || currentHasOtherRevealed) {
                        currentOnCloseAnyRevealed()
                    }
                    currentOnLongClick?.invoke()
                },
            )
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

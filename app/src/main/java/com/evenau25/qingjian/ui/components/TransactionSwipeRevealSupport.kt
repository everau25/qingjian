/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Visual state of the trailing reveal tray on [SwipeableTransactionRow]. */
internal enum class TransactionSwipeRevealState {
    CLOSED,
    REVEALED,
}

/** Explicit action buttons revealed inside the trailing tray (never auto-fired by swipe). */
internal enum class TransactionSwipeButton {
    EDIT,
    DELETE,
}

/** Outcome of tapping row content depending on whether a swipe tray is currently open. */
internal enum class SwipeRowTapAction {
    OPEN_DETAIL,
    CLOSE_TRAY,
}

private const val SWIPE_REVEAL_DISTANCE_FRACTION: Float = 0.45f
private const val SWIPE_REVEAL_MIN_FLICK_FRACTION: Float = 0.20f
private const val SWIPE_REVEAL_FLICK_VELOCITY_PX: Float = -600f

internal fun clampSwipeRevealOffset(rawOffsetPx: Float, revealWidthPx: Float): Float {
    if (revealWidthPx <= 0f) return 0f
    return rawOffsetPx.coerceIn(-revealWidthPx, 0f)
}

/**
 * Pure settle policy for left-swipe reveal:
 * - Never triggers edit or delete by itself; only settles to [TransactionSwipeRevealState.CLOSED]
 *   or [TransactionSwipeRevealState.REVEALED].
 * - Slight accidental drags (`< 20%` of tray width) ALWAYS snap closed regardless of flick velocity.
 */
internal fun resolveSwipeSettleTarget(
    offsetPx: Float,
    velocityPxPerSec: Float,
    revealWidthPx: Float,
): TransactionSwipeRevealState {
    if (revealWidthPx <= 0f || offsetPx >= 0f) return TransactionSwipeRevealState.CLOSED
    val draggedPx = -offsetPx
    val crossedDistance = draggedPx >= revealWidthPx * SWIPE_REVEAL_DISTANCE_FRACTION
    val deliberateFlick = draggedPx >= revealWidthPx * SWIPE_REVEAL_MIN_FLICK_FRACTION &&
        velocityPxPerSec <= SWIPE_REVEAL_FLICK_VELOCITY_PX
    return if (crossedDistance || deliberateFlick) {
        TransactionSwipeRevealState.REVEALED
    } else {
        TransactionSwipeRevealState.CLOSED
    }
}

internal fun resolveSwipeRowTap(
    isRevealed: Boolean,
    hasOtherRevealedRow: Boolean,
): SwipeRowTapAction = if (isRevealed || hasOtherRevealedRow) {
    SwipeRowTapAction.CLOSE_TRAY
} else {
    SwipeRowTapAction.OPEN_DETAIL
}

/**
 * Dispatches an explicit tap on a revealed tray button, closing the tray before invoking the
 * latest bound callback (`BUG-021`). Returns `false` and ignores the tap while the tray is closed.
 */
internal fun dispatchRevealedSwipeButton(
    revealState: TransactionSwipeRevealState,
    button: TransactionSwipeButton,
    onCloseTray: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
): Boolean {
    if (revealState != TransactionSwipeRevealState.REVEALED) return false
    onCloseTray()
    when (button) {
        TransactionSwipeButton.EDIT -> onEdit()
        TransactionSwipeButton.DELETE -> onDelete()
    }
    return true
}

internal fun reconcileRevealedRowId(
    currentRevealedId: Long?,
    visibleTxIds: Set<Long>,
    selectionMode: Boolean,
): Long? {
    if (selectionMode || currentRevealedId == null) return null
    return currentRevealedId.takeIf { it in visibleTxIds }
}

internal fun shouldCollapseRevealedRowOnScroll(
    isScrollInProgress: Boolean,
    hasRevealedRow: Boolean,
): Boolean = isScrollInProgress && hasRevealedRow

internal fun initialSwipeRevealOffsetPx(
    isRevealed: Boolean,
    revealWidthPx: Float,
): Float = if (isRevealed && revealWidthPx > 0f) -revealWidthPx else 0f

@Composable
internal fun SwipeTrayActionButton(
    width: Dp,
    backgroundColor: Color,
    contentColor: Color,
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .background(backgroundColor)
            .clickable(enabled = enabled, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = contentColor,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
        )
    }
}

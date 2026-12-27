/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.sourceBadgeLabel
import com.evenau25.qingjian.ui.theme.JadeExtendedColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val ROW_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

internal const val LINE2_MIN_LEFT_FRACTION: Float = 0.56f

/**
 * Allocates horizontal space between Line 2 left (`time · merchant/platform`) and right
 * (`[refund] icon account [source]`):
 * - When both sides fit within `availablePx - gapPx`, each keeps its full natural width (zero truncation).
 * - When they contest space, left is guaranteed at least `floor(usable * minLeftFraction)` capped at
 *   `leftIntrinsicPx`, and any unused left budget flows back to the right account name.
 */
internal fun allocateTransactionLine2Widths(
    availablePx: Int,
    gapPx: Int,
    leftIntrinsicPx: Int,
    rightIntrinsicPx: Int,
    minLeftFraction: Float = LINE2_MIN_LEFT_FRACTION,
): Pair<Int, Int> {
    if (availablePx <= 0) return 0 to 0
    val safeGap = gapPx.coerceAtLeast(0)
    val safeLeft = leftIntrinsicPx.coerceAtLeast(0)
    val safeRight = rightIntrinsicPx.coerceAtLeast(0)
    if (safeRight == 0) return minOf(safeLeft, availablePx) to 0
    if (safeLeft == 0) return 0 to minOf(safeRight, availablePx)
    val usable = (availablePx - safeGap).coerceAtLeast(0)
    if (safeLeft <= usable && safeRight <= usable - safeLeft) {
        return safeLeft to safeRight
    }
    val fraction = minLeftFraction.coerceIn(0f, 1f)
    val minLeft = (usable * fraction).toInt().coerceIn(0, usable)
    val guaranteedLeft = minOf(safeLeft, minLeft)
    val rightWidth = minOf(safeRight, (usable - guaranteedLeft).coerceAtLeast(0))
    val leftWidth = minOf(safeLeft, (usable - rightWidth).coerceAtLeast(0))
    return leftWidth to rightWidth
}

/**
 * Single-pass Line 2 layout powered by [allocateTransactionLine2Widths] so long right-side account
 * names ellipsize cleanly before crushing left-side `"time · merchant/platform"` subtitles.
 */
@Composable
internal fun TransactionLine2Layout(
    gap: Dp,
    leftContent: @Composable () -> Unit,
    rightContent: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Layout(
        content = {
            leftContent()
            rightContent?.invoke()
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (measurables.size == 1) {
            val left = measurables[0].measure(loose)
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else left.width
            return@Layout layout(width = width, height = left.height) { left.placeRelative(0, 0) }
        }
        val gapPx = gap.roundToPx()
        val leftMeasurable = measurables[0]
        val rightMeasurable = measurables[1]
        if (!constraints.hasBoundedWidth) {
            val left = leftMeasurable.measure(loose)
            val right = rightMeasurable.measure(loose)
            val height = maxOf(left.height, right.height)
            val spacing = if (left.width > 0 && right.width > 0) gapPx else 0
            val width = left.width + spacing + right.width
            return@Layout layout(width = width, height = height) {
                left.placeRelative(0, Alignment.CenterVertically.align(left.height, height))
                right.placeRelative(width - right.width, Alignment.CenterVertically.align(right.height, height))
            }
        }
        val availablePx = constraints.maxWidth
        val (leftMaxPx, rightMaxPx) = allocateTransactionLine2Widths(
            availablePx = availablePx,
            gapPx = gapPx,
            leftIntrinsicPx = leftMeasurable.maxIntrinsicWidth(constraints.maxHeight),
            rightIntrinsicPx = rightMeasurable.maxIntrinsicWidth(constraints.maxHeight),
        )
        val left = leftMeasurable.measure(loose.copy(maxWidth = leftMaxPx))
        val right = rightMeasurable.measure(loose.copy(maxWidth = rightMaxPx))
        val height = maxOf(left.height, right.height)
        layout(width = availablePx, height = height) {
            left.placeRelative(0, Alignment.CenterVertically.align(left.height, height))
            val rightX = (availablePx - right.width).coerceAtLeast(left.width)
            right.placeRelative(rightX, Alignment.CenterVertically.align(right.height, height))
        }
    }
}

@Immutable
internal data class TransactionBadgeSpec(
    val icon: ImageVector,
    @DrawableRes val artworkRes: Int?,
    val tint: Color,
    val container: Color,
    val containerBottom: Color,
    val border: Color,
)

/**
 * Resolves the primary Line 1 title (Q3 layout: Category name first, never stolen by merchant
 * fallback strings like `"农业银行信用卡消费"`):
 * - `TRANSFER` -> `"转账"`
 * - `EXPENSE` / `INCOME` / `REFUND` -> `category.name`, falling back to merchant, note, or `"未分类"` / `"退款"`.
 */
internal fun resolveRowTitle(
    tx: Transaction,
    category: Category?,
): String = when (tx.type) {
    TransactionKind.TRANSFER -> "转账"
    TransactionKind.REFUND -> category?.name?.takeIf { it.isNotBlank() }
        ?: tx.merchant.takeIf { it.isNotBlank() }
        ?: "退款"
    TransactionKind.EXPENSE,
    TransactionKind.INCOME,
    -> category?.name?.takeIf { it.isNotBlank() }
        ?: tx.merchant.takeIf { it.isNotBlank() }
        ?: tx.note.takeIf { it.isNotBlank() }
        ?: "未分类"
}

/**
 * Formats the timestamp portion for Line 2 uniformly across all capture/entry sources:
 * - Inside a day-grouped list (`showFullDate == false`): always returns `"HH:mm"` (never repeating
 *   `"12月26日"` under a day header and never hiding clock time on capture-timestamped rows).
 * - Outside day headers (`showFullDate == true`): always returns `"M/d HH:mm"`.
 */
internal fun resolveRowTimeLabel(
    tx: Transaction,
    zoneId: ZoneId,
    showFullDate: Boolean,
): String {
    val zdt = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId)
    return if (showFullDate) {
        String.format(Locale.ROOT, "%d/%d %02d:%02d", zdt.monthValue, zdt.dayOfMonth, zdt.hour, zdt.minute)
    } else {
        zdt.format(ROW_TIME_FORMATTER)
    }
}

/**
 * Resolves the Line 2 left subtitle (`"time · merchantOrNote"` or `"time · from → to"` for transfers).
 * Never emits dangling separators (`·`) and avoids duplicating text already shown as the primary title.
 */
internal fun resolveRowSubtitle(
    tx: Transaction,
    category: Category?,
    account: Account?,
    toAccount: Account?,
    zoneId: ZoneId,
    showFullDate: Boolean,
): String {
    val parts = ArrayList<String>(3)
    val timeText = resolveRowTimeLabel(tx, zoneId, showFullDate)
    if (timeText.isNotEmpty()) parts += timeText

    if (tx.type == TransactionKind.TRANSFER) {
        if (account != null || toAccount != null) {
            parts += "${account?.name ?: "未知"} → ${toAccount?.name ?: "未知"}"
        }
        val extra = tx.note.trim().ifEmpty { tx.merchant.trim() }
        if (extra.isNotEmpty()) parts += extra
    } else {
        val titleShown = resolveRowTitle(tx, category)
        val merchantText = tx.merchant.trim()
        val noteText = tx.note.trim()
        val detail = when {
            merchantText.isNotEmpty() && merchantText != titleShown -> merchantText
            noteText.isNotEmpty() && noteText != titleShown -> noteText
            else -> ""
        }
        if (detail.isNotEmpty()) parts += detail
    }
    return parts.joinToString(" · ")
}

/** Compact Line 2 right account label (`null` on transfers since `"from → to"` is already on Line 2 left). */
internal fun resolveRowAccountLabel(
    tx: Transaction,
    account: Account?,
): String? = if (tx.type == TransactionKind.TRANSFER) null else account?.name?.takeIf { it.isNotBlank() }

/** Low-key Line 2 right source chip label (`"自动"` / `"周期"` / `"导入"`, or `null` for manual). */
internal fun resolveRowSourceLabel(tx: Transaction): String? = sourceBadgeLabel(tx.source)

/**
 * Formats the Line 1 mint discount pill for discounted expenses (`"惠 ¥0.26"`).
 * Under [privacyMask], returns `"已优惠"` with zero digits or currency symbols.
 */
internal fun resolveRowDiscountPillText(
    tx: Transaction,
    privacyMask: Boolean,
): String? {
    if (tx.type != TransactionKind.EXPENSE || tx.discountCents <= 0L) return null
    return if (privacyMask) {
        "已优惠"
    } else {
        "惠 ${formatDisplayMoney(tx.discountCents, privacyMask = false, includeSymbol = true)}"
    }
}

/**
 * Formats the Line 1 muted strikethrough original price (`"¥23.60"`) for discounted expenses.
 * Always returns `null` when [privacyMask] is enabled so original figures are never leaked.
 */
internal fun resolveRowOriginalPriceText(
    tx: Transaction,
    privacyMask: Boolean,
): String? {
    if (privacyMask || tx.type != TransactionKind.EXPENSE || tx.discountCents <= 0L) return null
    return formatDisplayMoney(tx.originalAmountCents, privacyMask = false, includeSymbol = true)
}

/**
 * Resolves the Line 2 right status annotation (refund net / orphan indicator) without ever duplicating
 * transfer `"from → to"` routing.
 */
internal fun resolveRowRefundAnnotation(
    tx: Transaction,
    refundedCents: Long,
    isOrphanedRefund: Boolean,
    privacyMask: Boolean,
): String? = when (tx.type) {
    TransactionKind.TRANSFER,
    TransactionKind.INCOME,
    -> null
    TransactionKind.REFUND -> when {
        isOrphanedRefund -> "原单已删"
        tx.refundOfId != null -> "关联原单"
        else -> null
    }
    TransactionKind.EXPENSE -> {
        if (refundedCents <= 0L) {
            null
        } else {
            val net = (tx.amountCents - refundedCents).coerceAtLeast(0L)
            if (net == 0L) "已全退" else "净 ${formatDisplayMoney(net, privacyMask)}"
        }
    }
}

/** Whether the Line 1 title should display a `"待核对"` review pill. */
internal fun shouldShowReviewPill(tx: Transaction): Boolean =
    tx.reviewState == TransactionReviewState.REVIEW

/** Resolves the squircle badge visual (illustrated WebP for categories, crisp vector for transfers/refunds). */
internal fun resolveTransactionBadgeSpec(
    tx: Transaction,
    category: Category?,
    jade: JadeExtendedColors,
    primaryFallback: Color,
): TransactionBadgeSpec = when (tx.type) {
    TransactionKind.TRANSFER -> TransactionBadgeSpec(
        icon = Icons.Rounded.SwapHoriz,
        artworkRes = null,
        tint = jade.transfer,
        container = jade.transferContainer,
        containerBottom = jade.transferContainer.copy(alpha = 0.72f),
        border = jade.transfer.copy(alpha = 0.20f),
    )
    TransactionKind.REFUND -> TransactionBadgeSpec(
        icon = Icons.Rounded.Replay,
        artworkRes = null,
        tint = jade.refund,
        container = jade.refundContainer,
        containerBottom = jade.refundContainer.copy(alpha = 0.72f),
        border = jade.refund.copy(alpha = 0.22f),
    )
    TransactionKind.EXPENSE,
    TransactionKind.INCOME,
    -> {
        val isIncome = tx.type == TransactionKind.INCOME || category?.direction == Direction.INCOME
        val iconKey = category?.iconKey ?: "category_other"
        val colors = resolveBadgeColors(
            rawHex = category?.colorHex,
            iconKey = iconKey,
            isIncome = isIncome,
            isDark = jade.isDark,
            fallback = primaryFallback,
        )
        TransactionBadgeSpec(
            icon = iconForKey(iconKey),
            artworkRes = resolveCategoryArtworkRes(iconKey, isIncome = isIncome),
            tint = colors.foreground,
            container = colors.container,
            containerBottom = colors.containerBottom,
            border = colors.border,
        )
    }
}

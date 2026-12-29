/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyRow
import java.math.BigInteger
import kotlin.math.abs

internal fun formatNetRefundCategoryMeta(
    primaryCount: Int,
    refundCount: Int,
): String = if (primaryCount > 0) {
    "$primaryCount 笔 · 退款 $refundCount 笔"
} else {
    "退款 $refundCount 笔"
}

internal fun formatExpenseBreakdownReconciliationNote(
    positiveTotalCents: Long,
    netRefundSignedSumCents: Long,
    netExpenseCents: Long,
    netRefundExcessCents: Long,
    privacyMask: Boolean,
): String {
    if (privacyMask) {
        return "跨期净退款已抵扣本期净支出，不从其他分类扣除"
    }
    val refundMag = if (netRefundSignedSumCents == Long.MIN_VALUE) {
        Long.MAX_VALUE
    } else {
        abs(netRefundSignedSumCents)
    }
    val posText = formatDisplayMoney(positiveTotalCents, privacyMask = false)
    val refText = formatDisplayMoney(refundMag, privacyMask = false)
    return if (netRefundExcessCents > 0L) {
        val excessText = formatDisplayMoney(netRefundExcessCents, privacyMask = false)
        "分类支出 $posText − 净退款 $refText = 本期净退 $excessText（净支出记 ¥0.00）"
    } else {
        val netText = formatDisplayMoney(netExpenseCents, privacyMask = false)
        "分类支出 $posText − 净退款 $refText = 本期净支出 $netText"
    }
}

/** Separate cross-period net-refund section rendered below positive expense categories. */
@Composable
internal fun NetRefundCategorySection(
    items: List<CategoryStatItem>,
    hasPositiveCategories: Boolean,
    positiveTotalCents: Long,
    netExpenseCents: Long,
    netRefundExcessCents: Long,
    privacyMask: Boolean,
    onOpenCategoryDetail: (CategoryStatItem) -> Unit,
) {
    if (items.isEmpty()) return
    val jade = LocalJadeColors.current
    val signedSum = items.fold(BigInteger.ZERO) { acc, item -> acc.add(BigInteger.valueOf(item.amountCents)) }
        .max(BigInteger.valueOf(Long.MIN_VALUE))
        .min(BigInteger.valueOf(Long.MAX_VALUE))
        .toLong()

    if (hasPositiveCategories) {
        Spacer(modifier = Modifier.height(JadeSpacing.xs))
        PaperHairlineDivider(startIndent = JadeSpacing.lg, endIndent = JadeSpacing.lg)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "跨期净退款",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = jade.refund,
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(jade.refundContainer)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "不计入占比",
                    style = MaterialTheme.typography.labelSmall,
                    color = jade.refund,
                )
            }
        }
        Text(
            text = formatDisplayMoney(signedSum, privacyMask),
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = jade.refund,
            maxLines = 1,
        )
    }
    items.forEachIndexed { idx, item ->
        NetRefundCategoryRow(
            item = item,
            privacyMask = privacyMask,
            onClick = { onOpenCategoryDetail(item) },
        )
        if (idx < items.lastIndex) {
            PaperHairlineDivider(startIndent = 70.dp, endIndent = JadeSpacing.lg)
        }
    }
    if (hasPositiveCategories) {
        Text(
            text = formatExpenseBreakdownReconciliationNote(
                positiveTotalCents = positiveTotalCents,
                netRefundSignedSumCents = signedSum,
                netExpenseCents = netExpenseCents,
                netRefundExcessCents = netRefundExcessCents,
                privacyMask = privacyMask,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.sm),
        )
    }
}

@Composable
private fun NetRefundCategoryRow(
    item: CategoryStatItem,
    privacyMask: Boolean,
    onClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val badgeColors = resolveBadgeColors(
        rawHex = item.colorHex,
        iconKey = item.iconKey,
        isIncome = false,
        isDark = jade.isDark,
        fallback = MaterialTheme.colorScheme.primary,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphBadge(
            icon = iconForKey(item.iconKey),
            tint = badgeColors.foreground,
            containerColor = badgeColors.container,
            containerBottomColor = badgeColors.containerBottom,
            borderColor = badgeColors.border,
            artworkRes = resolveCategoryArtworkRes(item.iconKey, isIncome = false),
            size = 42.dp,
        )
        Spacer(modifier = Modifier.width(JadeSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = item.categoryName,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(jade.refundContainer)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "净退",
                            style = MaterialTheme.typography.labelSmall,
                            color = jade.refund,
                            maxLines = 1,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(JadeSpacing.sm))
                Text(
                    text = formatDisplayMoney(item.amountCents, privacyMask),
                    style = MoneyRow,
                    color = jade.refund,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = formatNetRefundCategoryMeta(item.transactionCount, item.refundCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            modifier = Modifier.size(18.dp),
        )
    }
}

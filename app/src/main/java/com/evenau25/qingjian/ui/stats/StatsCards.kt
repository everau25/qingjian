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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.formatPercent
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.state.formatBudgetCycleRange
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyRow
import kotlin.math.abs
import kotlin.math.roundToInt

/** Ranked category share row with refined rounded progress track and drill-down navigation. */
@Composable
internal fun CategoryRankRow(
    item: CategoryStatItem,
    isIncome: Boolean,
    highlighted: Boolean,
    privacyMask: Boolean,
    onClick: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val badgeColors = resolveBadgeColors(
        rawHex = item.colorHex,
        iconKey = item.iconKey,
        isIncome = isIncome,
        isDark = jade.isDark,
        fallback = MaterialTheme.colorScheme.primary,
    )
    val fill = if (item.ratio.isFinite()) item.ratio.toFloat().coerceIn(0f, 1f) else 0f
    val bg = if (highlighted) {
        badgeColors.foreground.copy(alpha = if (jade.isDark) 0.14f else 0.08f)
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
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
            artworkRes = resolveCategoryArtworkRes(item.iconKey, isIncome = isIncome),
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
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = "${item.transactionCount} 笔 · ${formatPercent(item.ratio)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Spacer(modifier = Modifier.width(JadeSpacing.sm))
                Text(
                    text = formatDisplayMoney(item.amountCents, privacyMask),
                    style = MoneyRow,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(7.dp))
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                if (item.amountCents > 0L) {
                    val barWidth = (maxWidth * fill).coerceAtLeast(6.dp).coerceAtMost(maxWidth)
                    Box(
                        modifier = Modifier
                            .width(barWidth)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(
                                        badgeColors.foreground.copy(alpha = 0.80f),
                                        badgeColors.foreground,
                                    ),
                                ),
                            ),
                    )
                }
            }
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

internal data class StatsBudgetCardCopy(
    val title: String,
    val emptyMessage: String,
)

internal fun resolveStatsBudgetCardCopy(periodType: StatsPeriodType): StatsBudgetCardCopy = when (periodType) {
    StatsPeriodType.WEEK -> StatsBudgetCardCopy(
        title = "本周预算",
        emptyMessage = "暂未设置每周预算，点击右上角可配置每周总预算与分类预算。",
    )
    StatsPeriodType.MONTH -> StatsBudgetCardCopy(
        title = "月度预算",
        emptyMessage = "暂未设置月度预算，点击右上角可配置总预算与分类预算。",
    )
    StatsPeriodType.YEAR -> StatsBudgetCardCopy(
        title = "年度预算",
        emptyMessage = "暂未设置年度预算，点击右上角可配置总预算与分类预算。",
    )
}

/** Weekly/Monthly total + category budget progress card displayed in Expense mode. */
@Composable
internal fun BudgetProgressCard(
    budgets: List<BudgetStatusItem>,
    privacyMask: Boolean,
    onOpenBudgets: () -> Unit,
    periodType: StatsPeriodType = StatsPeriodType.MONTH,
    cycleRangeLabel: String? = null,
) {
    val copy = resolveStatsBudgetCardCopy(periodType)
    val effectiveCycleRange = cycleRangeLabel
        ?: budgets.firstOrNull()?.let { formatBudgetCycleRange(it.cycleStartDate, it.cycleEndDate) }

    PaperCard {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = copy.title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    )
                    if (effectiveCycleRange != null) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Text(
                                text = effectiveCycleRange,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                TextButton(onClick = onOpenBudgets) { Text("管理预算") }
            }
            if (budgets.isEmpty()) {
                Text(
                    text = copy.emptyMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(JadeSpacing.md)) {
                    for (item in budgets) {
                        BudgetStatusBarRow(item = item, privacyMask = privacyMask)
                    }
                }
            }
        }
    }
}

@Composable
private fun BudgetStatusBarRow(item: BudgetStatusItem, privacyMask: Boolean) {
    val jade = LocalJadeColors.current
    val safeRatio = if (item.ratio.isFinite()) item.ratio.coerceAtLeast(0.0) else 0.0
    val pct = (safeRatio * 100.0).roundToInt()
    val fill = safeRatio.toFloat().coerceIn(0f, 1f)
    val barColor = when (item.alertLevel) {
        BudgetAlertLevel.NORMAL -> MaterialTheme.colorScheme.primary
        BudgetAlertLevel.WARNING -> jade.statusWarn
        BudgetAlertLevel.EXCEEDED -> jade.expense
    }
    val rowTitle = if (item.budget.categoryId == null) {
        when (item.budget.periodType) {
            BudgetPeriodType.WEEKLY -> "每周总预算"
            BudgetPeriodType.MONTHLY -> "月度总预算"
            BudgetPeriodType.YEARLY -> "年度总预算"
        }
    } else {
        item.categoryName
    }
    val rightText = if (item.remainingCents >= 0L) {
        "${formatDisplayMoney(item.spentCents, privacyMask)} / ${formatDisplayMoney(item.limitCents, privacyMask)} ($pct%)"
    } else {
        "超支 ${formatDisplayMoney(abs(item.remainingCents), privacyMask)} ($pct%)"
    }
    val dailyHint = if (item.remainingDays > 0) {
        val daily = item.remainingDailyCents
        if (item.remainingCents >= 0L && daily != null) {
            "剩 ${formatDisplayMoney(item.remainingCents, privacyMask)} · 剩 ${item.remainingDays} 天 · 日均 ${formatDisplayMoney(daily, privacyMask)}"
        } else {
            "剩 ${item.remainingDays} 天"
        }
    } else {
        null
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = rowTitle,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = rightText,
                style = MaterialTheme.typography.labelMedium,
                color = if (item.alertLevel == BudgetAlertLevel.NORMAL) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    barColor
                },
                maxLines = 1,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            if (fill > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fill)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(barColor),
                )
            }
        }
        if (dailyHint != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = dailyHint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

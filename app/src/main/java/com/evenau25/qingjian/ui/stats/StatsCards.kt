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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.components.formatPercent
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import com.evenau25.qingjian.ui.theme.MoneyRow
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.roundToInt

/** Overview card displaying period total, daily average, and period-over-period delta. */
@Composable
internal fun StatsOverviewCard(
    periodType: StatsPeriodType,
    isIncome: Boolean,
    totalCents: Long,
    dailyAvgCents: Long,
    changePct: Double?,
    privacyMask: Boolean,
) {
    val jade = LocalJadeColors.current
    val prevWord = when (periodType) {
        StatsPeriodType.WEEK -> "上周"
        StatsPeriodType.MONTH -> "上月"
        StatsPeriodType.YEAR -> "上年"
    }
    PaperCard(cornerRadius = JadeRadii.hero) {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            Text(
                text = if (isIncome) "本期总收入" else "本期净支出",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(JadeSpacing.xs))
            ClampedFontScale(1.15f) {
                Text(
                    text = formatDisplayMoney(totalCents, privacyMask),
                    style = MoneyHero,
                    color = if (isIncome) jade.income else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
            ) {
                Text(
                    text = "日均 ${formatDisplayMoney(dailyAvgCents, privacyMask)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (changePct != null && changePct.isFinite()) {
                    val sign = if (changePct > 0.0) "+" else ""
                    val formatted = BigDecimal.valueOf(changePct).setScale(1, RoundingMode.HALF_UP).toPlainString()
                    val isUp = changePct > 0.0
                    val tint = when {
                        isIncome && isUp -> jade.income
                        isIncome && !isUp -> jade.expense
                        !isIncome && isUp -> jade.expense
                        else -> jade.income
                    }
                    val container = if (tint == jade.income) jade.incomeContainer else jade.expenseContainer
                    StatusPill(text = "较$prevWord $sign$formatted%", tint = tint, containerColor = container)
                }
            }
        }
    }
}

/** Ranked category share row with slim progress bar and drill-down navigation. */
@Composable
internal fun CategoryRankRow(
    item: CategoryStatItem,
    highlighted: Boolean,
    privacyMask: Boolean,
    onClick: () -> Unit,
) {
    val accent = parseColorHex(item.colorHex, MaterialTheme.colorScheme.primary)
    val fill = if (item.ratio.isFinite()) item.ratio.toFloat().coerceIn(0f, 1f) else 0f
    val bg = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else Color.Transparent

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
            tint = accent,
            containerColor = accent.copy(alpha = 0.13f),
            size = 40.dp,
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
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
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
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainer),
            ) {
                if (fill > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fill)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(accent),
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

/** Monthly total + category budget progress card displayed in Month Expense mode. */
@Composable
internal fun BudgetProgressCard(
    budgets: List<BudgetStatusItem>,
    privacyMask: Boolean,
    onOpenBudgets: () -> Unit,
) {
    PaperCard {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("月度预算", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onOpenBudgets) { Text("管理预算") }
            }
            if (budgets.isEmpty()) {
                Text(
                    text = "暂未设置月度预算，点击右上角可配置总预算与分类预算。",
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
    val rightText = if (item.remainingCents >= 0L) {
        "${formatDisplayMoney(item.spentCents, privacyMask)} / ${formatDisplayMoney(item.limitCents, privacyMask)} ($pct%)"
    } else {
        "超支 ${formatDisplayMoney(abs(item.remainingCents), privacyMask)} ($pct%)"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(item.categoryName, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = rightText,
                style = MaterialTheme.typography.labelMedium,
                color = if (item.alertLevel == BudgetAlertLevel.NORMAL) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    barColor
                },
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainer),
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
    }
}

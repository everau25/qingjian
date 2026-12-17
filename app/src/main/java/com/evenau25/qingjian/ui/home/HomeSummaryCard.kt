/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.state.HomeSummary
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatSignedDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import com.evenau25.qingjian.ui.theme.MoneyRow
import kotlin.math.abs
import kotlin.math.roundToInt

/** Monthly expense/income/balance hero paper card with optional inline budget progress bar. */
@Composable
fun HomeSummaryCard(
    summary: HomeSummary,
    privacyMask: Boolean,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    PaperCard(modifier = modifier, cornerRadius = JadeRadii.hero) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(MaterialTheme.colorScheme.primary),
        )
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm),
            ) {
                Text(
                    text = "本月净支出",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (summary.refundedCents > 0L) {
                    StatusPill(
                        text = "含退款 ${formatDisplayMoney(summary.refundedCents, privacyMask)}",
                        tint = jade.refund,
                        containerColor = jade.refundContainer,
                    )
                }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.xs))
            ClampedFontScale(1.15f) {
                Text(
                    text = formatDisplayMoney(summary.netExpenseCents, privacyMask),
                    style = MoneyHero,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val budget = summary.overallBudget
            if (budget != null && budget.limitCents > 0L) {
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                InlineBudgetBar(budget = budget, privacyMask = privacyMask)
            }
            Spacer(modifier = Modifier.height(JadeSpacing.lg))
            PaperHairlineDivider()
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SummaryMetricColumn(
                    label = "本月收入",
                    value = formatSignedDisplayMoney(summary.totalIncomeCents, privacyMask),
                    valueColor = if (summary.totalIncomeCents > 0L) jade.income else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(JadeSpacing.lg))
                SummaryMetricColumn(
                    label = "本月结余",
                    value = formatDisplayMoney(summary.netBalanceCents, privacyMask),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun InlineBudgetBar(
    budget: BudgetStatusItem,
    privacyMask: Boolean,
) {
    val jade = LocalJadeColors.current
    val safeRatio = if (budget.ratio.isFinite()) budget.ratio.coerceAtLeast(0.0) else 0.0
    val pct = (safeRatio * 100.0).roundToInt()
    val fillFraction = safeRatio.toFloat().coerceIn(0f, 1f)
    val barColor = when (budget.alertLevel) {
        BudgetAlertLevel.NORMAL -> MaterialTheme.colorScheme.primary
        BudgetAlertLevel.WARNING -> jade.statusWarn
        BudgetAlertLevel.EXCEEDED -> jade.expense
    }
    val statusText = if (budget.remainingCents >= 0L) {
        "已用 $pct% · 剩 ${formatDisplayMoney(budget.remainingCents, privacyMask)}"
    } else {
        val over = abs(budget.remainingCents)
        "已超支 ${formatDisplayMoney(over, privacyMask)} ($pct%)"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "月度总预算",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = if (budget.alertLevel == BudgetAlertLevel.NORMAL) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    barColor
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
            if (fillFraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fillFraction)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(barColor),
                )
            }
        }
    }
}

@Composable
private fun SummaryMetricColumn(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MoneyRow,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

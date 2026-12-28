/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.calendar

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PeriodStepper
import com.evenau25.qingjian.ui.components.PrimaryTabTrailingActions
import com.evenau25.qingjian.ui.state.DayTotals
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatMonthLabel
import com.evenau25.qingjian.ui.state.formatSignedDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyRow
import java.math.BigInteger
import java.time.LocalDate
import java.time.YearMonth

/**
 * Pure spending heat-level classifier (`0..3`) for a calendar day cell:
 * - Returns `0` when [privacyMask] is enabled, [dayExpenseCents] <= 0, or [maxMonthExpenseCents] <= 0.
 * - Returns `1` for `(0, 33%)`, `2` for `[33%, 66%]`, and `3` for `> 66%` of monthly peak spend.
 */
internal fun resolveCalendarHeatLevel(
    dayExpenseCents: Long,
    maxMonthExpenseCents: Long,
    privacyMask: Boolean,
): Int {
    if (privacyMask || dayExpenseCents <= 0L || maxMonthExpenseCents <= 0L) return 0
    val clampedDay = dayExpenseCents.coerceAtMost(maxMonthExpenseCents)
    val ratio = clampedDay.toDouble() / maxMonthExpenseCents.toDouble()
    return when {
        ratio < (1.0 / 3.0) -> 1
        ratio <= (2.0 / 3.0) -> 2
        else -> 3
    }
}

/** Alpha tint for non-selected in-month high-spend days corresponding to [resolveCalendarHeatLevel]. */
internal fun calendarHeatTintAlpha(level: Int): Float = when (level) {
    1 -> 0.06f
    2 -> 0.11f
    3 -> 0.17f
    else -> 0f
}

/** Aggregated monthly totals computed across all days belonging to [month]. */
internal data class CalendarMonthTotals(
    val expenseCents: Long = 0L,
    val incomeCents: Long = 0L,
    val balanceCents: Long = 0L,
    val maxDayExpenseCents: Long = 0L,
)

internal fun computeCalendarMonthTotals(
    month: YearMonth,
    totalsByDate: Map<LocalDate, DayTotals>,
): CalendarMonthTotals {
    var grossExpense = BigInteger.ZERO
    var refunded = BigInteger.ZERO
    var income = BigInteger.ZERO
    var maxDayExpense = 0L
    for ((date, day) in totalsByDate) {
        if (date.year != month.year || date.monthValue != month.monthValue) continue
        val dayGross = day.grossExpenseCents.coerceAtLeast(0L)
        val dayRefund = day.refundedCents.coerceAtLeast(0L)
        val dayNetExp = day.netExpenseCents.coerceAtLeast(0L)
        val dayInc = day.totalIncomeCents.coerceAtLeast(0L)
        grossExpense = grossExpense.add(BigInteger.valueOf(dayGross))
        refunded = refunded.add(BigInteger.valueOf(dayRefund))
        income = income.add(BigInteger.valueOf(dayInc))
        if (dayNetExp > maxDayExpense) maxDayExpense = dayNetExp
    }
    val netExpense = grossExpense.subtract(refunded).max(BigInteger.ZERO)
    val maxLong = BigInteger.valueOf(Long.MAX_VALUE)
    val minLong = BigInteger.valueOf(Long.MIN_VALUE)
    val expLong = netExpense.min(maxLong).toLong()
    val incLong = income.min(maxLong).toLong()
    val balLong = income.subtract(netExpense).max(minLong).min(maxLong).toLong()
    return CalendarMonthTotals(
        expenseCents = expLong,
        incomeCents = incLong,
        balanceCents = balLong,
        maxDayExpenseCents = maxDayExpense,
    )
}

@Composable
internal fun CalendarTopBar(
    month: YearMonth,
    showTodayPill: Boolean,
    rootHealthy: Boolean?,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onMonthClick: () -> Unit,
    onJumpToday: () -> Unit,
    onOpenRootCenter: () -> Unit,
    onOpenMine: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = JadeSpacing.md, end = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = CircleShape,
            color = if (jade.isDark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface,
            border = BorderStroke(JadeRadii.hairline, jade.hairline),
            shadowElevation = if (jade.isDark) 0.dp else 1.dp,
        ) {
            PeriodStepper(
                label = formatMonthLabel(month),
                onPrevious = onPrev,
                onNext = onNext,
                onLabelClick = onMonthClick,
                modifier = Modifier.heightIn(max = 38.dp),
            )
        }
        if (showTodayPill) {
            Surface(
                onClick = onJumpToday,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                modifier = Modifier.padding(start = 8.dp),
            ) {
                Text(
                    text = "今",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        PrimaryTabTrailingActions(
            rootHealthy = rootHealthy,
            onOpenRootCenter = onOpenRootCenter,
            onOpenMine = onOpenMine,
        )
    }
}

/** Compact 3-column monthly overview strip (`本月支出 | 本月收入 | 本月结余`) above the 6x7 calendar card. */
@Composable
internal fun CalendarMonthlyOverviewStrip(
    monthTotals: CalendarMonthTotals,
    privacyMask: Boolean,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    PaperCard(modifier = modifier, cornerRadius = JadeRadii.card) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CalendarOverviewMetric(
                label = "本月支出",
                value = formatDisplayMoney(monthTotals.expenseCents, privacyMask),
                valueColor = if (monthTotals.expenseCents > 0L) jade.expense else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .padding(horizontal = JadeSpacing.sm)
                    .width(JadeRadii.hairline)
                    .height(26.dp)
                    .background(jade.hairline),
            )
            CalendarOverviewMetric(
                label = "本月收入",
                value = formatSignedDisplayMoney(monthTotals.incomeCents, privacyMask),
                valueColor = if (monthTotals.incomeCents > 0L) jade.income else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .padding(horizontal = JadeSpacing.sm)
                    .width(JadeRadii.hairline)
                    .height(26.dp)
                    .background(jade.hairline),
            )
            CalendarOverviewMetric(
                label = "本月结余",
                value = formatDisplayMoney(monthTotals.balanceCents, privacyMask),
                valueColor = when {
                    monthTotals.balanceCents > 0L -> jade.income
                    monthTotals.balanceCents < 0L -> jade.expense
                    else -> MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CalendarOverviewMetric(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(
            text = value,
            style = MoneyRow.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

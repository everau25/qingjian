/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.ui.components.CategoryDonutChart
import com.evenau25.qingjian.ui.components.ChartSkeletonCard
import com.evenau25.qingjian.ui.components.DayGroupSkeletonCard
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.MineEntryButton
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.PeriodStepper
import com.evenau25.qingjian.ui.components.SummarySkeletonCard
import com.evenau25.qingjian.ui.components.TrendBarOrLineChart
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatPeriodLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.LocalDate
import java.time.Year
import java.time.YearMonth

/** Primary 统计 tab displaying Week/Month/Year analytics, Canvas charts, ranking, and budgets. */
@Composable
fun StatsScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    rootHealthy: Boolean?,
    bottomContentPadding: Dp,
    onOpenMine: () -> Unit,
    onOpenCategoryDetail: (CategoryStatItem) -> Unit,
    onOpenBudgets: () -> Unit,
) {
    val periodType = state.statsPeriodType
    val isIncome = state.statsIsIncome
    val anchorDate = state.statsAnchorDate
    val weekStart = state.prefs.weekStartDay.toDayOfWeek()
    val privacyMask = state.prefs.privacyMaskEnabled
    val summary = state.statsSummary

    var selectedTrendIdx by remember(periodType, isIncome, anchorDate) { mutableStateOf<Int?>(null) }
    var selectedSliceIdx by remember(periodType, isIncome, anchorDate) { mutableStateOf<Int?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        StatsTopBar(
            periodType = periodType,
            isIncome = isIncome,
            rootHealthy = rootHealthy,
            onSelectPeriod = viewModel::setStatsPeriod,
            onToggleIncome = { viewModel.setStatsIsIncome(!isIncome) },
            onOpenMine = onOpenMine,
        )
        PeriodStepper(
            label = formatPeriodLabel(periodType, anchorDate, weekStart),
            onPrevious = { viewModel.shiftStatsPeriod(-1) },
            onNext = { viewModel.shiftStatsPeriod(1) },
            modifier = Modifier.fillMaxWidth().padding(bottom = JadeSpacing.xs),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = JadeSpacing.lg,
                end = JadeSpacing.lg,
                top = JadeSpacing.xs,
                bottom = bottomContentPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            if (state.errorMessage != null) {
                item(key = "stats_error") {
                    ErrorRetryCard(
                        message = state.errorMessage,
                        onRetry = viewModel::refresh,
                        onDismiss = viewModel::clearError,
                    )
                }
            }

            if (!state.isLoaded || summary == null) {
                item(key = "stats_skel_1") { SummarySkeletonCard() }
                item(key = "stats_skel_2") { ChartSkeletonCard() }
                item(key = "stats_skel_3") { DayGroupSkeletonCard(rowCount = 3) }
                return@LazyColumn
            }

            val totalCents = if (isIncome) summary.totalIncomeCents else summary.netExpenseCents
            val changePct = if (isIncome) summary.incomeChangePct else summary.expenseChangePct
            val breakdown = if (isIncome) summary.incomeCategoryBreakdown else summary.categoryBreakdown
            val daysInPeriod = countPeriodDays(periodType, anchorDate)
            val dailyAvgCents = if (daysInPeriod > 0) totalCents / daysInPeriod else 0L

            item(key = "stats_overview") {
                StatsOverviewCard(
                    periodType = periodType,
                    isIncome = isIncome,
                    totalCents = totalCents,
                    dailyAvgCents = dailyAvgCents,
                    changePct = changePct,
                    privacyMask = privacyMask,
                )
            }

            if (totalCents == 0L && breakdown.isEmpty()) {
                item(key = "stats_empty") {
                    EmptyStateCard(
                        icon = Icons.Rounded.BarChart,
                        title = "本期暂无${if (isIncome) "收入" else "支出"}记录",
                        subtitle = "切换时间范围或新增一笔账单后将自动生成趋势与分类占比。",
                    )
                }
            } else {
                item(key = "stats_trend") {
                    PaperCard {
                        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
                            Text(
                                text = "${if (isIncome) "收入" else "支出"}趋势",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(JadeSpacing.sm))
                            TrendBarOrLineChart(
                                points = summary.trendPoints,
                                periodType = periodType,
                                isIncome = isIncome,
                                privacyMask = privacyMask,
                                selectedIndex = selectedTrendIdx,
                                onSelectIndex = { selectedTrendIdx = it },
                            )
                        }
                    }
                }

                item(key = "stats_breakdown") {
                    PaperCard {
                        Column(modifier = Modifier.padding(top = JadeSpacing.lg, bottom = JadeSpacing.sm)) {
                            Text(
                                text = "分类构成",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = JadeSpacing.lg),
                            )
                            CategoryDonutChart(
                                items = breakdown,
                                totalCents = totalCents,
                                isIncome = isIncome,
                                privacyMask = privacyMask,
                                selectedIndex = selectedSliceIdx,
                                onSelectIndex = { selectedSliceIdx = it },
                            )
                            if (breakdown.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(JadeSpacing.xs))
                                PaperHairlineDivider(startIndent = JadeSpacing.lg, endIndent = JadeSpacing.lg)
                                breakdown.forEachIndexed { idx, item ->
                                    CategoryRankRow(
                                        item = item,
                                        highlighted = selectedSliceIdx == idx,
                                        privacyMask = privacyMask,
                                        onClick = { onOpenCategoryDetail(item) },
                                    )
                                    if (idx < breakdown.lastIndex) {
                                        PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (periodType == StatsPeriodType.MONTH && !isIncome) {
                item(key = "stats_budgets") {
                    BudgetProgressCard(
                        budgets = summary.budgetStatuses,
                        privacyMask = privacyMask,
                        onOpenBudgets = onOpenBudgets,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatsTopBar(
    periodType: StatsPeriodType,
    isIncome: Boolean,
    rootHealthy: Boolean?,
    onSelectPeriod: (StatsPeriodType) -> Unit,
    onToggleIncome: () -> Unit,
    onOpenMine: () -> Unit,
) {
    val jade = LocalJadeColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = JadeSpacing.lg, end = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(JadeRadii.hairline, jade.hairline),
        ) {
            Row(modifier = Modifier.padding(3.dp)) {
                listOf(
                    StatsPeriodType.WEEK to "周",
                    StatsPeriodType.MONTH to "月",
                    StatsPeriodType.YEAR to "年",
                ).forEach { (type, label) ->
                    val selected = periodType == type
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .clickable { onSelectPeriod(type) }
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        Surface(
            onClick = onToggleIncome,
            shape = CircleShape,
            color = if (isIncome) jade.incomeContainer else jade.expenseContainer,
            border = BorderStroke(
                JadeRadii.hairline,
                (if (isIncome) jade.income else jade.expense).copy(alpha = 0.3f),
            ),
        ) {
            Text(
                text = if (isIncome) "收入 ⇄" else "支出 ⇄",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (isIncome) jade.income else jade.expense,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
        MineEntryButton(rootHealthy = rootHealthy, onClick = onOpenMine)
    }
}

private fun countPeriodDays(periodType: StatsPeriodType, anchorDate: LocalDate): Int = when (periodType) {
    StatsPeriodType.WEEK -> 7
    StatsPeriodType.MONTH -> YearMonth.from(anchorDate).lengthOfMonth()
    StatsPeriodType.YEAR -> Year.of(anchorDate.year).length()
}

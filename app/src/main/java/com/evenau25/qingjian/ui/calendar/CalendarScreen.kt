/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.calendar

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.CalendarCell
import com.evenau25.qingjian.core.bookkeeping.CalendarGrid
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.MineEntryButton
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.PeriodStepper
import com.evenau25.qingjian.ui.components.ShimmerBox
import com.evenau25.qingjian.ui.components.TransactionRow
import com.evenau25.qingjian.ui.home.YearMonthPickerDialog
import com.evenau25.qingjian.ui.state.DayTotals
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatCompactCalendarAmount
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatMonthLabel
import com.evenau25.qingjian.ui.state.weekdayShortLabel
import com.evenau25.qingjian.ui.state.weekdaySingleChar
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MicroCalendar
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

private const val PAGER_COUNT: Int = 1201
private const val PAGER_CENTER: Int = 600

/** Primary 日历 tab with a fixed 6×7 (42-cell) height-locked HorizontalPager and selected-day list. */
@Composable
fun CalendarScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    rootHealthy: Boolean?,
    bottomContentPadding: Dp,
    onOpenMine: () -> Unit,
    onAddForDate: (LocalDate) -> Unit,
    onEditTx: (Long) -> Unit,
) {
    val anchorMonth = remember { state.selectedMonth }
    val initialPage = remember { PAGER_CENTER }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { PAGER_COUNT })
    var showMonthPicker by remember { mutableStateOf(false) }
    val weekStart = state.prefs.weekStartDay.toDayOfWeek()
    val privacyMask = state.prefs.privacyMaskEnabled
    val isOnToday = state.selectedDate == state.today && state.selectedMonth == YearMonth.from(state.today)

    LaunchedEffect(pagerState.settledPage) {
        val pageMonth = anchorMonth.plusMonths((pagerState.settledPage - PAGER_CENTER).toLong())
        if (pageMonth != state.selectedMonth) {
            viewModel.setMonth(pageMonth)
        }
    }

    LaunchedEffect(state.selectedMonth) {
        val offset = ChronoUnit.MONTHS.between(anchorMonth, state.selectedMonth).toInt()
        val target = (PAGER_CENTER + offset).coerceIn(0, PAGER_COUNT - 1)
        if (pagerState.currentPage != target && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(target)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CalendarTopBar(
            month = state.selectedMonth,
            showTodayPill = !isOnToday,
            ledgerName = state.activeLedger?.name,
            rootHealthy = rootHealthy,
            onPrev = { viewModel.shiftMonth(-1) },
            onNext = { viewModel.shiftMonth(1) },
            onMonthClick = { showMonthPicker = true },
            onJumpToday = viewModel::jumpCalendarToToday,
            onOpenMine = onOpenMine,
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
                item(key = "cal_error") {
                    ErrorRetryCard(
                        message = state.errorMessage,
                        onRetry = viewModel::refresh,
                        onDismiss = viewModel::clearError,
                    )
                }
            }

            item(key = "cal_grid_card") {
                PaperCard {
                    Column(modifier = Modifier.padding(horizontal = JadeSpacing.sm, vertical = JadeSpacing.md)) {
                        WeekdayHeaderRow(firstDayOfWeek = weekStart)
                        Spacer(modifier = Modifier.height(6.dp))
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier.fillMaxWidth(),
                            beyondViewportPageCount = 1,
                        ) { page ->
                            val pageMonth = anchorMonth.plusMonths((page - PAGER_CENTER).toLong())
            val grid = remember(pageMonth, weekStart) {
                CalendarGrid.buildMonthGrid(pageMonth, weekStart)
            }
            FixedSixRowMonthGrid(
                cells = grid.cells,
                selectedDate = state.selectedDate,
                today = state.today,
                totalsByDate = state.calendarDayTotals,
                isLoaded = state.isLoaded,
                privacyMask = privacyMask,
                onSelectDate = viewModel::selectCalendarDate,
            )
                        }
                    }
                }
            }

            item(key = "cal_day_header") {
                val totals = state.calendarDayTotals[state.selectedDate] ?: DayTotals()
                SelectedDayHeader(
                    date = state.selectedDate,
                    totals = totals,
                    privacyMask = privacyMask,
                    onAddForDate = { onAddForDate(state.selectedDate) },
                )
            }

            if (state.selectedDayTransactions.isEmpty()) {
                item(key = "cal_day_empty") {
                    EmptyStateCard(
                        icon = Icons.Rounded.CalendarToday,
                        title = "这一天暂无收支",
                        subtitle = "${state.selectedDate.monthValue}月${state.selectedDate.dayOfMonth}日没有记账记录。",
                        primaryActionLabel = "记一笔",
                        onPrimaryAction = { onAddForDate(state.selectedDate) },
                    )
                }
            } else {
                item(key = "cal_day_list") {
                    PaperCard {
                        state.selectedDayTransactions.forEachIndexed { idx, tx ->
                            val isOrphan = tx.refundOfId != null && tx.refundOfId !in state.existingTxIds
                            TransactionRow(
                                transaction = tx,
                                category = tx.categoryId?.let { state.categoriesById[it] },
                                account = tx.accountId?.let { state.accountsById[it] },
                                toAccount = tx.toAccountId?.let { state.accountsById[it] },
                                zoneId = viewModel.zoneId,
                                privacyMask = privacyMask,
                                refundedCents = state.refundedByOriginalId[tx.id] ?: 0L,
                                isOrphanedRefund = isOrphan,
                                onClick = { onEditTx(tx.id) },
                            )
                            if (idx < state.selectedDayTransactions.lastIndex) {
                                PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMonthPicker) {
        YearMonthPickerDialog(
            initialMonth = state.selectedMonth,
            onConfirm = { viewModel.setMonth(it); showMonthPicker = false },
            onDismiss = { showMonthPicker = false },
        )
    }
}

@Composable
private fun CalendarTopBar(
    month: YearMonth,
    showTodayPill: Boolean,
    ledgerName: String?,
    rootHealthy: Boolean?,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onMonthClick: () -> Unit,
    onJumpToday: () -> Unit,
    onOpenMine: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = JadeSpacing.xs, end = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PeriodStepper(
            label = formatMonthLabel(month),
            onPrevious = onPrev,
            onNext = onNext,
            onLabelClick = onMonthClick,
        )
        if (showTodayPill) {
            Surface(
                onClick = onJumpToday,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.padding(start = 4.dp),
            ) {
                Text(
                    text = "今",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        if (!ledgerName.isNullOrBlank()) {
            Text(
                text = ledgerName,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        MineEntryButton(rootHealthy = rootHealthy, onClick = onOpenMine)
    }
}

@Composable
private fun WeekdayHeaderRow(firstDayOfWeek: DayOfWeek) {
    val startVal = firstDayOfWeek.value
    Row(modifier = Modifier.fillMaxWidth()) {
        for (i in 0 until CalendarGrid.COLS) {
            val dow = DayOfWeek.of(((startVal - 1 + i) % 7) + 1)
            Text(
                text = weekdaySingleChar(dow),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun FixedSixRowMonthGrid(
    cells: List<CalendarCell>,
    selectedDate: LocalDate,
    today: LocalDate,
    totalsByDate: Map<LocalDate, DayTotals>,
    isLoaded: Boolean,
    privacyMask: Boolean,
    onSelectDate: (LocalDate) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (row in 0 until CalendarGrid.ROWS) {
            Row(modifier = Modifier.fillMaxWidth()) {
                for (col in 0 until CalendarGrid.COLS) {
                    val cell = cells[row * CalendarGrid.COLS + col]
                    CalendarDayCell(
                        cell = cell,
                        isSelected = cell.date == selectedDate,
                        isToday = cell.date == today,
                        totals = totalsByDate[cell.date],
                        isLoaded = isLoaded,
                        privacyMask = privacyMask,
                        onClick = { onSelectDate(cell.date) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CalendarDayCell(
    cell: CalendarCell,
    isSelected: Boolean,
    isToday: Boolean,
    totals: DayTotals?,
    isLoaded: Boolean,
    privacyMask: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    val shape = RoundedCornerShape(12.dp)
    val bgColor = when {
        isSelected -> MaterialTheme.colorScheme.primary
        isToday -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        !cell.inTargetMonth -> Color.Transparent
        else -> Color.Transparent
    }
    val borderColor = if (!isSelected && isToday) MaterialTheme.colorScheme.primary else Color.Transparent
    val dayColor = when {
        isSelected -> MaterialTheme.colorScheme.onPrimary
        !cell.inTargetMonth -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
        isToday -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    val expText = totals?.let { formatCompactCalendarAmount(it.netExpenseCents, false, privacyMask) }.orEmpty()
    val incText = totals?.let { formatCompactCalendarAmount(it.totalIncomeCents, true, privacyMask) }.orEmpty()
    val secondaryAlpha = if (cell.inTargetMonth) 1f else 0.45f

    Column(
        modifier = modifier
            .height(54.dp)
            .padding(1.dp)
            .clip(shape)
            .background(bgColor)
            .border(if (!isSelected && isToday) 1.5.dp else 0.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(top = 4.dp, bottom = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Text(
            text = cell.date.dayOfMonth.toString(),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (isSelected || isToday) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = dayColor,
            maxLines = 1,
        )
        if (!isLoaded && cell.inTargetMonth) {
            Spacer(modifier = Modifier.height(4.dp))
            ShimmerBox(modifier = Modifier.width(18.dp).height(6.dp), cornerRadius = 3.dp)
        } else {
            ClampedFontScale(1.1f) {
                if (expText.isNotEmpty()) {
                    Text(
                        text = expText,
                        style = MicroCalendar,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.92f) else jade.expense.copy(alpha = secondaryAlpha),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                }
                if (incText.isNotEmpty()) {
                    Text(
                        text = incText,
                        style = MicroCalendar,
                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f) else jade.income.copy(alpha = secondaryAlpha),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                }
            }
            if (!isSelected && isToday && expText.isEmpty() && incText.isEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Box(modifier = Modifier.size(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
            }
        }
    }
}

@Composable
private fun SelectedDayHeader(
    date: LocalDate,
    totals: DayTotals,
    privacyMask: Boolean,
    onAddForDate: () -> Unit,
) {
    val parts = buildList {
        add("${date.monthValue}月${date.dayOfMonth}日 ${weekdayShortLabel(date.dayOfWeek)}")
        add("共 ${totals.count} 笔")
        if (totals.netExpenseCents > 0L) add("支 ${formatDisplayMoney(totals.netExpenseCents, privacyMask)}")
        if (totals.totalIncomeCents > 0L) add("收 ${formatDisplayMoney(totals.totalIncomeCents, privacyMask)}")
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = parts.joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(JadeSpacing.sm))
        Surface(
            onClick = onAddForDate,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(14.dp))
                Spacer(modifier = Modifier.width(2.dp))
                Text("补记当日", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ConfirmDeleteDialog
import com.evenau25.qingjian.ui.components.DeleteConfirmSpec
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.home.LedgerPickerSheet
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatBudgetCycleRange
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch

private enum class BudgetListFilter {
    ALL,
    MONTHLY,
    WEEKLY,
}

/** Monthly & weekly overall and per-category budget CRUD + cycle-settings screen. */
@Composable
fun BudgetManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val privacyMask = state.prefs.privacyMaskEnabled
    var filter by rememberSaveable { mutableStateOf(BudgetListFilter.ALL) }
    var editing by remember { mutableStateOf<Budget?>(null) }
    var creating by remember { mutableStateOf(false) }
    var createDefaultPeriod by remember { mutableStateOf(BudgetPeriodType.MONTHLY) }
    var deleting by remember { mutableStateOf<Budget?>(null) }
    var showMonthStartPicker by remember { mutableStateOf(false) }
    var showLedgerPicker by remember { mutableStateOf(false) }

    val zoneId = viewModel.zoneId
    val weekStart = state.prefs.weekStartDay.toDayOfWeek()
    val monthStartDay = state.prefs.monthBudgetStartDay
    val statusByBudgetId = remember(
        state.today,
        state.allLedgerTransactions,
        state.allCategories,
        state.budgets,
        zoneId,
        monthStartDay,
        weekStart,
    ) {
        computeBudgetStatuses(
            today = state.today,
            allLedgerTransactions = state.allLedgerTransactions,
            allCategories = state.allCategories,
            budgets = state.budgets,
            zoneId = zoneId,
            monthStartDay = monthStartDay,
            weekStartsOn = weekStart,
        )
    }

    val monthlyBudgets = remember(state.budgets) {
        state.budgets
            .filter { it.periodType == BudgetPeriodType.MONTHLY }
            .sortedWith(compareBy<Budget> { it.categoryId != null }.thenBy { it.id })
    }
    val weeklyBudgets = remember(state.budgets) {
        state.budgets
            .filter { it.periodType == BudgetPeriodType.WEEKLY }
            .sortedWith(compareBy<Budget> { it.categoryId != null }.thenBy { it.id })
    }
    val yearlyBudgets = remember(state.budgets) {
        state.budgets
            .filter { it.periodType == BudgetPeriodType.YEARLY }
            .sortedWith(compareBy<Budget> { it.categoryId != null }.thenBy { it.id })
    }
    val monthlyRange = remember(state.today, monthStartDay) {
        val w = BudgetCycleCalculator.resolveMonthlyCycle(state.today, monthStartDay)
        formatBudgetCycleRange(w.startDate, w.endInclusiveDate).orEmpty()
    }
    val weeklyRange = remember(state.today, weekStart) {
        val w = BudgetCycleCalculator.resolveWeeklyCycle(state.today, weekStart)
        formatBudgetCycleRange(w.startDate, w.endInclusiveDate).orEmpty()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "预算管理",
                onBack = onBack,
                actions = {
                    IconButton(
                        onClick = {
                            createDefaultPeriod = if (filter == BudgetListFilter.WEEKLY) {
                                BudgetPeriodType.WEEKLY
                            } else {
                                BudgetPeriodType.MONTHLY
                            }
                            creating = true
                        },
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "新增预算")
                    }
                },
            )
        },
        snackbarHost = { QingJianSnackbarHost(snackbar) },
    ) { innerPadding ->
        ResponsiveContentBox(
            maxWidth = 640.dp,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.ledgers.size > 1 && state.activeLedger != null) {
                    item(key = "active_ledger") {
                        BudgetActiveLedgerCard(state.activeLedger) { showLedgerPicker = true }
                    }
                }
                item(key = "cycle_settings") {
                    BudgetCycleSettingsCard(
                        today = state.today,
                        monthStartDay = monthStartDay,
                        weekStartDay = state.prefs.weekStartDay,
                        onClickMonthStartDay = { showMonthStartPicker = true },
                        onSelectWeekStartDay = { day ->
                            viewModel.setWeekStartDay(day)
                            scope.launch {
                                snackbar.showSnackbar(
                                    "已将每周起始日设为${if (day == WeekStartDay.MONDAY) "周一" else "周日"}",
                                )
                            }
                        },
                    )
                }

                if (state.budgets.isEmpty()) {
                    item(key = "empty") {
                        EmptyStateCard(
                            icon = Icons.Rounded.PieChart,
                            illustrationRes = R.drawable.art_empty_stats,
                            title = "尚未设置预算",
                            subtitle = "支持按月或按周设置总预算与分类预算，首页和统计页将自动显示进度与剩余日均。",
                            primaryActionLabel = "新增预算",
                            onPrimaryAction = {
                                createDefaultPeriod = BudgetPeriodType.MONTHLY
                                creating = true
                            },
                        )
                    }
                } else {
                    item(key = "filter_bar") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                BudgetListFilter.ALL to "全部 (${state.budgets.size})",
                                BudgetListFilter.MONTHLY to "按月 (${monthlyBudgets.size})",
                                BudgetListFilter.WEEKLY to "按周 (${weeklyBudgets.size})",
                            ).forEach { (option, chipLabel) ->
                                FilterChip(
                                    selected = filter == option,
                                    onClick = { filter = option },
                                    label = { Text(chipLabel) },
                                )
                            }
                        }
                    }

                    if (filter == BudgetListFilter.ALL || filter == BudgetListFilter.MONTHLY) {
                        if (monthlyBudgets.isNotEmpty()) {
                            item(key = "header_monthly") {
                                BudgetSectionHeader(title = "月度预算", subtitle = monthlyRange)
                            }
                            items(monthlyBudgets, key = { it.id }) { budget ->
                                BudgetStatusCard(
                                    budget = budget,
                                    category = budget.categoryId?.let { state.categoriesById[it] },
                                    status = statusByBudgetId[budget.id],
                                    privacyMask = privacyMask,
                                    onEdit = { editing = budget },
                                    onDelete = { deleting = budget },
                                )
                            }
                        } else if (filter == BudgetListFilter.MONTHLY) {
                            item(key = "empty_monthly") {
                                EmptyStateCard(
                                    icon = Icons.Rounded.PieChart,
                                    title = "暂无月度预算",
                                    subtitle = "当前月预算周期为 $monthlyRange，点击下方即可添加。",
                                    primaryActionLabel = "新增月度预算",
                                    onPrimaryAction = {
                                        createDefaultPeriod = BudgetPeriodType.MONTHLY
                                        creating = true
                                    },
                                )
                            }
                        }
                    }

                    if (filter == BudgetListFilter.ALL || filter == BudgetListFilter.WEEKLY) {
                        if (weeklyBudgets.isNotEmpty()) {
                            item(key = "header_weekly") {
                                BudgetSectionHeader(title = "周度预算", subtitle = weeklyRange)
                            }
                            items(weeklyBudgets, key = { it.id }) { budget ->
                                BudgetStatusCard(
                                    budget = budget,
                                    category = budget.categoryId?.let { state.categoriesById[it] },
                                    status = statusByBudgetId[budget.id],
                                    privacyMask = privacyMask,
                                    onEdit = { editing = budget },
                                    onDelete = { deleting = budget },
                                )
                            }
                        } else if (filter == BudgetListFilter.WEEKLY) {
                            item(key = "empty_weekly") {
                                EmptyStateCard(
                                    icon = Icons.Rounded.PieChart,
                                    title = "暂无周度预算",
                                    subtitle = "本周区间为 $weeklyRange，按周设置预算更易控制日常开销。",
                                    primaryActionLabel = "新增周度预算",
                                    onPrimaryAction = {
                                        createDefaultPeriod = BudgetPeriodType.WEEKLY
                                        creating = true
                                    },
                                )
                            }
                        }
                    }

                    if (filter == BudgetListFilter.ALL && yearlyBudgets.isNotEmpty()) {
                        item(key = "header_yearly") {
                            BudgetSectionHeader(title = "年度预算", subtitle = "${state.today.year}年")
                        }
                        items(yearlyBudgets, key = { it.id }) { budget ->
                            BudgetStatusCard(
                                budget = budget,
                                category = budget.categoryId?.let { state.categoriesById[it] },
                                status = statusByBudgetId[budget.id],
                                privacyMask = privacyMask,
                                onEdit = { editing = budget },
                                onDelete = { deleting = budget },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showMonthStartPicker) {
        MonthStartDayPickerDialog(
            initialDay = monthStartDay,
            today = state.today,
            onConfirm = { selectedDay ->
                showMonthStartPicker = false
                viewModel.setMonthBudgetStartDay(selectedDay)
                scope.launch { snackbar.showSnackbar("已将每月预算起始日设为每月 ${selectedDay} 日") }
            },
            onDismiss = { showMonthStartPicker = false },
        )
    }

    if (showLedgerPicker && state.ledgers.size > 1) {
        LedgerPickerSheet(
            ledgers = state.ledgers,
            activeLedgerId = state.activeLedger?.id,
            onSelect = { viewModel.selectLedger(it.id); showLedgerPicker = false },
            onDismiss = { showLedgerPicker = false },
        )
    }

    if (creating || editing != null) {
        val activeLedgerId = state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L
        val targetLedgerId = editing?.ledgerId?.takeIf { it > 0L } ?: activeLedgerId
        val targetLedgerName = if (state.ledgers.size > 1) {
            state.ledgers.firstOrNull { it.id == targetLedgerId }?.name
        } else {
            null
        }
        BudgetEditDialog(
            initial = editing,
            defaultPeriodType = createDefaultPeriod,
            activeLedgerId = activeLedgerId,
            targetLedgerName = targetLedgerName,
            existingBudgets = state.budgets,
            privacyMask = privacyMask,
            allCategories = state.allCategories,
            onSwitchToEdit = { target -> creating = false; editing = target },
            onConfirm = { saved ->
                creating = false
                editing = null
                viewModel.saveBudget(saved) { res ->
                    scope.launch {
                        snackbar.showSnackbar(res.fold(onSuccess = { "预算已保存" }, onFailure = { it.message ?: "保存失败" }))
                    }
                }
            },
            onDismiss = { creating = false; editing = null },
        )
    }

    deleting?.let { target ->
        val label = budgetDisplayTitle(target, target.categoryId?.let { state.categoriesById[it]?.name })
        ConfirmDeleteDialog(
            spec = budgetDeleteConfirmSpec(label),
            onDismiss = { deleting = null },
            onConfirm = {
                val targetId = target.id
                deleting = null
                viewModel.deleteBudget(targetId) { res ->
                    scope.launch {
                        snackbar.showSnackbar(res.fold(onSuccess = { "预算已删除" }, onFailure = { it.message ?: "删除失败" }))
                    }
                }
            },
        )
    }
}

internal fun budgetDeleteConfirmSpec(label: String): DeleteConfirmSpec = DeleteConfirmSpec(
    title = "删除预算",
    message = "确定删除「$label」吗？删除后首页和统计页将不再显示该预算进度，已有账单不受影响。",
)

@Composable
private fun BudgetEditDialog(
    initial: Budget?,
    defaultPeriodType: BudgetPeriodType,
    activeLedgerId: Long,
    targetLedgerName: String?,
    existingBudgets: List<Budget>,
    privacyMask: Boolean,
    allCategories: List<Category>,
    onSwitchToEdit: (Budget) -> Unit,
    onConfirm: (Budget) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    var periodType by remember(initial, defaultPeriodType) {
        mutableStateOf(initial?.periodType ?: defaultPeriodType)
    }
    var categoryId by remember(initial) { mutableStateOf(initial?.categoryId) }
    var limitText by remember(initial) { mutableStateOf(initial?.limitCents?.let { Money.display(it) }.orEmpty()) }
    var error by remember(initial) { mutableStateOf<String?>(null) }
    val targetLedgerId = initial?.ledgerId?.takeIf { it > 0L } ?: activeLedgerId
    val targetYearMonth = if (initial == null || initial.periodType != periodType) 0 else initial.yearMonth
    val conflicting = remember(existingBudgets, initial, targetLedgerId, categoryId, periodType, targetYearMonth) {
        findConflictingBudget(existingBudgets, initial?.id, targetLedgerId, categoryId, periodType, targetYearMonth)
    }
    val selectableCategories = remember(allCategories, categoryId, initial) {
        selectableBudgetExpenseCategories(
            allCategories = allCategories,
            selectedCategoryId = categoryId ?: initial?.categoryId,
        )
    }
    val periodOptions = remember(initial) {
        if (initial?.periodType == BudgetPeriodType.YEARLY) {
            listOf(BudgetPeriodType.MONTHLY, BudgetPeriodType.WEEKLY, BudgetPeriodType.YEARLY)
        } else {
            listOf(BudgetPeriodType.MONTHLY, BudgetPeriodType.WEEKLY)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新增预算" else "编辑预算") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    targetLedgerName?.let {
                        Text("所属账本：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    BudgetEditScopeFields(
                        periodOptions = periodOptions,
                        periodType = periodType,
                        onSelectPeriod = { periodType = it; error = null },
                        selectableCategories = selectableCategories,
                        categoryId = categoryId,
                        onSelectCategory = { categoryId = it; error = null },
                        limitText = limitText,
                        onLimitChange = { limitText = it; error = null },
                    )
                }
                conflicting?.let { BudgetDuplicateConflictNotice(formatBudgetDuplicateNotice(it, privacyMask)) }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            if (initial == null && conflicting != null) {
                TextButton(onClick = { onSwitchToEdit(conflicting) }) { Text("去编辑原预算") }
            } else {
                TextButton(
                    enabled = conflicting == null,
                    onClick = {
                        val cents = Money.parseCents(limitText)
                        if (cents == null || cents <= 0L) {
                            error = "请输入大于 0 的有效金额"
                        } else {
                            onConfirm(
                                buildSavedBudget(
                                    initial = initial,
                                    activeLedgerId = activeLedgerId,
                                    categoryId = categoryId,
                                    limitCents = cents,
                                    periodType = periodType,
                                ),
                            )
                        }
                    },
                ) { Text("保存") }
            }
        },
    )
}

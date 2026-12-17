/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch

/** Monthly overall and per-category budget CRUD screen. */
@Composable
fun BudgetManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val jade = LocalJadeColors.current
    var editing by remember { mutableStateOf<Budget?>(null) }
    var creating by remember { mutableStateOf(false) }

    val statusByBudgetId = remember(state.statsSummary) {
        state.statsSummary?.budgetStatuses?.associateBy { it.budget.id }.orEmpty()
    }
    val expenseCategories = remember(state.categories) {
        state.categories.filter { !it.isArchived && it.direction == Direction.EXPENSE }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "月度预算",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新增预算")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.budgets.isEmpty()) {
                item(key = "empty") {
                    PaperCard {
                        Text(
                            text = "尚未设置预算。点击右上角 + 添加月度总预算或分类预算，首页和统计页将自动显示进度。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(JadeSpacing.lg),
                        )
                    }
                }
            } else {
                items(state.budgets, key = { it.id }) { budget ->
                    val label = budget.categoryId?.let { state.categoriesById[it]?.name } ?: "月度总预算"
                    val status = statusByBudgetId[budget.id]
                    val ratio = (status?.ratio ?: 0.0).toFloat().coerceIn(0f, 1f)
                    val barColor = when {
                        status?.overBudget == true -> jade.statusError
                        (status?.ratio ?: 0.0) >= 0.8 -> jade.statusWarn
                        else -> MaterialTheme.colorScheme.primary
                    }
                    PaperCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.lg)) {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = "限额 ${BookkeepingMath.formatCents(budget.limitCents, true)}" +
                                            (status?.let { " · 本期已用 ${BookkeepingMath.formatCents(it.spentCents, true)}" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { editing = budget }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "编辑预算")
                                }
                                IconButton(onClick = {
                                    viewModel.deleteBudget(budget.id) { res ->
                                        scope.launch {
                                            snackbar.showSnackbar(res.fold(onSuccess = { "预算已删除" }, onFailure = { it.message ?: "删除失败" }))
                                        }
                                    }
                                }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除预算", tint = jade.statusError)
                                }
                            }
                            if (status != null) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = { ratio },
                                    color = barColor,
                                    trackColor = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating || editing != null) {
        BudgetEditDialog(
            initial = editing,
            ledgerId = state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L,
            categories = expenseCategories,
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BudgetEditDialog(
    initial: Budget?,
    ledgerId: Long,
    categories: List<Category>,
    onConfirm: (Budget) -> Unit,
    onDismiss: () -> Unit,
) {
    var categoryId by remember { mutableStateOf(initial?.categoryId) }
    var limitText by remember { mutableStateOf(initial?.limitCents?.let { Money.display(it) }.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新增月度预算" else "编辑预算") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("预算范围", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = categoryId == null, onClick = { categoryId = null }, label = { Text("月度总预算") })
                    categories.take(8).forEach { cat ->
                        FilterChip(selected = categoryId == cat.id, onClick = { categoryId = cat.id }, label = { Text(cat.name) })
                    }
                }
                OutlinedTextField(
                    value = limitText,
                    onValueChange = { limitText = it; error = null },
                    label = { Text("月度限额（元）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                val cents = Money.parseCents(limitText)
                if (cents == null || cents <= 0L) {
                    error = "请输入大于 0 的有效金额"
                } else {
                    onConfirm(
                        (initial ?: Budget(id = 0L, ledgerId = ledgerId, periodType = BudgetPeriodType.MONTHLY, yearMonth = 0, limitCents = cents))
                            .copy(
                                ledgerId = ledgerId,
                                categoryId = categoryId,
                                limitCents = cents,
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                    )
                }
            }) { Text("保存") }
        },
    )
}

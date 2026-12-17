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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.UUID

/** Recurring bookkeeping rules CRUD & enable/disable screen. */
@Composable
fun RecurringManageScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val jade = LocalJadeColors.current
    var editing by remember { mutableStateOf<RecurringRule?>(null) }
    var creating by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "周期记账",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "新增周期规则")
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
            if (state.recurringRules.isEmpty()) {
                item(key = "empty") {
                    PaperCard {
                        Text(
                            text = "暂无周期记账规则。适用于房租、工资、会员扣费等固定收支，到期自动幂等入账。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(JadeSpacing.lg),
                        )
                    }
                }
            } else {
                items(state.recurringRules, key = { it.id }) { rule ->
                    val accName = state.accountsById[rule.accountId]?.name ?: "账户"
                    val nextDate = LocalDate.ofEpochDay(rule.nextDueEpochDay)
                    PaperCard {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rule.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    text = "${freqLabel(rule.frequency)} · ${BookkeepingMath.formatCents(rule.amountCents, true)} · $accName",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "下次执行：$nextDate",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = rule.isEnabled,
                                onCheckedChange = { enabled ->
                                    viewModel.toggleRecurringRule(rule.id, enabled)
                                },
                            )
                            IconButton(onClick = { editing = rule }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑规则")
                            }
                            IconButton(onClick = {
                                viewModel.deleteRecurringRule(rule.id) { res ->
                                    scope.launch {
                                        snackbar.showSnackbar(res.fold(onSuccess = { "规则已删除" }, onFailure = { it.message ?: "删除失败" }))
                                    }
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除规则", tint = jade.statusError)
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating || editing != null) {
        RecurringEditDialog(
            initial = editing,
            today = state.today,
            ledgerId = state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L,
            categories = state.categories,
            accounts = state.accounts,
            onConfirm = { saved ->
                creating = false
                editing = null
                viewModel.saveRecurringRule(saved) { res ->
                    scope.launch {
                        snackbar.showSnackbar(res.fold(onSuccess = { "周期规则已保存" }, onFailure = { it.message ?: "保存失败" }))
                    }
                }
            },
            onDismiss = { creating = false; editing = null },
        )
    }
}

@Composable
private fun RecurringEditDialog(
    initial: RecurringRule?,
    today: LocalDate,
    ledgerId: Long,
    categories: List<Category>,
    accounts: List<Account>,
    onConfirm: (RecurringRule) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var type by remember { mutableStateOf(initial?.type ?: TransactionKind.EXPENSE) }
    var amountText by remember { mutableStateOf(initial?.amountCents?.let { Money.display(it) }.orEmpty()) }
    var frequency by remember { mutableStateOf(initial?.frequency ?: RecurrenceFrequency.MONTHLY) }
    var accountId by remember { mutableLongStateOf(initial?.accountId ?: accounts.firstOrNull()?.id ?: 0L) }
    var categoryId by remember { mutableStateOf(initial?.categoryId ?: categories.firstOrNull { it.direction == Direction.EXPENSE }?.id) }
    var error by remember { mutableStateOf<String?>(null) }

    val dir = if (type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    val visibleCats = remember(categories, dir) { categories.filter { !it.isArchived && it.direction == dir }.take(3) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建周期记账" else "编辑周期记账") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it; error = null }, label = { Text("规则名称（如：房租）") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = type == TransactionKind.EXPENSE, onClick = { type = TransactionKind.EXPENSE; categoryId = categories.firstOrNull { it.direction == Direction.EXPENSE }?.id }, label = { Text("支出") })
                    FilterChip(selected = type == TransactionKind.INCOME, onClick = { type = TransactionKind.INCOME; categoryId = categories.firstOrNull { it.direction == Direction.INCOME }?.id }, label = { Text("收入") })
                }
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it; error = null },
                    label = { Text("金额（元）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(RecurrenceFrequency.DAILY, RecurrenceFrequency.WEEKLY, RecurrenceFrequency.MONTHLY, RecurrenceFrequency.YEARLY).forEach { f ->
                        FilterChip(selected = frequency == f, onClick = { frequency = f }, label = { Text(freqLabel(f)) })
                    }
                }
                if (visibleCats.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        visibleCats.forEach { cat ->
                            FilterChip(selected = categoryId == cat.id, onClick = { categoryId = cat.id }, label = { Text(cat.name) })
                        }
                    }
                }
                if (accounts.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        accounts.take(3).forEach { acc ->
                            FilterChip(selected = accountId == acc.id, onClick = { accountId = acc.id }, label = { Text(acc.name) })
                        }
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LocalJadeColors.current.statusError) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                val clean = name.trim()
                val cents = Money.parseCents(amountText)
                when {
                    clean.isEmpty() -> error = "请输入规则名称"
                    cents == null || cents <= 0L -> error = "请输入大于 0 的金额"
                    accountId <= 0L -> error = "请先创建并选择账户"
                    else -> {
                        val todayDay = today.toEpochDay()
                        onConfirm(
                            (initial ?: RecurringRule(
                                id = 0L,
                                uid = UUID.randomUUID().toString(),
                                name = clean,
                                ledgerId = ledgerId,
                                type = type,
                                amountCents = cents,
                                categoryId = categoryId,
                                accountId = accountId,
                                merchant = clean,
                                frequency = frequency,
                                dayOfMonth = today.dayOfMonth,
                                dayOfWeek = today.dayOfWeek.value,
                                monthOfYear = today.monthValue,
                                startEpochDay = todayDay,
                                nextDueEpochDay = todayDay,
                                createdAtMs = System.currentTimeMillis(),
                            )).copy(
                                name = clean,
                                ledgerId = ledgerId,
                                type = type,
                                amountCents = cents,
                                categoryId = categoryId,
                                accountId = accountId,
                                merchant = clean,
                                frequency = frequency,
                            ),
                        )
                    }
                }
            }) { Text("保存") }
        },
    )
}

private fun freqLabel(freq: RecurrenceFrequency): String = when (freq) {
    RecurrenceFrequency.DAILY -> "每天"
    RecurrenceFrequency.WEEKLY -> "每周"
    RecurrenceFrequency.MONTHLY -> "每月"
    RecurrenceFrequency.YEARLY -> "每年"
}

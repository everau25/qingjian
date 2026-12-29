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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.ui.components.AccountMiniIcon
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ConfirmDeleteDialog
import com.evenau25.qingjian.ui.components.DeleteConfirmSpec
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.resolveBadgeColors
import com.evenau25.qingjian.ui.components.resolveCategoryArtworkRes
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.time.LocalDate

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
    val privacyMask = state.prefs.privacyMaskEnabled
    var editing by remember { mutableStateOf<RecurringRule?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<RecurringRule?>(null) }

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
            if (state.recurringRules.isEmpty()) {
                item(key = "empty") {
                    EmptyStateCard(
                        icon = Icons.Rounded.Repeat,
                        illustrationRes = R.drawable.art_empty_ledger,
                        title = "暂无周期记账规则",
                        subtitle = "适用于房租、工资、会员扣费等固定收支，到期自动幂等入账。",
                        primaryActionLabel = "新建周期记账",
                        onPrimaryAction = { creating = true },
                    )
                }
            } else {
                items(state.recurringRules, key = { it.id }) { rule ->
                    val account = state.accountsById[rule.accountId]
                    val toAccount = rule.toAccountId?.let { state.accountsById[it] }
                    val accName = formatRecurringAccountDisplay(account, toAccount)
                    val hasArchivedAccount = account?.isArchived == true || toAccount?.isArchived == true
                    val cat = rule.categoryId?.let { state.categoriesById[it] }
                    val archivedNotice = formatRecurringArchivedNotice(account, toAccount, cat)
                    val isIncome = rule.type == TransactionKind.INCOME
                    val badgeColors = resolveBadgeColors(
                        rawHex = cat?.colorHex,
                        iconKey = cat?.iconKey ?: "category_other",
                        isIncome = isIncome,
                        isDark = jade.isDark,
                        fallback = MaterialTheme.colorScheme.primary,
                    )
                    val nextDate = LocalDate.ofEpochDay(
                        RecurringSchedule.effectiveNextDueEpochDay(rule.startEpochDay, rule.nextDueEpochDay),
                    )
                    PaperCard {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            GlyphBadge(
                                icon = if (cat != null) iconForKey(cat.iconKey) else Icons.Rounded.Repeat,
                                tint = badgeColors.foreground,
                                containerColor = badgeColors.container,
                                containerBottomColor = badgeColors.containerBottom,
                                borderColor = badgeColors.border,
                                artworkRes = cat?.let { resolveCategoryArtworkRes(it.iconKey, isIncome = isIncome) },
                                size = 40.dp,
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = rule.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = "${freqLabel(rule.frequency)} · ${formatDisplayMoney(rule.amountCents, privacyMask)} ·",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                    AccountMiniIcon(account = account, size = 14.dp)
                                    Text(
                                        text = accName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (hasArchivedAccount) jade.statusWarn else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "下次执行：$nextDate",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (archivedNotice != null) {
                                    Text(
                                        text = archivedNotice,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = jade.statusWarn,
                                    )
                                }
                            }
                            Switch(
                                checked = rule.isEnabled,
                                onCheckedChange = { enabled ->
                                    viewModel.toggleRecurringRule(rule.id, enabled) { res ->
                                        res.onFailure { err ->
                                            scope.launch {
                                                snackbar.currentSnackbarData?.dismiss()
                                                snackbar.showSnackbar(viewModel.friendlyErrorMessage(err))
                                            }
                                        }
                                    }
                                },
                            )
                            IconButton(onClick = { editing = rule }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑规则")
                            }
                            IconButton(onClick = { deleting = rule }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除规则", tint = jade.statusError)
                            }
                        }
                    }
                }
            }
        }
        }
    }

    if (creating || editing != null) {
        val activeLedgerId = state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L
        val targetLedgerId = editing?.ledgerId?.takeIf { it > 0L } ?: activeLedgerId
        val targetLedgerName = if (state.ledgers.size > 1) {
            state.ledgers.firstOrNull { it.id == targetLedgerId }?.name
        } else {
            null
        }
        RecurringEditDialog(
            initial = editing,
            today = state.today,
            activeLedgerId = activeLedgerId,
            targetLedgerName = targetLedgerName,
            allCategories = state.allCategories,
            allAccounts = state.allAccounts,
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

    deleting?.let { target ->
        ConfirmDeleteDialog(
            spec = recurringDeleteConfirmSpec(target.name),
            onDismiss = { deleting = null },
            onConfirm = {
                val targetId = target.id
                deleting = null
                viewModel.deleteRecurringRule(targetId) { res ->
                    scope.launch {
                        snackbar.showSnackbar(res.fold(onSuccess = { "规则已删除" }, onFailure = { it.message ?: "删除失败" }))
                    }
                }
            },
        )
    }
}

internal fun recurringDeleteConfirmSpec(ruleName: String): DeleteConfirmSpec = DeleteConfirmSpec(
    title = "删除周期规则",
    message = "确定删除周期规则「$ruleName」吗？删除后将停止后续自动记账，已生成的历史账单保留。",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecurringEditDialog(
    initial: RecurringRule?,
    today: LocalDate,
    activeLedgerId: Long,
    targetLedgerName: String?,
    allCategories: List<Category>,
    allAccounts: List<Account>,
    onConfirm: (RecurringRule) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val initialDir = if ((initial?.type ?: TransactionKind.EXPENSE) == TransactionKind.INCOME) {
        Direction.INCOME
    } else {
        Direction.EXPENSE
    }
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var type by remember(initial) { mutableStateOf(initial?.type ?: TransactionKind.EXPENSE) }
    var amountText by remember(initial) { mutableStateOf(initial?.amountCents?.let { Money.display(it) }.orEmpty()) }
    var frequency by remember(initial) { mutableStateOf(initial?.frequency ?: RecurrenceFrequency.MONTHLY) }
    var accountId by remember(initial) {
        mutableLongStateOf(
            initial?.accountId ?: selectableRecurringAccounts(allAccounts, null).firstOrNull()?.id ?: 0L,
        )
    }
    var categoryId by remember(initial) {
        mutableStateOf(
            initial?.categoryId ?: selectableRecurringCategories(allCategories, initialDir, null).firstOrNull()?.id,
        )
    }
    var error by remember(initial) { mutableStateOf<String?>(null) }

    val dir = if (type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    val visibleCats = remember(allCategories, dir, categoryId) {
        selectableRecurringCategories(allCategories, dir, categoryId)
    }
    val visibleAccounts = remember(allAccounts, accountId) {
        selectableRecurringAccounts(allAccounts, accountId.takeIf { it > 0L })
    }
    val selectKind: (TransactionKind) -> Unit = { nextKind ->
        type = nextKind
        val nextDir = if (nextKind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
        val initialCatForKind = initial?.takeIf { it.type == nextKind }?.categoryId
        val nextCats = selectableRecurringCategories(allCategories, nextDir, initialCatForKind)
        categoryId = initialCatForKind?.takeIf { id -> nextCats.any { it.id == id } }
            ?: nextCats.firstOrNull { !it.isArchived }?.id
            ?: nextCats.firstOrNull()?.id
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建周期记账" else "编辑周期记账") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    targetLedgerName?.let { ledgerLabel ->
                        Text(
                            text = "所属账本：$ledgerLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; error = null },
                        label = { Text("规则名称（如：房租）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = type == TransactionKind.EXPENSE,
                            onClick = { selectKind(TransactionKind.EXPENSE) },
                            label = { Text("支出") },
                        )
                        FilterChip(
                            selected = type == TransactionKind.INCOME,
                            onClick = { selectKind(TransactionKind.INCOME) },
                            label = { Text("收入") },
                        )
                    }
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = { amountText = it; error = null },
                        label = { Text("金额（元）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("周期", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            RecurrenceFrequency.DAILY,
                            RecurrenceFrequency.WEEKLY,
                            RecurrenceFrequency.MONTHLY,
                            RecurrenceFrequency.YEARLY,
                        ).forEach { f ->
                            FilterChip(selected = frequency == f, onClick = { frequency = f }, label = { Text(freqLabel(f)) })
                        }
                    }
                    if (visibleCats.isNotEmpty()) {
                        Text("分类", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            visibleCats.forEach { cat ->
                                val label = if (cat.isArchived) "${cat.name}（已归档）" else cat.name
                                FilterChip(selected = categoryId == cat.id, onClick = { categoryId = cat.id }, label = { Text(label) })
                            }
                        }
                    }
                    if (visibleAccounts.isNotEmpty()) {
                        Text("账户", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            visibleAccounts.forEach { acc ->
                                val label = if (acc.isArchived) "${acc.name}（已归档）" else acc.name
                                FilterChip(
                                    selected = accountId == acc.id,
                                    onClick = { accountId = acc.id; error = null },
                                    label = { Text(label) },
                                )
                            }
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
                        onConfirm(
                            buildSavedRecurringRule(
                                initial = initial,
                                activeLedgerId = activeLedgerId,
                                name = clean,
                                type = type,
                                amountCents = cents,
                                categoryId = categoryId,
                                accountId = accountId,
                                frequency = frequency,
                                today = today,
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

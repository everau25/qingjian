/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.LedgerCoverBadge
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

@Composable
internal fun AddSheetDialogHost(
    activeDialog: ActiveSheetDialog,
    kind: TransactionKind,
    state: MainUiState,
    accountId: Long?,
    toAccountId: Long?,
    ledgerId: Long,
    occurredAtMs: Long,
    pendingPickedDate: LocalDate?,
    editingTxId: Long?,
    refundBindings: RefundCrossLedgerBindings,
    zoneId: ZoneId,
    onSelectAccount: (Long) -> Unit,
    onSelectToAccount: (Long) -> Unit,
    onSelectLedger: (Long) -> Unit,
    onSelectRefundOriginal: (Transaction, Long) -> Unit,
    onDatePicked: (LocalDate) -> Unit,
    onTimeSettled: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    when (activeDialog) {
        ActiveSheetDialog.ACCOUNT -> AccountPickerDialog(
            title = if (kind == TransactionKind.TRANSFER) "选择转出账户" else "选择账户",
            accounts = selectableAddSheetAccounts(state.allAccounts, accountId),
            selectedId = accountId,
            privacyMask = state.prefs.privacyMaskEnabled,
            onSelect = { onSelectAccount(it.id) },
            onDismiss = onDismiss,
        )
        ActiveSheetDialog.TO_ACCOUNT -> AccountPickerDialog(
            title = "选择转入账户",
            accounts = selectableAddSheetAccounts(state.allAccounts, toAccountId),
            selectedId = toAccountId,
            privacyMask = state.prefs.privacyMaskEnabled,
            onSelect = { onSelectToAccount(it.id) },
            onDismiss = onDismiss,
        )
        ActiveSheetDialog.LEDGER -> LedgerPickerDialog(
            ledgers = state.ledgers,
            selectedId = ledgerId,
            onSelect = { onSelectLedger(it.id) },
            onDismiss = onDismiss,
        )
        ActiveSheetDialog.REFUND -> RefundExpensePickerDialog(
            expenses = refundBindings.refundableExpenses,
            allTransactions = refundBindings.effectiveLedgerTxs,
            excludeRefundTxId = editingTxId,
            categoriesById = state.categoriesById,
            zoneId = zoneId,
            privacyMask = state.prefs.privacyMaskEnabled,
            isLoading = refundBindings.isLoadingLedgerTxs,
            onSelect = onSelectRefundOriginal,
            onDismiss = onDismiss,
        )
        ActiveSheetDialog.DATE -> SheetDatePickerDialog(
            initialDate = Instant.ofEpochMilli(occurredAtMs).atZone(zoneId).toLocalDate(),
            onConfirm = onDatePicked,
            onDismiss = onDismiss,
        )
        ActiveSheetDialog.TIME -> {
            val ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(occurredAtMs), zoneId)
            val date = pendingPickedDate ?: ldt.toLocalDate()
            SheetTimePickerDialog(
                initialHour = ldt.hour,
                initialMinute = ldt.minute,
                onConfirm = { h, m -> onTimeSettled(combineDateAndTime(date, h, m, zoneId)) },
                onDismiss = { onTimeSettled(combineDateAndTime(date, ldt.hour, ldt.minute, zoneId)) },
            )
        }
        ActiveSheetDialog.NONE,
        ActiveSheetDialog.DISCOUNT,
        -> Unit
    }
}

@Composable
internal fun AccountPickerDialog(
    title: String,
    accounts: List<Account>,
    selectedId: Long?,
    privacyMask: Boolean = false,
    onSelect: (Account) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                items(accounts, key = { it.id }) { acc ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(acc) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AccountBadge(account = acc, size = 38.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = formatAddSheetAccountLabel(acc, fallback = ""),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (acc.id == selectedId) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (acc.id == selectedId) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = formatDisplayMoney(acc.balanceCents, privacyMask, includeSymbol = true),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = LocalJadeColors.current.hairline)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun LedgerPickerDialog(
    ledgers: List<Ledger>,
    selectedId: Long?,
    onSelect: (Ledger) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择账本") },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                items(ledgers, key = { it.id }) { ledger ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(ledger) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        LedgerCoverBadge(
                            iconKey = ledger.iconKey,
                            name = ledger.name,
                            size = 34.dp,
                        )
                        Text(
                            text = ledger.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (ledger.id == selectedId) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (ledger.id == selectedId) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (ledger.isDefault) {
                            Text(
                                text = "默认",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = LocalJadeColors.current.hairline)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun RefundExpensePickerDialog(
    expenses: List<Transaction>,
    allTransactions: List<Transaction>,
    excludeRefundTxId: Long?,
    categoriesById: Map<Long, Category>,
    zoneId: ZoneId,
    privacyMask: Boolean = false,
    isLoading: Boolean = false,
    onSelect: (Transaction, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择关联原支出") },
        text = {
            if (isLoading) {
                Text(
                    text = "正在加载所属账本的可退支出…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (expenses.isEmpty()) {
                Text(
                    text = "当前账本暂无可退款的已入账支出账单。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(expenses, key = { it.id }) { tx ->
                        val remaining = remainingRefundableCents(tx, allTransactions, excludeRefundTxId)
                        val catName = tx.categoryId?.let { categoriesById[it]?.name } ?: "其他"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = remaining > 0L) { onSelect(tx, remaining) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = tx.merchant.ifBlank { tx.note.ifBlank { catName } },
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${formatShortTxTime(tx.occurredAtMs, zoneId)} · $catName · 原单 ${formatDisplayMoney(tx.amountCents, privacyMask)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = if (remaining > 0L) "可退 ${formatDisplayMoney(remaining, privacyMask)}" else "已退完",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (remaining > 0L) {
                                    LocalJadeColors.current.refund
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = LocalJadeColors.current.hairline)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetDatePickerDialog(
    initialDate: LocalDate,
    onConfirm: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val initialUtcMs = initialDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val state = rememberDatePickerState(initialSelectedDateMillis = initialUtcMs)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                val chosen = state.selectedDateMillis?.let {
                    Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()
                } ?: initialDate
                onConfirm(chosen)
            }) { Text("下一步：时间") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) {
        DatePicker(state = state)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val state = rememberTimePickerState(initialHour = initialHour, initialMinute = initialMinute, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择时间") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = JadeSpacing.sm),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TimePicker(state = state)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("跳过") } },
        confirmButton = { TextButton(onClick = { onConfirm(state.hour, state.minute) }) { Text("确定") } },
    )
}

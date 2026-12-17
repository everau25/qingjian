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
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.ui.components.GlyphBadge
import com.evenau25.qingjian.ui.components.iconForKey
import com.evenau25.qingjian.ui.components.parseColorHex
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@Composable
internal fun AccountPickerDialog(
    title: String,
    accounts: List<Account>,
    selectedId: Long?,
    onSelect: (Account) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                items(accounts, key = { it.id }) { acc ->
                    val tint = parseColorHex(acc.colorHex)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(acc) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GlyphBadge(
                            icon = iconForKey(acc.iconKey),
                            tint = tint,
                            containerColor = tint.copy(alpha = 0.14f),
                            size = 36.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = acc.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (acc.id == selectedId) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (acc.id == selectedId) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = BookkeepingMath.formatCents(acc.balanceCents, includeSymbol = true),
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
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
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
    onSelect: (Transaction, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择关联原支出") },
        text = {
            if (expenses.isEmpty()) {
                Text(
                    text = "当前账本暂无可退款的支出账单。",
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
                                    text = "${formatShortTxTime(tx.occurredAtMs, zoneId)} · $catName · 原单 ${BookkeepingMath.formatCents(tx.amountCents, true)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = if (remaining > 0L) "可退 ${BookkeepingMath.formatCents(remaining, true)}" else "已退完",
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

@Composable
internal fun TemplatePickerDialog(
    templates: List<TransactionTemplate>,
    onSelect: (TransactionTemplate) -> Unit,
    onManageTemplates: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("套用常用模板") },
        text = {
            if (templates.isEmpty()) {
                Text(
                    text = "还没有常用模板，可在「模板管理」中创建常用消费快捷入口。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                    items(templates, key = { it.id }) { tpl ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(tpl) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(tpl.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                Text(
                                    text = buildString {
                                        append(kindDisplayLabel(tpl.type))
                                        if (tpl.merchant.isNotBlank()) append(" · ${tpl.merchant}")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            tpl.amountCents?.let { amt ->
                                Text(
                                    text = BookkeepingMath.formatCents(amt, true),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = LocalJadeColors.current.hairline)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                onDismiss()
                onManageTemplates()
            }) { Text("管理模板") }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetDatePickerDialog(
    initialDate: LocalDate,
    onConfirm: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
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

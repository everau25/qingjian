/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.parseSignedCentsInput
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors

@Composable
internal fun ReconcileAccountDialog(
    account: Account,
    errorMessage: String?,
    submitting: Boolean,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (actualCents: Long, mode: ReconcileMode, note: String) -> Unit,
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    val isLiability = account.accountType == AccountType.LIABILITY
    var input by remember { mutableStateOf(BookkeepingMath.formatCents(account.balanceCents)) }
    var note by remember { mutableStateOf("余额对账") }
    var mode by remember { mutableStateOf(ReconcileMode.POST_ADJUSTMENT_TRANSACTION) }
    val parsedActual = parseSignedCentsInput(input)
    val diffCents = parsedActual?.let { safeReconcileDiffCents(it, account.balanceCents) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("一键对账 · ${account.name}", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
            ) {
                Text(
                    text = "${if (isLiability) "当前账面待还" else "当前账面"}：${BookkeepingMath.formatCents(account.balanceCents, includeSymbol = true)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!errorMessage.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = JadeSpacing.md, vertical = JadeSpacing.sm),
                        )
                    }
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        onClearError()
                    },
                    label = { Text(if (isLiability) "实际待还（元）" else "实际余额（元）") },
                    singleLine = true,
                    isError = input.isNotBlank() && (parsedActual == null || diffCents == null),
                    supportingText = {
                        when {
                            input.isNotBlank() && parsedActual == null -> Text("请输入有效数字，最多两位小数")
                            parsedActual != null && diffCents == null -> Text("输入数值超出可计算范围")
                            diffCents != null -> {
                                val diffColor = when (resolveReconcileDiffTone(account.accountType, diffCents)) {
                                    ReconcileDiffTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
                                    ReconcileDiffTone.FAVORABLE_INCOME -> jade.income
                                    ReconcileDiffTone.UNFAVORABLE_EXPENSE -> jade.expense
                                }
                                Text(
                                    text = formatReconcileDiffLabel(account.accountType, diffCents),
                                    color = diffColor,
                                )
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                Column {
                    ReconcileModeOption(
                        selected = mode == ReconcileMode.POST_ADJUSTMENT_TRANSACTION,
                        title = "记一笔调整账单",
                        subtitle = "保留期初余额，新增差额收支记录",
                        onClick = {
                            mode = ReconcileMode.POST_ADJUSTMENT_TRANSACTION
                            onClearError()
                        },
                    )
                    ReconcileModeOption(
                        selected = mode == ReconcileMode.ADJUST_OPENING_BALANCE,
                        title = "直接调整期初余额",
                        subtitle = "不产生流水，直接修正初始余额",
                        onClick = {
                            mode = ReconcileMode.ADJUST_OPENING_BALANCE
                            onClearError()
                        },
                    )
                }
                if (mode == ReconcileMode.POST_ADJUSTMENT_TRANSACTION) {
                    OutlinedTextField(
                        value = note,
                        onValueChange = {
                            note = it
                            onClearError()
                        },
                        label = { Text("备注") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        dismissButton = { TextButton(enabled = !submitting, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = !submitting && parsedActual != null && diffCents != null,
                onClick = { parsedActual?.let { onConfirm(it, mode, note.ifBlank { "余额对账" }) } },
            ) { Text(if (submitting) "对账中..." else "确认对账") }
        },
    )
}

@Composable
private fun ReconcileModeOption(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

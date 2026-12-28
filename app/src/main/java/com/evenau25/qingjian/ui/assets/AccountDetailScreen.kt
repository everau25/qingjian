/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.TransactionRow
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.parseSignedCentsInput
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero

/** Account detail subpage showing balance summary, atomic reconciliation modal, and account ledger. */
@Composable
fun AccountDetailScreen(
    accountId: Long,
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
    onEditAccount: (Long) -> Unit,
    onEditTx: (Long) -> Unit,
) {
    val account = state.accountsById[accountId]
    val detailFlow = remember(accountId) { viewModel.observeAccountDetailTransactions(accountId) }
    val accountDetail by detailFlow.collectAsStateWithLifecycle(initialValue = AccountDetailTransactions())
    val accountTxs = accountDetail.transactions
    val privacyMask = state.prefs.privacyMaskEnabled
    var showReconcile by remember { mutableStateOf(false) }
    var reconcileError by remember { mutableStateOf<String?>(null) }
    var reconciling by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CleanTopBar(
            title = account?.name ?: "账户详情",
            onBack = onBack,
            actions = {
                if (account != null) {
                    IconButton(onClick = { onEditAccount(account.id) }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.Edit, contentDescription = "编辑账户")
                    }
                }
            },
        )

        if (account == null) {
            EmptyStateCard(
                icon = Icons.Rounded.AccountBalanceWallet,
                title = "账户不存在或已删除",
                primaryActionLabel = "返回",
                onPrimaryAction = onBack,
                modifier = Modifier.padding(JadeSpacing.lg),
            )
            return
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(JadeSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
        ) {
            if (state.errorMessage != null) {
                item(key = "acc_detail_err") {
                    ErrorRetryCard(
                        message = state.errorMessage,
                        onRetry = viewModel::refresh,
                        onDismiss = viewModel::clearError,
                    )
                }
            }

            item(key = "acc_detail_header") {
                AccountOverviewCard(
                    account = account,
                    privacyMask = privacyMask,
                    onReconcile = {
                        reconcileError = null
                        showReconcile = true
                    },
                    onEdit = { onEditAccount(account.id) },
                )
            }

            item(key = "acc_detail_section") {
                Text(
                    text = "账户流水（${accountTxs.size} 笔）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = JadeSpacing.xs, start = JadeSpacing.xs),
                )
            }

            if (accountTxs.isEmpty()) {
                item(key = "acc_detail_empty") {
                    EmptyStateCard(
                        icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                        title = "暂无流水记录",
                        illustrationRes = R.drawable.art_empty_assets,
                        subtitle = "与该账户关联的收支、转账和退款将显示在此处。",
                    )
                }
            } else {
                item(key = "acc_detail_list") {
                    PaperCard {
                        accountTxs.forEachIndexed { idx, tx ->
                            val isOrphan = isOrphanedAccountRefund(tx, accountDetail.existingRefundParentIds)
                            TransactionRow(
                                transaction = tx,
                                category = tx.categoryId?.let { state.categoriesById[it] },
                                account = tx.accountId?.let { state.accountsById[it] },
                                toAccount = tx.toAccountId?.let { state.accountsById[it] },
                                zoneId = viewModel.zoneId,
                                privacyMask = privacyMask,
                                refundedCents = accountDetail.refundedByOriginalId[tx.id] ?: 0L,
                                isOrphanedRefund = isOrphan,
                                showFullDate = true,
                                onClick = { onEditTx(tx.id) },
                            )
                            if (idx < accountTxs.lastIndex) {
                                PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showReconcile && account != null) {
        ReconcileAccountDialog(
            account = account,
            errorMessage = reconcileError,
            submitting = reconciling,
            onClearError = { reconcileError = null },
            onDismiss = {
                if (!reconciling) {
                    reconcileError = null
                    showReconcile = false
                }
            },
            onConfirm = { actualCents, mode, note ->
                if (reconciling) return@ReconcileAccountDialog
                reconciling = true
                reconcileError = null
                viewModel.reconcileAccount(
                    accountId = account.id,
                    actualBalanceCents = actualCents,
                    mode = mode,
                    note = note,
                    surfaceGlobalError = false,
                ) { result ->
                    reconciling = false
                    result.onSuccess {
                        reconcileError = null
                        showReconcile = false
                    }.onFailure { err ->
                        reconcileError = viewModel.friendlyErrorMessage(err)
                    }
                }
            },
        )
    }
}

@Composable
private fun AccountOverviewCard(
    account: Account,
    privacyMask: Boolean,
    onReconcile: () -> Unit,
    onEdit: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val creditLimit = account.creditLimitCents
    PaperCard(cornerRadius = JadeRadii.hero) {
        Column(modifier = Modifier.padding(JadeSpacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AccountBadge(account = account, size = 50.dp)
                Spacer(modifier = Modifier.width(JadeSpacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (account.accountType == AccountType.LIABILITY) "当前待还（负债）" else "当前余额",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ClampedFontScale(1.15f) {
                        Text(
                            text = formatDisplayMoney(account.balanceCents, privacyMask),
                            style = MoneyHero,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                }
            }
            if (account.accountType == AccountType.LIABILITY && creditLimit != null && creditLimit > 0L) {
                val usedCents = account.balanceCents.coerceAtLeast(0L)
                val ratio = (usedCents.toFloat() / creditLimit.toFloat()).coerceIn(0f, 1f)
                val pct = ((usedCents * 100L) / creditLimit).coerceIn(0L, 999L)
                val availableCents = (creditLimit - usedCents).coerceAtLeast(0L)
                val fillColor = when {
                    ratio >= 0.85f -> jade.expense
                    ratio >= 0.60f -> jade.refund
                    else -> MaterialTheme.colorScheme.primary
                }
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("额度已用 ${if (privacyMask) "••%" else "$pct%"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("可用 ${formatDisplayMoney(availableCents, privacyMask)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Box(modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    if (ratio > 0f) {
                        Box(modifier = Modifier.fillMaxHeight().fillMaxWidth(ratio.coerceAtLeast(0.02f)).clip(CircleShape).background(fillColor))
                    }
                }
            }
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            PaperHairlineDivider()
            Spacer(modifier = Modifier.height(JadeSpacing.md))
            val meta = buildList {
                add("期初余额 ${formatDisplayMoney(account.initialBalanceCents, privacyMask)}")
                if (creditLimit != null) add("额度 ${formatDisplayMoney(creditLimit, privacyMask)}")
                if (account.billDay != null) add("账单日 ${account.billDay}日")
                if (account.repayDay != null) add("还款日 ${account.repayDay}日")
                if (!account.includeInNetWorth) add("不计入净资产")
                if (account.isArchived) add("已归档")
            }
            Text(meta.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (account.note.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(account.note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(modifier = Modifier.height(JadeSpacing.lg))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(JadeSpacing.sm)) {
                Button(onClick = onReconcile, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Balance, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("一键对账")
                }
                OutlinedButton(
                    onClick = onEdit,
                    shape = CircleShape,
                    border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("编辑 / 改名")
                }
            }
        }
    }
}

@Composable
private fun ReconcileAccountDialog(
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

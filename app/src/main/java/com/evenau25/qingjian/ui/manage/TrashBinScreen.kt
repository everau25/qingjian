/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TRASH_RETENTION_DAYS
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TrashedTransaction
import com.evenau25.qingjian.domain.model.remainingTrashDays
import com.evenau25.qingjian.domain.usecase.TrashRestoreResult
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.ConfirmDeleteDialog
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.ResponsiveContentBox
import com.evenau25.qingjian.ui.components.StatusPill
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.transactionKindLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyRow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TRASH_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/** 30-day isolated Recycle Bin screen for restoring or permanently purging deleted bills. */
@Composable
fun TrashBinScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val privacyMask = state.prefs.privacyMaskEnabled
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val trashFlow = remember(viewModel) { viewModel.observeTrashedTransactions() }
    val items by trashFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    var pendingDeleteItem by remember { mutableStateOf<TrashedTransaction?>(null) }
    var showEmptyConfirm by remember { mutableStateOf(false) }
    val nowMs = remember(items, state.today) { viewModel.data.clock.nowMillis() }

    LaunchedEffect(Unit) {
        viewModel.purgeExpiredTrash()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CleanTopBar(
                title = "账单回收站",
                onBack = onBack,
                actions = {
                    if (items.isNotEmpty()) {
                        TextButton(onClick = { showEmptyConfirm = true }) {
                            Text("清空", color = jade.expense)
                        }
                    }
                },
            )
        },
        snackbarHost = {
            QingJianSnackbarHost(
                hostState = snackbar,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
    ) { innerPadding ->
        ResponsiveContentBox(
            maxWidth = 640.dp,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
        ) {
            if (items.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(JadeSpacing.lg),
                ) {
                    EmptyStateCard(
                        icon = Icons.Rounded.DeleteSweep,
                        title = "回收站是空的",
                        subtitle = "删除的账单会在这里暂存 $TRASH_RETENTION_DAYS 天，错过撤销也能随时一键恢复。",
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = JadeSpacing.lg, vertical = JadeSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                ) {
                    item(key = "trash_hint") {
                        Text(
                            text = "已删账单保留 $TRASH_RETENTION_DAYS 天后自动彻底清理。恢复账单将同步回算关联账户余额。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = JadeSpacing.xs),
                        )
                    }
                    items(items, key = { it.id }) { item ->
                        TrashedTransactionCard(
                            item = item,
                            nowMs = nowMs,
                            zoneId = viewModel.zoneId,
                            privacyMask = privacyMask,
                            onRestore = {
                                viewModel.restoreFromTrash(item.id) { result ->
                                    scope.launch {
                                        snackbar.currentSnackbarData?.dismiss()
                                        result.onSuccess { restored ->
                                            snackbar.showSnackbar(
                                                message = formatTrashRestoreSnackbar(restored),
                                                duration = if (restored.hasReferenceFallback) {
                                                    SnackbarDuration.Long
                                                } else {
                                                    SnackbarDuration.Short
                                                },
                                            )
                                        }.onFailure { err ->
                                            snackbar.showSnackbar(viewModel.friendlyErrorMessage(err))
                                        }
                                    }
                                }
                            },
                            onDeleteForever = { pendingDeleteItem = item },
                        )
                    }
                }
            }
        }
    }

    pendingDeleteItem?.let { target ->
        ConfirmDeleteDialog(
            title = "彻底删除账单",
            message = "确定永久删除「${resolveTrashDisplayTitle(target)}」吗？彻底删除后将无法恢复。",
            confirmLabel = "彻底删除",
            onConfirm = {
                pendingDeleteItem = null
                viewModel.deleteTrashedPermanently(target.id) { res ->
                    if (res.isSuccess) {
                        scope.launch {
                            snackbar.currentSnackbarData?.dismiss()
                            snackbar.showSnackbar("已彻底删除")
                        }
                    }
                }
            },
            onDismiss = { pendingDeleteItem = null },
        )
    }

    if (showEmptyConfirm) {
        ConfirmDeleteDialog(
            title = "清空回收站",
            message = "确定彻底清空回收站内的全部 ${items.size} 笔账单吗？清空后将无法恢复。",
            confirmLabel = "全部清空",
            onConfirm = {
                showEmptyConfirm = false
                viewModel.emptyTrash { res ->
                    res.onSuccess { count ->
                        scope.launch {
                            snackbar.currentSnackbarData?.dismiss()
                            snackbar.showSnackbar("已清空 $count 笔回收站账单")
                        }
                    }
                }
            },
            onDismiss = { showEmptyConfirm = false },
        )
    }
}

@Composable
private fun TrashedTransactionCard(
    item: TrashedTransaction,
    nowMs: Long,
    zoneId: ZoneId,
    privacyMask: Boolean,
    onRestore: () -> Unit,
    onDeleteForever: () -> Unit,
) {
    val jade = LocalJadeColors.current
    val title = resolveTrashDisplayTitle(item)
    val rawMoney = formatDisplayMoney(item.amountCents, privacyMask, includeSymbol = true)
    val (amountText, amountColor) = when (item.type) {
        TransactionKind.EXPENSE -> (if (privacyMask) rawMoney else "-$rawMoney") to jade.expense
        TransactionKind.INCOME -> (if (privacyMask) rawMoney else "+$rawMoney") to jade.income
        TransactionKind.TRANSFER -> rawMoney to jade.transfer
        TransactionKind.REFUND -> (if (privacyMask) rawMoney else "+$rawMoney") to jade.refund
    }
    val occurredLabel = remember(item.occurredAtMs, zoneId) {
        Instant.ofEpochMilli(item.occurredAtMs).atZone(zoneId).format(TRASH_TIME_FMT)
    }
    val remainDays = remainingTrashDays(item.deletedAtMs, nowMs)
    val accountText = when {
        item.type == TransactionKind.TRANSFER ->
            listOf(item.accountNameSnapshot.ifBlank { "转出" }, item.toAccountNameSnapshot.ifBlank { "转入" })
                .joinToString(" → ")
        item.accountNameSnapshot.isNotBlank() -> item.accountNameSnapshot
        else -> ""
    }
    val subtitle = buildList {
        add(occurredLabel)
        if (accountText.isNotBlank()) add(accountText)
        if (item.ledgerNameSnapshot.isNotBlank()) add(item.ledgerNameSnapshot)
    }.joinToString(" · ")

    PaperCard(cornerRadius = JadeRadii.card) {
        Column(modifier = Modifier.fillMaxWidth().padding(JadeSpacing.md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (item.type == TransactionKind.REFUND) {
                        StatusPill(text = "退款", tint = jade.refund, containerColor = jade.refundContainer)
                    }
                    if (item.reviewState == TransactionReviewState.REVIEW) {
                        StatusPill(
                            text = "待核对",
                            tint = jade.statusWarn,
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(JadeSpacing.sm))
                Text(text = amountText, style = MoneyRow, color = amountColor, maxLines = 1)
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.note.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "备注：${item.note}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
            PaperHairlineDivider()
            Spacer(modifier = Modifier.height(JadeSpacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (remainDays > 0) "剩余 $remainDays 天后自动清理" else "即将自动清理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onDeleteForever,
                        shape = CircleShape,
                        border = BorderStroke(JadeRadii.hairline, jade.expense.copy(alpha = 0.45f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            Icons.Rounded.DeleteForever,
                            contentDescription = null,
                            tint = jade.expense,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("彻底删除", style = MaterialTheme.typography.labelMedium, color = jade.expense)
                    }
                    Button(
                        onClick = onRestore,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("恢复", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

internal fun resolveTrashDisplayTitle(item: TrashedTransaction): String =
    item.merchant.ifBlank { item.categoryNameSnapshot.ifBlank { transactionKindLabel(item.type) } }

internal fun formatTrashRestoreSnackbar(result: TrashRestoreResult): String {
    if (!result.hasReferenceFallback) {
        return when {
            result.balanceUpdated -> "已恢复账单并同步更新余额"
            result.transaction.reviewState == TransactionReviewState.REVIEW ->
                "已恢复待核对账单（确认入账后更新余额）"
            else -> "已恢复账单"
        }
    }
    val reasons = buildList {
        if (result.accountCleared) add("原账户已删除，未更新余额，请手动补选账户")
        if (result.accountFallback) add("原账户已删除，已改挂原支出账户")
        if (result.categoryFallback) {
            add(
                if (result.transaction.categoryId == null) {
                    "原分类已删除，已清空分类"
                } else {
                    "原分类已删除，已回退默认分类"
                },
            )
        }
        if (result.ledgerFallback) {
            val targetLedger = result.restoredLedgerName.ifBlank { "默认账本" }
            add("原账本已删除，已恢复至「$targetLedger」")
        }
    }
    val prefix = if (result.balanceUpdated) "已恢复账单并更新余额，但" else "已恢复账单，但"
    return prefix + reasons.joinToString("；")
}

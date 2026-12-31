/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.assets

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.components.AccountBadge
import com.evenau25.qingjian.ui.components.ClampedFontScale
import com.evenau25.qingjian.ui.components.CleanTopBar
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.SwipeableTransactionRow
import com.evenau25.qingjian.ui.components.TransactionMultiSelectBar
import com.evenau25.qingjian.ui.components.countSelectedCrossLedger
import com.evenau25.qingjian.ui.components.countSelectedPendingReview
import com.evenau25.qingjian.ui.components.extractTodayTransactionIds
import com.evenau25.qingjian.ui.components.formatBatchDeleteDialogMessage
import com.evenau25.qingjian.ui.components.formatBatchDeleteSuccessMessage
import com.evenau25.qingjian.ui.components.isAllVisibleSelected
import com.evenau25.qingjian.ui.components.isExactTodaySelection
import com.evenau25.qingjian.ui.components.reconcileRevealedRowId
import com.evenau25.qingjian.ui.components.reconcileVisibleSelection
import com.evenau25.qingjian.ui.components.shouldCollapseRevealedRowOnScroll
import com.evenau25.qingjian.ui.components.toggleSelectAllVisible
import com.evenau25.qingjian.ui.components.toggleSelectToday
import com.evenau25.qingjian.ui.components.toggleSingleTransactionSelection
import com.evenau25.qingjian.ui.home.TransactionDetailSheet
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.lock.shouldShowInAppModal
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import com.evenau25.qingjian.ui.theme.MoneyHero
import kotlinx.coroutines.launch

/** Account detail subpage showing balance summary, atomic reconciliation modal, and account ledger. */
@Composable
fun AccountDetailScreen(
    accountId: Long,
    state: MainUiState,
    viewModel: LedgerViewModel,
    onBack: () -> Unit,
    onEditAccount: (Long) -> Unit,
    onEditTx: (Long) -> Unit,
    onRefundTx: (Long) -> Unit = { viewModel.openAddSheet(refundOfTxId = it) },
) {
    val account = state.accountsById[accountId]
    val detailFlow = remember(accountId) { viewModel.observeAccountDetailTransactions(accountId) }
    val accountDetail by detailFlow.collectAsStateWithLifecycle(initialValue = AccountDetailTransactions())
    val accountTxs = accountDetail.transactions
    val privacyMask = state.prefs.privacyMaskEnabled
    var showReconcile by remember { mutableStateOf(false) }
    var reconcileError by remember { mutableStateOf<String?>(null) }
    var reconciling by remember { mutableStateOf(false) }
    var selectionModeActive by remember(accountId) { mutableStateOf(false) }
    var selectedIds by remember(accountId) { mutableStateOf<Set<Long>>(emptySet()) }
    var revealedTxId by remember(accountId) { mutableStateOf<Long?>(null) }
    var detailTxId by remember(accountId) { mutableStateOf<Long?>(null) }
    var showBatchDeleteConfirm by remember(accountId) { mutableStateOf(false) }
    var batchBusy by remember(accountId) { mutableStateOf(false) }
    var lastHandledError by rememberSaveable(accountId) { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val allVisibleIds = remember(accountTxs) { accountTxs.mapTo(HashSet()) { it.id } }
    val todayVisibleIds = remember(accountTxs, state.today, viewModel.zoneId) { extractTodayTransactionIds(accountTxs, state.today, viewModel.zoneId) }
    val reconciledSelection = reconcileVisibleSelection(selectionModeActive, selectedIds, allVisibleIds)
    val inSelectionMode = reconciledSelection.selectionModeActive
    val activeSelectedIds = reconciledSelection.selectedIds
    val activeRevealedTxId = reconcileRevealedRowId(revealedTxId, allVisibleIds, inSelectionMode)
    val selectedPendingReviewCount = remember(accountTxs, activeSelectedIds) { countSelectedPendingReview(accountTxs, activeSelectedIds) }
    val selectedCrossLedgerCount = remember(accountTxs, activeSelectedIds, state.activeLedger?.id) {
        countSelectedCrossLedger(accountTxs, activeSelectedIds, state.activeLedger?.id)
    }

    fun exitSelectionMode() { selectionModeActive = false; selectedIds = emptySet(); showBatchDeleteConfirm = false }
    fun showInfoSnackbar(message: String) {
        scope.launch { snackbarHostState.currentSnackbarData?.dismiss(); snackbarHostState.showSnackbar(message) }
    }
    suspend fun presentErrorSnackbar(msg: String) {
        lastHandledError = msg
        snackbarHostState.currentSnackbarData?.dismiss()
        if (snackbarHostState.showSnackbar(msg, actionLabel = "知道了", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
            viewModel.clearError()
        }
    }
    fun showErrorSnackbar(rawMessage: String?) {
        val msg = resolveAccountDetailErrorSnackbarMessage(rawMessage) ?: return
        lastHandledError = msg
        scope.launch { presentErrorSnackbar(msg) }
    }

    LaunchedEffect(allVisibleIds) {
        val next = reconcileVisibleSelection(selectionModeActive, selectedIds, allVisibleIds)
        if (next.selectionModeActive != selectionModeActive) selectionModeActive = next.selectionModeActive
        if (next.selectedIds != selectedIds) selectedIds = next.selectedIds
        if (!next.selectionModeActive || next.selectedIds.isEmpty()) showBatchDeleteConfirm = false
        if (revealedTxId != null && revealedTxId !in allVisibleIds) revealedTxId = null
        if (detailTxId != null && detailTxId !in allVisibleIds) detailTxId = null
    }
    LaunchedEffect(listState.isScrollInProgress) {
        if (shouldCollapseRevealedRowOnScroll(listState.isScrollInProgress, revealedTxId != null)) revealedTxId = null
    }
    LaunchedEffect(state.errorMessage) {
        val msg = resolveAccountDetailErrorSnackbarMessage(state.errorMessage)
        if (msg == null) lastHandledError = null else if (shouldShowAccountDetailErrorEffectSnackbar(msg, lastHandledError)) presentErrorSnackbar(msg)
    }
    BackHandler(enabled = inSelectionMode || activeRevealedTxId != null) {
        if (inSelectionMode) { if (!batchBusy) exitSelectionMode() } else { revealedTxId = null }
    }

    fun deleteWithUndo(txId: Long) {
        if (revealedTxId == txId) revealedTxId = null
        viewModel.deleteTransactionWithUndo(txId = txId, onFailure = { showErrorSnackbar(viewModel.friendlyErrorMessage(it)) }) { deleted ->
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val res = snackbarHostState.showSnackbar("已移入回收站（保留 30 天）", actionLabel = "撤销", duration = SnackbarDuration.Long)
                if (res == SnackbarResult.ActionPerformed) {
                    viewModel.restoreDeletedTransaction(deleted) { restoreRes ->
                        restoreRes.onFailure { showErrorSnackbar(viewModel.friendlyErrorMessage(it)) }
                    }
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (inSelectionMode && account != null) {
                TransactionMultiSelectBar(
                    selectedCount = activeSelectedIds.size,
                    todayCount = todayVisibleIds.size,
                    totalCount = allVisibleIds.size,
                    todaySelected = isExactTodaySelection(activeSelectedIds, todayVisibleIds),
                    allSelected = isAllVisibleSelected(activeSelectedIds, allVisibleIds),
                    onClose = { if (!batchBusy) exitSelectionMode() },
                    onToggleSelectToday = { if (!batchBusy) selectedIds = toggleSelectToday(activeSelectedIds, todayVisibleIds) },
                    onToggleSelectAll = { if (!batchBusy) selectedIds = toggleSelectAllVisible(activeSelectedIds, allVisibleIds) },
                    onClearSelection = { if (!batchBusy) selectedIds = emptySet() },
                    onDeleteSelected = { if (activeSelectedIds.isNotEmpty() && !batchBusy) showBatchDeleteConfirm = true },
                    pendingReviewSelectedCount = selectedPendingReviewCount,
                    onConfirmSelectedPosted = {
                        if (batchBusy || activeSelectedIds.isEmpty()) return@TransactionMultiSelectBar
                        val targets = activeSelectedIds
                        batchBusy = true
                        viewModel.confirmTransactionsPostedBatch(targets) { res ->
                            batchBusy = false
                            res.onSuccess { count ->
                                exitSelectionMode()
                                if (count > 0) showInfoSnackbar("已确认 $count 笔待核对账单入账")
                            }.onFailure { err -> showErrorSnackbar(viewModel.friendlyErrorMessage(err)) }
                        }
                    },
                    busy = batchBusy,
                )
            } else {
                CleanTopBar(
                    title = account?.name ?: "账户详情",
                    onBack = onBack,
                    actions = {
                        if (account != null) {
                            IconButton(onClick = { revealedTxId = null; onEditAccount(account.id) }, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑账户")
                            }
                        }
                    },
                )
            }

            if (account == null) {
                EmptyStateCard(Icons.Rounded.AccountBalanceWallet, "账户不存在或已删除", primaryActionLabel = "返回", onPrimaryAction = onBack, modifier = Modifier.padding(JadeSpacing.lg))
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                    contentPadding = PaddingValues(start = JadeSpacing.lg, end = JadeSpacing.lg, top = JadeSpacing.lg, bottom = 72.dp),
                    verticalArrangement = Arrangement.spacedBy(JadeSpacing.md),
                ) {
                    if (state.errorMessage != null) {
                        item(key = "acc_detail_err") { ErrorRetryCard(state.errorMessage, onRetry = viewModel::refresh, onDismiss = viewModel::clearError) }
                    }
                    item(key = "acc_detail_header") {
                        AccountOverviewCard(
                            account = account,
                            privacyMask = privacyMask,
                            onReconcile = { if (!batchBusy) { exitSelectionMode(); revealedTxId = null; reconcileError = null; showReconcile = true } },
                            onEdit = { if (!batchBusy) { exitSelectionMode(); revealedTxId = null; onEditAccount(account.id) } },
                        )
                    }
                    item(key = "acc_detail_section") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = JadeSpacing.xs, start = JadeSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("账户流水（${accountTxs.size} 笔）", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (accountTxs.isNotEmpty() && !inSelectionMode) {
                                TextButton(
                                    onClick = { revealedTxId = null; detailTxId = null; selectedIds = emptySet(); selectionModeActive = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                ) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("多选", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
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
                                    key(tx.id) {
                                        SwipeableTransactionRow(
                                            transaction = tx,
                                            category = tx.categoryId?.let { state.categoriesById[it] },
                                            account = tx.accountId?.let { state.accountsById[it] },
                                            toAccount = tx.toAccountId?.let { state.accountsById[it] },
                                            zoneId = viewModel.zoneId,
                                            privacyMask = privacyMask,
                                            refundedCents = accountDetail.refundedByOriginalId[tx.id] ?: 0L,
                                            isOrphanedRefund = isOrphanedAccountRefund(tx, accountDetail.existingRefundParentIds),
                                            showFullDate = true,
                                            selectionMode = inSelectionMode,
                                            selected = tx.id in activeSelectedIds,
                                            isRevealed = activeRevealedTxId == tx.id,
                                            hasOtherRevealedRow = activeRevealedTxId != null && activeRevealedTxId != tx.id,
                                            onRevealChange = { open -> revealedTxId = if (open) tx.id else if (revealedTxId == tx.id) null else revealedTxId },
                                            onCloseAnyRevealed = { revealedTxId = null },
                                            onClick = {
                                                if (inSelectionMode) {
                                                    if (!batchBusy) selectedIds = toggleSingleTransactionSelection(activeSelectedIds, tx.id, allVisibleIds)
                                                } else {
                                                    detailTxId = tx.id
                                                }
                                            },
                                            onLongClick = {
                                                if (!batchBusy) {
                                                    revealedTxId = null; detailTxId = null; selectionModeActive = true
                                                    selectedIds = toggleSingleTransactionSelection(activeSelectedIds, tx.id, allVisibleIds)
                                                }
                                            },
                                            onSwipeEdit = { onEditTx(tx.id) },
                                            onSwipeDelete = { deleteWithUndo(tx.id) },
                                        )
                                        if (idx < accountTxs.lastIndex) PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        QingJianSnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 12.dp),
        )
    }

    val appLocked = LocalAppLocked.current
    val detailTx = detailTxId?.let { id -> accountTxs.firstOrNull { it.id == id } }
    if (shouldShowInAppModal(appLocked = appLocked, requested = detailTx != null) && detailTx != null) {
        TransactionDetailSheet(
            transaction = detailTx,
            category = detailTx.categoryId?.let { state.categoriesById[it] },
            account = detailTx.accountId?.let { state.accountsById[it] },
            toAccount = detailTx.toAccountId?.let { state.accountsById[it] },
            refundedCents = accountDetail.refundedByOriginalId[detailTx.id] ?: 0L,
            originalTransaction = detailTx.refundOfId?.let { accountDetail.refundParentsById[it] },
            zoneId = viewModel.zoneId,
            privacyMask = privacyMask,
            onDismiss = { detailTxId = null },
            onEdit = { val id = detailTx.id; detailTxId = null; onEditTx(id) },
            onRefund = { val id = detailTx.id; detailTxId = null; onRefundTx(id) },
            onDelete = { val id = detailTx.id; detailTxId = null; deleteWithUndo(id) },
            onConfirmPosted = {
                val id = detailTx.id
                viewModel.updateTransactionReviewState(id, TransactionReviewState.POSTED) { res ->
                    detailTxId = null
                    res.onSuccess { showInfoSnackbar("已核对入账") }.onFailure { err -> showErrorSnackbar(viewModel.friendlyErrorMessage(err)) }
                }
            },
        )
    }
    if (shouldShowInAppModal(appLocked = appLocked, requested = showBatchDeleteConfirm && activeSelectedIds.isNotEmpty())) {
        AlertDialog(
            onDismissRequest = { if (!batchBusy) showBatchDeleteConfirm = false },
            title = { Text("删除所选账单") },
            text = { Text(formatBatchDeleteDialogMessage(activeSelectedIds.size, selectedCrossLedgerCount)) },
            dismissButton = { TextButton(enabled = !batchBusy, onClick = { showBatchDeleteConfirm = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !batchBusy,
                    onClick = {
                        if (batchBusy) return@TextButton
                        val targets = activeSelectedIds
                        batchBusy = true
                        viewModel.deleteTransactionsBatch(targets) { res ->
                            batchBusy = false; showBatchDeleteConfirm = false
                            res.onSuccess { count ->
                                exitSelectionMode()
                                if (count > 0) showInfoSnackbar(formatBatchDeleteSuccessMessage(count))
                            }.onFailure { err -> showErrorSnackbar(viewModel.friendlyErrorMessage(err)) }
                        }
                    },
                ) { Text(if (batchBusy) "删除中..." else "删除", color = LocalJadeColors.current.expense) }
            },
        )
    }
    if (shouldShowInAppModal(appLocked = appLocked, requested = showReconcile && account != null) && account != null) {
        ReconcileAccountDialog(
            account = account, errorMessage = reconcileError, submitting = reconciling,
            onClearError = { reconcileError = null },
            onDismiss = { if (!reconciling) { reconcileError = null; showReconcile = false } },
            onConfirm = { actualCents, mode, note ->
                if (reconciling) return@ReconcileAccountDialog
                reconciling = true; reconcileError = null
                viewModel.reconcileAccount(account.id, actualCents, mode, note = note, surfaceGlobalError = false) { result ->
                    reconciling = false
                    result.onSuccess { reconcileError = null; showReconcile = false }
                        .onFailure { err -> reconcileError = viewModel.friendlyErrorMessage(err) }
                }
            },
        )
    }
}

@Composable
private fun AccountOverviewCard(account: Account, privacyMask: Boolean, onReconcile: () -> Unit, onEdit: () -> Unit) {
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
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ClampedFontScale(1.15f) {
                        Text(formatDisplayMoney(account.balanceCents, privacyMask), style = MoneyHero, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                    }
                }
            }
            if (account.accountType == AccountType.LIABILITY && creditLimit != null && creditLimit > 0L) {
                val usedCents = account.balanceCents.coerceAtLeast(0L)
                val ratio = (usedCents.toFloat() / creditLimit.toFloat()).coerceIn(0f, 1f)
                val pct = ((usedCents * 100L) / creditLimit).coerceIn(0L, 999L)
                val availableCents = (creditLimit - usedCents).coerceAtLeast(0L)
                val fillColor = when { ratio >= 0.85f -> jade.expense; ratio >= 0.60f -> jade.refund; else -> MaterialTheme.colorScheme.primary }
                Spacer(modifier = Modifier.height(JadeSpacing.md))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("额度已用 ${if (privacyMask) "••%" else "$pct%"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("可用 ${formatDisplayMoney(availableCents, privacyMask)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Box(modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    if (ratio > 0f) Box(modifier = Modifier.fillMaxHeight().fillMaxWidth(ratio.coerceAtLeast(0.02f)).clip(CircleShape).background(fillColor))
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
                    Spacer(modifier = Modifier.width(6.dp)); Text("一键对账")
                }
                OutlinedButton(
                    onClick = onEdit, shape = CircleShape,
                    border = BorderStroke(JadeRadii.hairline, MaterialTheme.colorScheme.outline), modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp)); Text("编辑 / 改名")
                }
            }
        }
    }
}

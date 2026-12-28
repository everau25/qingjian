/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.ui.components.DayGroupSkeletonCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.QingJianSnackbarHost
import com.evenau25.qingjian.ui.components.RootRecoveryBanner
import com.evenau25.qingjian.ui.components.SummarySkeletonCard
import com.evenau25.qingjian.ui.components.SwipeableTransactionRow
import com.evenau25.qingjian.ui.components.reconcileRevealedRowId
import com.evenau25.qingjian.ui.components.shouldCollapseRevealedRowOnScroll
import com.evenau25.qingjian.ui.components.shouldShowHomeRootRecoveryBanner
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.lock.shouldShowInAppModal
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.time.YearMonth

/** Primary 明细 tab displaying monthly summary, inline filters, and day-grouped receipt cards. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    state: MainUiState,
    viewModel: LedgerViewModel,
    rootHealthy: Boolean?,
    bottomContentPadding: Dp,
    onOpenMine: () -> Unit,
    onOpenRootCenter: () -> Unit,
    onOpenBudgets: () -> Unit = {},
    onOpenImport: () -> Unit,
    onOpenAdd: () -> Unit,
    onEditTx: (Long) -> Unit,
    onRefundTx: (Long) -> Unit,
) {
    var searchExpanded by rememberSaveable { mutableStateOf(state.activeFilter.isActive) }
    val selectionScope = selectionScopeOf(state)
    var lastSelectionScope by remember { mutableStateOf(selectionScope) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var revealedTxId by remember { mutableStateOf<Long?>(null) }
    var detailTxId by remember { mutableStateOf<Long?>(null) }
    var showLedgerPicker by remember { mutableStateOf(false) }
    var showMonthPicker by remember { mutableStateOf(false) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var lastHandledError by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val activeSelectedIds = reconcileSelectionOnScopeChange(lastSelectionScope, selectionScope, selectedIds)
    val inSelectionMode = activeSelectedIds.isNotEmpty()
    val searchActive = isHomeSearchActive(searchExpanded, state.activeFilter.isActive)
    val privacyMask = state.prefs.privacyMaskEnabled
    val allVisibleIds = remember(state.filteredMonthTransactions) {
        state.filteredMonthTransactions.mapTo(HashSet()) { it.id }
    }
    val activeRevealedTxId = reconcileRevealedRowId(revealedTxId, allVisibleIds, inSelectionMode)
    val selectedPendingReviewCount = remember(activeSelectedIds, state.allLedgerTransactions) {
        if (activeSelectedIds.isEmpty()) {
            0
        } else {
            state.allLedgerTransactions.count {
                it.id in activeSelectedIds && it.reviewState == TransactionReviewState.REVIEW
            }
        }
    }

    LaunchedEffect(selectionScope) {
        if (lastSelectionScope != selectionScope) {
            selectedIds = emptySet()
            revealedTxId = null
            showBatchDeleteConfirm = false
            lastSelectionScope = selectionScope
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (shouldCollapseRevealedRowOnScroll(listState.isScrollInProgress, revealedTxId != null)) {
            revealedTxId = null
        }
    }

    BackHandler(enabled = inSelectionMode || activeRevealedTxId != null || searchActive) {
        if (inSelectionMode) {
            selectedIds = emptySet()
            showBatchDeleteConfirm = false
        } else if (activeRevealedTxId != null) {
            revealedTxId = null
        } else {
            val next = resolveHomeSearchToggle(searchExpanded, state.activeFilter.isActive)
            searchExpanded = next.nextSearchExpanded
            if (next.shouldClearFilters) viewModel.clearFilters()
        }
    }

    fun showErrorSnackbar(rawMessage: String?) {
        val msg = resolveHomeErrorSnackbarMessage(rawMessage) ?: return
        lastHandledError = msg
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val res = snackbarHostState.showSnackbar(
                message = msg,
                actionLabel = "知道了",
                duration = SnackbarDuration.Long,
            )
            if (res == SnackbarResult.ActionPerformed) viewModel.clearError()
        }
    }

    LaunchedEffect(state.errorMessage) {
        val msg = resolveHomeErrorSnackbarMessage(state.errorMessage)
        if (msg == null) {
            lastHandledError = null
            return@LaunchedEffect
        }
        if (!shouldShowHomeErrorEffectSnackbar(msg, lastHandledError)) return@LaunchedEffect
        lastHandledError = msg
        snackbarHostState.currentSnackbarData?.dismiss()
        val res = snackbarHostState.showSnackbar(
            message = msg,
            actionLabel = "知道了",
            duration = SnackbarDuration.Long,
        )
        if (res == SnackbarResult.ActionPerformed) viewModel.clearError()
    }

    fun deleteWithUndo(txId: Long) {
        if (revealedTxId == txId) revealedTxId = null
        viewModel.deleteTransactionWithUndo(
            txId = txId,
            onFailure = { showErrorSnackbar(viewModel.friendlyErrorMessage(it)) },
        ) { deleted ->
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val res = snackbarHostState.showSnackbar(
                    message = "已移入回收站（保留 30 天）",
                    actionLabel = "撤销",
                    duration = SnackbarDuration.Long,
                )
                if (res == SnackbarResult.ActionPerformed) viewModel.restoreDeletedTransaction(deleted)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (inSelectionMode) {
                MultiSelectTopBar(
                    selectedCount = activeSelectedIds.size,
                    allSelected = allVisibleIds.isNotEmpty() && activeSelectedIds.containsAll(allVisibleIds),
                    onClose = { selectedIds = emptySet(); showBatchDeleteConfirm = false },
                    onToggleSelectAll = {
                        selectedIds = if (activeSelectedIds.containsAll(allVisibleIds)) emptySet() else allVisibleIds
                    },
                    onDeleteSelected = { showBatchDeleteConfirm = true },
                    pendingReviewSelectedCount = selectedPendingReviewCount,
                    onConfirmSelectedPosted = {
                        val targets = activeSelectedIds
                        viewModel.confirmTransactionsPostedBatch(targets) { res ->
                            res.onSuccess { count ->
                                selectedIds = emptySet()
                                if (count > 0) {
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar("已确认 $count 笔待核对账单入账")
                                    }
                                }
                            }.onFailure { err ->
                                showErrorSnackbar(viewModel.friendlyErrorMessage(err))
                            }
                        }
                    },
                )
            } else {
                HomeTopBar(
                    ledgerName = state.activeLedger?.name ?: "日常账本",
                    ledgerIconKey = state.activeLedger?.iconKey,
                    month = state.selectedMonth,
                    searchActive = searchActive,
                    rootHealthy = rootHealthy,
                    onLedgerClick = { showLedgerPicker = true },
                    onPrevMonth = { viewModel.shiftMonth(-1) },
                    onNextMonth = { viewModel.shiftMonth(1) },
                    onMonthLabelClick = { showMonthPicker = true },
                    onToggleSearch = {
                        val next = resolveHomeSearchToggle(searchExpanded, state.activeFilter.isActive)
                        searchExpanded = next.nextSearchExpanded
                        if (next.shouldClearFilters) viewModel.clearFilters()
                    },
                    onOpenRootCenter = onOpenRootCenter,
                    onOpenMine = onOpenMine,
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = JadeSpacing.lg,
                    end = JadeSpacing.lg,
                    top = JadeSpacing.xs,
                    bottom = bottomContentPadding,
                ),
            ) {
                if (shouldShowHomeRootRecoveryBanner(
                        autoBookkeepingEnabled = state.prefs.autoBookkeepingEnabled,
                        rootHealthy = rootHealthy,
                        bankNotifyEnabled = state.prefs.bankNotifyEnabled,
                        hasEnabledBankNotifySources = state.prefs.enabledBankNotifyIds.isNotEmpty(),
                    )
                ) {
                    item(key = "home_root_recovery") {
                        RootRecoveryBanner(
                            onOpenRootCenter = onOpenRootCenter,
                            modifier = Modifier.padding(bottom = JadeSpacing.md),
                        )
                    }
                }
                if (state.errorMessage != null) {
                    item(key = "home_error") {
                        ErrorRetryCard(
                            message = state.errorMessage,
                            onRetry = viewModel::refresh,
                            onDismiss = viewModel::clearError,
                            modifier = Modifier.padding(bottom = JadeSpacing.md),
                        )
                    }
                }
                item(key = "home_filter") {
                    AnimatedVisibility(visible = searchActive && !inSelectionMode) {
                        HomeFilterBar(
                            state = state,
                            onQueryChange = viewModel::setSearchQuery,
                            onKindChange = viewModel::setFilterKind,
                            onAccountChange = viewModel::setFilterAccountId,
                            onCategoryChange = viewModel::setFilterCategoryId,
                            onAmountRangeChange = viewModel::setFilterAmountRange,
                            onClearAll = viewModel::clearFilters,
                            onReviewStateChange = viewModel::setFilterReviewState,
                            modifier = Modifier.padding(bottom = JadeSpacing.md),
                        )
                    }
                }
                if (!state.isLoaded) {
                    item(key = "home_skel_sum") { SummarySkeletonCard(Modifier.padding(bottom = JadeSpacing.md)) }
                    item(key = "home_skel_d1") { DayGroupSkeletonCard(modifier = Modifier.padding(bottom = JadeSpacing.md), rowCount = 3) }
                    item(key = "home_skel_d2") { DayGroupSkeletonCard(rowCount = 2) }
                    return@LazyColumn
                }
                item(key = "home_summary") {
                    HomeSummaryCard(
                        summary = state.homeSummary,
                        privacyMask = privacyMask,
                        onOpenBudgets = onOpenBudgets,
                        modifier = Modifier.padding(bottom = JadeSpacing.md),
                    )
                }
                if (!inSelectionMode &&
                    state.pendingReviewCount > 0 &&
                    state.filterReviewState != TransactionReviewState.REVIEW
                ) {
                    item(key = "home_pending_review") {
                        PendingReviewBanner(
                            count = state.pendingReviewCount,
                            onClick = {
                                viewModel.focusPendingReview()
                                searchExpanded = true
                            },
                            modifier = Modifier.padding(bottom = JadeSpacing.md),
                        )
                    }
                }
                if (state.homeDayGroups.isEmpty()) {
                    item(key = "home_empty") {
                        HomeEmptySection(
                            state = state,
                            onOpenAdd = onOpenAdd,
                            onOpenRootCenter = onOpenRootCenter,
                            onOpenImport = onOpenImport,
                            onJumpCurrentMonth = { viewModel.setMonth(YearMonth.from(state.today)) },
                            onClearFilters = viewModel::clearFilters,
                        )
                    }
                    return@LazyColumn
                }
                for (group in state.homeDayGroups) {
                    stickyHeader(key = homeDayStickyHeaderKey(group.date)) {
                        DayStickyHeader(group = group, today = state.today, privacyMask = privacyMask)
                    }
                    item(key = "day_card_${group.date}") {
                        PaperCard(modifier = Modifier.padding(bottom = JadeSpacing.md)) {
                            group.transactions.forEachIndexed { index, tx ->
                                key(tx.id) {
                                    val isOrphan = tx.refundOfId != null && tx.refundOfId !in state.existingTxIds
                                    SwipeableTransactionRow(
                                        transaction = tx,
                                        category = tx.categoryId?.let { state.categoriesById[it] },
                                        account = tx.accountId?.let { state.accountsById[it] },
                                        toAccount = tx.toAccountId?.let { state.accountsById[it] },
                                        zoneId = viewModel.zoneId,
                                        privacyMask = privacyMask,
                                        refundedCents = state.refundedByOriginalId[tx.id] ?: 0L,
                                        isOrphanedRefund = isOrphan,
                                        selectionMode = inSelectionMode,
                                        selected = tx.id in activeSelectedIds,
                                        isRevealed = activeRevealedTxId == tx.id,
                                        hasOtherRevealedRow = activeRevealedTxId != null && activeRevealedTxId != tx.id,
                                        onRevealChange = { open ->
                                            revealedTxId = when {
                                                open -> tx.id
                                                revealedTxId == tx.id -> null
                                                else -> revealedTxId
                                            }
                                        },
                                        onCloseAnyRevealed = { revealedTxId = null },
                                        onClick = {
                                            if (inSelectionMode) {
                                                selectedIds = if (tx.id in activeSelectedIds) activeSelectedIds - tx.id else activeSelectedIds + tx.id
                                            } else {
                                                detailTxId = tx.id
                                            }
                                        },
                                        onLongClick = {
                                            selectedIds = if (tx.id in activeSelectedIds) activeSelectedIds - tx.id else activeSelectedIds + tx.id
                                        },
                                        onSwipeEdit = { onEditTx(tx.id) },
                                        onSwipeDelete = { deleteWithUndo(tx.id) },
                                    )
                                    if (index < group.transactions.lastIndex) {
                                        PaperHairlineDivider(startIndent = 70.dp, endIndent = JadeSpacing.lg)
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
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottomContentPadding.coerceAtLeast(16.dp)),
        )
    }

    val appLocked = LocalAppLocked.current
    val detailTx = detailTxId?.let { id -> state.allLedgerTransactions.firstOrNull { it.id == id } }
    if (shouldShowInAppModal(appLocked = appLocked, requested = detailTx != null) && detailTx != null) {
        val original = detailTx.refundOfId?.let { orig -> state.allLedgerTransactions.firstOrNull { it.id == orig } }
        TransactionDetailSheet(
            transaction = detailTx,
            category = detailTx.categoryId?.let { state.categoriesById[it] },
            account = detailTx.accountId?.let { state.accountsById[it] },
            toAccount = detailTx.toAccountId?.let { state.accountsById[it] },
            refundedCents = state.refundedByOriginalId[detailTx.id] ?: 0L,
            originalTransaction = original,
            zoneId = viewModel.zoneId,
            privacyMask = privacyMask,
            onDismiss = { detailTxId = null },
            onEdit = { val id = detailTx.id; detailTxId = null; onEditTx(id) },
            onRefund = { val id = detailTx.id; detailTxId = null; onRefundTx(id) },
            onDelete = { val id = detailTx.id; detailTxId = null; deleteWithUndo(id) },
            onConfirmPosted = {
                val id = detailTx.id
                viewModel.updateTransactionReviewState(id, TransactionReviewState.POSTED) { res ->
                    res.onSuccess {
                        detailTxId = null
                        scope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar("已核对入账")
                        }
                    }.onFailure { err ->
                        detailTxId = null
                        showErrorSnackbar(viewModel.friendlyErrorMessage(err))
                    }
                }
            },
        )
    }
    if (shouldShowInAppModal(appLocked = appLocked, requested = showLedgerPicker)) {
        LedgerPickerSheet(
            ledgers = state.ledgers,
            activeLedgerId = state.activeLedger?.id,
            onSelect = { viewModel.selectLedger(it.id); showLedgerPicker = false },
            onDismiss = { showLedgerPicker = false },
        )
    }
    if (shouldShowInAppModal(appLocked = appLocked, requested = showMonthPicker)) {
        YearMonthPickerDialog(
            initialMonth = state.selectedMonth,
            onConfirm = { viewModel.setMonth(it); showMonthPicker = false },
            onDismiss = { showMonthPicker = false },
        )
    }
    if (shouldShowInAppModal(appLocked = appLocked, requested = showBatchDeleteConfirm && activeSelectedIds.isNotEmpty())) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("删除所选账单") },
            text = { Text("确定删除已选中的 ${activeSelectedIds.size} 笔账单吗？关联账户余额将同步回滚。") },
            dismissButton = { TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        val targets = activeSelectedIds
                        showBatchDeleteConfirm = false
                        viewModel.deleteTransactionsBatch(targets) { res ->
                            res.onSuccess { selectedIds = emptySet() }
                                .onFailure { err -> showErrorSnackbar(viewModel.friendlyErrorMessage(err)) }
                        }
                    },
                ) { Text("删除", color = LocalJadeColors.current.expense) }
            },
        )
    }
}

internal fun resolveHomeErrorSnackbarMessage(errorMessage: String?): String? =
    errorMessage?.trim()?.takeIf { it.isNotEmpty() }

internal fun shouldShowHomeErrorEffectSnackbar(
    incomingError: String?,
    lastHandledError: String?,
): Boolean {
    val normalized = resolveHomeErrorSnackbarMessage(incomingError) ?: return false
    return normalized != lastHandledError
}

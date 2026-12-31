/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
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
import com.evenau25.qingjian.ui.components.TransactionMultiSelectBar
import com.evenau25.qingjian.ui.components.countSelectedPendingReview
import com.evenau25.qingjian.ui.components.extractTodayTransactionIds
import com.evenau25.qingjian.ui.components.formatBatchDeleteDialogMessage
import com.evenau25.qingjian.ui.components.formatBatchDeleteSuccessMessage
import com.evenau25.qingjian.ui.components.isAllVisibleSelected
import com.evenau25.qingjian.ui.components.isExactTodaySelection
import com.evenau25.qingjian.ui.components.reconcileRevealedRowId
import com.evenau25.qingjian.ui.components.reconcileVisibleSelection
import com.evenau25.qingjian.ui.components.shouldCollapseRevealedRowOnScroll
import com.evenau25.qingjian.ui.components.shouldShowHomeRootRecoveryBanner
import com.evenau25.qingjian.ui.components.toggleSelectAllVisible
import com.evenau25.qingjian.ui.components.toggleSelectToday
import com.evenau25.qingjian.ui.components.toggleSingleTransactionSelection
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
    var selectionModeActive by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var revealedTxId by remember { mutableStateOf<Long?>(null) }
    var detailTxId by remember { mutableStateOf<Long?>(null) }
    var showLedgerPicker by remember { mutableStateOf(false) }
    var showMonthPicker by remember { mutableStateOf(false) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var batchBusy by remember { mutableStateOf(false) }
    var lastHandledError by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val searchActive = isHomeSearchActive(searchExpanded, state.activeFilter.isActive)
    val privacyMask = state.prefs.privacyMaskEnabled
    val allVisibleIds = remember(state.filteredMonthTransactions) { state.filteredMonthTransactions.mapTo(HashSet()) { it.id } }
    val todayVisibleIds = remember(state.filteredMonthTransactions, state.today, viewModel.zoneId) {
        extractTodayTransactionIds(state.filteredMonthTransactions, state.today, viewModel.zoneId)
    }
    val scopeMatches = lastSelectionScope == selectionScope
    val scopeSelectedIds = reconcileSelectionOnScopeChange(lastSelectionScope, selectionScope, selectedIds)
    val reconciledSelection = reconcileVisibleSelection(selectionModeActive && scopeMatches, scopeSelectedIds, allVisibleIds)
    val inSelectionMode = reconciledSelection.selectionModeActive
    val activeSelectedIds = reconciledSelection.selectedIds
    val activeRevealedTxId = reconcileRevealedRowId(revealedTxId, allVisibleIds, inSelectionMode)
    val selectedPendingReviewCount = remember(state.filteredMonthTransactions, activeSelectedIds) {
        countSelectedPendingReview(state.filteredMonthTransactions, activeSelectedIds)
    }

    fun exitSelectionMode() { selectionModeActive = false; selectedIds = emptySet(); showBatchDeleteConfirm = false }

    fun showInfoSnackbar(message: String) {
        scope.launch { snackbarHostState.currentSnackbarData?.dismiss(); snackbarHostState.showSnackbar(message) }
    }

    LaunchedEffect(selectionScope) {
        if (lastSelectionScope != selectionScope) {
            exitSelectionMode(); revealedTxId = null; lastSelectionScope = selectionScope
        }
    }

    LaunchedEffect(allVisibleIds) {
        if (allVisibleIds.isEmpty()) {
            exitSelectionMode()
        } else {
            val pruned = selectedIds.intersect(allVisibleIds)
            if (pruned != selectedIds) selectedIds = pruned
            if (pruned.isEmpty() || activeSelectedIds.isEmpty()) showBatchDeleteConfirm = false
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (shouldCollapseRevealedRowOnScroll(listState.isScrollInProgress, revealedTxId != null)) revealedTxId = null
    }

    BackHandler(enabled = inSelectionMode || activeRevealedTxId != null || searchActive) {
        if (inSelectionMode) {
            if (!batchBusy) exitSelectionMode()
        } else if (activeRevealedTxId != null) {
            revealedTxId = null
        } else {
            val next = resolveHomeSearchToggle(searchExpanded, state.activeFilter.isActive)
            searchExpanded = next.nextSearchExpanded
            if (next.shouldClearFilters) viewModel.clearFilters()
        }
    }

    suspend fun presentErrorSnackbar(msg: String) {
        snackbarHostState.currentSnackbarData?.dismiss()
        val res = snackbarHostState.showSnackbar(msg, actionLabel = "知道了", duration = SnackbarDuration.Long)
        if (res == SnackbarResult.ActionPerformed) viewModel.clearError()
    }

    fun showErrorSnackbar(rawMessage: String?) {
        val msg = resolveHomeErrorSnackbarMessage(rawMessage) ?: return
        lastHandledError = msg
        scope.launch { presentErrorSnackbar(msg) }
    }

    LaunchedEffect(state.errorMessage) {
        val msg = resolveHomeErrorSnackbarMessage(state.errorMessage)
        if (msg == null) { lastHandledError = null; return@LaunchedEffect }
        if (!shouldShowHomeErrorEffectSnackbar(msg, lastHandledError)) return@LaunchedEffect
        lastHandledError = msg
        presentErrorSnackbar(msg)
    }

    fun deleteWithUndo(txId: Long) {
        if (revealedTxId == txId) revealedTxId = null
        viewModel.deleteTransactionWithUndo(txId = txId, onFailure = { showErrorSnackbar(viewModel.friendlyErrorMessage(it)) }) { deleted ->
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val res = snackbarHostState.showSnackbar("已移入回收站（保留 30 天）", actionLabel = "撤销", duration = SnackbarDuration.Long)
                if (res == SnackbarResult.ActionPerformed) {
                    viewModel.restoreDeletedTransaction(deleted, onResult = { r -> r.onFailure { showErrorSnackbar(viewModel.friendlyErrorMessage(it)) } })
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (inSelectionMode) {
                TransactionMultiSelectBar(
                    selectedCount = activeSelectedIds.size,
                    todayCount = todayVisibleIds.size,
                    totalCount = allVisibleIds.size,
                    todaySelected = isExactTodaySelection(activeSelectedIds, todayVisibleIds),
                    allSelected = isAllVisibleSelected(activeSelectedIds, allVisibleIds),
                    onClose = { if (!batchBusy) exitSelectionMode() },
                    onToggleSelectToday = { selectedIds = toggleSelectToday(activeSelectedIds, todayVisibleIds) },
                    onToggleSelectAll = { selectedIds = toggleSelectAllVisible(activeSelectedIds, allVisibleIds) },
                    onClearSelection = { selectedIds = emptySet() },
                    onDeleteSelected = { if (activeSelectedIds.isNotEmpty() && !batchBusy) showBatchDeleteConfirm = true },
                    pendingReviewSelectedCount = selectedPendingReviewCount,
                    onConfirmSelectedPosted = {
                        if (!batchBusy && activeSelectedIds.isNotEmpty()) {
                            val targets = activeSelectedIds
                            batchBusy = true
                            viewModel.confirmTransactionsPostedBatch(targets) { res ->
                                batchBusy = false
                                res.onSuccess { count ->
                                    exitSelectionMode()
                                    if (count > 0) showInfoSnackbar("已确认 $count 笔待核对账单入账")
                                }.onFailure { err ->
                                    showErrorSnackbar(viewModel.friendlyErrorMessage(err))
                                }
                            }
                        }
                    },
                    busy = batchBusy,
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
                contentPadding = PaddingValues(start = JadeSpacing.lg, end = JadeSpacing.lg, top = JadeSpacing.xs, bottom = bottomContentPadding),
            ) {
                if (shouldShowHomeRootRecoveryBanner(
                        autoBookkeepingEnabled = state.prefs.autoBookkeepingEnabled,
                        rootHealthy = rootHealthy,
                        bankNotifyEnabled = state.prefs.bankNotifyEnabled,
                        hasEnabledBankNotifySources = state.prefs.enabledBankNotifyIds.isNotEmpty(),
                    )
                ) {
                    item(key = "home_root_recovery") {
                        RootRecoveryBanner(onOpenRootCenter = onOpenRootCenter, modifier = Modifier.padding(bottom = JadeSpacing.md))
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
                if (!inSelectionMode && state.pendingReviewCount > 0 && state.filterReviewState != TransactionReviewState.REVIEW) {
                    item(key = "home_pending_review") {
                        PendingReviewBanner(
                            count = state.pendingReviewCount,
                            onClick = { viewModel.focusPendingReview(); searchExpanded = true },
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
                                                if (!batchBusy) selectedIds = toggleSingleTransactionSelection(activeSelectedIds, tx.id, allVisibleIds)
                                            } else {
                                                detailTxId = tx.id
                                            }
                                        },
                                        onLongClick = {
                                            if (!batchBusy) {
                                                revealedTxId = null
                                                if (!inSelectionMode) {
                                                    selectionModeActive = true
                                                    selectedIds = setOf(tx.id)
                                                } else {
                                                    selectedIds = toggleSingleTransactionSelection(activeSelectedIds, tx.id, allVisibleIds)
                                                }
                                            }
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
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = bottomContentPadding.coerceAtLeast(16.dp)),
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
                        showInfoSnackbar("已核对入账")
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
            onDismissRequest = { if (!batchBusy) showBatchDeleteConfirm = false },
            title = { Text("删除所选账单") },
            text = { Text(formatBatchDeleteDialogMessage(activeSelectedIds.size)) },
            dismissButton = {
                TextButton(enabled = !batchBusy, onClick = { showBatchDeleteConfirm = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !batchBusy,
                    onClick = {
                        if (batchBusy || activeSelectedIds.isEmpty()) return@TextButton
                        val targets = activeSelectedIds
                        batchBusy = true
                        viewModel.deleteTransactionsBatch(targets) { res ->
                            batchBusy = false
                            showBatchDeleteConfirm = false
                            res.onSuccess { deletedCount ->
                                exitSelectionMode()
                                if (deletedCount > 0) showInfoSnackbar(formatBatchDeleteSuccessMessage(deletedCount))
                            }.onFailure { err ->
                                showErrorSnackbar(viewModel.friendlyErrorMessage(err))
                            }
                        }
                    },
                ) { Text("删除", color = LocalJadeColors.current.expense.copy(alpha = if (batchBusy) 0.38f else 1f)) }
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

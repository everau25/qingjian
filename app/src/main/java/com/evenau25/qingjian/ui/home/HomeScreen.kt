/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.EventNote
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.ui.components.DayGroupSkeletonCard
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.ErrorRetryCard
import com.evenau25.qingjian.ui.components.MineEntryButton
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.components.PaperHairlineDivider
import com.evenau25.qingjian.ui.components.SummarySkeletonCard
import com.evenau25.qingjian.ui.components.SwipeableTransactionRow
import com.evenau25.qingjian.ui.state.DayGroup
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDayHeader
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import com.evenau25.qingjian.ui.state.formatMonthLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import kotlinx.coroutines.launch
import java.time.LocalDate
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
    onOpenImport: () -> Unit,
    onOpenAdd: () -> Unit,
    onEditTx: (Long) -> Unit,
    onRefundTx: (Long) -> Unit,
) {
    var searchExpanded by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var detailTxId by remember { mutableStateOf<Long?>(null) }
    var showLedgerPicker by remember { mutableStateOf(false) }
    var showMonthPicker by remember { mutableStateOf(false) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val inSelectionMode = selectedIds.isNotEmpty()
    val privacyMask = state.prefs.privacyMaskEnabled
    val allVisibleIds = remember(state.filteredMonthTransactions) {
        state.filteredMonthTransactions.mapTo(HashSet()) { it.id }
    }

    BackHandler(enabled = inSelectionMode || searchExpanded) {
        if (inSelectionMode) {
            selectedIds = emptySet()
        } else {
            searchExpanded = false
            viewModel.clearFilters()
        }
    }

    fun deleteWithUndo(txId: Long) {
        viewModel.deleteTransactionWithUndo(txId) { deleted ->
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val res = snackbarHostState.showSnackbar(
                    message = "已删除账单",
                    actionLabel = "撤销",
                    duration = SnackbarDuration.Short,
                )
                if (res == SnackbarResult.ActionPerformed) viewModel.restoreDeletedTransaction(deleted)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (inSelectionMode) {
                MultiSelectTopBar(
                    selectedCount = selectedIds.size,
                    allSelected = allVisibleIds.isNotEmpty() && selectedIds.containsAll(allVisibleIds),
                    onClose = { selectedIds = emptySet() },
                    onToggleSelectAll = {
                        selectedIds = if (selectedIds.containsAll(allVisibleIds)) emptySet() else allVisibleIds
                    },
                    onDeleteSelected = { showBatchDeleteConfirm = true },
                )
            } else {
                HomeTopBar(
                    ledgerName = state.activeLedger?.name ?: "日常账本",
                    month = state.selectedMonth,
                    searchActive = searchExpanded || state.activeFilter.isActive,
                    rootHealthy = rootHealthy,
                    onLedgerClick = { showLedgerPicker = true },
                    onPrevMonth = { viewModel.shiftMonth(-1) },
                    onNextMonth = { viewModel.shiftMonth(1) },
                    onMonthLabelClick = { showMonthPicker = true },
                    onToggleSearch = {
                        searchExpanded = !searchExpanded
                        if (!searchExpanded && state.activeFilter.isActive) viewModel.clearFilters()
                    },
                    onOpenMine = onOpenMine,
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = JadeSpacing.lg,
                    end = JadeSpacing.lg,
                    top = JadeSpacing.xs,
                    bottom = bottomContentPadding,
                ),
            ) {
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
                    AnimatedVisibility(visible = searchExpanded && !inSelectionMode) {
                        HomeFilterBar(
                            state = state,
                            onQueryChange = viewModel::setSearchQuery,
                            onKindChange = viewModel::setFilterKind,
                            onAccountChange = viewModel::setFilterAccountId,
                            onCategoryChange = viewModel::setFilterCategoryId,
                            onAmountRangeChange = viewModel::setFilterAmountRange,
                            onClearAll = viewModel::clearFilters,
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
                        modifier = Modifier.padding(bottom = JadeSpacing.md),
                    )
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
                    stickyHeader(key = "day_header_${group.date}_${state.viewKey}") {
                        DayStickyHeader(group = group, today = state.today, privacyMask = privacyMask)
                    }
                    item(key = "day_card_${group.date}") {
                        PaperCard(modifier = Modifier.padding(bottom = JadeSpacing.md)) {
                            group.transactions.forEachIndexed { index, tx ->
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
                                    selected = tx.id in selectedIds,
                                    onClick = {
                                        if (inSelectionMode) {
                                            selectedIds = if (tx.id in selectedIds) selectedIds - tx.id else selectedIds + tx.id
                                        } else {
                                            detailTxId = tx.id
                                        }
                                    },
                                    onLongClick = {
                                        selectedIds = if (tx.id in selectedIds) selectedIds - tx.id else selectedIds + tx.id
                                    },
                                    onSwipeEdit = { onEditTx(tx.id) },
                                    onSwipeDelete = { deleteWithUndo(tx.id) },
                                )
                                if (index < group.transactions.lastIndex) {
                                    PaperHairlineDivider(startIndent = 68.dp, endIndent = JadeSpacing.lg)
                                }
                            }
                        }
                    }
                }
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottomContentPadding.coerceAtLeast(16.dp)),
        )
    }

    val detailTx = detailTxId?.let { id -> state.allLedgerTransactions.firstOrNull { it.id == id } }
    if (detailTx != null) {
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
        )
    }
    if (showLedgerPicker) {
        LedgerPickerSheet(
            ledgers = state.ledgers,
            activeLedgerId = state.activeLedger?.id,
            onSelect = { viewModel.selectLedger(it.id); showLedgerPicker = false },
            onDismiss = { showLedgerPicker = false },
        )
    }
    if (showMonthPicker) {
        YearMonthPickerDialog(
            initialMonth = state.selectedMonth,
            onConfirm = { viewModel.setMonth(it); showMonthPicker = false },
            onDismiss = { showMonthPicker = false },
        )
    }
    if (showBatchDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("删除所选账单") },
            text = { Text("确定删除已选中的 ${selectedIds.size} 笔账单吗？关联账户余额将同步回滚。") },
            dismissButton = { TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        val targets = selectedIds
                        showBatchDeleteConfirm = false
                        viewModel.deleteTransactionsBatch(targets) { if (it.isSuccess) selectedIds = emptySet() }
                    },
                ) { Text("删除", color = LocalJadeColors.current.expense) }
            },
        )
    }
}

@Composable
private fun HomeTopBar(
    ledgerName: String,
    month: YearMonth,
    searchActive: Boolean,
    rootHealthy: Boolean?,
    onLedgerClick: () -> Unit,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onMonthLabelClick: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenMine: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = JadeSpacing.lg, end = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onLedgerClick,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(JadeRadii.hairline, LocalJadeColors.current.hairline),
        ) {
            Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = ledgerName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "切换账本", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        IconButton(onClick = onPrevMonth, modifier = Modifier.size(34.dp)) { Icon(Icons.Rounded.ChevronLeft, contentDescription = "上个月", modifier = Modifier.size(20.dp)) }
        Text(
            text = "${month.year}.${month.monthValue.toString().padStart(2, '0')}",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onMonthLabelClick).padding(horizontal = 4.dp, vertical = 6.dp),
        )
        IconButton(onClick = onNextMonth, modifier = Modifier.size(34.dp)) { Icon(Icons.Rounded.ChevronRight, contentDescription = "下个月", modifier = Modifier.size(20.dp)) }
        IconButton(onClick = onToggleSearch, modifier = Modifier.size(44.dp)) {
            Icon(
                imageVector = if (searchActive) Icons.Rounded.Close else Icons.Rounded.Search,
                contentDescription = "搜索账单",
                tint = if (searchActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
        MineEntryButton(rootHealthy = rootHealthy, onClick = onOpenMine)
    }
}

@Composable
private fun MultiSelectTopBar(
    selectedCount: Int,
    allSelected: Boolean,
    onClose: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onDeleteSelected: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(horizontal = JadeSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = "退出多选")
        }
        Text("已选 $selectedCount 项", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = onToggleSelectAll) { Text(if (allSelected) "取消全选" else "全选") }
        IconButton(onClick = onDeleteSelected, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除选中", tint = LocalJadeColors.current.expense)
        }
    }
}

@Composable
private fun DayStickyHeader(group: DayGroup, today: LocalDate, privacyMask: Boolean) {
    val parts = buildList {
        if (group.netExpenseCents > 0L) add("支 ${formatDisplayMoney(group.netExpenseCents, privacyMask)}")
        if (group.totalIncomeCents > 0L) add("收 ${formatDisplayMoney(group.totalIncomeCents, privacyMask)}")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .height(34.dp)
            .padding(horizontal = JadeSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = formatDayHeader(group.date, today),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (parts.isNotEmpty()) {
            Text(
                text = parts.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun HomeEmptySection(
    state: MainUiState,
    onOpenAdd: () -> Unit,
    onOpenRootCenter: () -> Unit,
    onOpenImport: () -> Unit,
    onJumpCurrentMonth: () -> Unit,
    onClearFilters: () -> Unit,
) {
    when {
        !state.hasAnyLedgerTransactions && !state.activeFilter.isActive -> EmptyStateCard(
            icon = Icons.AutoMirrored.Rounded.ReceiptLong,
            title = "还没有第一笔账单",
            subtitle = "所有数据 100% 存储在本地离线，轻点开始记录每一笔收支。",
            primaryActionLabel = "记一笔",
            onPrimaryAction = onOpenAdd,
            secondaryActions = listOf("开启纯 Root 自动记账" to onOpenRootCenter, "导入旧账单 CSV" to onOpenImport),
        )
        state.activeFilter.isActive -> EmptyStateCard(
            icon = Icons.Rounded.SearchOff,
            title = "未找到匹配账单",
            subtitle = "尝试放宽关键词或筛选条件。",
            primaryActionLabel = "清除筛选",
            onPrimaryAction = onClearFilters,
        )
        else -> EmptyStateCard(
            icon = Icons.AutoMirrored.Rounded.EventNote,
            title = "${formatMonthLabel(state.selectedMonth)}暂无账单",
            subtitle = "可以切换回本月查看，或补记一笔账单。",
            primaryActionLabel = "回到本月",
            onPrimaryAction = onJumpCurrentMonth,
            secondaryActions = listOf("补记一笔" to onOpenAdd),
        )
    }
}

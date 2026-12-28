/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.EventNote
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.evenau25.qingjian.R
import com.evenau25.qingjian.ui.components.EmptyStateCard
import com.evenau25.qingjian.ui.components.PaperCard
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.TransactionFilter
import com.evenau25.qingjian.ui.state.formatMonthLabel
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.JadeSpacing
import com.evenau25.qingjian.ui.theme.LocalJadeColors
import java.time.LocalDate
import java.time.YearMonth

/** Context key defining the visible Home list scope for multi-select membership. */
@Immutable
internal data class HomeSelectionScope(
    val activeLedgerId: Long?,
    val selectedMonth: YearMonth,
    val activeFilter: TransactionFilter,
)

internal fun selectionScopeOf(state: MainUiState): HomeSelectionScope = HomeSelectionScope(
    activeLedgerId = state.activeLedger?.id,
    selectedMonth = state.selectedMonth,
    activeFilter = state.activeFilter,
)

/** Stable per-date key for Home's sticky day header (decoupled from transient search/viewKey churn). */
internal fun homeDayStickyHeaderKey(date: LocalDate): String = "day_header_$date"

/**
 * Reconciles multi-select [selectedIds] when the active ledger, selected month, or filter changes.
 * Any scope transition clears selection immediately so off-screen transactions cannot be batch-deleted.
 */
internal fun reconcileSelectionOnScopeChange(
    previousScope: HomeSelectionScope,
    currentScope: HomeSelectionScope,
    selectedIds: Set<Long>,
): Set<Long> = if (previousScope == currentScope) selectedIds else emptySet()

/** Result of clicking the top-bar search/close icon or pressing Back while search is active. */
@Immutable
internal data class HomeSearchToggleResult(
    val nextSearchExpanded: Boolean,
    val shouldClearFilters: Boolean,
)

/** Whether the Home top bar should show the active `X` close icon (and keep the filter bar visible). */
internal fun isHomeSearchActive(
    searchExpanded: Boolean,
    hasActiveFilter: Boolean,
): Boolean = searchExpanded || hasActiveFilter

/**
 * Ensures the Home top-bar search/close icon visual and click action are 100% consistent:
 * - When the icon shows `X` ([isHomeSearchActive] == `true`), clicking ALWAYS collapses search and
 *   clears active filters (never unexpectedly expanding the search bar after tab switches).
 * - When the icon shows `Search`, clicking expands the search bar without touching filters.
 */
internal fun resolveHomeSearchToggle(
    searchExpanded: Boolean,
    hasActiveFilter: Boolean,
): HomeSearchToggleResult = if (isHomeSearchActive(searchExpanded, hasActiveFilter)) {
    HomeSearchToggleResult(
        nextSearchExpanded = false,
        shouldClearFilters = hasActiveFilter,
    )
} else {
    HomeSearchToggleResult(
        nextSearchExpanded = true,
        shouldClearFilters = false,
    )
}

@Composable
internal fun HomeEmptySection(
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
            illustrationRes = R.drawable.art_empty_ledger,
            title = "还没有第一笔账单",
            subtitle = "所有数据 100% 存储在本地离线，轻点开始记录每一笔收支。",
            primaryActionLabel = "记一笔",
            onPrimaryAction = onOpenAdd,
            secondaryActions = listOf("开启纯 Root 自动记账" to onOpenRootCenter, "导入旧账单 CSV" to onOpenImport),
        )
        state.activeFilter.isActive -> EmptyStateCard(
            icon = Icons.Rounded.SearchOff,
            illustrationRes = R.drawable.art_empty_search,
            title = "未找到匹配账单",
            subtitle = "尝试放宽关键词或筛选条件。",
            primaryActionLabel = "清除筛选",
            onPrimaryAction = onClearFilters,
        )
        else -> EmptyStateCard(
            icon = Icons.AutoMirrored.Rounded.EventNote,
            illustrationRes = R.drawable.art_empty_calendar,
            title = "${formatMonthLabel(state.selectedMonth)}暂无账单",
            subtitle = "可以切换回本月查看，或补记一笔账单。",
            primaryActionLabel = "回到本月",
            onPrimaryAction = onJumpCurrentMonth,
            secondaryActions = listOf("补记一笔" to onOpenAdd),
        )
    }
}

/** Restrained single-line Home banner surfacing pending `REVIEW` bills across the active ledger. */
@Composable
internal fun PendingReviewBanner(
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jade = LocalJadeColors.current
    PaperCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = JadeRadii.card,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = JadeSpacing.md, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.PendingActions,
                contentDescription = null,
                tint = jade.statusWarn,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "有 $count 笔账单待核对（暂未计入余额）",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "去核对",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                )
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

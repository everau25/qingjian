/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.components

import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Reconciled multi-select state strictly bounded to the currently visible transaction IDs. */
internal data class VisibleTransactionSelection(
    val selectionModeActive: Boolean,
    val selectedIds: Set<Long>,
)

/**
 * Extracts IDs of transactions whose [Transaction.occurredAtMs] falls on [today] in [zoneId].
 * Uses the exact local calendar date boundaries (`[startOfDay, nextStartOfDay)`).
 */
internal fun extractTodayTransactionIds(
    transactions: List<Transaction>,
    today: LocalDate,
    zoneId: ZoneId,
): Set<Long> {
    if (transactions.isEmpty()) return emptySet()
    val todayIds = LinkedHashSet<Long>()
    for (tx in transactions) {
        val txDate = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId).toLocalDate()
        if (txDate == today) {
            todayIds.add(tx.id)
        }
    }
    return todayIds
}

/**
 * Reconciles active selection state against the currently visible transaction IDs:
 * - Exits multi-select cleanly when inactive or when no transactions remain visible.
 * - Prunes any off-screen/deleted ghost IDs while preserving multi-select mode even at 0 selected items.
 */
internal fun reconcileVisibleSelection(
    selectionModeActive: Boolean,
    selectedIds: Set<Long>,
    visibleIds: Set<Long>,
): VisibleTransactionSelection {
    if (!selectionModeActive || visibleIds.isEmpty()) {
        return VisibleTransactionSelection(
            selectionModeActive = false,
            selectedIds = emptySet(),
        )
    }
    return VisibleTransactionSelection(
        selectionModeActive = true,
        selectedIds = selectedIds.intersect(visibleIds),
    )
}

/** Whether [selectedIds] matches the non-empty set of today's visible transactions exactly. */
internal fun isExactTodaySelection(
    selectedIds: Set<Long>,
    todayVisibleIds: Set<Long>,
): Boolean = todayVisibleIds.isNotEmpty() && selectedIds == todayVisibleIds

/** Whether every visible transaction in a non-empty list is currently selected. */
internal fun isAllVisibleSelected(
    selectedIds: Set<Long>,
    allVisibleIds: Set<Long>,
): Boolean = allVisibleIds.isNotEmpty() && selectedIds.containsAll(allVisibleIds)

/**
 * Toggles "全选今日":
 * - When there are no visible transactions for today, leaves [currentSelectedIds] unchanged.
 * - When selection already matches [todayVisibleIds] exactly, clears selection.
 * - Otherwise replaces the selection with [todayVisibleIds] so prior non-today items are never deleted by mistake.
 */
internal fun toggleSelectToday(
    currentSelectedIds: Set<Long>,
    todayVisibleIds: Set<Long>,
): Set<Long> {
    if (todayVisibleIds.isEmpty()) return currentSelectedIds
    return if (isExactTodaySelection(currentSelectedIds, todayVisibleIds)) {
        emptySet()
    } else {
        todayVisibleIds.toSet()
    }
}

/** Toggles "全选所有" strictly within [allVisibleIds]. */
internal fun toggleSelectAllVisible(
    currentSelectedIds: Set<Long>,
    allVisibleIds: Set<Long>,
): Set<Long> {
    if (allVisibleIds.isEmpty()) return emptySet()
    return if (isAllVisibleSelected(currentSelectedIds, allVisibleIds)) {
        emptySet()
    } else {
        allVisibleIds.toSet()
    }
}

/** Toggles a single transaction ID while pruning any invisible ghost IDs. */
internal fun toggleSingleTransactionSelection(
    currentSelectedIds: Set<Long>,
    txId: Long,
    visibleIds: Set<Long>,
): Set<Long> {
    val bounded = currentSelectedIds.intersect(visibleIds)
    if (txId !in visibleIds) return bounded
    return if (txId in bounded) bounded - txId else bounded + txId
}

/** Counts how many selected transactions are currently in [TransactionReviewState.REVIEW]. */
internal fun countSelectedPendingReview(
    transactions: List<Transaction>,
    selectedIds: Set<Long>,
): Int {
    if (transactions.isEmpty() || selectedIds.isEmpty()) return 0
    return transactions.count {
        it.id in selectedIds && it.reviewState == TransactionReviewState.REVIEW
    }
}

/** Counts how many selected transactions belong to ledgers other than [activeLedgerId]. */
internal fun countSelectedCrossLedger(
    transactions: List<Transaction>,
    selectedIds: Set<Long>,
    activeLedgerId: Long?,
): Int {
    if (activeLedgerId == null || transactions.isEmpty() || selectedIds.isEmpty()) return 0
    return transactions.count {
        it.id in selectedIds && it.ledgerId != activeLedgerId
    }
}

/** Formats the confirmation dialog message for batch deletion (with optional cross-ledger warning). */
internal fun formatBatchDeleteDialogMessage(
    selectedCount: Int,
    crossLedgerCount: Int = 0,
): String {
    val safeSelected = selectedCount.coerceAtLeast(0)
    val safeCross = crossLedgerCount.coerceAtLeast(0)
    return if (safeCross > 0) {
        "确定删除已选中的 $safeSelected 笔账单吗（含 $safeCross 笔其他账本账单）？删除后将移入回收站保留 30 天，关联账户余额将同步回滚。"
    } else {
        "确定删除已选中的 $safeSelected 笔账单吗？删除后将移入回收站保留 30 天，关联账户余额将同步回滚。"
    }
}

/** Formats the Snackbar success message after a batch deletion moves bills into the 30-day recycle bin. */
internal fun formatBatchDeleteSuccessMessage(deletedCount: Int): String =
    "已删除 ${deletedCount.coerceAtLeast(0)} 笔账单，可在回收站 30 天内恢复"

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.usecase.RefundCategoryPolicy

/**
 * Resolves a direction-safe `EXPENSE` category for `REFUND` flows (`REG-19`) via domain SSOT
 * [RefundCategoryPolicy], never keeping an `INCOME` category and falling back to [refundOrig]'s
 * `EXPENSE` category or `null`.
 */
internal fun resolveRefundCategoryId(
    candidateCategoryId: Long?,
    refundOrig: Transaction?,
    categoriesById: Map<Long, Category>,
    preferOriginal: Boolean = false,
): Long? = RefundCategoryPolicy.resolve(
    candidateCategoryId = candidateCategoryId,
    originalCategoryId = refundOrig?.categoryId,
    categoriesById = categoriesById,
    preferOriginal = preferOriginal,
    preserveUnknownLegacyId = false,
)

/**
 * Resolves `categoryId` after switching [KindSegmentedPill] to [nextKind]:
 * - `EXPENSE` / `INCOME`: keeps matching-direction category or selects first active default.
 * - `REFUND`: restores [selectedRefundOrig]'s `EXPENSE` category, clears stale `INCOME` categories,
 *   and clears to `null` while a cross-ledger [refundOfId] reload is pending so async merge fills `orig.categoryId`.
 */
internal fun resolveCategoryIdAfterKindSwitch(
    nextKind: TransactionKind,
    currentCategoryId: Long?,
    refundOfId: Long?,
    selectedRefundOrig: Transaction?,
    categoriesById: Map<Long, Category>,
    activeCategories: List<Category>,
): Long? = when (nextKind) {
    TransactionKind.EXPENSE,
    TransactionKind.INCOME,
    -> {
        val dir = if (nextKind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
        if (activeCategories.any { it.id == currentCategoryId && it.direction == dir }) {
            currentCategoryId
        } else {
            defaultCategoryForKind(nextKind, activeCategories)?.id
        }
    }
    TransactionKind.REFUND -> if (selectedRefundOrig != null) {
        resolveRefundCategoryId(currentCategoryId, selectedRefundOrig, categoriesById, preferOriginal = true)
    } else if (refundOfId != null) {
        null
    } else {
        resolveRefundCategoryId(currentCategoryId, null, categoriesById, preferOriginal = false)
    }
    TransactionKind.TRANSFER -> currentCategoryId
}

/** Result of resetting transient state after "保存并继续" (`keepOpen = true`). */
@Immutable
internal data class KeepOpenResetState(
    val refundOfId: Long?,
    val refundSelectionEpoch: Long,
    val ledgerTxsReloadSeq: Long,
    val refundAutoFill: RefundAutoFillState,
)

internal fun resolveKeepOpenReset(
    kind: TransactionKind,
    currentRefundSelectionEpoch: Long,
    currentLedgerTxsReloadSeq: Long,
): KeepOpenResetState = KeepOpenResetState(
    refundOfId = null,
    refundSelectionEpoch = currentRefundSelectionEpoch + 1L,
    ledgerTxsReloadSeq = if (kind == TransactionKind.REFUND) currentLedgerTxsReloadSeq + 1L else currentLedgerTxsReloadSeq,
    refundAutoFill = RefundAutoFillState(),
)

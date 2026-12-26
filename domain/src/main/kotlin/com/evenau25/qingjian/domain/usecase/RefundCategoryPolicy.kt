/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort

/**
 * Single Source of Truth (SSOT) for direction-safe `REFUND` category resolution (`REG-19`).
 *
 * Guarantees across both domain persistence ([CommitTransactionUseCase]) and UI editors:
 * - A `REFUND` NEVER resolves to a known `INCOME`-direction category.
 * - Valid `EXPENSE` categories (both active and archived historical categories) are accepted.
 * - Invalid/missing candidates fall back to the original expense's `EXPENSE` category, or `null`.
 */
object RefundCategoryPolicy {

    /**
     * Pure direction-based resolver shared by all callers once candidate & original directions are known.
     *
     * @param hasCategoryDirectory `false` when no category lookup table is available (e.g. unseeded repo
     *   or pre-loaded UI map); preserves raw ID fallback cleanly.
     * @param preferOriginal when `true`, prefers a valid `EXPENSE` [originalCategoryId] over
     *   [candidateCategoryId] (used when switching back into `REFUND` or filling unedited async fields).
     * @param preserveUnknownLegacyId when `true`, retains an unknown/unseeded ID only when no known
     *   `EXPENSE` replacement exists and the ID is not a known `INCOME` category (domain backward compat).
     */
    fun resolveResolved(
        candidateCategoryId: Long?,
        candidateDirection: Direction?,
        originalCategoryId: Long?,
        originalDirection: Direction?,
        hasCategoryDirectory: Boolean,
        preferOriginal: Boolean = false,
        preserveUnknownLegacyId: Boolean = false,
    ): Long? {
        if (!hasCategoryDirectory) {
            return if (preferOriginal) {
                originalCategoryId ?: candidateCategoryId
            } else {
                candidateCategoryId ?: originalCategoryId
            }
        }
        val origIsExpense = originalCategoryId != null && originalDirection == Direction.EXPENSE
        val origIsIncome = originalCategoryId != null && originalDirection != null && originalDirection != Direction.EXPENSE
        val candIsExpense = candidateCategoryId != null && candidateDirection == Direction.EXPENSE
        val candIsIncome = candidateCategoryId != null && candidateDirection != null && candidateDirection != Direction.EXPENSE

        val safeFallbackOrig = when {
            origIsExpense -> originalCategoryId
            preserveUnknownLegacyId && !origIsIncome -> originalCategoryId
            else -> null
        }

        if (preferOriginal && origIsExpense) return originalCategoryId
        if (candIsExpense) return candidateCategoryId
        if (candIsIncome) return safeFallbackOrig
        if (candidateCategoryId != null) {
            if (origIsExpense) return originalCategoryId
            return if (preserveUnknownLegacyId) candidateCategoryId else null
        }
        return safeFallbackOrig
    }

    /** Convenience overload for in-memory category maps (UI editors / form helpers). */
    fun resolve(
        candidateCategoryId: Long?,
        originalCategoryId: Long?,
        categoriesById: Map<Long, Category>,
        preferOriginal: Boolean = false,
        preserveUnknownLegacyId: Boolean = false,
    ): Long? = resolveResolved(
        candidateCategoryId = candidateCategoryId,
        candidateDirection = candidateCategoryId?.let { categoriesById[it]?.direction },
        originalCategoryId = originalCategoryId,
        originalDirection = originalCategoryId?.let { categoriesById[it]?.direction },
        hasCategoryDirectory = categoriesById.isNotEmpty(),
        preferOriginal = preferOriginal,
        preserveUnknownLegacyId = preserveUnknownLegacyId,
    )

    /** Suspend overload for repository-backed persistence ([CommitTransactionUseCase]). */
    suspend fun resolve(
        candidateCategoryId: Long?,
        originalCategoryId: Long?,
        categoryRepo: CategoryRepositoryPort?,
        preferOriginal: Boolean = false,
        preserveUnknownLegacyId: Boolean = true,
    ): Long? {
        if (categoryRepo == null) {
            return resolveResolved(
                candidateCategoryId = candidateCategoryId,
                candidateDirection = null,
                originalCategoryId = originalCategoryId,
                originalDirection = null,
                hasCategoryDirectory = false,
                preferOriginal = preferOriginal,
                preserveUnknownLegacyId = preserveUnknownLegacyId,
            )
        }
        val candDir = candidateCategoryId?.let { categoryRepo.getById(it)?.direction }
        val origDir = if (originalCategoryId == candidateCategoryId) {
            candDir
        } else {
            originalCategoryId?.let { categoryRepo.getById(it)?.direction }
        }
        return resolveResolved(
            candidateCategoryId = candidateCategoryId,
            candidateDirection = candDir,
            originalCategoryId = originalCategoryId,
            originalDirection = origDir,
            hasCategoryDirectory = true,
            preferOriginal = preferOriginal,
            preserveUnknownLegacyId = preserveUnknownLegacyId,
        )
    }
}

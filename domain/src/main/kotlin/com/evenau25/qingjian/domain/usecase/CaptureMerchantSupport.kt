/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantLexicon
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.MerchantRuleCandidate
import com.evenau25.qingjian.core.MerchantRuleMatcher
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate

/**
 * Pure-JVM merchant-rule matching, silent auto-learning, and direction-safe commit category
 * resolution extracted from [CapturePipelineUseCase].
 */
internal class CaptureMerchantSupport(
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val clock: ClockPort,
    private val merchantRuleRepo: MerchantRuleRepositoryPort?,
) {
    suspend fun resolveMerchantRule(direction: Direction, merchant: String): MerchantRuleCandidate? {
        val repo = merchantRuleRepo ?: return null
        if (merchant.isBlank()) return null
        val rawRules = repo.getByDirection(direction)
        if (rawRules.isEmpty()) return null
        val activeCategoryIds = categoryRepo.getAll(includeArchived = false)
            .asSequence()
            .filter { !it.isArchived && it.direction == direction }
            .mapTo(HashSet()) { it.id }
        val activeAccountIds = accountRepo.getAll(includeArchived = false)
            .asSequence()
            .filter { !it.isArchived }
            .mapTo(HashSet()) { it.id }
        val rules = rawRules.mapNotNull { rule ->
            val effectiveCategoryId = rule.categoryId?.takeIf { it in activeCategoryIds }
            val effectiveAccountId = rule.accountId?.takeIf { it in activeAccountIds }
            if (effectiveCategoryId == null && effectiveAccountId == null) {
                null
            } else {
                MerchantRuleCandidate(
                    id = rule.id,
                    direction = rule.direction,
                    matchMode = rule.matchMode,
                    patternNormalized = rule.patternNormalized,
                    categoryId = effectiveCategoryId,
                    accountId = effectiveAccountId,
                    isAutoLearned = rule.isAutoLearned,
                    hitCount = rule.hitCount,
                    updatedAtMs = rule.updatedAtMs,
                )
            }
        }
        if (rules.isEmpty()) return null
        return MerchantRuleMatcher.matchBestRule(direction, merchant, rules)
    }

    /** Silently records a user override for a concrete non-generic merchant without overwriting manual rules. */
    suspend fun learnMerchantPreference(
        direction: Direction,
        merchant: String,
        categoryId: Long?,
        accountId: Long?,
    ) {
        val repo = merchantRuleRepo ?: return
        if (categoryId == null && accountId == null) return
        if (!MerchantRuleMatcher.isLearnableMerchant(merchant)) return
        val key = MerchantRuleMatcher.normalizeMerchantKey(merchant)
        if (key.length < 2) return
        val existing = repo.findByKey(direction, MerchantMatchMode.EXACT_MERCHANT, key)
        if (existing != null && !existing.isAutoLearned) {
            // Never overwrite an explicit user-crafted rule with silent auto-learning.
            return
        }
        val now = clock.nowMillis()
        repo.upsert(
            MerchantRule(
                id = existing?.id ?: 0L,
                direction = direction,
                matchMode = MerchantMatchMode.EXACT_MERCHANT,
                pattern = merchant.trim().take(60),
                patternNormalized = key,
                categoryId = categoryId ?: existing?.categoryId,
                accountId = accountId ?: existing?.accountId,
                isAutoLearned = true,
                hitCount = (existing?.hitCount ?: 0) + 1,
                updatedAtMs = now,
            ),
        )
    }

    suspend fun resolveCategory(direction: Direction, categoryName: String): Category? =
        categoryName.trim().takeIf { it.isNotEmpty() }?.let {
            categoryRepo.findByDirectionAndName(direction, it)
        } ?: categoryRepo.getFallbackCategory(direction)

    suspend fun resolveCommitCategoryId(
        finalType: TransactionKind,
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        finalMerchant: String,
        fallbackSameTypeCategoryId: Long? = null,
    ): Long? {
        if (finalType == TransactionKind.TRANSFER) return null
        val finalDir = if (finalType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE

        val requestedId = overrides?.categoryId
        if (requestedId != null) {
            val requestedCat = categoryRepo.getById(requestedId)
            if (requestedCat != null && !requestedCat.isArchived && requestedCat.direction == finalDir) {
                return requestedCat.id
            }
        }
        if (finalType == candidate.type) {
            val candidateCatId = candidate.categoryId
            if (candidateCatId == null) {
                return fallbackSameTypeCategoryId?.let { id ->
                    categoryRepo.getById(id)?.takeIf { it.direction == finalDir }?.id
                }
            }
            val candidateCat = categoryRepo.getById(candidateCatId)
            if (candidateCat != null && candidateCat.direction == finalDir) {
                return candidateCat.id
            }
        }
        val existingCat = candidate.categoryId?.let { categoryRepo.getById(it) }
        if (existingCat != null && !existingCat.isArchived && existingCat.direction == finalDir) {
            return existingCat.id
        }
        val fallbackCat = fallbackSameTypeCategoryId?.let { categoryRepo.getById(it) }
        if (fallbackCat != null && fallbackCat.direction == finalDir) {
            return fallbackCat.id
        }
        val learnedCatId = resolveMerchantRule(finalDir, finalMerchant)?.categoryId
            ?.let { categoryRepo.getById(it) }
            ?.takeUnless { it.isArchived || it.direction != finalDir }
            ?.id
        if (learnedCatId != null) return learnedCatId
        val inferredName = MerchantLexicon.inferCategory(finalMerchant, finalDir)
        return resolveCategory(finalDir, inferredName)?.id
    }

    suspend fun maybeLearnFromOverrides(
        isRefund: Boolean,
        finalType: TransactionKind,
        finalMerchant: String,
        finalCategoryId: Long?,
        finalAccountId: Long?,
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
    ) {
        if (isRefund || overrides == null ||
            (finalType != TransactionKind.EXPENSE && finalType != TransactionKind.INCOME)
        ) {
            return
        }
        val categoryChanged = overrides.categoryId != null &&
            overrides.categoryId == finalCategoryId &&
            finalCategoryId != candidate.categoryId
        val accountChanged = overrides.accountId != null && overrides.accountId != candidate.accountId
        if (categoryChanged || accountChanged) {
            val learnDir = if (finalType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
            learnMerchantPreference(
                direction = learnDir,
                merchant = finalMerchant,
                categoryId = if (categoryChanged) finalCategoryId else null,
                accountId = if (accountChanged) finalAccountId else null,
            )
        }
    }
}

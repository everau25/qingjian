/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.ui.components.DeleteConfirmSpec

internal fun merchantRuleDeleteConfirmSpec(pattern: String): DeleteConfirmSpec = DeleteConfirmSpec(
    title = "删除商户规则",
    message = "确定删除商户规则「$pattern」吗？删除后自动记账将不再按该规则匹配分类或账户。",
)

/**
 * Resolves initial target category for `MerchantRuleEditDialog`:
 * - Returns `null` for new rules so pure "merchant -> account" rules never force-select the 1st category.
 * - Preserves `initial.categoryId` (including `null`) when editing in the same direction, and resets
 *   to `null` when switching direction.
 */
internal fun resolveInitialRuleCategoryId(
    initial: MerchantRule?,
    direction: Direction,
): Long? = initial?.takeIf { it.direction == direction }?.categoryId

/**
 * Exposes all non-archived categories matching [direction], prepending an archived
 * [selectedCategoryId] when editing a rule whose bound category was archived.
 */
internal fun selectableMerchantRuleCategories(
    allCategories: List<Category>,
    direction: Direction,
    selectedCategoryId: Long?,
): List<Category> = selectableRecurringCategories(
    allCategories = allCategories,
    direction = direction,
    selectedCategoryId = selectedCategoryId,
)

/**
 * Exposes all non-archived accounts, prepending an archived [selectedAccountId] when editing a
 * rule whose bound account was archived.
 */
internal fun selectableMerchantRuleAccounts(
    allAccounts: List<Account>,
    selectedAccountId: Long?,
): List<Account> = selectableRecurringAccounts(
    allAccounts = allAccounts,
    selectedAccountId = selectedAccountId,
)

internal fun formatMerchantRuleCategoryLabel(category: Category): String =
    if (category.isArchived) "${category.name}（已归档）" else category.name

internal fun formatMerchantRuleAccountLabel(account: Account): String =
    if (account.isArchived) "${account.name}（已归档）" else account.name

/**
 * Returns an inline warning on the rule list card when one or more bound targets are archived
 * (since `CapturePipelineUseCase` skips archived categories and accounts at runtime).
 */
internal fun formatMerchantRuleArchivedHint(
    category: Category?,
    account: Account?,
): String? {
    val archivedCat = category?.isArchived == true
    val archivedAcc = account?.isArchived == true
    if (!archivedCat && !archivedAcc) return null
    val hasActiveTarget = (category != null && !category.isArchived) ||
        (account != null && !account.isArchived)
    return if (!hasActiveTarget) {
        "关联目标已归档，自动记账将跳过，请点击重选"
    } else {
        "已归档目标在自动记账时将被跳过"
    }
}

/**
 * Returns an inline reminder inside `MerchantRuleEditDialog` while the current selection still
 * points to an archived category or account.
 */
internal fun formatMerchantRuleDialogArchivedHint(
    selectedCategory: Category?,
    selectedAccount: Account?,
): String? {
    if (selectedCategory?.isArchived != true && selectedAccount?.isArchived != true) return null
    return "提示：已归档的分类或账户在自动记账中不会生效，建议重新选择或改为「不指定」。"
}

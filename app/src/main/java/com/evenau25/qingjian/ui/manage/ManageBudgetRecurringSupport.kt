/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Computes current-month ([today]) budget progress independently of the Stats tab's active period
 * (`WEEK` / `YEAR` / historical month) by delegating directly to [ComputeStatsUseCase].
 */
internal fun computeCurrentMonthBudgetStatuses(
    computeStatsUseCase: ComputeStatsUseCase,
    today: LocalDate,
    allLedgerTransactions: List<Transaction>,
    allCategories: List<Category>,
    budgets: List<Budget>,
    zoneId: ZoneId,
    monthStartDay: Int = BudgetCycleCalculator.DEFAULT_MONTH_START_DAY,
): Map<Long, BudgetStatusItem> {
    if (budgets.isEmpty()) return emptyMap()
    return computeStatsUseCase.compute(
        periodType = StatsPeriodType.MONTH,
        anchorDate = today,
        currentTransactions = allLedgerTransactions,
        previousTransactions = emptyList(),
        categories = allCategories,
        budgets = budgets,
        zoneId = zoneId,
        monthBudgetStartDay = monthStartDay,
        today = today,
    ).budgetStatuses.associateBy { it.budget.id }
}

/**
 * Evaluates active `WEEKLY` / `MONTHLY` / `YEARLY` budget progress for [today] using the single
 * domain SSOT [BudgetCycleCalculator.evaluateBudgetsForDate].
 */
internal fun computeBudgetStatuses(
    today: LocalDate,
    allLedgerTransactions: List<Transaction>,
    allCategories: List<Category>,
    budgets: List<Budget>,
    zoneId: ZoneId,
    monthStartDay: Int = BudgetCycleCalculator.DEFAULT_MONTH_START_DAY,
    weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
    periodTypes: Set<BudgetPeriodType> = setOf(
        BudgetPeriodType.WEEKLY,
        BudgetPeriodType.MONTHLY,
        BudgetPeriodType.YEARLY,
    ),
): Map<Long, BudgetStatusItem> {
    if (budgets.isEmpty()) return emptyMap()
    return BudgetCycleCalculator.evaluateBudgetsForDate(
        budgets = budgets,
        transactions = allLedgerTransactions,
        categories = allCategories,
        anchorDate = today,
        today = today,
        zoneId = zoneId,
        monthStartDay = monthStartDay,
        weekStartsOn = weekStartsOn,
        periodTypes = periodTypes,
    ).associateBy { it.budget.id }
}

internal fun budgetPeriodDisplayLabel(periodType: BudgetPeriodType): String = when (periodType) {
    BudgetPeriodType.WEEKLY -> "按周"
    BudgetPeriodType.MONTHLY -> "按月"
    BudgetPeriodType.YEARLY -> "按年"
}

internal fun budgetOverallDisplayTitle(periodType: BudgetPeriodType): String = when (periodType) {
    BudgetPeriodType.WEEKLY -> "每周总预算"
    BudgetPeriodType.MONTHLY -> "月度总预算"
    BudgetPeriodType.YEARLY -> "年度总预算"
}

internal fun budgetDisplayTitle(budget: Budget, categoryName: String?): String =
    categoryName ?: budgetOverallDisplayTitle(budget.periodType)

internal fun budgetLimitFieldLabel(periodType: BudgetPeriodType): String = when (periodType) {
    BudgetPeriodType.WEEKLY -> "每周限额（元）"
    BudgetPeriodType.MONTHLY -> "月度限额（元）"
    BudgetPeriodType.YEARLY -> "年度限额（元）"
}

/**
 * Exposes all non-archived categories matching [direction] without `.take(...)` truncation.
 * When editing an item whose [selectedCategoryId] was archived, prepends it so the active
 * selection stays visible and reachable.
 */
internal fun selectableRecurringCategories(
    allCategories: List<Category>,
    direction: Direction,
    selectedCategoryId: Long? = null,
): List<Category> {
    val active = allCategories.filter { !it.isArchived && it.direction == direction }
    if (selectedCategoryId == null || active.any { it.id == selectedCategoryId }) {
        return active
    }
    val selectedArchived = allCategories.firstOrNull {
        it.id == selectedCategoryId && it.direction == direction
    }
    return if (selectedArchived != null) listOf(selectedArchived) + active else active
}

/**
 * Exposes all non-archived accounts without `.take(...)` truncation.
 * When editing a rule whose [selectedAccountId] was archived, prepends it so the active selection
 * stays visible and reachable.
 */
internal fun selectableRecurringAccounts(
    allAccounts: List<Account>,
    selectedAccountId: Long? = null,
): List<Account> {
    val active = allAccounts.filterNot { it.isArchived }
    if (selectedAccountId == null || selectedAccountId <= 0L || active.any { it.id == selectedAccountId }) {
        return active
    }
    val selectedArchived = allAccounts.firstOrNull { it.id == selectedAccountId }
    return if (selectedArchived != null) listOf(selectedArchived) + active else active
}

/**
 * Exposes all non-archived expense categories for budget editing without `.take(8)` truncation,
 * keeping an archived [selectedCategoryId] reachable when editing an existing budget.
 */
internal fun selectableBudgetExpenseCategories(
    allCategories: List<Category>,
    selectedCategoryId: Long? = null,
): List<Category> = selectableRecurringCategories(
    allCategories = allCategories,
    direction = Direction.EXPENSE,
    selectedCategoryId = selectedCategoryId,
)

/**
 * Builds the [RecurringRule] to persist:
 * - Editing preserves `initial.ledgerId` so editing a ledger B rule while ledger A is active
 *   never silently migrates it to ledger A.
 * - Creating binds to [activeLedgerId].
 */
internal fun buildSavedRecurringRule(
    initial: RecurringRule?,
    activeLedgerId: Long,
    name: String,
    type: TransactionKind,
    amountCents: Long,
    categoryId: Long?,
    accountId: Long,
    frequency: RecurrenceFrequency,
    today: LocalDate,
    nowMs: Long = System.currentTimeMillis(),
    uidProvider: () -> String = { UUID.randomUUID().toString() },
    toAccountId: Long? = null,
): RecurringRule {
    val clean = name.trim()
    val targetLedgerId = initial?.ledgerId?.takeIf { it > 0L } ?: activeLedgerId
    val sanitizedToAccountId = if (type == TransactionKind.TRANSFER) {
        toAccountId ?: initial?.toAccountId
    } else {
        null
    }
    val sanitizedCategoryId = if (type == TransactionKind.TRANSFER) null else categoryId
    if (initial != null) {
        return initial.copy(
            name = clean,
            ledgerId = targetLedgerId,
            type = type,
            amountCents = amountCents,
            categoryId = sanitizedCategoryId,
            accountId = accountId,
            toAccountId = sanitizedToAccountId,
            merchant = clean,
            frequency = frequency,
        )
    }
    val todayDay = today.toEpochDay()
    return RecurringRule(
        id = 0L,
        uid = uidProvider(),
        name = clean,
        ledgerId = targetLedgerId,
        type = type,
        amountCents = amountCents,
        categoryId = sanitizedCategoryId,
        accountId = accountId,
        toAccountId = sanitizedToAccountId,
        merchant = clean,
        frequency = frequency,
        dayOfMonth = today.dayOfMonth,
        dayOfWeek = today.dayOfWeek.value,
        monthOfYear = today.monthValue,
        startEpochDay = todayDay,
        nextDueEpochDay = todayDay,
        createdAtMs = nowMs,
    )
}

/**
 * Builds the [Budget] to persist while preserving `initial.ledgerId` on edit and binding
 * [activeLedgerId] on create. Switching `periodType` resets `yearMonth` to `0` (recurring).
 */
internal fun buildSavedBudget(
    initial: Budget?,
    activeLedgerId: Long,
    categoryId: Long?,
    limitCents: Long,
    periodType: BudgetPeriodType = initial?.periodType ?: BudgetPeriodType.MONTHLY,
    nowMs: Long = System.currentTimeMillis(),
): Budget {
    val targetLedgerId = initial?.ledgerId?.takeIf { it > 0L } ?: activeLedgerId
    val nextYearMonth = when {
        initial == null -> 0
        initial.periodType != periodType -> 0
        else -> initial.yearMonth
    }
    return (initial ?: Budget(
        id = 0L,
        ledgerId = targetLedgerId,
        periodType = periodType,
        yearMonth = 0,
        limitCents = limitCents,
    )).copy(
        ledgerId = targetLedgerId,
        categoryId = categoryId,
        periodType = periodType,
        yearMonth = nextYearMonth,
        limitCents = limitCents,
        updatedAtMs = nowMs,
    )
}

/** Finds an existing budget colliding with `(ledgerId, categoryId, periodType, yearMonth)`. */
internal fun findConflictingBudget(
    existingBudgets: List<Budget>,
    editingBudgetId: Long?,
    ledgerId: Long,
    categoryId: Long?,
    periodType: BudgetPeriodType,
    yearMonth: Int = 0,
): Budget? = existingBudgets.firstOrNull { other ->
    other.id != editingBudgetId &&
        other.ledgerId == ledgerId &&
        other.categoryId == categoryId &&
        other.periodType == periodType &&
        other.yearMonth == yearMonth
}

/** Privacy-safe inline conflict notice shown when a duplicate budget scope is selected. */
internal fun formatBudgetDuplicateNotice(
    existing: Budget,
    privacyMask: Boolean,
): String {
    val period = budgetPeriodDisplayLabel(existing.periodType)
    val limit = formatDisplayMoney(existing.limitCents, privacyMask, includeSymbol = true)
    return "当前账本该范围已有${period}预算（$limit），请直接编辑原预算"
}

internal fun formatRecurringAccountDisplay(
    account: Account?,
    toAccount: Account? = null,
): String {
    val fromLabel = when {
        account == null -> "账户"
        account.isArchived -> "${account.name}（已归档）"
        else -> account.name
    }
    if (toAccount == null) return fromLabel
    val toLabel = if (toAccount.isArchived) "${toAccount.name}（已归档）" else toAccount.name
    return "$fromLabel → $toLabel"
}

/**
 * Returns an inline card warning for `RecurringManageScreen` whenever a rule's bound account
 * (`accountId` or `toAccountId`) or category is archived.
 */
internal fun formatRecurringArchivedNotice(
    account: Account?,
    toAccount: Account?,
    category: Category?,
): String? {
    val archivedAccount = account?.takeIf { it.isArchived } ?: toAccount?.takeIf { it.isArchived }
    val archivedCategory = category?.takeIf { it.isArchived }
    return when {
        archivedAccount != null && archivedCategory != null ->
            "账户「${archivedAccount.name}」与分类「${archivedCategory.name}」已归档，请编辑更换账户后再启用"
        archivedAccount != null ->
            "关联账户「${archivedAccount.name}」已归档，请编辑更换账户或恢复账户后再启用"
        archivedCategory != null ->
            "关联分类「${archivedCategory.name}」已归档"
        else -> null
    }
}

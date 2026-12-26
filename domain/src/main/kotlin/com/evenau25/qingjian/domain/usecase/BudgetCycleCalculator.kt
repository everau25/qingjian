/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import java.math.BigInteger
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * Half-open date window `[startDate, endExclusiveDate)` with inclusive display end
 * [endInclusiveDate] (`endExclusiveDate.minusDays(1)`).
 */
data class BudgetCycleWindow(
    val startDate: LocalDate,
    val endInclusiveDate: LocalDate,
    val endExclusiveDate: LocalDate,
) {
    val totalDays: Int
        get() = ChronoUnit.DAYS.between(startDate, endExclusiveDate).toInt().coerceAtLeast(1)

    fun startEpochMs(zoneId: ZoneId): Long =
        startDate.atStartOfDay(zoneId).toInstant().toEpochMilli()

    fun endExclusiveEpochMs(zoneId: ZoneId): Long =
        endExclusiveDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
}

/**
 * Pure-JVM Single Source of Truth (SSOT) for budget cycle resolution, remaining-days /
 * integer-cent daily allowance math, and unified `WEEKLY` / `MONTHLY` / `YEARLY` evaluation.
 *
 * Shared by [ComputeStatsUseCase], Home summary cards, and Budget management screens so cycle
 * boundaries, subcategory roll-ups, `yearMonth` precedence, and refund deductions never diverge.
 */
object BudgetCycleCalculator {
    const val DEFAULT_MONTH_START_DAY: Int = 1
    const val TOTAL_BUDGET_NAME: String = "总预算"

    private val ALL_PERIOD_TYPES: Set<BudgetPeriodType> = setOf(
        BudgetPeriodType.WEEKLY,
        BudgetPeriodType.MONTHLY,
        BudgetPeriodType.YEARLY,
    )

    fun normalizeMonthStartDay(day: Int): Int = day.coerceIn(1, 31)

    /**
     * Resolves the custom monthly cycle containing [anchorDate] for [startDay] (`1..31`).
     * Short months clamp the effective start day to `min(safeStartDay, month.lengthOfMonth())`,
     * guaranteeing:
     * - `startDate <= anchorDate <= endInclusiveDate`
     * - Zero gaps and zero overlaps between consecutive cycles across leap/non-leap/year boundaries
     * - Exact equivalence with natural calendar months when `startDay == 1`.
     */
    fun resolveMonthlyCycle(anchorDate: LocalDate, startDay: Int): BudgetCycleWindow {
        val safeStartDay = normalizeMonthStartDay(startDay)
        val ym = YearMonth.from(anchorDate)
        val curMonthStart = ym.atDay(minOf(safeStartDay, ym.lengthOfMonth()))
        val startDate: LocalDate
        val endExclusiveDate: LocalDate
        if (!anchorDate.isBefore(curMonthStart)) {
            startDate = curMonthStart
            val nextYm = ym.plusMonths(1)
            endExclusiveDate = nextYm.atDay(minOf(safeStartDay, nextYm.lengthOfMonth()))
        } else {
            val prevYm = ym.minusMonths(1)
            startDate = prevYm.atDay(minOf(safeStartDay, prevYm.lengthOfMonth()))
            endExclusiveDate = curMonthStart
        }
        return BudgetCycleWindow(
            startDate = startDate,
            endInclusiveDate = endExclusiveDate.minusDays(1),
            endExclusiveDate = endExclusiveDate,
        )
    }

    /** Resolves the 7-day closed interval `[startDate, startDate + 6]` starting on [weekStartsOn]. */
    fun resolveWeeklyCycle(
        anchorDate: LocalDate,
        weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
    ): BudgetCycleWindow {
        val startDate = anchorDate.with(TemporalAdjusters.previousOrSame(weekStartsOn))
        return BudgetCycleWindow(
            startDate = startDate,
            endInclusiveDate = startDate.plusDays(6),
            endExclusiveDate = startDate.plusDays(7),
        )
    }

    /** Resolves the natural calendar year `[Jan 1, Dec 31]` containing [anchorDate]. */
    fun resolveYearlyCycle(anchorDate: LocalDate): BudgetCycleWindow {
        val startDate = LocalDate.of(anchorDate.year, 1, 1)
        val endExclusiveDate = LocalDate.of(anchorDate.year + 1, 1, 1)
        return BudgetCycleWindow(
            startDate = startDate,
            endInclusiveDate = endExclusiveDate.minusDays(1),
            endExclusiveDate = endExclusiveDate,
        )
    }

    fun resolveCycle(
        periodType: BudgetPeriodType,
        anchorDate: LocalDate,
        monthStartDay: Int = DEFAULT_MONTH_START_DAY,
        weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
    ): BudgetCycleWindow = when (periodType) {
        BudgetPeriodType.WEEKLY -> resolveWeeklyCycle(anchorDate, weekStartsOn)
        BudgetPeriodType.MONTHLY -> resolveMonthlyCycle(anchorDate, monthStartDay)
        BudgetPeriodType.YEARLY -> resolveYearlyCycle(anchorDate)
    }

    /**
     * Pure integer-cent remaining-days & daily-allowance calculation (strictly zero floating-point):
     * - Historical cycle (`today > endInclusiveDate`): `0 to null`
     * - Future cycle (`today < startDate`): `window.totalDays` and `remainingCents / totalDays` (or `0L`)
     * - Active cycle: inclusive remaining days `>= 1` and `remainingCents / remainingDays` (or `0L`).
     */
    fun computeRemainingDaysAndDailyCents(
        window: BudgetCycleWindow,
        today: LocalDate,
        remainingCents: Long,
    ): Pair<Int, Long?> {
        if (today.isAfter(window.endInclusiveDate)) {
            return 0 to null
        }
        val remainingDays = if (today.isBefore(window.startDate)) {
            window.totalDays
        } else {
            (ChronoUnit.DAYS.between(today, window.endInclusiveDate) + 1L).toInt().coerceAtLeast(1)
        }
        val dailyCents = if (remainingCents > 0L) {
            remainingCents / remainingDays.toLong()
        } else {
            0L
        }
        return remainingDays to dailyCents
    }

    /** Overflow-safe, zero-division-safe single-budget evaluation with optional cycle metadata. */
    fun evaluateBudget(
        budget: Budget,
        spentCents: Long,
        categoryName: String = TOTAL_BUDGET_NAME,
        cycleWindow: BudgetCycleWindow? = null,
        today: LocalDate? = null,
    ): BudgetStatusItem {
        val progress = BookkeepingMath.budgetProgress(spentCents, budget.limitCents)
        val safeThreshold = budget.alertThresholdPct.coerceIn(1, 100)
        val alertLevel = when {
            budget.limitCents <= 0L -> BudgetAlertLevel.NORMAL
            progress.overBudget -> BudgetAlertLevel.EXCEEDED
            BigInteger.valueOf(progress.spentCents).multiply(BigInteger.valueOf(100L)) >=
                BigInteger.valueOf(budget.limitCents).multiply(BigInteger.valueOf(safeThreshold.toLong())) ->
                BudgetAlertLevel.WARNING
            else -> BudgetAlertLevel.NORMAL
        }
        val (remainingDays, remainingDailyCents) = if (cycleWindow != null && today != null) {
            computeRemainingDaysAndDailyCents(
                window = cycleWindow,
                today = today,
                remainingCents = progress.remainingCents,
            )
        } else {
            0 to null
        }
        return BudgetStatusItem(
            budget = budget,
            categoryName = categoryName,
            spentCents = progress.spentCents,
            limitCents = progress.limitCents,
            remainingCents = progress.remainingCents,
            ratio = progress.ratio,
            overBudget = progress.overBudget,
            alertLevel = alertLevel,
            cycleStartDate = cycleWindow?.startDate,
            cycleEndDate = cycleWindow?.endInclusiveDate,
            remainingDays = remainingDays,
            remainingDailyCents = remainingDailyCents,
        )
    }

    /**
     * Unified budget evaluator across `WEEKLY`, `MONTHLY`, and `YEARLY` cadences:
     * - Independently filters `POSTED` `EXPENSE` (plus) and `REFUND` (minus) transactions inside each
     *   cadence's own [BudgetCycleWindow], strictly excluding `TRANSFER`, `INCOME`, and `REVIEW`.
     * - Uses actual-paid `amountCents` (discounts never inflate budget spend).
     * - Rolls child-category net spending up into ancestor-category budgets (cycle-safe) without
     *   double-counting overall (`categoryId == null`) budgets.
     * - Applies `yearMonth` precedence: a period-specific budget (`yearMonth == targetPeriodKey`)
     *   overrides a generic recurring budget (`yearMonth == 0`) for the same `(ledgerId, categoryId)`.
     */
    fun evaluateBudgetsForDate(
        budgets: List<Budget>,
        transactions: List<Transaction>,
        categories: List<Category>,
        anchorDate: LocalDate,
        today: LocalDate = anchorDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
        monthStartDay: Int = DEFAULT_MONTH_START_DAY,
        weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
        periodTypes: Set<BudgetPeriodType> = ALL_PERIOD_TYPES,
    ): List<BudgetStatusItem> {
        if (budgets.isEmpty() || periodTypes.isEmpty()) return emptyList()
        val categoriesById = categories.associateBy { it.id }
        val results = ArrayList<BudgetStatusItem>(budgets.size)

        for (periodType in periodTypes) {
            val targetKey = targetPeriodKey(periodType, anchorDate)
            val matching = budgets.filter {
                it.periodType == periodType && (it.yearMonth == 0 || it.yearMonth == targetKey)
            }
            if (matching.isEmpty()) continue

            val effectiveBudgets = matching
                .groupBy { it.ledgerId to it.categoryId }
                .values
                .map { group ->
                    group.firstOrNull { it.yearMonth == targetKey } ?: group.first()
                }

            val window = resolveCycle(
                periodType = periodType,
                anchorDate = anchorDate,
                monthStartDay = monthStartDay,
                weekStartsOn = weekStartsOn,
            )
            val spend = aggregateCycleSpend(
                transactions = transactions,
                categoriesById = categoriesById,
                startMs = window.startEpochMs(zoneId),
                endExclusiveMs = window.endExclusiveEpochMs(zoneId),
            )

            for (budget in effectiveBudgets) {
                val catId = budget.categoryId
                val spent = if (catId == null) {
                    spend.totalNetExpenseCents
                } else {
                    spend.netSpentForCategory(catId)
                }
                val name = if (catId == null) {
                    TOTAL_BUDGET_NAME
                } else {
                    categoriesById[catId]?.name ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
                }
                results += evaluateBudget(
                    budget = budget,
                    spentCents = spent,
                    categoryName = name,
                    cycleWindow = window,
                    today = today,
                )
            }
        }

        return results.sortedWith(
            compareBy<BudgetStatusItem> { it.budget.periodType.ordinal }
                .thenBy { it.budget.categoryId != null }
                .thenByDescending { it.ratio }
                .thenBy { it.budget.id },
        )
    }

    private fun targetPeriodKey(periodType: BudgetPeriodType, anchorDate: LocalDate): Int = when (periodType) {
        BudgetPeriodType.YEARLY -> anchorDate.year
        BudgetPeriodType.MONTHLY,
        BudgetPeriodType.WEEKLY,
        -> anchorDate.year * 100 + anchorDate.monthValue
    }

    private fun aggregateCycleSpend(
        transactions: List<Transaction>,
        categoriesById: Map<Long, Category>,
        startMs: Long,
        endExclusiveMs: Long,
    ): CycleSpendTotals {
        var totalGross = BigInteger.ZERO
        var totalRefund = BigInteger.ZERO
        val grossByCat = HashMap<Long, BigInteger>()
        val refundByCat = HashMap<Long, BigInteger>()
        val visited = HashSet<Long>(4)

        for (tx in transactions) {
            if (tx.reviewState != TransactionReviewState.POSTED) continue
            if (tx.occurredAtMs < startMs || tx.occurredAtMs >= endExclusiveMs) continue
            if (tx.type != TransactionKind.EXPENSE && tx.type != TransactionKind.REFUND) continue

            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            val isExpense = tx.type == TransactionKind.EXPENSE
            if (isExpense) {
                totalGross = totalGross.add(amount)
            } else {
                totalRefund = totalRefund.add(amount)
            }

            var curId = tx.categoryId
            if (curId != null) {
                visited.clear()
                while (curId != null && visited.add(curId)) {
                    if (isExpense) {
                        grossByCat[curId] = grossByCat.getOrDefault(curId, BigInteger.ZERO).add(amount)
                    } else {
                        refundByCat[curId] = refundByCat.getOrDefault(curId, BigInteger.ZERO).add(amount)
                    }
                    curId = categoriesById[curId]?.parentId
                }
            }
        }

        val totalNet = StatsBreakdownBuilder.clampBigIntToLong(
            totalGross.subtract(totalRefund).max(BigInteger.ZERO),
        )
        return CycleSpendTotals(
            totalNetExpenseCents = totalNet,
            grossByCat = grossByCat,
            refundByCat = refundByCat,
        )
    }

    private class CycleSpendTotals(
        val totalNetExpenseCents: Long,
        private val grossByCat: Map<Long, BigInteger>,
        private val refundByCat: Map<Long, BigInteger>,
    ) {
        fun netSpentForCategory(categoryId: Long): Long {
            val gross = grossByCat[categoryId] ?: return 0L
            val refund = refundByCat[categoryId] ?: BigInteger.ZERO
            return StatsBreakdownBuilder.clampBigIntToLong(
                gross.subtract(refund).max(BigInteger.ZERO),
            )
        }
    }
}

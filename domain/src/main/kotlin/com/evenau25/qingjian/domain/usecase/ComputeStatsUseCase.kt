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
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.PeriodStatsSummary
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Pure-JVM period analytics and budget evaluation engine.
 * Guarantees:
 * - `REFUND` subtracts from `EXPENSE` and NEVER inflates `INCOME`.
 * - `TRANSFER` is strictly excluded from income, expense, category, and trend totals.
 * - Exact cent conservation: `sum(categoryBreakdown.amountCents) == netExpenseCents` and
 *   `sum(incomeCategoryBreakdown.amountCents) == totalIncomeCents`.
 * - Period-over-period delta returns `null` when `previous == 0L` (zero `NaN` / `Infinity`).
 * - Unknown or deleted `categoryId` resolves cleanly to `"未分类"`.
 * - Budget evaluation is overflow-safe, zero-division-safe, and monotonic in `spentCents`.
 */
class ComputeStatsUseCase(
    private val txRepo: TransactionRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val budgetRepo: BudgetRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
) {
    suspend fun loadForPeriod(
        ledgerId: Long,
        periodType: StatsPeriodType,
        anchorDate: LocalDate = clock.today(),
        weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
    ): PeriodStatsSummary {
        val zoneId = clock.zoneId()
        val window = resolveWindow(periodType, anchorDate, zoneId, weekStartsOn)
        val currentTxs = txRepo.getByLedgerAndPeriod(ledgerId, window.startMs, window.endExclusiveMs)
        val previousTxs = txRepo.getByLedgerAndPeriod(ledgerId, window.prevStartMs, window.prevEndExclusiveMs)
        val categories = categoryRepo.getAll(includeArchived = true)
        val budgets = budgetRepo.getByLedger(ledgerId)
        return compute(
            periodType = periodType,
            anchorDate = anchorDate,
            currentTransactions = currentTxs,
            previousTransactions = previousTxs,
            categories = categories,
            budgets = budgets,
            zoneId = zoneId,
            weekStartsOn = weekStartsOn,
        )
    }

    /** Pure, side-effect-free computation ideal for direct property-based testing. */
    fun compute(
        periodType: StatsPeriodType,
        anchorDate: LocalDate,
        currentTransactions: List<Transaction>,
        previousTransactions: List<Transaction> = emptyList(),
        categories: List<Category> = emptyList(),
        budgets: List<Budget> = emptyList(),
        zoneId: ZoneId = clock.zoneId(),
        weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
    ): PeriodStatsSummary {
        val window = resolveWindow(periodType, anchorDate, zoneId, weekStartsOn)
        val categoriesById = categories.associateBy { it.id }

        val activeCurrent = currentTransactions.filter {
            it.reviewState == TransactionReviewState.POSTED &&
                it.occurredAtMs >= window.startMs &&
                it.occurredAtMs < window.endExclusiveMs &&
                it.type != TransactionKind.TRANSFER
        }
        val activePrev = previousTransactions.filter {
            it.reviewState == TransactionReviewState.POSTED &&
                it.occurredAtMs >= window.prevStartMs &&
                it.occurredAtMs < window.prevEndExclusiveMs &&
                it.type != TransactionKind.TRANSFER
        }

        val currentTotals = aggregateTotals(activeCurrent)
        val prevTotals = aggregateTotals(activePrev)

        val expenseBreakdown = StatsBreakdownBuilder.buildExpenseCategoryBreakdown(
            transactions = activeCurrent,
            categoriesById = categoriesById,
            netExpenseCents = currentTotals.netExpenseCents,
        )
        val incomeBreakdown = StatsBreakdownBuilder.buildIncomeCategoryBreakdown(
            transactions = activeCurrent,
            categoriesById = categoriesById,
            totalIncomeCents = currentTotals.totalIncomeCents,
        )
        val trendPoints = StatsBreakdownBuilder.buildTrendPoints(
            periodType = periodType,
            startDate = window.startDate,
            transactions = activeCurrent,
            zoneId = zoneId,
        )
        val budgetStatuses = evaluatePeriodBudgets(
            periodType = periodType,
            anchorDate = anchorDate,
            budgets = budgets,
            categoriesById = categoriesById,
            netExpenseCents = currentTotals.netExpenseCents,
            expenseBreakdown = expenseBreakdown,
        )

        return PeriodStatsSummary(
            periodType = periodType,
            startEpochMs = window.startMs,
            endExclusiveEpochMs = window.endExclusiveMs,
            grossExpenseCents = currentTotals.grossExpenseCents,
            refundedCents = currentTotals.refundedCents,
            netExpenseCents = currentTotals.netExpenseCents,
            totalIncomeCents = currentTotals.totalIncomeCents,
            netBalanceCents = StatsBreakdownBuilder.clampBigIntToLong(
                BigInteger.valueOf(currentTotals.totalIncomeCents)
                    .subtract(BigInteger.valueOf(currentTotals.netExpenseCents)),
            ),
            previousNetExpenseCents = prevTotals.netExpenseCents,
            previousTotalIncomeCents = prevTotals.totalIncomeCents,
            expenseChangePct = computeChangePct(currentTotals.netExpenseCents, prevTotals.netExpenseCents),
            incomeChangePct = computeChangePct(currentTotals.totalIncomeCents, prevTotals.totalIncomeCents),
            categoryBreakdown = expenseBreakdown,
            incomeCategoryBreakdown = incomeBreakdown,
            trendPoints = trendPoints,
            budgetStatuses = budgetStatuses,
            transactionCount = activeCurrent.size,
        )
    }

    private fun aggregateTotals(transactions: List<Transaction>): PeriodTotals {
        var grossExp = BigInteger.ZERO
        var refunded = BigInteger.ZERO
        var income = BigInteger.ZERO
        for (tx in transactions) {
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            when (tx.type) {
                TransactionKind.EXPENSE -> grossExp = grossExp.add(amount)
                TransactionKind.REFUND -> refunded = refunded.add(amount)
                TransactionKind.INCOME -> income = income.add(amount)
                TransactionKind.TRANSFER -> Unit
            }
        }
        val netExp = grossExp.subtract(refunded).max(BigInteger.ZERO)
        return PeriodTotals(
            grossExpenseCents = StatsBreakdownBuilder.clampBigIntToLong(grossExp),
            refundedCents = StatsBreakdownBuilder.clampBigIntToLong(refunded),
            netExpenseCents = StatsBreakdownBuilder.clampBigIntToLong(netExp),
            totalIncomeCents = StatsBreakdownBuilder.clampBigIntToLong(income),
        )
    }

    private fun evaluatePeriodBudgets(
        periodType: StatsPeriodType,
        anchorDate: LocalDate,
        budgets: List<Budget>,
        categoriesById: Map<Long, Category>,
        netExpenseCents: Long,
        expenseBreakdown: List<CategoryStatItem>,
    ): List<BudgetStatusItem> {
        val targetBudgetType = when (periodType) {
            StatsPeriodType.YEAR -> BudgetPeriodType.YEARLY
            StatsPeriodType.WEEK,
            StatsPeriodType.MONTH,
            -> BudgetPeriodType.MONTHLY
        }
        val targetYm = if (targetBudgetType == BudgetPeriodType.YEARLY) {
            anchorDate.year
        } else {
            anchorDate.year * 100 + anchorDate.monthValue
        }
        val spentByCategoryId = expenseBreakdown
            .filter { it.categoryId != null }
            .associate { it.categoryId!! to it.amountCents }

        return budgets
            .asSequence()
            .filter { it.periodType == targetBudgetType && (it.yearMonth == 0 || it.yearMonth == targetYm) }
            .map { budget ->
                val catId = budget.categoryId
                val spent = if (catId == null) netExpenseCents else spentByCategoryId.getOrDefault(catId, 0L)
                val name = if (catId == null) "总预算" else (categoriesById[catId]?.name ?: UNKNOWN_CATEGORY_NAME)
                evaluateBudget(budget = budget, spentCents = spent, categoryName = name)
            }
            .sortedWith(compareBy<BudgetStatusItem> { it.budget.categoryId != null }.thenByDescending { it.ratio })
            .toList()
    }

    private fun resolveWindow(
        periodType: StatsPeriodType,
        anchorDate: LocalDate,
        zoneId: ZoneId,
        weekStartsOn: DayOfWeek,
    ): PeriodWindow {
        val (start, endExclusive, prevStart, prevEndExclusive) = when (periodType) {
            StatsPeriodType.WEEK -> {
                val s = anchorDate.with(TemporalAdjusters.previousOrSame(weekStartsOn))
                QuadDates(s, s.plusDays(7), s.minusDays(7), s)
            }
            StatsPeriodType.MONTH -> {
                val ym = YearMonth.from(anchorDate)
                val s = ym.atDay(1)
                val prevYm = ym.minusMonths(1)
                QuadDates(s, ym.plusMonths(1).atDay(1), prevYm.atDay(1), s)
            }
            StatsPeriodType.YEAR -> {
                val s = LocalDate.of(anchorDate.year, 1, 1)
                QuadDates(s, LocalDate.of(anchorDate.year + 1, 1, 1), LocalDate.of(anchorDate.year - 1, 1, 1), s)
            }
        }
        return PeriodWindow(
            startDate = start,
            startMs = start.atStartOfDay(zoneId).toInstant().toEpochMilli(),
            endExclusiveMs = endExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli(),
            prevStartMs = prevStart.atStartOfDay(zoneId).toInstant().toEpochMilli(),
            prevEndExclusiveMs = prevEndExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli(),
        )
    }

    private data class QuadDates(
        val start: LocalDate,
        val endExclusive: LocalDate,
        val prevStart: LocalDate,
        val prevEndExclusive: LocalDate,
    )

    private data class PeriodWindow(
        val startDate: LocalDate,
        val startMs: Long,
        val endExclusiveMs: Long,
        val prevStartMs: Long,
        val prevEndExclusiveMs: Long,
    )

    private data class PeriodTotals(
        val grossExpenseCents: Long,
        val refundedCents: Long,
        val netExpenseCents: Long,
        val totalIncomeCents: Long,
    )

    companion object {
        const val UNKNOWN_CATEGORY_NAME: String = "未分类"
        const val UNKNOWN_CATEGORY_ICON: String = "category_other"
        const val UNKNOWN_CATEGORY_COLOR: String = "#8A9691"

        /**
         * Period-over-period percentage change.
         * Strictly returns `null` when [previousCents] `<= 0L` (zero `NaN` / `Infinity`).
         */
        fun computeChangePct(currentCents: Long, previousCents: Long): Double? {
            if (previousCents <= 0L) return null
            return BigDecimal.valueOf(currentCents)
                .subtract(BigDecimal.valueOf(previousCents))
                .multiply(BigDecimal.valueOf(100L))
                .divide(BigDecimal.valueOf(previousCents), 2, RoundingMode.HALF_UP)
                .toDouble()
        }

        /** Overflow-safe, zero-division-safe budget progress with alert level monotonic in [spentCents]. */
        fun evaluateBudget(
            budget: Budget,
            spentCents: Long,
            categoryName: String = "总预算",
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
            return BudgetStatusItem(
                budget = budget,
                categoryName = categoryName,
                spentCents = progress.spentCents,
                limitCents = progress.limitCents,
                remainingCents = progress.remainingCents,
                ratio = progress.ratio,
                overBudget = progress.overBudget,
                alertLevel = alertLevel,
            )
        }
    }
}

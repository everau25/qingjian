/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.BudgetStatusItem
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.CategoryPeriodDetailSummary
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
 * - Positive expense categories (`categoryBreakdown`) NEVER have unrelated net-refund excess
 *   deducted from them; negative net-refund categories are reported separately in
 *   `netRefundCategoryBreakdown` (`amountCents < 0L`).
 * - Exact signed cent conservation:
 *   `sum(categoryBreakdown) + sum(netRefundCategoryBreakdown) == signedNetExpenseCents == gross - refunded`,
 *   `signedNetExpenseCents.coerceAtLeast(0L) == netExpenseCents`, and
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
        monthBudgetStartDay: Int = BudgetCycleCalculator.DEFAULT_MONTH_START_DAY,
    ): PeriodStatsSummary {
        val zoneId = clock.zoneId()
        val window = resolveWindow(periodType, anchorDate, zoneId, weekStartsOn)
        val (fetchStartMs, fetchEndExclusiveMs) = resolveCurrentFetchBounds(
            periodType = periodType,
            anchorDate = anchorDate,
            statsWindow = window,
            zoneId = zoneId,
            weekStartsOn = weekStartsOn,
            monthBudgetStartDay = monthBudgetStartDay,
        )
        val currentTxs = txRepo.getByLedgerAndPeriod(ledgerId, fetchStartMs, fetchEndExclusiveMs)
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
            monthBudgetStartDay = monthBudgetStartDay,
            today = clock.today(zoneId),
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
        monthBudgetStartDay: Int = BudgetCycleCalculator.DEFAULT_MONTH_START_DAY,
        today: LocalDate = clock.today(zoneId),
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

        val currentTotals = aggregateTotals(activeCurrent, computePostedRefundedByOriginalId(currentTransactions))
        val prevTotals = aggregateTotals(activePrev, computePostedRefundedByOriginalId(previousTransactions))

        val expenseBreakdownResult = StatsBreakdownBuilder.buildExpenseCategoryBreakdown(
            transactions = activeCurrent,
            categoriesById = categoriesById,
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
            today = today,
            transactions = currentTransactions,
            categories = categories,
            budgets = budgets,
            zoneId = zoneId,
            weekStartsOn = weekStartsOn,
            monthBudgetStartDay = monthBudgetStartDay,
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
            categoryBreakdown = expenseBreakdownResult.positiveCategories,
            incomeCategoryBreakdown = incomeBreakdown,
            trendPoints = trendPoints,
            budgetStatuses = budgetStatuses,
            transactionCount = activeCurrent.size,
            totalDiscountCents = currentTotals.totalDiscountCents,
            netRefundCategoryBreakdown = expenseBreakdownResult.netRefundCategories,
            signedNetExpenseCents = currentTotals.signedNetExpenseCents,
            positiveExpenseTotalCents = expenseBreakdownResult.positiveTotalCents,
        )
    }

    private fun aggregateTotals(
        transactions: List<Transaction>,
        postedRefundedByOriginalId: Map<Long, Long>,
    ): PeriodTotals {
        var grossExp = BigInteger.ZERO
        var refunded = BigInteger.ZERO
        var income = BigInteger.ZERO
        var totalDiscount = BigInteger.ZERO
        for (tx in transactions) {
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            when (tx.type) {
                TransactionKind.EXPENSE -> {
                    grossExp = grossExp.add(amount)
                    val effDiscount = effectiveDiscountCents(
                        expenseAmountCents = tx.amountCents,
                        discountCents = tx.discountCents,
                        refundedCents = postedRefundedByOriginalId[tx.id] ?: 0L,
                    )
                    if (effDiscount > 0L) {
                        totalDiscount = totalDiscount.add(BigInteger.valueOf(effDiscount))
                    }
                }
                TransactionKind.REFUND -> refunded = refunded.add(amount)
                TransactionKind.INCOME -> income = income.add(amount)
                TransactionKind.TRANSFER -> Unit
            }
        }
        val signedNetExp = grossExp.subtract(refunded)
        val netExp = signedNetExp.max(BigInteger.ZERO)
        return PeriodTotals(
            grossExpenseCents = StatsBreakdownBuilder.clampBigIntToLong(grossExp),
            refundedCents = StatsBreakdownBuilder.clampBigIntToLong(refunded),
            netExpenseCents = StatsBreakdownBuilder.clampBigIntToLong(netExp),
            signedNetExpenseCents = StatsBreakdownBuilder.clampBigIntToLong(signedNetExp),
            totalIncomeCents = StatsBreakdownBuilder.clampBigIntToLong(income),
            totalDiscountCents = StatsBreakdownBuilder.clampBigIntToLong(totalDiscount),
        )
    }

    private fun evaluatePeriodBudgets(
        periodType: StatsPeriodType,
        anchorDate: LocalDate,
        today: LocalDate,
        transactions: List<Transaction>,
        categories: List<Category>,
        budgets: List<Budget>,
        zoneId: ZoneId,
        weekStartsOn: DayOfWeek,
        monthBudgetStartDay: Int,
    ): List<BudgetStatusItem> = BudgetCycleCalculator.evaluateBudgetsForDate(
        budgets = budgets,
        transactions = transactions,
        categories = categories,
        anchorDate = anchorDate,
        today = today,
        zoneId = zoneId,
        monthStartDay = monthBudgetStartDay,
        weekStartsOn = weekStartsOn,
        periodTypes = setOf(targetBudgetPeriodType(periodType)),
    )

    private fun targetBudgetPeriodType(periodType: StatsPeriodType): BudgetPeriodType = when (periodType) {
        StatsPeriodType.WEEK -> BudgetPeriodType.WEEKLY
        StatsPeriodType.MONTH -> BudgetPeriodType.MONTHLY
        StatsPeriodType.YEAR -> BudgetPeriodType.YEARLY
    }

    private fun resolveCurrentFetchBounds(
        periodType: StatsPeriodType,
        anchorDate: LocalDate,
        statsWindow: PeriodWindow,
        zoneId: ZoneId,
        weekStartsOn: DayOfWeek,
        monthBudgetStartDay: Int,
    ): Pair<Long, Long> {
        val budgetWindow = BudgetCycleCalculator.resolveCycle(
            periodType = targetBudgetPeriodType(periodType),
            anchorDate = anchorDate,
            monthStartDay = monthBudgetStartDay,
            weekStartsOn = weekStartsOn,
        )
        return minOf(statsWindow.startMs, budgetWindow.startEpochMs(zoneId)) to
            maxOf(statsWindow.endExclusiveMs, budgetWindow.endExclusiveEpochMs(zoneId))
    }

    private data class PeriodTotals(
        val grossExpenseCents: Long,
        val refundedCents: Long,
        val netExpenseCents: Long,
        val signedNetExpenseCents: Long,
        val totalIncomeCents: Long,
        val totalDiscountCents: Long,
    )

    companion object {
        const val UNKNOWN_CATEGORY_NAME: String = "未分类"
        const val UNKNOWN_CATEGORY_ICON: String = "category_other"
        const val UNKNOWN_CATEGORY_COLOR: String = "#8A9691"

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

        /**
         * Single Source of Truth for category drill-down aggregation aligned 1:1 with
         * [StatsBreakdownBuilder]: preserves exact signed totals (never clamping net-refund
         * categories to zero), separates primary and refund counts, and resolves deleted/unknown
         * `categoryId` to `null` (`"未分类"`).
         */
        fun computeCategoryDetail(
            transactions: List<Transaction>,
            categoriesById: Map<Long, Category>,
            categoryId: Long?,
            periodType: StatsPeriodType,
            anchorDate: LocalDate,
            isIncome: Boolean,
            zoneId: ZoneId,
            weekStartsOn: DayOfWeek = DayOfWeek.MONDAY,
        ): CategoryPeriodDetailSummary {
            val window = resolveWindow(periodType, anchorDate, zoneId, weekStartsOn)
            val matching = transactions.filter { tx ->
                if (tx.reviewState != TransactionReviewState.POSTED) return@filter false
                if (tx.occurredAtMs < window.startMs || tx.occurredAtMs >= window.endExclusiveMs) return@filter false
                val matchesKind = if (isIncome) {
                    tx.type == TransactionKind.INCOME
                } else {
                    tx.type == TransactionKind.EXPENSE || tx.type == TransactionKind.REFUND
                }
                if (!matchesKind) return@filter false
                val effectiveCategoryId = tx.categoryId?.takeIf { it in categoriesById }
                effectiveCategoryId == categoryId
            }

            var primaryCount = 0
            var refundCount = 0
            var total = BigInteger.ZERO
            for (tx in matching) {
                val amt = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
                if (!isIncome && tx.type == TransactionKind.REFUND) {
                    refundCount += 1
                    total = total.subtract(amt)
                } else {
                    primaryCount += 1
                    total = total.add(amt)
                }
            }
            return CategoryPeriodDetailSummary(
                transactions = matching,
                primaryCount = primaryCount,
                refundCount = refundCount,
                totalCents = StatsBreakdownBuilder.clampBigIntToLong(total),
            )
        }

        /** Aggregates posted linked refund totals keyed by original expense ID. */
        fun computePostedRefundedByOriginalId(transactions: List<Transaction>): Map<Long, Long> {
            val refundedByOrig = HashMap<Long, Long>()
            for (tx in transactions) {
                if (tx.reviewState != TransactionReviewState.POSTED) continue
                if (tx.type != TransactionKind.REFUND) continue
                val origId = tx.refundOfId ?: continue
                refundedByOrig[origId] = (refundedByOrig[origId] ?: 0L) + tx.amountCents.coerceAtLeast(0L)
            }
            return refundedByOrig
        }

        /**
         * Single-source integer-cent effective discount after posted refunds:
         * - Full refund -> `0L`; unrefunded -> full `discountCents`.
         * - Partial refund -> integer-truncated net share `discount * (amount - refunded) / amount`.
         */
        fun effectiveDiscountCents(
            expenseAmountCents: Long,
            discountCents: Long,
            refundedCents: Long,
        ): Long {
            if (discountCents <= 0L || expenseAmountCents <= 0L) return 0L
            if (refundedCents <= 0L) return discountCents
            if (refundedCents >= expenseAmountCents) return 0L
            val netCents = expenseAmountCents - refundedCents
            return BigInteger.valueOf(discountCents)
                .multiply(BigInteger.valueOf(netCents))
                .divide(BigInteger.valueOf(expenseAmountCents))
                .toLong()
        }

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
            categoryName: String = BudgetCycleCalculator.TOTAL_BUDGET_NAME,
            cycleWindow: BudgetCycleWindow? = null,
            today: LocalDate? = null,
        ): BudgetStatusItem = BudgetCycleCalculator.evaluateBudget(
            budget = budget,
            spentCents = spentCents,
            categoryName = categoryName,
            cycleWindow = cycleWindow,
            today = today,
        )
    }
}

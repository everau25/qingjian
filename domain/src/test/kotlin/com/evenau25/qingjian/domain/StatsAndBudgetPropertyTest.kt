/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetAlertLevel
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual as shouldBeLongGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import kotlin.math.abs

/**
 * `BUG-DOM-05` & `B09`: Stats & budget safety across `WEEK` / `MONTH` / `YEAR`:
 * - Exact signed cent conservation without cross-category deduction:
 *   `Σ(categoryBreakdown) + Σ(netRefundCategoryBreakdown) == signedNetExpenseCents == gross - refunded`,
 *   `signedNetExpenseCents.coerceAtLeast(0L) == netExpenseCents`, and
 *   `Σ(incomeCategoryBreakdown) == totalIncomeCents`.
 * - Zero `NaN` / `Infinity` in all ratios and change percentages.
 * - `previous == 0L -> changePct == null`.
 * - Unknown / deleted / null `categoryId` resolves cleanly to `"未分类"`.
 * - Budget progress handles `limitCents == 0` (and negative) without throwing, stays `>= 0.0`,
 *   and is monotonically non-decreasing in `spentCents` (both ratio and alert level).
 */
class StatsAndBudgetPropertyTest {

    private data class TxSpec(
        val kind: TransactionKind,
        val amountCents: Long,
        val categoryId: Long?,
        val dayOffset: Int,
        val reviewState: TransactionReviewState,
    )

    private val txSpecArb: Arb<TxSpec> = Arb.bind(
        Arb.enum<TransactionKind>(),
        SyntheticArbs.realisticBillCents(),
        // Mix of known (1, 2, 3), deleted/unknown (99, 777), and null.
        Arb.element(null, 1L, 2L, 3L, 99L, 777L),
        Arb.int(-400..400),
        Arb.enum<TransactionReviewState>(),
    ) { k, amt, cat, off, rev -> TxSpec(k, amt, cat, off, rev) }

    @Test
    fun `BUG-DOM-05 category breakdowns conserve exact cents with zero NaN and unknown categories map to 未分类`() = runBugProperty(
        bugId = "BUG-DOM-05",
        testName = "stats_conservation_unknown_category_and_no_nan",
    ) { config ->
        val anchorArb = SyntheticArbs.localDate(2022, 2028)
        checkAll(
            config,
            Arb.enum<StatsPeriodType>(),
            anchorArb,
            Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
            SyntheticArbs.zoneId(),
            Arb.list(txSpecArb, 0..60),
            Arb.boolean(),
        ) { periodType, anchor, weekStart, zone, specs, includePrev ->
            val categories = listOf(
                Category(id = 1L, uid = "c1", name = "餐饮", direction = Direction.EXPENSE),
                Category(id = 2L, uid = "c2", name = "交通", direction = Direction.EXPENSE),
                Category(id = 3L, uid = "c3", name = "工资", direction = Direction.INCOME),
            )
            val knownIds = categories.map { it.id }.toSet()

            fun toTx(index: Int, spec: TxSpec, baseDate: LocalDate): Transaction {
                val date = baseDate.plusDays(spec.dayOffset.toLong())
                val occurredAtMs = date.atStartOfDay(zone).plusHours(12).toInstant().toEpochMilli()
                return Transaction(
                    id = index.toLong() + 1L,
                    uid = UUID.nameUUIDFromBytes("tx-$index-${spec.hashCode()}".toByteArray()).toString(),
                    ledgerId = 1L,
                    type = spec.kind,
                    amountCents = spec.amountCents,
                    categoryId = spec.categoryId,
                    accountId = 1L,
                    toAccountId = if (spec.kind == TransactionKind.TRANSFER) 2L else null,
                    occurredAtMs = occurredAtMs,
                    reviewState = spec.reviewState,
                )
            }

            val allCurrent = specs.mapIndexed { i, s -> toTx(i, s, anchor) }
            val allPrev = if (includePrev) allCurrent else emptyList()

            val budgets = listOf(
                Budget(id = 1L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.MONTHLY, limitCents = 0L),
                Budget(id = 2L, ledgerId = 1L, categoryId = 1L, periodType = BudgetPeriodType.MONTHLY, limitCents = 50_000L),
                Budget(id = 3L, ledgerId = 1L, categoryId = 99L, periodType = BudgetPeriodType.MONTHLY, limitCents = 10_000L),
                Budget(id = 4L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.YEARLY, limitCents = 1_000_000L),
            )

            val db = FakeDomainDatabase()
            val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))
            val summary = statsUc.compute(
                periodType = periodType,
                anchorDate = anchor,
                currentTransactions = allCurrent,
                previousTransactions = allPrev,
                categories = categories,
                budgets = budgets,
                zoneId = zone,
                weekStartsOn = weekStart,
            )

            // Exact signed cent conservation across positive expense, net-refund, and income breakdowns
            // with zero cross-category deduction.
            val categoriesById = categories.associateBy { it.id }
            summary.netExpenseCents shouldBeLongGreaterThanOrEqual 0L
            summary.signedNetExpenseCents shouldBe (summary.grossExpenseCents - summary.refundedCents)
            summary.netExpenseCents shouldBe summary.signedNetExpenseCents.coerceAtLeast(0L)
            summary.netRefundExcessCents shouldBe (-summary.signedNetExpenseCents).coerceAtLeast(0L)
            summary.categoryBreakdown.all { it.amountCents > 0L }.shouldBeTrue()
            summary.netRefundCategoryBreakdown.all { it.amountCents < 0L && it.ratio == 0.0 }.shouldBeTrue()
            summary.positiveExpenseTotalCents shouldBe summary.categoryBreakdown.sumOf { it.amountCents }
            (summary.categoryBreakdown + summary.netRefundCategoryBreakdown)
                .sumOf { it.amountCents } shouldBe summary.signedNetExpenseCents
            summary.incomeCategoryBreakdown.sumOf { it.amountCents } shouldBe summary.totalIncomeCents

            // Every breakdown item matches its own independent category detail (never distorted by other categories).
            for (item in summary.categoryBreakdown + summary.netRefundCategoryBreakdown) {
                val detail = ComputeStatsUseCase.computeCategoryDetail(
                    transactions = allCurrent,
                    categoriesById = categoriesById,
                    categoryId = item.categoryId,
                    periodType = periodType,
                    anchorDate = anchor,
                    isIncome = false,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                )
                detail.totalCents shouldBe item.amountCents
                detail.primaryCount shouldBe item.transactionCount
                detail.refundCount shouldBe item.refundCount
            }

            // Trend point bucket count matches calendar period.
            val expectedBuckets = when (periodType) {
                StatsPeriodType.WEEK -> 7
                StatsPeriodType.MONTH -> YearMonth.from(anchor).lengthOfMonth()
                StatsPeriodType.YEAR -> 12
            }
            summary.trendPoints.size shouldBe expectedBuckets
            summary.trendPoints.sumOf { it.incomeCents } shouldBe summary.totalIncomeCents

            // Zero NaN / Infinity and prev == 0 -> changePct == null.
            if (summary.previousNetExpenseCents == 0L) {
                summary.expenseChangePct shouldBe null
            } else {
                summary.expenseChangePct!!.isFinite().shouldBeTrue()
            }
            if (summary.previousTotalIncomeCents == 0L) {
                summary.incomeChangePct shouldBe null
            } else {
                summary.incomeChangePct!!.isFinite().shouldBeTrue()
            }

            // Unknown / deleted categories collapse into "未分类" with categoryId == null.
            for (item in summary.categoryBreakdown + summary.netRefundCategoryBreakdown + summary.incomeCategoryBreakdown) {
                item.ratio.isFinite().shouldBeTrue()
                item.ratio shouldBeGreaterThanOrEqual 0.0
                if (item.categoryId == null) {
                    item.categoryName shouldBe ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
                } else {
                    (item.categoryId in knownIds).shouldBeTrue()
                }
            }

            // Deleted category budget resolves name to "未分类", and all budget ratios are finite & >= 0.
            for (b in summary.budgetStatuses) {
                b.ratio.isFinite().shouldBeTrue()
                b.ratio shouldBeGreaterThanOrEqual 0.0
                if (b.budget.categoryId != null && b.budget.categoryId !in knownIds) {
                    b.categoryName shouldBe ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
                }
            }
        }
    }

    @Test
    fun `BUG-DOM-05 computeChangePct returns null iff previous is non-positive and is finite for huge values`() = runBugProperty(
        bugId = "BUG-DOM-05",
        testName = "change_pct_null_and_finite",
    ) { config ->
        val amountArb = Arb.choice(
            Arb.element(0L, 1L, 100L, Money.MAX_CENTS, Long.MAX_VALUE / 2),
            Arb.long(0L..Money.MAX_CENTS),
        )
        checkAll(config, amountArb, Arb.choice(Arb.long(-100L..0L), amountArb)) { cur, prev ->
            val pct = ComputeStatsUseCase.computeChangePct(cur, prev)
            if (prev <= 0L) {
                pct shouldBe null
            } else {
                pct!!.isFinite().shouldBeTrue()
                pct.isNaN().shouldBeFalse()
                pct.isInfinite().shouldBeFalse()
            }
        }
    }

    @Test
    fun `BUG-DOM-05 evaluateBudget handles zero and negative limits safely and is monotonic in spentCents`() = runBugProperty(
        bugId = "BUG-DOM-05",
        testName = "budget_zero_safe_and_monotonic",
    ) { config ->
        val limitArb = Arb.choice(
            Arb.element(-100L, 0L, 1L, 100L, Money.MAX_CENTS),
            Arb.long(0L..10_000_000L),
        )
        val spentArb = Arb.choice(
            Arb.element(-50L, 0L, 1L, Money.MAX_CENTS, Long.MAX_VALUE / 4),
            Arb.long(0L..10_000_000L),
        )
        checkAll(config, limitArb, spentArb, spentArb, Arb.int(-10..120)) { limit, s1, s2, threshold ->
            val budget = Budget(
                id = 1L,
                ledgerId = 1L,
                categoryId = null,
                limitCents = limit,
                alertThresholdPct = threshold,
            )
            val low = minOf(s1, s2)
            val high = maxOf(s1, s2)
            val rLow = ComputeStatsUseCase.evaluateBudget(budget, low)
            val rHigh = ComputeStatsUseCase.evaluateBudget(budget, high)

            rLow.ratio.isFinite().shouldBeTrue()
            rHigh.ratio.isFinite().shouldBeTrue()
            rLow.ratio shouldBeGreaterThanOrEqual 0.0
            rHigh.ratio shouldBeGreaterThanOrEqual 0.0
            rHigh.ratio shouldBeGreaterThanOrEqual rLow.ratio
            (rHigh.alertLevel.ordinal >= rLow.alertLevel.ordinal).shouldBeTrue()

            if (limit <= 0L) {
                rLow.ratio shouldBe 0.0
                rLow.overBudget.shouldBeFalse()
                rLow.alertLevel shouldBe BudgetAlertLevel.NORMAL
            }
        }
    }

    @Test
    fun `BUG-DOM-05 extreme Long-near amounts in category breakdowns conserve exact sum without overflow`() = runBugProperty(
        bugId = "BUG-DOM-05",
        testName = "extreme_amounts_no_overflow",
    ) { config ->
        val zone = ZoneId.of("UTC")
        val anchor = LocalDate.of(2026, 6, 15)
        val ts = anchor.atStartOfDay(zone).plusHours(6).toInstant().toEpochMilli()
        val categories = listOf(
            Category(id = 1L, uid = "c1", name = "A", direction = Direction.EXPENSE),
            Category(id = 2L, uid = "c2", name = "B", direction = Direction.EXPENSE),
        )
        val db = FakeDomainDatabase()
        val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))
        checkAll(config, Arb.long(1L..Money.MAX_CENTS), Arb.long(1L..Money.MAX_CENTS)) { a, b ->
            val txs = listOf(
                Transaction(id = 1L, uid = "u1", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = a, categoryId = 1L, occurredAtMs = ts),
                Transaction(id = 2L, uid = "u2", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = b, categoryId = 2L, occurredAtMs = ts),
                Transaction(id = 3L, uid = "u3", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 100L, categoryId = 999L, occurredAtMs = ts),
            )
            val summary = statsUc.compute(StatsPeriodType.MONTH, anchor, txs, categories = categories, zoneId = zone)
            summary.netExpenseCents shouldBe (a + b + 100L)
            summary.categoryBreakdown.sumOf { it.amountCents } shouldBe summary.netExpenseCents
            summary.categoryBreakdown.single { it.categoryId == null }.categoryName shouldBe ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
        }
    }

    @Test
    fun `BUG-019 WEEK stats never compare 7-day spend against monthly budgets while MONTH and YEAR match their own cadence`() =
        runBugProperty(
            bugId = "BUG-019",
            testName = "week_period_omits_monthly_budget_comparison",
        ) { config ->
            val anchorArb = SyntheticArbs.localDate(2023, 2028)
            checkAll(
                config,
                anchorArb,
                Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
                SyntheticArbs.realisticBillCents(),
            ) { anchor, weekStart, amount ->
                val zone = ZoneId.of("Asia/Shanghai")
                val txMs = anchor.atStartOfDay(zone).plusHours(10).toInstant().toEpochMilli()
                val categories = listOf(
                    Category(id = 1L, uid = "c1", name = "餐饮", direction = Direction.EXPENSE),
                )
                val txs = listOf(
                    Transaction(
                        id = 1L,
                        uid = "u1",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = 1L,
                        occurredAtMs = txMs,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val currentYm = anchor.year * 100 + anchor.monthValue
                val budgets = listOf(
                    Budget(id = 1L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.MONTHLY, limitCents = 100_000L, yearMonth = 0),
                    Budget(id = 2L, ledgerId = 1L, categoryId = 1L, periodType = BudgetPeriodType.MONTHLY, limitCents = 50_000L, yearMonth = currentYm),
                    Budget(id = 3L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.YEARLY, limitCents = 1_200_000L, yearMonth = anchor.year),
                )
                val db = FakeDomainDatabase()
                val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))

                val weekSummary = statsUc.compute(
                    periodType = StatsPeriodType.WEEK,
                    anchorDate = anchor,
                    currentTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                )
                weekSummary.netExpenseCents shouldBe amount
                weekSummary.budgetStatuses shouldBe emptyList()

                val monthSummary = statsUc.compute(
                    periodType = StatsPeriodType.MONTH,
                    anchorDate = anchor,
                    currentTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                )
                monthSummary.budgetStatuses.map { it.budget.id }.toSet() shouldBe setOf(1L, 2L)
                monthSummary.budgetStatuses.all { it.spentCents == amount }.shouldBeTrue()

                val yearSummary = statsUc.compute(
                    periodType = StatsPeriodType.YEAR,
                    anchorDate = anchor,
                    currentTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                )
                yearSummary.budgetStatuses.map { it.budget.id } shouldBe listOf(3L)
                yearSummary.budgetStatuses.single().spentCents shouldBe amount
            }
        }

    @Test
    fun `T4-WEEK-BUDGET WEEK evaluates only WEEKLY budgets and MONTH evaluates only MONTHLY budgets with cycle metadata`() =
        runBugProperty(
            bugId = "T4-WEEK-BUDGET",
            testName = "week_evaluates_only_weekly_and_month_only_monthly",
        ) { config ->
            val anchorArb = SyntheticArbs.localDate(2023, 2028)
            checkAll(
                config,
                anchorArb,
                Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
                SyntheticArbs.zoneId(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
            ) { anchor, weekStart, zone, inWeekAmt, sameMonthOtherWeekAmt ->
                val weekWindow = BudgetCycleCalculator.resolveWeeklyCycle(anchor, weekStart)
                val anchorYm = YearMonth.from(anchor)
                // Always lies inside anchor's natural month AND strictly outside weekWindow
                val otherDayInSameMonth = if (YearMonth.from(weekWindow.startDate.minusDays(1)) == anchorYm) {
                    weekWindow.startDate.minusDays(1)
                } else {
                    weekWindow.endExclusiveDate
                }

                val categories = listOf(
                    Category(id = 1L, uid = "c1", name = "餐饮", direction = Direction.EXPENSE),
                )
                val txs = listOf(
                    Transaction(
                        id = 1L,
                        uid = "w1",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = inWeekAmt,
                        categoryId = 1L,
                        occurredAtMs = anchor.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
                        reviewState = TransactionReviewState.POSTED,
                    ),
                    Transaction(
                        id = 2L,
                        uid = "w2",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = sameMonthOtherWeekAmt,
                        categoryId = 1L,
                        occurredAtMs = otherDayInSameMonth.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val budgets = listOf(
                    Budget(id = 10L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.WEEKLY, limitCents = 80_000L),
                    Budget(id = 11L, ledgerId = 1L, categoryId = 1L, periodType = BudgetPeriodType.WEEKLY, limitCents = 40_000L),
                    Budget(id = 20L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.MONTHLY, limitCents = 300_000L),
                    Budget(id = 30L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.YEARLY, limitCents = 3_600_000L),
                )
                val db = FakeDomainDatabase()
                val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))

                val weekSummary = statsUc.compute(
                    periodType = StatsPeriodType.WEEK,
                    anchorDate = anchor,
                    currentTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                    today = anchor,
                )
                weekSummary.netExpenseCents shouldBe inWeekAmt
                weekSummary.budgetStatuses.map { it.budget.id }.toSet() shouldBe setOf(10L, 11L)
                for (status in weekSummary.budgetStatuses) {
                    status.budget.periodType shouldBe BudgetPeriodType.WEEKLY
                    status.spentCents shouldBe inWeekAmt
                    status.cycleStartDate shouldBe weekWindow.startDate
                    status.cycleEndDate shouldBe weekWindow.endInclusiveDate
                    val (expDays, expDaily) = BudgetCycleCalculator.computeRemainingDaysAndDailyCents(
                        window = weekWindow,
                        today = anchor,
                        remainingCents = status.remainingCents,
                    )
                    status.remainingDays shouldBe expDays
                    status.remainingDailyCents shouldBe expDaily
                }

                val monthSummary = statsUc.compute(
                    periodType = StatsPeriodType.MONTH,
                    anchorDate = anchor,
                    currentTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                    today = anchor,
                )
                monthSummary.netExpenseCents shouldBe (inWeekAmt + sameMonthOtherWeekAmt)
                monthSummary.budgetStatuses.map { it.budget.id } shouldBe listOf(20L)
                val monthBudget = monthSummary.budgetStatuses.single()
                monthBudget.spentCents shouldBe (inWeekAmt + sameMonthOtherWeekAmt)
                monthBudget.cycleStartDate shouldBe anchorYm.atDay(1)
                monthBudget.cycleEndDate shouldBe anchorYm.atEndOfMonth()

                val yearSummary = statsUc.compute(
                    periodType = StatsPeriodType.YEAR,
                    anchorDate = anchor,
                    currentTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                    today = anchor,
                )
                yearSummary.budgetStatuses.map { it.budget.id } shouldBe listOf(30L)
                yearSummary.budgetStatuses.single().cycleStartDate shouldBe LocalDate.of(anchor.year, 1, 1)
                yearSummary.budgetStatuses.single().cycleEndDate shouldBe LocalDate.of(anchor.year, 12, 31)
            }
        }

    @Test
    fun `T4-CUSTOM-START custom monthBudgetStartDay scopes budgets to custom cycle while stats stay natural month`() =
        runBugProperty(
            bugId = "T4-CUSTOM-START",
            testName = "custom_month_budget_start_day_preserves_natural_month_stats",
        ) { config ->
            val anchorArb = SyntheticArbs.localDate(2023, 2028).withEdgecases(
                LocalDate.of(2024, 2, 28),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2026, 1, 5),
                LocalDate.of(2026, 2, 15),
                LocalDate.of(2026, 2, 28),
                LocalDate.of(2026, 12, 10),
                LocalDate.of(2026, 12, 26),
            )
            val startDayArb = Arb.int(2..31).withEdgecases(2, 15, 28, 29, 30, 31)

            checkAll(
                config,
                anchorArb,
                startDayArb,
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
            ) { anchor, startDay, inBothAmt, onlyCustomAmt, onlyNaturalAmt ->
                val zone = ZoneId.of("Asia/Shanghai")
                val anchorYm = YearMonth.from(anchor)
                val naturalStart = anchorYm.atDay(1)
                val naturalEnd = anchorYm.atEndOfMonth()
                val customWindow = BudgetCycleCalculator.resolveMonthlyCycle(anchor, startDay)

                // Pick one date exclusively in the custom budget cycle and one exclusively in the natural month
                val onlyCustomDate = if (customWindow.startDate.isBefore(naturalStart)) {
                    customWindow.startDate
                } else {
                    customWindow.endInclusiveDate
                }
                val onlyNaturalDate = if (customWindow.startDate.isBefore(naturalStart)) {
                    naturalEnd
                } else {
                    naturalStart
                }

                val clock = TestClockPort(
                    initialEpochMs = anchor.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                    zone = zone,
                )
                val db = FakeDomainDatabase()
                val parentId = db.categoryRepo.upsert(
                    Category(uid = "c_parent", name = "餐饮", direction = Direction.EXPENSE),
                )
                val childId = db.categoryRepo.upsert(
                    Category(uid = "c_child", name = "午餐", direction = Direction.EXPENSE, parentId = parentId),
                )
                db.budgetRepo.upsert(
                    Budget(ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.MONTHLY, limitCents = 500_000L),
                )
                db.budgetRepo.upsert(
                    Budget(ledgerId = 1L, categoryId = parentId, periodType = BudgetPeriodType.MONTHLY, limitCents = 300_000L),
                )
                db.budgetRepo.upsert(
                    Budget(ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.WEEKLY, limitCents = 100_000L),
                )

                fun txAt(uid: String, date: LocalDate, cents: Long, catId: Long): Transaction = Transaction(
                    uid = uid,
                    ledgerId = 1L,
                    type = TransactionKind.EXPENSE,
                    amountCents = cents,
                    categoryId = catId,
                    occurredAtMs = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                    reviewState = TransactionReviewState.POSTED,
                )

                db.txRepo.insert(txAt("tx-both", anchor, inBothAmt, parentId))
                db.txRepo.insert(txAt("tx-custom", onlyCustomDate, onlyCustomAmt, childId))
                db.txRepo.insert(txAt("tx-natural", onlyNaturalDate, onlyNaturalAmt, parentId))

                val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, clock)
                val loaded = statsUc.loadForPeriod(
                    ledgerId = 1L,
                    periodType = StatsPeriodType.MONTH,
                    anchorDate = anchor,
                    monthBudgetStartDay = startDay,
                )
                val computed = statsUc.compute(
                    periodType = StatsPeriodType.MONTH,
                    anchorDate = anchor,
                    currentTransactions = db.txRepo.getAll(),
                    categories = db.categoryRepo.getAll(includeArchived = true),
                    budgets = db.budgetRepo.getByLedger(1L),
                    zoneId = zone,
                    monthBudgetStartDay = startDay,
                    today = anchor,
                )

                for (summary in listOf(loaded, computed)) {
                    // Transaction stats stay strictly natural calendar month
                    summary.netExpenseCents shouldBe (inBothAmt + onlyNaturalAmt)
                    summary.grossExpenseCents shouldBe (inBothAmt + onlyNaturalAmt)
                    summary.categoryBreakdown.sumOf { it.amountCents } shouldBe (inBothAmt + onlyNaturalAmt)
                    summary.trendPoints.size shouldBe anchorYm.lengthOfMonth()

                    // MONTHLY budgets use custom cycle window (including prev/next month tail + child roll-up)
                    summary.budgetStatuses.size shouldBe 2
                    val overall = summary.budgetStatuses.firstOrNull { it.budget.categoryId == null }.shouldNotBeNull()
                    val parentBudget = summary.budgetStatuses.firstOrNull { it.budget.categoryId == parentId }.shouldNotBeNull()

                    overall.spentCents shouldBe (inBothAmt + onlyCustomAmt)
                    overall.cycleStartDate shouldBe customWindow.startDate
                    overall.cycleEndDate shouldBe customWindow.endInclusiveDate

                    parentBudget.spentCents shouldBe (inBothAmt + onlyCustomAmt)
                    parentBudget.cycleStartDate shouldBe customWindow.startDate
                    parentBudget.cycleEndDate shouldBe customWindow.endInclusiveDate
                }
            }
        }

    @Test
    fun `T4-BUDGET-CONFLICT LedgerManagementUseCase saveBudget blocks edit collisions on periodType or categoryId`() =
        runBugProperty(
            bugId = "T4-BUDGET-CONFLICT",
            testName = "save_budget_edit_conflict_rejected_within_same_ledger",
            iterations = 60,
        ) { config ->
            val periodArb = Arb.element(BudgetPeriodType.WEEKLY, BudgetPeriodType.MONTHLY)
            val catChoiceArb = Arb.element(null, 1L, 2L)
            checkAll(
                config,
                periodArb,
                catChoiceArb,
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
            ) { targetPeriod, targetCatOffset, limitA, limitB ->
                val otherPeriod = if (targetPeriod == BudgetPeriodType.WEEKLY) {
                    BudgetPeriodType.MONTHLY
                } else {
                    BudgetPeriodType.WEEKLY
                }
                val db = FakeDomainDatabase()
                val fixture = db.useCases(TestClockPort())
                val basics = db.seedBasicLedgerAndCategories()
                val secondLedgerId = db.ledgerRepo.upsert(
                    Ledger(uid = "ledger_second", name = "旅行账本", isDefault = false, sortOrder = 1),
                )
                val cat1 = basics.foodCategoryId
                val cat2 = basics.fallbackExpenseCategoryId
                val targetCatId = when (targetCatOffset) {
                    1L -> cat1
                    2L -> cat2
                    else -> null
                }
                val altCatId = if (targetCatId == cat1) cat2 else cat1

                // Budget A occupies (ledger1, targetCatId, targetPeriod, ym=0)
                val budgetAId = fixture.manage.saveBudget(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = targetCatId,
                        periodType = targetPeriod,
                        yearMonth = 0,
                        limitCents = limitA,
                    ),
                )
                // Budget B occupies (ledger1, targetCatId, otherPeriod, ym=0) — different cadence allowed
                val budgetBId = fixture.manage.saveBudget(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = targetCatId,
                        periodType = otherPeriod,
                        yearMonth = 0,
                        limitCents = limitB,
                    ),
                )
                // Budget C occupies (ledger1, altCatId, targetPeriod, ym=0) — different category allowed
                val budgetCId = fixture.manage.saveBudget(
                    Budget(
                        ledgerId = basics.ledgerId,
                        categoryId = altCatId,
                        periodType = targetPeriod,
                        yearMonth = 0,
                        limitCents = limitB,
                    ),
                )

                // Editing B to switch periodType onto A's scope MUST be rejected
                val budgetB = db.budgetRepo.getByLedger(basics.ledgerId).single { it.id == budgetBId }
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveBudget(budgetB.copy(periodType = targetPeriod))
                }.message shouldBe "该周期与分类下已存在预算，请直接编辑原预算"

                // Editing C to switch categoryId onto A's scope MUST be rejected
                val budgetC = db.budgetRepo.getByLedger(basics.ledgerId).single { it.id == budgetCId }
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveBudget(budgetC.copy(categoryId = targetCatId))
                }.message shouldBe "该周期与分类下已存在预算，请直接编辑原预算"

                // In-place limit update on A itself MUST succeed
                val budgetA = db.budgetRepo.getByLedger(basics.ledgerId).single { it.id == budgetAId }
                val updatedLimit = limitA + 1_000L
                fixture.manage.saveBudget(budgetA.copy(limitCents = updatedLimit)) shouldBe budgetAId
                db.budgetRepo.getByLedger(basics.ledgerId).single { it.id == budgetAId }.limitCents shouldBe updatedLimit

                // Identical scope in a DIFFERENT ledger MUST remain isolated and allowed
                val otherLedgerBudgetId = fixture.manage.saveBudget(
                    Budget(
                        ledgerId = secondLedgerId,
                        categoryId = targetCatId,
                        periodType = targetPeriod,
                        yearMonth = 0,
                        limitCents = limitA,
                    ),
                )
                val otherLedgerBudget = db.budgetRepo.getByLedger(secondLedgerId).single { it.id == otherLedgerBudgetId }
                fixture.manage.saveBudget(otherLedgerBudget.copy(limitCents = limitA + 500L)) shouldBe otherLedgerBudgetId
            }
        }

    @Test
    fun `P2-6 saveBudget rejects duplicate scope on CREATE as well as EDIT without overwriting existing limit or alertThresholdPct`() =
        runBugProperty(
            bugId = "P2-6",
            testName = "save_budget_create_duplicate_rejected_uniformly",
            iterations = 60,
        ) { config ->
            val periodArb = Arb.element(BudgetPeriodType.WEEKLY, BudgetPeriodType.MONTHLY, BudgetPeriodType.YEARLY)
            val catChoiceArb = Arb.element(null, 1L, 2L)
            checkAll(
                config,
                periodArb,
                catChoiceArb,
                SyntheticArbs.realisticBillCents(),
                SyntheticArbs.realisticBillCents(),
                Arb.int(50..95),
            ) { periodType, catChoice, originalLimit, duplicateLimit, customThreshold ->
                val db = FakeDomainDatabase()
                val fixture = db.useCases(TestClockPort())
                val basics = db.seedBasicLedgerAndCategories()
                val secondLedgerId = db.ledgerRepo.upsert(
                    Ledger(uid = "ledger_second_p26", name = "家庭账本", isDefault = false, sortOrder = 1),
                )
                val catId = when (catChoice) {
                    1L -> basics.foodCategoryId
                    2L -> basics.fallbackExpenseCategoryId
                    else -> null
                }

                val existingId = fixture.manage.saveBudget(
                    Budget(
                        id = 0L,
                        ledgerId = basics.ledgerId,
                        categoryId = catId,
                        periodType = periodType,
                        yearMonth = 0,
                        limitCents = originalLimit,
                        alertThresholdPct = customThreshold,
                    ),
                )

                // Creating (id = 0L) another budget with identical (ledgerId, categoryId, periodType, yearMonth)
                // MUST be rejected uniformly instead of silently overwriting the original budget.
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveBudget(
                        Budget(
                            id = 0L,
                            ledgerId = basics.ledgerId,
                            categoryId = catId,
                            periodType = periodType,
                            yearMonth = 0,
                            limitCents = duplicateLimit,
                            alertThresholdPct = 80,
                        ),
                    )
                }.message shouldBe "该周期与分类下已存在预算，请直接编辑原预算"

                // Existing budget remains 100% intact (original limitCents and custom alertThresholdPct preserved).
                val stored = db.budgetRepo.getByLedger(basics.ledgerId).single()
                stored.id shouldBe existingId
                stored.limitCents shouldBe originalLimit
                stored.alertThresholdPct shouldBe customThreshold

                // Same scope in a different ledger still creates cleanly.
                val otherId = fixture.manage.saveBudget(
                    Budget(
                        id = 0L,
                        ledgerId = secondLedgerId,
                        categoryId = catId,
                        periodType = periodType,
                        yearMonth = 0,
                        limitCents = duplicateLimit,
                    ),
                )
                db.budgetRepo.getByLedger(secondLedgerId).single().id shouldBe otherId
            }
        }

    @Test
    fun `B09 cross-month net refund in one category never deducts from unrelated positive categories`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val anchor = LocalDate.of(2026, 6, 15)
        fun atDay(date: LocalDate): Long = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        val food = Category(id = 1L, uid = "b09_food", name = "餐饮美食", direction = Direction.EXPENSE)
        val shopping = Category(id = 2L, uid = "b09_shop", name = "购物消费", direction = Direction.EXPENSE)
        val categories = listOf(food, shopping)

        // Last month Shopping expense ¥100 refunded ¥40 this month; this month Food expense ¥100.
        val txs = listOf(
            Transaction(
                id = 1L,
                uid = "b09-prev-shop",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 10_000L,
                categoryId = shopping.id,
                occurredAtMs = atDay(LocalDate.of(2026, 5, 28)),
                reviewState = TransactionReviewState.POSTED,
            ),
            Transaction(
                id = 2L,
                uid = "b09-curr-shop-ref",
                ledgerId = 1L,
                type = TransactionKind.REFUND,
                amountCents = 4_000L,
                categoryId = shopping.id,
                refundOfId = 1L,
                occurredAtMs = atDay(LocalDate.of(2026, 6, 2)),
                reviewState = TransactionReviewState.POSTED,
            ),
            Transaction(
                id = 3L,
                uid = "b09-curr-food",
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = 10_000L,
                categoryId = food.id,
                occurredAtMs = atDay(LocalDate.of(2026, 6, 5)),
                reviewState = TransactionReviewState.POSTED,
            ),
        )

        val db = FakeDomainDatabase()
        val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))
        val summary = statsUc.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchor,
            currentTransactions = txs,
            categories = categories,
            zoneId = zone,
        )

        summary.grossExpenseCents shouldBe 10_000L
        summary.refundedCents shouldBe 4_000L
        summary.netExpenseCents shouldBe 6_000L
        summary.signedNetExpenseCents shouldBe 6_000L
        summary.netRefundExcessCents shouldBe 0L
        summary.positiveExpenseTotalCents shouldBe 10_000L

        val foodItem = summary.categoryBreakdown.single { it.categoryId == food.id }
        foodItem.amountCents shouldBe 10_000L
        foodItem.ratio shouldBe 1.0
        foodItem.transactionCount shouldBe 1
        foodItem.refundCount shouldBe 0

        val shoppingItem = summary.netRefundCategoryBreakdown.single { it.categoryId == shopping.id }
        shoppingItem.amountCents shouldBe -4_000L
        shoppingItem.ratio shouldBe 0.0
        shoppingItem.transactionCount shouldBe 0
        shoppingItem.refundCount shouldBe 1

        val categoriesById = categories.associateBy { it.id }
        ComputeStatsUseCase.computeCategoryDetail(txs, categoriesById, food.id, StatsPeriodType.MONTH, anchor, false, zone)
            .totalCents shouldBe 10_000L
        ComputeStatsUseCase.computeCategoryDetail(txs, categoriesById, shopping.id, StatsPeriodType.MONTH, anchor, false, zone)
            .totalCents shouldBe -4_000L
    }

    @Test
    fun `B09 two categories simultaneously net-refund leave all positive categories and ratios untouched`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val anchor = LocalDate.of(2026, 6, 15)
        fun atDay(date: LocalDate): Long = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        val food = Category(id = 1L, uid = "b09_food2", name = "餐饮美食", direction = Direction.EXPENSE)
        val transport = Category(id = 2L, uid = "b09_trans2", name = "交通出行", direction = Direction.EXPENSE)
        val shopping = Category(id = 3L, uid = "b09_shop2", name = "购物消费", direction = Direction.EXPENSE)
        val electronics = Category(id = 4L, uid = "b09_elec2", name = "数码电器", direction = Direction.EXPENSE)
        val categories = listOf(food, transport, shopping, electronics)

        val txs = listOf(
            // Last-month originals
            Transaction(id = 1L, uid = "b09-2-p1", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = shopping.id, occurredAtMs = atDay(LocalDate.of(2026, 5, 25))),
            Transaction(id = 2L, uid = "b09-2-p2", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = electronics.id, occurredAtMs = atDay(LocalDate.of(2026, 5, 26))),
            // This month: Shopping -40 (0 exp + 40 ref), Electronics -30 (10 exp + 40 ref), Food +100, Transport +50
            Transaction(id = 3L, uid = "b09-2-sr", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 4_000L, categoryId = shopping.id, refundOfId = 1L, occurredAtMs = atDay(LocalDate.of(2026, 6, 2))),
            Transaction(id = 4L, uid = "b09-2-ee", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 1_000L, categoryId = electronics.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 3))),
            Transaction(id = 5L, uid = "b09-2-er", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 4_000L, categoryId = electronics.id, refundOfId = 2L, occurredAtMs = atDay(LocalDate.of(2026, 6, 4))),
            Transaction(id = 6L, uid = "b09-2-fe", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = food.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 5))),
            Transaction(id = 7L, uid = "b09-2-te", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 5_000L, categoryId = transport.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 6))),
        )

        val db = FakeDomainDatabase()
        val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))
        val summary = statsUc.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchor,
            currentTransactions = txs,
            categories = categories,
            zoneId = zone,
        )

        summary.grossExpenseCents shouldBe 16_000L
        summary.refundedCents shouldBe 8_000L
        summary.netExpenseCents shouldBe 8_000L
        summary.signedNetExpenseCents shouldBe 8_000L
        summary.netRefundExcessCents shouldBe 0L
        summary.positiveExpenseTotalCents shouldBe 15_000L
        summary.categoryBreakdown.map { it.categoryId } shouldBe listOf(food.id, transport.id)

        val foodItem = summary.categoryBreakdown[0]
        val transportItem = summary.categoryBreakdown[1]
        foodItem.amountCents shouldBe 10_000L
        transportItem.amountCents shouldBe 5_000L
        (abs(foodItem.ratio - (10_000.0 / 15_000.0)) < 1e-4).shouldBeTrue()
        (abs(transportItem.ratio - (5_000.0 / 15_000.0)) < 1e-4).shouldBeTrue()
        (abs((foodItem.ratio + transportItem.ratio) - 1.0) < 1e-4).shouldBeTrue()

        summary.netRefundCategoryBreakdown.map { it.categoryId } shouldBe listOf(shopping.id, electronics.id)
        val shopItem = summary.netRefundCategoryBreakdown[0]
        val elecItem = summary.netRefundCategoryBreakdown[1]
        shopItem.amountCents shouldBe -4_000L
        shopItem.transactionCount shouldBe 0
        shopItem.refundCount shouldBe 1
        shopItem.ratio shouldBe 0.0
        elecItem.amountCents shouldBe -3_000L
        elecItem.transactionCount shouldBe 1
        elecItem.refundCount shouldBe 1
        elecItem.ratio shouldBe 0.0
        (summary.categoryBreakdown + summary.netRefundCategoryBreakdown).sumOf { it.amountCents } shouldBe 8_000L
    }

    @Test
    fun `B09 whole-period zero and negative net expense preserve positive categories instead of returning empty breakdown`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val anchor = LocalDate.of(2026, 6, 15)
        fun atDay(date: LocalDate): Long = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        val food = Category(id = 1L, uid = "b09_food3", name = "餐饮美食", direction = Direction.EXPENSE)
        val shopping = Category(id = 2L, uid = "b09_shop3", name = "购物消费", direction = Direction.EXPENSE)
        val electronics = Category(id = 3L, uid = "b09_elec3", name = "数码电器", direction = Direction.EXPENSE)
        val categories = listOf(food, shopping, electronics)
        val db = FakeDomainDatabase()
        val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))

        // (a) Exact net == 0 across two categories: Food +100, Shopping cross-month refund 100.
        val zeroNetTxs = listOf(
            Transaction(id = 1L, uid = "b09-3-prev", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = shopping.id, occurredAtMs = atDay(LocalDate.of(2026, 5, 29))),
            Transaction(id = 2L, uid = "b09-3-ref", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = shopping.id, refundOfId = 1L, occurredAtMs = atDay(LocalDate.of(2026, 6, 2))),
            Transaction(id = 3L, uid = "b09-3-food", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = food.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 5))),
        )
        val zeroSummary = statsUc.compute(StatsPeriodType.MONTH, anchor, zeroNetTxs, categories = categories, zoneId = zone)
        zeroSummary.grossExpenseCents shouldBe 10_000L
        zeroSummary.refundedCents shouldBe 10_000L
        zeroSummary.netExpenseCents shouldBe 0L
        zeroSummary.signedNetExpenseCents shouldBe 0L
        zeroSummary.netRefundExcessCents shouldBe 0L
        zeroSummary.positiveExpenseTotalCents shouldBe 10_000L
        zeroSummary.categoryBreakdown.single().categoryId shouldBe food.id
        zeroSummary.categoryBreakdown.single().amountCents shouldBe 10_000L
        zeroSummary.categoryBreakdown.single().ratio shouldBe 1.0
        zeroSummary.netRefundCategoryBreakdown.single().categoryId shouldBe shopping.id
        zeroSummary.netRefundCategoryBreakdown.single().amountCents shouldBe -10_000L
        zeroSummary.netRefundCategoryBreakdown.single().ratio shouldBe 0.0

        // (b) Negative unclamped period net (mixed): Food +40, Shopping cross-month refund 100 (net clamped to 0).
        val negNetTxs = listOf(
            Transaction(id = 1L, uid = "b09-3b-prev", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = shopping.id, occurredAtMs = atDay(LocalDate.of(2026, 5, 29))),
            Transaction(id = 2L, uid = "b09-3b-ref", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = shopping.id, refundOfId = 1L, occurredAtMs = atDay(LocalDate.of(2026, 6, 2))),
            Transaction(id = 3L, uid = "b09-3b-food", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 4_000L, categoryId = food.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 5))),
        )
        val negSummary = statsUc.compute(StatsPeriodType.MONTH, anchor, negNetTxs, categories = categories, zoneId = zone)
        negSummary.grossExpenseCents shouldBe 4_000L
        negSummary.refundedCents shouldBe 10_000L
        negSummary.netExpenseCents shouldBe 0L
        negSummary.signedNetExpenseCents shouldBe -6_000L
        negSummary.netRefundExcessCents shouldBe 6_000L
        negSummary.positiveExpenseTotalCents shouldBe 4_000L
        negSummary.categoryBreakdown.single().categoryId shouldBe food.id
        negSummary.categoryBreakdown.single().amountCents shouldBe 4_000L
        negSummary.categoryBreakdown.single().ratio shouldBe 1.0
        negSummary.netRefundCategoryBreakdown.single().categoryId shouldBe shopping.id
        negSummary.netRefundCategoryBreakdown.single().amountCents shouldBe -10_000L

        // (c) Refund-only month (gross == 0, two net-refund categories): clamped net == 0, signed net == -60.
        val refundOnlyTxs = listOf(
            Transaction(id = 1L, uid = "b09-3r-ref1", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 4_000L, categoryId = shopping.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 2))),
            Transaction(id = 2L, uid = "b09-3r-ref2", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 2_000L, categoryId = electronics.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 3))),
        )
        val refundOnlySummary = statsUc.compute(StatsPeriodType.MONTH, anchor, refundOnlyTxs, categories = categories, zoneId = zone)
        refundOnlySummary.grossExpenseCents shouldBe 0L
        refundOnlySummary.refundedCents shouldBe 6_000L
        refundOnlySummary.netExpenseCents shouldBe 0L
        refundOnlySummary.signedNetExpenseCents shouldBe -6_000L
        refundOnlySummary.netRefundExcessCents shouldBe 6_000L
        refundOnlySummary.positiveExpenseTotalCents shouldBe 0L
        refundOnlySummary.categoryBreakdown shouldBe emptyList()
        refundOnlySummary.netRefundCategoryBreakdown.map { it.categoryId to it.amountCents } shouldBe listOf(
            shopping.id to -4_000L,
            electronics.id to -2_000L,
        )

        // (d) Same-category full refund: Food +100 and Food -100 cancel cleanly to empty breakdowns.
        val sameCatTxs = listOf(
            Transaction(id = 1L, uid = "b09-3c-exp", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 10_000L, categoryId = food.id, occurredAtMs = atDay(LocalDate.of(2026, 6, 1))),
            Transaction(id = 2L, uid = "b09-3c-ref", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = 10_000L, categoryId = food.id, refundOfId = 1L, occurredAtMs = atDay(LocalDate.of(2026, 6, 2))),
        )
        val sameCatSummary = statsUc.compute(StatsPeriodType.MONTH, anchor, sameCatTxs, categories = categories, zoneId = zone)
        sameCatSummary.netExpenseCents shouldBe 0L
        sameCatSummary.signedNetExpenseCents shouldBe 0L
        sameCatSummary.categoryBreakdown shouldBe emptyList()
        sameCatSummary.netRefundCategoryBreakdown shouldBe emptyList()
    }

    @Test
    fun `B09 adding unrelated cross-month refunds never mutates positive category breakdown amounts or ratios`() =
        runBugProperty(
            bugId = "B09",
            testName = "unrelated_cross_month_refunds_preserve_positive_categories_and_ratios",
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val anchor = LocalDate.of(2026, 6, 15)
            val ts = anchor.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val categories = listOf(
                Category(id = 1L, uid = "c1", name = "餐饮", direction = Direction.EXPENSE),
                Category(id = 2L, uid = "c2", name = "交通", direction = Direction.EXPENSE),
                Category(id = 3L, uid = "c3", name = "购物", direction = Direction.EXPENSE),
                Category(id = 4L, uid = "c4", name = "数码", direction = Direction.EXPENSE),
            )
            val db = FakeDomainDatabase()
            val statsUc = ComputeStatsUseCase(db.txRepo, db.categoryRepo, db.budgetRepo, TestClockPort(zone = zone))
            checkAll(
                config,
                Arb.long(100L..500_000L),
                Arb.long(100L..500_000L),
                Arb.long(100L..800_000L),
                Arb.long(100L..800_000L),
            ) { foodAmt, transAmt, shopRef, elecRef ->
                val baseTxs = listOf(
                    Transaction(id = 1L, uid = "u1", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = foodAmt, categoryId = 1L, occurredAtMs = ts),
                    Transaction(id = 2L, uid = "u2", ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = transAmt, categoryId = 2L, occurredAtMs = ts),
                )
                val withRefunds = baseTxs + listOf(
                    Transaction(id = 3L, uid = "u3", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = shopRef, categoryId = 3L, occurredAtMs = ts),
                    Transaction(id = 4L, uid = "u4", ledgerId = 1L, type = TransactionKind.REFUND, amountCents = elecRef, categoryId = 4L, occurredAtMs = ts),
                )
                val baseSummary = statsUc.compute(StatsPeriodType.MONTH, anchor, baseTxs, categories = categories, zoneId = zone)
                val refundSummary = statsUc.compute(StatsPeriodType.MONTH, anchor, withRefunds, categories = categories, zoneId = zone)

                refundSummary.categoryBreakdown shouldBe baseSummary.categoryBreakdown
                refundSummary.positiveExpenseTotalCents shouldBe (foodAmt + transAmt)
                refundSummary.signedNetExpenseCents shouldBe (foodAmt + transAmt - shopRef - elecRef)
                refundSummary.netExpenseCents shouldBe refundSummary.signedNetExpenseCents.coerceAtLeast(0L)
                refundSummary.netRefundCategoryBreakdown.sumOf { it.amountCents } shouldBe -(shopRef + elecRef)
                (abs(refundSummary.categoryBreakdown.sumOf { it.ratio } - 1.0) < 1e-4).shouldBeTrue()
            }
        }
}

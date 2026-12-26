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
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.domain.usecase.BudgetCycleWindow
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.math.BigInteger
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Property-based tests for [BudgetCycleCalculator] (SSOT):
 * - Monthly custom start day (`1..31`) containment, seamless adjacent continuity (zero gaps /
 *   zero overlaps), leap/non-leap Feb & 31st rollovers, and `startDay == 1` natural-month equivalence.
 * - Weekly cycle 7-day closed intervals for Monday / Sunday (and arbitrary weekday) starts.
 * - Remaining days and integer-cent daily allowance bounds (zero floating-point).
 * - Unified [BudgetCycleCalculator.evaluateBudgetsForDate] subcategory roll-up, `yearMonth`
 *   precedence, refund deduction, discount actual-paid semantics, and `REVIEW`/`TRANSFER` exclusion.
 */
class BudgetCycleCalculatorPropertyTest {

    private val edgeDates: List<LocalDate> = listOf(
        LocalDate.of(2000, 2, 29),
        LocalDate.of(2024, 2, 28),
        LocalDate.of(2024, 2, 29),
        LocalDate.of(2024, 3, 1),
        LocalDate.of(2024, 3, 31),
        LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 1, 31),
        LocalDate.of(2026, 2, 1),
        LocalDate.of(2026, 2, 27),
        LocalDate.of(2026, 2, 28),
        LocalDate.of(2026, 3, 1),
        LocalDate.of(2026, 3, 30),
        LocalDate.of(2026, 3, 31),
        LocalDate.of(2026, 4, 30),
        LocalDate.of(2026, 5, 1),
        LocalDate.of(2026, 12, 14),
        LocalDate.of(2026, 12, 15),
        LocalDate.of(2026, 12, 26),
        LocalDate.of(2026, 12, 31),
        LocalDate.of(2027, 1, 1),
    )

    private val dateArb: Arb<LocalDate> = SyntheticArbs.localDate(2000, 2099).withEdgecases(edgeDates)

    @Test
    fun `T4-CYCLE-01 resolveMonthlyCycle is inclusive, seamlessly contiguous, and matches natural month for startDay 1`() =
        runBugProperty(
            bugId = "T4-CYCLE-01",
            testName = "monthly_cycle_containment_continuity_and_edge_dates",
        ) { config ->
            val rawStartDayArb = Arb.int(-5..40).withEdgecases(-5, 0, 1, 2, 14, 15, 28, 29, 30, 31, 32, 40)

            checkAll(config, dateArb, rawStartDayArb) { anchor, rawStartDay ->
                val safeDay = BudgetCycleCalculator.normalizeMonthStartDay(rawStartDay)
                safeDay shouldBeInRange 1..31
                if (rawStartDay < 1) safeDay shouldBe 1
                if (rawStartDay > 31) safeDay shouldBe 31

                val window = BudgetCycleCalculator.resolveMonthlyCycle(anchor, rawStartDay)
                window shouldBe BudgetCycleCalculator.resolveMonthlyCycle(anchor, safeDay)

                // Containment & exact half-open / closed relationship
                anchor.isBefore(window.startDate).shouldBeFalse()
                anchor.isAfter(window.endInclusiveDate).shouldBeFalse()
                window.endExclusiveDate shouldBe window.endInclusiveDate.plusDays(1)
                window.totalDays shouldBeInRange 28..31

                // Partition idempotence at window endpoints
                BudgetCycleCalculator.resolveMonthlyCycle(window.startDate, safeDay) shouldBe window
                BudgetCycleCalculator.resolveMonthlyCycle(window.endInclusiveDate, safeDay) shouldBe window

                // Seamless adjacent continuity (zero gaps, zero overlaps)
                val prev = BudgetCycleCalculator.resolveMonthlyCycle(window.startDate.minusDays(1), safeDay)
                prev.endExclusiveDate shouldBe window.startDate
                prev.endInclusiveDate shouldBe window.startDate.minusDays(1)

                val next = BudgetCycleCalculator.resolveMonthlyCycle(window.endExclusiveDate, safeDay)
                next.startDate shouldBe window.endExclusiveDate

                // startDay == 1 degenerates identically to natural calendar month
                if (safeDay == 1) {
                    val ym = YearMonth.from(anchor)
                    window.startDate shouldBe ym.atDay(1)
                    window.endInclusiveDate shouldBe ym.atEndOfMonth()
                    window.endExclusiveDate shouldBe ym.plusMonths(1).atDay(1)
                }
            }

            // Explicit golden boundary assertions (leap year, non-leap Feb, 31st rollover, cross-year)
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2026, 12, 26), 1) shouldBe
                BudgetCycleWindow(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 1))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2026, 12, 26), 15) shouldBe
                BudgetCycleWindow(LocalDate.of(2026, 12, 15), LocalDate.of(2027, 1, 14), LocalDate.of(2027, 1, 15))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2026, 12, 10), 15) shouldBe
                BudgetCycleWindow(LocalDate.of(2026, 11, 15), LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 15))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2026, 2, 15), 31) shouldBe
                BudgetCycleWindow(LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 27), LocalDate.of(2026, 2, 28))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2026, 2, 28), 31) shouldBe
                BudgetCycleWindow(LocalDate.of(2026, 2, 28), LocalDate.of(2026, 3, 30), LocalDate.of(2026, 3, 31))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2024, 2, 28), 31) shouldBe
                BudgetCycleWindow(LocalDate.of(2024, 1, 31), LocalDate.of(2024, 2, 28), LocalDate.of(2024, 2, 29))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2024, 2, 29), 31) shouldBe
                BudgetCycleWindow(LocalDate.of(2024, 2, 29), LocalDate.of(2024, 3, 30), LocalDate.of(2024, 3, 31))
            BudgetCycleCalculator.resolveMonthlyCycle(LocalDate.of(2024, 2, 29), 29) shouldBe
                BudgetCycleWindow(LocalDate.of(2024, 2, 29), LocalDate.of(2024, 3, 28), LocalDate.of(2024, 3, 29))
        }

    @Test
    fun `T4-CYCLE-02 resolveWeeklyCycle produces exact 7-day seamless windows for Monday and Sunday starts`() =
        runBugProperty(
            bugId = "T4-CYCLE-02",
            testName = "weekly_cycle_7_day_containment_and_continuity",
        ) { config ->
            val weekStartArb = Arb.enum<DayOfWeek>().withEdgecases(DayOfWeek.MONDAY, DayOfWeek.SUNDAY)

            checkAll(config, dateArb, weekStartArb) { anchor, weekStart ->
                val window = BudgetCycleCalculator.resolveWeeklyCycle(anchor, weekStart)
                window.startDate.dayOfWeek shouldBe weekStart
                window.endInclusiveDate shouldBe window.startDate.plusDays(6)
                window.endExclusiveDate shouldBe window.startDate.plusDays(7)
                window.totalDays shouldBe 7
                anchor.isBefore(window.startDate).shouldBeFalse()
                anchor.isAfter(window.endInclusiveDate).shouldBeFalse()

                BudgetCycleCalculator.resolveWeeklyCycle(window.startDate, weekStart) shouldBe window
                BudgetCycleCalculator.resolveWeeklyCycle(window.endInclusiveDate, weekStart) shouldBe window

                val prev = BudgetCycleCalculator.resolveWeeklyCycle(window.startDate.minusDays(1), weekStart)
                prev.endExclusiveDate shouldBe window.startDate
                val next = BudgetCycleCalculator.resolveWeeklyCycle(window.endExclusiveDate, weekStart)
                next.startDate shouldBe window.endExclusiveDate
            }
        }

    @Test
    fun `T4-CYCLE-03 computeRemainingDaysAndDailyCents enforces exact integer-cent division across past current and future windows`() =
        runBugProperty(
            bugId = "T4-CYCLE-03",
            testName = "remaining_days_and_integer_daily_allowance",
        ) { config ->
            val offsetArb = Arb.int(-40..40).withEdgecases(-40, -1, 0, 1, 6, 7, 27, 28, 30, 31, 40)
            val remainingArb = Arb.choice(
                Arb.long(-100_000L..0L),
                Arb.long(1L..100L),
                Arb.long(1L..Money.MAX_CENTS),
                Arb.element(-1L, 0L, 1L, 6L, 7L, 100L, Money.MAX_CENTS, Long.MAX_VALUE / 2),
            )
            val startDayArb = Arb.int(1..31).withEdgecases(1, 15, 28, 29, 30, 31)

            checkAll(
                config,
                Arb.enum<BudgetPeriodType>(),
                dateArb,
                startDayArb,
                Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
                offsetArb,
                remainingArb,
            ) { periodType, anchor, startDay, weekStart, todayOffset, remainingCents ->
                val window = BudgetCycleCalculator.resolveCycle(
                    periodType = periodType,
                    anchorDate = anchor,
                    monthStartDay = startDay,
                    weekStartsOn = weekStart,
                )
                val today = window.startDate.plusDays(todayOffset.toLong())
                val (days, daily) = BudgetCycleCalculator.computeRemainingDaysAndDailyCents(
                    window = window,
                    today = today,
                    remainingCents = remainingCents,
                )

                when {
                    today.isAfter(window.endInclusiveDate) -> {
                        days shouldBe 0
                        daily.shouldBeNull()
                    }
                    today.isBefore(window.startDate) -> {
                        days shouldBe window.totalDays
                        if (remainingCents > 0L) {
                            daily shouldBe (remainingCents / window.totalDays.toLong())
                        } else {
                            daily shouldBe 0L
                        }
                    }
                    else -> {
                        val expectedDays = (ChronoUnit.DAYS.between(today, window.endInclusiveDate) + 1L).toInt()
                        days shouldBe expectedDays
                        days shouldBeInRange 1..window.totalDays
                        if (remainingCents > 0L) {
                            val d = daily.shouldNotBeNull()
                            d shouldBe (remainingCents / expectedDays.toLong())
                            (d >= 0L).shouldBeTrue()
                            val product = BigInteger.valueOf(d).multiply(BigInteger.valueOf(expectedDays.toLong()))
                            val nextProduct = BigInteger.valueOf(d + 1L).multiply(BigInteger.valueOf(expectedDays.toLong()))
                            val remBig = BigInteger.valueOf(remainingCents)
                            (product <= remBig).shouldBeTrue()
                            (nextProduct > remBig).shouldBeTrue()
                        } else {
                            daily shouldBe 0L
                        }
                    }
                }
            }
        }

    @Test
    fun `T4-CYCLE-04 evaluateBudgetsForDate preserves subcategory roll-up, yearMonth precedence, refund deduction, and exclusions`() =
        runBugProperty(
            bugId = "T4-CYCLE-04",
            testName = "evaluate_budgets_subcategory_rollup_yearmonth_precedence_and_exclusions",
            iterations = 100,
        ) { config ->
            val zone = ZoneId.of("Asia/Shanghai")
            val amtArb = SyntheticArbs.realisticBillCents()
            val startDayArb = Arb.int(1..31).withEdgecases(1, 15, 28, 31)

            checkAll(
                config,
                dateArb,
                startDayArb,
                Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
                amtArb,
                amtArb,
                amtArb,
                amtArb,
            ) { anchor, startDay, weekStart, parentExp, childExp, rawRefund, discount ->
                val childRefund = rawRefund.coerceAtMost(childExp)
                val ts = anchor.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

                val parentCat = Category(id = 1L, uid = "c_parent", name = "餐饮美食", direction = Direction.EXPENSE)
                val childCat = Category(id = 2L, uid = "c_child", name = "咖啡茶饮", direction = Direction.EXPENSE, parentId = 1L)
                val grandChildCat = Category(id = 3L, uid = "c_grand", name = "手冲咖啡", direction = Direction.EXPENSE, parentId = 2L)
                val cyclicA = Category(id = 10L, uid = "c_cyc_a", name = "循环A", direction = Direction.EXPENSE, parentId = 11L)
                val cyclicB = Category(id = 11L, uid = "c_cyc_b", name = "循环B", direction = Direction.EXPENSE, parentId = 10L)
                val categories = listOf(parentCat, childCat, grandChildCat, cyclicA, cyclicB)

                val txs = listOf(
                    Transaction(
                        id = 1L,
                        uid = "t1",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = parentExp,
                        categoryId = parentCat.id,
                        occurredAtMs = ts,
                        discountCents = discount,
                    ),
                    Transaction(
                        id = 2L,
                        uid = "t2",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = childExp,
                        categoryId = grandChildCat.id,
                        occurredAtMs = ts + 1_000L,
                    ),
                    Transaction(
                        id = 3L,
                        uid = "t3",
                        ledgerId = 1L,
                        type = TransactionKind.REFUND,
                        amountCents = childRefund,
                        categoryId = grandChildCat.id,
                        refundOfId = 2L,
                        occurredAtMs = ts + 2_000L,
                    ),
                    // Non-budgetable: REVIEW, TRANSFER, INCOME
                    Transaction(
                        id = 4L,
                        uid = "t4",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = 99_900L,
                        categoryId = parentCat.id,
                        occurredAtMs = ts + 3_000L,
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                    Transaction(
                        id = 5L,
                        uid = "t5",
                        ledgerId = 1L,
                        type = TransactionKind.TRANSFER,
                        amountCents = 88_800L,
                        accountId = 1L,
                        toAccountId = 2L,
                        occurredAtMs = ts + 4_000L,
                    ),
                    Transaction(
                        id = 6L,
                        uid = "t6",
                        ledgerId = 1L,
                        type = TransactionKind.INCOME,
                        amountCents = 77_700L,
                        occurredAtMs = ts + 5_000L,
                    ),
                    // Cyclic parentId guard check (must terminate and count once)
                    Transaction(
                        id = 7L,
                        uid = "t7",
                        ledgerId = 1L,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_000L,
                        categoryId = cyclicA.id,
                        occurredAtMs = ts + 6_000L,
                    ),
                )

                val targetYm = anchor.year * 100 + anchor.monthValue
                val budgets = listOf(
                    // Generic vs period-specific MONTHLY total budget -> specific must win!
                    Budget(id = 101L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.MONTHLY, yearMonth = 0, limitCents = 200_000L),
                    Budget(id = 102L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.MONTHLY, yearMonth = targetYm, limitCents = 500_000L),
                    // Parent category budget & child category budget
                    Budget(id = 103L, ledgerId = 1L, categoryId = parentCat.id, periodType = BudgetPeriodType.MONTHLY, yearMonth = 0, limitCents = 300_000L),
                    Budget(id = 104L, ledgerId = 1L, categoryId = childCat.id, periodType = BudgetPeriodType.MONTHLY, yearMonth = 0, limitCents = 150_000L),
                    // Cyclic category budget
                    Budget(id = 105L, ledgerId = 1L, categoryId = cyclicB.id, periodType = BudgetPeriodType.MONTHLY, yearMonth = 0, limitCents = 50_000L),
                    // Weekly overall budget
                    Budget(id = 201L, ledgerId = 1L, categoryId = null, periodType = BudgetPeriodType.WEEKLY, yearMonth = 0, limitCents = 100_000L),
                )

                val evaluated = BudgetCycleCalculator.evaluateBudgetsForDate(
                    budgets = budgets,
                    transactions = txs,
                    categories = categories,
                    anchorDate = anchor,
                    today = anchor,
                    zoneId = zone,
                    monthStartDay = startDay,
                    weekStartsOn = weekStart,
                )
                val byId = evaluated.associateBy { it.budget.id }

                // Specific yearMonth=targetYm overrides generic yearMonth=0
                byId[101L].shouldBeNull()
                val monthlyTotal = byId[102L].shouldNotBeNull()
                val expectedChildNet = childExp - childRefund
                val expectedParentNet = parentExp + expectedChildNet
                val expectedTotalNet = expectedParentNet + 1_000L

                monthlyTotal.spentCents shouldBe expectedTotalNet
                monthlyTotal.limitCents shouldBe 500_000L
                val expectedMonthWindow = BudgetCycleCalculator.resolveMonthlyCycle(anchor, startDay)
                monthlyTotal.cycleStartDate shouldBe expectedMonthWindow.startDate
                monthlyTotal.cycleEndDate shouldBe expectedMonthWindow.endInclusiveDate

                // Subcategory roll-up (grandchild -> child -> parent) with zero double counting
                byId[103L].shouldNotBeNull().spentCents shouldBe expectedParentNet
                byId[104L].shouldNotBeNull().spentCents shouldBe expectedChildNet
                byId[105L].shouldNotBeNull().spentCents shouldBe 1_000L

                // Weekly budget evaluated independently with its own 7-day cycle window
                val weeklyTotal = byId[201L].shouldNotBeNull()
                weeklyTotal.spentCents shouldBe expectedTotalNet
                val expectedWeekWindow = BudgetCycleCalculator.resolveWeeklyCycle(anchor, weekStart)
                weeklyTotal.cycleStartDate shouldBe expectedWeekWindow.startDate
                weeklyTotal.cycleEndDate shouldBe expectedWeekWindow.endInclusiveDate
            }
        }
}

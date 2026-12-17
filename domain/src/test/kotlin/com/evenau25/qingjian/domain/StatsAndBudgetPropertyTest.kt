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
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual as shouldBeLongGreaterThanOrEqual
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
import io.kotest.property.checkAll
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

/**
 * `BUG-DOM-05`: Stats & budget safety across `WEEK` / `MONTH` / `YEAR`:
 * - `Σ(categoryBreakdown) == netExpenseCents` and `Σ(incomeCategoryBreakdown) == totalIncomeCents`.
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

            // Exact cent conservation across expense & income breakdowns.
            summary.netExpenseCents shouldBeLongGreaterThanOrEqual 0L
            summary.netExpenseCents shouldBe (summary.grossExpenseCents - summary.refundedCents).coerceAtLeast(0L)
            summary.categoryBreakdown.sumOf { it.amountCents } shouldBe summary.netExpenseCents
            summary.incomeCategoryBreakdown.sumOf { it.amountCents } shouldBe summary.totalIncomeCents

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
            for (item in summary.categoryBreakdown + summary.incomeCategoryBreakdown) {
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
}

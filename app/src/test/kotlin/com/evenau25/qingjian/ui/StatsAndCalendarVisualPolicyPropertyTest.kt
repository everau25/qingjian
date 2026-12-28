/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.calendar.calendarHeatTintAlpha
import com.evenau25.qingjian.ui.calendar.computeCalendarMonthTotals
import com.evenau25.qingjian.ui.calendar.resolveCalendarHeatLevel
import com.evenau25.qingjian.ui.state.computeCalendarDayTotals
import com.evenau25.qingjian.ui.state.computeHomeSummary
import com.evenau25.qingjian.ui.components.RootShieldVisualState
import com.evenau25.qingjian.ui.components.computeMonotoneCubicSlopes
import com.evenau25.qingjian.ui.components.defaultTrendAverageLabelPrefix
import com.evenau25.qingjian.ui.components.formatTrendAverageBadgeText
import com.evenau25.qingjian.ui.components.resolveRootShieldVisualState
import com.evenau25.qingjian.ui.components.shouldShowHomeRootRecoveryBanner
import com.evenau25.qingjian.ui.mine.resolveMineRootStatusLabel
import com.evenau25.qingjian.ui.stats.resolveTrendAverageReference
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.doubles.shouldBeLessThanOrEqual as shouldDoubleBeLessThanOrEqual
import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.collection
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Property-based & exhaustive visual policy tests covering:
 * 1. Fritsch-Carlson monotone cubic slope computation ([computeMonotoneCubicSlopes]):
 *    finite outputs, zero-clamping on flat segments/extrema, monotonicity preservation on cubic
 *    interpolants (zero overshoot / negative undershoot), and safety on sparse/single-peak/non-finite inputs.
 * 2. Calendar spending heat-level classifier ([resolveCalendarHeatLevel]):
 *    strictly in `0..3`, `0` when privacy-masked or non-positive, and monotonically non-decreasing with spend.
 * 3. Pure-Root status chrome policies ([resolveRootShieldVisualState], [shouldShowHomeRootRecoveryBanner]):
 *    exhaustive verification across all nullable/boolean state combinations.
 */
@OptIn(ExperimentalKotest::class)
class StatsAndCalendarVisualPolicyPropertyTest {

    @Test
    fun computeMonotoneCubicSlopesAreFiniteZeroClampedAndPreserveMonotonicity() = runBugProperty(
        bugId = "UI-TREND-MONOTONE",
        testName = "compute_monotone_cubic_slopes_invariants",
    ) { config ->
        // Edge cases: empty, single point, constant, all-zero, single-peak sparse month, and non-finite inputs.
        computeMonotoneCubicSlopes(emptyList()) shouldBe emptyList()
        computeMonotoneCubicSlopes(listOf(0.5f)) shouldBe listOf(0f)
        computeMonotoneCubicSlopes(List(31) { 0f }).all { it == 0f }.shouldBeTrue()
        computeMonotoneCubicSlopes(List(12) { 0.42f }).all { it == 0f }.shouldBeTrue()

        val singlePeak = MutableList(31) { 0f }.apply { this[14] = 1f }
        val singlePeakSlopes = computeMonotoneCubicSlopes(singlePeak)
        singlePeakSlopes.size shouldBe 31
        singlePeakSlopes.all(Float::isFinite).shouldBeTrue()
        singlePeakSlopes[14] shouldBe 0f // local peak is zero-clamped
        for (i in 0 until 13) singlePeakSlopes[i] shouldBe 0f
        for (i in 16 until 31) singlePeakSlopes[i] shouldBe 0f

        val nonFinite = listOf(Float.NaN, 0.5f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1f)
        val nonFiniteSlopes = computeMonotoneCubicSlopes(nonFinite)
        nonFiniteSlopes.size shouldBe nonFinite.size
        nonFiniteSlopes.all(Float::isFinite).shouldBeTrue()

        // Property test over arbitrary normalized [0f, 1f] series (dense + sparse zeros).
        val valueArb = Arb.choice(
            Arb.of(0f, 0f, 0f, 0.25f, 0.5f, 1f),
            Arb.float(0f, 1f, includeNonFiniteEdgeCases = false),
        )
        val seriesArb = Arb.list(valueArb, 0..31)

        checkAll(config, seriesArb) { values ->
            val slopes = computeMonotoneCubicSlopes(values)
            slopes.size shouldBe values.size

            for (s in slopes) {
                s.isFinite().shouldBeTrue()
            }

            // Verify segment-level Fritsch-Carlson constraints and sample the Hermite cubic for zero overshoot.
            for (k in 0 until values.lastIndex) {
                val y0 = values[k]
                val y1 = values[k + 1]
                val d = y1 - y0
                val m0 = slopes[k]
                val m1 = slopes[k + 1]

                if (d == 0f) {
                    m0 shouldBe 0f
                    m1 shouldBe 0f
                } else {
                    val alpha = m0 / d
                    val beta = m1 / d
                    alpha shouldBeGreaterThanOrEqual -1e-5f
                    beta shouldBeGreaterThanOrEqual -1e-5f
                    hypot(alpha.toDouble(), beta.toDouble()) shouldDoubleBeLessThanOrEqual 3.001

                    val lo = minOf(y0, y1) - 1e-4f
                    val hi = maxOf(y0, y1) + 1e-4f
                    var prevSample = y0
                    for (step in 1..10) {
                        val t = step / 10f
                        val sample = evalCubicHermite(y0, y1, m0, m1, t)
                        sample.isFinite().shouldBeTrue()
                        sample shouldBeGreaterThanOrEqual lo
                        sample shouldBeLessThanOrEqual hi
                        sample shouldBeGreaterThanOrEqual -1e-4f
                        if (d > 0f) {
                            sample shouldBeGreaterThanOrEqual (prevSample - 1e-4f)
                        } else {
                            sample shouldBeLessThanOrEqual (prevSample + 1e-4f)
                        }
                        prevSample = sample
                    }
                }
            }

            // Local interior extrema must have zero slope.
            for (i in 1 until values.lastIndex) {
                val prevDelta = values[i] - values[i - 1]
                val nextDelta = values[i + 1] - values[i]
                if ((prevDelta > 0f && nextDelta < 0f) || (prevDelta < 0f && nextDelta > 0f)) {
                    abs(slopes[i]) shouldBeLessThanOrEqual 1e-6f
                }
            }
        }
    }

    @Test
    fun resolveCalendarHeatLevelIsBoundedZeroOnMaskOrZeroAndMonotonic() = runBugProperty(
        bugId = "UI-CALENDAR-HEAT",
        testName = "resolve_calendar_heat_level_bounded_and_monotonic",
    ) { config ->
        val centsArb = Arb.choice(
            Arb.long(-10_000L..0L),
            Arb.long(1L..100_000L),
            Arb.long(100_001L..50_000_000L),
        ).withEdgecases(Long.MIN_VALUE, -1L, 0L, 1L, 33L, 34L, 66L, 67L, 100L, Long.MAX_VALUE)

        checkAll(config, centsArb, centsArb, Arb.boolean()) { dayExpense, maxMonthExpense, privacyMask ->
            val level = resolveCalendarHeatLevel(dayExpense, maxMonthExpense, privacyMask)
            level shouldBeInRange 0..3

            if (privacyMask || dayExpense <= 0L || maxMonthExpense <= 0L) {
                level shouldBe 0
            } else {
                level shouldBeInRange 1..3
            }

            val alpha = calendarHeatTintAlpha(level)
            alpha shouldBeGreaterThanOrEqual 0f
            alpha shouldBeLessThanOrEqual 0.20f
            if (level == 0) {
                alpha shouldBe 0f
            } else {
                (alpha > 0f).shouldBeTrue()
            }
        }

        // Monotonicity: for any fixed positive maxMonthExpense, higher spend never lowers heat level.
        val positiveCentsArb = Arb.long(1L..10_000_000L).withEdgecases(1L, 33L, 34L, 66L, 67L, 100L, Long.MAX_VALUE)
        checkAll(config, positiveCentsArb, positiveCentsArb, positiveCentsArb) { a, b, maxExpense ->
            val lowSpend = minOf(a, b)
            val highSpend = maxOf(a, b)
            val lowLevel = resolveCalendarHeatLevel(lowSpend, maxExpense, privacyMask = false)
            val highLevel = resolveCalendarHeatLevel(highSpend, maxExpense, privacyMask = false)
            lowLevel shouldBeLessThanOrEqual highLevel
            calendarHeatTintAlpha(lowLevel) shouldBeLessThanOrEqual calendarHeatTintAlpha(highLevel)
        }

        // Explicit threshold boundary checks on max = 300 cents.
        resolveCalendarHeatLevel(0L, 300L, privacyMask = false) shouldBe 0
        resolveCalendarHeatLevel(99L, 300L, privacyMask = false) shouldBe 1
        resolveCalendarHeatLevel(100L, 300L, privacyMask = false) shouldBe 2
        resolveCalendarHeatLevel(200L, 300L, privacyMask = false) shouldBe 2
        resolveCalendarHeatLevel(201L, 300L, privacyMask = false) shouldBe 3
        resolveCalendarHeatLevel(300L, 300L, privacyMask = false) shouldBe 3
        resolveCalendarHeatLevel(500L, 300L, privacyMask = false) shouldBe 3
        resolveCalendarHeatLevel(300L, 300L, privacyMask = true) shouldBe 0
    }

    @Test
    fun rootShieldVisualStateAndHomeRecoveryBannerAreExhaustivelyCorrect() = runBugProperty(
        bugId = "UI-ROOT-CHROME",
        testName = "root_shield_and_recovery_banner_exhaustive_states",
    ) { config ->
        val nullableHealthStates: List<Boolean?> = listOf(true, false, null)

        // Exhaustive 3-state mapping for resolveRootShieldVisualState.
        val reachedStates = mutableSetOf<RootShieldVisualState>()
        checkAll(
            config.copy(iterations = nullableHealthStates.size),
            Exhaustive.collection(nullableHealthStates),
        ) { rootHealthy ->
            val actual = resolveRootShieldVisualState(rootHealthy)
            reachedStates += actual
            val expected = when (rootHealthy) {
                true -> RootShieldVisualState.HEALTHY
                null -> RootShieldVisualState.PAUSED
                false -> RootShieldVisualState.ATTENTION
            }
            actual shouldBe expected
        }
        reachedStates shouldBe RootShieldVisualState.entries.toSet()

        // Exhaustive 6-state matrix (2 x 3) for legacy 2-arg call to shouldShowHomeRootRecoveryBanner.
        val visitedBannerPairs = mutableSetOf<Pair<Boolean, Boolean?>>()
        checkAll(
            config.copy(iterations = 6),
            Exhaustive.boolean(),
            Exhaustive.collection(nullableHealthStates),
        ) { autoEnabled, rootHealthy ->
            visitedBannerPairs += autoEnabled to rootHealthy
            val showBanner = shouldShowHomeRootRecoveryBanner(
                autoBookkeepingEnabled = autoEnabled,
                rootHealthy = rootHealthy,
            )
            if (autoEnabled && rootHealthy == false) {
                showBanner.shouldBeTrue()
            } else {
                showBanner.shouldBeFalse()
            }
        }
        visitedBannerPairs.size shouldBe 6

        // P1-21: Exhaustive 24-state matrix (2 x 2 x 2 x 3) covering bank-notification-only mode.
        val visitedFullMatrix = mutableSetOf<List<Any?>>()
        checkAll(
            config.copy(iterations = 24),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
            Exhaustive.collection(nullableHealthStates),
        ) { autoEnabled, bankEnabled, hasBankSources, rootHealthy ->
            visitedFullMatrix += listOf(autoEnabled, bankEnabled, hasBankSources, rootHealthy)
            val showBanner = shouldShowHomeRootRecoveryBanner(
                autoBookkeepingEnabled = autoEnabled,
                rootHealthy = rootHealthy,
                bankNotifyEnabled = bankEnabled,
                hasEnabledBankNotifySources = hasBankSources,
            )
            val anyCapture = autoEnabled || (bankEnabled && hasBankSources)
            showBanner shouldBe (anyCapture && rootHealthy == false)
        }
        visitedFullMatrix.size shouldBe 24

        // Structural guard: HomeScreen must forward bankNotifyEnabled and enabledBankNotifyIds.isNotEmpty().
        val repoRoot = generateSequence(java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile) {
            it.parentFile
        }.firstNotNullOfOrNull { dir ->
            when {
                java.io.File(dir, "settings.gradle.kts").isFile &&
                    java.io.File(dir, "app/build.gradle.kts").isFile -> dir
                java.io.File(dir, "qingjian/settings.gradle.kts").isFile &&
                    java.io.File(dir, "qingjian/app/build.gradle.kts").isFile -> java.io.File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")
        val homeSrc = java.io.File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/home/HomeScreen.kt",
        ).readText(Charsets.UTF_8)
        homeSrc.contains("bankNotifyEnabled = state.prefs.bankNotifyEnabled").shouldBeTrue()
        homeSrc.contains("hasEnabledBankNotifySources = state.prefs.enabledBankNotifyIds.isNotEmpty()").shouldBeTrue()
    }

    @Test
    fun resolveMineRootStatusLabelCoversAllFiveBranchesExhaustively() = runBugProperty(
        bugId = "UI-MINE-ROOT-STATUS",
        testName = "resolve_mine_root_status_label_exhaustive_branches",
    ) { config ->
        val nullableHealthStates: List<Boolean?> = listOf(true, false, null)
        val visited = mutableSetOf<Triple<Boolean?, Boolean, Boolean>>()
        val reachedLabels = mutableSetOf<String>()

        checkAll(
            config.copy(iterations = 12),
            Exhaustive.collection(nullableHealthStates),
            Exhaustive.boolean(),
            Exhaustive.boolean(),
        ) { rootHealthy, autoEnabled, rootAuthorized ->
            visited += Triple(rootHealthy, autoEnabled, rootAuthorized)
            val label = resolveMineRootStatusLabel(
                rootHealthy = rootHealthy,
                autoBookkeepingEnabled = autoEnabled,
                rootAuthorized = rootAuthorized,
            )
            reachedLabels += label
            val expected = when {
                rootHealthy == true && autoEnabled -> "运行中 · 纯 Root 自动记账"
                rootHealthy == true && !autoEnabled -> "银行通知守卫运行中 · 前台总闸已关"
                rootHealthy == false && !rootAuthorized -> "待授权 Root 权限"
                rootHealthy == false -> "守卫需检测或恢复"
                else -> "已暂停 · 点击配置纯 Root 守卫"
            }
            label shouldBe expected
        }

        visited.size shouldBe 12
        reachedLabels.size shouldBe 5
    }

    private fun evalCubicHermite(y0: Float, y1: Float, m0: Float, m1: Float, t: Float): Float {
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return h00 * y0 + h10 * m0 + h01 * y1 + h11 * m1
    }

    @Test
    fun `P0-3 calendar monthly totals match HomeSummary across cross-day refunds and mixed transactions`() = runBugProperty(
        bugId = "P0-3",
        testName = "calendar_month_totals_match_home_summary_with_cross_day_refunds",
    ) { config ->
        val zone = ZoneId.of("Asia/Shanghai")
        val targetMonth = YearMonth.of(2026, 12)
        fun tx(
            id: Long,
            date: LocalDate,
            kind: TransactionKind,
            amountCents: Long,
            reviewState: TransactionReviewState = TransactionReviewState.POSTED,
        ): Transaction = Transaction(
            id = id,
            uid = "tx-$id",
            ledgerId = 1L,
            type = kind,
            amountCents = amountCents,
            occurredAtMs = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
            reviewState = reviewState,
        )

        // Concrete bug regression: Dec 10 expense ¥200 + Dec 12 full refund ¥200 -> month expense & balance MUST be 0!
        val crossDayFullRefund = listOf(
            tx(1L, LocalDate.of(2026, 12, 10), TransactionKind.EXPENSE, 20_000L),
            tx(2L, LocalDate.of(2026, 12, 12), TransactionKind.REFUND, 20_000L),
        )
        val crossDayTotalsMap = computeCalendarDayTotals(crossDayFullRefund, zone)
        crossDayTotalsMap[LocalDate.of(2026, 12, 10)]!!.netExpenseCents shouldBe 20_000L
        crossDayTotalsMap[LocalDate.of(2026, 12, 12)]!!.netExpenseCents shouldBe 0L
        val crossDayMonth = computeCalendarMonthTotals(targetMonth, crossDayTotalsMap)
        crossDayMonth.expenseCents shouldBe 0L
        crossDayMonth.incomeCents shouldBe 0L
        crossDayMonth.balanceCents shouldBe 0L

        // Partial cross-day refund on a day with smaller spend: 200 + 30 - 80 = 150.
        val crossDayPartial = listOf(
            tx(1L, LocalDate.of(2026, 12, 10), TransactionKind.EXPENSE, 20_000L),
            tx(2L, LocalDate.of(2026, 12, 12), TransactionKind.EXPENSE, 3_000L),
            tx(3L, LocalDate.of(2026, 12, 12), TransactionKind.REFUND, 8_000L),
        )
        computeCalendarMonthTotals(targetMonth, computeCalendarDayTotals(crossDayPartial, zone)).expenseCents shouldBe 15_000L

        // Cross-month refund with zero expenses in target month clamps cleanly to 0.
        val crossMonthRefund = listOf(
            tx(1L, LocalDate.of(2026, 11, 30), TransactionKind.EXPENSE, 20_000L),
            tx(2L, LocalDate.of(2026, 12, 2), TransactionKind.REFUND, 20_000L),
        )
        val crossMonthResult = computeCalendarMonthTotals(targetMonth, computeCalendarDayTotals(crossMonthRefund, zone))
        crossMonthResult.expenseCents shouldBe 0L
        crossMonthResult.balanceCents shouldBe 0L

        // Property invariant: for arbitrary transaction mixes across target & neighbor months,
        // computeCalendarMonthTotals MUST match computeHomeSummary cent-for-cent!
        val specArb = Arb.bind(
            Arb.int(1..31),
            Arb.boolean(),
            Arb.enum<TransactionKind>(),
            Arb.long(1L..500_000L),
            Arb.boolean(),
        ) { day, inTargetMonth, kind, amount, isPosted ->
            val month = if (inTargetMonth) targetMonth else targetMonth.minusMonths(1)
            val date = month.atDay(day.coerceAtMost(month.lengthOfMonth()))
            Triple(date, kind, amount to if (isPosted) TransactionReviewState.POSTED else TransactionReviewState.REVIEW)
        }
        checkAll(config, Arb.list(specArb, 0..30)) { specs ->
            val allTxs = specs.mapIndexed { idx, (date, kind, amtAndState) ->
                tx(idx.toLong() + 1L, date, kind, amtAndState.first, amtAndState.second)
            }
            val monthTxs = allTxs.filter {
                val d = java.time.Instant.ofEpochMilli(it.occurredAtMs).atZone(zone).toLocalDate()
                d.year == targetMonth.year && d.monthValue == targetMonth.monthValue
            }
            val dayTotals = computeCalendarDayTotals(allTxs, zone)
            val calMonth = computeCalendarMonthTotals(targetMonth, dayTotals)
            val homeSummary = computeHomeSummary(
                monthTransactions = monthTxs,
                budgets = emptyList(),
                selectedMonth = targetMonth,
                allTransactions = allTxs,
                zoneId = zone,
            )
            calMonth.expenseCents shouldBe homeSummary.netExpenseCents
            calMonth.incomeCents shouldBe homeSummary.totalIncomeCents
            calMonth.balanceCents shouldBe homeSummary.netBalanceCents
            // Per-day cell netExpenseCents stays non-negative for calendar grid rendering.
            dayTotals.values.forEach { day ->
                (day.netExpenseCents >= 0L).shouldBeTrue()
            }
        }
    }

    @Test
    fun `P1-10 yearly trend chart uses monthly average reference line and label while HeroCard keeps daily average`() =
        runBugProperty(
            bugId = "P1-10",
            testName = "yearly_trend_chart_uses_monthly_average_scale_and_label",
        ) { config ->
            // Concrete bug regression: ¥36,500/year -> monthly average ≈ ¥3,041.66 (304_166 cents), NEVER daily ¥100 (10_000 cents).
            val concreteYear = resolveTrendAverageReference(
                periodType = StatsPeriodType.YEAR,
                totalCents = 3_650_000L,
                anchorDate = LocalDate.of(2026, 6, 15),
            )
            concreteYear.averageCents shouldBe 304_166L
            concreteYear.labelPrefix shouldBe "月均"
            formatTrendAverageBadgeText(concreteYear.averageCents, concreteYear.labelPrefix) shouldBe "月均 ¥3042"
            defaultTrendAverageLabelPrefix(StatsPeriodType.YEAR) shouldBe "月均"
            defaultTrendAverageLabelPrefix(StatsPeriodType.MONTH) shouldBe "均"
            defaultTrendAverageLabelPrefix(StatsPeriodType.WEEK) shouldBe "均"

            // Property check across all periods, leap/non-leap years, all 12 months, and arbitrary totals.
            val yearArb = Arb.of(2024, 2025, 2026, 2028)
            val totalArb = Arb.long(0L..100_000_000L).withEdgecases(0L, 12L, 365L, 3_650_000L, 12_000_000L)
            checkAll(
                config,
                Arb.enum<StatsPeriodType>(),
                yearArb,
                Arb.int(1..12),
                totalArb,
            ) { periodType, year, month, totalCents ->
                val anchor = LocalDate.of(year, month, 15)
                val ref = resolveTrendAverageReference(periodType, totalCents, anchor)
                when (periodType) {
                    StatsPeriodType.YEAR -> {
                        ref.averageCents shouldBe (totalCents / 12L)
                        ref.labelPrefix shouldBe "月均"
                        formatTrendAverageBadgeText(ref.averageCents, ref.labelPrefix).startsWith("月均 ¥").shouldBeTrue()
                    }
                    StatsPeriodType.MONTH -> {
                        val expectedDays = YearMonth.of(year, month).lengthOfMonth()
                        ref.averageCents shouldBe (totalCents / expectedDays)
                        ref.labelPrefix shouldBe "均"
                        formatTrendAverageBadgeText(ref.averageCents, ref.labelPrefix).startsWith("均 ¥").shouldBeTrue()
                    }
                    StatsPeriodType.WEEK -> {
                        ref.averageCents shouldBe (totalCents / 7L)
                        ref.labelPrefix shouldBe "均"
                        formatTrendAverageBadgeText(ref.averageCents, ref.labelPrefix).startsWith("均 ¥").shouldBeTrue()
                    }
                }
            }

            // Uniform monthly spend invariant: 12 equal months of m cents -> YEAR reference line equals m exactly.
            checkAll(config, Arb.long(1L..10_000_000L)) { monthlySpend ->
                val yearRef = resolveTrendAverageReference(
                    periodType = StatsPeriodType.YEAR,
                    totalCents = monthlySpend * 12L,
                    anchorDate = LocalDate.of(2026, 1, 1),
                )
                yearRef.averageCents shouldBe monthlySpend
            }

            // Structural wiring guard: HeroCard keeps dailyAvgCents while TrendBarOrLineChart uses trendAvgRef.
            val repoRoot = generateSequence(java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile) {
                it.parentFile
            }.firstNotNullOfOrNull { dir ->
                when {
                    java.io.File(dir, "settings.gradle.kts").isFile &&
                        java.io.File(dir, "app/build.gradle.kts").isFile -> dir
                    java.io.File(dir, "qingjian/settings.gradle.kts").isFile &&
                        java.io.File(dir, "qingjian/app/build.gradle.kts").isFile -> java.io.File(dir, "qingjian")
                    else -> null
                }
            } ?: error("Unable to locate qingjian repository root")

            val statsSrc = java.io.File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/stats/StatsScreen.kt",
            ).readText(Charsets.UTF_8)
            val chartsSrc = java.io.File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/components/ChartsCanvas.kt",
            ).readText(Charsets.UTF_8)

            statsSrc.contains("dailyAvgCents = dailyAvgCents,").shouldBeTrue()
            statsSrc.contains("resolveTrendAverageReference(").shouldBeTrue()
            statsSrc.contains("dailyAvgCents = trendAvgRef.averageCents,").shouldBeTrue()
            statsSrc.contains("avgLabelPrefix = trendAvgRef.labelPrefix,").shouldBeTrue()
            chartsSrc.contains("formatTrendAverageBadgeText(").shouldBeTrue()
        }
}

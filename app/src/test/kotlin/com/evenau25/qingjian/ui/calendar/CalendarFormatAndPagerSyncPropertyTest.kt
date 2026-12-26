/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.calendar

import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.formatCompactCalendarAmount
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.math.BigDecimal
import java.time.YearMonth
import kotlin.math.abs

/**
 * Unit and property-based tests for `BUG-025`:
 * 1. [formatCompactCalendarAmount] uses exact cents thresholds (`>= ¥1,000` = `100_000L` -> `k`,
 *    `>= ¥10,000` = `1_000_000L` -> `w`), handles `>= ¥100` (`10_000L`) rounding without emitting
 *    an un-abbreviated `1000`, preserves numeric monotonicity, and handles zero/negative/privacy mask.
 * 2. [CalendarPagerSyncState] & [CalendarPagerSyncController] persist `anchorMonth` losslessly
 *    across tab switches and rotations, align stale restored pages via snap without overwriting
 *    ViewModel month, guard rapid prev/next stepper clicks against `animateScrollToPage` bounce-back
 *    races, and yield immediately to manual user drags.
 */
class CalendarFormatAndPagerSyncPropertyTest {

    @Test
    fun `BUG-025 formatCompactCalendarAmount matches exact thresholds, rounding, zero, negative, and privacy mask`() {
        // Zero and negative amounts always return empty string regardless of sign or privacy mask.
        for (cents in listOf(0L, -1L, -100L, -100_000L, -1_000_000L, Long.MIN_VALUE)) {
            formatCompactCalendarAmount(cents, isIncome = false, privacyMask = false) shouldBe ""
            formatCompactCalendarAmount(cents, isIncome = true, privacyMask = false) shouldBe ""
            formatCompactCalendarAmount(cents, isIncome = false, privacyMask = true) shouldBe ""
            formatCompactCalendarAmount(cents, isIncome = true, privacyMask = true) shouldBe ""
        }

        // Privacy mask for any positive amount.
        for (cents in listOf(1L, 4_800L, 99_900L, 100_000L, 1_000_000L, Long.MAX_VALUE)) {
            formatCompactCalendarAmount(cents, isIncome = false, privacyMask = true) shouldBe "-**"
            formatCompactCalendarAmount(cents, isIncome = true, privacyMask = true) shouldBe "+**"
        }

        // Sub-100 yuan: exact decimals stripped of trailing zeros.
        formatCompactCalendarAmount(1L, isIncome = false, privacyMask = false) shouldBe "-0.01"
        formatCompactCalendarAmount(50L, isIncome = true, privacyMask = false) shouldBe "+0.5"
        formatCompactCalendarAmount(4_800L, isIncome = false, privacyMask = false) shouldBe "-48"
        formatCompactCalendarAmount(4_850L, isIncome = false, privacyMask = false) shouldBe "-48.5"
        formatCompactCalendarAmount(9_900L, isIncome = false, privacyMask = false) shouldBe "-99"
        formatCompactCalendarAmount(9_999L, isIncome = false, privacyMask = false) shouldBe "-99.99"

        // >= 100 yuan (10_000 cents) and < 1,000 yuan: HALF_UP integer yuan, promoting 999.50..999.99 -> 1k.
        formatCompactCalendarAmount(10_000L, isIncome = false, privacyMask = false) shouldBe "-100"
        formatCompactCalendarAmount(10_049L, isIncome = false, privacyMask = false) shouldBe "-100"
        formatCompactCalendarAmount(10_050L, isIncome = false, privacyMask = false) shouldBe "-101"
        formatCompactCalendarAmount(20_000L, isIncome = true, privacyMask = false) shouldBe "+200"
        formatCompactCalendarAmount(99_900L, isIncome = false, privacyMask = false) shouldBe "-999"
        formatCompactCalendarAmount(99_949L, isIncome = false, privacyMask = false) shouldBe "-999"
        formatCompactCalendarAmount(99_950L, isIncome = false, privacyMask = false) shouldBe "-1k"
        formatCompactCalendarAmount(99_999L, isIncome = true, privacyMask = false) shouldBe "+1k"

        // >= 1,000 yuan (100_000 cents) and < 10,000 yuan: k suffix, 1 decimal truncated DOWN.
        formatCompactCalendarAmount(100_000L, isIncome = false, privacyMask = false) shouldBe "-1k"
        formatCompactCalendarAmount(100_000L, isIncome = true, privacyMask = false) shouldBe "+1k"
        formatCompactCalendarAmount(109_999L, isIncome = false, privacyMask = false) shouldBe "-1k"
        formatCompactCalendarAmount(110_000L, isIncome = false, privacyMask = false) shouldBe "-1.1k"
        formatCompactCalendarAmount(120_000L, isIncome = false, privacyMask = false) shouldBe "-1.2k"
        formatCompactCalendarAmount(129_999L, isIncome = false, privacyMask = false) shouldBe "-1.2k"
        formatCompactCalendarAmount(500_000L, isIncome = false, privacyMask = false) shouldBe "-5k"
        formatCompactCalendarAmount(999_900L, isIncome = false, privacyMask = false) shouldBe "-9.9k"
        formatCompactCalendarAmount(999_999L, isIncome = false, privacyMask = false) shouldBe "-9.9k"

        // >= 10,000 yuan (1_000_000 cents): w suffix, 1 decimal truncated DOWN, never scientific notation.
        formatCompactCalendarAmount(1_000_000L, isIncome = false, privacyMask = false) shouldBe "-1w"
        formatCompactCalendarAmount(1_000_000L, isIncome = true, privacyMask = false) shouldBe "+1w"
        formatCompactCalendarAmount(1_500_000L, isIncome = false, privacyMask = false) shouldBe "-1.5w"
        formatCompactCalendarAmount(1_599_999L, isIncome = false, privacyMask = false) shouldBe "-1.5w"
        formatCompactCalendarAmount(5_000_000L, isIncome = false, privacyMask = false) shouldBe "-5w"
        formatCompactCalendarAmount(10_000_000L, isIncome = true, privacyMask = false) shouldBe "+10w"
        formatCompactCalendarAmount(100_000_000L, isIncome = false, privacyMask = false) shouldBe "-100w"
        val maxText = formatCompactCalendarAmount(Long.MAX_VALUE, isIncome = false, privacyMask = false)
        maxText.startsWith("-").shouldBeTrue()
        maxText.endsWith("w").shouldBeTrue()
        maxText shouldNotContain "E"
        maxText shouldNotContain "e"
    }

    @Test
    fun `BUG-025 formatCompactCalendarAmount preserves tier suffixes, plain notation, and numeric monotonicity`() =
        runBugProperty(
            bugId = "BUG-025",
            testName = "compact_calendar_amount_invariants_and_monotonicity",
        ) { config ->
            val centsArb = Arb.choice(
                Arb.long(-1_000_000L..0L),
                Arb.long(1L..10_500L),
                Arb.long(99_800L..125_000L),
                Arb.long(990_000L..1_600_000L),
                Arb.long(1_600_001L..1_000_000_000L),
                Arb.long(Long.MIN_VALUE..Long.MAX_VALUE),
            ).withEdgecases(
                Long.MIN_VALUE,
                -1L,
                0L,
                1L,
                9_999L,
                10_000L,
                10_049L,
                10_050L,
                99_900L,
                99_949L,
                99_950L,
                99_999L,
                100_000L,
                120_000L,
                999_999L,
                1_000_000L,
                1_500_000L,
                10_000_000L,
                100_000_000L,
                Long.MAX_VALUE,
            )

            checkAll(config, centsArb, Arb.boolean(), Arb.boolean()) { cents, isIncome, privacyMask ->
                val text = formatCompactCalendarAmount(cents, isIncome, privacyMask)
                when {
                    cents <= 0L -> text shouldBe ""
                    privacyMask -> text shouldBe (if (isIncome) "+**" else "-**")
                    else -> {
                        val expectedPrefix = if (isIncome) '+' else '-'
                        text.first() shouldBe expectedPrefix
                        val body = text.substring(1)
                        body shouldNotContain "E"
                        body shouldNotContain "e"
                        body.endsWith(".0").shouldBeFalse()
                        body.endsWith(".").shouldBeFalse()
                        (body == "1000").shouldBeFalse()

                        when {
                            cents >= 1_000_000L -> {
                                body.endsWith("w").shouldBeTrue()
                                body.endsWith(".0w").shouldBeFalse()
                            }
                            cents >= 99_950L -> {
                                body.endsWith("k").shouldBeTrue()
                                body.endsWith(".0k").shouldBeFalse()
                            }
                            else -> {
                                body.endsWith("k").shouldBeFalse()
                                body.endsWith("w").shouldBeFalse()
                            }
                        }
                    }
                }
            }

            // Monotonicity across any pair of positive amounts.
            val positiveArb = Arb.choice(
                Arb.long(1L..10_500L),
                Arb.long(99_800L..125_000L),
                Arb.long(990_000L..2_000_000L),
                Arb.long(1L..Long.MAX_VALUE),
            ).withEdgecases(1L, 9_999L, 10_000L, 10_049L, 10_050L, 99_949L, 99_950L, 100_000L, 999_999L, 1_000_000L, Long.MAX_VALUE)

            checkAll(config, positiveArb, positiveArb, Arb.boolean()) { rawA, rawB, isIncome ->
                val a = minOf(rawA, rawB)
                val b = maxOf(rawA, rawB)
                val valA = parseDisplayedYuan(formatCompactCalendarAmount(a, isIncome, privacyMask = false))
                val valB = parseDisplayedYuan(formatCompactCalendarAmount(b, isIncome, privacyMask = false))
                valA.compareTo(valB) shouldBeLessThanOrEqual 0
            }
        }

    @Test
    fun `BUG-025 year-month encoding and pager mapping are lossless bijections with overflow-safe clamping`() =
        runBugProperty(
            bugId = "BUG-025",
            testName = "year_month_encoding_and_pager_mapping_bijection",
        ) { config ->
            val yearArb = Arb.int(-5000..9999).withEdgecases(-1, 0, 1, 1900, 1970, 2000, 2024, 2026, 2099, 9999)
            val monthArb = Arb.int(1..12).withEdgecases(1, 2, 12)
            val inRangeOffsetArb = Arb.int(-CALENDAR_PAGER_CENTER..CALENDAR_PAGER_CENTER)
                .withEdgecases(-CALENDAR_PAGER_CENTER, -12, -1, 0, 1, 12, CALENDAR_PAGER_CENTER)

            checkAll(config, yearArb, monthArb, inRangeOffsetArb) { year, monthValue, offset ->
                val anchor = YearMonth.of(year, monthValue)
                decodeYearMonth(encodeYearMonth(anchor)) shouldBe anchor

                val targetMonth = anchor.plusMonths(offset.toLong())
                val page = calendarPageForMonth(anchor, targetMonth)
                page shouldBe (CALENDAR_PAGER_CENTER + offset)
                page shouldBeInRange (0 until CALENDAR_PAGER_COUNT)
                calendarMonthForPage(anchor, page) shouldBe targetMonth
            }

            // Extreme offsets clamp cleanly into [0, CALENDAR_PAGER_COUNT - 1] without Int overflow.
            val extremeYearsArb = Arb.choice(
                Arb.int(-500_000..-2000),
                Arb.int(4000..500_000),
            ).withEdgecases(-500_000, 500_000)

            checkAll(config, extremeYearsArb, monthArb) { farYear, monthValue ->
                val anchor = YearMonth.of(2026, 12)
                val farMonth = YearMonth.of(farYear, monthValue)
                val page = calendarPageForMonth(anchor, farMonth)
                page shouldBeInRange (0 until CALENDAR_PAGER_COUNT)
                if (farYear < 1900) {
                    page shouldBe 0
                } else {
                    page shouldBe (CALENDAR_PAGER_COUNT - 1)
                }
            }
        }

    @Test
    fun `BUG-025 tab switch and rotation preserve persisted anchorMonth without compounded jump or Home overwrite`() =
        runBugProperty(
            bugId = "BUG-025",
            testName = "tab_switch_and_rotation_preserve_anchor_without_drift",
        ) { config ->
            val yearArb = Arb.int(1990..2060).withEdgecases(2024, 2026)
            val monthArb = Arb.int(1..12)
            val swipeOffsetArb = Arb.int(-60..60).withEdgecases(-12, -3, -1, 0, 1, 3, 12)
            val homeShiftArb = Arb.int(-60..60).withEdgecases(-24, -5, -1, 0, 1, 5, 24)
            val repeatCountArb = Arb.int(1..8).withEdgecases(1, 3, 8)

            checkAll(config, yearArb, monthArb, swipeOffsetArb, homeShiftArb, repeatCountArb) {
                year, monthValue, swipeOffset, homeShift, repeats ->
                val initialAnchor = YearMonth.of(year, monthValue)
                val savedAnchorEncoded = encodeYearMonth(initialAnchor)

                // User swipes to `swipedMonth`; pager saves `savedPage`.
                var vmSelectedMonth = initialAnchor.plusMonths(swipeOffset.toLong())
                var savedPagerPage = calendarPageForMonth(initialAnchor, vmSelectedMonth)

                // Case A: Repeated rotations or round-trip tab switches without changing Home month -> zero drift!
                repeat(repeats) {
                    val restoredAnchor = decodeYearMonth(savedAnchorEncoded)
                    restoredAnchor shouldBe initialAnchor

                    val controller = CalendarPagerSyncController(
                        createInitialCalendarPagerSyncState(
                            anchorMonth = restoredAnchor,
                            selectedMonth = vmSelectedMonth,
                            currentPage = savedPagerPage,
                        ),
                    )
                    // Initial settledPage emission from restored pager MUST NOT change ViewModel month.
                    controller.onPagerSettled(savedPagerPage).shouldBeNull()

                    val cmd = controller.planProgrammaticScroll(
                        selectedMonth = vmSelectedMonth,
                        currentPage = savedPagerPage,
                        settledPage = savedPagerPage,
                        currentPageOffsetFraction = 0f,
                        isScrollInProgress = false,
                    )
                    cmd.mode shouldBe PagerScrollMode.NONE
                    cmd.targetPage shouldBe savedPagerPage
                    calendarMonthForPage(restoredAnchor, savedPagerPage) shouldBe vmSelectedMonth
                }

                // Case B: User switches to Home tab, changes month by `homeShift`, and returns to Calendar tab.
                val homeChangedMonth = vmSelectedMonth.plusMonths(homeShift.toLong())
                vmSelectedMonth = homeChangedMonth
                val restoredAnchor = decodeYearMonth(savedAnchorEncoded)
                val controller = CalendarPagerSyncController(
                    createInitialCalendarPagerSyncState(
                        anchorMonth = restoredAnchor,
                        selectedMonth = vmSelectedMonth,
                        currentPage = savedPagerPage,
                    ),
                )

                // Even if snapshotFlow fires immediately for the stale restored page, Home's month is NEVER overwritten.
                controller.onPagerSettled(savedPagerPage).shouldBeNull()

                val expectedNewPage = calendarPageForMonth(restoredAnchor, vmSelectedMonth)
                val cmd = controller.planProgrammaticScroll(
                    selectedMonth = vmSelectedMonth,
                    currentPage = savedPagerPage,
                    settledPage = savedPagerPage,
                    currentPageOffsetFraction = 0f,
                    isScrollInProgress = false,
                )
                cmd.targetPage shouldBe expectedNewPage
                if (expectedNewPage == savedPagerPage) {
                    cmd.mode shouldBe PagerScrollMode.NONE
                } else {
                    // Tab re-entry snaps immediately instead of visibly animating from stale saved page.
                    cmd.mode shouldBe PagerScrollMode.SNAP
                    savedPagerPage = cmd.targetPage
                    controller.onProgrammaticScrollFinished(
                        targetPage = cmd.targetPage,
                        currentPage = savedPagerPage,
                        settledPage = savedPagerPage,
                        isScrollInProgress = false,
                    )
                }
                controller.state.pendingProgrammaticPage.shouldBeNull()
                controller.state.initialSyncCompleted.shouldBeTrue()
                controller.onPagerSettled(savedPagerPage).shouldBeNull()
                calendarMonthForPage(restoredAnchor, savedPagerPage) shouldBe homeChangedMonth
            }

            // Case C: Mid-swipe rotation (non-zero restored offset fraction) snaps cleanly back to 0f.
            val anchor = YearMonth.of(2026, 12)
            val page = CALENDAR_PAGER_CENTER + 2
            val month = calendarMonthForPage(anchor, page)
            val rotatedMidSwipe = CalendarPagerSyncController(
                createInitialCalendarPagerSyncState(
                    anchorMonth = anchor,
                    selectedMonth = month,
                    currentPage = page,
                    settledPage = page,
                    currentPageOffsetFraction = 0.28f,
                    isScrollInProgress = false,
                ),
            )
            rotatedMidSwipe.onPagerSettled(page, currentPageOffsetFraction = 0.28f).shouldBeNull()
            val snapCmd = rotatedMidSwipe.planProgrammaticScroll(
                selectedMonth = month,
                currentPage = page,
                settledPage = page,
                currentPageOffsetFraction = 0.28f,
                isScrollInProgress = false,
            )
            snapCmd shouldBe CalendarPagerScrollCommand(page, PagerScrollMode.SNAP)
        }

    @Test
    fun `BUG-025 rapid prev-next stepper clicks never bounce back under cancelled animations or stale settles`() =
        runBugProperty(
            bugId = "BUG-025",
            testName = "rapid_stepper_clicks_never_bounce_back",
        ) { config ->
            val stepArb = Arb.of(-1, 1, -1, 1, 1, -1, 12, -12)
            val burstArb = Arb.list(stepArb, 2..18).withEdgecases(
                listOf(1, 1, 1, 1, 1),
                listOf(-1, -1, -1, -1, -1),
                listOf(1, -1),
                listOf(1, 1, -1, 1, -1, -1),
                listOf(1, 1, 1, -1, 1, 1),
            )
            val raceKindArb = Arb.int(0..3)

            checkAll(config, Arb.int(-48..48), burstArb, raceKindArb) { startOffset, burst, raceKind ->
                val anchor = YearMonth.of(2026, 12)
                var vmMonth = anchor.plusMonths(startOffset.toLong())
                var pagerCurrentPage = calendarPageForMonth(anchor, vmMonth)
                var pagerSettledPage = pagerCurrentPage
                var pagerOffset = 0f
                var pagerScrolling = false

                val controller = CalendarPagerSyncController(
                    createInitialCalendarPagerSyncState(
                        anchorMonth = anchor,
                        selectedMonth = vmMonth,
                        currentPage = pagerCurrentPage,
                    ),
                )

                for ((index, delta) in burst.withIndex()) {
                    val prevPage = pagerCurrentPage
                    vmMonth = vmMonth.plusMonths(delta.toLong())
                    val targetPage = calendarPageForMonth(anchor, vmMonth)

                    // SideEffect observes new selectedMonth synchronously on recomposition.
                    controller.onExternalMonthObserved(
                        selectedMonth = vmMonth,
                        currentPage = pagerCurrentPage,
                        settledPage = pagerSettledPage,
                        currentPageOffsetFraction = pagerOffset,
                        isScrollInProgress = pagerScrolling,
                    )

                    // Simulate stale/intermediate settledPage events caused by cancelling previous animateScrollToPage.
                    val stalePage = when ((raceKind + index) % 4) {
                        0 -> pagerSettledPage
                        1 -> prevPage
                        2 -> ((prevPage + targetPage) / 2).coerceIn(0, CALENDAR_PAGER_COUNT - 1)
                        else -> (prevPage + delta.coerceIn(-1, 1)).coerceIn(0, CALENDAR_PAGER_COUNT - 1)
                    }
                    // Stale settle during rapid clicks MUST NEVER emit a bounce-back month to ViewModel.
                    controller.onPagerSettled(stalePage, pagerOffset).shouldBeNull()

                    val isLastClick = index == burst.lastIndex
                    val cmd = controller.planProgrammaticScroll(
                        selectedMonth = vmMonth,
                        currentPage = pagerCurrentPage,
                        settledPage = pagerSettledPage,
                        currentPageOffsetFraction = pagerOffset,
                        isScrollInProgress = pagerScrolling,
                    )
                    cmd.targetPage shouldBe targetPage

                    if (!isLastClick) {
                        // Simulate animation starting and getting interrupted mid-flight before the next rapid click.
                        if (cmd.mode != PagerScrollMode.NONE) {
                            pagerScrolling = true
                            pagerOffset = if (targetPage >= pagerCurrentPage) 0.35f else -0.35f
                            if ((index + raceKind) % 2 == 0 && pagerCurrentPage != targetPage) {
                                pagerCurrentPage += if (targetPage > pagerCurrentPage) 1 else -1
                                pagerSettledPage = prevPage
                            }
                        }
                    } else {
                        // Final click settles uninterrupted to the final target page.
                        val expectedMode = when {
                            isPagerAlignedAt(targetPage, pagerCurrentPage, pagerSettledPage, pagerOffset, pagerScrolling) ->
                                PagerScrollMode.NONE
                            abs(targetPage - pagerCurrentPage) > CALENDAR_MAX_ANIMATED_PAGE_JUMP ->
                                PagerScrollMode.SNAP
                            else -> PagerScrollMode.ANIMATE
                        }
                        cmd.mode shouldBe expectedMode

                        pagerCurrentPage = cmd.targetPage
                        pagerSettledPage = cmd.targetPage
                        pagerOffset = 0f
                        pagerScrolling = false
                        controller.onProgrammaticScrollFinished(
                            targetPage = cmd.targetPage,
                            currentPage = pagerCurrentPage,
                            settledPage = pagerSettledPage,
                            isScrollInProgress = false,
                        )
                        controller.onPagerSettled(pagerSettledPage).shouldBeNull()
                    }
                }

                // Final invariant: pager and ViewModel converge on the exact cumulative month with zero pending state.
                val expectedFinalPage = calendarPageForMonth(anchor, vmMonth)
                pagerCurrentPage shouldBe expectedFinalPage
                pagerSettledPage shouldBe expectedFinalPage
                controller.state.lastExternalMonth shouldBe vmMonth
                controller.state.pendingProgrammaticPage.shouldBeNull()
                calendarMonthForPage(anchor, pagerCurrentPage) shouldBe vmMonth
            }
        }

    @Test
    fun `BUG-025 manual user swipe and mid-animation drag takeover synchronize cleanly without fighting user`() =
        runBugProperty(
            bugId = "BUG-025",
            testName = "manual_swipe_and_drag_takeover_invariants",
        ) { config ->
            val offsetArb = Arb.int(-36..36).withEdgecases(-12, -1, 0, 1, 12)
            val dragDeltaArb = Arb.int(-6..6).withEdgecases(-2, -1, 0, 1, 2)

            checkAll(config, offsetArb, dragDeltaArb) { startOffset, dragDelta ->
                val anchor = YearMonth.of(2026, 12)
                val startMonth = anchor.plusMonths(startOffset.toLong())
                val startPage = calendarPageForMonth(anchor, startMonth)
                val controller = CalendarPagerSyncController(
                    createInitialCalendarPagerSyncState(anchor, startMonth, startPage),
                )

                // 1. User manually drags from startPage to landedPage.
                val landedPage = (startPage + dragDelta).coerceIn(0, CALENDAR_PAGER_COUNT - 1)
                controller.onUserDragStart()
                controller.state.userSwipeInFlight.shouldBeTrue()
                controller.state.pendingProgrammaticPage.shouldBeNull()

                // Unrelated recomposition while dragging MUST NOT cancel user drag or trigger scroll.
                controller.onExternalMonthObserved(
                    selectedMonth = startMonth,
                    currentPage = startPage,
                    settledPage = startPage,
                    currentPageOffsetFraction = 0.25f,
                    isScrollInProgress = true,
                )
                controller.state.userSwipeInFlight.shouldBeTrue()
                val duringDragCmd = controller.planProgrammaticScroll(
                    selectedMonth = startMonth,
                    currentPage = startPage,
                    settledPage = startPage,
                    currentPageOffsetFraction = 0.25f,
                    isScrollInProgress = true,
                )
                duringDragCmd.mode shouldBe PagerScrollMode.NONE

                // Pager settles on landedPage.
                val emitted = controller.onPagerSettled(landedPage)
                controller.state.userSwipeInFlight.shouldBeFalse()
                if (landedPage == startPage) {
                    emitted.shouldBeNull()
                } else {
                    val landedMonth = calendarMonthForPage(anchor, landedPage)
                    emitted shouldBe landedMonth
                    // ViewModel echoing back `landedMonth` produces PagerScrollMode.NONE.
                    val echoCmd = controller.planProgrammaticScroll(
                        selectedMonth = landedMonth,
                        currentPage = landedPage,
                        settledPage = landedPage,
                        currentPageOffsetFraction = 0f,
                        isScrollInProgress = false,
                    )
                    echoCmd.mode shouldBe PagerScrollMode.NONE
                }

                // 2. User drag interrupts an active programmatic scroll and pulls back to pre-animation page.
                val basePage = landedPage
                val baseMonth = calendarMonthForPage(anchor, basePage)
                val nextMonth = baseMonth.plusMonths(1)
                val nextPage = calendarPageForMonth(anchor, nextMonth)
                controller.planProgrammaticScroll(
                    selectedMonth = nextMonth,
                    currentPage = basePage,
                    settledPage = basePage,
                    currentPageOffsetFraction = 0f,
                    isScrollInProgress = false,
                )
                controller.state.pendingProgrammaticPage shouldBe nextPage

                controller.onUserDragStart()
                controller.onProgrammaticScrollInterrupted(nextPage)
                controller.state.pendingProgrammaticPage.shouldBeNull()
                controller.state.userSwipeInFlight.shouldBeTrue()

                // Even if user drags back to `basePage` (same as before animation), it emits `baseMonth` to re-sync VM!
                controller.onPagerSettled(basePage) shouldBe baseMonth
                controller.state.lastExternalMonth shouldBe baseMonth
            }

            // 3. Idle non-drag settle (e.g. accessibility scroll) still updates ViewModel,
            //    while clamped out-of-range overscroll snap-back does not overwrite the clamped month.
            val anchor = YearMonth.of(2026, 12)
            val idleCtrl = CalendarPagerSyncController(
                createInitialCalendarPagerSyncState(anchor, anchor, CALENDAR_PAGER_CENTER),
            )
            idleCtrl.onPagerSettled(CALENDAR_PAGER_CENTER + 1) shouldBe YearMonth.of(2027, 1)

            val farPast = YearMonth.of(1800, 1)
            val clampedCtrl = CalendarPagerSyncController(
                createInitialCalendarPagerSyncState(anchor, farPast, currentPage = 0),
            )
            clampedCtrl.onUserDragStart()
            clampedCtrl.onPagerSettled(0).shouldBeNull()
            clampedCtrl.state.lastExternalMonth shouldBe farPast
        }

    private fun parseDisplayedYuan(formatted: String): BigDecimal {
        require(formatted.length >= 2) { "Expected signed compact amount, got '$formatted'" }
        val body = formatted.substring(1)
        return when {
            body.endsWith("w") -> BigDecimal(body.dropLast(1)).multiply(BigDecimal(10_000))
            body.endsWith("k") -> BigDecimal(body.dropLast(1)).multiply(BigDecimal(1_000))
            else -> BigDecimal(body)
        }
    }
}

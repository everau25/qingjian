/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.collection
import io.kotest.property.exhaustive.ints
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

class CalendarGridPropertyTest {

    @Test
    fun `BUG-DOM-04 exhaustive edge years across all 12 months and week starts produce exact 42-cell grid`() = runBugProperty(
        bugId = "BUG-DOM-04",
        testName = "exhaustive_edge_years_42_cell_grid",
    ) {
        val edgeYears = Exhaustive.collection(listOf(1900, 1970, 2000, 2024, 2026, 2028, 2100))
        val months = Exhaustive.ints(1..12)
        val weekStarts = Exhaustive.collection(listOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY))

        checkAll(edgeYears, months, weekStarts) { year, month, startDay ->
            assertGridInvariants(YearMonth.of(year, month), startDay)
        }
    }

    @Test
    fun `BUG-DOM-04 arbitrary years 1970 to 2100 obey grid consecutive dates and daily total conservation`() = runBugProperty(
        bugId = "BUG-DOM-04",
        testName = "arbitrary_year_month_grid_and_total_conservation",
    ) { config ->
        val yearArb = Arb.int(1970..2100)
        val monthArb = Arb.int(1..12)
        val startDayArb = Arb.element(DayOfWeek.entries)

        checkAll(config, yearArb, monthArb, startDayArb) { year, month, startDay ->
            val ym = YearMonth.of(year, month)
            val grid = assertGridInvariants(ym, startDay)

            // Daily total conservation across inTargetMonth cells equals exact monthly sum.
            val syntheticDayAmounts = (1..ym.lengthOfMonth()).associate { day ->
                ym.atDay(day) to (day.toLong() * 137L)
            }
            val gridMonthSum = grid.cells.filter { it.inTargetMonth }
                .sumOf { syntheticDayAmounts.getValue(it.date) }
            gridMonthSum shouldBe syntheticDayAmounts.values.sum()
        }
    }

    @Test
    fun `BUG-DOM-04 clampSelectedDateForMonth clamps month-end days accurately across leap and non-leap years`() = runBugProperty(
        bugId = "BUG-DOM-04",
        testName = "clamp_selected_date_for_month",
    ) { config ->
        val targetYmArb = Arb.int(1970..2100).map { y ->
            YearMonth.of(y, ((y * 7) % 12) + 1)
        }
        checkAll(config, SyntheticArbs.localDate(1970, 2100), targetYmArb) { selected, targetMonth ->
            val clamped = CalendarGrid.clampSelectedDateForMonth(selected, targetMonth)
            YearMonth.from(clamped) shouldBe targetMonth
            clamped.dayOfMonth shouldBe minOf(selected.dayOfMonth, targetMonth.lengthOfMonth())
        }

        // Explicit pinned month-end transitions.
        CalendarGrid.clampSelectedDateForMonth(LocalDate.of(2026, 1, 31), YearMonth.of(2026, 2)) shouldBe
            LocalDate.of(2026, 2, 28)
        CalendarGrid.clampSelectedDateForMonth(LocalDate.of(2024, 1, 31), YearMonth.of(2024, 2)) shouldBe
            LocalDate.of(2024, 2, 29)
        CalendarGrid.clampSelectedDateForMonth(LocalDate.of(2026, 3, 31), YearMonth.of(2026, 4)) shouldBe
            LocalDate.of(2026, 4, 30)
    }

    private fun assertGridInvariants(ym: YearMonth, startDay: DayOfWeek): MonthGrid {
        val grid = CalendarGrid.buildMonthGrid(ym, startDay)
        grid.month shouldBe ym
        grid.firstDayOfWeek shouldBe startDay
        grid.cells shouldHaveSize CalendarGrid.CELL_COUNT
        grid.cells.first().date.dayOfWeek shouldBe startDay

        // Strictly consecutive +1 day and accurate (row, col) coordinates.
        for (i in grid.cells.indices) {
            val cell = grid.cells[i]
            cell.row shouldBe (i / CalendarGrid.COLS)
            cell.col shouldBe (i % CalendarGrid.COLS)
            if (i > 0) {
                cell.date shouldBe grid.cells[i - 1].date.plusDays(1)
            }
        }

        // Every day in ym appears exactly once with inTargetMonth == true.
        val inMonth = grid.cells.filter { it.inTargetMonth }
        inMonth shouldHaveSize ym.lengthOfMonth()
        inMonth.map { it.date } shouldBe (1..ym.lengthOfMonth()).map { ym.atDay(it) }

        // All outside cells belong strictly to prevMonth or nextMonth.
        val prevYm = ym.minusMonths(1)
        val nextYm = ym.plusMonths(1)
        grid.cells.filterNot { it.inTargetMonth }.forEach { cell ->
            val cellYm = YearMonth.from(cell.date)
            (cellYm == prevYm || cellYm == nextYm).shouldBeTrue()
        }
        return grid
    }
}

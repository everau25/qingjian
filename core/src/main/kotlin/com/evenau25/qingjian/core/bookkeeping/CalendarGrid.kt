/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

data class CalendarCell(
    val date: LocalDate,
    val inTargetMonth: Boolean,
    val row: Int,
    val col: Int,
)

data class MonthGrid(
    val month: YearMonth,
    val firstDayOfWeek: DayOfWeek,
    val cells: List<CalendarCell>,
)

/**
 * Fixed 6×7 (42-cell) natural-month calendar grid builder and cross-month selection clamper.
 */
object CalendarGrid {
    const val ROWS: Int = 6
    const val COLS: Int = 7
    const val CELL_COUNT: Int = ROWS * COLS

    fun buildMonthGrid(
        month: YearMonth,
        firstDayOfWeek: DayOfWeek = DayOfWeek.MONDAY,
    ): MonthGrid {
        val firstOfMonth = month.atDay(1)
        val leadingOffset = (firstOfMonth.dayOfWeek.value - firstDayOfWeek.value + COLS) % COLS
        val gridStart = firstOfMonth.minusDays(leadingOffset.toLong())
        val cells = ArrayList<CalendarCell>(CELL_COUNT)
        for (index in 0 until CELL_COUNT) {
            val date = gridStart.plusDays(index.toLong())
            cells += CalendarCell(
                date = date,
                inTargetMonth = YearMonth.from(date) == month,
                row = index / COLS,
                col = index % COLS,
            )
        }
        return MonthGrid(
            month = month,
            firstDayOfWeek = firstDayOfWeek,
            cells = cells,
        )
    }

    /** Clamps day-of-month when paging across months (e.g. Jan 31 -> Feb 28/29, Mar 31 -> Apr 30). */
    fun clampSelectedDateForMonth(selected: LocalDate, targetMonth: YearMonth): LocalDate {
        val clampedDay = selected.dayOfMonth.coerceAtMost(targetMonth.lengthOfMonth())
        return targetMonth.atDay(clampedDay)
    }
}

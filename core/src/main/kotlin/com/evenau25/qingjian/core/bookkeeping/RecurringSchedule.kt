/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

enum class RecurrenceFrequency { DAILY, WEEKLY, MONTHLY, YEARLY }

/**
 * Pure-JVM recurring transaction date advancement and daily alarm trigger calculation.
 */
object RecurringSchedule {
    const val ONE_DAY_MS: Long = 24L * 60L * 60L * 1_000L
    const val MIN_VALID_YEAR: Int = 1970
    const val MAX_VALID_YEAR: Int = 2100
    val MIN_EPOCH_DAY: Long = LocalDate.of(MIN_VALID_YEAR, 1, 1).toEpochDay()
    val MAX_EPOCH_DAY: Long = LocalDate.of(MAX_VALID_YEAR, 12, 31).toEpochDay()

    /** Returns `true` iff [epochDay] lies within `1970-01-01..2100-12-31` (safe for `LocalDate.ofEpochDay`). */
    fun isEpochDayInRange(epochDay: Long): Boolean = epochDay in MIN_EPOCH_DAY..MAX_EPOCH_DAY

    /**
     * Validates recurring schedule date bounds:
     * - `nextDueEpochDay >= startEpochDay` (never fires before `startEpochDay`).
     * - `endEpochDay == null || endEpochDay >= startEpochDay`.
     * - Explicitly allows `nextDueEpochDay > endEpochDay` (normally completed historical rules).
     */
    fun isScheduleBoundsValid(
        startEpochDay: Long,
        nextDueEpochDay: Long,
        endEpochDay: Long? = null,
    ): Boolean = nextDueEpochDay >= startEpochDay && (endEpochDay == null || endEpochDay >= startEpochDay)

    /**
     * Enforces [startEpochDay] as a hard lower bound on [nextDueEpochDay].
     * Identity on every valid rule (`nextDueEpochDay >= startEpochDay`), and shields runtime
     * execution, alarm scheduling, UI display, and backup export against legacy on-disk rows with
     * `nextDueEpochDay < startEpochDay`.
     */
    fun effectiveNextDueEpochDay(
        startEpochDay: Long,
        nextDueEpochDay: Long,
    ): Long = maxOf(startEpochDay, nextDueEpochDay)

    /**
     * Advances [currentDue] by [interval] steps of [freq] while strictly preserving [anchorDay]
     * so monthly schedules anchored on day 31 never drift down after short months
     * (`Jan 31 -> Feb 28/29 -> Mar 31 -> Apr 30 -> May 31`).
     */
    fun advanceDueDate(
        anchorDay: Int,
        currentDue: LocalDate,
        freq: RecurrenceFrequency,
        interval: Int = 1,
    ): LocalDate {
        require(anchorDay in 1..31) { "锚定日期必须在 1..31 之间：$anchorDay" }
        require(interval >= 1) { "重复间隔必须大于等于 1：$interval" }
        return when (freq) {
            RecurrenceFrequency.DAILY -> currentDue.plusDays(interval.toLong())
            RecurrenceFrequency.WEEKLY -> currentDue.plusWeeks(interval.toLong())
            RecurrenceFrequency.MONTHLY -> {
                val nextMonth = YearMonth.from(currentDue).plusMonths(interval.toLong())
                nextMonth.atDay(anchorDay.coerceAtMost(nextMonth.lengthOfMonth()))
            }
            RecurrenceFrequency.YEARLY -> {
                val targetMonth = YearMonth.of(currentDue.year + interval, currentDue.month)
                targetMonth.atDay(anchorDay.coerceAtMost(targetMonth.lengthOfMonth()))
            }
        }
    }

    /** Enumerates all due dates `startDue..upTo` inclusive (capped at [maxCount] for safety). */
    fun dueDatesUpTo(
        anchorDay: Int,
        startDue: LocalDate,
        freq: RecurrenceFrequency,
        interval: Int = 1,
        upTo: LocalDate,
        maxCount: Int = 1_000,
    ): List<LocalDate> {
        require(maxCount >= 0) { "maxCount 不可为负" }
        val result = mutableListOf<LocalDate>()
        var cursor = startDue
        while (!cursor.isAfter(upTo) && result.size < maxCount) {
            result += cursor
            cursor = advanceDueDate(anchorDay, cursor, freq, interval)
        }
        return result
    }

    /**
     * Advances [currentDue] along the exact [advanceDueDate] schedule in O(1) time to the earliest
     * occurrence on or after [minDate], preserving [anchorDay] and [interval] phase without drift.
     */
    fun nextDueOnOrAfter(
        anchorDay: Int,
        currentDue: LocalDate,
        freq: RecurrenceFrequency,
        interval: Int = 1,
        minDate: LocalDate,
    ): LocalDate {
        require(anchorDay in 1..31) { "锚定日期必须在 1..31 之间：$anchorDay" }
        require(interval >= 1) { "重复间隔必须大于等于 1：$interval" }
        if (!currentDue.isBefore(minDate)) return currentDue
        val intervalLong = interval.toLong()
        return when (freq) {
            RecurrenceFrequency.DAILY -> {
                val days = ChronoUnit.DAYS.between(currentDue, minDate)
                val steps = (days + intervalLong - 1L) / intervalLong
                currentDue.plusDays(steps * intervalLong)
            }
            RecurrenceFrequency.WEEKLY -> {
                val stepDays = 7L * intervalLong
                val days = ChronoUnit.DAYS.between(currentDue, minDate)
                val steps = (days + stepDays - 1L) / stepDays
                currentDue.plusDays(steps * stepDays)
            }
            RecurrenceFrequency.MONTHLY -> {
                val startYm = YearMonth.from(currentDue)
                val monthsDiff = ChronoUnit.MONTHS.between(startYm, YearMonth.from(minDate)).coerceAtLeast(0L)
                val steps = monthsDiff / intervalLong
                var cursor = if (steps > 0L) {
                    val ym = startYm.plusMonths(steps * intervalLong)
                    ym.atDay(anchorDay.coerceAtMost(ym.lengthOfMonth()))
                } else {
                    currentDue
                }
                while (cursor.isBefore(minDate)) {
                    cursor = advanceDueDate(anchorDay, cursor, freq, interval)
                }
                cursor
            }
            RecurrenceFrequency.YEARLY -> {
                val startYm = YearMonth.from(currentDue)
                val yearsDiff = (minDate.year - currentDue.year).toLong().coerceAtLeast(0L)
                val steps = yearsDiff / intervalLong
                var cursor = if (steps > 0L) {
                    val ym = startYm.plusYears(steps * intervalLong)
                    ym.atDay(anchorDay.coerceAtMost(ym.lengthOfMonth()))
                } else {
                    currentDue
                }
                while (cursor.isBefore(minDate)) {
                    cursor = advanceDueDate(anchorDay, cursor, freq, interval)
                }
                cursor
            }
        }
    }

    /**
     * Computes the next daily alarm trigger epoch millis from [nowZdt].
     * - Out-of-range [hour] and [minute] are safely clamped to `0..23` and `0..59`.
     * - Strictly guarantees `nowMs < triggerMs <= nowMs + 24h`.
     */
    fun nextDailyAlarmTriggerMs(nowZdt: ZonedDateTime, hour: Int, minute: Int): Long {
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        val nowMs = nowZdt.toInstant().toEpochMilli()
        val targetTime = LocalTime.of(safeHour, safeMinute)

        val todayEarlier = ZonedDateTime.of(nowZdt.toLocalDate(), targetTime, nowZdt.zone)
        val todayEarlierMs = todayEarlier.toInstant().toEpochMilli()
        if (todayEarlierMs > nowMs) {
            return todayEarlierMs.coerceAtMost(nowMs + ONE_DAY_MS)
        }
        val todayLaterMs = todayEarlier.withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        if (todayLaterMs > nowMs) {
            return todayLaterMs.coerceAtMost(nowMs + ONE_DAY_MS)
        }

        val tomorrow = ZonedDateTime.of(nowZdt.toLocalDate().plusDays(1), targetTime, nowZdt.zone)
        val tomorrowMs = tomorrow.toInstant().toEpochMilli()
        return tomorrowMs.coerceIn(nowMs + 1L, nowMs + ONE_DAY_MS)
    }
}

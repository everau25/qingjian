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
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime

class RecurringSchedulePropertyTest {

    @Test
    fun `BUG-DOM-06 advanceDueDate strictly increases and preserves anchorDay 31 without permanent drift`() = runBugProperty(
        bugId = "BUG-DOM-06",
        testName = "recurring_advance_and_anchor_day_preservation",
    ) { config ->
        val anchorArb = Arb.int(1..31).withEdgecases(1, 28, 29, 30, 31)
        val intervalArb = Arb.int(1..6).withEdgecases(1, 2, 3)

        checkAll(
            config,
            SyntheticArbs.localDate(2000, 2090),
            Arb.enum<RecurrenceFrequency>(),
            anchorArb,
            intervalArb,
        ) { start, freq, anchor, interval ->
            val next = RecurringSchedule.advanceDueDate(anchor, start, freq, interval)
            next.isAfter(start).shouldBeTrue()
            if (freq == RecurrenceFrequency.MONTHLY) {
                val expectedYm = YearMonth.from(start).plusMonths(interval.toLong())
                YearMonth.from(next) shouldBe expectedYm
                next.dayOfMonth shouldBe minOf(anchor, expectedYm.lengthOfMonth())
            }
        }

        // Monthly anchorDay=31 across leap year 2024 and non-leap year 2026: Jan 31 -> Feb 28/29 -> Mar 31 -> Apr 30 -> May 31!
        val leapSequence = RecurringSchedule.dueDatesUpTo(
            anchorDay = 31,
            startDue = LocalDate.of(2024, 1, 31),
            freq = RecurrenceFrequency.MONTHLY,
            interval = 1,
            upTo = LocalDate.of(2024, 5, 31),
        )
        leapSequence shouldBe listOf(
            LocalDate.of(2024, 1, 31),
            LocalDate.of(2024, 2, 29),
            LocalDate.of(2024, 3, 31),
            LocalDate.of(2024, 4, 30),
            LocalDate.of(2024, 5, 31),
        )

        val nonLeapSequence = RecurringSchedule.dueDatesUpTo(
            anchorDay = 31,
            startDue = LocalDate.of(2026, 1, 31),
            freq = RecurrenceFrequency.MONTHLY,
            interval = 1,
            upTo = LocalDate.of(2026, 5, 31),
        )
        nonLeapSequence shouldBe listOf(
            LocalDate.of(2026, 1, 31),
            LocalDate.of(2026, 2, 28),
            LocalDate.of(2026, 3, 31),
            LocalDate.of(2026, 4, 30),
            LocalDate.of(2026, 5, 31),
        )

        // Yearly anchorDay=29 starting leap Feb 29 recovers Feb 29 on next leap year.
        val yearlyLeap = RecurringSchedule.dueDatesUpTo(
            anchorDay = 29,
            startDue = LocalDate.of(2024, 2, 29),
            freq = RecurrenceFrequency.YEARLY,
            interval = 1,
            upTo = LocalDate.of(2028, 3, 1),
        )
        yearlyLeap shouldBe listOf(
            LocalDate.of(2024, 2, 29),
            LocalDate.of(2025, 2, 28),
            LocalDate.of(2026, 2, 28),
            LocalDate.of(2027, 2, 28),
            LocalDate.of(2028, 2, 29),
        )

        // maxCount cap strictly respected.
        RecurringSchedule.dueDatesUpTo(
            anchorDay = 1,
            startDue = LocalDate.of(2026, 1, 1),
            freq = RecurrenceFrequency.DAILY,
            interval = 1,
            upTo = LocalDate.of(2026, 12, 31),
            maxCount = 10,
        ) shouldHaveSize 10
    }

    @Test
    fun `BUG-DOM-07 nextDailyAlarmTriggerMs clamps out-of-range hour and minute and satisfies now lt trigger lte now+24h`() = runBugProperty(
        bugId = "BUG-DOM-07",
        testName = "daily_alarm_clamping_and_24h_bounds",
    ) { config ->
        val hourArb = Arb.int(-10..35).withEdgecases(-10, -1, 0, 12, 23, 24, 35)
        val minuteArb = Arb.int(-10..90).withEdgecases(-10, -1, 0, 30, 59, 60, 90)

        checkAll(
            config,
            SyntheticArbs.localDateTime2000To2099(),
            SyntheticArbs.zoneId(),
            hourArb,
            minuteArb,
        ) { ldt, zone, hour, minute ->
            val nowZdt = ldt.atZone(zone)
            val nowMs = nowZdt.toInstant().toEpochMilli()
            val triggerMs = RecurringSchedule.nextDailyAlarmTriggerMs(nowZdt, hour, minute)

            triggerMs shouldBeGreaterThan nowMs
            triggerMs shouldBeLessThanOrEqual (nowMs + RecurringSchedule.ONE_DAY_MS)
        }

        // Exact current minute match must advance to tomorrow (never infinite-loop on same minute).
        val exactMinuteNow = ZonedDateTime.of(2026, 6, 15, 21, 30, 0, 0, ZoneId.of("Asia/Shanghai"))
        val exactMs = exactMinuteNow.toInstant().toEpochMilli()
        val nextDayTrigger = RecurringSchedule.nextDailyAlarmTriggerMs(exactMinuteNow, 21, 30)
        nextDayTrigger shouldBe (exactMs + RecurringSchedule.ONE_DAY_MS)

        // DST fall-back day (25-hour day in America/Los_Angeles: 2026-11-01) still obeys <= now + 24h.
        val dstFallBack = ZonedDateTime.of(2026, 11, 1, 0, 30, 0, 0, ZoneId.of("America/Los_Angeles"))
        val dstTrigger = RecurringSchedule.nextDailyAlarmTriggerMs(dstFallBack, 0, 30)
        dstTrigger shouldBeGreaterThan dstFallBack.toInstant().toEpochMilli()
        dstTrigger shouldBeLessThanOrEqual (dstFallBack.toInstant().toEpochMilli() + RecurringSchedule.ONE_DAY_MS)
    }

    @Test
    fun `P0-2 nextDueOnOrAfter matches iterative advanceDueDate across all frequencies, anchors, leap years, and multi-decade spans`() =
        runBugProperty(
            bugId = "P0-2",
            testName = "next_due_on_or_after_matches_iterative_schedule",
        ) { config ->
            val anchorArb = Arb.int(1..31).withEdgecases(1, 28, 29, 30, 31)
            val intervalArb = Arb.int(1..6).withEdgecases(1, 2, 3)
            val offsetDaysArb = Arb.int(-10..1_500).withEdgecases(-5, 0, 1, 28, 29, 31, 60, 365, 366, 1_461)

            checkAll(
                config,
                SyntheticArbs.localDate(2000, 2060),
                Arb.enum<RecurrenceFrequency>(),
                anchorArb,
                intervalArb,
                offsetDaysArb,
            ) { currentDue, freq, anchor, interval, offsetDays ->
                val minDate = currentDue.plusDays(offsetDays.toLong())
                val fast = RecurringSchedule.nextDueOnOrAfter(anchor, currentDue, freq, interval, minDate)

                var expected = currentDue
                while (expected.isBefore(minDate)) {
                    expected = RecurringSchedule.advanceDueDate(anchor, expected, freq, interval)
                }
                fast shouldBe expected
                (!fast.isBefore(minDate)).shouldBeTrue()
            }

            // Multi-decade O(1) leap check (56 years daily -> instant).
            RecurringSchedule.nextDueOnOrAfter(
                anchorDay = 1,
                currentDue = LocalDate.of(1970, 1, 1),
                freq = RecurrenceFrequency.DAILY,
                interval = 1,
                minDate = LocalDate.of(2026, 12, 28),
            ) shouldBe LocalDate.of(2026, 12, 28)

            // Monthly anchorDay=31 preserved across Feb 28/29.
            RecurringSchedule.nextDueOnOrAfter(
                anchorDay = 31,
                currentDue = LocalDate.of(2024, 1, 31),
                freq = RecurrenceFrequency.MONTHLY,
                interval = 1,
                minDate = LocalDate.of(2024, 3, 15),
            ) shouldBe LocalDate.of(2024, 3, 31)
        }

    @Test
    fun `B07 schedule bounds and effectiveNextDueEpochDay enforce start lower bound while preserving completed rules`() =
        runBugProperty(
            bugId = "B07",
            testName = "schedule_bounds_and_effective_next_due_invariants",
        ) { config ->
            val offsetArb = Arb.int(-365..365).withEdgecases(-31, -1, 0, 1, 31)
            checkAll(
                config,
                SyntheticArbs.localDate(1975, 2095),
                offsetArb,
                offsetArb,
            ) { startDate, dueOffset, endOffset ->
                val startDay = startDate.toEpochDay()
                val dueDay = startDate.plusDays(dueOffset.toLong()).toEpochDay()
                val endDay = startDate.plusDays(endOffset.toLong()).toEpochDay()

                RecurringSchedule.isEpochDayInRange(startDay) shouldBe true
                RecurringSchedule.effectiveNextDueEpochDay(startDay, dueDay) shouldBe maxOf(startDay, dueDay)

                val validWithoutEnd = RecurringSchedule.isScheduleBoundsValid(startDay, dueDay, null)
                validWithoutEnd shouldBe (dueDay >= startDay)

                // Completed historical rules (nextDue > end >= start) MUST be valid!
                val validWithEnd = RecurringSchedule.isScheduleBoundsValid(startDay, dueDay, endDay)
                validWithEnd shouldBe (dueDay >= startDay && endDay >= startDay)
            }

            RecurringSchedule.isEpochDayInRange(LocalDate.of(1970, 1, 1).toEpochDay()) shouldBe true
            RecurringSchedule.isEpochDayInRange(LocalDate.of(2100, 12, 31).toEpochDay()) shouldBe true
            RecurringSchedule.isEpochDayInRange(LocalDate.of(1969, 12, 31).toEpochDay()) shouldBe false
            RecurringSchedule.isEpochDayInRange(LocalDate.of(2101, 1, 1).toEpochDay()) shouldBe false
        }
}

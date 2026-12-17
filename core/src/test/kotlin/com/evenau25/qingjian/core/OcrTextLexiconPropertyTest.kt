/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

class OcrTextLexiconPropertyTest {

    @Test
    fun `BUG-CORE-04 split-digit timestamps across separators and timezones parse identically`() = runBugProperty(
        bugId = "BUG-CORE-04",
        testName = "timestamp_separators_split_digits_and_timezones",
    ) { config ->
        val sepArb = Arb.element("-", "/", ".", "ymd")
        checkAll(
            config,
            SyntheticArbs.localDateTime2000To2099(),
            sepArb,
            Arb.boolean(),
            Arb.boolean(),
            SyntheticArbs.zoneId(),
        ) { dt, sep, includeSeconds, splitDigits, zone ->
            val y = dt.year.toString().padStart(4, '0')
            val m = dt.monthValue.toString().padStart(2, '0')
            val d = dt.dayOfMonth.toString().padStart(2, '0')
            val hh = dt.hour.toString().padStart(2, '0')
            val mm = dt.minute.toString().padStart(2, '0')
            val ss = dt.second.toString().padStart(2, '0')

            val mFmt = if (splitDigits) "${m[0]} ${m[1]}" else m
            val dFmt = if (splitDigits) "${d[0]} ${d[1]}" else d
            val hhFmt = if (splitDigits) "${hh[0]} ${hh[1]}" else hh
            val mmFmt = if (splitDigits) "${mm[0]} ${mm[1]}" else mm
            val ssFmt = if (splitDigits) "${ss[0]} ${ss[1]}" else ss

            val datePart = if (sep == "ymd") "${y}年${mFmt}月${dFmt}日" else "$y$sep$mFmt$sep$dFmt"
            val timePart = if (includeSeconds) "$hhFmt:$mmFmt:$ssFmt" else "$hhFmt：$mmFmt"
            val raw = "支付时间：$datePart $timePart"

            val expected = LocalDateTime.of(
                dt.year, dt.monthValue, dt.dayOfMonth,
                dt.hour, dt.minute, if (includeSeconds) dt.second else 0,
            ).atZone(zone).toInstant().toEpochMilli()

            OcrTextLexicon.parseTimestamp(raw, maxAllowedAtMs = null, zoneId = zone) shouldBe expected
        }
    }

    @Test
    fun `BUG-CORE-04 maxAllowedAtMs enforces exact inclusive upper bound and MIN_VALID_EPOCH_MS lower bound`() = runBugProperty(
        bugId = "BUG-CORE-04",
        testName = "timestamp_max_allowed_boundary",
    ) { config ->
        checkAll(config, SyntheticArbs.localDateTime2000To2099(), SyntheticArbs.zoneId()) { dt, zone ->
            val raw = "%04d-%02d-%02d %02d:%02d:%02d".format(
                dt.year, dt.monthValue, dt.dayOfMonth, dt.hour, dt.minute, dt.second,
            )
            val expected = dt.atZone(zone).toInstant().toEpochMilli()
            if (expected >= OcrTextLexicon.MIN_VALID_EPOCH_MS) {
                OcrTextLexicon.parseTimestamp(raw, maxAllowedAtMs = expected, zoneId = zone) shouldBe expected
                OcrTextLexicon.parseTimestamp(raw, maxAllowedAtMs = expected - 1L, zoneId = zone).shouldBeNull()
            } else {
                // Early 2000-01-01 in western timezones falls below MIN_VALID_EPOCH_MS (UTC+8 epoch start).
                OcrTextLexicon.parseTimestamp(raw, maxAllowedAtMs = expected + 86_400_000L, zoneId = zone).shouldBeNull()
            }
        }

        // Pre-2000 explicitly rejected.
        OcrTextLexicon.parseTimestamp("1999-12-31 23:59:59", maxAllowedAtMs = Long.MAX_VALUE, zoneId = ZoneOffset.UTC)
            .shouldBeNull()
    }

    @Test
    fun `BUG-CORE-04 invalid calendar dates and fuzzed strings return null without throwing`() = runBugProperty(
        bugId = "BUG-CORE-04",
        testName = "timestamp_rejects_invalid_dates_without_throwing",
    ) { config ->
        val invalidDates = Arb.of(
            "",
            "   ",
            "2026-02-29 12:00:00", // non-leap year
            "2025-02-29 08:30:00",
            "2026-02-30 10:00:00",
            "2026-04-31 10:00:00",
            "2026-06-31 10:00:00",
            "2026-00-10 10:00:00",
            "2026-13-01 10:00:00",
            "2026-05-00 10:00:00",
            "2026-05-32 10:00:00",
            "2026-05-10 24:00:00",
            "2026-05-10 25:10:00",
            "2026-05-10 12:60:00",
            "2026-05-10 12:00:60",
            "1999-12-31 23:59:59",
            "2026-02-3 0 12:00",
        )
        checkAll(config, invalidDates, SyntheticArbs.zoneId()) { bad, zone ->
            OcrTextLexicon.parseTimestamp(bad, maxAllowedAtMs = Long.MAX_VALUE, zoneId = zone).shouldBeNull()
        }

        checkAll(config, Arb.string(0..40)) { fuzz ->
            // Must never throw on arbitrary strings.
            OcrTextLexicon.parseTimestamp(fuzz, maxAllowedAtMs = Long.MAX_VALUE, zoneId = ZoneOffset.UTC)
        }
    }
}

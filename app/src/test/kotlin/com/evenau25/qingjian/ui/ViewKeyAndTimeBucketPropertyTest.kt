/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui

import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.composeViewKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Property-based tests for [composeViewKey] covering `BUG-ROOT-13`:
 * midnight crossing must invalidate view keys across all time zones, including non-30s-aligned
 * offsets where pre-midnight and post-midnight fall inside the same 30-second epoch bucket.
 */
class ViewKeyAndTimeBucketPropertyTest {

    private companion object {
        const val BUCKET_MS: Long = 30_000L

        val REQUIRED_ZONES: List<ZoneId> = listOf(
            ZoneId.of("Asia/Shanghai"),
            ZoneOffset.UTC,
            ZoneId.of("America/Los_Angeles"),
            ZoneId.of("Asia/Kolkata"),
            ZoneOffset.ofTotalSeconds(10),
        )

        val EXTENDED_ZONES: List<ZoneId> = REQUIRED_ZONES + listOf(
            ZoneId.of("America/New_York"),
            ZoneId.of("Asia/Kathmandu"),
            ZoneId.of("Pacific/Chatham"),
            ZoneId.of("America/Havana"),
            ZoneOffset.ofTotalSeconds(-10),
            ZoneOffset.ofTotalSeconds(8 * 3600 + 10),
            ZoneOffset.ofTotalSeconds(-8 * 3600 + 17),
        )

        val EDGE_DATES: List<LocalDate> = listOf(
            LocalDate.of(1969, 12, 31),
            LocalDate.of(1970, 1, 1),
            LocalDate.of(2024, 2, 28),
            LocalDate.of(2024, 2, 29),
            LocalDate.of(2025, 12, 31),
            LocalDate.of(2026, 3, 8),
            LocalDate.of(2026, 11, 1),
        )
    }

    private val zoneArb: Arb<ZoneId> = Arb.choice(
        Arb.of(EXTENDED_ZONES),
        Arb.int(-18 * 3600..18 * 3600).map { seconds -> ZoneOffset.ofTotalSeconds(seconds) },
    ).withEdgecases(REQUIRED_ZONES)

    private val nonBucketAlignedOffsetArb: Arb<ZoneOffset> = Arb.int(-18 * 3600..18 * 3600)
        .map { raw ->
            val adjusted = if (raw % 30 == 0) {
                if (raw == 18 * 3600) raw - 10 else raw + 10
            } else {
                raw
            }
            ZoneOffset.ofTotalSeconds(adjusted)
        }
        .withEdgecases(
            ZoneOffset.ofTotalSeconds(10),
            ZoneOffset.ofTotalSeconds(-10),
            ZoneOffset.ofTotalSeconds(1),
            ZoneOffset.ofTotalSeconds(29),
            ZoneOffset.ofTotalSeconds(8 * 3600 + 10),
            ZoneOffset.ofTotalSeconds(-5 * 3600 - 13),
        )

    private val localDateArb: Arb<LocalDate> = Arb.long(-365L..47_000L)
        .map(LocalDate::ofEpochDay)
        .withEdgecases(EDGE_DATES)

    private val monthKeyArb: Arb<String> = Arb.choice(
        Arb.of("2026-01", "2026-05", "2024-02", "2025-12", "", "2026-05|s=1:a"),
        Arb.string(0..20),
    )

    private val searchArb: Arb<String> = Arb.choice(
        Arb.of("", "美团", "微信|p=1", "咖啡:12", " ", "r=99|l=2"),
        Arb.string(0..24),
    )

    private val filterTypeArb: Arb<String?> = Arb.of("EXPENSE", "INCOME", "TRANSFER", "REFUND", "", "A|B:C")
        .orNull(0.25)

    @Test
    fun midnightStraddlingAlwaysInvalidatesViewKeyAcrossAllZones() = runBugProperty(
        bugId = "BUG-ROOT-13",
        testName = "midnightStraddlingAlwaysInvalidatesViewKeyAcrossAllZones",
    ) { config ->
        val beforeDeltaArb = Arb.long(1L..29_999L).withEdgecases(1L, 10L, 999L, 9_999L, 29_999L)
        val afterDeltaArb = Arb.long(0L..29_999L).withEdgecases(0L, 1L, 10L, 999L, 29_999L)

        checkAll(config, zoneArb, localDateArb, beforeDeltaArb, afterDeltaArb) { zone, date, beforeDelta, afterDelta ->
            val nextDate = date.plusDays(1)
            val midnightMs = nextDate.atStartOfDay(zone).toInstant().toEpochMilli()
            val t1 = midnightMs - beforeDelta
            val t2 = midnightMs + afterDelta

            val d1 = Instant.ofEpochMilli(t1).atZone(zone).toLocalDate()
            val d2 = Instant.ofEpochMilli(t2).atZone(zone).toLocalDate()
            d1 shouldNotBe d2

            val k1 = composeViewKey(
                revision = 7L,
                monthKey = "2026-05",
                search = "奶茶",
                filterType = "EXPENSE",
                ledgerId = 1L,
                privacyMask = false,
                nowMs = t1,
                zoneId = zone,
            )
            val k2 = composeViewKey(
                revision = 7L,
                monthKey = "2026-05",
                search = "奶茶",
                filterType = "EXPENSE",
                ledgerId = 1L,
                privacyMask = false,
                nowMs = t2,
                zoneId = zone,
            )
            k1 shouldNotBe k2
        }
    }

    @Test
    fun midnightInsideSameThirtySecondBucketStillInvalidatesViewKey() = runBugProperty(
        bugId = "BUG-ROOT-13",
        testName = "midnightInsideSameThirtySecondBucketStillInvalidatesViewKey",
    ) { config ->
        // Positive dates (1971..2099) ensure both floorDiv and truncating '/' agree and match.
        val postEpochDateArb = Arb.long(400L..47_000L)
            .map(LocalDate::ofEpochDay)
            .withEdgecases(
                LocalDate.of(2024, 2, 28),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2025, 12, 31),
                LocalDate.of(2026, 6, 15),
            )
        val fractionArb = Arb.int(0..999).withEdgecases(0, 1, 500, 998, 999)

        checkAll(
            config,
            nonBucketAlignedOffsetArb,
            postEpochDateArb,
            fractionArb,
            fractionArb,
        ) { zone, date, beforeFrac, afterFrac ->
            val midnightMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val bucketStart = Math.floorDiv(midnightMs, BUCKET_MS) * BUCKET_MS
            val bucketEndExclusive = bucketStart + BUCKET_MS

            val beforeSpan = midnightMs - bucketStart
            val afterSpan = bucketEndExclusive - midnightMs
            require(beforeSpan > 0L && afterSpan > 0L) {
                "Expected non-30s-aligned zone $zone to place midnight strictly inside bucket"
            }

            val t1 = bucketStart + (beforeSpan * beforeFrac / 1000L).coerceIn(0L, beforeSpan - 1L)
            val t2 = midnightMs + (afterSpan * afterFrac / 1000L).coerceIn(0L, afterSpan - 1L)

            // Both truncating division and floorDiv report the exact same 30s bucket.
            (t1 / BUCKET_MS) shouldBe (t2 / BUCKET_MS)
            Math.floorDiv(t1, BUCKET_MS) shouldBe Math.floorDiv(t2, BUCKET_MS)
            Instant.ofEpochMilli(t1).atZone(zone).toLocalDate() shouldNotBe
                Instant.ofEpochMilli(t2).atZone(zone).toLocalDate()

            val k1 = composeViewKey(
                revision = 42L,
                monthKey = "${date.year}-${date.monthValue.toString().padStart(2, '0')}",
                search = "",
                filterType = null,
                ledgerId = 3L,
                privacyMask = true,
                nowMs = t1,
                zoneId = zone,
            )
            val k2 = composeViewKey(
                revision = 42L,
                monthKey = "${date.year}-${date.monthValue.toString().padStart(2, '0')}",
                search = "",
                filterType = null,
                ledgerId = 3L,
                privacyMask = true,
                nowMs = t2,
                zoneId = zone,
            )
            k1 shouldNotBe k2
        }

        // Also explicitly verify the negative-to-zero epoch boundary in UTC where (-1L / 30_000L == 0L / 30_000L).
        (-1L / BUCKET_MS) shouldBe (0L / BUCKET_MS)
        composeViewKey(0L, "1970-01", "", null, 1L, false, -1L, ZoneOffset.UTC) shouldNotBe
            composeViewKey(0L, "1970-01", "", null, 1L, false, 0L, ZoneOffset.UTC)
    }

    @Test
    fun sameLocalDateAndSameBucketYieldsIdenticalKeyAndNextBucketDiffers() = runBugProperty(
        bugId = "BUG-ROOT-13",
        testName = "sameLocalDateAndSameBucketYieldsIdenticalKeyAndNextBucketDiffers",
    ) { config ->
        val epochMsArb = Arb.long(1_577_836_800_000L..2_100_000_000_000L)
            .withEdgecases(1_700_000_000_000L, 1_760_000_000_000L, 1_767_225_600_000L)
        val offsetInBucketArb = Arb.long(0L until BUCKET_MS).withEdgecases(0L, 1L, 15_000L, BUCKET_MS - 1L)

        checkAll(
            config,
            zoneArb,
            epochMsArb,
            offsetInBucketArb,
            Arb.boolean(),
        ) { zone, rawMs, candidateOffset, privacyMask ->
            val bucketStart = Math.floorDiv(rawMs, BUCKET_MS) * BUCKET_MS
            val t1 = rawMs
            val date1 = Instant.ofEpochMilli(t1).atZone(zone).toLocalDate()
            val candidate = bucketStart + candidateOffset
            val t2 = if (Instant.ofEpochMilli(candidate).atZone(zone).toLocalDate() == date1) {
                candidate
            } else {
                // Clamp inside the same local date and same 30s bucket when midnight bisects the bucket.
                val dayStart = date1.atStartOfDay(zone).toInstant().toEpochMilli()
                val nextDayStart = date1.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val low = maxOf(bucketStart, dayStart)
                val high = minOf(bucketStart + BUCKET_MS - 1L, nextDayStart - 1L)
                low + Math.floorMod(candidateOffset, (high - low + 1L))
            }

            Math.floorDiv(t1, BUCKET_MS) shouldBe Math.floorDiv(t2, BUCKET_MS)
            Instant.ofEpochMilli(t1).atZone(zone).toLocalDate() shouldBe
                Instant.ofEpochMilli(t2).atZone(zone).toLocalDate()

            val k1 = composeViewKey(11L, "2026-05", "外卖", "EXPENSE", 2L, privacyMask, t1, zone)
            val k2 = composeViewKey(11L, "2026-05", "外卖", "EXPENSE", 2L, privacyMask, t2, zone)
            k1 shouldBe k2

            val kNextBucket = composeViewKey(11L, "2026-05", "外卖", "EXPENSE", 2L, privacyMask, t1 + BUCKET_MS, zone)
            k1 shouldNotBe kNextBucket
        }
    }

    @Test
    fun varyingAnyInputParameterOrDelimiterProducesDistinctViewKey() = runBugProperty(
        bugId = "BUG-ROOT-13",
        testName = "varyingAnyInputParameterOrDelimiterProducesDistinctViewKey",
    ) { config ->
        val revisionArb = Arb.long(-1000L..100_000L).withEdgecases(0L, 1L, Long.MAX_VALUE - 1L)
        val ledgerArb = Arb.long(0L..10_000L).withEdgecases(0L, 1L, 99L)

        checkAll(
            config,
            revisionArb,
            monthKeyArb,
            searchArb,
            filterTypeArb,
            ledgerArb,
            Arb.boolean(),
        ) { revision, monthKey, search, filterType, ledgerId, privacyMask ->
            val nowMs = 1_760_000_012_345L
            val zone = ZoneId.of("Asia/Shanghai")

            val base = composeViewKey(revision, monthKey, search, filterType, ledgerId, privacyMask, nowMs, zone)

            // Varying each single field must produce a distinct viewKey.
            composeViewKey(revision + 1L, monthKey, search, filterType, ledgerId, privacyMask, nowMs, zone) shouldNotBe base
            composeViewKey(revision, "$monthKey#", search, filterType, ledgerId, privacyMask, nowMs, zone) shouldNotBe base
            composeViewKey(revision, monthKey, "${search}x", filterType, ledgerId, privacyMask, nowMs, zone) shouldNotBe base
            val altFilter: String? = when (filterType) {
                null -> ""
                "" -> null
                else -> "${filterType}_ALT"
            }
            composeViewKey(revision, monthKey, search, altFilter, ledgerId, privacyMask, nowMs, zone) shouldNotBe base
            composeViewKey(revision, monthKey, search, filterType, ledgerId + 1L, privacyMask, nowMs, zone) shouldNotBe base
            composeViewKey(revision, monthKey, search, filterType, ledgerId, !privacyMask, nowMs, zone) shouldNotBe base
        }

        // Delimiter injection regression: length-prefixed encoding prevents boundary smuggling.
        val nowMs = 1_760_000_000_000L
        val zone = ZoneOffset.UTC
        val nullFilterKey = composeViewKey(1L, "2026-05", "", null, 1L, false, nowMs, zone)
        val emptyFilterKey = composeViewKey(1L, "2026-05", "", "", 1L, false, nowMs, zone)
        nullFilterKey shouldNotBe emptyFilterKey

        val smuggleA = composeViewKey(1L, "2026-05|s=1:a", "", null, 1L, false, nowMs, zone)
        val smuggleB = composeViewKey(1L, "2026-05", "a", null, 1L, false, nowMs, zone)
        smuggleA shouldNotBe smuggleB
    }
}

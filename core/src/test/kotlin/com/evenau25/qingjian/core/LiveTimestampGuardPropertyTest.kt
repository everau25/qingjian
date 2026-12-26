/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class LiveTimestampGuardPropertyTest {
    private val oneDayMs = 24L * 60L * 60L * 1_000L
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    @Test
    fun `BUG-CORE-13 stray unlabeled coupon date older than 24h never overrides livePaymentAt`() = runBugProperty(
        bugId = "BUG-CORE-13",
        testName = "stray_past_coupon_date_blocked",
    ) { config ->
        val zone = ZoneId.systemDefault()
        val liveAt = Instant.parse("2026-09-30T14:25:10Z").toEpochMilli()
        val capturedAt = liveAt + 2_000L
        // Stray offsets strictly > 24h in the past (pinned at exact 24h + 1s because OCR date is 1s resolution)
        val pastOffsetSec = Arb.long(86_401L..30L * 86_400L)
            .withEdgecases(86_401L, 86_460L, 7L * 86_400L, 30L * 86_400L)

        checkAll(config, pastOffsetSec, SyntheticArbs.realisticBillCents()) { offsetSec, cents ->
            val strayMs = liveAt - offsetSec * 1_000L
            val strayText = Instant.ofEpochMilli(strayMs).atZone(zone).format(fmt)
            val lines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 48),
                SyntheticArbs.ocrLine("¥${Money.format(cents)}", 320, 340, 320, 80),
                SyntheticArbs.ocrLine("优惠券有效期 $strayText", 180, 920, 620, 40),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                livePaymentAt = liveAt,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            parsed.shouldNotBeNull()
            parsed.occurredAt shouldBe liveAt
            parsed.timeExplicit.shouldBeFalse()
            parsed.reliable.shouldBeTrue()
        }
    }

    @Test
    fun `BUG-CORE-13 recent unlabeled time within 24h and explicit labeled payment time are accepted`() = runBugProperty(
        bugId = "BUG-CORE-13",
        testName = "recent_unlabeled_and_explicit_labeled_timestamps_accepted",
    ) { config ->
        val zone = ZoneId.systemDefault()
        val liveAt = Instant.parse("2026-09-30T14:25:10Z").toEpochMilli()
        val capturedAt = liveAt + 2_000L
        val recentOffsetSec = Arb.long(0L..86_400L).withEdgecases(0L, 1L, 60L, 3600L, 86_400L)
        val olderLabeledOffsetSec = Arb.long(86_401L..14L * 86_400L).withEdgecases(86_401L, 5L * 86_400L)

        checkAll(config, recentOffsetSec, olderLabeledOffsetSec, SyntheticArbs.realisticBillCents()) { recentSec, oldSec, cents ->
            val recentMs = liveAt - recentSec * 1_000L
            val recentText = Instant.ofEpochMilli(recentMs).atZone(zone).format(fmt)
            val recentLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 48),
                SyntheticArbs.ocrLine("¥${Money.format(cents)}", 320, 340, 320, 80),
                SyntheticArbs.ocrLine(recentText, 240, 620, 480, 40),
            )
            val parsedRecent = LocalOcrBillParser.parse(
                lines = recentLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                livePaymentAt = liveAt,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            parsedRecent.shouldNotBeNull()
            parsedRecent.occurredAt shouldBe recentMs
            parsedRecent.timeExplicit.shouldBeTrue()
            (liveAt - recentMs <= oneDayMs).shouldBeTrue()

            // Explicitly labeled "支付时间" overrides livePaymentAt even when older than 24h (as long as <= capturedAt).
            val explicitMs = liveAt - oldSec * 1_000L
            val explicitText = Instant.ofEpochMilli(explicitMs).atZone(zone).format(fmt)
            val explicitLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 48),
                SyntheticArbs.ocrLine("¥${Money.format(cents)}", 320, 340, 320, 80),
                SyntheticArbs.ocrLine("支付时间：$explicitText", 180, 620, 580, 40),
            )
            val parsedExplicit = LocalOcrBillParser.parse(
                lines = explicitLines,
                width = 1080,
                height = 2400,
                capturedAt = capturedAt,
                livePaymentAt = liveAt,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            parsedExplicit.shouldNotBeNull()
            parsedExplicit.occurredAt shouldBe explicitMs
            parsedExplicit.timeExplicit.shouldBeTrue()
        }
    }
}

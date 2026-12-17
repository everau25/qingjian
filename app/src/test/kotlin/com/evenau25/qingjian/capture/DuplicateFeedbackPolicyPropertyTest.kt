/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import org.junit.Test

/**
 * Property-based tests for [CaptureProcessor] duplicate staleness / feedback policy
 * and [PaymentRecognitionQueue.shouldRecordCaptureHealthSuccess] covering `BUG-ROOT-06`.
 */
class DuplicateFeedbackPolicyPropertyTest {

    private val zones = listOf(
        ZoneId.of("Asia/Shanghai"),
        ZoneId.of("UTC"),
        ZoneId.of("America/Los_Angeles"),
        ZoneOffset.ofTotalSeconds(10),
    )

    private val windowMs = CaptureProcessor.STALE_DUPLICATE_WINDOW_MS

    private fun summary(createdAtMs: Long, occurredAtMs: Long, reviewState: TransactionReviewState = TransactionReviewState.POSTED) =
        CapturedTxSummary(
            transactionId = 1L,
            uid = "u-1",
            type = TransactionKind.EXPENSE,
            amountCents = 1990L,
            merchant = "青禾面馆",
            categoryName = "餐饮美食",
            accountName = "微信零钱",
            occurredAtMs = occurredAtMs,
            reviewState = reviewState,
            createdAtMs = createdAtMs,
        )

    @Test
    fun isStaleDuplicateMatchesExactMidnightAndAbsoluteWindowRule() = runBugProperty(
        bugId = "BUG-ROOT-06",
        testName = "isStaleDuplicateMatchesExactMidnightAndAbsoluteWindowRule",
    ) { config ->
        val zoneArb = Arb.element(zones)
        val deltaArb = Arb.choice(
            Arb.long(-windowMs * 2..windowMs * 2),
            Arb.long(-30_000L..30_000L),
            Arb.long(-48 * 3_600_000L..48 * 3_600_000L),
        ).withEdgecases(
            -windowMs - 1L,
            -windowMs,
            -windowMs + 1L,
            -1L,
            0L,
            1L,
            windowMs - 1L,
            windowMs,
            windowMs + 1L,
        )

        checkAll(config, zoneArb, SyntheticArbs.localDateTime2000To2099(), deltaArb, deltaArb) {
            zone, nowLocal, createdDelta, occurredDelta ->
            val nowMs = nowLocal.atZone(zone).toInstant().toEpochMilli()
            val createdAt = nowMs + createdDelta
            val occurredAt = nowMs + occurredDelta

            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val createdDay = Instant.ofEpochMilli(createdAt).atZone(zone).toLocalDate()
            val occurredDay = Instant.ofEpochMilli(occurredAt).atZone(zone).toLocalDate()
            val expectedStale = createdDay != today ||
                occurredDay != today ||
                abs(nowMs - createdAt) > windowMs ||
                abs(nowMs - occurredAt) > windowMs

            CaptureProcessor.isStaleDuplicateRecord(createdAt, occurredAt, nowMs, zone) shouldBe expectedStale
            CaptureProcessor.isStaleDuplicate(summary(createdAt, occurredAt), nowMs, zone) shouldBe expectedStale
            CaptureProcessor.isStaleDuplicate(null, nowMs, zone).shouldBeTrue()
        }
    }

    @Test
    fun crossMidnightWithinTwoMinutesIsAlwaysStale() = runBugProperty(
        bugId = "BUG-ROOT-06",
        testName = "crossMidnightWithinTwoMinutesIsAlwaysStale",
    ) { config ->
        val zoneArb = Arb.element(zones)
        val beforeSecArb = Arb.long(1L..60L).withEdgecases(1L, 10L, 59L)
        val afterSecArb = Arb.long(0L..59L).withEdgecases(0L, 1L, 5L, 59L)
        checkAll(config, zoneArb, SyntheticArbs.localDate(), beforeSecArb, afterSecArb) {
            zone, date, beforeSec, afterSec ->
            val midnightMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val recMs = midnightMs - beforeSec * 1_000L
            val nowMs = midnightMs + afterSec * 1_000L
            // Guard against DST spring-forward skipping 00:00
            val recDate = Instant.ofEpochMilli(recMs).atZone(zone).toLocalDate()
            val nowDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            if (recDate != nowDate) {
                CaptureProcessor.isStaleDuplicateRecord(recMs, recMs, nowMs, zone).shouldBeTrue()
            }
        }
    }

    @Test
    fun duplicateTaskMessageNeverStartsWithSavedPrefixAndFits20Chars() = runBugProperty(
        bugId = "BUG-ROOT-06",
        testName = "duplicateTaskMessageNeverStartsWithSavedPrefixAndFits20Chars",
    ) { config ->
        val zoneArb = Arb.element(zones)
        val enrichedArb = Arb.choice(Arb.of(null, "", "   "), SyntheticArbs.syntheticBranchStore())
        val deltaArb = Arb.long(-86_400_000L..86_400_000L).withEdgecases(0L, windowMs, windowMs + 1L, -windowMs - 1L)
        val nowMs = 1_760_000_000_000L

        checkAll(config, zoneArb, Arb.boolean(), deltaArb, Arb.enum<TransactionReviewState>(), enrichedArb) {
            zone, isNull, delta, reviewState, enriched ->
            val rec = if (isNull) null else summary(nowMs + delta, nowMs + delta, reviewState)
            val msg = CaptureProcessor.duplicateTaskMessage(rec, enriched, nowMs, zone)
            msg shouldNotStartWith "已记账"
            msg.length shouldBeLessThanOrEqual 20
        }
    }

    @Test
    fun shouldRecordCaptureHealthSuccessIffSavedWithSavedYuanPrefix() = runBugProperty(
        bugId = "BUG-ROOT-06",
        testName = "shouldRecordCaptureHealthSuccessIffSavedWithSavedYuanPrefix",
    ) { config ->
        val rec = summary(1_760_000_000_000L, 1_760_000_000_000L)
        val msgArb = Arb.choice(
            Arb.of(
                "已记账 ¥19.9",
                "已记账 ¥0.01",
                "已记账 19.9",
                "已记账",
                "金额待核对 ¥19.9",
                "该笔已记录，未重复记账",
                "疑似重复账单，未新增记账",
                "已补全商户，未重复记账",
                " 已记账 ¥19.9",
                "",
            ),
            Arb.string(0..30),
        )
        checkAll(config, msgArb) { msg ->
            val expected = msg.startsWith("已记账 ¥")
            PaymentRecognitionQueue.shouldRecordCaptureHealthSuccess(CaptureIngestResult.Saved(rec), msg) shouldBe expected
            PaymentRecognitionQueue.shouldRecordCaptureHealthSuccess(
                CaptureIngestResult.DuplicateSkipped(rec),
                msg,
            ).shouldBeFalse()
            PaymentRecognitionQueue.shouldRecordCaptureHealthSuccess(
                CaptureIngestResult.Skipped("skip"),
                msg,
            ).shouldBeFalse()
        }
    }
}

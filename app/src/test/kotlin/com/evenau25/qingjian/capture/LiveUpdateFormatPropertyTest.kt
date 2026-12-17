/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

/**
 * Property-based tests for [RecognitionLiveUpdate.formatShortCriticalText] and
 * [RecognitionLiveUpdate.truncateCriticalText].
 */
class LiveUpdateFormatPropertyTest {

    @Test
    fun formatShortCriticalTextIsBoundedToSevenCharsWithoutDoubleMinus() = runBugProperty(
        bugId = "BUG-ROOT-13B",
        testName = "formatShortCriticalTextIsBoundedToSevenCharsWithoutDoubleMinus",
    ) { config ->
        val centsArb = Arb.choice(
            SyntheticArbs.nonNegativeCents(),
            Arb.long(-1_000_000L..0L),
            Arb.long(Money.MAX_CENTS..Money.MAX_CENTS + 10_000_000L),
        ).withEdgecases(0L, 1L, 99L, 100L, 1990L, 99_999L, 100_000L, 999_999L, 12_345_678L, Money.MAX_CENTS)

        checkAll(config, SyntheticArbs.transactionKind(), centsArb) { kind, cents ->
            val summary = CapturedTxSummary(
                transactionId = 1L,
                uid = "u-1",
                type = kind,
                amountCents = cents,
                merchant = "青禾面馆",
                categoryName = "餐饮美食",
                accountName = "微信零钱",
                occurredAtMs = 1_760_000_000_000L,
                reviewState = TransactionReviewState.POSTED,
                createdAtMs = 1_760_000_000_000L,
            )
            val chip = RecognitionLiveUpdate.formatShortCriticalText(summary)
            chip.length shouldBeLessThanOrEqual RecognitionLiveUpdate.MAX_CRITICAL_TEXT_CHARS
            chip shouldNotContain "--"
        }
    }

    @Test
    fun truncateCriticalTextNeverThrowsAndRespectsMaxChars() = runBugProperty(
        bugId = "BUG-ROOT-13B",
        testName = "truncateCriticalTextNeverThrowsAndRespectsMaxChars",
    ) { config ->
        val strArb = Arb.string(0..100).withEdgecases("", "   ", "识别中", "-¥123456.78", "  +¥9.9  ", "青笺记已自动记账")
        val maxArb = Arb.int(0..20).withEdgecases(0, 1, 7, 20)
        checkAll(config, strArb, maxArb) { raw, maxChars ->
            val out = RecognitionLiveUpdate.truncateCriticalText(raw, maxChars)
            out.length shouldBeLessThanOrEqual maxChars
            if (raw.trim().length <= maxChars) {
                out shouldBe raw.trim()
            }
            val defaultOut = RecognitionLiveUpdate.truncateCriticalText(raw)
            defaultOut.length shouldBeLessThanOrEqual RecognitionLiveUpdate.MAX_CRITICAL_TEXT_CHARS
        }
    }
}

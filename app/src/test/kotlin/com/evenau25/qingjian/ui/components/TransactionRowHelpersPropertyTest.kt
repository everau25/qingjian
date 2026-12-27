/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.ui.graphics.Color
import com.evenau25.qingjian.R
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.formatFullTimestamp
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.collection
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Property & unit tests for Phase 4A UI helpers:
 * - Category-first primary title + merchant subtitle (zero title truncation from bank fallbacks).
 * - Uniform `HH:mm` / `M/d HH:mm` clock display regardless of `timeExplicit` while still omitting
 *   redundant `M月d日` inside day headers.
 * - Transfer rows never duplicate `"from → to"` across Line 2 left and right.
 * - Strict privacy-mask redaction on discount pills and strikethrough original prices.
 * - Legacy gray seed `#7B8782` / `#6C7A89` color remap while preserving custom user hexes.
 * - All 21 seeded default categories resolve to non-null illustrated WebP drawables.
 */
@OptIn(ExperimentalKotest::class)
class TransactionRowHelpersPropertyTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val sampleMs: Long = LocalDateTime.of(2026, 12, 26, 14, 35)
        .atZone(zone)
        .toInstant()
        .toEpochMilli()

    private fun sampleTx(
        type: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long = 2_334L,
        discountCents: Long = 0L,
        merchant: String = "农业银行信用卡消费",
        note: String = "",
        timeExplicit: Boolean = true,
        source: TransactionSource = TransactionSource.NOTIFICATION,
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
        refundOfId: Long? = null,
    ): Transaction = Transaction(
        id = 1L,
        uid = "tx-1",
        ledgerId = 1L,
        type = type,
        amountCents = amountCents,
        categoryId = 10L,
        accountId = 20L,
        toAccountId = if (type == TransactionKind.TRANSFER) 21L else null,
        refundOfId = refundOfId,
        merchant = merchant,
        note = note,
        occurredAtMs = sampleMs,
        timeExplicit = timeExplicit,
        source = source,
        reviewState = reviewState,
        discountCents = discountCents,
    )

    private fun sampleCategory(
        name: String = "其他",
        direction: Direction = Direction.EXPENSE,
        iconKey: String = "category_other",
        colorHex: String = "#5B8FB9",
    ): Category = Category(
        id = 10L,
        uid = "cat-10",
        name = name,
        direction = direction,
        iconKey = iconKey,
        colorHex = colorHex,
    )

    private fun sampleAccount(id: Long = 20L, name: String = "农行1375"): Account = Account(
        id = id,
        uid = "acc-$id",
        name = name,
        nameNormalized = name.lowercase(),
        accountType = AccountType.ASSET,
    )

    @Test
    fun `Q3 layout places category as primary title and merchant on subtitle`() {
        val tx = sampleTx(merchant = "农业银行信用卡消费", timeExplicit = true)
        val cat = sampleCategory(name = "其他")
        val acc = sampleAccount(name = "农行1375")

        resolveRowTitle(tx, cat) shouldBe "其他"
        resolveRowSubtitle(tx, cat, acc, null, zone, showFullDate = false) shouldBe "14:35 · 农业银行信用卡消费"
        resolveRowAccountLabel(tx, acc) shouldBe "农行1375"
        resolveRowSourceLabel(tx) shouldBe "自动"
    }

    @Test
    fun `U-4 timeExplicit false still renders uniform HHmm without redundant day-header date`() {
        val tx = sampleTx(merchant = "支付宝支出", timeExplicit = false)
        val cat = sampleCategory(name = "其他")
        val acc = sampleAccount(name = "农行1375")

        val subtitleInDayGroup = resolveRowSubtitle(tx, cat, acc, null, zone, showFullDate = false)
        subtitleInDayGroup shouldBe "14:35 · 支付宝支出"
        subtitleInDayGroup shouldNotContain "12月26日"
        subtitleInDayGroup shouldNotContain "12/26"

        val subtitleWithFullDate = resolveRowSubtitle(tx, cat, acc, null, zone, showFullDate = true)
        subtitleWithFullDate shouldBe "12/26 14:35 · 支付宝支出"

        formatFullTimestamp(tx, zone) shouldBe "2026-12-26 14:35"
    }

    @Test
    fun `U-4 uniform clock time holds across all sources and timeExplicit flags in rows and detail sheet`() = runBugProperty(
        bugId = "U-4-TIME",
        testName = "uniform_clock_time_across_sources_and_time_explicit",
    ) { config ->
        checkAll(
            config,
            Arb.enum<TransactionSource>(),
            Arb.boolean(),
            Arb.int(1..12),
            Arb.int(1..28),
            Arb.int(0..23),
            Arb.int(0..59),
        ) { source, timeExplicit, month, day, hour, minute ->
            val occurredAtMs = LocalDateTime.of(2026, month, day, hour, minute)
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
            val expectedClock = "%02d:%02d".format(hour, minute)
            val expectedShortDateTime = "$month/$day $expectedClock"
            val expectedFullDateTime = "2026-%02d-%02d %s".format(month, day, expectedClock)

            val txWithMerchant = sampleTx(
                merchant = "京东商城",
                timeExplicit = timeExplicit,
                source = source,
            ).copy(occurredAtMs = occurredAtMs)
            val cat = sampleCategory(name = "其他")
            val acc = sampleAccount(name = "农业银行信用卡(1375)")

            resolveRowTimeLabel(txWithMerchant, zone, showFullDate = false) shouldBe expectedClock
            resolveRowTimeLabel(txWithMerchant, zone, showFullDate = true) shouldBe expectedShortDateTime
            resolveRowSubtitle(txWithMerchant, cat, acc, null, zone, showFullDate = false) shouldBe "$expectedClock · 京东商城"
            resolveRowSubtitle(txWithMerchant, cat, acc, null, zone, showFullDate = true) shouldBe "$expectedShortDateTime · 京东商城"
            formatFullTimestamp(txWithMerchant, zone) shouldBe expectedFullDateTime

            // Blank merchant & note must never emit a dangling "·" separator.
            val txNoDetail = txWithMerchant.copy(merchant = "", note = "")
            val bareDaySubtitle = resolveRowSubtitle(txNoDetail, cat, acc, null, zone, showFullDate = false)
            bareDaySubtitle shouldBe expectedClock
            bareDaySubtitle shouldNotContain "·"
        }
    }

    @Test
    fun `U-4 Line 2 width allocation protects left subtitle from long account names without wasting space`() = runBugProperty(
        bugId = "U-4-LINE2",
        testName = "line2_width_allocation_protects_left_subtitle",
    ) { config ->
        // Realistic phone widths in px (e.g., 360dp/392dp at 3x density, selection mode, tiny/zero bounds).
        val availableArb = Arb.int(0..2_000).withEdgecases(0, 1, 16, 624, 726, 822, 900)
        val gapArb = Arb.int(0..48).withEdgecases(0, 24)
        val leftArb = Arb.int(0..1_500).withEdgecases(0, 108, 312, 465, 600)
        val rightArb = Arb.int(0..1_500).withEdgecases(0, 90, 315, 537, 696)

        checkAll(config, availableArb, gapArb, leftArb, rightArb) { available, gap, leftWant, rightWant ->
            val (leftAlloc, rightAlloc) = allocateTransactionLine2Widths(
                availablePx = available,
                gapPx = gap,
                leftIntrinsicPx = leftWant,
                rightIntrinsicPx = rightWant,
            )

            // Non-negative and never exceeding intrinsic request or total available width.
            leftAlloc shouldBeGreaterThanOrEqual 0
            rightAlloc shouldBeGreaterThanOrEqual 0
            leftAlloc shouldBeLessThanOrEqual leftWant
            rightAlloc shouldBeLessThanOrEqual rightWant
            leftAlloc shouldBeLessThanOrEqual available
            rightAlloc shouldBeLessThanOrEqual available

            if (leftWant > 0 && rightWant > 0) {
                val usable = (available - gap).coerceAtLeast(0)
                (leftAlloc + rightAlloc) shouldBeLessThanOrEqual usable

                if (leftWant + rightWant <= usable) {
                    // Both fit comfortably: zero unnecessary truncation on either side.
                    leftAlloc shouldBe leftWant
                    rightAlloc shouldBe rightWant
                } else {
                    // Contested: left always gets at least floor(usable * 56%) up to its demand,
                    // and any unused left budget flows back to right with zero dead gap.
                    val minLeftFloor = (usable * LINE2_MIN_LEFT_FRACTION).toInt().coerceIn(0, usable)
                    leftAlloc shouldBeGreaterThanOrEqual minOf(leftWant, minLeftFloor)
                    (leftAlloc + rightAlloc) shouldBe usable
                }
            } else if (leftWant == 0) {
                leftAlloc shouldBe 0
                rightAlloc shouldBe minOf(rightWant, available)
            } else {
                rightAlloc shouldBe 0
                leftAlloc shouldBe minOf(leftWant, available)
            }
        }

        // Regression scenarios matching the reported screenshot (3x density on ~392dp screen, col=822px, gap=24px):
        // 1) "12:00 · 支付宝支出" (312px) vs "农业银行信用卡(1375) 自动" (537px): left stays 100% intact!
        val (alipayLeft, alipayRight) = allocateTransactionLine2Widths(
            availablePx = 822,
            gapPx = 24,
            leftIntrinsicPx = 312,
            rightIntrinsicPx = 537,
        )
        alipayLeft shouldBe 312
        alipayRight shouldBe 486

        // 2) "12:03 · 农业银行信用卡消费" (465px) vs "农业银行信用卡(1375) 自动" (537px): left never crushed to "12:03..."
        val (abcLeft, abcRight) = allocateTransactionLine2Widths(
            availablePx = 822,
            gapPx = 24,
            leftIntrinsicPx = 465,
            rightIntrinsicPx = 537,
        )
        abcLeft shouldBeGreaterThanOrEqual 446
        abcRight shouldBe (798 - abcLeft)

        // 3) "11:55 · 支付宝支出" (312px) vs short "农行1375 自动" (315px): both fit with zero truncation.
        val (shortLeft, shortRight) = allocateTransactionLine2Widths(
            availablePx = 822,
            gapPx = 24,
            leftIntrinsicPx = 312,
            rightIntrinsicPx = 315,
        )
        shortLeft shouldBe 312
        shortRight shouldBe 315

        // 4) Negative / Int.MAX_VALUE edge safety (no overflow, no negative allocations).
        allocateTransactionLine2Widths(-10, 24, 100, 100) shouldBe (0 to 0)
        val (maxL, maxR) = allocateTransactionLine2Widths(800, 24, Int.MAX_VALUE, Int.MAX_VALUE)
        (maxL + maxR) shouldBe 776
        maxL shouldBeGreaterThanOrEqual (776 * LINE2_MIN_LEFT_FRACTION).toInt()
    }

    @Test
    fun `transfer row shows route once on left subtitle and never duplicates on right`() {
        val from = sampleAccount(id = 20L, name = "微信零钱")
        val to = sampleAccount(id = 21L, name = "农业银行")
        val tx = sampleTx(
            type = TransactionKind.TRANSFER,
            merchant = "",
            note = "信用卡还款",
            timeExplicit = true,
            source = TransactionSource.MANUAL,
        )

        resolveRowTitle(tx, null) shouldBe "转账"
        resolveRowSubtitle(tx, null, from, to, zone, showFullDate = false) shouldBe "14:35 · 微信零钱 → 农业银行 · 信用卡还款"
        resolveRowAccountLabel(tx, from).shouldBeNull()
        resolveRowRefundAnnotation(tx, refundedCents = 0L, isOrphanedRefund = false, privacyMask = false).shouldBeNull()
        resolveRowSourceLabel(tx).shouldBeNull()
    }

    @Test
    fun `discount pill and strikethrough original redact cleanly under privacy mask`() = runBugProperty(
        bugId = "UI-4A-PRIVACY",
        testName = "discount_pill_and_original_price_privacy_mask",
    ) { config ->
        checkAll(
            config,
            Arb.long(1L..500_000L),
            Arb.long(1L..100_000L),
        ) { amountCents, discountCents ->
            val tx = sampleTx(type = TransactionKind.EXPENSE, amountCents = amountCents, discountCents = discountCents)

            val visiblePill = resolveRowDiscountPillText(tx, privacyMask = false).shouldNotBeNull()
            visiblePill shouldContain "惠 ¥"
            val visibleOriginal = resolveRowOriginalPriceText(tx, privacyMask = false).shouldNotBeNull()
            visibleOriginal shouldContain "¥"

            val maskedPill = resolveRowDiscountPillText(tx, privacyMask = true).shouldNotBeNull()
            maskedPill shouldBe "已优惠"
            maskedPill.any(Char::isDigit).shouldBeFalse()
            maskedPill shouldNotContain "¥"
            resolveRowOriginalPriceText(tx, privacyMask = true).shouldBeNull()
        }
    }

    @Test
    fun `resolveBadgeColors remaps legacy gray defaults and preserves custom user hex`() {
        val legacyOtherExpense = resolveBadgeColors("#7B8782", "category_other", isIncome = false, isDark = false)
        legacyOtherExpense.accent shouldBe Color(0xFF5B8FB9)

        val legacyOtherIncome = resolveBadgeColors("#7B8782", "category_other", isIncome = true, isDark = false)
        legacyOtherIncome.accent shouldBe Color(0xFF3B9A8C)

        val legacyHousing = resolveBadgeColors("#6C7A89", "category_housing", isIncome = false, isDark = false)
        legacyHousing.accent shouldBe Color(0xFF5C7CFA)

        // Custom user hex on category_other or any other category is preserved verbatim.
        val customUser = resolveBadgeColors("#E85D75", "category_other", isIncome = false, isDark = false)
        customUser.accent shouldBe Color(0xFFE85D75)

        // Dark mode lifts foreground luminance above raw accent.
        val darkBadge = resolveBadgeColors("#5B8FB9", "category_other", isIncome = false, isDark = true)
        darkBadge.foreground shouldNotBe darkBadge.accent
        (darkBadge.foreground.red > darkBadge.accent.red).shouldBeTrue()
    }

    @Test
    fun `all 21 seeded default categories map to non-null illustrated WebP drawables`() = runBugProperty(
        bugId = "UI-4A-ARTWORK",
        testName = "all_21_seeded_categories_resolve_to_webp_drawables",
    ) { config ->
        val expectedMappings: List<Triple<String, Boolean, Int>> = listOf(
            // 13 Expense categories
            Triple("category_dining", false, R.drawable.ic_art_cat_food),
            Triple("category_transport", false, R.drawable.ic_art_cat_transport),
            Triple("category_shopping", false, R.drawable.ic_art_cat_shopping),
            Triple("category_household", false, R.drawable.ic_art_cat_daily),
            Triple("category_medical", false, R.drawable.ic_art_cat_medical),
            Triple("category_housing", false, R.drawable.ic_art_cat_housing),
            Triple("category_telecom", false, R.drawable.ic_art_cat_telecom),
            Triple("category_leisure", false, R.drawable.ic_art_cat_entertainment),
            Triple("category_education", false, R.drawable.ic_art_cat_study),
            Triple("category_social", false, R.drawable.ic_art_cat_social),
            Triple("category_beauty", false, R.drawable.ic_art_cat_clothing),
            Triple("category_fitness", false, R.drawable.ic_art_cat_sports),
            Triple("category_other", false, R.drawable.ic_art_cat_other_expense),
            // 8 Income categories
            Triple("category_salary", true, R.drawable.ic_art_cat_salary),
            Triple("category_bonus", true, R.drawable.ic_art_cat_bonus),
            Triple("category_invest", true, R.drawable.ic_art_cat_investment),
            Triple("category_parttime", true, R.drawable.ic_art_cat_parttime),
            Triple("category_transfer_in", true, R.drawable.ic_art_cat_transfer),
            Triple("category_redpacket", true, R.drawable.ic_art_cat_redpacket),
            Triple("category_secondhand", true, R.drawable.ic_art_cat_idle),
            Triple("category_other", true, R.drawable.ic_art_cat_other_income),
        )

        expectedMappings.size shouldBe 21
        checkAll(config.copy(iterations = expectedMappings.size), Exhaustive.collection(expectedMappings)) { (key, isIncome, expectedRes) ->
            resolveCategoryArtworkRes(key, isIncome = isIncome) shouldBe expectedRes
        }

        // Unknown custom keys fall back cleanly to null (vector fallback).
        resolveCategoryArtworkRes("custom_pet_food", isIncome = false).shouldBeNull()
        shouldShowReviewPill(sampleTx(reviewState = TransactionReviewState.REVIEW)).shouldBeTrue()
        shouldShowReviewPill(sampleTx(reviewState = TransactionReviewState.POSTED)).shouldBeFalse()
    }
}

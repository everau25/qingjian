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
import com.evenau25.qingjian.ui.state.PRIVACY_MASK_TEXT
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File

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

    @Test
    fun `REG-12 privacy mask redacts saved title critical chip and embedded subtitle amounts without mutating summary`() =
        runBugProperty(
            bugId = "REG-12",
            testName = "live_update_saved_privacy_mask_invariants",
        ) { config ->
            val centsArb = SyntheticArbs.nonNegativeCents().withEdgecases(
                0L, 1L, 99L, 100L, 2_850L, 123_456L, 12_345_678L, Money.MAX_CENTS,
            )
            val merchantArb = Arb.element(
                "青禾面馆",
                "瑞幸咖啡",
                "满100元减10元券",
                "转账¥88.50备注",
                "",
            )
            val accountArb = Arb.element("微信零钱", "支付宝", "招商银行", "")

            checkAll(
                config,
                SyntheticArbs.transactionKind(),
                Arb.enum<TransactionReviewState>(),
                centsArb,
                merchantArb,
                accountArb,
                Arb.boolean(),
            ) { kind, reviewState, cents, merchant, accountName, privacyMask ->
                val summary = CapturedTxSummary(
                    transactionId = 42L,
                    uid = "u-42",
                    type = kind,
                    amountCents = cents,
                    merchant = merchant,
                    categoryName = "餐饮美食",
                    accountName = accountName,
                    occurredAtMs = 1_760_000_000_000L,
                    reviewState = reviewState,
                    createdAtMs = 1_760_000_000_000L,
                )
                val title = RecognitionLiveUpdate.formatSavedTitle(summary, privacyMask)
                val chip = RecognitionLiveUpdate.formatShortCriticalText(summary, privacyMask)
                val subtitle = RecognitionLiveUpdate.formatSavedSubtitle(summary, privacyMask)
                val displayMoney = Money.display(cents)

                // Summary data itself is never altered.
                summary.amountCents shouldBe cents
                chip.length shouldBeLessThanOrEqual RecognitionLiveUpdate.MAX_CRITICAL_TEXT_CHARS
                chip shouldNotContain "--"

                if (privacyMask) {
                    val expectedPrefix = if (reviewState == TransactionReviewState.REVIEW) "待核对" else "已记账"
                    title shouldBe "$expectedPrefix $PRIVACY_MASK_TEXT"
                    title.none(Char::isDigit).shouldBeTrue()
                    title shouldNotContain "¥"
                    title shouldNotContain "￥"
                    title shouldNotContain displayMoney

                    chip shouldBe PRIVACY_MASK_TEXT
                    chip.none(Char::isDigit).shouldBeTrue()
                    chip shouldNotContain "¥"

                    subtitle shouldNotContain "¥"
                    subtitle shouldNotContain "￥"
                    subtitle shouldNotContain "100元"
                    subtitle shouldNotContain "88.50"
                } else {
                    val expectedPrefix = if (reviewState == TransactionReviewState.REVIEW) "待核对" else "已记账"
                    title shouldBe "$expectedPrefix ¥$displayMoney"
                    chip shouldBe RecognitionLiveUpdate.formatShortCriticalText(summary)
                    val expectedSub = buildString {
                        append(merchant.ifBlank { "餐饮美食" })
                        if (accountName.isNotBlank()) {
                            append(" · ")
                            append(accountName)
                        }
                    }
                    subtitle shouldBe expectedSub
                }
            }
        }

    @Test
    fun `REG-12 privacy mask redacts preview and notice monetary amounts while preserving non-monetary notices`() =
        runBugProperty(
            bugId = "REG-12",
            testName = "live_update_preview_and_notice_privacy_mask",
        ) { config ->
            // Preview title & chip checks
            RecognitionLiveUpdate.formatPreviewTitle(privacyMask = true).let { maskedTitle ->
                maskedTitle shouldBe "演示 · 已记账 $PRIVACY_MASK_TEXT"
                maskedTitle.none(Char::isDigit).shouldBeTrue()
                maskedTitle shouldNotContain "¥"
            }
            RecognitionLiveUpdate.formatPreviewTitle(privacyMask = false) shouldBe "演示 · 已记账 ¥28.5"
            RecognitionLiveUpdate.formatPreviewCriticalText(privacyMask = true).let { maskedChip ->
                maskedChip shouldBe PRIVACY_MASK_TEXT
                maskedChip.length shouldBeLessThanOrEqual RecognitionLiveUpdate.MAX_CRITICAL_TEXT_CHARS
                maskedChip.none(Char::isDigit).shouldBeTrue()
            }
            RecognitionLiveUpdate.formatPreviewCriticalText(privacyMask = false) shouldBe "-¥28.5"

            // Notice & loading text redaction checks
            val centsArb = Arb.long(1L..99_999_999L).withEdgecases(1L, 100L, 2_850L, 123_456L)
            val nonMonetaryArb = Arb.element(
                "正在识别账单",
                "正在识别…",
                "已忽略，未记账",
                "疑似重复账单，未新增记账",
                "该笔已记录，未重复记账",
                "已合并为账户互转",
                "已撤销该笔账单",
                "支付验证页，暂不记账",
            )
            checkAll(config, centsArb, nonMonetaryArb, Arb.boolean()) { cents, nonMonetary, privacyMask ->
                val amountStr = Money.display(cents)
                val moneyNotice = "金额超限：最多 ¥$amountStr（约 ${amountStr}元）"
                val formattedMoney = RecognitionLiveUpdate.formatNoticeText(moneyNotice, privacyMask)
                val formattedPlain = RecognitionLiveUpdate.formatNoticeText(nonMonetary, privacyMask)

                formattedPlain shouldBe nonMonetary
                if (privacyMask) {
                    formattedMoney shouldContain PRIVACY_MASK_TEXT
                    formattedMoney shouldNotContain "¥"
                    formattedMoney shouldNotContain amountStr
                    RecognitionLiveUpdate.formatNoticeText(formattedMoney, privacyMask = true) shouldBe formattedMoney
                } else {
                    formattedMoney shouldBe moneyNotice
                }
            }
        }

    @Test
    fun `REG-12 QingJianApp and OverlayFeedbackController wire privacyMaskProvider into all RecognitionLiveUpdate calls`() {
        val projectRoot = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").isFile }
            ?: error("Could not locate project root from ${System.getProperty("user.dir")}")

        val appSrc = File(projectRoot, "app/src/main/java/com/evenau25/qingjian/QingJianApp.kt").readText()
        appSrc shouldContain "RecognitionLiveUpdate(this, privacyMaskProvider = { preferencesRepository.current.privacyMaskEnabled })"

        val overlaySrc = File(
            projectRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/overlay/OverlayFeedbackController.kt",
        ).readText()
        overlaySrc shouldContain "liveUpdate.showLoading(message, privacyMask = privacyMaskProvider())"
        overlaySrc shouldContain "liveUpdate.showSaved(saved.summary, privacyMask = privacyMaskProvider())"
        overlaySrc shouldContain "liveUpdate.showNotice(message, privacyMask = privacyMaskProvider())"
        overlaySrc shouldContain "liveUpdate.showPreview(privacyMask = privacyMaskProvider())"
    }

    @Test
    fun `PHASE2-LIVE-01 saved subtitle shows discount pill on expense and fully redacts under privacyMask`() =
        runBugProperty(
            bugId = "PHASE2-LIVE-01",
            testName = "live_update_discount_subtitle_and_privacy_mask",
        ) { config ->
            val centsArb = Arb.long(1L..99_999L).withEdgecases(1L, 26L, 106L, 500L, 1234L)
            checkAll(config, SyntheticArbs.transactionKind(), centsArb, centsArb, Arb.boolean()) { kind, amountCents, discountCents, privacyMask ->
                val summary = CapturedTxSummary(
                    transactionId = 99L,
                    uid = "u-99",
                    type = kind,
                    amountCents = amountCents,
                    merchant = "瑞幸咖啡",
                    categoryName = "餐饮美食",
                    accountName = "招商信用卡",
                    occurredAtMs = 1_760_000_000_000L,
                    reviewState = TransactionReviewState.POSTED,
                    createdAtMs = 1_760_000_000_000L,
                    discountCents = discountCents,
                )
                val subtitle = RecognitionLiveUpdate.formatSavedSubtitle(summary, privacyMask)
                val title = RecognitionLiveUpdate.formatSavedTitle(summary, privacyMask)
                val chip = RecognitionLiveUpdate.formatShortCriticalText(summary, privacyMask)

                chip.length shouldBeLessThanOrEqual RecognitionLiveUpdate.MAX_CRITICAL_TEXT_CHARS
                if (privacyMask) {
                    subtitle shouldNotContain "¥"
                    subtitle shouldNotContain "￥"
                    subtitle.none(Char::isDigit).shouldBeTrue()
                    if (kind == com.evenau25.qingjian.core.bookkeeping.TransactionKind.EXPENSE) {
                        subtitle shouldBe "瑞幸咖啡 · 招商信用卡 · 惠$PRIVACY_MASK_TEXT"
                    } else {
                        subtitle shouldBe "瑞幸咖啡 · 招商信用卡"
                    }
                    title shouldNotContain "¥"
                    chip shouldBe PRIVACY_MASK_TEXT
                } else {
                    if (kind == com.evenau25.qingjian.core.bookkeeping.TransactionKind.EXPENSE) {
                        subtitle shouldBe "瑞幸咖啡 · 招商信用卡 · 惠¥${Money.display(discountCents)}"
                    } else {
                        subtitle shouldBe "瑞幸咖啡 · 招商信用卡"
                    }
                    title shouldBe "已记账 ¥${Money.display(amountCents)}"
                }
            }
        }
}

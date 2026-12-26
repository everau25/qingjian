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
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

class AmountExtractionPropertyTest {
    private val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

    @Test
    fun `BUG-CORE-11 promo fee and balance clutter never hijack actual paid amount and removing paid yields null`() = runBugProperty(
        bugId = "BUG-CORE-11",
        testName = "clutter_immunity_and_paid_removal_null",
    ) { config ->
        val clutterLabels = Arb.of(
            "已优惠", "立减", "满减", "红包抵扣", "配送费", "打包费", "餐盒费",
            "商品总价", "零钱余额", "卡内余额", "账户余额", "手续费", "服务费", "原价", "预计省",
        )

        checkAll(
            config,
            SyntheticArbs.realisticBillCents().withEdgecases(1L, 689L, 1990L),
            Arb.list(clutterLabels, 1..6),
            Arb.list(SyntheticArbs.realisticBillCents(), 6..6),
            SyntheticArbs.syntheticNumericTxId(),
        ) { paidCents, labels, clutterAmounts, orderId ->
            val clutterLines = labels.mapIndexed { idx, label ->
                val y = 520 + idx * 70
                SyntheticArbs.ocrLine("$label ¥${Money.format(clutterAmounts[idx])}", 120, y, 520, 42)
            } + SyntheticArbs.ocrLine("订单号 $orderId", 120, 1020, 620, 40)

            val paidLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 52),
                SyntheticArbs.ocrLine("青禾茶舍1号", 320, 310, 320, 44),
                SyntheticArbs.ocrLine("实付款 ¥${Money.format(paidCents)}", 260, 400, 440, 64),
            ) + clutterLines

            val parsed = LocalOcrBillParser.parse(
                lines = paidLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            parsed.shouldNotBeNull()
            parsed.amountCents shouldBe paidCents
            parsed.reliable.shouldBeTrue()

            // Removing the paid amount line must NEVER fabricate an amount from clutter!
            val withoutPaid = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 52),
                SyntheticArbs.ocrLine("青禾茶舍1号", 320, 310, 320, 44),
            ) + clutterLines
            val parsedNoPaid = LocalOcrBillParser.parse(
                lines = withoutPaid,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            if (parsedNoPaid != null) {
                parsedNoPaid.amountCents.shouldBeNull()
                parsedNoPaid.reliable.shouldBeFalse()
            }
        }
    }

    @Test
    fun `BUG-CORE-11 zero-paid order never falls back to order amount and conflicting totals are never reliable`() = runBugProperty(
        bugId = "BUG-CORE-11",
        testName = "zero_paid_and_conflicting_totals_rejected",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
        ) { p1, rawP2 ->
            val p2 = if (rawP2 == p1) p1 + 100L else rawP2

            // Zero paid + non-zero 订单金额 -> detector returns null, parser never reliable
            val zeroPage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 40,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf("支付成功", "实付款 ¥0.00", "订单金额 ¥${Money.format(p1)}", "完成"),
            )
            PaymentPageDetector.detect(zeroPage).shouldBeNull()

            val zeroLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 50),
                SyntheticArbs.ocrLine("实付款 ¥0.00", 260, 340, 400, 64),
                SyntheticArbs.ocrLine("订单金额 ¥${Money.format(p1)}", 260, 460, 420, 44),
            )
            val zeroParsed = LocalOcrBillParser.parse(
                lines = zeroLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            if (zeroParsed != null) {
                zeroParsed.reliable.shouldBeFalse()
            }

            // Two conflicting prominent header amounts -> NEVER reliable.
            val conflictingHeaders = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 200, 260, 50),
                SyntheticArbs.ocrLine("¥${Money.format(p1)}", 320, 320, 320, 80),
                SyntheticArbs.ocrLine("¥${Money.format(p2)}", 320, 440, 320, 80),
            )
            val conflict1 = LocalOcrBillParser.parse(
                lines = conflictingHeaders,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            if (conflict1 != null) {
                conflict1.reliable.shouldBeFalse()
                conflict1.amountCents.shouldBeNull()
            }

            // Header vs labeled total conflict -> NEVER reliable.
            val headerVsLabeled = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 200, 260, 50),
                SyntheticArbs.ocrLine("¥${Money.format(p1)}", 320, 320, 320, 80),
                SyntheticArbs.ocrLine("实付款 ¥${Money.format(p2)}", 260, 520, 420, 44),
            )
            val conflict2 = LocalOcrBillParser.parse(
                lines = headerVsLabeled,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            if (conflict2 != null) {
                conflict2.reliable.shouldBeFalse()
                conflict2.amountCents.shouldBeNull()
            }
        }
    }

    @Test
    fun `BUG-CORE-11 shipping help glyph O after decimal parses cleanly while letter inside digits never parses reliably`() = runBugProperty(
        bugId = "BUG-CORE-11",
        testName = "shipping_help_glyph_vs_digit_letter_corruption",
    ) { config ->
        val helpGlyphArb = Arb.element("O", "Ｏ", "o")
        val parenStyleArb = Arb.element("(免运费)", "（免运费）")

        checkAll(
            config,
            SyntheticArbs.realisticBillCents().withEdgecases(689L, 1990L, 100L),
            helpGlyphArb,
            parenStyleArb,
        ) { cents, glyph, paren ->
            val fmt = Money.format(cents)
            val lines = listOf(
                SyntheticArbs.ocrLine("青禾烘焙坊1号", 120, 220, 320, 44),
                SyntheticArbs.ocrLine("实付款 ¥$fmt $glyph $paren", 120, 360, 620, 48),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = null,
                expenseOnly = false,
                origin = "shake:${PaymentApps.TAOBAO}",
                automatic = false,
            )
            parsed.shouldNotBeNull()
            parsed.amountCents shouldBe cents
            parsed.reliable.shouldBeTrue()
        }

        // Letter inside digits MUST NEVER be guessed as digit 0.
        val corruptedDigitSamples = Arb.of("¥6.8O", "¥6.O9", "¥6.89O", "¥1O.00", "¥6.8o")
        checkAll(config, corruptedDigitSamples) { bad ->
            val lines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 48),
                SyntheticArbs.ocrLine("实付款 $bad", 240, 360, 420, 52),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            if (parsed != null) {
                parsed.reliable.shouldBeFalse()
            }
        }
    }

    @Test
    fun `P0-4 promo ad filtering actual-over-gross tiering and merchant QR expense-vs-income direction`() = runBugProperty(
        bugId = "P0-4",
        testName = "ocr_promo_ssot_actual_tiering_and_qr_direction",
    ) { config ->
        val promoHeadlineArb = Arb.of(
            "免费领无门槛现金券",
            "全额返无门槛券",
            "拼单返现奖励",
            "下单返无门槛现金券",
        )
        val grossLabelArb = Arb.of("付款金额", "交易金额", "支付金额")
        val actualLabelArb = Arb.of("实付金额", "实付款", "实际支付")
        val qrMerchantTagArb = Arb.of("商家收款", "收钱码", "李记早餐铺(收钱码)")

        checkAll(
            config,
            SyntheticArbs.realisticBillCents().withEdgecases(2_990L, 1_200L),
            promoHeadlineArb,
            grossLabelArb,
            actualLabelArb,
            qrMerchantTagArb,
        ) { paidCents, promoHeadline, grossLabel, actualLabel, qrMerchantTag ->
            val adCents = paidCents + 2_010L
            val grossCents = paidCents + 700L

            // 1a. PDD payment success + promo ad line -> extracts exact paidCents (e.g. 2990) in both detector & parser.
            val pddPopupTexts = listOf(
                "支付成功",
                "¥${Money.format(paidCents)}",
                "免费领 ¥${Money.format(adCents)} 无门槛现金券",
                "完成",
            )
            val pddDiag = PaymentPageDetector.diagnose(
                PaymentPage(
                    packageName = PaymentApps.PINDUODUO,
                    windowId = 81,
                    activity = "com.xunmeng.pinduoduo.activity.NewPageMaskActivity",
                    texts = pddPopupTexts,
                ),
            )
            pddDiag.reason shouldBe "matched_expense"
            pddDiag.match.shouldNotBeNull().amountCents shouldBe paidCents

            val pddInlineLines = listOf(
                SyntheticArbs.ocrLine("支付成功 ¥${Money.format(paidCents)}", 240, 260, 560, 64),
                SyntheticArbs.ocrLine("免费领 ¥${Money.format(adCents)} 无门槛现金券", 180, 720, 720, 56),
                SyntheticArbs.ocrLine("完成", 440, 1880, 200, 60),
            )
            val pddInlineParsed = LocalOcrBillParser.parse(
                lines = pddInlineLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.PINDUODUO}",
            )
            pddInlineParsed.shouldNotBeNull()
            pddInlineParsed.amountCents shouldBe paidCents
            pddInlineParsed.direction shouldBe Direction.EXPENSE
            pddInlineParsed.reliable.shouldBeTrue()

            // 1b. PDD split-box popup where ad coupon amount is rendered in a larger font below promo headline -> still paidCents!
            val pddSplitLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 52),
                SyntheticArbs.ocrLine("¥${Money.format(paidCents)}", 340, 300, 320, 72),
                SyntheticArbs.ocrLine(promoHeadline, 240, 760, 560, 44),
                SyntheticArbs.ocrLine("¥${Money.format(adCents)}", 320, 820, 400, 96),
                SyntheticArbs.ocrLine("完成", 440, 1880, 200, 60),
            )
            val pddSplitParsed = LocalOcrBillParser.parse(
                lines = pddSplitLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.PINDUODUO}",
            )
            pddSplitParsed.shouldNotBeNull()
            pddSplitParsed.amountCents shouldBe paidCents
            pddSplitParsed.reliable.shouldBeTrue()

            // 2a. Receipt with BOTH gross label (付款金额 35.00) and actual label (实付金额 28.00) -> actual wins, no amounts_count:2!
            val tieredPage = PaymentPage(
                packageName = PaymentApps.WECHAT,
                windowId = 82,
                activity = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT,
                texts = listOf(
                    "支付成功",
                    "星巴克咖啡",
                    "$grossLabel ${Money.format(grossCents)}",
                    "$actualLabel ${Money.format(paidCents)}",
                    "完成",
                ),
            )
            val tieredDiag = PaymentPageDetector.diagnose(tieredPage)
            tieredDiag.reason shouldBe "matched_expense"
            tieredDiag.match.shouldNotBeNull().amountCents shouldBe paidCents

            val tieredLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 52),
                SyntheticArbs.ocrLine("星巴克咖啡", 340, 310, 300, 44),
                SyntheticArbs.ocrLine("$grossLabel ${Money.format(grossCents)}", 160, 460, 680, 44),
                SyntheticArbs.ocrLine("$actualLabel ${Money.format(paidCents)}", 160, 540, 680, 44),
                SyntheticArbs.ocrLine("完成", 440, 1880, 200, 60),
            )
            val tieredParsed = LocalOcrBillParser.parse(
                lines = tieredLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            tieredParsed.shouldNotBeNull()
            tieredParsed.amountCents shouldBe paidCents
            tieredParsed.reliable.shouldBeTrue()

            // 2b. Receipt with ONLY gross label (付款金额) and no 实付 line still falls back cleanly.
            val fallbackOnlyLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 52),
                SyntheticArbs.ocrLine("星巴克咖啡", 340, 310, 300, 44),
                SyntheticArbs.ocrLine("$grossLabel ${Money.format(grossCents)}", 160, 460, 680, 44),
                SyntheticArbs.ocrLine("完成", 440, 1880, 200, 60),
            )
            val fallbackParsed = LocalOcrBillParser.parse(
                lines = fallbackOnlyLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            fallbackParsed.shouldNotBeNull()
            fallbackParsed.amountCents shouldBe grossCents
            fallbackParsed.reliable.shouldBeTrue()

            // 3a. Customer scanning 商家收款/收钱码 showing 支付成功 ¥12.00 -> EXPENSE (never INCOME or dropped!).
            val customerQrLines = listOf(
                SyntheticArbs.ocrLine("支付成功", 360, 220, 260, 52),
                SyntheticArbs.ocrLine(qrMerchantTag, 320, 320, 360, 44),
                SyntheticArbs.ocrLine("¥${Money.format(paidCents)}", 340, 420, 340, 84),
                SyntheticArbs.ocrLine("完成", 440, 1880, 200, 60),
            )
            val customerQrBoth = LocalOcrBillParser.parse(
                lines = customerQrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = false,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            customerQrBoth.shouldNotBeNull()
            customerQrBoth.direction shouldBe Direction.EXPENSE
            customerQrBoth.amountCents shouldBe paidCents
            customerQrBoth.reliable.shouldBeTrue()

            val customerQrAuto = LocalOcrBillParser.parse(
                lines = customerQrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            customerQrAuto.shouldNotBeNull()
            customerQrAuto.direction shouldBe Direction.EXPENSE
            customerQrAuto.amountCents shouldBe paidCents

            // 3b. Merchant receiving on own 收钱码 ("收钱码收款到账 ¥12.00" + "已存入零钱") -> STILL INCOME!
            val merchantQrLines = listOf(
                SyntheticArbs.ocrLine("收钱码收款到账 ¥${Money.format(paidCents)}", 200, 360, 660, 64),
                SyntheticArbs.ocrLine("已存入零钱", 380, 460, 240, 42),
            )
            val merchantQrParsed = LocalOcrBillParser.parse(
                lines = merchantQrLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = false,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            merchantQrParsed.shouldNotBeNull()
            merchantQrParsed.direction shouldBe Direction.INCOME
            merchantQrParsed.amountCents shouldBe paidCents
            merchantQrParsed.reliable.shouldBeTrue()
        }
    }
}

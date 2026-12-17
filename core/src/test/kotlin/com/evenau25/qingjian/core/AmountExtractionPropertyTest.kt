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
}

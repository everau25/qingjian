/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test
import java.text.Normalizer
import java.time.Instant
import kotlin.math.roundToInt

class MerchantGeometryPropertyTest {
    private val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

    @Test
    fun `BUG-CORE-12 merchant and bill parsing is invariant under scale offset and line permutation`() = runBugProperty(
        bugId = "BUG-CORE-12",
        testName = "scale_offset_permutation_invariance",
    ) { config ->
        val scaleArb = Arb.double(0.5..2.5).withEdgecases(0.5, 0.6, 1.0, 1.5, 2.0, 2.5)
        val dyArb = Arb.int(-300..300).withEdgecases(-300, -100, 0, 120, 300)

        checkAll(
            config,
            SyntheticArbs.syntheticMerchant(),
            SyntheticArbs.realisticBillCents(),
            scaleArb,
            dyArb,
            Arb.int(),
        ) { merchant, cents, scale, dy, permSeed ->
            val baseW = 1080
            val baseH = 2400
            val baseLines = listOf(
                LocalOcrLine("支付成功", left = 400, top = 460, right = 680, bottom = 520),
                LocalOcrLine(merchant, left = 360, top = 620, right = 720, bottom = 680),
                LocalOcrLine("¥${Money.format(cents)}", left = 340, top = 740, right = 740, bottom = 840),
                LocalOcrLine("完成", left = 440, top = 1600, right = 640, bottom = 1660),
            )
            val baseline = LocalOcrBillParser.parse(
                lines = baseLines,
                width = baseW,
                height = baseH,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            baseline.shouldNotBeNull()
            baseline.merchant shouldBe merchant
            baseline.amountCents shouldBe cents
            baseline.reliable.shouldBeTrue()

            val transformed = baseLines.map { line ->
                LocalOcrLine(
                    text = line.text,
                    left = (line.left * scale).roundToInt(),
                    top = ((line.top + dy) * scale).roundToInt(),
                    right = (line.right * scale).roundToInt(),
                    bottom = ((line.bottom + dy) * scale).roundToInt(),
                )
            }.shuffled(kotlin.random.Random(permSeed))

            val actual = LocalOcrBillParser.parse(
                lines = transformed,
                width = (baseW * scale).roundToInt(),
                height = (baseH * scale).roundToInt(),
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.WECHAT}",
            )
            actual.shouldNotBeNull()
            actual.merchant shouldBe baseline.merchant
            actual.amountCents shouldBe baseline.amountCents
            actual.direction shouldBe baseline.direction
            actual.category shouldBe baseline.category
            actual.reliable shouldBe baseline.reliable
        }
    }

    @Test
    fun `BUG-CORE-12 social proof review stats labels and bank chrome never hijack merchant`() = runBugProperty(
        bugId = "BUG-CORE-12",
        testName = "noise_and_label_rejection",
    ) { config ->
        val noiseArb = Arb.of(
            "等2000+人喜欢",
            "88VIP好评率99%",
            "客服3秒回复",
            "已售10万+人收藏",
            "收款方全称",
            "商户全称",
            "全称",
            "名称",
            "附近门店>",
            "商家小程序>",
            "零钱",
            "余额",
            "银行卡",
            "招牌酸菜鱼 ×1",
        )
        checkAll(config, noiseArb, SyntheticArbs.realisticBillCents()) { noise, cents ->
            val lines = listOf(
                LocalOcrLine("支付成功", left = 400, top = 220, right = 680, bottom = 276),
                LocalOcrLine(noise, left = 340, top = 360, right = 740, bottom = 416),
                LocalOcrLine("¥${Money.format(cents)}", left = 360, top = 460, right = 720, bottom = 560),
            )
            val parsed = LocalOcrBillParser.parse(
                lines = lines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            parsed.shouldNotBeNull()
            if (noise != "招牌酸菜鱼 ×1") {
                parsed.merchant shouldNotBe noise
            } else {
                // Dish row with ×1 on a Taobao Flash Buy screen must not be picked as flash store.
                val flashLines = listOf(
                    LocalOcrLine("等待骑士接单>", left = 100, top = 200, right = 500, bottom = 260),
                    LocalOcrLine("淘宝闪购", left = 100, top = 340, right = 260, bottom = 384),
                    LocalOcrLine(noise, left = 280, top = 340, right = 640, bottom = 384),
                    LocalOcrLine("小计 ¥${Money.format(cents)}", left = 600, top = 520, right = 940, bottom = 576),
                )
                val flashParsed = LocalOcrBillParser.parse(
                    lines = flashLines,
                    width = 1080,
                    height = 2400,
                    capturedAt = nowMs,
                    livePaymentAt = nowMs,
                    expenseOnly = true,
                    origin = "payment_auto:${PaymentApps.TAOBAO}",
                )
                flashParsed.shouldNotBeNull()
                flashParsed.merchant shouldNotBe noise
            }
        }
    }

    @Test
    fun `BUG-CORE-12 single-box and 3-box split Taobao Flash store headers produce identical merchant`() = runBugProperty(
        bugId = "BUG-CORE-12",
        testName = "three_box_split_flash_store_equivalence",
    ) { config ->
        checkAll(
            config,
            SyntheticArbs.syntheticBranchStore(),
            SyntheticArbs.realisticBillCents(),
            Arb.int(),
        ) { storeName, cents, permSeed ->
            val singleBoxLines = listOf(
                LocalOcrLine("等待商家接单>", left = 80, top = 180, right = 480, bottom = 240),
                LocalOcrLine("淘宝闪购·爆品团 $storeName>", left = 80, top = 360, right = 880, bottom = 412),
                LocalOcrLine("实付 ¥${Money.format(cents)}", left = 620, top = 620, right = 960, bottom = 680),
            )
            val splitBoxLines = listOf(
                LocalOcrLine("等待商家接单>", left = 80, top = 180, right = 480, bottom = 240),
                LocalOcrLine("淘宝闪购", left = 80, top = 360, right = 240, bottom = 412),
                LocalOcrLine("爆品团", left = 250, top = 360, right = 380, bottom = 412),
                LocalOcrLine("$storeName>", left = 390, top = 360, right = 880, bottom = 412),
                LocalOcrLine("实付 ¥${Money.format(cents)}", left = 620, top = 620, right = 960, bottom = 680),
            ).shuffled(kotlin.random.Random(permSeed))

            val singleParsed = LocalOcrBillParser.parse(
                lines = singleBoxLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            val splitParsed = LocalOcrBillParser.parse(
                lines = splitBoxLines,
                width = 1080,
                height = 2400,
                capturedAt = nowMs,
                livePaymentAt = nowMs,
                expenseOnly = true,
                origin = "payment_auto:${PaymentApps.TAOBAO}",
            )
            singleParsed.shouldNotBeNull()
            splitParsed.shouldNotBeNull()
            val expectedMerchant = Normalizer.normalize(storeName, Normalizer.Form.NFKC)
            singleParsed.merchant shouldBe expectedMerchant
            splitParsed.merchant shouldBe singleParsed.merchant
        }
    }
}

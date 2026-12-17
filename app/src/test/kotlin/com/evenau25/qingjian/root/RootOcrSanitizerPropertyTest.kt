/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Test

/**
 * Property-based tests for [RootOcrLineSanitizer] covering `BUG-ROOT-07`.
 */
class RootOcrSanitizerPropertyTest {

    private val widthArb = Arb.int(720..1440).withEdgecases(720, 1080, 1216, 1264, 1440)
    private val heightArb = Arb.int(1280..3200).withEdgecases(1280, 2340, 2640, 2780, 3200)

    @Test
    fun topStatusAndBottomNavBandBoxesAreStripped() = runBugProperty(
        bugId = "BUG-ROOT-07",
        testName = "topStatusAndBottomNavBandBoxesAreStripped",
    ) { config ->
        val statusNoiseArb = Arb.element("1.45", "KB/s", "99%", "12:34", "5G", "¥0.01")
        val navNoiseArb = Arb.element("88.88", "HOME", "00:01", "100")
        checkAll(config, widthArb, heightArb, statusNoiseArb, navNoiseArb) { w, h, statusText, navText ->
            val topCutoff = floor(h * RootOcrLineSanitizer.TOP_STATUS_BAR_RATIO).toInt()
            val bottomCutoff = ceil(h * RootOcrLineSanitizer.BOTTOM_NAV_BAR_RATIO).toInt()
                .coerceAtMost(h - 2)
            val topBox = LocalOcrLine(text = statusText, left = 20, top = 0, right = 180, bottom = topCutoff)
            val bottomBox = LocalOcrLine(text = navText, left = w / 3, top = bottomCutoff, right = w / 2, bottom = h)
            val midTop = (h * 0.4).toInt()
            val validLine = LocalOcrLine(text = "青禾面馆", left = 100, top = midTop, right = 400, bottom = midTop + 50)

            val out = RootOcrLineSanitizer.prepareForDetector(
                lines = listOf(topBox, validLine, bottomBox),
                imageWidth = w,
                imageHeight = h,
            )
            out shouldNotContain statusText
            out shouldNotContain navText
            out shouldContain "青禾面馆"
        }
    }

    @Test
    fun promotionalCopyNeverSplitsIntoBareSuccessStatus() = runBugProperty(
        bugId = "BUG-ROOT-07",
        testName = "promotionalCopyNeverSplitsIntoBareSuccessStatus",
    ) { config ->
        val yuanArb = Arb.int(1..999).withEdgecases(1, 5, 10, 50, 99)
        val promoArb = Arb.element(
            "下单成功立减",
            "支付成功后发货",
            "支付成功享立减",
            "下单成功返现",
            "付款成功后抽奖",
            "购买成功赠券",
        )
        val leadingArb = Arb.element("", "✓", "✅ ", "● ")
        checkAll(config, widthArb, heightArb, promoArb, yuanArb, leadingArb) { w, h, prefix, n, deco ->
            val text = if (prefix.endsWith("发货") || prefix.endsWith("抽奖") || prefix.endsWith("赠券")) {
                "$deco$prefix"
            } else {
                "$deco${prefix}${n}元"
            }
            val midTop = h / 3
            val line = LocalOcrLine(text = text, left = 80, top = midTop, right = w - 80, bottom = midTop + 48)
            val out = RootOcrLineSanitizer.prepareForDetector(listOf(line), w, h)
            out shouldNotContain "下单成功"
            out shouldNotContain "支付成功"
            out shouldNotContain "付款成功"
            out shouldNotContain "购买成功"
            out shouldBe listOf(text.trim())
        }
    }

    @Test
    fun decoratedValidStatusesRecoverCleanly() = runBugProperty(
        bugId = "BUG-ROOT-07",
        testName = "decoratedValidStatusesRecoverCleanly",
    ) { config ->
        val statusArb = Arb.element(
            "支付成功",
            "付款成功",
            "转账成功",
            "碰一下支付成功",
            "下单成功",
            "等待商家接单",
            "交易成功",
            "已收款",
        )
        val leadArb = Arb.element("", "✓", "✓ ", "√", "✅ ", "✔ ", "● ", "⏱ ", ">> ")
        val trailArb = Arb.element("", "!", "！", ">", " >", " ›", " »", " →", "。")
        val tailArb = Arb.element("", "  查看详情", " > 预计30分钟送达")
        val combinedArb = leadArb.map { it }
        checkAll(config, widthArb, heightArb, statusArb, combinedArb, trailArb, tailArb) {
            w, h, status, lead, trail, tail ->
            val raw = if (tail.isEmpty()) "$lead$status$trail" else "$lead$status$tail"
            val midTop = h / 4
            val line = LocalOcrLine(text = raw, left = 60, top = midTop, right = w - 60, bottom = midTop + 56)
            val out = RootOcrLineSanitizer.prepareForDetector(listOf(line), w, h)
            out shouldContain status
        }
    }
}

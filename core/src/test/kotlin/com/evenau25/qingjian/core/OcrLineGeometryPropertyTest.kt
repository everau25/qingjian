/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import org.junit.Test

class OcrLineGeometryPropertyTest {

    @Test
    fun `BUG-CORE-02 out-of-order currency boxes merge cleanly with exact bbox and zero duplicate numeric survivors`() = runBugProperty(
        bugId = "BUG-CORE-02",
        testName = "currency_box_permutation_and_bbox_invariance",
    ) { config ->
        val pairCountArb = Arb.int(1..4)
        val symbolsArb = Arb.element("¥", "￥", "+¥", "-¥", "−¥")
        val distractorCountArb = Arb.int(0..4)
        val permSeedArb = Arb.int()

        checkAll(
            config,
            pairCountArb,
            Arb.list(Arb.bind(symbolsArb, SyntheticArbs.realisticBillCents()) { s, c -> s to Money.format(c) }, 4..4),
            distractorCountArb,
            permSeedArb,
        ) { pairCount, pairs, distractorCount, permSeed ->
            val chosenPairs = pairs.take(pairCount)
                .mapIndexed { idx, (sym, raw) ->
                    // Guarantee distinct numeric strings per row to assert zero orphaned numeric survivors.
                    val uniqueNum = Money.format((Money.parseCents(raw) ?: 100L) + idx * 10_000L)
                    sym to uniqueNum
                }
            val lines = mutableListOf<LocalOcrLine>()
            val expectedBboxes = mutableMapOf<String, LocalOcrLine>()

            chosenPairs.forEachIndexed { idx, (sym, num) ->
                val rowTop = 120 + idx * 180
                val symBox = LocalOcrLine(text = sym, left = 200, top = rowTop + 12, right = 236, bottom = rowTop + 56)
                val numBox = LocalOcrLine(text = num, left = 242, top = rowTop, right = 420, bottom = rowTop + 60)
                // Deliberately put numeric box BEFORE currency box in base list (historical bug order)
                lines += numBox
                lines += symBox
                val expectedText = "$sym$num"
                expectedBboxes[expectedText] = LocalOcrLine(
                    text = expectedText,
                    left = minOf(symBox.left, numBox.left),
                    top = minOf(symBox.top, numBox.top),
                    right = maxOf(symBox.right, numBox.right),
                    bottom = maxOf(symBox.bottom, numBox.bottom),
                )
            }
            repeat(distractorCount) { d ->
                val top = 950 + d * 120
                lines += LocalOcrLine(text = "说明行$d", left = 80, top = top, right = 340, bottom = top + 40)
            }

            val shuffled = lines.shuffled(kotlin.random.Random(permSeed))
            val merged = OcrLineGeometry.mergeSplitCurrencyLines(shuffled, imageWidth = 1080)
            merged shouldHaveSize (lines.size - pairCount)

            val mergedTexts = merged.map { it.text }
            chosenPairs.forEach { (sym, num) ->
                val key = "$sym$num"
                mergedTexts shouldContain key
                mergedTexts shouldNotContain num
                mergedTexts shouldNotContain sym
                merged.single { it.text == key } shouldBe expectedBboxes.getValue(key)
            }
        }
    }

    @Test
    fun `BUG-CORE-02 misread Y merges strictly iff allowMisreadY and strict two-decimal numeric`() = runBugProperty(
        bugId = "BUG-CORE-02",
        testName = "misread_y_strict_two_decimal_guard",
    ) { config ->
        val validTwoDec = SyntheticArbs.realisticBillCents().map { Money.format(it) }.withEdgecases("0.01", "12.34", "1,234.56")
        val nonTwoDec = Arb.of("123", "0.1", "9.5", "42", "100", "7.0", "1234")
        val yPrefix = Arb.element("Y", "+Y", "-Y", "−Y")

        checkAll(config, yPrefix, validTwoDec, nonTwoDec, Arb.boolean(), Arb.boolean()) { ySym, twoDec, badNum, allowY, numFirst ->
            val yBox = LocalOcrLine(ySym, left = 180, top = 310, right = 212, bottom = 354)
            val validBox = LocalOcrLine(twoDec, left = 218, top = 300, right = 380, bottom = 358)
            val validInput = if (numFirst) listOf(validBox, yBox) else listOf(yBox, validBox)
            val validOut = OcrLineGeometry.mergeSplitCurrencyLines(validInput, imageWidth = 1080, allowMisreadY = allowY)
            if (allowY) {
                val expectedPrefix = ySym.dropLast(1) + "¥"
                validOut shouldHaveSize 1
                validOut.single().text shouldBe "$expectedPrefix$twoDec"
            } else {
                validOut shouldHaveSize 2
            }

            val badBox = LocalOcrLine(badNum, left = 218, top = 300, right = 380, bottom = 358)
            val badInput = if (numFirst) listOf(badBox, yBox) else listOf(yBox, badBox)
            val badOut = OcrLineGeometry.mergeSplitCurrencyLines(badInput, imageWidth = 1080, allowMisreadY = allowY)
            badOut shouldHaveSize 2
            badOut.map { it.text } shouldContain badNum
        }
    }

    @Test
    fun `BUG-CORE-03 baseline big-int plus small decimal tail and standalone label merge identically across all 24 permutations`() = runBugProperty(
        bugId = "BUG-CORE-03",
        testName = "baseline_decimal_tail_all_24_permutations",
    ) { config ->
        val labelArb = Arb.element("小计", "实付", "实付款", "合计", "总计", "实付金额", "订单实付")
        val intPartArb = Arb.int(0..9999).withEdgecases(0, 6, 19, 100, 999)
        val tailArb = Arb.of(".0", ".5", ".8", ".01", ".80", ".90", ".99")
        val bigHeightArb = Arb.int(48..120)
        val smallHeightArb = Arb.int(22..44)

        checkAll(config, labelArb, intPartArb, tailArb, bigHeightArb, smallHeightArb) { label, intVal, tail, bigH, smallH ->
            val baseline = 500
            val labelBox = LocalOcrLine(label, left = 480, top = baseline - smallH, right = 580, bottom = baseline)
            val symBox = LocalOcrLine("¥", left = 590, top = baseline - smallH, right = 618, bottom = baseline)
            val intBox = LocalOcrLine(intVal.toString(), left = 622, top = baseline - bigH, right = 690, bottom = baseline)
            val tailBox = LocalOcrLine(tail, left = 692, top = baseline - smallH, right = 740, bottom = baseline)
            val expectedText = "${label}¥${intVal}${tail}"
            val expectedBox = LocalOcrLine(
                text = expectedText,
                left = 480,
                top = baseline - bigH,
                right = 740,
                bottom = baseline,
            )

            val allBoxes = listOf(labelBox, symBox, intBox, tailBox)
            for (perm in permutations(allBoxes)) {
                val afterCurrency = OcrLineGeometry.mergeSplitCurrencyLines(perm, imageWidth = 1080)
                val afterLabel = OcrLineGeometry.mergeSameRowAmountLabels(afterCurrency, imageWidth = 1080)
                afterLabel shouldHaveSize 1
                afterLabel.single() shouldBe expectedBox
            }
        }
    }

    @Test
    fun `BUG-CORE-03 intervening same-row box strictly blocks label stealing across all permutations`() = runBugProperty(
        bugId = "BUG-CORE-03",
        testName = "intervening_box_prevents_label_stealing",
    ) { config ->
        val labelArb = Arb.element("小计", "实付", "合计", "实付款")
        val interveningArb = Arb.element("已优惠", "立减", "满减", "神券", "红包")
        val centsArb = SyntheticArbs.realisticBillCents().withEdgecases(810L, 500L, 1990L)

        checkAll(config, labelArb, interveningArb, centsArb) { label, midText, cents ->
            val amountText = "¥${Money.format(cents)}"
            val labelBox = LocalOcrLine(label, left = 100, top = 400, right = 200, bottom = 444)
            val midBox = LocalOcrLine(midText, left = 280, top = 400, right = 420, bottom = 444)
            val amtBox = LocalOcrLine(amountText, left = 520, top = 394, right = 680, bottom = 448)

            for (perm in permutations(listOf(labelBox, midBox, amtBox))) {
                val merged = OcrLineGeometry.mergeSameRowAmountLabels(perm, imageWidth = 1080)
                merged shouldHaveSize 3
                merged.map { it.text } shouldNotContain "$label$amountText"
                merged.map { it.text } shouldContain label
                merged.map { it.text } shouldContain midText
                merged.map { it.text } shouldContain amountText
            }
        }
    }

    @Test
    fun `BUG-CORE-03 mergeSplitCurrencyTokens is idempotent and joins split currency and decimals`() = runBugProperty(
        bugId = "BUG-CORE-03",
        testName = "merge_split_currency_tokens_idempotent",
    ) { config ->
        val tokenArb = Arb.of("¥", "+¥", "-¥", "−¥", "6", "19", "12.34", ".8", ".90", "实付", "小计", "已优惠", "元", "1,234")
        val tokenListArb = Arb.list(tokenArb, 0..12).withEdgecases(
            listOf("¥", "6", ".8"),
            listOf("¥", "19", ".90", "实付"),
            listOf("-¥", "12.34"),
            listOf("¥6", ".8"),
        )
        checkAll(config, tokenListArb) { tokens ->
            val once = OcrLineGeometry.mergeSplitCurrencyTokens(tokens)
            val twice = OcrLineGeometry.mergeSplitCurrencyTokens(once)
            twice shouldBe once
        }
        OcrLineGeometry.mergeSplitCurrencyTokens(listOf("¥", "6", ".8")) shouldBe listOf("¥6.8")
        OcrLineGeometry.mergeSplitCurrencyTokens(listOf("-¥", "19", ".90")) shouldBe listOf("-¥19.90")
    }

    private fun <T> permutations(items: List<T>): List<List<T>> {
        if (items.size <= 1) return listOf(items)
        val result = mutableListOf<List<T>>()
        for (i in items.indices) {
            val head = items[i]
            val rest = items.subList(0, i) + items.subList(i + 1, items.size)
            for (tail in permutations(rest)) {
                result += listOf(head) + tail
            }
        }
        return result
    }
}

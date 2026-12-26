/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.Test
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

class CalculatorKeyboardPropertyTest {
    private val mathContext = MathContext(18, RoundingMode.HALF_UP)

    @Test
    fun `BUG-DOM-10 exact BigDecimal arithmetic matches cent rounding with zero float drift`() = runBugProperty(
        bugId = "BUG-DOM-10",
        testName = "exact_bigdecimal_cent_arithmetic",
    ) { config ->
        // Pinned classic IEEE-754 traps and boundary errors
        CalculatorEngine.evaluateCentsOrNull("0.1+0.2") shouldBe 30L
        CalculatorEngine.evaluateCentsOrNull("19.9-10") shouldBe 990L
        CalculatorEngine.evaluateCentsOrNull("10+2×3") shouldBe 1600L
        CalculatorEngine.evaluateCentsOrNull("100÷4+0.5") shouldBe 2550L
        CalculatorEngine.evaluateToCents("1/0").shouldBeInstanceOf<CalcEvalResult.Error>()
        CalculatorEngine.evaluateToCents("1÷0").shouldBeInstanceOf<CalcEvalResult.Error>()
        CalculatorEngine.evaluateToCents("999999999.99+0.01").shouldBeInstanceOf<CalcEvalResult.Error>()
        CalculatorEngine.evaluateToCents("5-10").shouldBeInstanceOf<CalcEvalResult.Error>()
        CalculatorEngine.evaluateCentsOrNull("10++5") shouldBe 1500L // unary plus evaluates safely without crash
        CalculatorEngine.evaluateToCents("10+*5").shouldBeInstanceOf<CalcEvalResult.Error>()
        CalculatorEngine.evaluateToCents("10**5").shouldBeInstanceOf<CalcEvalResult.Error>()
        CalculatorEngine.evaluateToCents("10+++5").shouldBeInstanceOf<CalcEvalResult.Error>()

        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
        ) { a, b ->
            val aStr = Money.format(a)
            val bStr = Money.format(b)
            val aBd = BigDecimal.valueOf(a, 2)
            val bBd = BigDecimal.valueOf(b, 2)

            // Addition
            CalculatorEngine.evaluateCentsOrNull("$aStr+$bStr") shouldBe (a + b)

            // Non-negative subtraction
            val hi = maxOf(a, b)
            val lo = minOf(a, b)
            CalculatorEngine.evaluateCentsOrNull("${Money.format(hi)}-${Money.format(lo)}") shouldBe (hi - lo)
            if (lo < hi) {
                CalculatorEngine.evaluateToCents("${Money.format(lo)}-${Money.format(hi)}")
                    .shouldBeInstanceOf<CalcEvalResult.Error>()
            }

            // Multiplication
            val expectedMul = aBd.multiply(bBd, mathContext).setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2).longValueExact()
            if (expectedMul <= Money.MAX_CENTS) {
                CalculatorEngine.evaluateCentsOrNull("$aStr×$bStr") shouldBe expectedMul
            } else {
                CalculatorEngine.evaluateToCents("$aStr×$bStr").shouldBeInstanceOf<CalcEvalResult.Error>()
            }

            // Division (b > 0 guaranteed by realisticBillCents)
            val expectedDiv = aBd.divide(bBd, mathContext).setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2).longValueExact()
            if (expectedDiv <= Money.MAX_CENTS) {
                CalculatorEngine.evaluateCentsOrNull("$aStr÷$bStr") shouldBe expectedDiv
            } else {
                CalculatorEngine.evaluateToCents("$aStr÷$bStr").shouldBeInstanceOf<CalcEvalResult.Error>()
            }
        }
    }

    @Test
    fun `BUG-DOM-10 100-step random keystroke sequences and fuzzed expressions never crash or leak NaN`() = runBugProperty(
        bugId = "BUG-DOM-10",
        testName = "random_100_keystroke_crash_free_fuzzing",
    ) { config ->
        checkAll(config, Arb.list(Arb.enum<CalcKey>(), 1..100)) { keys ->
            val engine = CalculatorEngine()
            for (key in keys) {
                val state = engine.press(key)
                state.displayText shouldNotContain "NaN"
                state.displayText shouldNotContain "Infinity"
                state.valueCents?.let { c ->
                    (c in 0L..Money.MAX_CENTS).shouldBeTrue()
                }
            }
            val cleared = engine.press(CalcKey.CLEAR)
            cleared.expression shouldBe "0"
            cleared.valueCents shouldBe 0L
            cleared.error.shouldBeNull()
        }

        fun CalculatorEngine.pressChars(seq: String) {
            seq.forEach { ch ->
                val key = when (ch) {
                    '0' -> CalcKey.D0
                    '1' -> CalcKey.D1
                    '2' -> CalcKey.D2
                    '3' -> CalcKey.D3
                    '4' -> CalcKey.D4
                    '5' -> CalcKey.D5
                    '6' -> CalcKey.D6
                    '7' -> CalcKey.D7
                    '8' -> CalcKey.D8
                    '9' -> CalcKey.D9
                    '.' -> CalcKey.DOT
                    '+' -> CalcKey.ADD
                    '-' -> CalcKey.SUB
                    '*' -> CalcKey.MUL
                    '/' -> CalcKey.DIV
                    '=' -> CalcKey.EQUALS
                    else -> return@forEach
                }
                press(key)
            }
        }

        // Pinned edge sequences ("0.1+0.2=", "19.9-10=", "1/0=", "..", "+-").
        val engine = CalculatorEngine()
        engine.pressChars("0.1+0.2=")
        engine.state.valueCents shouldBe 30L

        engine.reset()
        engine.pressChars("19.9-10=")
        engine.state.valueCents shouldBe 990L

        engine.reset()
        engine.pressChars("1/0=")
        engine.state.valueCents.shouldBeNull()

        engine.reset()
        engine.pressChars("1..5+-2=")
        engine.state.displayText shouldNotContain "NaN"

        // Arbitrary raw expression strings never throw.
        checkAll(config, Arb.string(0..40)) { raw ->
            val result = CalculatorEngine.evaluateToCents(raw)
            if (result is CalcEvalResult.Success) {
                (result.cents in 0L..Money.MAX_CENTS).shouldBeTrue()
            }
        }
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Money
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

enum class CalcKey {
    D0, D1, D2, D3, D4, D5, D6, D7, D8, D9,
    DOT, ADD, SUB, MUL, DIV, BACKSPACE, CLEAR, EQUALS,
}

sealed class CalcEvalResult {
    data class Success(val cents: Long, val exactYuan: BigDecimal) : CalcEvalResult()
    data class Error(val message: String) : CalcEvalResult()
}

data class CalcState(
    val expression: String = "0",
    val displayText: String = "0",
    val valueCents: Long? = 0L,
    val error: String? = null,
    val hasPendingOperator: Boolean = false,
)

/**
 * Pure-JVM exact [BigDecimal] arithmetic evaluator and crash-proof stateful bookkeeping keypad.
 * - `0.1 + 0.2 == 30L` cents, `19.9 - 10 == 990L` cents.
 * - Never throws on ANY keystroke sequence; guards division by zero and `> Money.MAX_CENTS`.
 */
class CalculatorEngine(initialCents: Long = 0L) {
    private var expr: String = if (initialCents in 1L..Money.MAX_CENTS) Money.display(initialCents) else "0"
    private var lastError: String? = null
    private var justEvaluated: Boolean = false

    val state: CalcState
        get() = buildState()

    fun reset(initialCents: Long = 0L): CalcState {
        expr = if (initialCents in 1L..Money.MAX_CENTS) Money.display(initialCents) else "0"
        lastError = null
        justEvaluated = false
        return buildState()
    }

    fun press(ch: Char): CalcState {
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
            '-', '−' -> CalcKey.SUB
            '×', '*', 'x', 'X' -> CalcKey.MUL
            '÷', '/' -> CalcKey.DIV
            '⌫' -> CalcKey.BACKSPACE
            'C', 'c' -> CalcKey.CLEAR
            '=' -> CalcKey.EQUALS
            else -> return buildState()
        }
        return press(key)
    }

    fun press(key: CalcKey): CalcState {
        if (key == CalcKey.CLEAR) {
            expr = "0"
            lastError = null
            justEvaluated = false
            return buildState()
        }
        if (lastError != null && key != CalcKey.BACKSPACE) {
            expr = "0"
            lastError = null
            justEvaluated = false
        }
        when (key) {
            CalcKey.D0, CalcKey.D1, CalcKey.D2, CalcKey.D3, CalcKey.D4,
            CalcKey.D5, CalcKey.D6, CalcKey.D7, CalcKey.D8, CalcKey.D9,
            -> appendDigit(key.ordinal.digitToChar())

            CalcKey.DOT -> appendDot()
            CalcKey.ADD -> appendOperator('+')
            CalcKey.SUB -> appendOperator('-')
            CalcKey.MUL -> appendOperator('×')
            CalcKey.DIV -> appendOperator('÷')
            CalcKey.BACKSPACE -> handleBackspace()
            CalcKey.EQUALS -> handleEquals()
            CalcKey.CLEAR -> Unit
        }
        return buildState()
    }

    private fun appendDigit(digit: Char) {
        if (justEvaluated) {
            expr = digit.toString()
            justEvaluated = false
            return
        }
        if (expr.length >= MAX_EXPR_LEN) return
        val currentToken = currentOperand()
        val dotIdx = currentToken.indexOf('.')
        if (dotIdx >= 0 && currentToken.length - dotIdx - 1 >= 2) {
            // Keep keypad entry capped at 2 decimal places (cents).
            return
        }
        val integerPart = if (dotIdx >= 0) currentToken.substring(0, dotIdx) else currentToken
        if (dotIdx < 0 && integerPart.length >= MAX_INTEGER_DIGITS && currentToken != "0") {
            return
        }
        expr = when {
            expr == "0" -> digit.toString()
            currentToken == "0" -> expr.dropLast(1) + digit
            else -> expr + digit
        }
    }

    private fun appendDot() {
        if (justEvaluated) {
            expr = "0."
            justEvaluated = false
            return
        }
        if (expr.length >= MAX_EXPR_LEN) return
        val currentToken = currentOperand()
        if ('.' in currentToken) return
        expr = if (currentToken.isEmpty()) "${expr}0." else "$expr."
    }

    private fun appendOperator(op: Char) {
        justEvaluated = false
        if (expr.isEmpty()) {
            expr = "0$op"
            return
        }
        val last = expr.last()
        when {
            last in OPERATORS -> expr = expr.dropLast(1) + op
            last == '.' -> expr = expr.dropLast(1) + op
            expr.length < MAX_EXPR_LEN -> expr += op
        }
    }

    private fun handleBackspace() {
        lastError = null
        justEvaluated = false
        expr = if (expr.length <= 1) "0" else expr.dropLast(1)
    }

    private fun handleEquals() {
        val cleaned = trimTrailingOperatorOrDot(expr)
        when (val result = evaluateToCents(cleaned)) {
            is CalcEvalResult.Success -> {
                expr = Money.display(result.cents)
                lastError = null
                justEvaluated = true
            }
            is CalcEvalResult.Error -> {
                lastError = result.message
                justEvaluated = false
            }
        }
    }

    private fun currentOperand(): String {
        val lastOp = expr.indexOfLast { it in OPERATORS }
        return if (lastOp < 0) expr else expr.substring(lastOp + 1)
    }

    private fun buildState(): CalcState {
        val hasOp = expr.drop(1).any { it in OPERATORS }
        if (lastError != null) {
            return CalcState(
                expression = expr,
                displayText = expr,
                valueCents = null,
                error = lastError,
                hasPendingOperator = hasOp,
            )
        }
        val eval = evaluateToCents(trimTrailingOperatorOrDot(expr))
        val cents = (eval as? CalcEvalResult.Success)?.cents
        val error = if (!hasOp && eval is CalcEvalResult.Error) eval.message else null
        return CalcState(
            expression = expr,
            displayText = expr,
            valueCents = cents,
            error = error,
            hasPendingOperator = hasOp,
        )
    }

    companion object {
        private const val MAX_EXPR_LEN = 64
        private const val MAX_INTEGER_DIGITS = 10
        private val OPERATORS = setOf('+', '-', '×', '÷', '*', '/')
        private val MATH_CONTEXT = MathContext(18, RoundingMode.HALF_UP)
        private val MAX_YUAN = BigDecimal.valueOf(Money.MAX_CENTS, 2)

        private fun trimTrailingOperatorOrDot(raw: String): String {
            var s = raw.trim()
            while (s.isNotEmpty() && (s.last() in OPERATORS || s.last() == '.')) {
                s = s.dropLast(1).trimEnd()
            }
            return s.ifEmpty { "0" }
        }

        /**
         * Evaluates an arithmetic expression with standard precedence (`×`/`÷` before `+`/`-`)
         * using exact [BigDecimal] arithmetic and returns exact integer cents (`0..Money.MAX_CENTS`).
         * Never throws on any input string.
         */
        fun evaluateToCents(expression: String): CalcEvalResult {
            val exact = evaluateExact(expression)
            if (exact is ExactResult.Err) return CalcEvalResult.Error(exact.message)
            val yuan = (exact as ExactResult.Ok).value
            if (yuan.compareTo(BigDecimal.ZERO) < 0) {
                return CalcEvalResult.Error("金额不能为负数")
            }
            val scaled = yuan.setScale(2, RoundingMode.HALF_UP)
            if (scaled.compareTo(MAX_YUAN) > 0) {
                return CalcEvalResult.Error("金额超出范围")
            }
            val cents = runCatching { scaled.movePointRight(2).longValueExact() }.getOrNull()
                ?: return CalcEvalResult.Error("金额超出范围")
            if (cents !in 0L..Money.MAX_CENTS) {
                return CalcEvalResult.Error("金额超出范围")
            }
            return CalcEvalResult.Success(cents = cents, exactYuan = scaled)
        }

        fun evaluateCentsOrNull(expression: String): Long? =
            (evaluateToCents(expression) as? CalcEvalResult.Success)?.cents

        private sealed class ExactResult {
            data class Ok(val value: BigDecimal) : ExactResult()
            data class Err(val message: String) : ExactResult()
        }

        private fun evaluateExact(raw: String): ExactResult {
            val normalized = raw
                .replace(" ", "")
                .replace('−', '-')
                .replace('×', '*')
                .replace('÷', '/')
            if (normalized.isEmpty()) return ExactResult.Ok(BigDecimal.ZERO)

            val numbers = mutableListOf<BigDecimal>()
            val ops = mutableListOf<Char>()
            var idx = 0
            while (idx < normalized.length) {
                val expectNumber = numbers.size == ops.size
                if (expectNumber) {
                    val start = idx
                    if (normalized[idx] == '+' || normalized[idx] == '-') idx++
                    var digits = 0
                    var dots = 0
                    while (idx < normalized.length && (normalized[idx].isDigit() || normalized[idx] == '.')) {
                        if (normalized[idx] == '.') dots++ else digits++
                        idx++
                    }
                    if (digits == 0 || dots > 1) return ExactResult.Err("算式格式错误")
                    val token = normalized.substring(start, idx)
                    val value = runCatching { BigDecimal(token) }.getOrNull()
                        ?: return ExactResult.Err("数字格式错误")
                    numbers += value
                } else {
                    val op = normalized[idx++]
                    if (op !in setOf('+', '-', '*', '/')) return ExactResult.Err("不支持的运算符")
                    ops += op
                }
            }
            if (numbers.isEmpty() || numbers.size != ops.size + 1) {
                return ExactResult.Err("算式不完整")
            }

            // Pass 1: evaluate * and / left-to-right.
            val addNumbers = mutableListOf(numbers[0])
            val addOps = mutableListOf<Char>()
            for (i in ops.indices) {
                val op = ops[i]
                val rhs = numbers[i + 1]
                when (op) {
                    '*' -> {
                        val lhs = addNumbers.removeAt(addNumbers.lastIndex)
                        val prod = runCatching { lhs.multiply(rhs, MATH_CONTEXT) }.getOrNull()
                            ?: return ExactResult.Err("金额超出范围")
                        addNumbers += prod
                    }
                    '/' -> {
                        if (rhs.compareTo(BigDecimal.ZERO) == 0) {
                            return ExactResult.Err("除数不能为零")
                        }
                        val lhs = addNumbers.removeAt(addNumbers.lastIndex)
                        val quot = runCatching { lhs.divide(rhs, MATH_CONTEXT) }.getOrNull()
                            ?: return ExactResult.Err("除法溢出")
                        addNumbers += quot
                    }
                    else -> {
                        addOps += op
                        addNumbers += rhs
                    }
                }
            }

            // Pass 2: evaluate + and - left-to-right.
            var acc = addNumbers[0]
            for (i in addOps.indices) {
                val rhs = addNumbers[i + 1]
                acc = when (addOps[i]) {
                    '+' -> acc.add(rhs, MATH_CONTEXT)
                    '-' -> acc.subtract(rhs, MATH_CONTEXT)
                    else -> return ExactResult.Err("不支持的运算符")
                }
            }
            return ExactResult.Ok(acc)
        }
    }
}

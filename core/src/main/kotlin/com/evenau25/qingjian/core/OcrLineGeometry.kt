/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.core

import kotlin.math.abs

/**
 * Shared geometric and token-level split-currency merger (`¥` / `+¥` / `-¥` / misread `Y` + numeric box)
 * reused by [LocalOcrBillParser], [PaymentPageDetector], and `RootOcrLineSanitizer`.
 */
object OcrLineGeometry {
    private val WHITESPACE = Regex("\\s+")
    private val CURRENCY_ONLY_EXACT = Regex("^[+\\-−]?[¥￥]$")
    private val MISREAD_Y_ONLY = Regex("^([+\\-−]?)Y$")
    private val STANDALONE_NUMERIC = Regex("^[0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?$|^[0-9]+(?:\\.[0-9]{1,2})?$")
    private val SIGNED_NUMERIC_WITH_OPTIONAL_YUAN = Regex(
        "^[+\\-−]?(?:[0-9]{1,9}|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]{1,2})?元?$",
    )
    private val STRICT_TWO_DECIMAL_NUMERIC = Regex(
        "^[+\\-−]?(?:[0-9]{1,9}|[0-9]{1,3}(?:,[0-9]{3})+)\\.[0-9]{2}$",
    )
    private val TOKEN_NUMERIC = Regex("^[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?$")
    private val INTEGER_CURRENCY_END = Regex(".*[¥￥][+\\-−]?(?:[0-9]{1,9}|[0-9]{1,3}(?:,[0-9]{3})+)$")
    private val DECIMAL_TAIL = Regex("^\\.[0-9]{1,2}元?$")
    private val STANDALONE_AMOUNT_LABEL = Regex(
        "^(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|已付金额|" +
            "支付金额|付款金额|转账金额|汇款金额|交易金额|缴费金额|还款金额|" +
            "收款金额|到账金额|入账金额|实付|已支付|已付款|合计|总计|小计)[：:]?$",
    )
    private val RIGHT_AMOUNT_BOX = Regex(
        "^(?:[¥￥][+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?元?|" +
            "Y[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2}元?|" +
            "[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?元?)[>〉›》→]?$",
    )

    /**
     * Merges adjacent standalone currency tokens (`"¥"`, `"+¥"`, `"-¥"`, `"−¥"`) with a following
     * numeric token, and joins split integer + 1..2 digit decimal tails (`"¥6"` + `".8"`).
     */
    fun mergeSplitCurrencyTokens(tokens: List<String>): List<String> {
        val currencyMerged = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val cur = tokens[i]
            val next = tokens.getOrNull(i + 1)
            if ((cur == "¥" || cur == "+¥" || cur == "-¥" || cur == "−¥") && next != null && TOKEN_NUMERIC.matches(next)) {
                currencyMerged += "$cur$next"
                i += 2
            } else {
                currencyMerged += cur
                i += 1
            }
        }
        val out = ArrayList<String>(currencyMerged.size)
        i = 0
        while (i < currencyMerged.size) {
            val cur = currencyMerged[i]
            val next = currencyMerged.getOrNull(i + 1)
            if (INTEGER_CURRENCY_END.matches(cur) && next != null && DECIMAL_TAIL.matches(next)) {
                out += "$cur$next"
                i += 2
            } else {
                out += cur
                i += 1
            }
        }
        return out
    }

    /**
     * Merges same-row standalone currency symbols (`¥`/`￥`, and optionally WeChatSansSS misread `Y`
     * strictly paired with a 2-decimal amount) with their closest adjacent numeric OCR box, then
     * merges split large-integer + small baseline-aligned decimal tails (`¥6` + `.8`, `¥19` + `.90`).
     */
    fun mergeSplitCurrencyLines(
        lines: List<LocalOcrLine>,
        imageWidth: Int = 0,
        allowMisreadY: Boolean = false,
        maxGapMultiplier: Double = 1.6,
        verticalToleranceRatio: Double = 0.75,
        allowLeftOverlapRatio: Double = 0.0,
        allowYuanSuffix: Boolean = false,
        requireNonGeometricNextWithoutBox: Boolean = true,
    ): List<LocalOcrLine> {
        if (lines.isEmpty()) return emptyList()
        val consumed = BooleanArray(lines.size)
        val emitted = arrayOfNulls<LocalOcrLine>(lines.size)
        val amountPattern = if (allowYuanSuffix) SIGNED_NUMERIC_WITH_OPTIONAL_YUAN else STANDALONE_NUMERIC

        for (i in lines.indices) {
            if (consumed[i]) continue
            val cur = lines[i]
            val compactCur = cur.text.trim().replace(WHITESPACE, "")
            if (compactCur.isEmpty()) {
                emitted[i] = cur
                continue
            }

            val mergePrefix: String?
            val candidatePattern: Regex?
            if (CURRENCY_ONLY_EXACT.matches(compactCur)) {
                mergePrefix = compactCur
                candidatePattern = amountPattern
            } else if (allowMisreadY) {
                val yMatch = MISREAD_Y_ONLY.matchEntire(compactCur)
                if (yMatch != null) {
                    mergePrefix = "${yMatch.groupValues[1]}¥"
                    candidatePattern = STRICT_TWO_DECIMAL_NUMERIC
                } else {
                    mergePrefix = null
                    candidatePattern = null
                }
            } else {
                mergePrefix = null
                candidatePattern = null
            }

            if (mergePrefix != null && candidatePattern != null) {
                val matchIndex = findAdjacentAmountIndex(
                    lines = lines,
                    consumed = consumed,
                    symbolIndex = i,
                    imageWidth = imageWidth,
                    amountPattern = candidatePattern,
                    maxGapMultiplier = maxGapMultiplier,
                    verticalToleranceRatio = verticalToleranceRatio,
                    allowLeftOverlapRatio = allowLeftOverlapRatio,
                    requireNonGeometricNextWithoutBox = requireNonGeometricNextWithoutBox,
                )
                if (matchIndex >= 0) {
                    val num = lines[matchIndex]
                    consumed[i] = true
                    consumed[matchIndex] = true
                    // Clear matchIndex in case the numeric box preceded the currency box (j < i).
                    emitted[matchIndex] = null
                    val amountText = num.text.trim().replace(WHITESPACE, "")
                    emitted[minOf(i, matchIndex)] = LocalOcrLine(
                        text = "$mergePrefix$amountText",
                        left = minOf(cur.left, num.left),
                        top = minOf(cur.top, num.top),
                        right = maxOf(cur.right, num.right),
                        bottom = maxOf(cur.bottom, num.bottom),
                    )
                    continue
                }
            }
            emitted[i] = cur
        }
        return mergeSplitDecimalTails(
            lines = emitted.filterNotNull(),
            verticalToleranceRatio = verticalToleranceRatio,
            requireNonGeometricNextWithoutBox = requireNonGeometricNextWithoutBox,
        )
    }

    /**
     * Merges standalone same-row amount labels (`实付`/`实付款`/`合计`/`总计`/`小计` etc.) with their
     * closest right-adjacent currency/amount box (center-Y or baseline-aligned), defeating
     * PP-OCRv6 `top`-sort inversion when tall bold totals precede smaller labels.
     */
    fun mergeSameRowAmountLabels(
        lines: List<LocalOcrLine>,
        imageWidth: Int = 0,
    ): List<LocalOcrLine> {
        if (lines.size < 2) return lines
        val consumed = BooleanArray(lines.size)
        val emitted = arrayOfNulls<LocalOcrLine>(lines.size)

        for (i in lines.indices) {
            if (consumed[i]) continue
            val label = lines[i]
            val compactLabel = label.text.trim().replace(WHITESPACE, "")
            val hasBox = label.bottom > label.top && label.right > label.left
            if (!hasBox || !STANDALONE_AMOUNT_LABEL.matches(compactLabel)) {
                emitted[i] = label
                continue
            }
            val labelH = (label.bottom - label.top).coerceAtLeast(1)
            var bestIndex = -1
            var bestDx = Double.MAX_VALUE
            for (j in lines.indices) {
                if (j == i || consumed[j]) continue
                val other = lines[j]
                if (other.bottom <= other.top || other.right <= other.left) continue
                val compactOther = other.text.trim().replace(WHITESPACE, "")
                if (!RIGHT_AMOUNT_BOX.matches(compactOther)) continue
                if (!sameRowVertically(label, other, 0.85)) continue
                val maxH = maxOf(labelH, (other.bottom - other.top).coerceAtLeast(1))
                val maxGap = if (imageWidth > 0) maxOf(maxH * 6.0, imageWidth * 0.85) else maxH * 14.0
                val dx = (other.left - label.right).toDouble()
                if (dx < -labelH * 0.5 || dx > maxGap) continue
                val hasInterveningBox = lines.indices.any { k ->
                    if (k == i || k == j || consumed[k]) return@any false
                    val mid = lines[k]
                    mid.bottom > mid.top && mid.right > mid.left &&
                        mid.left >= label.right - labelH * 0.25 &&
                        mid.right <= other.left + labelH * 0.25 &&
                        sameRowVertically(label, mid, 0.75)
                }
                if (!hasInterveningBox && dx < bestDx) {
                    bestDx = dx
                    bestIndex = j
                }
            }
            if (bestIndex >= 0) {
                val amount = lines[bestIndex]
                consumed[i] = true
                consumed[bestIndex] = true
                emitted[bestIndex] = null
                val compactAmount = amount.text.trim().replace(WHITESPACE, "")
                emitted[minOf(i, bestIndex)] = LocalOcrLine(
                    text = "$compactLabel$compactAmount",
                    left = minOf(label.left, amount.left),
                    top = minOf(label.top, amount.top),
                    right = maxOf(label.right, amount.right),
                    bottom = maxOf(label.bottom, amount.bottom),
                )
            } else {
                emitted[i] = label
            }
        }
        return emitted.filterNotNull()
    }

    private fun mergeSplitDecimalTails(
        lines: List<LocalOcrLine>,
        verticalToleranceRatio: Double,
        requireNonGeometricNextWithoutBox: Boolean,
    ): List<LocalOcrLine> {
        if (lines.size < 2) return lines
        val consumed = BooleanArray(lines.size)
        val emitted = arrayOfNulls<LocalOcrLine>(lines.size)
        for (i in lines.indices) {
            if (consumed[i]) continue
            val cur = lines[i]
            val compactCur = cur.text.trim().replace(WHITESPACE, "")
            if (!INTEGER_CURRENCY_END.matches(compactCur)) {
                emitted[i] = cur
                continue
            }
            val hasBox = cur.bottom > cur.top && cur.right > cur.left
            val bestIndex = if (!hasBox) {
                val next = i + 1
                if (next < lines.size && !consumed[next]) {
                    val other = lines[next]
                    if ((!requireNonGeometricNextWithoutBox || other.bottom == other.top) &&
                        DECIMAL_TAIL.matches(other.text.trim().replace(WHITESPACE, ""))
                    ) next else -1
                } else -1
            } else {
                val curH = (cur.bottom - cur.top).coerceAtLeast(1)
                var best = -1
                var bestDx = Double.MAX_VALUE
                for (j in lines.indices) {
                    if (j == i || consumed[j]) continue
                    val other = lines[j]
                    if (other.bottom <= other.top || other.right <= other.left) continue
                    val compactOther = other.text.trim().replace(WHITESPACE, "")
                    if (!DECIMAL_TAIL.matches(compactOther)) continue
                    if (!sameRowVertically(cur, other, verticalToleranceRatio)) continue
                    val maxH = maxOf(curH, (other.bottom - other.top).coerceAtLeast(1))
                    val dx = (other.left - cur.right).toDouble()
                    if (other.left >= cur.left && dx >= -curH * 0.25 && dx <= maxH * 1.4 && dx < bestDx) {
                        bestDx = dx
                        best = j
                    }
                }
                best
            }
            if (bestIndex >= 0) {
                val tail = lines[bestIndex]
                consumed[i] = true
                consumed[bestIndex] = true
                emitted[bestIndex] = null
                val compactTail = tail.text.trim().replace(WHITESPACE, "")
                emitted[minOf(i, bestIndex)] = LocalOcrLine(
                    text = "${cur.text.trim()}$compactTail",
                    left = minOf(cur.left, tail.left),
                    top = minOf(cur.top, tail.top),
                    right = maxOf(cur.right, tail.right),
                    bottom = maxOf(cur.bottom, tail.bottom),
                )
            } else {
                emitted[i] = cur
            }
        }
        return emitted.filterNotNull()
    }

    internal fun sameRowVertically(
        first: LocalOcrLine,
        second: LocalOcrLine,
        verticalToleranceRatio: Double = 0.65,
    ): Boolean {
        if (first.bottom <= first.top || second.bottom <= second.top) return false
        val firstH = (first.bottom - first.top).coerceAtLeast(1)
        val secondH = (second.bottom - second.top).coerceAtLeast(1)
        val maxH = maxOf(firstH, secondH)
        val firstCy = (first.top + first.bottom) / 2.0
        val secondCy = (second.top + second.bottom) / 2.0
        if (abs(secondCy - firstCy) <= maxH * verticalToleranceRatio) return true
        return second.top < first.bottom && second.bottom > first.top &&
            abs(second.bottom - first.bottom) <= maxH * 0.45
    }

    private fun findAdjacentAmountIndex(
        lines: List<LocalOcrLine>,
        consumed: BooleanArray,
        symbolIndex: Int,
        imageWidth: Int,
        amountPattern: Regex,
        maxGapMultiplier: Double,
        verticalToleranceRatio: Double,
        allowLeftOverlapRatio: Double,
        requireNonGeometricNextWithoutBox: Boolean,
    ): Int {
        val symbol = lines[symbolIndex]
        val hasBox = symbol.bottom > symbol.top && symbol.right > symbol.left
        if (!hasBox) {
            val next = symbolIndex + 1
            if (next < lines.size && !consumed[next]) {
                val other = lines[next]
                if (!requireNonGeometricNextWithoutBox || other.bottom == other.top) {
                    val candidate = other.text.trim().replace(WHITESPACE, "")
                    if (amountPattern.matches(candidate)) return next
                }
            }
            return -1
        }

        val symbolH = (symbol.bottom - symbol.top).coerceAtLeast(1)
        val widthFloor = if (imageWidth > 0) imageWidth * 0.12 else 0.0

        var bestIndex = -1
        var bestOrder = Double.MAX_VALUE
        for (j in lines.indices) {
            if (j == symbolIndex || consumed[j]) continue
            val other = lines[j]
            if (other.bottom <= other.top || other.right <= other.left) continue
            val candidate = other.text.trim().replace(WHITESPACE, "")
            if (!amountPattern.matches(candidate)) continue

            val otherH = (other.bottom - other.top).coerceAtLeast(1)
            val maxGap = maxOf(maxOf(symbolH, otherH) * maxGapMultiplier, widthFloor)
            val dx = (other.left - symbol.right).toDouble()
            val horizontalOk = if (allowLeftOverlapRatio > 0.0) {
                dx >= -symbolH * allowLeftOverlapRatio && dx <= maxGap
            } else {
                other.left >= symbol.left && dx <= maxGap
            }
            if (sameRowVertically(symbol, other, verticalToleranceRatio) && horizontalOk) {
                if (dx < bestOrder) {
                    bestOrder = dx
                    bestIndex = j
                }
            }
        }
        return bestIndex
    }
}

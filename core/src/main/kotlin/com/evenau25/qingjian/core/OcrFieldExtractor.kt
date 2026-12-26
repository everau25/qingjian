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

import com.evenau25.qingjian.core.platforms.PlatformAmountMatcher
import kotlin.math.abs

/**
 * Geometric OCR field, amount, and transaction-ID extraction primitives shared by [LocalOcrBillParser].
 */
internal object OcrFieldExtractor {
    private val number = Regex("(?<![0-9.])([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(\\.[0-9]{1,2})?(?![0-9.])")
    private val ocrCurrencyY = Regex("^Y(?=[+\\-−]?\\s*(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)\\.[0-9]{2}(?:\\s*元)?$)")
    private val orderInfoLabel = Regex("^订单信息(?:共[0-9]+[项页])?[>〉⌄∨vV√]?$")
    private val amountDecorations = Regex(
        "[（(](?:免运费|含配送费|免配送费|含打包费|含餐盒费|含运费|已含配送费|已含运费)[）)]|" +
            "(?:价格|优惠|费用|账单|查看)?明细[>〉›》→]?|[?？]",
    )
    private val trailingFractionZeros = Regex("(\\.[0-9]{2})0+(?![0-9])")
    private val currencyDecoration = Regex("^[+−-]|[¥元]")
    private val extraHeaderIgnoredMoney = Regex("零钱余额|退款|已退")

    private fun isIgnoredHeaderMoneyLine(text: String): Boolean =
        PlatformAmountMatcher.isPromotionOrFeeLine(text) || extraHeaderIgnoredMoney.containsMatchIn(text)

    fun mergeSplitCurrencyLines(lines: List<LocalOcrLine>, imageWidth: Int): List<LocalOcrLine> =
        OcrLineGeometry.mergeSplitCurrencyLines(
            lines = lines,
            imageWidth = imageWidth,
            allowMisreadY = false,
            maxGapMultiplier = 2.4,
            verticalToleranceRatio = 0.85,
            allowLeftOverlapRatio = 0.5,
            allowYuanSuffix = true,
            requireNonGeometricNextWithoutBox = true,
        )

    fun uniqueLabeledAmount(
        lines: List<LocalOcrLine>,
        label: Regex,
        isFieldLabel: (String) -> Boolean,
    ): Long? = labeledValues(lines, label, isFieldLabel).mapNotNull(::readMoney).distinct().singleOrNull()

    fun uniqueOrderAmount(
        lines: List<LocalOcrLine>,
        prefixLabel: Regex,
        inlinePattern: Regex,
        trailingLabel: Regex,
        isFieldLabel: (String) -> Boolean,
    ): Long? {
        val values = mutableListOf<Long>()
        labeledValues(lines, prefixLabel, isFieldLabel).mapNotNullTo(values, ::readMoney)
        lines.forEachIndexed { index, line ->
            val compactText = line.text.replace(" ", "")
            inlinePattern.findAll(compactText).forEach { match ->
                readMoney(match.groupValues[1])?.let { values += it }
            }
            if (!prefixLabel.containsMatchIn(compactText) && trailingLabel.containsMatchIn(compactText)) {
                adjacentValueForTrailingLabel(lines, index, line, isFieldLabel)?.let(::readMoney)?.let { values += it }
            }
        }
        return values.distinct().singleOrNull()
    }

    fun adjacentValueForTrailingLabel(
        lines: List<LocalOcrLine>,
        index: Int,
        line: LocalOcrLine,
        isFieldLabel: (String) -> Boolean,
    ): String? {
        val geometric = line.bottom > line.top && line.right > line.left
        return if (geometric) {
            val h = (line.bottom - line.top).coerceAtLeast(1)
            lines.filter { it !== line && it.left >= line.right - h && sameRowVertically(line, it) }
                .sortedBy { it.left }.joinToString(" ") { it.text }.takeIf(String::isNotBlank)
        } else {
            lines.getOrNull(index + 1)?.takeIf { !isFieldLabel(it.text) }?.text
        }
    }

    fun sameRowVertically(first: LocalOcrLine, second: LocalOcrLine): Boolean =
        OcrLineGeometry.sameRowVertically(first, second, 0.65)

    fun orderInfoValues(lines: List<LocalOcrLine>): List<String> = lines.flatMapIndexed { index, line ->
        if (!orderInfoLabel.matches(line.text.replace(" ", ""))) return@flatMapIndexed emptyList()
        if (line.bottom > line.top) {
            val h = line.bottom - line.top
            lines.filter {
                it !== line && it.left >= line.right - h &&
                    abs((it.top + it.bottom - line.top - line.bottom) / 2.0) <= maxOf(h, it.bottom - it.top) * 0.65
            }.map { it.text }
        } else {
            lines.drop(index + 1).take(2).map { it.text }
        }
    }

    fun agreedAmount(
        lines: List<LocalOcrLine>,
        label: Regex,
        header: Long?,
        isFieldLabel: (String) -> Boolean,
    ): Long? = agreedAmount(lines, label, null, header, isFieldLabel)

    fun agreedAmount(
        lines: List<LocalOcrLine>,
        primaryLabel: Regex,
        fallbackLabel: Regex?,
        header: Long?,
        isFieldLabel: (String) -> Boolean,
    ): Long? {
        val primary = labeledValues(lines, primaryLabel, isFieldLabel).mapNotNull(::readMoney).distinct()
        val labeled = if (primary.isNotEmpty() || fallbackLabel == null) {
            primary
        } else {
            labeledValues(lines, fallbackLabel, isFieldLabel).mapNotNull(::readMoney).distinct()
        }
        if (labeled.size > 1) return null
        val value = labeled.singleOrNull()
        return if (value != null && header != null && value != header) null else value ?: header
    }

    fun labeledValues(
        lines: List<LocalOcrLine>,
        label: Regex,
        isFieldLabel: (String) -> Boolean,
    ): List<String> = lines.flatMapIndexed { index, line ->
        val compactText = line.text.replace(" ", "")
        val match = label.find(compactText) ?: return@flatMapIndexed emptyList()
        val remainder = compactText.substring(match.range.last + 1).trim(' ', ':', '：')
        if (remainder.isNotEmpty()) return@flatMapIndexed listOf(remainder)
        val geometric = line.bottom > line.top && line.right > line.left
        if (geometric) {
            val h = line.bottom - line.top
            val sameRow = lines.filter { it !== line && it.left >= line.right - h && sameRowVertically(line, it) }
                .sortedBy { it.left }.joinToString(" ") { it.text }
            if (sameRow.isNotBlank()) return@flatMapIndexed listOf(sameRow)
            val below = lines.filter {
                it.top >= line.bottom && it.top - line.bottom <= h * 1.8 && abs(it.left - line.left) <= h * 2
            }.minByOrNull { it.top }
            if (below != null && !isFieldLabel(below.text)) return@flatMapIndexed listOf(below.text)
        } else {
            lines.getOrNull(index + 1)?.takeIf { !isFieldLabel(it.text) }?.let { return@flatMapIndexed listOf(it.text) }
        }
        emptyList()
    }

    fun readMoney(value: String): Long? {
        val input = normalize(value).replace('−', '-').trim()
            .replace("人民币", "").replace("RMB", "").replace("CNY", "").trim()
            .replaceFirst(ocrCurrencyY, "¥")
            .replace(amountDecorations, "")
            .replace(trailingFractionZeros, "$1")
            .trim().trimEnd('>', '〉', '›', '》', '→', '⌃', '∧', 'へ', '~', '^', '⌄', '∨', 'v', 'V').trim()
        val matches = number.findAll(input).toList()
        if (matches.size != 1) return null
        val m = matches.single()
        if (input.substring(0, m.range.first).any { !it.isWhitespace() && it !in "¥+-:：(" } ||
            input.substring(m.range.last + 1).any { !it.isWhitespace() && it !in "元)" }
        ) return null
        return Money.parseCents(m.value)
    }

    fun headerAmount(lines: List<LocalOcrLine>, width: Int, height: Int): Pair<LocalOcrLine, Long>? {
        val prominent = prominentHeaderCandidates(lines, width, height)
        if (prominent.map { it.second }.distinct().size != 1) return null
        return prominent.maxWith(
            compareBy<Triple<LocalOcrLine, Long, Int>> { it.third }
                .thenByDescending { it.first.top }
                .thenByDescending { it.first.left },
        ).let { it.first to it.second }
    }

    fun hasConflictingProminentHeaderAmounts(lines: List<LocalOcrLine>, width: Int, height: Int): Boolean =
        prominentHeaderCandidates(lines, width, height).map { it.second }.distinct().size > 1

    private fun prominentHeaderCandidates(
        lines: List<LocalOcrLine>,
        width: Int,
        height: Int,
    ): List<Triple<LocalOcrLine, Long, Int>> {
        val candidates = lines.mapIndexedNotNull { index, line ->
            if (isIgnoredHeaderMoneyLine(line.text)) return@mapIndexedNotNull null
            fun isDepositCopy(t: String) =
                t.contains("存入余额") || t.contains("转入余额") || t.contains("存入零钱") || t.contains("存入你的零钱")
            if (line.bottom > line.top) {
                val cy = (line.top + line.bottom) / 2.0
                val lineH = (line.bottom - line.top).coerceAtLeast(1)
                val excludedLabel = lines.any { other ->
                    if (other === line || isDepositCopy(other.text) || !isIgnoredHeaderMoneyLine(other.text)) {
                        return@any false
                    }
                    val otherH = (other.bottom - other.top).coerceAtLeast(1)
                    val sameRowLeft = other.right <= line.left + 12 &&
                        abs((other.top + other.bottom) / 2.0 - cy) <= maxOf(lineH, otherH) * 0.65
                    val directlyAboveLabel = other.bottom <= line.top + 8 &&
                        (line.top - other.bottom) <= maxOf(lineH, otherH) * 1.4 &&
                        minOf(other.right, line.right) >= maxOf(other.left, line.left) - maxOf(lineH, otherH) &&
                        PlatformAmountMatcher.amounts(other.text).isEmpty() &&
                        readMoney(other.text) == null
                    sameRowLeft || directlyAboveLabel
                }
                if (excludedLabel) return@mapIndexedNotNull null
            } else if (index > 0 && isIgnoredHeaderMoneyLine(lines[index - 1].text) &&
                !isDepositCopy(lines[index - 1].text) &&
                readMoney(lines[index - 1].text) == null
            ) {
                return@mapIndexedNotNull null
            }
            val cents = readMoney(line.text)?.takeIf { it > 0 } ?: return@mapIndexedNotNull null
            val decorated = currencyDecoration.containsMatchIn(line.text) ||
                ocrCurrencyY.containsMatchIn(normalize(line.text).replace('−', '-').trim())
            val size = line.bottom - line.top
            val inHeader = height > 0 && line.top in (height * 0.08).toInt()..(height * 0.6).toInt()
            val centered = width <= 0 || (line.left + line.right) / 2.0 in width * 0.15..width * 0.85
            if (!decorated && !(inHeader && centered && size >= width * 0.04 && line.text.contains('.'))) {
                return@mapIndexedNotNull null
            }
            Triple(line, cents, size)
        }
        if (candidates.isEmpty()) return emptyList()
        val maxHeight = candidates.maxOf { it.third }
        return if (maxHeight > 0) candidates.filter { it.third >= maxHeight * 0.8 } else candidates
    }
}

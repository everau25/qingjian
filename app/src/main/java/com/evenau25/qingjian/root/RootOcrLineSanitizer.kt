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
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.OcrLineGeometry
import com.evenau25.qingjian.core.OcrTextLexicon

/**
 * Pure OCR-to-`PaymentPageDetector` sanitizer for full-screen `su screencap -p` output.
 * Always evaluate `CapturePrivacy.sensitive` on the RAW OCR lines BEFORE calling this helper.
 */
object RootOcrLineSanitizer {
    const val TOP_STATUS_BAR_RATIO = 0.065
    const val BOTTOM_NAV_BAR_RATIO = 0.94

    private val LEADING_GLYPH_PREFIX = Regex("^[✓√✔✅☑●○◉◎•·◆◇■□★☆⏱⏰⌛🕒vV>〉›》＞»→\\s]+")
    private val TRAILING_STATUS_PUNCT = Regex("[!！。.,，>〉›》＞»→⟩\\s]+$")
    private val REST_LEADING_ARROW_OR_SEP = Regex("^[>〉›》＞»→⟩|｜·•。\\s]+")
    private val SAFE_STATUS_BOUNDARY = Regex("^(?:$|\\s|[!！。.,，:：>〉›》＞»→⟩(（|｜·•])")

    private val WALLET_AND_BANK_STATUSES = listOf(
        "碰一下支付成功", "碰一下付款成功", "碰一下支付完成",
        "支付成功", "付款成功", "转账成功", "汇款成功", "交易成功",
        "支付完成", "付款完成", "转账完成", "交易完成",
        "跨行转账已受理", "转账已受理", "汇款已受理", "缴费成功", "还款成功",
        "对方已收钱", "对方已收款", "已被接收",
        "你已收钱", "你已收款", "你己收钱", "你己收款",
        "已收钱", "已收款", "己收钱", "己收款",
        "收款成功", "收钱成功", "到账成功",
        "二维码收款到账", "微信收款到账", "支付宝收款到账", "支付宝到账", "收款到账", "入账成功", "已到账",
    )

    private val KNOWN_STATUS_PREFIX: Regex by lazy {
        val all = (
            OcrTextLexicon.ECOMMERCE_SUCCESS_STATUSES +
                OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES +
                OcrTextLexicon.MEITUAN_POST_CASHIER_STATUSES +
                WALLET_AND_BANK_STATUSES
            ).distinct().sortedByDescending { it.length }
        Regex("^(${all.joinToString("|", transform = Regex::escape)})(.*)$")
    }

    private val INCOME_STATUSES = setOf(
        "你已收钱", "你已收款", "你己收钱", "你己收款",
        "已收钱", "已收款", "己收钱", "己收款",
        "收款成功", "收钱成功", "到账成功",
        "二维码收款到账", "微信收款到账", "支付宝收款到账", "支付宝到账", "收款到账", "入账成功", "已到账",
    )

    private val OUTGOING_AWAITING_STATUS = OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_STATUS

    private fun stripLeadingDecorations(text: String): String = text
        .replace(OcrTextLexicon.STATUS_LEADING_DECORATIONS, "")
        .replace(LEADING_GLYPH_PREFIX, "")
        .replace(OcrTextLexicon.STATUS_LEADING_DECORATIONS, "")

    private fun stripTrailingDecorations(text: String): String = text
        .replace(OcrTextLexicon.STATUS_TRAILING_DECORATIONS, "")
        .replace(TRAILING_STATUS_PUNCT, "")
        .replace(OcrTextLexicon.STATUS_TRAILING_DECORATIONS, "")

    /**
     * Prepares full-screen OCR boxes for `PaymentPageDetector.detect`:
     * 1. Drops top status-bar (`bottom <= 0.065 * H`) and bottom nav-bar (`top >= 0.94 * H`) boxes.
     * 2. Merges split currency symbols / decimal tails and same-row amount labels.
     * 3. Trims leading icons and trailing arrows on known status lines while NEVER splitting
     *    promotional copy (`下单成功立减5元`, `支付成功后发货`) into fake standalone statuses.
     */
    fun prepareForDetector(
        lines: List<LocalOcrLine>,
        imageWidth: Int,
        imageHeight: Int,
    ): List<String> {
        if (lines.isEmpty()) return emptyList()

        val filtered = if (imageHeight > 0) {
            val topCutoff = imageHeight * TOP_STATUS_BAR_RATIO
            val bottomCutoff = imageHeight * BOTTOM_NAV_BAR_RATIO
            lines.filter { line ->
                val hasBox = line.bottom > line.top && line.right > line.left
                if (!hasBox) true else line.bottom > topCutoff && line.top < bottomCutoff
            }
        } else {
            lines
        }

        val currencyMerged = OcrLineGeometry.mergeSplitCurrencyLines(
            lines = filtered,
            imageWidth = imageWidth,
            allowMisreadY = true,
            maxGapMultiplier = 3.0,
            verticalToleranceRatio = 0.85,
            allowLeftOverlapRatio = 0.6,
            allowYuanSuffix = true,
            requireNonGeometricNextWithoutBox = false,
        )
        val mergedTexts = OcrLineGeometry.mergeSameRowAmountLabels(
            lines = currencyMerged,
            imageWidth = imageWidth,
        ).mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }

        val result = ArrayList<String>(mergedTexts.size + 2)
        for (raw in mergedTexts) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val strippedLeading = stripLeadingDecorations(trimmed)
            val statusMatch = KNOWN_STATUS_PREFIX.matchEntire(strippedLeading)
            if (statusMatch != null) {
                val status = statusMatch.groupValues[1]
                val rawRest = statusMatch.groupValues[2]
                val isIncome = status in INCOME_STATUSES
                if (!isIncome && !SAFE_STATUS_BOUNDARY.containsMatchIn(rawRest)) {
                    result.add(trimmed)
                } else {
                    val rest = stripTrailingDecorations(rawRest.trim())
                    when {
                        rest.isEmpty() -> result.add(status)
                        isIncome -> {
                            result.add(status)
                            val cleanDetail = rest.trimStart('，', ',', ':', '：', '。', '!', '！', ' ').trim()
                            if (cleanDetail.isNotEmpty()) result.add(cleanDetail)
                        }
                        rest.startsWith("，") || rest.startsWith(",") ||
                            rest.startsWith(":") || rest.startsWith("：") -> {
                            result.add(status + rest)
                        }
                        else -> {
                            val cleanRest = rest.replace(REST_LEADING_ARROW_OR_SEP, "").trim()
                            result.add(status)
                            if (cleanRest.isNotEmpty()) result.add(cleanRest)
                        }
                    }
                }
            } else {
                val cleanOutgoing = stripTrailingDecorations(strippedLeading)
                if (OUTGOING_AWAITING_STATUS.matches(cleanOutgoing)) {
                    result.add(cleanOutgoing)
                } else {
                    result.add(trimmed)
                }
            }
        }
        return result
    }
}

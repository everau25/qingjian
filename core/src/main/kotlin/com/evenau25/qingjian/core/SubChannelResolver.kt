/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

/**
 * High-frequency credit / wealth sub-channels that carry no 4-digit bank card tail
 * (e.g. 花呗 / 余额宝 / 零钱通 / 微信分付 / 京东白条 / 美团月付 / 抖音月付).
 */
enum class PaymentSubChannel(
    val channelKey: String,
    val label: String,
    val aliases: List<String>,
    val preferLiability: Boolean,
) {
    HUABEI(
        channelKey = "huabei",
        label = "花呗",
        aliases = listOf("蚂蚁花呗", "花呗分期", "花呗"),
        preferLiability = true,
    ),
    YUEBAO(
        channelKey = "yuebao",
        label = "余额宝",
        aliases = listOf("余额宝"),
        preferLiability = false,
    ),
    LINGQIANTONG(
        channelKey = "lingqiantong",
        label = "零钱通",
        aliases = listOf("零钱通"),
        preferLiability = false,
    ),
    FENFU(
        channelKey = "fenfu",
        label = "微信分付",
        aliases = listOf("微信分付", "分付"),
        preferLiability = true,
    ),
    BAITIAO(
        channelKey = "baitiao",
        label = "京东白条",
        aliases = listOf("京东白条", "白条支付", "白条"),
        preferLiability = true,
    ),
    MEITUAN_YUEFU(
        channelKey = "meituan_yuefu",
        label = "美团月付",
        aliases = listOf("美团月付"),
        preferLiability = true,
    ),
    DOUYIN_YUEFU(
        channelKey = "douyin_yuefu",
        label = "抖音月付",
        aliases = listOf("抖音月付"),
        preferLiability = true,
    ),
    ;

    companion object {
        val allChannelKeys: Set<String> = entries.mapTo(LinkedHashSet()) { it.channelKey }
    }
}

/**
 * Extracts explicit non-tail payment sub-channels from OCR payment-method rows or wallet
 * notifications while strictly ignoring promotional banners (e.g. `花呗立减`, `月付福利`).
 */
object SubChannelResolver {
    private val explicitMethodLabelRegex = Regex(
        "(?:支付方式|付款方式|扣款方式|本单使用|扣款账户|付款账户|支付渠道)[：:\\s]",
    )
    private val labelOnlyHeaders = setOf("支付方式", "付款方式", "扣款方式", "扣款账户", "付款账户", "支付渠道", "本单使用")
    private val fallbackActionCueRegex = Regex(
        "支付|付款|扣款|扣费|支出|消费|使用|转出|免密|自动扣款|快捷支付",
    )
    private val promoNoiseRegex = Regex(
        "立减|福利|奖励|开通|最高减|随机减|优惠券|优惠|红包|体验金|免费领|领券|待领|可领取|免息券|提额|账单已出|应还金额|待还|账单|额度提升|推荐|广告|收益|年化|抵扣|现金券|活动",
    )
    private val explicitWalletBalanceRegex = Regex(
        "(?:账户|支付宝)?余额(?!宝|不足|查询)|(?:微信)?零钱(?!通|明细|余额)",
    )

    val allChannelKeys: Set<String> = PaymentSubChannel.allChannelKeys

    /**
     * Single source of truth for detecting whether raw text or account metadata explicitly proves
     * a non-bank payment method (wallet balance `余额`/`零钱` in an explicit payment-method row,
     * or a credit/wealth sub-channel such as `花呗`/`余额宝`/`零钱通`/`白条`).
     *
     * Never triggers on default wallet account names (`支付宝`/`微信`/`微信零钱`), bound bank
     * cards, or promotional banners.
     */
    fun hasExplicitNonBankMethod(
        rawText: String,
        accountName: String = "",
        accountNote: String = "",
    ): Boolean = hasExplicitWalletBalanceMethod(rawText) ||
        extract(rawText) != null ||
        hasSubChannelAlias(accountName, accountNote)

    /**
     * Returns true when any non-blank metadata field (e.g. account name or note) contains an
     * explicit non-bank sub-channel alias ([PaymentSubChannel.aliases]).
     */
    fun hasSubChannelAlias(vararg fields: String): Boolean =
        fields.any { field ->
            if (field.isBlank()) {
                false
            } else {
                val normalized = normalize(field)
                PaymentSubChannel.entries.any { sub -> sub.aliases.any(normalized::contains) }
            }
        }

    /**
     * Returns true ONLY when an explicit payment-method row in raw OCR (`支付方式：...` / `付款方式\n...`)
     * proves payment came from wallet balance (`余额` / `零钱`) rather than a bound bank card.
     * Never triggers on default account names (`"支付宝"` / `"微信"`).
     */
    fun hasExplicitWalletBalanceMethod(rawText: String): Boolean {
        if (rawText.isBlank()) return false
        val lines = normalize(rawText).lines().map(String::trim).filter(String::isNotEmpty)
        if (lines.isEmpty()) return false
        for (i in lines.indices) {
            val line = lines[i]
            val prevIsHeader = i > 0 && lines[i - 1].trimEnd(':', '：') in labelOnlyHeaders
            val isMethodRow = prevIsHeader || explicitMethodLabelRegex.containsMatchIn(line)
            if (!isMethodRow) continue
            val valuePart = if (prevIsHeader) line else line.replaceFirst(explicitMethodLabelRegex, "").trim()
            if (valuePart.isNotEmpty() && !promoNoiseRegex.containsMatchIn(valuePart) &&
                explicitWalletBalanceRegex.containsMatchIn(valuePart)
            ) {
                return true
            }
        }
        return false
    }

    fun extract(rawText: String): PaymentSubChannel? {
        if (rawText.isBlank()) return null
        val normalized = normalize(rawText)
        val lines = normalized.lines().map(String::trim).filter(String::isNotEmpty)
        if (lines.isEmpty()) return null

        // Tier 1: explicit payment-method rows ("支付方式：...", "付款方式\n...") take strict precedence.
        // If explicit payment-method rows are present (e.g. "支付方式：微信支付"), NEVER fall back to
        // banners or merchant names elsewhere on the screen.
        val explicitMethodLines = ArrayList<String>(4)
        for (i in lines.indices) {
            val line = lines[i]
            val prevIsHeader = i > 0 && lines[i - 1].trimEnd(':', '：') in labelOnlyHeaders
            if (prevIsHeader || explicitMethodLabelRegex.containsMatchIn(line)) {
                explicitMethodLines.add(line)
            }
        }
        if (explicitMethodLines.isNotEmpty()) {
            return matchSubChannel(explicitMethodLines)
        }

        // Tier 2: short notifications / pages without an explicit payment-method header; require
        // zero promo/yield noise and either an exact sub-channel line or an explicit payment action verb
        // so store names (e.g. "白条鱼烤鱼店") never hijack routing.
        val fallbackLines = ArrayList<String>(4)
        for (line in lines) {
            if (promoNoiseRegex.containsMatchIn(line)) continue
            val matchedSub = PaymentSubChannel.entries.firstOrNull { sub -> sub.aliases.any(line::contains) }
                ?: continue
            val compact = line.filterNot(Char::isWhitespace)
            val isExactOrAction = matchedSub.aliases.any { compact == it } ||
                fallbackActionCueRegex.containsMatchIn(compact)
            if (isExactOrAction) {
                fallbackLines.add(line)
            }
        }
        if (fallbackLines.isEmpty()) return null
        return matchSubChannel(fallbackLines)
    }

    private fun matchSubChannel(lines: List<String>): PaymentSubChannel? {
        for (line in lines) {
            for (sub in PaymentSubChannel.entries) {
                if (sub.aliases.any(line::contains)) {
                    return sub
                }
            }
        }
        return null
    }
}

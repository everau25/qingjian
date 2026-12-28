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
package com.evenau25.qingjian.core.platforms

import com.evenau25.qingjian.core.Money

/**
 * Shared amount, fee/promotion filter, and transaction-ID extraction primitives
 * used across all 11 [PaymentPlatformRule] implementations.
 */
internal object PlatformAmountMatcher {
    val transactionLabels = listOf(
        "交易单号", "转账单号", "支付宝交易号", "交易号", "拼多多订单编号", "拼多多订单号", "订单编号", "订单号",
        "交易流水号", "转账流水号", "业务流水号", "流水号",
    )

    val strictActualPaidLabels = listOf(
        "实付款", "实付金额", "合计实付", "实付合计", "订单实付", "实际付款", "实际支付", "实际扣款", "已付金额", "实付",
    )

    val genericAmountLabels = listOf(
        "支付金额", "付款金额", "转账金额", "汇款金额", "交易金额", "缴费金额", "还款金额",
        "收款金额", "到账金额", "入账金额", "已支付", "已付款",
    )

    val actualAmountLabels = strictActualPaidLabels + genericAmountLabels

    val promotionLabels = listOf(
        "领取", "领券", "优惠券", "代金券", "抵扣券", "消费券", "立减金", "红包", "积分", "返现", "立减", "满减",
        "随机减", "随机立减", "补贴", "优惠金额", "已优惠", "商户优惠", "优惠", "折扣", "消费金", "抵扣",
        "碰一下立减", "碰一下红包", "碰一下优惠", "碰一下立免", "碰一下随机减", "碰一下免单",
        "原价", "已省", "共省", "免单", "金币", "膨胀", "花呗额度", "花呗立减", "花呗分期", "花呗红包", "每期",
        "免息", "集分宝", "笔笔攒", "余额宝收益", "余额宝体验金",
        "手续费", "服务费", "卡内余额", "可用余额", "账户余额", "限额", "日限额",
        "余额", "剩余", "可用额度", "额度", "零钱通", "收益率", "年化", "收益", "每日", "每天",
        "奖励", "最多", "最高", "订单金额",
        "今日收款", "共计", "累计", "共收款", "今日合计", "总计", "累计收款",
        "配送费", "打包费", "包装费", "餐盒费", "餐具费", "冷链费", "保温袋", "运费险",
        "商品总价", "商品金额", "商品小计", "已减", "共减", "减免", "神券", "美团神券", "超级吃货卡", "吃货卡", "吃货豆",
        "准时宝", "慢必赔", "食安险", "放心吃", "起送", "预计省", "约省", "立省", "可省", "再省",
        "换购", "加价购", "凑单", "券后", "到手价", "划线价", "参考价", "预估", "津贴", "预计送达",
        "全额返", "拼单返", "领现金", "瓜分", "现金奖励", "支付奖励", "限时奖励", "今日下单奖励",
        "月付福利", "立得", "可抵扣", "待领", "可领取", "下次支付", "无门槛", "现金券",
        "抽免单", "得红包", "拆红包", "免费领",
        "支付券", "元包邮", "首单价", "全网热销", "大促价", "已拼", "已售",
    )

    val nonTransactionPrecedingCues = listOf(
        "余额", "剩余", "可用额度", "零钱通", "年化", "收益", "手续费", "服务费", "限额", "日限额",
        "奖励", "最多", "最高", "订单金额",
        "优惠金额", "已优惠", "商户优惠", "立减", "满减", "随机减", "随机立减", "红包", "抵扣", "消费金",
        "碰一下立减", "碰一下红包", "碰一下优惠", "碰一下立免", "碰一下随机减", "碰一下免单",
        "集分宝", "原价", "已省", "共省", "笔笔攒", "花呗额度", "余额宝收益",
        "今日收款", "共计", "累计", "共收款", "今日合计", "总计", "累计收款",
        "配送费", "打包费", "包装费", "餐盒费", "餐具费", "冷链费", "保温袋", "运费险",
        "商品总价", "商品金额", "商品小计", "已减", "共减", "减免", "神券", "美团神券", "超级吃货卡", "吃货卡", "吃货豆",
        "准时宝", "慢必赔", "食安险", "放心吃", "起送", "预计省", "约省", "立省", "可省", "再省",
        "换购", "加价购", "凑单", "券后", "到手价", "划线价", "参考价", "预估", "津贴", "预计送达",
        "全额返", "拼单返", "领现金", "瓜分", "现金奖励", "支付奖励", "限时奖励", "今日下单奖励",
        "月付福利", "立得", "可抵扣", "待领", "可领取", "下次支付", "无门槛", "现金券",
        "抽免单", "得红包", "拆红包", "免费领",
        "支付券", "元包邮", "首单价", "全网热销", "大促价", "已拼", "已售",
    )

    val nonFreeShippingFee = Regex("(?<!免)运费")
    val fullReductionPattern = Regex("满[0-9.,]+减[0-9.,]+")
    private val promoUpsellPattern = Regex("开通.{0,8}(?:支付|白条|月付|免密|会员)|开会员")
    private val idPattern = Regex("[0-9A-Za-z][0-9A-Za-z_-]{15,63}")
    private val bareAmount = Regex("[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2}")
    private val ocrCurrencyGlyphAmount = Regex("^[¥Y][+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})$")
    private val currencyAmount = Regex(
        "[¥][+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)(?![0-9.])|" +
            "(?<![0-9.,])((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元",
    )
    private val labeledCurrencyAmount = Regex(
        "^(?:人民币|RMB|CNY)?(?:¥[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|" +
            "Y[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})元?|" +
            "[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元)(?![0-9.])",
    )
    private val labeledBareAmount = Regex("^[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)$")
    private val labeledTrailingDecorations = Regex(
        "(?:[（(](?:免运费|含配送费|免配送费|含打包费|含餐盒费|含运费|已含配送费|已含运费)[）)]|" +
            "(?:价格|优惠|费用|账单|查看)?明细[>〉›》→]?|[>〉›》＞»→⟩?？~^vV∨⌄])+$",
    )
    private const val INLINE_AMT_BODY = "(?:人民币|RMB|CNY)?(?:¥[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|Y[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})元?|[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元)(?![0-9.])"
    private val inlineStrictActualAmountRegex = Regex(
        "(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满]))[：:]?$INLINE_AMT_BODY",
    )
    private val trailingStrictActualLabelRegex = Regex(
        "(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满]))[：:]?$",
    )
    private val inlineGenericAmountRegex = Regex(
        "(?:支付金额|付款金额|转账金额|汇款金额|交易金额|缴费金额|还款金额|收款金额|到账金额|入账金额|已支付|已付款|在线支付)[：:]?$INLINE_AMT_BODY",
    )
    private val trailingGenericAmountLabelRegex = Regex(
        "(?:支付金额|付款金额|转账金额|汇款金额|交易金额|缴费金额|还款金额|收款金额|到账金额|入账金额|已支付|已付款)[：:]?$",
    )
    private val ecommerceSummaryPrefix = Regex(
        "^(?:(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?:合计|小计))[：:]?",
    )
    private val inlineEcommerceSummaryRegex = Regex(
        "(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?:合计|小计)[：:]?$INLINE_AMT_BODY",
    )
    private val trailingEcommerceSummaryRegex = Regex(
        "(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?:合计|小计)[：:]?$",
    )
    private val qrArrivalInlineAmount = Regex(
        "(?:(?:微信|支付宝|二维码|收钱码|商家)?(?:收款|收钱)?到账|(?:你?[已己]|成功)收[款钱]|向你付款)[：:]?[¥+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?(?![0-9.])",
    )
    private val inlineSuccessAnchoredAmount = Regex(
        "(?:订单已付款成功|订单支付成功|订单已支付|付款已成功|支付成功|付款成功|支付完成|付款完成|交易成功|购买成功|下单成功)[：:]?(?:人民币|RMB|CNY)?(?:¥[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|Y[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})元?|([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?元)(?![0-9.])",
    )
    private val standaloneSuccessAnchor = setOf(
        "订单已付款成功", "订单支付成功", "订单已支付", "付款已成功", "支付成功", "付款成功", "支付完成", "付款完成", "交易成功", "购买成功", "下单成功",
    )
    private val channelPaidFuturePromoReject = Regex(
        "开通|领券|领取|去领|点击领|立即领|免费领|待领|可领|可领取|补贴|支付券|优惠券|代金券|抵扣券|消费券|现金券|立减金|" +
            "返现|拼单返|全额返|抽免单|抽奖|开会员|享[0-9.]+折|元包邮|无门槛|首单价|全网热销|大促价|已拼|已售|" +
            "最高|最多|下次|下笔|立省|预计省|约省|可省|再省|余额|手续费|服务费|限额",
    )
    private val inlineChannelPaidRegex = Regex(
        "(?<!开通)(?:京东白条|京东|白条|小金库|云闪付|多多|抖音|美团|支付宝|微信)支付[：:]?$INLINE_AMT_BODY" +
            "(?=$|[,，;；、|｜)）(（]|共优惠|已优惠|共省|已省|共减|已减|优惠|立减)",
    )
    private val paymentMethodLabels = setOf("支付方式", "付款方式")

    fun matchingLabelFrom(text: String, labels: List<String>): String? {
        if (text.startsWith("实付价") || text.startsWith("实付满")) return null
        return labels.firstOrNull { label ->
            text.startsWith(label) && !(label == "实付" && (text.startsWith("实付价") || text.startsWith("实付满")))
        }
    }

    fun matchingActualAmountLabel(text: String): String? = matchingLabelFrom(text, actualAmountLabels)

    fun containsActualAmountLabel(text: String): Boolean {
        val scrubbed = text.replace("实付价", "").replace("实付满", "")
        return actualAmountLabels.any(scrubbed::contains) || extractChannelPaidAmounts(listOf(text)).isNotEmpty()
    }

    /**
     * Extracts inline channel-paid actual amounts paired with optional applied discounts
     * (e.g. JD `京东支付¥19.67，共优惠¥1.23`), rejecting promotional copy such as `开通京东支付¥0.01`
     * or `微信支付1元领券`.
     */
    fun extractChannelPaidAmounts(texts: List<String>): List<Long> = texts.flatMap { text ->
        val compact = text.filterNot(Char::isWhitespace)
        if (compact.isEmpty() || channelPaidFuturePromoReject.containsMatchIn(compact)) {
            emptyList()
        } else {
            inlineChannelPaidRegex.findAll(compact).mapNotNull { match ->
                val raw = match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }
                Money.parseCents(raw)?.takeIf { it > 0L }
            }.toList()
        }
    }.distinct()

    fun isPromotionOrFeeLine(text: String): Boolean =
        (promotionLabels.any(text::contains) ||
            fullReductionPattern.containsMatchIn(text) ||
            nonFreeShippingFee.containsMatchIn(text) ||
            promoUpsellPattern.containsMatchIn(text)) &&
            !containsActualAmountLabel(text)

    fun parseLabeledAmount(remainder: String): List<Long> {
        if (remainder.isEmpty()) return emptyList()
        val match = labeledCurrencyAmount.find(remainder)
        if (match != null) {
            val raw = match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }
            return listOfNotNull(Money.parseCents(raw))
        }
        val cleaned = remainder.replace(labeledTrailingDecorations, "")
        val bare = labeledBareAmount.matchEntire(cleaned)?.groupValues?.get(1) ?: return emptyList()
        return listOfNotNull(Money.parseCents(bare))
    }

    /**
     * Strictly two-tiered amount extraction:
     * - Tier 1: explicit actual-paid labels (`实付款`/`实付金额`/`实际支付`/`实付` etc.).
     * - Tier 2: fallback general labels (`付款金额`/`交易金额`/`支付金额` etc.) only when Tier 1 is empty.
     */
    fun extractActualAmounts(texts: List<String>): List<Long> {
        val tier1 = extractByLabelTier(
            texts = texts,
            labels = strictActualPaidLabels,
            inlineRegex = inlineStrictActualAmountRegex,
            trailingRegex = trailingStrictActualLabelRegex,
            includeOnlinePay = false,
        )
        if (tier1.isNotEmpty()) return tier1
        val tier2 = extractByLabelTier(
            texts = texts,
            labels = genericAmountLabels,
            inlineRegex = inlineGenericAmountRegex,
            trailingRegex = trailingGenericAmountLabelRegex,
            includeOnlinePay = true,
        )
        return if (tier2.isNotEmpty()) tier2 else extractChannelPaidAmounts(texts)
    }

    private fun extractByLabelTier(
        texts: List<String>,
        labels: List<String>,
        inlineRegex: Regex,
        trailingRegex: Regex,
        includeOnlinePay: Boolean,
    ): List<Long> = texts.flatMapIndexed { index, text ->
        val found = mutableListOf<Long>()
        val prefixLabel = matchingLabelFrom(text, labels)
        if (prefixLabel != null) {
            val remainder = text.removePrefix(prefixLabel).trimStart(':', '：')
            val own = parseLabeledAmount(remainder)
            when {
                own.isNotEmpty() -> found += own
                remainder.isEmpty() -> {
                    val next = texts.getOrNull(index + 1).orEmpty()
                    if (!isPromotionOrFeeLine(next)) found += parseLabeledAmount(next)
                }
            }
        } else if (includeOnlinePay && text.trimEnd(':', '：') == "在线支付") {
            val prev = if (index > 0) texts[index - 1].trimEnd(':', '：') else ""
            if (prev !in paymentMethodLabels) {
                val next = texts.getOrNull(index + 1).orEmpty()
                if (!isPromotionOrFeeLine(next)) found += parseLabeledAmount(next)
            }
        }
        if (found.isEmpty()) {
            inlineRegex.findAll(text).forEach { match ->
                val raw = match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }
                Money.parseCents(raw)?.let { found += it }
            }
        }
        if (found.isEmpty() && trailingRegex.containsMatchIn(text)) {
            val next = texts.getOrNull(index + 1).orEmpty()
            if (!isPromotionOrFeeLine(next)) found += parseLabeledAmount(next)
        }
        found
    }.distinct()

    fun extractEcommerceSummaryAmounts(texts: List<String>): List<Long> = texts.flatMapIndexed { index, text ->
        val found = mutableListOf<Long>()
        val prefixMatch = ecommerceSummaryPrefix.find(text)
        if (prefixMatch != null) {
            val remainder = text.substring(prefixMatch.range.last + 1).trimStart(':', '：')
            val own = parseLabeledAmount(remainder)
            when {
                own.isNotEmpty() -> found += own
                remainder.isEmpty() -> {
                    val next = texts.getOrNull(index + 1).orEmpty()
                    if (!isPromotionOrFeeLine(next)) found += parseLabeledAmount(next)
                }
            }
        }
        if (found.isEmpty()) {
            inlineEcommerceSummaryRegex.findAll(text).forEach { match ->
                val raw = match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }
                Money.parseCents(raw)?.let { found += it }
            }
        }
        if (found.isEmpty() && trailingEcommerceSummaryRegex.containsMatchIn(text)) {
            val next = texts.getOrNull(index + 1).orEmpty()
            if (!isPromotionOrFeeLine(next)) found += parseLabeledAmount(next)
        }
        found
    }.distinct()

    fun extractQrArrivalAmounts(texts: List<String>): List<Long> = texts.flatMap { text ->
        qrArrivalInlineAmount.findAll(text).mapNotNull { Money.parseCents(it.groupValues[1]) }.toList()
    }.distinct()

    /**
     * Extracts an unambiguous payment amount anchored directly on or immediately below an
     * explicit success line (e.g. PDD `NewPageMaskActivity` popups with coupon clutter below).
     */
    fun extractSuccessAnchoredAmounts(texts: List<String>): List<Long> = texts.flatMapIndexed { index, text ->
        val found = mutableListOf<Long>()
        inlineSuccessAnchoredAmount.findAll(text).forEach { m ->
            val raw = m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }
            Money.parseCents(raw)?.let { found += it }
        }
        val cleanedAnchor = PlatformDetectionSupport.cleanStatusLine(text).replace(PlatformDetectionSupport.whitespace, "")
        if (found.isEmpty() && cleanedAnchor in standaloneSuccessAnchor) {
            val next = texts.getOrNull(index + 1).orEmpty()
            if (next.isNotEmpty() && !isPromotionOrFeeLine(next)) {
                found += parseLabeledAmount(next)
            }
        }
        found
    }.distinct()

    fun selectSingleAmount(texts: List<String>, actualAmounts: List<Long>): List<Long> {
        val allAmounts = texts.filterIndexed { index, text ->
            val promoOrBalance = isPromotionOrFeeLine(text)
            val prev = if (index > 0) texts[index - 1] else ""
            val isDepositCopy = prev.contains("存入余额") || prev.contains("转入余额") ||
                prev.contains("存入零钱") || prev.contains("存入你的零钱")
            val precededByBalanceLabel = index > 0 &&
                !isDepositCopy &&
                (nonTransactionPrecedingCues.any(prev::contains) || nonFreeShippingFee.containsMatchIn(prev)) &&
                amounts(prev).isEmpty() &&
                !containsActualAmountLabel(prev) &&
                !containsActualAmountLabel(text)
            !promoOrBalance && !precededByBalanceLabel
        }.flatMap(::amounts).distinct()
        return if (actualAmounts.isNotEmpty()) actualAmounts else allAmounts
    }

    fun amounts(text: String): List<Long> {
        val glyphMatch = ocrCurrencyGlyphAmount.matchEntire(text)
        val rawTokens = when {
            bareAmount.matches(text) -> listOf(text.trimStart('+', '-', '−'))
            glyphMatch != null -> listOf(glyphMatch.groupValues[1])
            else -> currencyAmount.findAll(text).map { it.groupValues[1].ifBlank { it.groupValues[2] } }.toList()
        }
        return rawTokens.mapNotNull(Money::parseCents)
    }

    fun transactionId(texts: List<String>): String? = texts.firstNotNullOfOrNull { text ->
        transactionLabels.firstNotNullOfOrNull { label ->
            if (!text.startsWith(label)) null
            else text.removePrefix(label).trimStart(':', '：').takeIf(idPattern::matches)
        }
    } ?: texts.indices.firstNotNullOfOrNull { index ->
        if (texts[index].trimEnd(':', '：') !in transactionLabels) null
        else texts.getOrNull(index + 1)?.takeIf(idPattern::matches)
    }
}

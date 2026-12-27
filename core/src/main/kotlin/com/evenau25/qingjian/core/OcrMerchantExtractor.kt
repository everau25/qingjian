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

import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.core.platforms.PlatformAmountMatcher
import com.evenau25.qingjian.core.platforms.TaobaoPlatformRule
import kotlin.math.abs

/**
 * Geometric and lexicon-guided merchant & category extraction helper for [LocalOcrBillParser].
 * All layout thresholds are scale- and translation-invariant relative to the OCR bitmap dimensions.
 */
internal object OcrMerchantExtractor {
    private val taobaoFlashBadgeLead = Regex("^(?:(?:淘宝)?闪购|爆品团|神抢手|小时达)")
    private val taobaoFlashBadgeOnly = Regex(
        "^(?:(?:淘宝)?闪购|饿了么|小时达|爆品团|神抢手|特价团|超值团)(?:[\\s·•.｜|/-]+(?:(?:淘宝)?闪购|饿了么|小时达|爆品团|神抢手|特价团|超值团))*$",
    )
    private val taobaoFlashBadgePrefix = Regex(
        "^(?:(?:(?:淘宝)?闪购|饿了么|小时达|爆品团|神抢手|特价团|超值团)[\\s·•.｜|/-]*)+",
    )
    private val taobaoFlashBranchStore = Regex(
        "^(.{2,40}[（(][^（）()]{1,20}(?:店|广场|中心|分店|直营|外卖|超市|便利店|药房|药店|档口|总店)[）)])\\s*[>〉›》→]?$",
    )
    private val taobaoFlashStoreAction = Regex("^(?:联系商家|致电商家|拨打商家|进店(?:逛逛|看看)?)[>〉›》→]?$")
    private val taobaoFlashNonStoreRow = Regex("×\\s*[0-9]+|\\+[^\\s]+-默认|距你\\s*[0-9]")
    private val flashAndMeituanStatusSet = (
        OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES +
            OcrTextLexicon.ECOMMERCE_SUCCESS_STATUSES +
            OcrTextLexicon.MEITUAN_POST_CASHIER_STATUSES
        ).toSet()

    val uiText = Regex(
        "支付成功|付款成功|碰一下支付成功|碰一下付款成功|碰一下支付完成|支付宝碰一下|碰一下立减|碰一下红包|碰一下优惠|碰一下立免|碰一下|" +
            "订单支付成功|订单已支付|下单成功|已下单|购买成功|等待商家接单|商家已接单|商家接单中|商家正在备餐|等待骑手接单|等待骑手抢单|" +
            "骑手已接单|等待骑士接单|等待骑士抢单|骑士已接单|骑士正在赶往|骑手正在赶往|商家备餐中|正在备餐|等待配货|门店已接单|拣货中|" +
            "预计.*送达|再来一单|再买一单|催单|催商家|取消订单|修改地址|改地址|改信息|改备注|修改订单|联系商家|联系骑手|联系骑士|加购商品|" +
            "查看详情|淘宝闪购|爆品团|神抢手|到店自取|自取时间|预留电话|安心权益|号码保护|食无忧|找朋友帮忙付|更多支付方式|未添加开票信息|" +
            "取餐码|自取码|自提码|核销码|待使用|待核销|待取餐|待自取|待自提|距你|蜂鸟专送|蜂鸟配送|商家自配|准时宝|慢必赔|配送信息|" +
            "收货地址|配送地址|订单备注|配送费|打包费|包装费|餐盒费|商品总价|商品小计|已优惠|已减|共减|满减|神券|美团神券|吃货卡|" +
            "美团月付|美团钱包|美团支付|美团专送|美团快送|美团跑腿|团购券可用|代金券购买成功|充电宝扣款成功|单车扣款成功|骑行扣款成功|" +
            "交易提醒|支付提醒|付款提醒|动账提醒|你有一笔.*支出|支付宝积分|^.{0,2}刚刚\\s*[⌄∨vV<>〈〉›»^⌃]?$|^支付宝$|^\\[[0-9]+条\\]|已扣费|已支付\\s*[¥￥]|已付款\\s*[¥￥]|" +
            "转账成功|汇款成功|交易成功|支付完成|付款完成|转账完成|转账已受理|汇款已受理|跨行转账已受理|缴费成功|还款成功|已受理|" +
            "已转入对方(?:支付宝)?账户|已收钱|已收款|你已收钱|你已收款|己收钱|己收款|你己收钱|你己收款|收款成功|收钱成功|到账成功|入账成功|" +
            "已被接收|已存入零钱|已存入你的零钱|存入零钱|存入你的零钱|已存入|已到账|查看零钱|零钱明细|零钱余额|零钱通|微信转账|" +
            "可直接消费|可用于发红包|资金已存入|转入零钱通|点击查看|微信收款|二维码收款|扫一扫向我付钱|无需加好友|个人收款码|收钱码|" +
            "商家收款|向我付钱|设置金额|清除金额|保存收款码|收款小账本|收款记录|收款语音提醒|语音播报|开启语音播报|微信收款到账|" +
            "支付宝到账|支付宝收款到账|收款到账|二维码收款到账|向你付款|今日收款|共计|累计收款|今日合计|微信支付有优惠|领金币|笔笔攒|" +
            "花呗立减|继续转账|通知收款人|电子回单|查看回单|查看订单详情|查看订单|查看訂单|继续逛逛|返回首页|回首页|微信好友|QQ好友|本单已省|累计为你省|超时必赔|农行掌银|中国农业银行|农业银行|京东支付|多多支付|" +
            "抖音支付|支付宝支付|微信支付|银联支付|云闪付|确认订单|实付款|实付金额|合计实付|实付合计|订单实付|已付金额|" +
            "^(?:在线支付|实付|合计|总计|小计)[：:]?$|待.{1,40}确认收款|等待.{1,20}收[款钱]|朋友未确认|将退还给你|退还给你|" +
            "未确认.*退还|账单详情|交易详情|交易明细|转账详情|全部账单|返回商家|完成|当前状态|账单服务|收款方服务|支付方式|付款方式|零钱|余额|" +
            "本单使用|月付福利|今日下单奖励|立减券|无门槛|现金券|支付奖励|限时奖励|下次支付|可抵扣|待领|可领取|屏蔽|静音|" +
            "银行卡|对订单有疑惑|电子凭证|退款|返回|服务由|¥|^[+-]?[0-9,.]+$",
    )

    private val storeStatistics = Regex(
        "好评率\\s*[0-9]|客服.*[0-9]\\s*秒.*回复|[0-9]\\s*秒.*回复|(?:已售|粉丝)\\s*[0-9]|[0-9][0-9.,万亿wWkK+＋]*人(?:喜欢|收藏|关注)",
    )
    private val merchantNavigation = Regex("^(?:附近门店|前往小程序|商家小程序|小程序|门店|服务|交易服务|喜欢|收藏)\\s*[>〉›→]?$")
    private val shopEntry = Regex("^进店(?:逛逛|看看)?[>〉]?$")
    private val shoppingPage = Regex("订单编号|订单信息|实付款|实付价|先用后付")
    private val storeNamePrefix = Regex("^(.{2,60}?(?:旗舰店|专卖店|专营店|官方店))")
    private val scanPaymentRecipient = Regex("^(?:扫二维码付款|二维码付款|扫码付款)[-—:：]?给?(.+)$")
    private val scanPaymentPrefix = Regex("^(?:扫二维码付款|二维码付款|扫码付款)[-—:：]?")
    private val disclosureSuffix = Regex("[>〉]$")
    private val numericMerchant = Regex("[0-9]{8,}|[:：][0-9]{2}")
    private val genericMerchantLabel = Regex("^(?:商品|收单机构|付款方备注|收款方备注|转账单号|商户单号|商戶单号|对方|去看看|推荐|广告)$")
    private val genericTransferRecipients = setOf("对方", "朋友", "好友", "收款人", "收款方", "他", "她")
    private val productLabel = Regex("^(?:商品|商品说明|商品名称|交易说明)[：:]?")
    private val incomeTransferStatusCue = Regex("已收钱|已收款|你已收钱|你已收款|收款成功|收钱成功|二维码收款|个人收款码|收钱码|向你付款|向您付款|微信收款|支付宝收款")
    private val taobaoOrderAnchor = Regex("^(?:查看订单|查看订单详情)[>〉›》→]?$")
    private val taobaoOrderSuccessStatus = Regex("已下单|下单成功|订单支付成功|订单已支付|订单已付款成功|支付成功|付款成功")
    private val headsUpBannerLineCue = Regex(
        "^(?:交易提醒|支付提醒|付款提醒|动账提醒|支付宝|微信支付)$|^.{0,2}刚刚\\s*[⌄∨vV<]?$|你有一笔.*支出|支付宝积分",
    )
    private val taobaoOrderCardPromoReject = Regex(
        "猜你喜欢|为你推荐|为您推荐|加码补贴|百亿补贴|领.{0,8}补贴|点击领取|全网热销|热销|首单价|大促价|元包邮|已售|已拼|好物推荐|精选好物",
    )
    private val trailingEllipsis = Regex("(?:\\.{2,}|…+)$")

    fun isMerchantInterfaceText(value: String): Boolean {
        val compact = value.filterNot(Char::isWhitespace)
        return compact in setOf("全称", "名称") || storeStatistics.containsMatchIn(compact) || merchantNavigation.matches(compact)
    }

    fun isKnownStatusOrControl(value: String): Boolean {
        val cleaned = normalize(value).trim()
            .replace(OcrTextLexicon.STATUS_LEADING_DECORATIONS, "")
            .replace(OcrTextLexicon.STATUS_TRAILING_DECORATIONS, "")
            .filterNot(Char::isWhitespace)
        return cleaned in flashAndMeituanStatusSet ||
            cleaned in OcrTextLexicon.TAOBAO_FLASH_ORDER_CONTROLS ||
            cleaned in OcrTextLexicon.MEITUAN_ORDER_CONTROLS
    }

    fun plausibleMerchant(value: String, isFieldLabel: (String) -> Boolean): Boolean = value.length in 2..80 &&
        !uiText.containsMatchIn(value) &&
        !isKnownStatusOrControl(value) &&
        !isMerchantInterfaceText(value) &&
        !isFieldLabel(value) &&
        !OcrTextLexicon.DATE_PATTERN.containsMatchIn(value) &&
        !numericMerchant.containsMatchIn(value) &&
        !genericMerchantLabel.matches(value)

    fun extractMerchant(
        lines: List<LocalOcrLine>,
        header: Pair<LocalOcrLine, Long>?,
        width: Int,
        height: Int,
        originPkg: String,
        compact: String,
        manualTotal: Regex,
        explicitPaidTotal: Regex,
        inlineExplicitPaidTotal: Regex,
        ecommerceSummaryLabel: Regex,
        inlineEcommerceSummaryTotal: Regex,
        labeledMerchants: List<String>,
        isFieldLabel: (String) -> Boolean,
        sameRowVertically: (LocalOcrLine, LocalOcrLine) -> Boolean,
    ): String {
        val isPlausible: (String) -> Boolean = { plausibleMerchant(it, isFieldLabel) }

        // A store row in an order is not centered above the amount like a wallet bill.
        lines.firstOrNull { shopEntry.matches(it.text.replace(" ", "")) }?.let { entry ->
            lines.filter {
                it.right <= entry.left && it.bottom > it.top && isPlausible(it.text) &&
                    abs((it.top + it.bottom) / 2.0 - (entry.top + entry.bottom) / 2.0) <=
                    maxOf(it.bottom - it.top, entry.bottom - entry.top) * 0.7
            }.maxByOrNull { it.right }?.let { return it.text.take(80) }
        }

        // Order receipts may merge logo lettering, store name and badges into one OCR line.
        if (height > 0 && lines.any { shoppingPage.containsMatchIn(it.text) }) {
            val stores = lines.filter { it.top in (height * 0.08).toInt()..(height * 0.50).toInt() }
                .mapNotNull { line -> storeNamePrefix.find(line.text)?.groupValues?.get(1)?.trim() }
                .filter(isPlausible).distinct()
            stores.singleOrNull()?.let { return it }
        }

        goodsSectionMerchant(lines, manualTotal, isPlausible)?.let { return it }
        taobaoFlashStoreMerchant(
            lines = lines,
            originPkg = originPkg,
            compact = compact,
            explicitPaidTotal = explicitPaidTotal,
            inlineExplicitPaidTotal = inlineExplicitPaidTotal,
            ecommerceSummaryLabel = ecommerceSummaryLabel,
            inlineEcommerceSummaryTotal = inlineEcommerceSummaryTotal,
            isPlausible = isPlausible,
            sameRowVertically = sameRowVertically,
        )?.let { return it }

        if (originPkg in PaymentPlatformRegistry.meituanFamilyPackages) {
            MeituanFamilySupport.extractMerchant(lines)?.takeIf(isPlausible)?.let { return it }
        }

        lines.firstOrNull { scanPaymentRecipient.matches(it.text) }?.let {
            return it.text.replace(scanPaymentPrefix, "").removePrefix("给").take(80)
        }

        val headerLine = header?.first
        if (width > 0 && headerLine != null && headerLine.bottom > headerLine.top) {
            val below = lines.filter { line ->
                line.top >= headerLine.bottom && line.top - headerLine.bottom < width * 0.14 && line.bottom > line.top &&
                    abs((line.left + line.right - headerLine.left - headerLine.right) / 2.0) < width * 0.16 &&
                    isPlausible(line.text)
            }.groupBy { it.text }.values.singleOrNull()?.minByOrNull { it.top }

            val above = lines.filter { line ->
                line.bottom > line.top && line.bottom <= headerLine.top && headerLine.top - line.bottom < width * 0.30 &&
                    abs((line.left + line.right - headerLine.left - headerLine.right) / 2.0) < width * 0.20 &&
                    (line.left + line.right) / 2.0 in width * 0.18..width * 0.82 && isPlausible(line.text)
            }.maxByOrNull { it.bottom }

            if (below != null && (above == null || below.top - headerLine.bottom <= headerLine.top - above.bottom)) {
                return below.text.take(80)
            }
            above?.let { return it.text.take(80) }
        }

        labeledMerchants.firstOrNull(isPlausible)?.let { return it.take(80) }

        lines.firstOrNull { it.text.startsWith("转账给") && it.text.length > 3 }
            ?.text?.removePrefix("转账给")?.take(80)?.let { return it }

        lines.firstNotNullOfOrNull { line ->
            OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_CAPTURE
                .matchEntire(line.text.replace(" ", ""))?.groupValues?.get(1)?.trim()
                ?.takeIf {
                    it.isNotEmpty() && it !in genericTransferRecipients &&
                        !uiText.containsMatchIn(it) && !numericMerchant.containsMatchIn(it)
                }
        }?.let { return it.take(80) }

        taobaoOrderCardProductMerchant(
            lines = lines,
            height = height,
            originPkg = originPkg,
            compact = compact,
            isPlausible = isPlausible,
            sameRowVertically = sameRowVertically,
        )?.let { return it }

        return ""
    }

    fun inferCategory(
        lines: List<LocalOcrLine>,
        merchant: String,
        direction: Direction = Direction.EXPENSE,
        labeledValues: (List<LocalOcrLine>, Regex) -> List<String>,
    ): String {
        val content = merchant + " " + labeledValues(lines, productLabel).joinToString(" ")
        val inferred = MerchantLexicon.inferCategory(content, direction)
        if (direction == Direction.INCOME && inferred == "其他") {
            val hasTransferReceiveCue = lines.any { line ->
                incomeTransferStatusCue.containsMatchIn(line.text.filterNot(Char::isWhitespace))
            }
            if (hasTransferReceiveCue) return "转账收款"
        }
        return inferred
    }

    private fun goodsSectionMerchant(
        lines: List<LocalOcrLine>,
        manualTotal: Regex,
        isPlausible: (String) -> Boolean,
    ): String? {
        val stores = lines.filter { it.text == "商品费用" && it.bottom > it.top }.flatMap { section ->
            val totalTop = lines.filter { it.top > section.bottom && manualTotal.containsMatchIn(it.text) }
                .minOfOrNull { it.top } ?: return@flatMap emptyList()
            lines.filter { row ->
                row.top >= section.bottom && row.bottom < totalTop && row.bottom > row.top &&
                    abs(row.left - section.left) <= section.bottom - section.top &&
                    disclosureSuffix.containsMatchIn(row.text) &&
                    isPlausible(row.text.trimEnd('>', '〉').trim()) &&
                    lines.any { action ->
                        action.text.endsWith("收藏") && action.text.length <= 4 && action.left >= row.right &&
                            action.bottom > action.top &&
                            abs((row.top + row.bottom - action.top - action.bottom) / 2.0) <=
                            maxOf(row.bottom - row.top, action.bottom - action.top) * 0.7
                    }
            }.map { it.text.trimEnd('>', '〉').trim() }
        }.distinct()
        return stores.singleOrNull()
    }

    private fun taobaoFlashStoreMerchant(
        lines: List<LocalOcrLine>,
        originPkg: String,
        compact: String,
        explicitPaidTotal: Regex,
        inlineExplicitPaidTotal: Regex,
        ecommerceSummaryLabel: Regex,
        inlineEcommerceSummaryTotal: Regex,
        isPlausible: (String) -> Boolean,
        sameRowVertically: (LocalOcrLine, LocalOcrLine) -> Boolean,
    ): String? {
        if (originPkg != PaymentApps.TAOBAO && !TaobaoPlatformRule.flashMerchantCue.containsMatchIn(compact)) return null
        if (lines.any { it.text == "商品费用" }) return null
        val totalTop = lines.filter { line ->
            line.bottom > line.top && line.text.replace(" ", "").let { compactLine ->
                explicitPaidTotal.containsMatchIn(compactLine) ||
                    inlineExplicitPaidTotal.containsMatchIn(compactLine) ||
                    ecommerceSummaryLabel.containsMatchIn(compactLine) ||
                    inlineEcommerceSummaryTotal.containsMatchIn(compactLine)
            }
        }.minOfOrNull { it.top }

        val aboveTotal = lines.filter { line ->
            totalTop == null || line.bottom <= line.top || line.top < totalTop
        }

        fun cleanFlashStore(raw: String): String? {
            val stripped = raw.trim()
                .replace(taobaoFlashBadgePrefix, "")
                .trim()
                .trimEnd('>', '〉', '›', '》', '→')
                .trim()
            if (stripped.length < 3 || taobaoFlashNonStoreRow.containsMatchIn(stripped)) return null
            return stripped.takeIf(isPlausible)?.take(80)
        }

        val badgeCandidates = mutableListOf<String>()
        for (line in aboveTotal) {
            val trimmed = line.text.trim()
            if (taobaoFlashBadgeOnly.matches(trimmed)) {
                if (line.bottom > line.top && line.right > line.left) {
                    val rightStore = aboveTotal.filter { other ->
                        other !== line && other.bottom > other.top && other.left >= line.right - (line.bottom - line.top) &&
                            sameRowVertically(line, other) && !taobaoFlashBadgeOnly.matches(other.text.trim())
                    }.sortedBy { it.left }.firstNotNullOfOrNull { cleanFlashStore(it.text) }
                    if (rightStore != null) badgeCandidates += rightStore
                }
            } else if (taobaoFlashBadgeLead.containsMatchIn(trimmed)) {
                cleanFlashStore(trimmed)?.let { badgeCandidates += it }
            }
        }
        badgeCandidates.distinct().singleOrNull()?.let { return it }

        val branchCandidates = aboveTotal.mapNotNull { line ->
            val stripped = line.text.trim().replace(taobaoFlashBadgePrefix, "").trim()
            val match = taobaoFlashBranchStore.matchEntire(stripped) ?: return@mapNotNull null
            val candidate = match.groupValues[1].trim()
            if (taobaoFlashNonStoreRow.containsMatchIn(candidate)) null
            else candidate.takeIf(isPlausible)?.take(80)
        }.distinct()
        branchCandidates.singleOrNull()?.let { return it }

        val actionAnchored = aboveTotal.filter { action ->
            action.bottom > action.top && taobaoFlashStoreAction.matches(action.text.replace(" ", ""))
        }.mapNotNull { action ->
            aboveTotal.filter { row ->
                row !== action && row.bottom > row.top && row.right <= action.left &&
                    sameRowVertically(row, action)
            }.maxByOrNull { it.right }?.let { cleanFlashStore(it.text) }
        }.distinct()
        return actionAnchored.singleOrNull()
    }

    /**
     * Fallback product title extractor for Taobao order-completion pages (`已下单` + `查看订单`)
     * that omit store/amount headers (e.g. `UltronTradeHybridActivity` with an Alipay banner).
     * Strictly anchored below any top heads-up banner and above / left-adjacent to `查看订单`
     * so lower promo rows and "猜你喜欢" recommendations can never hijack the merchant.
     */
    private fun taobaoOrderCardProductMerchant(
        lines: List<LocalOcrLine>,
        height: Int,
        originPkg: String,
        compact: String,
        isPlausible: (String) -> Boolean,
        sameRowVertically: (LocalOcrLine, LocalOcrLine) -> Boolean,
    ): String? {
        if (originPkg != PaymentApps.TAOBAO) return null
        if (!taobaoOrderSuccessStatus.containsMatchIn(compact)) return null
        val anchors = lines.filter { taobaoOrderAnchor.matches(it.text.filterNot(Char::isWhitespace)) }
        if (anchors.isEmpty()) return null

        fun cleanProductCandidate(raw: String): String? {
            val stripped = raw.trim().replace(trailingEllipsis, "").trim()
            val compactLine = stripped.filterNot(Char::isWhitespace)
            if (compactLine.length < 2) return null
            if (taobaoOrderCardPromoReject.containsMatchIn(compactLine)) return null
            if (PlatformAmountMatcher.isPromotionOrFeeLine(compactLine)) return null
            return stripped.takeIf(isPlausible)?.take(80)
        }

        val geometricAnchors = anchors.filter { it.bottom > it.top && it.right > it.left }
        if (geometricAnchors.isNotEmpty()) {
            val anchor = geometricAnchors.minBy { it.top }
            val anchorH = (anchor.bottom - anchor.top).coerceAtLeast(1)
            val bannerBottom = lines.filter { line ->
                line.bottom > line.top && line.top < anchor.top &&
                    headsUpBannerLineCue.containsMatchIn(line.text.filterNot(Char::isWhitespace))
            }.maxOfOrNull { it.bottom } ?: 0
            val maxCardSpan = if (height > 0) maxOf((height * 0.28).toInt(), anchorH * 6) else anchorH * 8
            val minTop = maxOf(bannerBottom, anchor.top - maxCardSpan)

            val best = lines.mapNotNull { line ->
                if (line === anchor || line.bottom <= line.top || line.right <= line.left) return@mapNotNull null
                if (headsUpBannerLineCue.containsMatchIn(line.text.filterNot(Char::isWhitespace))) return@mapNotNull null
                if (line.top < minTop) return@mapNotNull null
                val aboveAnchor = line.bottom <= anchor.top + anchorH * 0.5
                val sameRowLeft = sameRowVertically(line, anchor) && line.right <= anchor.left + anchorH * 0.5
                if (!aboveAnchor && !sameRowLeft) return@mapNotNull null
                val candidate = cleanProductCandidate(line.text) ?: return@mapNotNull null
                Triple(line, candidate, abs(anchor.top - line.bottom))
            }.minWithOrNull(
                compareBy<Triple<LocalOcrLine, String, Int>> { it.third }
                    .thenByDescending { it.first.top }
                    .thenBy { it.first.left },
            )
            return best?.second
        }

        val anchorIdx = lines.indexOfFirst { taobaoOrderAnchor.matches(it.text.filterNot(Char::isWhitespace)) }
        if (anchorIdx <= 0) return null
        for (i in (anchorIdx - 1) downTo maxOf(0, anchorIdx - 3)) {
            val text = lines[i].text
            if (headsUpBannerLineCue.containsMatchIn(text.filterNot(Char::isWhitespace))) break
            cleanProductCandidate(text)?.let { return it }
        }
        return null
    }
}

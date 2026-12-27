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

import com.evenau25.qingjian.core.platforms.ParseContext
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.core.platforms.PlatformAmountMatcher
import com.evenau25.qingjian.core.platforms.TaobaoPlatformRule

/** Conservative, entirely offline extraction of a single completed transaction. */
object LocalOcrBillParser {
    private val paid = Regex(
        "支付成功|付款成功|碰一下支付成功|碰一下付款成功|碰一下支付完成|订单已付款成功|订单支付成功|订单已支付|下单成功|已下单|购买成功|" +
            "转账成功|汇款成功|交易成功|支付完成|付款完成|转账完成|转账已受理|汇款已受理|跨行转账已受理|缴费成功|还款成功|" +
            "已转入对方(?:支付宝)?账户|扣款成功|成功扣款|已支付|已付款|你有一笔[0-9.,]+元?的支出",
    )
    private val received = Regex(
        "收款成功|收钱成功|到账成功|入账成功|收款到账|微信收款到账|二维码收款到账|支付宝到账|支付宝收款到账|已收款|已收钱|己收款|己收钱|已到账|收入",
    )
    private val pending = Regex(
        "请输入.*密码|输入支付密码|指纹验证|面容验证|待付款|待支付|未支付|未付款|支付中|付款中|交易关闭|支付失败|付款失败|转账失败|汇款失败|交易失败|已取消|转账中|正在付款",
    )
    private val genericAmountLabel = Regex(
        "^(?:付款金额|支付金额|已支付|已付款|转账金额|汇款金额|交易金额|缴费金额|还款金额|支出金额|收款金额|到账金额|入账金额|收入金额|金额)[：:]?",
    )
    private val amountLabel = Regex(
        "^(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|付款金额|支付金额|已支付|已付款|转账金额|汇款金额|交易金额|缴费金额|还款金额|支出金额|收款金额|到账金额|入账金额|收入金额|实付(?![价满])|金额)[：:]?",
    )
    private val incomeAmountLabel = Regex(
        "^(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|付款金额|支付金额|转账金额|汇款金额|交易金额|支出金额|收款金额|到账金额|入账金额|收入金额|实付(?![价满])|金额|(?:微信|支付宝|二维码|收钱码|商家)?(?:收款|收钱)?到账|(?:你?[已己]|成功)收[款钱]|向你付款)[：:]?",
    )
    private val explicitPaidTotal = Regex("^(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满]))[：:]?")
    private val orderPaidTotal = Regex("^(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满])|已支付|已付款)[：:]?")
    private val manualTotal = Regex("^(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满])|合计|成交价(?:[（(]已到达卖家账[户戶][）)])?)[：:]?")
    private val inlineExplicitPaidTotal = Regex(
        "(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满]))[：:]?([¥￥Y]?[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?0*元?)(?![0-9.A-Za-z])",
    )
    private val inlineOrderPaidTotal = Regex(
        "(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满])|已支付|已付款|在线支付)[：:]?([¥￥Y]?[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?0*元?)(?![0-9.A-Za-z])",
    )
    private val trailingExplicitPaidLabel = Regex("(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满]))[：:]?$")
    private val trailingOrderPaidLabel = Regex("(?:实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|实际扣款|已付金额|实付(?![价满])|已支付|已付款)[：:]?$")
    private val ecommerceSummaryLabel = Regex("^(?:(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?:合计|小计))[：:]?")
    private val inlineEcommerceSummaryTotal = Regex(
        "(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?:合计|小计)[：:]?([¥￥Y]?[+\\-−]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?0*元?)(?![0-9.A-Za-z])",
    )
    private val trailingEcommerceSummaryLabel = Regex(
        "(?<!商品)(?<!今日)(?<!优惠)(?<!红包)(?<!补贴)(?<!满减)(?<!立减)(?<!减免)(?<!退款)(?:合计|小计)[：:]?$",
    )
    private val meituanApps: Set<String>
        get() = PaymentPlatformRegistry.meituanFamilyPackages
    private val ecommerceApps: Set<String>
        get() = PaymentPlatformRegistry.ecommercePackages
    private const val AMOUNT_WORD = "金[额額]{1,2}"
    private val originalLabel = Regex("^(?:原(?:付款|支付|交易|订单)(?:$AMOUNT_WORD)?|原$AMOUNT_WORD|原付|付款$AMOUNT_WORD|支付$AMOUNT_WORD|交易$AMOUNT_WORD|订单$AMOUNT_WORD)[：:]?")
    private val refundLabel = Regex("^(?:累计(?:成功)?退款(?:$AMOUNT_WORD)?|退款总额|已(?:成功)?退款(?:$AMOUNT_WORD)?|已退$AMOUNT_WORD|已退)[：:]?")
    private val singleRefundLabel = Regex("^(?:本次退款(?:$AMOUNT_WORD)?|退款$AMOUNT_WORD)[：:]?")
    private val refundIntent = Regex("累计(?:成功)?退款|退款总额|已(?:成功|部分|全部|全额)?退款|已退金额|退款(?:成功|完成|处理中|申请中|审核中|失败|金额|单号)|本次退款")
    private val merchantLabel = Regex(
        "^(?:商[户戶](?:全称|名称|金称|各称)|商家名称|店铺名称|收款方(?:全称|名称)?(?!备注|服务)|收款人(?:姓名|名称|户名)?(?!账号|卡号|银行|行名)|收款户名|对方户名|付款方(?:全称|名称)?(?!备注|服务)|付款人(?:姓名|名称|户名)?(?!账号|卡号|银行|行名)|交易对方|对方账户|对方账号)[：:]?",
    )
    private val paymentTimeLabel = Regex("^(?:原(?:支付|付款|交易|转账)时间|支付时间|付款时间|交易时间|转账时间|汇款时间|记账时间|受理时间)[：:]?")
    private val receivedTimeLabel = Regex("^(?:收钱时间|收款时间|到账时间|入账时间)[：:]?")
    private val idLabel = Regex("^(?:(?:原)?(?:微信|支付宝)?(?:支付|付款|交易|转账|汇款|订单|业务))(?:编号|单号|流水号|号)[：:]?")
    private val qrHostOnlyContext = Regex("扫一扫向我付钱|无需加好友|向我付钱|个人收款码|收款小账本|保存收款码|收款语音提醒")
    private val qrExplicitArrival = Regex("微信收款到账|二维码收款到账|支付宝到账|支付宝收款到账|收款到账|收钱到账|向你付款|向您付款")
    private val qrReceiveContext = Regex("扫一扫向我付钱|无需加好友|向我付钱|个人收款码|收款小账本|保存收款码|收款语音提醒|微信收款到账|二维码收款到账|支付宝到账|支付宝收款到账|收款到账|收钱到账|收钱码|商家收款|向你付款|向您付款")
    private val qrExplicitDeposit = Regex("存入零钱|存入你的零钱|进入零钱|存入余额|转入余额")
    private val payerSuccessStatus = Regex("支付成功|付款成功|碰一下支付成功|碰一下付款成功|碰一下支付完成|支付完成|付款完成")
    private val scanPayExpenseCue = Regex("扫二维码付款|二维码付款|扫码付款")
    private val qrReceivePayerPaid = Regex("已付款|已支付|付款成功|支付成功|向你付款")
    private val wechatIncomeLine = Regex("^[✓√✔☑✅\\s]*(?:你?[已己]收[钱款]|收[钱款]成功)(?:[，,。.:：!！].*)?$")
    private val wechatDepositCue = Regex("存入零钱|存入你的零钱|进入零钱|查看零钱|零钱明细|零钱余额|零钱通|可直接消费")
    private val zeroAmountGlyph = Regex("(?<=[¥￥])[OoＯ](?=[>〉\\s]*$)")
    private val priceDetails = Regex("价格明细[>〉]?")
    private val itemPriceLabel = Regex("^实付价[：:]?")
    private val fulfilledOrder = Regex("已发货|待收货|确认收货|已收货|交易完成|交易成功")
    private val payLaterPrefix = Regex("^先用后付\\s*")
    private val shippingHelpGlyph = Regex("(?<=[0-9]\\.[0-9]{2})\\s+[Oo]\\s*(?=\\(免运费\\)\\s*$)")
    private val unpaidOrder = Regex("先用后付|确认收货后再付款|尚未扣款|未扣款")
    private val incomeType = Regex("^(?:交易类型[：:]?)?收入$")
    private val nonPaymentTimeLabel = Regex("^(?:创建|下单|发货|收货|退款)时间[：:]?")
    private val refundIdLabel = Regex("^退款(?:订单|交易)?(?:单号|号)[：:]?")
    private val refundIdentifier = Regex("[A-Za-z0-9_-]{10,160}")
    private val wechatProvider = Regex("微信|财付通|WeChat", RegexOption.IGNORE_CASE)
    private val alipayProvider = Regex("支付宝|Alipay", RegexOption.IGNORE_CASE)
    private val refundSuccess = Regex("退款成功|已(?:成功|部分|全额|全部)?退款|已退金额|退款完成|退款(?:已)?到账|成功退款")
    private val refundInProgress = Regex("退款处理中|退款申请中|申请退款|退款失败|待退款|退款中|退款审核|退款受理中")
    private val transactionIdentifier = Regex("(?<![A-Za-z0-9])([A-Za-z0-9_-]{10,160})(?![A-Za-z0-9])")

    fun parse(
        lines: List<LocalOcrLine>,
        width: Int,
        height: Int,
        capturedAt: Long,
        livePaymentAt: Long? = null,
        expenseOnly: Boolean = false,
        origin: String = "",
        automatic: Boolean = expenseOnly || livePaymentAt != null,
    ): ParsedBill? {
        val rawClean = lines.map { it.copy(text = normalize(it.text).trim().trim('|', '丨').trim()) }
            .filter { it.text.isNotBlank() }
        if (rawClean.isEmpty()) return null
        val clean = OcrFieldExtractor.mergeSplitCurrencyLines(rawClean, width)
        val text = clean.joinToString("\n") { it.text }
        val manualCapture = !automatic
        if (TransactionRejection.reason(text, manualCapture = manualCapture) != null) return null

        val compact = text.filterNot(Char::isWhitespace)
        val isRefund = refundIntent.containsMatchIn(compact)
        val paidTimes = OcrFieldExtractor.labeledValues(clean, paymentTimeLabel, ::fieldLabel)
            .mapNotNull { parseDate(it, capturedAt) }.distinct()
        val receivedTimes = OcrFieldExtractor.labeledValues(clean, receivedTimeLabel, ::fieldLabel)
            .mapNotNull { parseDate(it, capturedAt) }.distinct()
        val header = OcrFieldExtractor.headerAmount(clean, width, height)
        val originPkg = origin.substringAfter(':')
        val platformHints = PaymentPlatformRegistry.ruleFor(originPkg)?.extractOverrides(
            lines = clean,
            compact = compact,
            ctx = ParseContext(width, height, capturedAt, livePaymentAt, expenseOnly, automatic),
        )

        val normalizedZeroLines = clean.map { it.copy(text = it.text.replace(zeroAmountGlyph, "0")) }
        val explicitTotal = OcrFieldExtractor.uniqueOrderAmount(
            normalizedZeroLines, explicitPaidTotal, inlineExplicitPaidTotal, trailingExplicitPaidLabel, ::fieldLabel,
        )
        val orderTotal = if (explicitTotal == null) {
            OcrFieldExtractor.uniqueOrderAmount(
                normalizedZeroLines, orderPaidTotal, inlineOrderPaidTotal, trailingOrderPaidLabel, ::fieldLabel,
            )
        } else null
        val channelPaidTotal = if (explicitTotal == null && orderTotal == null) {
            PlatformAmountMatcher.extractChannelPaidAmounts(clean.map { it.text.replace(" ", "") }).singleOrNull()
        } else null
        val liveEcommerceMode = originPkg in ecommerceApps && expenseOnly && livePaymentAt != null
        val summaryTotal = if (explicitTotal == null && orderTotal == null && channelPaidTotal == null && liveEcommerceMode) {
            OcrFieldExtractor.uniqueOrderAmount(
                normalizedZeroLines, ecommerceSummaryLabel, inlineEcommerceSummaryTotal, trailingEcommerceSummaryLabel, ::fieldLabel,
            )
        } else null
        val bannerTotal = if (explicitTotal == null && orderTotal == null && channelPaidTotal == null && summaryTotal == null &&
            originPkg == PaymentApps.TAOBAO && liveEcommerceMode &&
            TaobaoPlatformRule.alipayBannerTitles.any(compact::contains) && compact.contains("刚刚")
        ) {
            TaobaoPlatformRule.alipayBannerExpenseAmount.findAll(compact).mapNotNull { Money.parseCents(it.groupValues[1]) }
                .filter { it > 0L }.distinct().singleOrNull()
        } else null
        val hasConflictingHeaderAmounts = header == null &&
            OcrFieldExtractor.hasConflictingProminentHeaderAmounts(clean, width, height)
        val successAnchoredTotal = if (explicitTotal == null && orderTotal == null && channelPaidTotal == null && summaryTotal == null &&
            bannerTotal == null && platformHints?.preferredAmountCents == null &&
            (originPkg in ecommerceApps || !hasConflictingHeaderAmounts)
        ) {
            PlatformAmountMatcher.extractSuccessAnchoredAmounts(clean.map { it.text.replace(" ", "") }).singleOrNull()
        } else {
            null
        }
        val total = explicitTotal ?: orderTotal ?: channelPaidTotal ?: summaryTotal ?: bannerTotal ?: platformHints?.preferredAmountCents ?: successAnchoredTotal

        val itemPrice = OcrFieldExtractor.uniqueLabeledAmount(
            clean.map { it.copy(text = it.text.replace(priceDetails, "")) }, itemPriceLabel, ::fieldLabel,
        )
        val payLaterPrice = if (!expenseOnly && originPkg == PaymentApps.TAOBAO && total == 0L &&
            fulfilledOrder.containsMatchIn(compact)
        ) itemPrice?.takeIf { it > 0 } else null

        val manualLines = clean.map {
            it.copy(text = it.text.replace(payLaterPrefix, "").replace(shippingHelpGlyph, ""))
        }
        val hasManualTotal = manualLines.any { manualTotal.containsMatchIn(it.text.replace(" ", "")) }
        val manualAmount = payLaterPrice
            ?: if (hasManualTotal) {
                OcrFieldExtractor.uniqueLabeledAmount(manualLines, manualTotal, ::fieldLabel)
            } else if (platformHints?.preferredAmountCents != null) {
                platformHints.preferredAmountCents
            } else {
                OcrFieldExtractor.agreedAmount(clean, explicitPaidTotal, genericAmountLabel, header?.second, ::fieldLabel)
                    ?: channelPaidTotal?.takeIf { header == null }
                    ?: successAnchoredTotal
            }
        val manualExpense = manualCapture && !expenseOnly && livePaymentAt == null && !isRefund &&
            manualAmount?.let { it > 0 } == true &&
            (hasManualTotal || payLaterPrice != null || !unpaidOrder.containsMatchIn(compact))

        val liveLabeledAmount = total ?: OcrFieldExtractor.uniqueLabeledAmount(clean, genericAmountLabel, ::fieldLabel)
        val verifiedLiveExpense = expenseOnly && PaymentApps.supported(originPkg) &&
            livePaymentAt?.let { it in OcrTextLexicon.MIN_VALID_EPOCH_MS..capturedAt } == true &&
            (header?.second?.let { it > 0 } == true || liveLabeledAmount?.let { it > 0 } == true)
        val outgoingWechatAwaiting = expenseOnly && originPkg == PaymentApps.WECHAT &&
            clean.any { OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_CAPTURE.matches(it.text.replace(" ", "")) }
        val platformExtraExpense = platformHints?.extraAcceptedExpense == true
        val hasReceiveArrivalSignal = received.containsMatchIn(compact) ||
            qrExplicitArrival.containsMatchIn(compact) ||
            qrExplicitDeposit.containsMatchIn(compact)
        val isExplicitPayerSuccess = payerSuccessStatus.containsMatchIn(compact) &&
            !qrExplicitArrival.containsMatchIn(compact) &&
            !received.containsMatchIn(compact)
        val qrReceiveIncome = !scanPayExpenseCue.containsMatchIn(compact) &&
            !isExplicitPayerSuccess &&
            header?.first?.text?.trim()?.startsWith('-') != true &&
            header?.first?.text?.trim()?.startsWith('−') != true &&
            (
                (qrReceiveContext.containsMatchIn(compact) && hasReceiveArrivalSignal) ||
                    (qrHostOnlyContext.containsMatchIn(compact) && qrReceivePayerPaid.containsMatchIn(compact))
                )

        if (!isRefund && pending.containsMatchIn(compact)) return null
        if (!isRefund && !manualExpense && !verifiedLiveExpense && !outgoingWechatAwaiting &&
            !platformExtraExpense && !qrReceiveIncome &&
            !paid.containsMatchIn(compact) && !received.containsMatchIn(compact)
        ) return null

        val standaloneWechatIncome = clean.any { wechatIncomeLine.matches(it.text.replace(" ", "")) } &&
            (wechatDepositCue.containsMatchIn(compact) ||
                (compact.contains("存入") && compact.contains("零钱")) ||
                clean.any { it.text.replace(" ", "") == "零钱" })

        val direction = when {
            isRefund -> Direction.EXPENSE
            clean.any { incomeType.matches(it.text.replace(" ", "")) } -> Direction.INCOME
            standaloneWechatIncome -> Direction.INCOME
            qrReceiveIncome -> Direction.INCOME
            header?.first?.text?.trim()?.startsWith('+') == true && received.containsMatchIn(compact) -> Direction.INCOME
            paid.containsMatchIn(compact) || outgoingWechatAwaiting || platformExtraExpense -> Direction.EXPENSE
            received.containsMatchIn(compact) -> Direction.INCOME
            manualExpense || verifiedLiveExpense -> Direction.EXPENSE
            else -> return null
        }
        if (expenseOnly && (direction == Direction.INCOME || isRefund)) return null

        val reasons = mutableListOf<String>()
        val suppressPddBannerHeader = originPkg == PaymentApps.PINDUODUO && platformHints?.preferredAmountCents != null
        val merchantHeader = if (suppressPddBannerHeader ||
            (!isRefund && originPkg in ecommerceApps && total != null && total > 0 && header != null && header.second != total)
        ) {
            null
        } else {
            header
        }
        val merchant = OcrMerchantExtractor.extractMerchant(
            lines = clean,
            header = merchantHeader,
            width = width,
            height = height,
            originPkg = originPkg,
            compact = compact,
            manualTotal = manualTotal,
            explicitPaidTotal = explicitPaidTotal,
            inlineExplicitPaidTotal = inlineExplicitPaidTotal,
            ecommerceSummaryLabel = ecommerceSummaryLabel,
            inlineEcommerceSummaryTotal = inlineEcommerceSummaryTotal,
            labeledMerchants = OcrFieldExtractor.labeledValues(clean, merchantLabel, ::fieldLabel),
            isFieldLabel = ::fieldLabel,
            sameRowVertically = OcrFieldExtractor::sameRowVertically,
        ).ifBlank {
            fallbackMerchant(originPkg, direction, compact, qrReceiveIncome, standaloneWechatIncome, outgoingWechatAwaiting)
        }

        val otherTimes = OcrFieldExtractor.labeledValues(clean, nonPaymentTimeLabel, ::fieldLabel)
            .mapNotNull { parseDate(it, capturedAt) }.toSet()
        val visibleTimes = clean.mapNotNull { parseDate(it.text, capturedAt) }.filterNot { it in otherTimes }.distinct()
        val observedAt = livePaymentAt?.takeIf {
            !isRefund &&
                (direction == Direction.EXPENSE && (paid.containsMatchIn(compact) || verifiedLiveExpense || outgoingWechatAwaiting || platformExtraExpense) ||
                    !expenseOnly && direction == Direction.INCOME && (received.containsMatchIn(compact) || qrReceiveIncome)) &&
                it in OcrTextLexicon.MIN_VALID_EPOCH_MS..capturedAt
        }
        // Guard against stray promo/coupon dates (>24h away) on live auto-captured payment pages.
        val liveCompatibleVisibleTime = visibleTimes.singleOrNull()?.takeIf { time ->
            observedAt == null || (observedAt - time) in -5 * 60_000L..24 * 60 * 60_000L
        }
        val explicitTime = when {
            direction == Direction.INCOME && receivedTimes.size == 1 -> receivedTimes.single()
            direction == Direction.INCOME && receivedTimes.size > 1 -> null
            paidTimes.size == 1 -> paidTimes.single()
            paidTimes.size > 1 -> null
            !isRefund && liveCompatibleVisibleTime != null -> liveCompatibleVisibleTime
            else -> null
        }
        if (isRefund && explicitTime == null && observedAt == null) reasons += "退款原付款时间不明确"

        val transactionId = transactionId(clean)
        val amount: Long?
        var refund: RefundInfo? = null
        if (isRefund) {
            val original = OcrFieldExtractor.agreedAmount(clean, originalLabel, header?.second, ::fieldLabel)
            val cumulative = OcrFieldExtractor.uniqueLabeledAmount(clean, refundLabel, ::fieldLabel)
            val single = OcrFieldExtractor.uniqueLabeledAmount(clean, singleRefundLabel, ::fieldLabel)
            val refundId = OcrFieldExtractor.labeledValues(clean, refundIdLabel, ::fieldLabel)
                .mapNotNull { refundIdentifier.find(it)?.value }.distinct().singleOrNull()
            val refundProvider = when {
                provider(origin) in PaymentPlatformRegistry.externalWalletProviders -> provider(origin)
                wechatProvider.containsMatchIn(compact) -> "wechat"
                alipayProvider.containsMatchIn(compact) -> "alipay"
                else -> null
            }
            val successful = refundSuccess.containsMatchIn(compact)
            val refundPending = refundInProgress.containsMatchIn(compact)
            val refundAmount = cumulative ?: single
            val mode = if (cumulative != null) "cumulative" else "single"
            if (!successful || refundPending) reasons += "退款尚未成功完成"
            if (original == null || original <= 0) reasons += "原付款金额不明确"
            if (refundAmount == null || refundAmount <= 0) reasons += "已成功退款金额不明确"
            if (refundAmount != null && original != null && refundAmount > original) reasons += "退款金额超过原付款金额"
            if (mode == "single" && refundId == null) reasons += "单次退款缺少退款单号"
            if (refundProvider == null) reasons += "退款支付平台不明确"
            if (transactionId == null) reasons += "退款原交易单号缺失"
            if (successful && !refundPending && original != null && original > 0 && refundAmount != null &&
                refundAmount in 1..original && refundProvider != null && (mode == "cumulative" || refundId != null)
            ) {
                refund = RefundInfo(refundProvider, original, refundAmount, mode, refundId)
            }
            amount = refund?.let { it.originalAmountCents - it.refundedCents }
        } else {
            amount = when {
                direction == Direction.INCOME -> OcrFieldExtractor.agreedAmount(clean, incomeAmountLabel, header?.second, ::fieldLabel)
                !expenseOnly && livePaymentAt == null -> manualAmount
                originPkg in ecommerceApps && total != null && total > 0 -> total
                else -> OcrFieldExtractor.agreedAmount(clean, explicitPaidTotal, genericAmountLabel, header?.second, ::fieldLabel)
                    ?: successAnchoredTotal
            }
            if (amount == null || amount <= 0) reasons += "付款金额不明确"
        }

        val reasonText = if (reasons.isEmpty()) {
            when {
                explicitTime == null && observedAt != null -> "已识别即时支付成功页；页面未显示交易时间，使用本机捕获时间"
                explicitTime == null -> "已识别；页面未显示有效付款时间，使用识别时间"
                else -> "已识别，已校验交易信息"
            }
        } else {
            reasons.distinct().joinToString("；")
        }

        val discountCents = OcrDiscountExtractor.extract(
            lines = clean,
            actualAmountCents = amount,
            direction = direction,
            isRefund = isRefund,
            compact = compact,
            originPkg = originPkg,
            isFieldLabel = ::fieldLabel,
        )

        return ParsedBill(
            amountCents = amount,
            direction = direction,
            merchant = merchant,
            category = OcrMerchantExtractor.inferCategory(clean, merchant, direction) { l, r ->
                OcrFieldExtractor.labeledValues(l, r, ::fieldLabel)
            },
            occurredAt = explicitTime ?: observedAt ?: capturedAt,
            transactionId = transactionId,
            reliable = reasons.isEmpty(),
            reason = reasonText,
            timeExplicit = explicitTime != null,
            refund = refund,
            discountCents = discountCents,
        )
    }

    /** Can enrich an earlier record's identity without changing its amount, date or category. */
    fun transactionId(lines: List<LocalOcrLine>): String? {
        val fields = lines.map { it.copy(text = normalize(it.text).replace("订单編号", "订单编号").trim()) }
        return (OcrFieldExtractor.labeledValues(fields, idLabel, ::fieldLabel) + OcrFieldExtractor.orderInfoValues(fields))
            .mapNotNull { value -> transactionIdentifier.find(value)?.groupValues?.get(1) }
            .distinct().singleOrNull()
    }

    private fun fallbackMerchant(
        originPkg: String,
        direction: Direction,
        compact: String,
        qrReceiveIncome: Boolean,
        standaloneWechatIncome: Boolean,
        outgoingWechatAwaiting: Boolean,
    ): String {
        if (originPkg == PaymentApps.WECHAT) {
            return if (direction == Direction.INCOME) {
                when {
                    qrReceiveIncome -> "微信二维码收款"
                    standaloneWechatIncome || compact.contains("已收钱") || compact.contains("己收钱") || compact.contains("收钱时间") -> "微信转账收款"
                    else -> "微信收入"
                }
            } else if (outgoingWechatAwaiting) {
                "微信转账"
            } else {
                "微信支出"
            }
        }
        if (originPkg == PaymentApps.ALIPAY) {
            return if (direction == Direction.INCOME) {
                if (qrReceiveIncome) "支付宝收钱码收款" else "支付宝收入"
            } else {
                "支付宝支出"
            }
        }
        PaymentPlatformRegistry.ruleFor(originPkg)?.let { return it.defaultMerchant(direction, compact) }
        return if (direction == Direction.INCOME) "收入记账" else "支出记账"
    }

    private fun fieldLabel(text: String): Boolean =
        listOf(amountLabel, originalLabel, refundLabel, merchantLabel, paymentTimeLabel, receivedTimeLabel, idLabel)
            .any { it.matches(text.replace(" ", "")) }

    private fun parseDate(value: String, capturedAt: Long): Long? =
        OcrTextLexicon.parseTimestamp(value, maxAllowedAtMs = capturedAt + 5 * 60_000L)
}

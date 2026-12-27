/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import java.time.ZoneId

/**
 * Dedicated strict refund-only parser for e-commerce notification carriers
 * (`com.jingdong.app.mall`, `com.xunmeng.pinduoduo`) captured via UID-0 Shell-pruned dumps.
 *
 * Safety invariants:
 * - Strictly REFUND-only: NEVER emits `EXPENSE` or `INCOME` regardless of notification content.
 * - Rejects marketing promos, coupons, cashback, logistics, and pending/failed refund alerts.
 * - Strips `【...】` product brackets before amount & card-tail scanning so numbers inside product
 *   titles (e.g. `【退款-20元话费充值卡】`) never interfere with the system refund amount.
 * - Requires a single unambiguous positive refund amount; store summary pushes without an amount
 *   (e.g. `示例店铺 / 退款成功通知`) return `ecommerce_no_refund_amount`.
 */
internal object EcommerceRefundNotificationParser {
    private const val AMT = BankNotificationParser.AMOUNT_NUMBER_BODY

    private val completedRefundCue = Regex(
        "退款成功|已退款|退款到账|退款入账|原路退回|已退回",
    )

    private val ecommerceNoiseKeywords = listOf(
        "运费险", "全额返", "拼单返", "返现", "免单",
        "待支付", "待付款", "已发货", "已签收", "派送中",
        "退款申请", "申请退款", "退款进度", "退货进度", "寄回商品", "退货地址",
        "百亿补贴", "优惠券", "立减金", "限时立减", "立即抢购",
    )

    private val bracketProductRegex = Regex("【(?:退款[-—:：\\s]*)?([^】]{2,36})】")
    private val bracketClauseRegex = Regex("【[^】]*】")

    private val refundAmountPatterns = listOf(
        Regex("(?:已退款|退款成功|退款到账|退款入账|退款金额|原路退回|已退回|退回)(?:金额|为|：|:|\\s|人民币|RMB|CNY|¥|￥|[+＋-－]){0,7}$AMT\\s*元?"),
        Regex("(?:您的|你?(?:收到|有)一笔)?(?:人民币|RMB|CNY|¥|￥)?\\s*$AMT\\s*元(?:的)?(?:退款|退货|退回)"),
        Regex("(?:[+＋-－]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[+＋-－]\\s*)?$AMT\\s*元?\\s*(?:已退款|退款成功|退款到账|退款入账|退款|退回)"),
    )

    fun parse(
        carrier: BankNotificationApp,
        packageName: String,
        normTitle: String,
        normBody: String,
        combined: String,
        postedAtMs: Long,
        zoneId: ZoneId,
    ): BankNotificationParseResult {
        val productMerchant = extractBracketProduct(normBody)
        val scanText = bracketClauseRegex.replace(combined, " ")

        if (!completedRefundCue.containsMatchIn(scanText)) {
            return BankNotificationParseResult(null, "ecommerce_not_refund")
        }
        val noise = ecommerceNoiseKeywords.firstOrNull(scanText::contains)
        if (noise != null) {
            return BankNotificationParseResult(null, "ecommerce_noise:$noise")
        }

        val stripped = NotificationDiscountExtractor.stripDiscountClauses(
            BankNotificationParser.stripBalanceClauses(scanText),
        )
        val refundAmounts = BankNotificationParser.extractAmounts(stripped, refundAmountPatterns)
        val amountCents = when (refundAmounts.size) {
            0 -> return BankNotificationParseResult(null, "ecommerce_no_refund_amount")
            1 -> refundAmounts.single()
            else -> return BankNotificationParseResult(null, "ambiguous_amounts")
        }
        if (amountCents !in 1L..Money.MAX_CENTS) {
            return BankNotificationParseResult(null, "amount_out_of_range")
        }

        val cardHint = BankCardHintExtractor.extract(scanText, originPackage = packageName)
        val parsedTime = BankNotificationParser.parseNotificationTimestamp(scanText, postedAtMs, zoneId)
        val occurredAtMs = parsedTime ?: postedAtMs
        val merchant = productMerchant ?: "${carrier.bankName}退款"
        val identity = BankNotificationParser.buildEventIdentity(
            packageName = packageName,
            bankId = carrier.id,
            cardTail = cardHint?.cardTail,
            direction = Direction.EXPENSE,
            amountCents = amountCents,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            normBody = normBody,
            isRefund = true,
        )

        val parsed = ParsedBankNotification(
            packageName = packageName,
            bankId = carrier.id,
            bankName = carrier.bankName,
            channelKey = carrier.channelKey,
            cardTail = cardHint?.cardTail,
            cardKind = cardHint?.cardKind ?: BankCardKind.UNKNOWN,
            direction = Direction.EXPENSE,
            amountCents = amountCents,
            merchant = merchant,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            eventIdentity = identity,
            rawTitle = normTitle,
            rawBody = normBody,
            discountCents = 0L,
            isRefund = true,
        )
        return BankNotificationParseResult(parsed, "matched_refund")
    }

    private fun extractBracketProduct(body: String): String? {
        val raw = bracketProductRegex.find(body)?.groupValues?.get(1)?.trim().orEmpty()
        val cleaned = raw.trimEnd('.', '…', '·', ' ', '\t').trim()
        return cleaned.takeIf { it.length in 2..36 && !it.endsWith("退款") }
    }
}

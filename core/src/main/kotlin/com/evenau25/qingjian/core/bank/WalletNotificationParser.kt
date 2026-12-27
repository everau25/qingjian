/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentApps
import java.time.ZoneId

/**
 * Dedicated offline parser for Alipay (`com.eg.android.AlipayGphone`) and opt-in WeChat
 * (`com.tencent.mm`) payment notifications captured via UID-0 `dumpsys notification --noredact`.
 *
 * Strict anti-false-positive boundary:
 * - WeChat notifications MUST originate from payment system channels (`微信支付`, `微信收款助手`,
 *   `微信收款商业版`, `收款到账`, `二维码收款`) so ordinary friend/group chats mentioning amounts
 *   are 100% rejected even if a message passes shell pre-filtering.
 * - Alipay notifications MUST carry explicit transaction cues (rejecting Ant Forest, promos,
 *   OTP codes, and failed attempts).
 */
internal object WalletNotificationParser {
    private val wechatOfficialPaymentTitle = Regex(
        "^(?:\\[[0-9]+条\\]\\s*)?(?:微信支付(?:凭证)?|微信收款(?:助手|商业版)?|二维码收款|微信零钱|零钱通)$",
    )
    private val wechatFoldedOfficialBodyPrefix = Regex(
        "^(?:\\[[0-9]+条\\]\\s*)?(?:" +
            "(?:微信支付(?:凭证)?|微信收款(?:助手|商业版)|二维码收款|微信零钱|零钱通)[：:]|" +
            "(?:微信收款到账|二维码收款到账|个人收款码到账|微信支付凭证|微信支付已扣款|微信支付成功|微信支付已支付)" +
            ")",
    )
    private val alipayPaymentCue = Regex(
        "交易提醒|支付提醒|付款提醒|动账提醒|收款通知|收款到账|支付宝到账|支付宝收款|你有一笔|成功支付|已支付|已付款|付款成功|支付成功|扣款成功|免密扣款|自动扣款|向你付款|向您付款|已转入|" +
            "花呗(?:扣款|支出|消费|付款|支付|自动扣款|免密扣款)|" +
            "余额宝(?:扣款|支出|消费|付款|支付|转出|转入|到账)",
    )
    private val walletNoiseKeywords = listOf(
        "蚂蚁森林", "蚂蚁庄园", "能量", "浇水", "芭芭农场", "集五福", "好友申请", "新消息",
        "邀请你", "群聊", "语音通话", "视频通话", "拍了拍", "撤回了一条消息", "红包封面",
        "优惠券即将过期", "签到领", "积分即将过期", "免费领", "抽奖",
        "昨日收益", "累计收益", "七日年化", "万份收益", "体验金", "收益播报", "收益已发放",
        "花呗账单", "待还金额", "本月待还", "账单待还", "免息券", "还款日提醒", "花呗额度", "借呗额度",
    )
    private val walletRefundArrivalCue = Regex(
        "退款到账|退款入账|退款成功|退款通知|已退款|退回零钱|原路退回|退回账户|退回银行卡|退回花呗|退回余额",
    )
    private val alipayRefundCue = Regex(
        "退款提醒|退款通知|退款到账|退款入账|退款成功|已退款|原路退回|退回零钱|退回账户|退回银行卡|退回花呗|退回余额|退回余额宝|" +
            "(?:收到|有)一笔[^\\n]{0,20}退款",
    )

    private const val AMT = BankNotificationParser.AMOUNT_NUMBER_BODY

    private val alipayRefundPatterns = listOf(
        Regex("你?(?:收到|有)一笔(?:人民币|RMB|CNY)?\\s*[¥￥]?\\s*$AMT\\s*元(?:的)?(?:退款|退货|退回)"),
        Regex("(?:已退款|退款成功|退款到账|退款入账|退款金额|原路退回|已退回|退回)(?:金额|为|：|:|\\s|人民币|RMB|CNY|¥|￥|[+＋-－]){0,7}$AMT\\s*元?"),
        Regex("(?:人民币|RMB|CNY|¥|￥)?\\s*$AMT\\s*元(?:的)?(?:退款|退货|退回)"),
    )

    private val alipayExpensePatterns = listOf(
        Regex("你有一笔(?:人民币|RMB|CNY)?\\s*(?:[-－]\\s*)?[¥￥]?\\s*(?:[-－]\\s*)?$AMT\\s*元?的?(?:支出|消费|付款|扣款)"),
        Regex("(?:已支付|已付款|支付成功|付款成功|成功支付|成功付款|扣款成功|自动扣款|免密扣款|免密支付|支出|消费|扣款|扣费|转出)(?:人民币|RMB|CNY|¥|￥|金额|为|：|:|\\s|[-－]){0,7}$AMT\\s*元?"),
        Regex("(?:[-－]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[-－]\\s*)?$AMT\\s*元?\\s*(?:已支付|已付款|支付成功|付款成功|支出|扣款)"),
        Regex("[-－]\\s*$AMT\\s*元\\s*(?:已支付|已付款|支付成功|付款成功|支出|扣款)"),
    )
    private val alipayIncomePatterns = listOf(
        Regex("(?:收款到账|支付宝到账|支付宝收款到账|收款成功|已收款|已收钱|到账|入账|向[你您]付款)(?:人民币|RMB|CNY|¥|￥|金额|为|：|:|\\s|[+＋]){0,7}$AMT\\s*元?"),
        Regex("(?:[+＋]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[+＋]\\s*)?$AMT\\s*元?\\s*(?:已到账|到账|入账|收款成功)"),
        Regex("[+＋]\\s*$AMT\\s*元\\s*(?:已到账|到账|入账|收款成功)"),
    )
    private val wechatExpensePatterns = listOf(
        Regex("(?:已支付|已付款|支付成功|付款成功|扣款成功|自动扣款|免密扣款|免密支付|成功支付|成功扣款|消费|支出|扣款|扣费)(?:人民币|RMB|CNY|¥|￥|金额|为|：|:|\\s|[-－]){0,7}$AMT\\s*元?"),
        Regex("(?:[-－]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[-－]\\s*)?$AMT\\s*元?\\s*(?:已支付|已付款|支付成功|付款成功|扣款成功|支出)"),
        Regex("[-－]\\s*$AMT\\s*元\\s*(?:已支付|已付款|支付成功|付款成功|扣款成功|支出)"),
    )
    private val wechatIncomePatterns = listOf(
        Regex("(?:微信收款到账|二维码收款到账|收款到账|收款成功|已收钱|已收款|到账|入账)(?:人民币|RMB|CNY|¥|￥|金额|为|：|:|\\s|[+＋]){0,7}$AMT\\s*元?"),
        Regex("(?:[+＋]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[+＋]\\s*)?$AMT\\s*元?\\s*(?:已到账|到账|收款|已收钱|已收款)"),
        Regex("[+＋]\\s*$AMT\\s*元\\s*(?:已到账|到账|收款|已收钱|已收款)"),
    )

    private val walletMerchantPatterns = listOf(
        Regex("(?:商户|商家|收款方|收款商户|交易对方|付款方)[：:]\\s*([^，,。.;；\\n]{2,36})"),
        Regex("(?:在|向)\\s*([^，,。.;；\\n]{2,28})\\s*(?:消费|支付|付款|扣款)"),
        Regex("([^，,。.;；\\n:：]{2,24})\\s*(?:向[你您]付款|扣款成功|免密扣款)"),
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
        val walletNoise = walletNoiseKeywords.firstOrNull(combined::contains)
            ?: NotificationDiscountExtractor.promoCouponNoiseReason(combined)
        if (walletNoise != null) {
            return BankNotificationParseResult(null, "wallet_noise:$walletNoise")
        }
        val isWechat = packageName == PaymentApps.WECHAT
        if (isWechat) {
            // Standalone WeChat refund-arrival notices lack original order linkage and must NOT inflate INCOME.
            if (walletRefundArrivalCue.containsMatchIn(combined)) {
                return BankNotificationParseResult(null, "wallet_refund_arrival_ignored")
            }
            val isOfficialTitle = wechatOfficialPaymentTitle.matches(normTitle)
            val isFoldedOfficialBody = (normTitle.isBlank() || normTitle == "微信") &&
                wechatFoldedOfficialBodyPrefix.containsMatchIn(normBody)
            if (!isOfficialTitle && !isFoldedOfficialBody) {
                return BankNotificationParseResult(null, "wechat_not_payment_sender")
            }
        } else {
            if (alipayRefundCue.containsMatchIn(combined)) {
                return parseAlipayRefund(carrier, packageName, normTitle, normBody, combined, postedAtMs, zoneId)
            }
            if (!alipayPaymentCue.containsMatchIn(combined)) {
                return BankNotificationParseResult(null, "alipay_no_tx_cue")
            }
        }

        val stripped = BankNotificationParser.stripBalanceClauses(combined)
        val explicitActualPaid = NotificationDiscountExtractor.extractExplicitActualPaidCents(stripped)
        val strippedForFallback = NotificationDiscountExtractor.stripDiscountClauses(stripped)
        val expensePatterns = if (isWechat) wechatExpensePatterns else alipayExpensePatterns
        val incomePatterns = if (isWechat) wechatIncomePatterns else alipayIncomePatterns
        val expenseAmounts = if (explicitActualPaid != null) {
            listOf(explicitActualPaid)
        } else {
            BankNotificationParser.extractAmounts(strippedForFallback, expensePatterns)
        }
        val incomeAmounts = BankNotificationParser.extractAmounts(strippedForFallback, incomePatterns)

        val (direction, amountCents) = when {
            expenseAmounts.size == 1 && incomeAmounts.isEmpty() -> Direction.EXPENSE to expenseAmounts.single()
            incomeAmounts.size == 1 && expenseAmounts.isEmpty() -> Direction.INCOME to incomeAmounts.single()
            expenseAmounts.size == 1 && incomeAmounts.size == 1 -> {
                if (combined.contains("收款") || combined.contains("向你付款")) {
                    Direction.INCOME to incomeAmounts.single()
                } else {
                    return BankNotificationParseResult(null, "ambiguous_direction")
                }
            }
            expenseAmounts.size > 1 || incomeAmounts.size > 1 ->
                return BankNotificationParseResult(null, "ambiguous_amounts")
            else -> return BankNotificationParseResult(null, "no_tx_amount")
        }

        if (amountCents !in 1L..Money.MAX_CENTS) {
            return BankNotificationParseResult(null, "amount_out_of_range")
        }

        val cardHint = BankCardHintExtractor.extract(combined, originPackage = null)
        val parsedTime = BankNotificationParser.parseNotificationTimestamp(combined, postedAtMs, zoneId)
        val occurredAtMs = parsedTime ?: postedAtMs
        val merchant = extractWalletMerchant(combined, isWechat, direction)
        val identity = BankNotificationParser.buildEventIdentity(
            packageName = packageName,
            bankId = carrier.id,
            cardTail = cardHint?.cardTail,
            direction = direction,
            amountCents = amountCents,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            normBody = normBody,
        )

        val discountCents = NotificationDiscountExtractor.extractDiscountCents(
            strippedBalanceText = stripped,
            direction = direction,
            actualAmountCents = amountCents,
            hadExplicitActualPaid = explicitActualPaid != null,
        )

        val parsed = ParsedBankNotification(
            packageName = packageName,
            bankId = carrier.id,
            bankName = carrier.bankName,
            channelKey = carrier.channelKey,
            cardTail = cardHint?.cardTail,
            cardKind = cardHint?.cardKind ?: BankCardKind.UNKNOWN,
            direction = direction,
            amountCents = amountCents,
            merchant = merchant,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            eventIdentity = identity,
            rawTitle = normTitle,
            rawBody = normBody,
            discountCents = discountCents,
        )
        return BankNotificationParseResult(parsed, "matched_${direction.name.lowercase()}")
    }

    private fun parseAlipayRefund(
        carrier: BankNotificationApp,
        packageName: String,
        normTitle: String,
        normBody: String,
        combined: String,
        postedAtMs: Long,
        zoneId: ZoneId,
    ): BankNotificationParseResult {
        val stripped = NotificationDiscountExtractor.stripDiscountClauses(
            BankNotificationParser.stripBalanceClauses(combined),
        )
        val refundAmounts = BankNotificationParser.extractAmounts(stripped, alipayRefundPatterns)
        val amountCents = when (refundAmounts.size) {
            0 -> return BankNotificationParseResult(null, "no_refund_amount")
            1 -> refundAmounts.single()
            else -> return BankNotificationParseResult(null, "ambiguous_amounts")
        }
        if (amountCents !in 1L..Money.MAX_CENTS) {
            return BankNotificationParseResult(null, "amount_out_of_range")
        }
        val cardHint = BankCardHintExtractor.extract(combined, originPackage = null)
        val parsedTime = BankNotificationParser.parseNotificationTimestamp(combined, postedAtMs, zoneId)
        val occurredAtMs = parsedTime ?: postedAtMs
        val merchant = extractWalletMerchant(combined, isWechat = false, direction = Direction.EXPENSE)
            .takeUnless { it == "支付宝支出" || it.contains("退款提醒") || it.contains("退款通知") }
            ?: "支付宝退款"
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

    private fun extractWalletMerchant(text: String, isWechat: Boolean, direction: Direction): String {
        for (pattern in walletMerchantPatterns) {
            val candidate = pattern.find(text)?.groupValues?.get(1)?.trim().orEmpty()
            if (candidate.length in 2..36 &&
                !candidate.contains("微信支付") &&
                !candidate.contains("支付宝") &&
                !candidate.contains("你有一笔") &&
                !candidate.contains("交易提醒")
            ) {
                return candidate
            }
        }
        return if (isWechat) {
            if (direction == Direction.INCOME) "微信收款" else "微信支出"
        } else {
            if (direction == Direction.INCOME) "支付宝收款" else "支付宝支出"
        }
    }
}

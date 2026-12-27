/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.InternalTransferMatcher
import com.evenau25.qingjian.core.Money

/**
 * Shared offline discount & actual-paid extraction helper for [BankNotificationParser] and
 * [WalletNotificationParser].
 *
 * Key invariants:
 * - Narrowed `立减金` / `优惠券` noise guard: rejects promo CTAs or notifications lacking a
 *   completed transaction verb, while allowing genuine debit notices mentioning applied coupons.
 * - Explicit `实付/实付款/实际支付/实际付款/实际扣款` ALWAYS overrides gross `消费/订单金额/交易金额`.
 * - For net debit + parenthetical discount (`消费13.94元（已优惠/立减金抵扣1.06元）`) with NO
 *   separate `实付` label, NEVER subtracts the discount from the net debit amount (`amountCents = 1394`,
 *   `discountCents = 106`).
 * - Transfers, repayments, withdrawals, income, and refunds ALWAYS yield `discountCents = 0L`.
 */
internal object NotificationDiscountExtractor {
    private const val AMT = BankNotificationParser.AMOUNT_NUMBER_BODY

    private val promoCouponWords = listOf("立减金", "优惠券")
    private val promoCtaRegex = Regex(
        "免费领|领券|去领|点击领|立即领|待领|可领|签到领|福利活动|活动福利|特惠活动|促销活动|营销活动|活动奖励|活动赠|" +
            "领福利|享福利|福利待领|福利券|抽奖|满[0-9.,]+(?:元)?(?:立)?减|最高(?:立减|减|优惠)|" +
            "即将过期|已过期|过期提醒|回T|回复TD|退订|积分兑换|限时|邀请|专享|立领|待使用|下次|下笔|可抵扣",
    )
    private val completedTxVerbRegex = Regex(
        "消费|刷卡|快捷支付|网上支付|线上支付|扫码支付|POS消费|已支付|已付款|支付成功|付款成功|成功支付|成功付款|" +
            "扣款成功|自动扣款|免密扣款|免密支付|支出|支取|扣款|扣费|代扣|缴费|实付|实际支付|实际付款|实际扣款|" +
            "你有一笔|发生一笔|完成一笔",
    )

    private val explicitActualPaidPatterns = listOf(
        Regex("(?:实付款|实付金额|实际支付|实际付款|实际扣款|实际支出|实付)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,7}$AMT\\s*元?"),
    )

    private val explicitGrossPatterns = listOf(
        Regex("(?:订单金额|消费金额|原价|原金额|应付金额|交易金额)(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s){0,6}$AMT\\s*元?"),
        Regex("(?:发生一笔|完成一笔|成功)?(?:消费|刷卡消费|快捷支付|扫码支付|POS消费|付款|支付)(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,6}$AMT\\s*元?"),
    )

    private val appliedDiscountPatterns = listOf(
        Regex("(?:立减金抵扣|优惠券抵扣|红包抵扣|积分抵扣|抵扣|已优惠|共优惠|优惠金额|优惠|碰一下立减|随机立减|银行卡立减|信用卡立减|银联立减|农行立减|立减优惠|立减|已减|共减|减免|已省)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,7}$AMT\\s*元?"),
        Regex("(?:立减金|优惠券|红包|积分)(?:已)?(?:抵扣|立减|减免|优惠)(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,6}$AMT\\s*元?"),
    )

    private val discountClauseStripRegex = Regex(
        "[（(]?(?:(?:已|共|本次|本单)?(?:立减金抵扣|优惠券抵扣|红包抵扣|积分抵扣|碰一下立减|随机立减|银行卡立减|信用卡立减|银联立减|农行立减|立减优惠|立减金|优惠券|优惠金额|已优惠|共优惠|优惠|立减|已减|共减|减免|抵扣|已省)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,7}$AMT\\s*元?)[)）]?",
    )

    private val nonDiscountTransactionCue = Regex(
        "转出|汇出|转账|汇款|跨行转|网银转|提现|" +
            "(?:零钱|余额|钱包|账户|储蓄卡|借记卡|银行卡|卡内|余额宝|零钱通|微信|支付宝)充值|" +
            "充值(?:到|至)(?:零钱|余额|钱包|账户|储蓄卡|借记卡|银行卡|卡内|余额宝|零钱通|微信|支付宝)|" +
            "还款|取款|取现|手续费|退款|退货|退回|撤消|撤销|冲正|入账|到账|" +
            "收款(?!方|人|商户|户名|账户|账号|单位|名称|机构)|收入|代发工资",
    )

    /**
     * Returns a non-null noise reason when [text] mentions `立减金`/`优惠券` in a promotional
     * or non-transaction context, and `null` when it is a genuine completed debit notification.
     */
    fun promoCouponNoiseReason(text: String): String? {
        val hit = promoCouponWords.firstOrNull(text::contains) ?: return null
        if (promoCtaRegex.containsMatchIn(text)) return hit
        if (!completedTxVerbRegex.containsMatchIn(text)) return hit
        return null
    }

    /** Strips applied discount clauses so fallback primary-amount scanners don't see discount numbers. */
    fun stripDiscountClauses(text: String): String = discountClauseStripRegex.replace(text, " ")

    /** Extracts explicit `实付/实付款/实际支付/实际付款/实际扣款` amount when unambiguous. */
    fun extractExplicitActualPaidCents(strippedBalanceText: String): Long? {
        val amounts = BankNotificationParser.extractAmounts(strippedBalanceText, explicitActualPaidPatterns)
        return amounts.singleOrNull()
    }

    /**
     * Extracts applied `discountCents` for a completed expense notification.
     * Always returns `0L` for income, transfers, repayments, withdrawals, refunds, or promos.
     */
    fun extractDiscountCents(
        strippedBalanceText: String,
        direction: Direction,
        actualAmountCents: Long,
        hadExplicitActualPaid: Boolean,
    ): Long {
        if (direction != Direction.EXPENSE || actualAmountCents <= 0L) return 0L
        if (promoCtaRegex.containsMatchIn(strippedBalanceText)) return 0L
        if (nonDiscountTransactionCue.containsMatchIn(strippedBalanceText)) return 0L
        if (InternalTransferMatcher.detectExplicitLabel(strippedBalanceText) != null) return 0L

        val explicitDiscounts = BankNotificationParser.extractAmounts(strippedBalanceText, appliedDiscountPatterns)
            .filter { it in 1L..(Money.MAX_CENTS - actualAmountCents) }

        val grossCandidates = if (hadExplicitActualPaid) {
            val withoutDiscount = stripDiscountClauses(strippedBalanceText)
            BankNotificationParser.extractAmounts(withoutDiscount, explicitGrossPatterns)
                .filter { it > actualAmountCents && (it - actualAmountCents) <= Money.MAX_CENTS - actualAmountCents }
        } else {
            emptyList()
        }
        val explicitGross = grossCandidates.distinct().singleOrNull()

        if (explicitDiscounts.isNotEmpty()) {
            if (explicitGross != null) {
                val expected = explicitGross - actualAmountCents
                if (expected in explicitDiscounts) return expected
            }
            val single = explicitDiscounts.singleOrNull() ?: return 0L
            if (explicitGross != null && actualAmountCents + single != explicitGross) {
                return (explicitGross - actualAmountCents).takeIf { it in 1L..(Money.MAX_CENTS - actualAmountCents) } ?: 0L
            }
            return single
        }

        if (explicitGross != null) {
            return (explicitGross - actualAmountCents).takeIf { it in 1L..(Money.MAX_CENTS - actualAmountCents) } ?: 0L
        }
        return 0L
    }
}

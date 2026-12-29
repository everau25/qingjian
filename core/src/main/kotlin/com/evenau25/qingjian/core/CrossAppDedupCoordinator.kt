/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import java.util.Locale
import kotlin.math.abs

/** Recently booked payment confirmed inside an external wallet, screen capture, or notification. */
data class ConfirmedExternalPayment(
    val txId: Long,
    val provider: String,
    val amountCents: Long,
    val occurredAtMs: Long,
    val merchant: String,
    val direction: Direction = Direction.EXPENSE,
    val cardTail: String? = null,
    val bankId: String? = null,
    val capturedAtMs: Long? = null,
    val hasExplicitNonBankMethod: Boolean = false,
    val alreadyBankConfirmed: Boolean = false,
    val hasLinkedRefunds: Boolean = false,
    val discountCents: Long = 0L,
    val isExplicitTransfer: Boolean = false,
)

/** Channel classification used for bidirectional cross-source notification/OCR deduplication. */
enum class CrossSourceChannel {
    SCREEN_CAPTURE,
    WALLET_NOTIFY,
    BANK_APP,
    BANK_SMS,
}

/** Incoming post-cashier detection after returning to Meituan, Meituan Waimai, Dianping, or Taobao. */
data class IncomingPostCashierDetection(
    val provider: String,
    val amountCents: Long,
    val occurredAtMs: Long,
    val merchant: String,
    val direction: Direction = Direction.EXPENSE,
    val isInternalWalletPayment: Boolean = false,
    val discountCents: Long = 0L,
)

/** Result of cross-app cashier jump deduplication. */
sealed class CrossAppDedupDecision {
    /** No matching external wallet payment found — book normally as a new transaction. */
    data object AllowNew : CrossAppDedupDecision()

    /**
     * Suppresses double-booking of an already-recorded WeChat/Alipay payment.
     * When [enrichedMerchantIfBetter] is non-null, callers should safely upgrade only the
     * existing transaction's generic merchant name without altering its amount or account.
     */
    data class SuppressDuplicate(
        val existingTxId: Long,
        val enrichedMerchantIfBetter: String?,
        val correctedAmountCents: Long? = null,
        val enrichedDiscountCents: Long? = null,
    ) : CrossAppDedupDecision()
}

/** Result of bidirectional bank-notification <-> screen-capture cross-source deduplication. */
sealed class BankCrossSourceDecision {
    data object AllowNew : BankCrossSourceDecision()

    data class MergeIntoExisting(
        val existingTxId: Long,
        val enrichedMerchantIfBetter: String?,
        val upgradeAccountFromIncoming: Boolean,
        val silent: Boolean,
        val bankConfirmed: Boolean,
        val correctedAmountCents: Long? = null,
        val originalAmountCents: Long? = null,
        val newDiscountCents: Long? = null,
    ) : BankCrossSourceDecision()
}

/**
 * Pure-JVM anti-duplicate coordinator for cross-app cashier jumps:
 * `{meituan, meituan_waimai, dianping, taobao}` -> `{wechat, alipay}` -> back to merchant app.
 */
object CrossAppDedupCoordinator {
    const val CROSS_APP_DEDUP_WINDOW_MS: Long = 120_000L
    const val DISCOUNT_RECONCILE_WINDOW_MS: Long = 30_000L
    const val DISCOUNT_RECONCILE_ARRIVAL_SLACK_MS: Long = 10_000L
    const val DISCOUNT_RECONCILE_MAX_PAST_DRIFT_MS: Long = 65_000L

    val EXTERNAL_WALLET_PROVIDERS: Set<String>
        get() = PaymentPlatformRegistry.externalWalletProviders
    val POST_CASHIER_MERCHANT_PROVIDERS: Set<String>
        get() = PaymentPlatformRegistry.postCashierDedupProviders

    private val merchantSeparators = Regex("[\\s·•:：()（）\\-—_]")

    private val genericPlatformMerchants: Set<String> = setOf(
        "未知商户", "未命名商户", "其他", "支出记账", "收入记账",
        "美团平台商户", "美团商户", "美团点评", "美团外卖", "美团消费", "美团", "美团支付",
        "美团收银台", "美团订单", "美团团购", "美团美食", "美团买菜", "美团优选", "美团闪购",
        "北京三快在线科技有限公司", "北京三快科技有限公司", "三快在线",
        "上海汉涛信息咨询有限公司", "汉涛信息", "大众点评", "大众点评商户", "大众点评消费", "点评商户",
        "淘宝平台商户", "淘宝商户", "淘宝", "淘宝网", "淘宝支出", "淘宝消费", "淘宝闪购",
        "天猫", "浙江淘宝网络有限公司", "支付宝淘宝", "饿了么", "拉扎斯网络科技",
        "拼多多", "拼多多消费", "拼多多支出", "拼多多商户", "拼多多平台商户", "上海寻梦信息技术有限公司",
        "京东", "京东消费", "京东支出", "京东商城", "京东商户", "京东平台商户", "北京京东世纪信息技术有限公司",
        "抖音", "抖音消费", "抖音支出", "抖音商城", "抖音商城消费", "抖音支付", "抖音小店", "武汉合众易宝科技有限公司",
        "微信支付", "微信支出", "微信商户", "微信收款", "微信入账", "微信退款", "财付通",
        "支付宝", "支付宝支出", "支付宝商户", "支付宝收款", "支付宝入账", "支付宝退款",
        "二维码收款", "收钱码", "商家收款", "个人收款码", "收款码",
        "云闪付", "云闪付消费", "云闪付支出", "云闪付收入", "云闪付入账", "云闪付收款", "云闪付退款",
        "银行卡消费", "银行卡支出", "银行卡入账", "银行卡收入", "银行卡收款", "银行卡退款",
        "银行消费", "银行支出", "银行入账", "银行收入", "银行收款", "银行退款",
        "信用卡消费", "信用卡支出", "信用卡入账", "信用卡收入", "信用卡收款", "信用卡退款",
        "储蓄卡消费", "储蓄卡支出", "储蓄卡入账", "储蓄卡收入", "储蓄卡收款", "储蓄卡退款",
        "借记卡消费", "借记卡支出", "借记卡入账", "借记卡收入", "借记卡收款", "借记卡退款",
    )

    private val genericMerchantPatterns: List<Regex> = listOf(
        Regex("^(?:美团|大众点评|淘宝|天猫|饿了么|拼多多|京东|抖音)(?:商城|平台)?(?:商户|订单|消费|支出|收银台|外卖|小店)?$"),
        Regex("^(?:北京三快|上海汉涛|浙江淘宝|拉扎斯|上海寻梦|北京京东|武汉合众易宝).*有限公司$"),
        Regex("^(?:中国)?(?:农业|工商|建设|中国|交通|招商|邮储|中信|浦发|兴业|光大|民生|平安|广发|华夏|北京|上海|宁波|江苏|浙商|微众|银联|云闪付|农行|工行|建行|中行|交行|招行)(?:银行)?(?:信用卡|储蓄卡|借记卡|贷记卡)?(?:消费|支出|收入|入账|收款|付款|扣款|退款)?$"),
        Regex("^[\\u4e00-\\u9fa5]{2,14}(?:银行|农商行|农商银行|农村商业银行|农信|信用社|村镇银行)(?:信用卡|储蓄卡|借记卡|贷记卡)?(?:消费|支出|收入|入账|收款|付款|扣款|退款)?$"),
    )

    private val regionalBankNameExtractor = Regex(
        "^([\\u4e00-\\u9fa5]{2,14}(?:银行|农商行|农商银行|农村商业银行|农信|信用社|村镇银行))(?:信用卡|储蓄卡|借记卡|贷记卡|消费|支出|收入|入账|收款|付款|扣款|退款|$)",
    )
    private val genericBankNonConcretePrefixes: Set<String> = setOf(
        "手机银行", "网上银行", "掌上银行", "直销银行", "商业银行", "农村商业银行",
    )

    fun evaluate(
        incoming: IncomingPostCashierDetection,
        recentExternalPayments: List<ConfirmedExternalPayment>,
        windowMs: Long = CROSS_APP_DEDUP_WINDOW_MS,
    ): CrossAppDedupDecision = DiscountReconciliationRules.evaluateCrossApp(
        incoming = incoming,
        recentExternalPayments = recentExternalPayments,
        windowMs = windowMs,
        normalizeProvider = ::normalizeProviderKey,
        selectBetterMerchant = ::selectBetterMerchant,
    )

    /** Convenience overload for a single recent confirmed external payment. */
    fun evaluate(
        incoming: IncomingPostCashierDetection,
        recentExternalPayment: ConfirmedExternalPayment?,
        windowMs: Long = CROSS_APP_DEDUP_WINDOW_MS,
    ): CrossAppDedupDecision = evaluate(
        incoming = incoming,
        recentExternalPayments = listOfNotNull(recentExternalPayment),
        windowMs = windowMs,
    )

    fun isGenericExternalMerchant(merchant: String): Boolean {
        val compact = normalizeMerchantKey(merchant)
        if (compact.isBlank()) return true
        if (compact in genericPlatformMerchants) return true
        return genericMerchantPatterns.any { it.matches(compact) }
    }

    /**
     * Bidirectional 120s cross-source deduplication across distinct capture channels:
     * - `SCREEN_CAPTURE` ↔ `WALLET_NOTIFY` / `BANK_APP` / `BANK_SMS`
     * - `WALLET_NOTIFY` ↔ `BANK_APP` / `BANK_SMS` (e.g., Alipay/WeChat push + CMB/ABC bank push)
     * - `BANK_APP` ↔ `BANK_SMS` (e.g., ABC app push + ABC SMS alert)
     *
     * Guardrails against false merges:
     * - Same-channel pairs (`BANK_APP`↔`BANK_APP`, `WALLET_NOTIFY`↔`WALLET_NOTIFY`, `BANK_SMS`↔`BANK_SMS`,
     *   `SCREEN_CAPTURE`↔`SCREEN_CAPTURE`) never cross-source merge here.
     * - Distinct external wallets (`wechat` ↔ `alipay`) never cross-source merge across channels.
     * - Conflicting concrete merchants, already bank-confirmed txs (for incoming bank alerts), and
     *   explicit non-bank wallet methods (`零钱`/`花呗`/`余额` etc. vs bank-tier alerts in either direction) never merge.
     * - Explicitly different 4-digit card tails or issuing banks never merge across any channel pair.
     * - Events outside [windowMs] (default 120s) never merge.
     */
    fun evaluateBankCrossSource(
        incomingIsBankNotification: Boolean,
        incomingOrigin: String,
        incomingDirection: Direction,
        incomingAmountCents: Long,
        incomingOccurredAtMs: Long,
        incomingMerchant: String,
        recentTransactions: List<ConfirmedExternalPayment>,
        windowMs: Long = CROSS_APP_DEDUP_WINDOW_MS,
        incomingCardTail: String? = null,
        incomingBankId: String? = null,
        incomingReceivedAtMs: Long? = null,
        discountWindowMs: Long = DISCOUNT_RECONCILE_WINDOW_MS,
        incomingDiscountCents: Long = 0L,
        incomingIsExplicitTransfer: Boolean = false,
        incomingHasExplicitNonBankMethod: Boolean = false,
    ): BankCrossSourceDecision {
        if (incomingAmountCents <= 0L) return BankCrossSourceDecision.AllowNew
        val effectiveWindow = windowMs.coerceAtLeast(0L)
        val incomingChannel = classifySourceChannel(incomingOrigin, incomingIsBankNotification)
        val incomingProviderKey = normalizeProviderKey(incomingOrigin)
        val normIncomingTail = normalizeCardTail(incomingCardTail)
        val resolvedIncomingBankId = resolveConcreteBankId(incomingBankId, incomingOrigin, incomingMerchant)

        val matched = recentTransactions
            .asSequence()
            .filter { existing ->
                val existingChannel = classifySourceChannel(existing.provider, isBankNotificationHint = null)
                if (!areChannelsCrossSourceEligible(incomingChannel, existingChannel)) return@filter false
                if (existing.direction != incomingDirection || existing.amountCents != incomingAmountCents) {
                    return@filter false
                }
                if (abs(incomingOccurredAtMs - existing.occurredAtMs) > effectiveWindow) return@filter false
                if (areConflictingWallets(incomingProviderKey, normalizeProviderKey(existing.provider))) {
                    return@filter false
                }
                if (DiscountReconciliationRules.hasConflictingConcreteMerchants(existing.merchant, incomingMerchant)) {
                    return@filter false
                }
                if (isBankTier(incomingChannel) &&
                    (existing.alreadyBankConfirmed || (!isBankTier(existingChannel) && existing.hasExplicitNonBankMethod))
                ) {
                    return@filter false
                }
                if (isBankTier(existingChannel) && !isBankTier(incomingChannel) && incomingHasExplicitNonBankMethod) {
                    return@filter false
                }

                val normExistingTail = normalizeCardTail(existing.cardTail)
                if (normIncomingTail != null && normExistingTail != null && normIncomingTail != normExistingTail) {
                    return@filter false
                }
                val resolvedExistingBankId = resolveConcreteBankId(existing.bankId, existing.provider, existing.merchant)
                if (resolvedIncomingBankId != null && resolvedExistingBankId != null &&
                    resolvedIncomingBankId != resolvedExistingBankId
                ) {
                    return@filter false
                }
                true
            }
            .minWithOrNull(
                compareBy<ConfirmedExternalPayment> { abs(incomingOccurredAtMs - it.occurredAtMs) }
                    .thenByDescending { it.occurredAtMs }
                    .thenByDescending { it.txId },
            )

        if (matched != null) {
            val existingChannel = classifySourceChannel(matched.provider, isBankNotificationHint = null)
            val existingTail = normalizeCardTail(matched.cardTail)
            val enrichedMerchant = selectBetterMerchant(
                existingMerchant = matched.merchant,
                incomingMerchant = incomingMerchant,
            )
            val upgradeAccount = isBankTier(incomingChannel) &&
                (!isBankTier(existingChannel) || (existingTail == null && normIncomingTail != null))
            val silent = incomingChannel != CrossSourceChannel.SCREEN_CAPTURE
            val bankConfirmed = isBankTier(incomingChannel) || isBankTier(existingChannel)
            val enrichedDiscount = if (incomingDirection == Direction.EXPENSE &&
                matched.discountCents == 0L &&
                incomingDiscountCents > 0L &&
                incomingDiscountCents <= Money.MAX_CENTS - matched.amountCents
            ) {
                incomingDiscountCents
            } else {
                null
            }
            return BankCrossSourceDecision.MergeIntoExisting(
                existingTxId = matched.txId,
                enrichedMerchantIfBetter = enrichedMerchant,
                upgradeAccountFromIncoming = upgradeAccount,
                silent = silent,
                bankConfirmed = bankConfirmed,
                newDiscountCents = enrichedDiscount,
            )
        }

        return DiscountReconciliationRules.evaluateForwardDiscountReconciliation(
            incomingChannel = incomingChannel,
            incomingOrigin = incomingOrigin,
            incomingDirection = incomingDirection,
            incomingAmountCents = incomingAmountCents,
            incomingOccurredAtMs = incomingOccurredAtMs,
            incomingReceivedAtMs = incomingReceivedAtMs,
            incomingMerchant = incomingMerchant,
            incomingDiscountCents = incomingDiscountCents.coerceAtLeast(0L),
            incomingIsExplicitTransfer = incomingIsExplicitTransfer,
            normIncomingTail = normIncomingTail,
            resolvedIncomingBankId = resolvedIncomingBankId,
            recentTransactions = recentTransactions,
            discountWindowMs = discountWindowMs,
            classifyChannel = ::classifySourceChannel,
            isBankTier = ::isBankTier,
            normalizeCardTail = ::normalizeCardTail,
            resolveConcreteBankId = ::resolveConcreteBankId,
            normalizeProvider = ::normalizeProviderKey,
            selectBetterMerchant = ::selectBetterMerchant,
        )
    }

    fun classifySourceChannel(
        origin: String,
        isBankNotificationHint: Boolean? = null,
    ): CrossSourceChannel {
        val trimmed = origin.trim()
        if (trimmed.startsWith(BANK_NOTIFY_PREFIX)) {
            val pkg = trimmed.removePrefix(BANK_NOTIFY_PREFIX).trim()
            val app = BankNotificationApp.byPackage(pkg)
            return when {
                app?.isWalletNotify == true || app?.isEcommerceNotify == true -> CrossSourceChannel.WALLET_NOTIFY
                app?.isSmsCarrier == true -> CrossSourceChannel.BANK_SMS
                else -> CrossSourceChannel.BANK_APP
            }
        }
        return if (isBankNotificationHint == true) {
            CrossSourceChannel.BANK_APP
        } else {
            CrossSourceChannel.SCREEN_CAPTURE
        }
    }

    private fun areChannelsCrossSourceEligible(
        incoming: CrossSourceChannel,
        existing: CrossSourceChannel,
    ): Boolean = incoming != existing

    internal fun areConflictingWallets(leftProvider: String?, rightProvider: String?): Boolean =
        leftProvider != null &&
            rightProvider != null &&
            leftProvider in EXTERNAL_WALLET_PROVIDERS &&
            rightProvider in EXTERNAL_WALLET_PROVIDERS &&
            leftProvider != rightProvider

    /** Returns `true` ONLY when [origin] carries genuine bank-tier evidence (`BANK_APP` or `BANK_SMS`). */
    fun isBankTierOrigin(origin: String): Boolean =
        isBankTier(classifySourceChannel(origin, isBankNotificationHint = null))

    private fun isBankTier(channel: CrossSourceChannel): Boolean =
        channel == CrossSourceChannel.BANK_APP || channel == CrossSourceChannel.BANK_SMS

    private fun normalizeCardTail(raw: String?): String? =
        raw?.trim()?.takeIf { it.length == 4 && it.all(Char::isDigit) }

    fun resolveConcreteBankId(explicitBankId: String?, origin: String, merchant: String): String? {
        val explicit = explicitBankId?.trim()?.takeIf {
            it.isNotBlank() &&
                !it.startsWith("notify_") &&
                it != "bank_sms" &&
                it != "bank_sms_generic"
        }
        if (explicit != null) return explicit
        return resolveBankId(origin, merchant)
    }

    private fun resolveBankId(origin: String, merchant: String): String? {
        val trimmed = origin.trim()
        val pkg = trimmed.substringAfter(':', missingDelimiterValue = trimmed).trim()
        val carrier = BankNotificationApp.byPackage(pkg)
        if (carrier != null && !carrier.isSmsCarrier && !carrier.isWalletNotify && !carrier.isEcommerceNotify) {
            return carrier.id
        }
        val channel = classifySourceChannel(origin, isBankNotificationHint = null)
        if (isBankTier(channel) || isGenericExternalMerchant(merchant)) {
            val known = BankNotificationApp.matchBankInText(merchant)?.id
            if (known != null) return known
            val compact = normalizeMerchantKey(merchant)
            val regional = regionalBankNameExtractor.find(compact)?.groupValues?.get(1)
            if (regional != null && regional !in genericBankNonConcretePrefixes) {
                return "bank_sms_generic:$regional"
            }
        }
        return null
    }

    private const val BANK_NOTIFY_PREFIX: String = "bank_notify:"

    private fun selectBetterMerchant(existingMerchant: String, incomingMerchant: String): String? {
        val cleanIncoming = normalize(incomingMerchant).trim()
        if (cleanIncoming.length < 2 || isGenericExternalMerchant(cleanIncoming)) return null
        return if (isGenericExternalMerchant(existingMerchant)) cleanIncoming else null
    }

    private fun normalizeProviderKey(raw: String): String? {
        val resolved = provider(raw)
        if (resolved != null) return resolved
        return normalize(raw).trim().lowercase(Locale.ROOT).takeIf { it.isNotBlank() }
    }

    fun normalizeMerchantKey(value: String): String =
        normalize(value).lowercase(Locale.ROOT).replace(merchantSeparators, "").trim()
}

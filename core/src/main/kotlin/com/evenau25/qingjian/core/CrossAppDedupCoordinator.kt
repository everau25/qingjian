/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import java.util.Locale
import kotlin.math.abs

/** Recently booked payment confirmed inside an external wallet (WeChat or Alipay). */
data class ConfirmedExternalPayment(
    val txId: Long,
    val provider: String,
    val amountCents: Long,
    val occurredAtMs: Long,
    val merchant: String,
    val direction: Direction = Direction.EXPENSE,
)

/** Incoming post-cashier detection after returning to Meituan, Meituan Waimai, Dianping, or Taobao. */
data class IncomingPostCashierDetection(
    val provider: String,
    val amountCents: Long,
    val occurredAtMs: Long,
    val merchant: String,
    val direction: Direction = Direction.EXPENSE,
    val isInternalWalletPayment: Boolean = false,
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
    ) : CrossAppDedupDecision()
}

/**
 * Pure-JVM anti-duplicate coordinator for cross-app cashier jumps:
 * `{meituan, meituan_waimai, dianping, taobao}` -> `{wechat, alipay}` -> back to merchant app.
 */
object CrossAppDedupCoordinator {
    const val CROSS_APP_DEDUP_WINDOW_MS: Long = 120_000L

    val EXTERNAL_WALLET_PROVIDERS: Set<String> = setOf("wechat", "alipay")
    val POST_CASHIER_MERCHANT_PROVIDERS: Set<String> = setOf(
        "meituan",
        "meituan_waimai",
        "dianping",
        "taobao",
    )

    private val merchantSeparators = Regex("[\\s·•:：()（）\\-—_]")

    private val genericPlatformMerchants: Set<String> = setOf(
        "未知商户", "未命名商户", "其他", "支出记账", "收入记账",
        "美团平台商户", "美团商户", "美团点评", "美团外卖", "美团消费", "美团", "美团支付",
        "美团收银台", "美团订单", "美团团购", "美团美食", "美团买菜", "美团优选", "美团闪购",
        "北京三快在线科技有限公司", "北京三快科技有限公司", "三快在线",
        "上海汉涛信息咨询有限公司", "汉涛信息", "大众点评", "大众点评商户", "大众点评消费", "点评商户",
        "淘宝平台商户", "淘宝商户", "淘宝", "淘宝网", "淘宝支出", "淘宝消费", "淘宝闪购",
        "天猫", "浙江淘宝网络有限公司", "支付宝淘宝", "饿了么", "拉扎斯网络科技",
        "微信支付", "微信支出", "微信商户", "财付通",
        "支付宝", "支付宝支出", "支付宝商户",
    )

    private val genericMerchantPatterns: List<Regex> = listOf(
        Regex("^(?:美团|大众点评|淘宝|天猫|饿了么)(?:平台)?(?:商户|订单|消费|支出|收银台|外卖)?$"),
        Regex("^(?:北京三快|上海汉涛|浙江淘宝|拉扎斯).*有限公司$"),
    )

    fun evaluate(
        incoming: IncomingPostCashierDetection,
        recentExternalPayments: List<ConfirmedExternalPayment>,
        windowMs: Long = CROSS_APP_DEDUP_WINDOW_MS,
    ): CrossAppDedupDecision {
        if (incoming.isInternalWalletPayment) return CrossAppDedupDecision.AllowNew
        if (incoming.direction != Direction.EXPENSE || incoming.amountCents <= 0L) {
            return CrossAppDedupDecision.AllowNew
        }
        val incomingProvider = normalizeProviderKey(incoming.provider) ?: return CrossAppDedupDecision.AllowNew
        if (incomingProvider !in POST_CASHIER_MERCHANT_PROVIDERS) {
            return CrossAppDedupDecision.AllowNew
        }
        val effectiveWindow = windowMs.coerceAtLeast(0L)
        val matched = recentExternalPayments
            .asSequence()
            .filter { existing ->
                val existingProvider = normalizeProviderKey(existing.provider)
                existingProvider in EXTERNAL_WALLET_PROVIDERS &&
                    existing.direction == Direction.EXPENSE &&
                    existing.amountCents == incoming.amountCents &&
                    abs(incoming.occurredAtMs - existing.occurredAtMs) <= effectiveWindow
            }
            .minWithOrNull(
                compareBy<ConfirmedExternalPayment> { abs(incoming.occurredAtMs - it.occurredAtMs) }
                    .thenByDescending { it.occurredAtMs }
                    .thenByDescending { it.txId },
            ) ?: return CrossAppDedupDecision.AllowNew

        val enriched = selectBetterMerchant(
            existingMerchant = matched.merchant,
            incomingMerchant = incoming.merchant,
        )
        return CrossAppDedupDecision.SuppressDuplicate(
            existingTxId = matched.txId,
            enrichedMerchantIfBetter = enriched,
        )
    }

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

    private fun normalizeMerchantKey(value: String): String =
        normalize(value).lowercase(Locale.ROOT).replace(merchantSeparators, "").trim()
}

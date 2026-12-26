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

import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentPage
import kotlin.math.abs

/** Isolated payment platform rule for Douyin (`com.ss.android.ugc.aweme`). */
object DouyinPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.DOUYIN
    override val isEcommerce: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true

    internal val sharedStreamPackagePatterns: List<String> = listOf(
        "*com.android.ttcjpaysdk.*",
        "*com.bytedance.ttcjpaysdk.*",
        "*com.bytedance.android.shopping.*",
        "*com.ss.android.commerce.chatbuy.*",
    )

    override val streamPackagePatterns: List<String> = sharedStreamPackagePatterns
    override val wakeActivityTokens: List<String> = listOf(
        "*CJPay*",
        "*DyPay*",
        "*Fkm*",
        "*Skm*",
        "*BuyNow*",
        "*AnnieX*",
        "*Bullet*",
    )
    override val inferredClassPrefixes: List<String> = listOf(
        "com.ss.android.ugc.aweme.",
        "com.android.ttcjpaysdk.",
        "com.bytedance.ttcjpaysdk.",
        "com.bytedance.android.shopping.",
        "com.bytedance.android.anniex.",
        "com.bytedance.ies.bullet.",
    )

    internal val prefixes = listOf(
        "com.android.ttcjpaysdk.",
        "com.bytedance.ttcjpaysdk.",
        "com.ss.android.ugc.aweme.cjpay.",
        "com.ss.android.ugc.aweme.fund.transfer.",
        "com.bytedance.android.shopping.buynow.",
        "com.ss.android.commerce.chatbuy.",
        "com.bytedance.android.anniex.container.",
    )

    internal val exact = setOf(
        "com.ss.android.ugc.aweme.bullet.ui.BulletContainerActivity",
        "com.bytedance.ies.bullet.base.ui.SimpleBulletContainerActivity",
        "com.ss.android.ugc.aweme.commerce.sdk.mall.wholepage.MallContainerActivity",
        "com.ss.android.ugc.aweme.wxapi.WXPayEntryActivity",
        "com.ss.android.ugc.livelite.wxapi.WXPayEntryActivity",
    )

    internal fun isDouyinCashier(activityName: String): Boolean =
        activityName.startsWith("com.android.ttcjpaysdk.") ||
            activityName.startsWith("com.bytedance.ttcjpaysdk.") ||
            activityName.startsWith("com.ss.android.ugc.aweme.cjpay.") ||
            activityName.startsWith("com.ss.android.ugc.aweme.fund.transfer.") ||
            activityName.endsWith(".WXPayEntryActivity") ||
            activityName.startsWith("com.alipay.") ||
            activityName.startsWith("com.unionpay.")

    internal fun isDouyinQrReceive(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        if (lower.contains("billdetail") || lower.contains("billlist") || lower.contains("recorddetail") ||
            lower.contains("billhistory") || lower.contains("transactionrecord") || lower.contains("transferrecord")
        ) return false
        return lower.contains("cjskmpayee")
    }

    internal fun isDouyinEligible(activityName: String): Boolean =
        activityName.isNotBlank() && (
            prefixes.any(activityName::startsWith) ||
                activityName in exact ||
                PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName)
            )

    internal fun isDouyinAutoProbe(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isDouyinEligible(activityName)) return false
        if (isDouyinQrReceive(activityName)) return true
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return true
    }

    internal fun classifyDouyinActivity(activityName: String): ActivityRole = when {
        activityName.isBlank() -> ActivityRole.IGNORE
        CapturePrivacy.isSensitiveActivity(activityName) -> ActivityRole.SENSITIVE
        isDouyinQrReceive(activityName) -> ActivityRole.QR_RECEIVE
        isDouyinCashier(activityName) -> ActivityRole.CASHIER
        isDouyinAutoProbe(activityName) -> ActivityRole.AUTO_PROBE
        PlatformDetectionSupport.isHistoryActivity(activityName) -> ActivityRole.HISTORY
        else -> ActivityRole.IGNORE
    }

    internal fun detectDouyinPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic {
        if (PlatformDetectionSupport.isHistoryActivity(page.activity)) {
            return DetectionDiagnostic(null, "history_activity")
        }
        val prepared = PlatformDetectionSupport.preparePage(page)
        PlatformDetectionSupport.checkCommonPrelude(
            page = page,
            prepared = prepared,
            blockedHeaders = PlatformDetectionSupport.ecommerceBlockedHeaders,
            includeEcommerceSummary = true,
        )?.let { return it }

        if (isDouyinQrReceive(page.activity)) {
            return PlatformDetectionSupport.diagnoseQrReceiveIncome(page, prepared, ctx)
        }

        if (page.activity.endsWith("TransferReceiveActivity")) {
            val tier1ActualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.orderedTexts)
            val hasIncome = prepared.texts.any { value ->
                val status = PlatformDetectionSupport.cleanStatusLine(value)
                    .replace(PlatformDetectionSupport.whitespace, "")
                status in setOf("已收款", "已收钱", "收款成功", "已到账", "收款到账")
            }
            if (!hasIncome) {
                return DetectionDiagnostic(
                    null,
                    "no_income_status",
                    PlatformDetectionSupport.buildSignals(prepared, "none", tier1ActualAmounts, includeEcommerceSummary = true),
                )
            }
            val receivedAtMs = PlatformDetectionSupport.receivedTimeMs(page.texts)
                ?: PlatformDetectionSupport.anyPaymentTimeMs(page.texts)
            if (receivedAtMs != null && abs(ctx.nowMs - receivedAtMs) > PlatformDetectionSupport.INCOME_RECENCY_WINDOW_MS) {
                return DetectionDiagnostic(
                    null,
                    "stale_income_time",
                    PlatformDetectionSupport.buildSignals(prepared, "income", tier1ActualAmounts, includeEcommerceSummary = true),
                )
            }
            val selectedIncome = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, tier1ActualAmounts)
            return PlatformDetectionSupport.finalizeSingleAmountMatch(
                page = page,
                texts = prepared.texts,
                selectedAmounts = selectedIncome,
                visitId = ctx.visitId,
                direction = Direction.INCOME,
                matchedReason = "matched_income",
                receivedAtMs = receivedAtMs,
                signals = PlatformDetectionSupport.buildSignals(
                    prepared,
                    "income",
                    tier1ActualAmounts,
                    selectedIncome,
                    includeEcommerceSummary = true,
                ),
            )
        }

        return PlatformDetectionSupport.diagnoseStandardEcommerce(
            page = page,
            prepared = prepared,
            ctx = ctx,
            dedicatedCashier = isDouyinCashier(page.activity),
        )
    }

    override fun isCashierInitiationActivity(activityName: String): Boolean = isDouyinCashier(activityName)
    override fun isQrReceiveActivity(activityName: String): Boolean = isDouyinQrReceive(activityName)
    override fun isEligibleActivity(activityName: String): Boolean = isDouyinEligible(activityName)
    override fun isAutoProbeActivity(activityName: String): Boolean = isDouyinAutoProbe(activityName)
    override fun classifyActivity(activityName: String): ActivityRole = classifyDouyinActivity(activityName)
    override fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic = detectDouyinPage(page, ctx)
    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (direction == Direction.INCOME) "抖音收款" else "抖音商城消费"
}

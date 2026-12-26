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

/** Isolated payment platform rule for JD (`com.jingdong.app.mall`). */
object JdPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.JD
    override val isEcommerce: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true
    override val streamPackagePatterns: List<String> = listOf(
        "*com.jd.*",
        "*com.wangyin.payment.jdpaysdk.*",
    )
    override val wakeActivityTokens: List<String> = listOf(
        "*Dcep*",
        "*MixPay*",
    )
    override val inferredClassPrefixes: List<String> = listOf(
        "com.jingdong.",
        "com.jd.",
        "com.jdt.dcep.",
        "com.wangyin.payment.jdpaysdk.",
    )

    private val prefixes = listOf(
        "com.jd.lib.cashier.",
        "com.jingdong.app.mall.bundle.cashierfinish.",
        "com.jd.cashier.",
        "com.jd.lib.jdpaysdk.",
        "com.jd.lib.dcepsdk.",
        "com.jdt.dcep.paysdk.",
        "com.jingdong.app.mall.open.JDPayResult",
        "com.wangyin.payment.jdpaysdk.",
        "com.jd.lib.settlement.completeorder.",
    )

    private val exact = setOf(
        "com.jingdong.app.mall.wxapi.WXPayEntryActivity",
        "com.jingdong.app.mall.WebActivity",
        "com.jingdong.common.hybrid.HybridActivity",
    )

    override fun isCashierInitiationActivity(activityName: String): Boolean =
        prefixes.any(activityName::startsWith) ||
            activityName.endsWith(".WXPayEntryActivity") ||
            activityName.startsWith("com.alipay.") ||
            activityName.startsWith("com.unionpay.")

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return !lower.contains("orderdetail") && (
            prefixes.any(activityName::startsWith) ||
                activityName in exact ||
                PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName)
            )
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return true
    }

    override fun classifyActivity(activityName: String): ActivityRole = when {
        activityName.isBlank() -> ActivityRole.IGNORE
        CapturePrivacy.isSensitiveActivity(activityName) -> ActivityRole.SENSITIVE
        isCashierInitiationActivity(activityName) -> ActivityRole.CASHIER
        isAutoProbeActivity(activityName) -> ActivityRole.AUTO_PROBE
        PlatformDetectionSupport.isHistoryActivity(activityName) -> ActivityRole.HISTORY
        else -> ActivityRole.IGNORE
    }

    override fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic {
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
        return PlatformDetectionSupport.diagnoseStandardEcommerce(
            page = page,
            prepared = prepared,
            ctx = ctx,
            dedicatedCashier = isCashierInitiationActivity(page.activity),
        )
    }

    override fun defaultMerchant(direction: Direction, compact: String): String = "京东消费"
}

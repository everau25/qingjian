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

/** Isolated payment platform rule for Pinduoduo (`com.xunmeng.pinduoduo`). */
object PddPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.PINDUODUO
    override val isEcommerce: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true
    override val wakeActivityTokens: List<String> = listOf(
        "*NewPage*",
        "*Lego*",
    )

    private val exactContainers = setOf(
        "com.xunmeng.pinduoduo.wxapi.WXPayEntryActivity",
        "com.xunmeng.pinduoduo.activity.NewPageActivity",
        "com.xunmeng.pinduoduo.activity.NewPageFoldActivity",
        "com.xunmeng.pinduoduo.activity.NewPageMaskActivity",
        "com.xunmeng.pinduoduo.app_activity.lego.LegoContainerTitanActivity",
    )

    private val rootExact = setOf(
        "com.xunmeng.pinduoduo.app_pay.core.PayActivity",
        "com.xunmeng.pinduoduo.wallet.jsapi.WalletApiActivity",
    )

    override fun isCashierInitiationActivity(activityName: String): Boolean =
        activityName.startsWith("com.xunmeng.pinduoduo.app_pay.") ||
            activityName.startsWith("com.xunmeng.pinduoduo.wallet.") ||
            activityName.startsWith("com.xunmeng.pinduoduo.auth_pay.") ||
            activityName.endsWith(".WXPayEntryActivity") ||
            activityName.startsWith("com.alipay.") ||
            activityName.startsWith("com.unionpay.")

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return !lower.contains(".sign.") && (
            activityName.startsWith("com.xunmeng.pinduoduo.app_pay.") ||
                activityName.startsWith("com.xunmeng.pinduoduo.wallet.") ||
                activityName.startsWith("com.xunmeng.pinduoduo.auth_pay.") ||
                activityName in exactContainers ||
                PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName)
            )
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return activityName in rootExact ||
            activityName in exactContainers ||
            activityName.startsWith("com.xunmeng.pinduoduo.wallet.pay.internal.") ||
            activityName.startsWith("com.xunmeng.pinduoduo.auth_pay.") ||
            PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName)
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

    override fun defaultMerchant(direction: Direction, compact: String): String = "拼多多消费"
}

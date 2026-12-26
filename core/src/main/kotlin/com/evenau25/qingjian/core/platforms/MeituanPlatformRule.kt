/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.platforms

import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentPage

/**
 * Isolated payment platform rule for Meituan (`com.sankuai.meituan`).
 * Zero-idle-wakeup on home/feed/poi/menu/review; 45s bounded post-cashier window for
 * group-buy vouchers, takeout orders, bikes, power banks, and Meituan Wallet/Pay.
 */
object MeituanPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.MEITUAN
    override val isEcommerce: Boolean = true
    override val isMeituanFamily: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true
    override val supportsPostCashierWindow: Boolean = true
    override val postCashierWindowMs: Long = MeituanFamilySupport.POST_CASHIER_WINDOW_MS
    override val streamPackagePatterns: List<String> = MeituanFamilySupport.STREAM_PACKAGE_PATTERNS
    override val wakeActivityTokens: List<String> = MeituanFamilySupport.COMMON_WAKE_ACTIVITY_TOKENS
    override val inferredClassPrefixes: List<String> = listOf(
        "com.sankuai.meituan.",
        "com.meituan.",
    )

    override fun isPostCaptureBounceActivity(activity: String): Boolean =
        MeituanFamilySupport.isPostCaptureBounceActivity(activity)

    override fun classifyActivity(activityName: String): ActivityRole =
        MeituanFamilySupport.classifyActivity(activityName)

    override fun isEligibleActivity(activityName: String): Boolean =
        MeituanFamilySupport.isEligibleActivity(activityName)

    override fun isAutoProbeActivity(activityName: String): Boolean =
        MeituanFamilySupport.isAutoProbeActivity(activityName)

    override fun isCashierInitiationActivity(activityName: String): Boolean =
        MeituanFamilySupport.isCashierActivity(activityName)

    override fun isPostCashierResultActivity(activityName: String): Boolean =
        MeituanFamilySupport.isPostCashierResultActivity(activityName)

    override fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic =
        MeituanFamilySupport.detectPage(page, ctx)

    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (direction == Direction.INCOME) "美团退款" else "美团消费"

    override fun extractOverrides(
        lines: List<LocalOcrLine>,
        compact: String,
        ctx: ParseContext,
    ): PlatformParseHints = MeituanFamilySupport.extractOverrides(lines)
}

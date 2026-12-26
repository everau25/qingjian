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

import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentPage

/** Isolated payment platform rule for Douyin Mall (`com.ss.android.ugc.livelite`). */
object DouyinMallPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.DOUYIN_MALL
    override val isEcommerce: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true
    override val streamPackagePatterns: List<String> = DouyinPlatformRule.sharedStreamPackagePatterns
    override val wakeActivityTokens: List<String> = listOf(
        "*ChatBuy*",
        "*CJPay*",
        "*DyPay*",
        "*BuyNow*",
        "*AnnieX*",
        "*Bullet*",
    )
    override val inferredClassPrefixes: List<String> = listOf(
        "com.ss.android.ugc.livelite.",
        "com.ss.android.commerce.chatbuy.",
    )

    override fun isCashierInitiationActivity(activityName: String): Boolean =
        DouyinPlatformRule.isDouyinCashier(activityName)

    override fun isQrReceiveActivity(activityName: String): Boolean =
        DouyinPlatformRule.isDouyinQrReceive(activityName)

    override fun isEligibleActivity(activityName: String): Boolean =
        DouyinPlatformRule.isDouyinEligible(activityName)

    override fun isAutoProbeActivity(activityName: String): Boolean =
        DouyinPlatformRule.isDouyinAutoProbe(activityName)

    override fun classifyActivity(activityName: String): ActivityRole =
        DouyinPlatformRule.classifyDouyinActivity(activityName)

    override fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic =
        DouyinPlatformRule.detectDouyinPage(page, ctx)

    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (direction == Direction.INCOME) "抖音收款" else "抖音商城消费"
}

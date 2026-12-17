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
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.ActivityRole
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.core.platforms.PlatformDetectionSupport
import com.evenau25.qingjian.core.platforms.WechatPlatformRule

/**
 * Compatibility façade delegating all 11 payment-app Activity classifications cleanly to
 * [PaymentPlatformRegistry] (zero monolithic `when (packageName)`).
 */
object PaymentActivityRegistry {
    const val WECHAT_FRAMEWORK_RESULT = WechatPlatformRule.WECHAT_FRAMEWORK_RESULT
    const val WECHAT_LITE_RESULT = WechatPlatformRule.WECHAT_LITE_RESULT
    const val WECHAT_LITE_OPAQUE_RESULT = WechatPlatformRule.WECHAT_LITE_OPAQUE_RESULT
    const val WECHAT_REMITTANCE_DETAIL = WechatPlatformRule.WECHAT_REMITTANCE_DETAIL

    val DEDICATED_WECHAT_RESULTS: Set<String> = WechatPlatformRule.DEDICATED_WECHAT_RESULTS
    val WECHAT_ORDER_INFO_ACTIVITIES: Set<String> = WechatPlatformRule.WECHAT_ORDER_INFO_ACTIVITIES

    fun classifyActivity(packageName: String, activity: String): ActivityRole =
        PaymentPlatformRegistry.ruleFor(packageName)?.classifyActivity(activity) ?: ActivityRole.IGNORE

    fun isHistoryActivity(activity: String): Boolean =
        PlatformDetectionSupport.isHistoryActivity(activity)

    fun isWechatOrderInfoResult(packageName: String, activity: String): Boolean =
        packageName == PaymentApps.WECHAT && WechatPlatformRule.isOrderInfoResult(activity)

    fun isWechatRemittanceDetailActivity(packageName: String, activity: String): Boolean =
        packageName == PaymentApps.WECHAT && WechatPlatformRule.isRemittanceDetailActivity(activity)

    fun isWechatTransferIncomeHost(packageName: String, activity: String): Boolean =
        packageName == PaymentApps.WECHAT && WechatPlatformRule.isTransferIncomeHost(activity)

    fun isWechatOutgoingTransferHost(packageName: String, activity: String): Boolean =
        packageName == PaymentApps.WECHAT && WechatPlatformRule.isOutgoingTransferHost(activity)

    fun isQrReceiveActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isQrReceiveActivity(activity) ?: false

    fun isCashierActivity(packageName: String, activity: String): Boolean =
        isCashierInitiationActivity(packageName, activity)

    fun isCashierInitiationActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isCashierInitiationActivity(activity) ?: false

    fun isDedicatedEcommerceCashier(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.let { rule ->
            rule.classifyActivity(activity) == ActivityRole.CASHIER
        } ?: false

    fun isPaymentSessionInitiationActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isPaymentSessionInitiationActivity(activity) ?: false

    fun isEphemeralNfcResultActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isEphemeralNfcResultActivity(activity) ?: false

    fun isPostCashierResultActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isPostCashierResultActivity(activity) ?: false

    fun isEligibleActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isEligibleActivity(activity) ?: false

    fun isAutoProbeActivity(packageName: String, activity: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.isAutoProbeActivity(activity) ?: false

    fun supportsPostCashierWindow(packageName: String): Boolean =
        PaymentPlatformRegistry.ruleFor(packageName)?.supportsPostCashierWindow ?: false

    fun postCashierWindowMs(packageName: String): Long =
        PaymentPlatformRegistry.ruleFor(packageName)?.postCashierWindowMs ?: 45_000L
}

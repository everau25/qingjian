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

import com.evenau25.qingjian.core.platforms.DetectionContext
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.core.platforms.PlatformDetectionSupport
import com.evenau25.qingjian.core.platforms.WechatPlatformRule

/**
 * Top-level payment page detector delegating all platform-specific rules to
 * [PaymentPlatformRegistry] across all 11 supported apps.
 */
object PaymentPageDetector {
    const val WECHAT_FRAMEWORK_RESULT = PaymentActivityRegistry.WECHAT_FRAMEWORK_RESULT
    const val WECHAT_LITE_RESULT = PaymentActivityRegistry.WECHAT_LITE_RESULT
    const val WECHAT_LITE_OPAQUE_RESULT = PaymentActivityRegistry.WECHAT_LITE_OPAQUE_RESULT
    const val WECHAT_REMITTANCE_DETAIL = PaymentActivityRegistry.WECHAT_REMITTANCE_DETAIL
    const val WECHAT_INCOME_RECENCY_WINDOW_MS = PlatformDetectionSupport.INCOME_RECENCY_WINDOW_MS

    fun isQrReceiveActivity(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isQrReceiveActivity(packageName, activity)

    fun eligibleActivity(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isEligibleActivity(packageName, activity)

    /** Identifies an unaccepted WeChat incoming transfer screen so callers can track the accept transition. */
    fun isPendingWechatReceipt(page: PaymentPage): Boolean =
        WechatPlatformRule.isPendingReceipt(page)

    /** Parses the explicit receive timestamp (收钱时间/收款时间/到账时间) when present on a transfer receipt. */
    fun receivedTimeMs(rawTexts: List<String>): Long? =
        PlatformDetectionSupport.receivedTimeMs(rawTexts)

    fun diagnose(
        page: PaymentPage,
        visitId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        recentReceiptTransition: Boolean = false,
        recentCashierTransition: Boolean = false,
    ): DetectionDiagnostic {
        if (CapturePrivacy.sensitive(page)) return DetectionDiagnostic(null, "sensitive")
        val rule = PaymentPlatformRegistry.ruleFor(page.packageName)
            ?: return DetectionDiagnostic(null, "ineligible_activity")
        if (!rule.isEligibleActivity(page.activity)) {
            return DetectionDiagnostic(null, "ineligible_activity")
        }
        return rule.detectPage(
            page = page,
            ctx = DetectionContext(
                visitId = visitId,
                nowMs = nowMs,
                recentReceiptTransition = recentReceiptTransition,
                recentCashierTransition = recentCashierTransition,
            ),
        )
    }

    fun detect(
        page: PaymentPage,
        visitId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        recentReceiptTransition: Boolean = false,
        recentCashierTransition: Boolean = false,
    ): PaymentMatch? = diagnose(page, visitId, nowMs, recentReceiptTransition, recentCashierTransition).match
}

/** Claim the first valid frame immediately. This gate deduplicates events, not ledger bills. */
class PaymentGate {
    private var current: String? = null
    private val claimed = LinkedHashSet<String>()

    @Synchronized
    fun observe(match: PaymentMatch?): Boolean {
        current = match?.eventIdentity
        return match != null && match.eventIdentity !in claimed
    }

    @Synchronized
    fun claim(match: PaymentMatch): Boolean {
        if (current != match.eventIdentity || match.eventIdentity in claimed) return false
        claimed += match.eventIdentity
        if (claimed.size > 256) claimed.remove(claimed.first())
        return true
    }

    @Synchronized
    fun release(match: PaymentMatch) {
        claimed.remove(match.eventIdentity)
    }

    @Synchronized
    fun reset() {
        current = null
        claimed.clear()
    }
}

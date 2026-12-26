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

/** Activity classification role used across Pure-Root monitor, session tracker, and page detector. */
enum class ActivityRole {
    AUTO_PROBE,
    CASHIER,
    POST_CASHIER_RESULT,
    QR_RECEIVE,
    HISTORY,
    SENSITIVE,
    IGNORE,
}

/** Per-frame detection context supplied by Pure-Root visit/session tracking. */
data class DetectionContext(
    val visitId: String? = null,
    val nowMs: Long = System.currentTimeMillis(),
    val recentReceiptTransition: Boolean = false,
    val recentCashierTransition: Boolean = false,
)

/** Per-screenshot parse context supplied to platform-specific OCR overrides. */
data class ParseContext(
    val width: Int,
    val height: Int,
    val capturedAt: Long,
    val livePaymentAt: Long? = null,
    val expenseOnly: Boolean = false,
    val automatic: Boolean = false,
)

/** Platform-specific hints merged into [com.evenau25.qingjian.core.LocalOcrBillParser]. */
data class PlatformParseHints(
    val preferredAmountCents: Long? = null,
    val extraAcceptedExpense: Boolean = false,
)

/**
 * Isolated plugin contract for each supported payment platform.
 * Adding or updating one platform must never require editing another platform's rule file.
 */
interface PaymentPlatformRule {
    val app: PaymentApp

    /** True for e-commerce / local-life merchant platforms (Taobao, Meituan family, PDD, JD, Douyin/Mall). */
    val isEcommerce: Boolean get() = false

    /** True for Meituan-ecosystem apps (Meituan, Meituan Waimai, Dianping). */
    val isMeituanFamily: Boolean get() = false

    /** True for standalone external wallet providers (WeChat, Alipay). */
    val isExternalWallet: Boolean get() = false

    /** True when post-cashier captures participate in 120s cross-app deduplication against external wallets. */
    val participatesInPostCashierDedup: Boolean get() = false

    /** Canonical transaction-identity and provider scope (defaults to [PaymentApp.providerKey]). */
    val identityScope: String get() = app.providerKey

    /** Additional third-party/SDK wildcard package patterns watched in `logcat -b events` beyond `*$packageName*`. */
    val streamPackagePatterns: List<String> get() = emptyList()

    /** Platform-specific payment/cashier/receipt activity glob tokens for UID-0 event stream wakeup. */
    val wakeActivityTokens: List<String> get() = emptyList()

    /** Class-name prefixes used to infer [PaymentApp.packageName] for slashless 4-field `wm_on_resume_called` lines. */
    val inferredClassPrefixes: List<String> get() = listOf("${app.packageName}.")

    /** True for platforms whose browsing containers must stay IGNORE until a verified cashier jump opens a bounded window. */
    val supportsPostCashierWindow: Boolean get() = false

    /** Bounded post-cashier result window (default 45 seconds). */
    val postCashierWindowMs: Long get() = 45_000L

    /** True for cashier bridge activities that bounce back briefly right after capture and must not re-arm post-cashier mode. */
    fun isPostCaptureBounceActivity(activity: String): Boolean = false

    fun classifyActivity(activityName: String): ActivityRole

    fun isEligibleActivity(activityName: String): Boolean

    fun isAutoProbeActivity(activityName: String): Boolean

    fun isCashierInitiationActivity(activityName: String): Boolean = false

    fun isPaymentSessionInitiationActivity(activityName: String): Boolean = isCashierInitiationActivity(activityName)

    fun isPostCashierResultActivity(activityName: String): Boolean = false

    fun isQrReceiveActivity(activityName: String): Boolean = false

    fun isEphemeralNfcResultActivity(activityName: String): Boolean = false

    fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic

    fun defaultMerchant(direction: Direction, compact: String): String

    fun extractOverrides(lines: List<LocalOcrLine>, compact: String, ctx: ParseContext): PlatformParseHints =
        PlatformParseHints()
}

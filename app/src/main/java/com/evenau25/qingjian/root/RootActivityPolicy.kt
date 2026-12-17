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
package com.evenau25.qingjian.root

import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.OcrTextLexicon
import com.evenau25.qingjian.core.PaymentActivityRegistry
import com.evenau25.qingjian.core.PaymentApps

/**
 * Strict pre-capture Activity policy, retry cadence, and post-cashier window rules
 * for Pure Root Mode across all 11 supported payment platforms.
 */
object RootActivityPolicy {
    const val INITIAL_PROBE_DELAY_MS = 220L
    const val ACTIVE_PAYMENT_RETRY_DELAY_MS = 120L
    const val MAX_ACTIVE_PAYMENT_PROBES = 60
    const val POST_CASHIER_RESULT_WINDOW_MS = 45_000L
    const val MAX_POST_CASHIER_PROBES = 25
    const val POST_CASHIER_TRANSITION_MAX_ATTEMPT = 12
    const val QR_RECEIVE_RETRY_DELAY_MS = 1_200L
    const val MAX_QR_RECEIVE_PROBES = 100
    const val RESUME_DEDUP_WINDOW_MS = 500L
    const val SAME_ACTIVITY_PAUSE_GRACE_MS = 300L
    const val FREEZE_DETECT_LAG_MS = 3_000L
    const val STALE_EVENT_LAG_MS = 4_000L
    const val ACTIVE_WAKE_PING_INTERVAL_MS = 1_500L
    const val POST_CAPTURE_BOUNCE_SUPPRESS_MS = 3_000L

    private val POST_CASHIER_WINDOW_PACKAGES = setOf(
        PaymentApps.TAOBAO,
        PaymentApps.MEITUAN,
        PaymentApps.MEITUAN_WAIMAI,
        PaymentApps.DIANPING,
    )

    private val MEITUAN_FAMILY_PACKAGES = setOf(
        PaymentApps.MEITUAN,
        PaymentApps.MEITUAN_WAIMAI,
        PaymentApps.DIANPING,
    )

    private val WHITESPACE = Regex("\\s+")

    fun isFreezeLag(lagMs: Long): Boolean = lagMs > FREEZE_DETECT_LAG_MS
    fun isStaleEventLag(lagMs: Long): Boolean = lagMs > STALE_EVENT_LAG_MS

    fun supportsPostCashierWindow(packageName: String): Boolean =
        packageName in POST_CASHIER_WINDOW_PACKAGES ||
            PaymentActivityRegistry.supportsPostCashierWindow(packageName)

    fun postCashierWindowMs(packageName: String): Long =
        if (supportsPostCashierWindow(packageName)) {
            PaymentActivityRegistry.postCashierWindowMs(packageName).coerceAtLeast(POST_CASHIER_RESULT_WINDOW_MS)
        } else {
            POST_CASHIER_RESULT_WINDOW_MS
        }

    fun isWithinPostCashierWindow(
        packageName: String,
        recentCashierAtElapsedMs: Long?,
        nowElapsedMs: Long,
    ): Boolean {
        if (recentCashierAtElapsedMs == null || !supportsPostCashierWindow(packageName)) return false
        return (nowElapsedMs - recentCashierAtElapsedMs) in 0L..postCashierWindowMs(packageName)
    }

    /**
     * Suppresses rapid (3s) post-capture bounce-backs into Taobao / Meituan family cashier
     * bridge activities so closing a receipt does not re-arm a stale 45s post-cashier window.
     */
    fun isRecentPostCaptureBounce(
        packageName: String,
        activity: String,
        lastCapturedAtElapsedMs: Long?,
        nowElapsedMs: Long,
    ): Boolean {
        if (lastCapturedAtElapsedMs == null) return false
        val isBounceActivity = when (packageName) {
            PaymentApps.TAOBAO ->
                activity == "com.alipay.android.app.pay.MiniLaucherActivity" ||
                    activity.startsWith("com.taobao.tao.alipay.cashdesk.")
            in MEITUAN_FAMILY_PACKAGES ->
                activity == "com.alipay.android.app.pay.MiniLaucherActivity" ||
                    activity.endsWith(".WXPayEntryActivity") ||
                    activity.contains("MTCashier") ||
                    activity.contains("HybridCashier") ||
                    activity.contains("PayDesk") ||
                    activity.endsWith("CashierActivity")
            else -> false
        }
        if (!isBounceActivity) return false
        return (nowElapsedMs - lastCapturedAtElapsedMs) in 0L until POST_CAPTURE_BOUNCE_SUPPRESS_MS
    }

    /** Monotonically non-decreasing retry cadence for post-cashier mini-app containers. */
    fun postCashierRetryDelayMs(attempt: Int): Long = when {
        attempt <= 5 -> ACTIVE_PAYMENT_RETRY_DELAY_MS
        attempt <= 14 -> 500L
        else -> 800L
    }

    /**
     * Transition-pending reasons in post-cashier mode (checkout redirect / loading).
     * Strictly disjoint from [isPostCashierAmountWaitReason], `history_header`, and `sensitive*`.
     */
    fun isPostCashierTransitionReason(reason: String): Boolean =
        reason == "no_expense_status" ||
            reason == "no_meituan_post_cashier_status" ||
            reason.startsWith("ecommerce_prohibited:") ||
            reason.startsWith("meituan_prohibited:")

    /**
     * Status-confirmed reasons awaiting amount hydration or user scroll.
     * Strictly disjoint from [isPostCashierTransitionReason], `history_header`, and `sensitive*`.
     */
    fun isPostCashierAmountWaitReason(reason: String): Boolean =
        reason.startsWith("amounts_count:") ||
            reason == "taobao_flash_structure" ||
            reason == "taobao_structure" ||
            reason == "non_positive_amount"

    fun isQrReceiveActivity(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isQrReceiveActivity(packageName, activity)

    fun isWechatPendingReceiptHost(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isWechatTransferIncomeHost(packageName, activity)

    fun isHardSensitiveActivity(activity: String): Boolean =
        CapturePrivacy.isSensitiveActivity(activity)

    fun isHistoryActivity(activity: String): Boolean =
        PaymentActivityRegistry.isHistoryActivity(activity)

    fun shouldAutoProbe(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isAutoProbeActivity(packageName, activity)

    fun isCashierInitiationActivity(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isCashierInitiationActivity(packageName, activity)

    fun isPaymentSessionInitiationActivity(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isPaymentSessionInitiationActivity(packageName, activity)

    fun isPostCashierResultActivity(packageName: String, activity: String): Boolean =
        PaymentActivityRegistry.isPostCashierResultActivity(packageName, activity)

    /** Pre-capture gate for explicit user shake or QS tile capture in Pure Root Mode. */
    fun allowManualShake(packageName: String?, activity: String?): Boolean {
        if (!CapturePrivacy.manualPackageAllowed(packageName)) return false
        if (!activity.isNullOrBlank() && isHardSensitiveActivity(activity)) return false
        return true
    }

    /** Identifies an active payment/transfer/receive-pending screen inside a shared container. */
    fun isPaymentInProgressText(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        val compactLines = texts.map { it.replace(WHITESPACE, "") }.filter(String::isNotEmpty)
        if (compactLines.isEmpty()) return false
        val joined = compactLines.joinToString("|")
        if (COMPLETED_RESULT_MARKERS.any(joined::contains)) return false
        if (WALLET_HOME_EXCLUSIONS.any(joined::contains) &&
            WALLET_HOME_OVERRIDE_KEYWORDS.none(joined::contains)
        ) {
            return false
        }
        val hasOutgoingAwaiting = compactLines.any { WAITING_OTHER_PARTY_RECEIPT.containsMatchIn(it) }
        if ((joined.contains("退还给你") || hasOutgoingAwaiting) &&
            ACTIVE_AUTH_KEYWORDS.none(joined::contains)
        ) {
            return false
        }
        val filtered = compactLines.joinToString("|") { it.replace(WAITING_OTHER_PARTY_RECEIPT, "") }
        return PAYMENT_IN_PROGRESS_KEYWORDS.any(filtered::contains)
    }

    /** True when a WeChat remittance screen is currently waiting for the user to tap accept. */
    fun isPendingReceiptText(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        val compactLines = texts.map { it.replace(WHITESPACE, "") }.filter(String::isNotEmpty)
        if (compactLines.isEmpty()) return false
        val joined = compactLines.joinToString("|")
        if (COMPLETED_RESULT_MARKERS.any(joined::contains)) return false
        if (joined.contains("退还给你") || compactLines.any { WAITING_OTHER_PARTY_RECEIPT.containsMatchIn(it) }) {
            return false
        }
        return OcrTextLexicon.WECHAT_PENDING_RECEIPT_MARKERS.any(joined::contains)
    }

    /** True when a QR-receive screen is displaying its idle waiting QR UI. */
    fun isQrReceiveWaitText(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        val joined = texts.joinToString("|") { it.replace(WHITESPACE, "") }
        return QR_RECEIVE_WAIT_KEYWORDS.any(joined::contains)
    }

    private val WAITING_OTHER_PARTY_RECEIPT = OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_ANY

    private val WALLET_HOME_EXCLUSIONS = listOf(
        "我的零钱", "零钱明细", "余额查询", "账户明细", "交易明细", "历史明细", "转账记录",
        "账单查询", "资产总览", "我的账户", "理财", "贷款", "加入购物车", "商品详情", "店铺推荐", "猜你喜欢",
    )

    private val WALLET_HOME_OVERRIDE_KEYWORDS = listOf(
        "支付方式", "付款方式", "确认支付", "确认付款", "请输入支付密码",
        "确认订单", "提交订单", "转账金额", "付款金额", "确认转账", "确认汇款",
    )

    private val COMPLETED_RESULT_MARKERS = listOf(
        "转账成功", "支付成功", "付款成功", "付款已成功", "交易成功",
        "碰一下支付成功", "碰一下付款成功", "碰一下支付完成",
        "订单支付成功", "订单已支付", "下单成功", "已下单", "购买成功", "买单成功",
        "汇款成功", "已受理", "到账成功", "扣款成功",
        "支付完成", "付款完成", "转账完成", "交易完成",
        "已收钱", "已收款", "己收钱", "己收款", "收款成功", "收钱成功",
        "收款到账", "二维码收款到账", "微信收款到账",
    )

    private val ACTIVE_AUTH_KEYWORDS = listOf(
        "确认付款", "确认支付", "立即付款", "立即支付",
        "请输入支付密码", "输入支付密码", "输入密码", "请验证指纹", "指纹支付", "支付中", "正在支付",
    )

    private val PAYMENT_IN_PROGRESS_KEYWORDS = listOf(
        "确认付款", "确认支付", "立即付款", "立即支付", "指纹支付", "刷脸支付", "面容支付",
        "验证指纹", "请验证指纹", "指纹验证", "安全验证", "身份验证", "验证身份",
        "面容验证", "人脸验证", "刷脸验证", "安全支付中", "付款处理中", "支付处理中",
        "验证通过", "指纹验证通过", "请输入支付密码", "输入支付密码", "输入密码", "使用密码",
        "支付中", "正在支付", "付款中", "选择付款方式", "付款方式", "支付方式", "微信支付",
        "转账金额", "转账给", "添加转账说明", "确认转账", "立即转账", "确认转出",
        "付款给", "向商家付款", "向商家付钱", "付款金额", "消费金额", "添加备注",
        "付款码", "向商家付款码", "免密支付", "免密支付中", "碰一下支付中", "碰一下支付",
        "正在付款", "花呗", "余额宝", "支付宝付款", "同意协议并付款",
        "确认订单", "提交订单", "去支付", "去结算", "京东支付", "京东白条", "白条支付",
        "多多支付", "抖音支付", "抖音月付", "美团支付", "美团月付", "美团钱包",
        "农行掌银", "农业银行", "掌银支付", "确认汇款", "云闪付", "银联支付",
        "支付结果查询", "查询支付结果", "订单处理中", "正在跳转", "正在确认支付",
        "待你收款", "待你确认收款", "待确认收款", "待收款", "确认收款", "确认收钱", "立即收款",
        "24小时内未确认", "1天内未确认",
    )

    private val QR_RECEIVE_WAIT_KEYWORDS = listOf(
        "二维码收款", "扫一扫向我付钱", "个人收款码", "向我付钱", "设置金额",
        "保存收款码", "收款小账本", "商家收款", "支付宝收钱", "收钱码", "保存图片", "正在付款",
    )
}

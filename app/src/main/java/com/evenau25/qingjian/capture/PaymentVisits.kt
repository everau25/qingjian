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
package com.evenau25.qingjian.capture

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentActivityRegistry
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.PaymentMatch
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.PaymentPageDetector
import java.util.UUID
import kotlin.math.abs

/**
 * Tracks payment-page visits across window ID rotations so retained result screens
 * do not duplicate after backgrounding, while ephemeral NFC (`NResPageActivity`)
 * and QR-receive screens rotate cleanly for genuinely new payments.
 */
@SuppressLint("ApplySharedPref", "UseKtx")
class PaymentVisits private constructor(private val preferences: SharedPreferences) {
    constructor(context: Context, name: String = "payment_visits") :
        this(context.getSharedPreferences(name, Context.MODE_PRIVATE))

    companion object {
        const val EPHEMERAL_NFC_ROTATE_INTERVAL_MS = 60_000L

        val RESET_KEYWORDS = listOf(
            "确认付款", "确认支付", "确认转账", "确认汇款",
            "立即支付", "立即付款", "提交订单", "确认订单",
            "请输入支付密码", "请输入付款密码", "请输入交易密码",
        )

        fun forTesting(preferences: SharedPreferences): PaymentVisits =
            PaymentVisits(preferences)

        fun isNavigation(packageName: String, activity: String): Boolean = PaymentApps.supported(packageName) &&
            (activity in setOf("com.alipay.mobile.quinox.LauncherActivity", "com.eg.android.AlipayGphone.AlipayLogin") ||
                (activity.endsWith("UI") || activity.endsWith("Activity")) &&
                !PaymentPageDetector.eligibleActivity(packageName, activity))
    }

    @Synchronized
    fun beginVisit(packageName: String) {
        begin(packageName)
    }

    @Synchronized
    fun diagnose(
        page: PaymentPage,
        nowMs: Long = System.currentTimeMillis(),
        recentReceiptTransition: Boolean = false,
        recentCashierTransition: Boolean = false,
    ): DetectionDiagnostic {
        if (isNavigation(page.packageName, page.activity)) {
            check(preferences.edit().putBoolean("${page.packageName}.navigation", true).commit())
            return DetectionDiagnostic(null, "navigation")
        }
        val first = PaymentPageDetector.diagnose(
            page,
            nowMs = nowMs,
            recentReceiptTransition = recentReceiptTransition,
            recentCashierTransition = recentCashierTransition,
        )
        val match = first.match
        if (match == null) {
            if (page.editable ||
                PaymentPageDetector.isPendingWechatReceipt(page) ||
                page.texts.any { text -> RESET_KEYWORDS.any(text::contains) }
            ) {
                begin(page.packageName)
            }
            return first
        }
        if (match.transactionId != null ||
            (match.direction == Direction.INCOME && PaymentPageDetector.receivedTimeMs(page.texts) != null)
        ) {
            return first
        }
        val window = "${page.windowId}|${page.activity}"
        val previous = preferences.getString("${page.packageName}.result", null)
        val lastResultAt = preferences.getLong("${page.packageName}.result_at", 0L)
        val qrReceive = PaymentPageDetector.isQrReceiveActivity(page.packageName, page.activity)
        val navigatedSinceResult = preferences.getBoolean("${page.packageName}.navigation", false)
        val ephemeralNfcNewVisit = previous != null &&
            previous != window &&
            PaymentActivityRegistry.isEphemeralNfcResultActivity(page.packageName, page.activity) &&
            (lastResultAt <= 0L || abs(nowMs - lastResultAt) >= EPHEMERAL_NFC_ROTATE_INTERVAL_MS)
        if ((navigatedSinceResult && previous != null && (previous != window || qrReceive)) ||
            ephemeralNfcNewVisit
        ) {
            begin(page.packageName)
        }
        val visit = preferences.getString(page.packageName, null) ?: window.also {
            check(preferences.edit().putString(page.packageName, it).commit())
        }
        check(
            preferences.edit()
                .putString("${page.packageName}.result", window)
                .putLong("${page.packageName}.result_at", nowMs)
                .putBoolean("${page.packageName}.navigation", false)
                .commit(),
        )
        return PaymentPageDetector.diagnose(
            page,
            visit,
            nowMs = nowMs,
            recentReceiptTransition = recentReceiptTransition,
            recentCashierTransition = recentCashierTransition,
        )
    }

    @Synchronized
    fun detect(
        page: PaymentPage,
        nowMs: Long = System.currentTimeMillis(),
        recentReceiptTransition: Boolean = false,
        recentCashierTransition: Boolean = false,
    ): PaymentMatch? = diagnose(
        page = page,
        nowMs = nowMs,
        recentReceiptTransition = recentReceiptTransition,
        recentCashierTransition = recentCashierTransition,
    ).match

    private fun begin(packageName: String) {
        if (preferences.contains(packageName)) {
            check(
                preferences.edit()
                    .putString(packageName, UUID.randomUUID().toString())
                    .remove("$packageName.result")
                    .remove("$packageName.result_at")
                    .putBoolean("$packageName.navigation", false)
                    .commit(),
            )
        }
    }
}

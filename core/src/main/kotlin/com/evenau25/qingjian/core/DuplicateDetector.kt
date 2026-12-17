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

import java.util.Locale
import kotlin.math.abs

object DuplicateDetector {
    private val merchantSeparators = Regex("[\\s·•:：()（）]")
    private val imageSources = setOf(Source.IMAGE, Source.OCR)

    private val genericMerchants = setOf(
        "未知商户", "未命名商户", "其他",
        "微信支付", "微信支出", "微信收入", "微信转账", "微信转账收款", "微信二维码收款",
        "支付宝", "支付宝支出", "支付宝收入", "支付宝收钱码收款",
        "淘宝支出", "淘宝消费", "淘宝闪购", "淘宝平台商户",
        "美团", "美团消费", "美团外卖", "美团平台商户", "美团点评", "大众点评",
        "拼多多消费", "京东消费", "抖音商城消费",
        "农业银行支出", "农业银行收入",
    )

    fun find(capture: Capture, bill: ParsedBill, existing: List<ExistingBill>): Duplicate {
        val currentProvider = identityScope(capture)
        val exact = existing.firstOrNull { old ->
            if (bill.transactionId.isNullOrBlank() || bill.amountCents == null ||
                bill.transactionId != old.transactionId ||
                bill.direction != old.direction || bill.amountCents != old.amountCents
            ) return@firstOrNull false
            val oldProvider = identityScope(Capture(old.source, old.origin, old.text))
            currentProvider != null && currentProvider == oldProvider
        }
        if (exact != null) return Duplicate.Exact(exact.id)
        if (bill.amountCents == null || bill.direction == null) return Duplicate.None
        // Import time is not transaction time. It cannot establish proximity to today's purchases.
        if (capture.source in imageSources && !bill.timeExplicit) return Duplicate.None

        val merchant = normalizedMerchant(bill.merchant)
        val usableMerchant = !genericMerchant(bill.merchant)
        val currentText = normalize(capture.text).trim()
        val possible = existing.firstOrNull { old ->
            if (bill.amountCents != old.amountCents || bill.direction != old.direction ||
                abs(bill.occurredAt - old.occurredAt) > 120_000L ||
                (old.source in imageSources && old.timeExplicit != true)
            ) return@firstOrNull false
            val samePayload = old.source == capture.source && old.origin == capture.origin &&
                normalize(old.text).trim() == currentText
            val oldProvider = identityScope(Capture(old.source, old.origin, old.text))
            // A payment reminder may omit the counterparty completely. Link it only as
            // a candidate to an explicit-time image from the SAME payment provider.
            val reminderAndImage = currentProvider != null && currentProvider == oldProvider &&
                ((capture.source == Source.NOTIFICATION && old.source in imageSources && genericMerchant(bill.merchant)) ||
                    (old.source == Source.NOTIFICATION && capture.source in imageSources && genericMerchant(old.merchant)))
            (samePayload || (usableMerchant && merchant == normalizedMerchant(old.merchant)) || reminderAndImage) &&
                // Distinct explicit IDs from a provider identify distinct real transactions.
                !(currentProvider != null && currentProvider == oldProvider &&
                    bill.transactionId != null && old.transactionId != null && bill.transactionId != old.transactionId)
        }
        return possible?.let { Duplicate.Possible(it.id) } ?: Duplicate.None
    }

    fun identityScope(capture: Capture): String? =
        provider(capture.origin) ?: imageProvider(capture) ?: capture.origin.substringAfter(':')
            .takeIf { capture.source in imageSources && CapturePrivacy.manualPackageAllowed(it) }
            ?.let { "app:$it" }

    private fun genericMerchant(value: String): Boolean =
        normalizedMerchant(value).let { it.isBlank() || it in genericMerchants }

    private fun normalizedMerchant(value: String): String =
        normalize(value).lowercase(Locale.ROOT).replace(merchantSeparators, "").trim()

    private fun imageProvider(capture: Capture): String? {
        if (capture.source != Source.IMAGE) return null
        return when {
            capture.text.contains("微信") && !capture.text.contains("支付宝") -> "wechat"
            capture.text.contains("支付宝") && !capture.text.contains("微信") -> "alipay"
            else -> null
        }
    }
}

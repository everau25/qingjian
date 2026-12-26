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
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentPage
import kotlin.math.abs

/**
 * Isolated payment platform rule for Agricultural Bank of China (`com.android.bankabc`).
 * Also owns the strict explicit card / payment-method context regexes so bare "农行" in a
 * merchant name or memo NEVER hijacks WeChat/Alipay default account routing.
 */
object AbcBankPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.ABC_BANK
    override val streamPackagePatterns: List<String> = listOf(
        "*com.abchina.*",
        "*com.umap.allinone.*",
        "*com.unionpay.*",
        "*com.alipay.mobile.nebulacore.*",
    )
    override val wakeActivityTokens: List<String> = listOf(
        "*WebOffLine*",
        "*UPPay*",
        "*UPActivity*",
        "*UnionPay*",
        "*LiteProcess*",
    )
    override val inferredClassPrefixes: List<String> = listOf(
        "com.android.bankabc.",
        "com.abchina.",
        "com.umap.allinone.",
        "abc.feinno.",
        "com.unionpay.",
    )

    private val prefixes = listOf(
        "com.alipay.mobile.nebulacore.ui.H5Activity",
        "com.alipay.mobile.nebulacore.ui.H5TransActivity",
        "com.alipay.mobile.liteprocess.LiteProcessActivity",
        "com.umap.allinone.webofflinepacket.",
        "com.unionpay.",
    )

    private val exact = setOf(
        "com.alipay.mobile.nebulacore.ui.H5MainProcTinyActivity",
        "com.alipay.mobile.nebulacore.ui.H5NebulaAppActivity",
        "com.android.bankabc.WebViewActivity",
        "com.abchina.mbank.activity.WebActivity",
        "abc.feinno.uilibrary.webview.CommonWebViewActivity",
    )

    private val abcExpenseStatuses = setOf(
        "转账成功", "汇款成功", "支付成功", "付款成功", "交易成功",
        "转账已受理", "汇款已受理", "跨行转账已受理", "缴费成功", "还款成功",
    )

    private val abcExpenseWithMessage = Regex(
        "^(?:转账成功|汇款成功|支付成功|付款成功|交易成功|转账已受理|汇款已受理|跨行转账已受理|缴费成功|还款成功)(?:[，,。.:：!！].{0,80})?$",
    )

    private val abcAcceptedStatus = Regex("^(?:已受理|交易已受理)(?:[，,。.:：!！].{0,80})?$")

    private val abcAcceptedContext = listOf(
        "转账", "汇款", "收款人", "收款户名", "收款账号", "付款账号", "交易金额", "转账金额", "汇款金额", "缴费",
    )

    private val abcIncomeStatuses = setOf("收款成功", "到账成功", "收款到账", "入账成功", "已到账")

    private val abcIncomeWithMessage = Regex(
        "^(?:收款成功|到账成功|收款到账|入账成功|已到账)(?:[，,。.:：!！¥0-9].{0,80})?$",
    )

    private val abcIncomeCues = listOf("收款金额", "到账金额", "入账金额", "收款", "到账", "入账", "付款人", "付款方")

    private val abcProhibited = listOf(
        "余额查询", "账户明细", "交易明细", "历史明细", "转账记录", "账单查询", "我的账户", "账户总览",
        "理财", "贷款", "基金", "确认转账", "确认汇款", "立即转账", "提交转账", "提交汇款", "下一步",
        "待付款", "待支付", "等待付款", "支付失败", "付款失败", "转账失败", "汇款失败", "交易失败", "交易关闭", "已退还", "退款中",
    )

    /** Explicit card-type mention (e.g. "农业银行储蓄卡", "农行信用卡"). Bare "农行" alone NEVER matches. */
    val ABC_EXPLICIT_CARD_HINT = Regex("(?:(?:中国)?农业银行|农行)[ \\t]*(?:储蓄卡|信用卡|借记卡)")

    /** Explicit payment-method row naming ABC (e.g. "支付方式：农业银行"). Bare "农行食堂" NEVER matches. */
    val ABC_PAYMENT_METHOD_HINT = Regex(
        "(?:支付方式|付款方式|扣款方式)[ \\t]*[:：]?[ \\t]*(?:\\r?\\n[ \\t]*)?(?:(?:微信支付|支付宝|云闪付|银行卡|快捷支付|储蓄卡|信用卡|借记卡|使用|通过)[ \\t\\-·—/()（）]*)?(?:(?:中国)?农业银行|农行)",
    )

    /** True only when OCR/raw text explicitly proves ABC card or ABC payment method context. */
    fun hasAbcPaymentHint(rawText: String): Boolean =
        rawText.isNotEmpty() &&
            (ABC_EXPLICIT_CARD_HINT.containsMatchIn(rawText) || ABC_PAYMENT_METHOD_HINT.containsMatchIn(rawText))

    override fun isQrReceiveActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        if (lower.contains("billdetail") || lower.contains("billlist") || lower.contains("recorddetail") ||
            lower.contains("billhistory") || lower.contains("transactionrecord") || lower.contains("transferrecord")
        ) return false
        return lower.contains("upactivitypaymentqrcodein")
    }

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return !lower.contains("upactivityscanorderdetail") &&
            !lower.contains("upactivityp2ptransferrecord") && (
            prefixes.any(activityName::startsWith) ||
                activityName in exact
            )
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (isQrReceiveActivity(activityName)) return true
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return true
    }

    override fun classifyActivity(activityName: String): ActivityRole = when {
        activityName.isBlank() -> ActivityRole.IGNORE
        CapturePrivacy.isSensitiveActivity(activityName) -> ActivityRole.SENSITIVE
        isQrReceiveActivity(activityName) -> ActivityRole.QR_RECEIVE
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
            blockedHeaders = PlatformDetectionSupport.generalHistoryHeaders,
        )?.let { return it }

        if (isQrReceiveActivity(page.activity)) {
            return PlatformDetectionSupport.diagnoseQrReceiveIncome(page, prepared, ctx)
        }

        val prohibitedIndex = abcProhibited.indexOfFirst(prepared.joined::contains)
        if (prohibitedIndex >= 0) return DetectionDiagnostic(null, "bank_prohibited:$prohibitedIndex")

        val expenseSuccess = prepared.texts.any { value ->
            val status = value.removePrefix("当前状态").removePrefix("交易状态").trimStart(':', '：')
            status in abcExpenseStatuses || abcExpenseWithMessage.matches(status) ||
                (abcAcceptedStatus.matches(status) && abcAcceptedContext.any(prepared.joined::contains))
        }
        if (expenseSuccess) {
            val actualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.texts)
            return PlatformDetectionSupport.finalizeSingleAmountMatch(
                page = page,
                texts = prepared.texts,
                selectedAmounts = PlatformAmountMatcher.selectSingleAmount(prepared.texts, actualAmounts),
                visitId = ctx.visitId,
                direction = Direction.EXPENSE,
                matchedReason = "matched_expense",
            )
        }

        val incomeSuccess = prepared.texts.any { value ->
            val status = value.removePrefix("当前状态").removePrefix("交易状态").trimStart(':', '：')
            status in abcIncomeStatuses || abcIncomeWithMessage.matches(status)
        }
        if (!incomeSuccess) return DetectionDiagnostic(null, "no_expense_status")
        if (!abcIncomeCues.any(prepared.joined::contains)) return DetectionDiagnostic(null, "no_deposit_marker")

        val receivedAtMs = PlatformDetectionSupport.receivedTimeMs(page.texts)
            ?: PlatformDetectionSupport.anyPaymentTimeMs(page.texts)
        if (receivedAtMs != null && abs(ctx.nowMs - receivedAtMs) > PlatformDetectionSupport.INCOME_RECENCY_WINDOW_MS) {
            return DetectionDiagnostic(null, "stale_income_time")
        }
        val arrivalAmounts = PlatformAmountMatcher.extractQrArrivalAmounts(prepared.texts)
        val actualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.texts)
        val selectedAmounts = if (arrivalAmounts.size == 1) arrivalAmounts else PlatformAmountMatcher.selectSingleAmount(prepared.texts, actualAmounts)
        return PlatformDetectionSupport.finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = selectedAmounts,
            visitId = ctx.visitId,
            direction = Direction.INCOME,
            matchedReason = "matched_income",
            receivedAtMs = receivedAtMs,
        )
    }

    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (direction == Direction.INCOME) "农业银行收入" else "农业银行支出"

    override fun extractOverrides(
        lines: List<LocalOcrLine>,
        compact: String,
        ctx: ParseContext,
    ): PlatformParseHints {
        val accepted = compact.contains("已受理") &&
            (compact.contains("转账") || compact.contains("汇款") || compact.contains("收款人") ||
                compact.contains("收款户名") || compact.contains("付款"))
        return PlatformParseHints(
            extraAcceptedExpense = accepted,
        )
    }
}

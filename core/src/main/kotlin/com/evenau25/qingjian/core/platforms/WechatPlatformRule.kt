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
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.OcrTextLexicon
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.normalize
import kotlin.math.abs

/**
 * Isolated payment platform rule for WeChat (`com.tencent.mm`, including dual-app `u999`).
 * Covers immediate expenses, transfer income (`RemittanceDetailUI` / `UIPageFragmentActivity`),
 * outgoing `待<other>确认收款` transfers, `CollectMainUI` QR receive, `WalletOfflineCoinPurseUI`,
 * and `WalletOrderInfoNewUI`.
 */
object WechatPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.WECHAT
    override val isExternalWallet: Boolean = true
    override val wakeActivityTokens: List<String> = listOf(
        "*Remittance*",
        "*UIPageFragment*",
        "*Wallet*",
        "*WxaLite*",
        "*Collect*",
        "*Offline*",
        "*CoinPurse*",
        "*OrderInfo*",
        "*Busi*",
    )

    const val WECHAT_FRAMEWORK_RESULT = "com.tencent.mm.framework.app.UIPageFragmentActivity"
    const val WECHAT_LITE_RESULT = "com.tencent.mm.plugin.lite.ui.WxaLiteAppTransparentLiteUI"
    const val WECHAT_LITE_OPAQUE_RESULT = "com.tencent.mm.plugin.lite.ui.WxaLiteAppLiteUI"
    const val WECHAT_REMITTANCE_DETAIL = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI"

    val DEDICATED_WECHAT_RESULTS = setOf(
        "com.tencent.mm.plugin.remittance.ui.RemittanceResultNewUI",
    )

    val WECHAT_ORDER_INFO_ACTIVITIES = setOf(
        "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
        "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI",
    )

    private val exactResults = setOf(
        WECHAT_FRAMEWORK_RESULT,
        WECHAT_LITE_RESULT,
        WECHAT_LITE_OPAQUE_RESULT,
        "com.tencent.mm.plugin.remittance.ui.RemittanceResultNewUI",
    )

    private val pluginSegments = listOf(
        ".wallet.",
        ".wallet_core.",
        ".remittance.",
        ".wxpay.",
        ".offline.",
        ".webview.ui.tools.",
    )

    private val nonPaymentWechat = Regex(
        "(?:^|\\.)(?:LauncherUI|ChattingUI|SnsTimeLineUI|ContactInfoUI|FTSMainUI|LoginUI|" +
            "RemittanceAdapterUI|WalletBalance\\w*|WalletBankcard\\w*|CollectBill\\w*)$",
        RegexOption.IGNORE_CASE,
    )

    private val resultHostActivities = setOf(
        WECHAT_FRAMEWORK_RESULT,
        WECHAT_LITE_RESULT,
        WECHAT_LITE_OPAQUE_RESULT,
        "com.tencent.mm.plugin.remittance.ui.RemittanceResultNewUI",
        "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI",
        "com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoUI",
    )

    private val wechatCompletionControls = setOf(
        "完成", "返回商家", "返回商户", "返回应用", "完成付款", "完成支付", "继续购物",
    )

    private val wechatNonResultMarkers = listOf(
        "公众号", "服务号", "微信运动", "通讯录", "订阅号", "聊天信息", "发起群聊",
        "付款给", "转账给", "添加备注", "正在加载", "正在加", "我的零钱", "零钱明细",
        "余额查询", "收款小账本", "个人收款码", "向我付钱", "二维码收款",
    )

    private val wechatHeadsUpPaidRegex = Regex(
        "(?:(?:\\[[0-9]+条\\])?微信支付(?:凭证)?[：:]|微信支付\\s*[：:])\\s*(?:已支付|已付款|付款成功|支付成功)\\s*(?:人民币|RMB|CNY)?[¥￥]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?(?![0-9.])",
    )

    private val sessionInitiationActivities = setOf(
        "com.tencent.mm.plugin.remittance.ui.RemittanceUI",
        "com.tencent.mm.plugin.remittance.ui.RemittanceBusiUI",
        "com.tencent.mm.plugin.offline.ui.WalletOfflineCoinPurseUI",
    )

    private val incomeProhibited = listOf(
        "待你收款", "待你确认收款", "待确认收款", "确认收款", "待收款",
        "已退还", "将退还", "退还给对方", "立即退还", "退还中",
        "对方已收钱", "对方已收款", "待对方", "等待对方",
    )

    private val outgoingTransferExclusions = listOf(
        "已存入零钱", "已存入你的零钱", "待你确认收款", "待你收款", "立即付款", "确认支付", "确认付款",
    )

    private val receivedStatus = Regex("^.{1,40}已收[款钱]$")

    fun isOrderInfoResult(activity: String): Boolean = activity in WECHAT_ORDER_INFO_ACTIVITIES

    fun isRemittanceDetailActivity(activity: String): Boolean =
        activity == WECHAT_REMITTANCE_DETAIL ||
            (activity.startsWith("com.tencent.mm.plugin.remittance.") &&
                activity.contains("detail", ignoreCase = true) &&
                !activity.contains("history", ignoreCase = true))

    fun isTransferIncomeHost(activity: String): Boolean =
        isRemittanceDetailActivity(activity) ||
            activity == WECHAT_FRAMEWORK_RESULT ||
            (activity.startsWith("com.tencent.mm.plugin.remittance.") &&
                !activity.contains("history", ignoreCase = true))

    fun isOutgoingTransferHost(activity: String): Boolean =
        activity == WECHAT_FRAMEWORK_RESULT ||
            activity in DEDICATED_WECHAT_RESULTS ||
            (activity.startsWith("com.tencent.mm.plugin.remittance.") &&
                !activity.contains("detail", ignoreCase = true) &&
                !activity.contains("history", ignoreCase = true))

    override fun isQrReceiveActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        if (lower.contains("billdetail") || lower.contains("billlist") || lower.contains("recorddetail") ||
            lower.contains("billhistory") || lower.contains("transactionrecord") || lower.contains("transferrecord")
        ) return false
        return activityName.startsWith("com.tencent.mm.plugin.collect.") && !lower.contains("collectbill")
    }

    override fun isPaymentSessionInitiationActivity(activityName: String): Boolean =
        activityName in sessionInitiationActivities

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return activityName in exactResults ||
            activityName.startsWith("com.tencent.mm.plugin.") && (
                pluginSegments.any(activityName::contains) ||
                    (activityName.contains(".collect.") && !lower.contains("collectbill"))
                )
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (isQrReceiveActivity(activityName)) return true
        if (activityName == WECHAT_REMITTANCE_DETAIL ||
            (activityName.startsWith("com.tencent.mm.plugin.remittance.") &&
                !activityName.endsWith(".RemittanceAdapterUI") &&
                !activityName.contains("history", ignoreCase = true)) ||
            activityName in WECHAT_ORDER_INFO_ACTIVITIES
        ) {
            return true
        }
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return !nonPaymentWechat.containsMatchIn(activityName)
    }

    override fun classifyActivity(activityName: String): ActivityRole = when {
        activityName.isBlank() -> ActivityRole.IGNORE
        CapturePrivacy.isSensitiveActivity(activityName) -> ActivityRole.SENSITIVE
        isQrReceiveActivity(activityName) -> ActivityRole.QR_RECEIVE
        isAutoProbeActivity(activityName) -> ActivityRole.AUTO_PROBE
        PlatformDetectionSupport.isHistoryActivity(activityName) -> ActivityRole.HISTORY
        else -> ActivityRole.IGNORE
    }

    /** Identifies an unaccepted WeChat incoming transfer screen so callers can track the accept transition. */
    fun isPendingReceipt(page: PaymentPage): Boolean {
        if (page.packageName != app.packageName || !isTransferIncomeHost(page.activity)) return false
        if (CapturePrivacy.sensitive(page) || page.texts.isEmpty()) return false
        val texts = page.texts.map { normalize(it).replace(PlatformDetectionSupport.whitespace, "") }
            .filter(String::isNotBlank)
        if (texts.isEmpty()) return false
        if (hasWechatIncomeStatus(texts)) return false
        val joined = texts.joinToString("|")
        if (joined.contains("已存入零钱") || joined.contains("已存入你的零钱")) return false
        if (texts.any { OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_INLINE.containsMatchIn(it) } ||
            joined.contains("退还给你")
        ) return false
        if (texts.any {
                val status = PlatformDetectionSupport.cleanStatusLine(it)
                status in PlatformDetectionSupport.successStatuses || PlatformDetectionSupport.successWithMessage.matches(status)
            }
        ) {
            return false
        }
        return OcrTextLexicon.WECHAT_PENDING_RECEIPT_MARKERS.any(joined::contains)
    }

    override fun detectPage(page: PaymentPage, ctx: DetectionContext): DetectionDiagnostic {
        val wechatDetailIncomeOnly = isRemittanceDetailActivity(page.activity)
        val qrReceiveIncomeOnly = isQrReceiveActivity(page.activity)
        val wechatOrderInfo = isOrderInfoResult(page.activity)
        val wechatIncomeFallbackAllowed = isTransferIncomeHost(page.activity)

        if (PlatformDetectionSupport.isHistoryActivity(page.activity) && !wechatDetailIncomeOnly && !wechatOrderInfo) {
            return DetectionDiagnostic(null, "history_activity")
        }

        val prepared = PlatformDetectionSupport.preparePage(page)
        val blockedHeaders = if (wechatDetailIncomeOnly) {
            PlatformDetectionSupport.remittanceDetailHistoryHeaders
        } else {
            PlatformDetectionSupport.generalHistoryHeaders
        }
        PlatformDetectionSupport.checkCommonPrelude(
            page = page,
            prepared = prepared,
            blockedHeaders = blockedHeaders,
            allowHistoryHeaderOverride = wechatDetailIncomeOnly && ctx.recentReceiptTransition,
        )?.let { return it }

        if (qrReceiveIncomeOnly) {
            return PlatformDetectionSupport.diagnoseQrReceiveIncome(page, prepared, ctx)
        }
        if (wechatDetailIncomeOnly) {
            return diagnoseTransferIncome(page, prepared, ctx)
        }

        val dedicated = page.activity in DEDICATED_WECHAT_RESULTS
        val awaitingOutgoing = isOutgoingTransferAwaitingRecipient(page.activity, prepared.texts, prepared.joined)
        val success = prepared.texts.any { value ->
            val status = PlatformDetectionSupport.cleanStatusLine(value)
            status in PlatformDetectionSupport.successStatuses ||
                (dedicated && receivedStatus.matches(status)) ||
                PlatformDetectionSupport.successWithMessage.matches(status)
        } || awaitingOutgoing

        val genericWeb = listOf("webview", "webactivity", "h5", "nebula", "browser")
            .any(page.activity.lowercase()::contains)

        if (!success) {
            // ColorOS / Android heads-up notification banners (e.g. "[3条]微信支付：已支付¥4.00" or a
            // bank/chat banner) pop over the top ~20% of UIPageFragmentActivity right at payment
            // completion, physically covering the "支付成功" header before the user taps "完成".
            diagnoseBannerOccludedExpense(page, prepared, ctx)?.let { return it }
            if (wechatIncomeFallbackAllowed) {
                val income = diagnoseTransferIncome(page, prepared, ctx)
                if (income.match != null || hasWechatIncomeStatus(prepared.texts)) return income
            }
            return DetectionDiagnostic(
                null,
                "no_expense_status",
                PlatformDetectionSupport.buildSignals(prepared, statusKind = "none"),
            )
        }

        val actualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.orderedTexts)
        val selectedAmounts = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, actualAmounts)
        val signals = PlatformDetectionSupport.buildSignals(
            prepared = prepared,
            statusKind = if (awaitingOutgoing) "awaiting" else "explicit_success",
            actualAmounts = actualAmounts,
            selectedAmounts = selectedAmounts,
        )
        return PlatformDetectionSupport.finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = selectedAmounts,
            visitId = ctx.visitId,
            direction = Direction.EXPENSE,
            matchedReason = "matched_expense",
            signals = signals,
            structureCheck = { transaction ->
                val hasTime = listOf("支付时间", "付款时间", "转账时间", "交易时间", "收款时间")
                    .any(prepared.joined::contains)
                val completionControl = prepared.texts.any {
                    it in setOf("完成", "返回商家", "返回商户", "返回应用", "完成付款", "完成支付", "继续购物")
                }
                when {
                    wechatOrderInfo && !completionControl -> "orderinfo_no_completion"
                    genericWeb && !(completionControl && (actualAmounts.size == 1 || transaction != null || hasTime)) -> "generic_web_structure"
                    else -> null
                }
            },
        )
    }

    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (direction == Direction.INCOME) {
            when {
                compact.contains("已收钱") || compact.contains("己收钱") || compact.contains("收钱时间") -> "微信转账收款"
                else -> "微信收入"
            }
        } else {
            "微信支出"
        }

    private fun hasWechatIncomeStatus(texts: List<String>): Boolean = texts.any { value ->
        val status = PlatformDetectionSupport.cleanStatusLine(value)
        status in OcrTextLexicon.WECHAT_INCOME_STATUSES || OcrTextLexicon.WECHAT_INCOME_WITH_MESSAGE.matches(status)
    }

    private fun isOutgoingTransferAwaitingRecipient(activity: String, texts: List<String>, joined: String): Boolean {
        if (!isOutgoingTransferHost(activity)) return false
        if (outgoingTransferExclusions.any(joined::contains)) return false
        val hasAwaitingStatus = texts.any { value ->
            val status = PlatformDetectionSupport.cleanStatusLine(value)
            OcrTextLexicon.OUTGOING_AWAITING_RECIPIENT_STATUS.matches(status)
        }
        if (!hasAwaitingStatus) return false
        return OcrTextLexicon.OUTGOING_TRANSFER_COMPLETION_CUES.any(joined::contains)
    }

    private fun diagnoseTransferIncome(
        page: PaymentPage,
        prepared: PreparedPage,
        ctx: DetectionContext,
    ): DetectionDiagnostic {
        val prohibitedIndex = incomeProhibited.indexOfFirst(prepared.joined::contains)
        if (prohibitedIndex >= 0) return DetectionDiagnostic(null, "income_prohibited:$prohibitedIndex")
        if (!hasWechatIncomeStatus(prepared.texts)) return DetectionDiagnostic(null, "no_income_status")
        val joinedNoSep = prepared.texts.joinToString("")
        val hasDepositMarker = OcrTextLexicon.WECHAT_DEPOSIT_MARKERS.any(prepared.joined::contains) ||
            OcrTextLexicon.WECHAT_DEPOSIT_MARKERS.any(joinedNoSep::contains) ||
            (joinedNoSep.contains("存入") && joinedNoSep.contains("零钱")) ||
            prepared.texts.any { it == "零钱" }
        if (!hasDepositMarker) return DetectionDiagnostic(null, "no_deposit_marker")
        val receivedAtMs = PlatformDetectionSupport.receivedTimeMs(page.texts)
        if (receivedAtMs != null &&
            abs(ctx.nowMs - receivedAtMs) > PlatformDetectionSupport.INCOME_RECENCY_WINDOW_MS &&
            !ctx.recentReceiptTransition
        ) {
            return DetectionDiagnostic(null, "stale_income_time")
        }
        val actualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.texts)
        return PlatformDetectionSupport.finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = PlatformAmountMatcher.selectSingleAmount(prepared.texts, actualAmounts),
            visitId = ctx.visitId,
            direction = Direction.INCOME,
            matchedReason = "matched_income",
            receivedAtMs = receivedAtMs,
        )
    }

    /**
     * Handles WeChat QR-pay / transfer completion screens whose top "支付成功" header is covered
     * by a heads-up notification banner:
     * 1. Explicit WeChat Pay heads-up cross-check (`[N条]微信支付：已支付¥X.XX` + matching body amount + `完成`).
     * 2. Post-auth occluded completion (`recentCashierTransition == true` + `完成` + single body amount
     *    + zero pre-payment/income/chat-list/wallet-home markers).
     */
    private fun diagnoseBannerOccludedExpense(
        page: PaymentPage,
        prepared: PreparedPage,
        ctx: DetectionContext,
    ): DetectionDiagnostic? {
        if (page.activity !in resultHostActivities) return null
        val hasCompletion = prepared.texts.any { it in wechatCompletionControls }
        if (!hasCompletion) return null
        if (wechatNonResultMarkers.any(prepared.joined::contains)) return null
        if (incomeProhibited.any(prepared.joined::contains)) return null
        if (hasWechatIncomeStatus(prepared.texts)) return null
        if (OcrTextLexicon.WECHAT_DEPOSIT_MARKERS.any(prepared.joined::contains)) return null
        if (OcrTextLexicon.WECHAT_PENDING_RECEIPT_MARKERS.any(prepared.joined::contains)) return null

        val bannerMatches = prepared.orderedTexts.mapIndexedNotNull { idx, line ->
            val raw = wechatHeadsUpPaidRegex.find(line)?.groupValues?.get(1) ?: return@mapIndexedNotNull null
            val cents = Money.parseCents(raw)?.takeIf { it > 0L } ?: return@mapIndexedNotNull null
            idx to cents
        }
        val bannerCents = bannerMatches.map { it.second }.distinct().singleOrNull()
        if (bannerCents != null) {
            val bannerIndices = bannerMatches.mapTo(HashSet()) { it.first }
            val nonBannerLines = prepared.orderedTexts.filterIndexed { idx, _ -> idx !in bannerIndices }
            val nonBannerAmounts = PlatformAmountMatcher.selectSingleAmount(
                nonBannerLines,
                PlatformAmountMatcher.extractActualAmounts(nonBannerLines),
            )
            if (nonBannerAmounts.singleOrNull() == bannerCents) {
                val selected = listOf(bannerCents)
                val signals = PlatformDetectionSupport.buildSignals(
                    prepared = prepared,
                    statusKind = "banner_cross_check",
                    actualAmounts = selected,
                    selectedAmounts = selected,
                    hasBannerCrossCheck = true,
                )
                return PlatformDetectionSupport.finalizeSingleAmountMatch(
                    page = page,
                    texts = prepared.texts,
                    selectedAmounts = selected,
                    visitId = ctx.visitId,
                    direction = Direction.EXPENSE,
                    matchedReason = "matched_expense",
                    signals = signals,
                )
            }
            return null
        }

        if (!ctx.recentCashierTransition) return null
        if (prepared.texts.any { it == "金额" || it == "付款" || it == "转账" }) return null
        val actualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.orderedTexts)
        val selectedAmounts = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, actualAmounts)
        if (selectedAmounts.size != 1) return null
        val signals = PlatformDetectionSupport.buildSignals(
            prepared = prepared,
            statusKind = "post_auth_occluded",
            actualAmounts = actualAmounts,
            selectedAmounts = selectedAmounts,
            hasBannerCrossCheck = true,
        )
        return PlatformDetectionSupport.finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = selectedAmounts,
            visitId = ctx.visitId,
            direction = Direction.EXPENSE,
            matchedReason = "matched_expense",
            signals = signals,
        )
    }
}

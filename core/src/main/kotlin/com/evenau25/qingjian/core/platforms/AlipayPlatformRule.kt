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
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.PaymentPage
import kotlin.math.abs

/**
 * Isolated payment platform rule for Alipay (`com.eg.android.AlipayGphone`).
 * Covers NFC 碰一下 (`NResPageActivity` / `FBAppWindowActivity` / `XRiverActivity`),
 * QR receive (`PayeeQRActivity` excluding `payer`/`payform`), transfers, and scan/online payments.
 */
object AlipayPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.ALIPAY
    override val isExternalWallet: Boolean = true
    override val streamPackagePatterns: List<String> = listOf(
        "*com.alipay.*",
        "*com.flybird.*",
    )
    override val wakeActivityTokens: List<String> = listOf(
        "*Msp*",
        "*.msp.*",
        "*FlyBird*",
        "*FBAppWindow*",
        "*H5Activity*",
        "*H5Trans*",
        "*Osp*",
        "*OnsitePay*",
        "*OfflinePay*",
        "*OPSuccess*",
        "*NResPage*",
        "*Nfc*",
        "*NFC*",
        "*nfc*",
        "*XRiver*",
        "*nebulax*",
        "*Nebula*",
    )
    override val inferredClassPrefixes: List<String> = listOf(
        "com.alipay.",
        "${PaymentApps.ALIPAY}.",
        "com.flybird.",
    )

    const val EPHEMERAL_NFC_RESULT_ACTIVITY =
        "com.alipay.android.phone.businesscommon.ucdp.nfc.activity.NResPageActivity"

    private val nonPaymentAlipay = Regex(
        "quinox|LauncherActivity|AlipayLogin|Social|Chat|Friend|AntForest|BillList|BillDetail|MessageBox|" +
            "NFCSettingActivity_|NfcGuideActivity|NFCFeedBackActivity|NFCAppDetailActivity",
        RegexOption.IGNORE_CASE,
    )

    private val exactPaymentActivities = setOf(
        "com.alipay.android.msp.ui.views.MspContainerActivity",
        "com.alipay.android.msp.ui.views.MspUniRenderActivity",
        "com.alipay.android.msp.ui.views.MspWebActivity",
        "com.alipay.android.msp.ui.views.FullScreenBgActivity",
        "com.alipay.android.app.flybird.ui.window.FlyBirdWindowActivity",
        "com.alipay.android.msp.biz.scheme.MspSchemeActivity",
        EPHEMERAL_NFC_RESULT_ACTIVITY,
        "com.alipay.android.phone.nfcpay.ui.NfcPayActivity",
        "com.alipay.android.phone.offlinepay.ui.OfflinePayActivity",
        "com.alipay.android.phone.offlinepay.ui.OPSuccessActivity",
        "com.flybird.app.FBAppWindowActivity",
        "com.flybird.app.FBAppWindowRotateActivity",
        "com.alipay.mobile.nfc.ui.NFCEntry",
        "com.alipay.mobile.nfc.ui.NFCLandingActivity",
        "com.alipay.mobile.nfc.ui.NFCLandingSpeedActivity",
        "com.alipay.mobile.nfc.ui.NFCMainActivity",
        "com.alipay.mobile.nfc.ui.NFCRouteActivity",
        "com.alipay.mobile.scan.as.router.NfcCodeRouterActivity",
        "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
        "com.alipay.mobile.payee.ui.PayeeQRPayFormActivity",
    )

    private val paymentHint = Regex(
        """\.msp\.|PayResult|PaySuccess|Cashier|TradePay|Transfer|Osp|OnsitePay|OfflinePay|OPSuccess|NResPage|NfcPay|Payee|Collect|Receive|FlyBirdWindow|FBAppWindow|Nebula|XRiver""",
        RegexOption.IGNORE_CASE,
    )

    private val sessionInitiationActivities = setOf(
        "com.alipay.mobile.nfc.ui.NFCEntry",
        "com.alipay.mobile.nfc.ui.NFCLandingActivity",
        "com.alipay.mobile.nfc.ui.NFCLandingSpeedActivity",
        "com.alipay.mobile.nfc.ui.NFCRouteActivity",
        "com.alipay.mobile.scan.as.router.NfcCodeRouterActivity",
        "com.alipay.android.phone.nfcpay.ui.NfcPayActivity",
        "com.alipay.mobile.payee.ui.PayeeQRPayFormActivity",
    )

    private val incomeStatuses = setOf(
        "收款成功", "收钱成功", "已收款", "已收钱", "收款到账", "支付宝到账", "支付宝收款到账", "收款已到账",
    )

    private val incomeWithMessage = Regex(
        "^(?:(?:支付宝)?收[款钱](?:成功|到账|已到账)|支付宝到账|已收[款钱])(?:[，,。.:：!！¥0-9].{0,80})?$",
    )

    private val incomeDepositMarkers = listOf(
        "已存入余额", "存入余额", "已转入余额", "转入余额", "余额宝", "已到账",
        "支付宝到账", "收款到账", "收钱码", "二维码收款", "向你付款", "收款方",
    )

    private val incomeProhibited = listOf(
        "待你收款", "待你确认收款", "待确认收款", "确认收款", "待收款",
        "已退还", "将退还", "退还给对方", "立即退还", "退还中",
        "对方已收钱", "对方已收款", "待对方", "等待对方",
    )

    private val alipayCompletionControls = setOf(
        "完成", "返回商家", "返回商户", "返回应用", "完成付款", "完成支付", "继续购物",
    )

    private val alipayDedicatedResultHosts = setOf(
        "com.alipay.android.msp.ui.views.MspContainerActivity",
        "com.alipay.android.msp.ui.views.MspUniRenderActivity",
        "com.alipay.android.app.flybird.ui.window.FlyBirdWindowActivity",
        "com.flybird.app.FBAppWindowActivity",
        "com.flybird.app.FBAppWindowRotateActivity",
        "com.alipay.android.phone.offlinepay.ui.OPSuccessActivity",
        "com.alipay.mobile.payee.ui.PayeeQRPayerPayResultActivity",
        EPHEMERAL_NFC_RESULT_ACTIVITY,
    )

    private val alipayNonResultMarkers = listOf(
        "付款给", "转账给", "添加备注", "正在加载", "正在加", "我的余额", "余额查询",
        "收钱码", "向我付钱", "个人收款码", "扫一扫向我付钱", "收款小账本",
        "确认付款", "立即付款", "确认支付", "立即支付",
    )

    private val alipayOccludedIncomeExclusions = listOf(
        "向你付款", "向您付款", "已存入余额", "存入余额", "已转入余额", "转入余额",
        "已到账", "支付宝到账", "收款到账", "二维码收款",
    )

    private val alipayIncomingPayerPattern = Regex("(?:向|给)[你您](?:已)?(?:付款|支付|转账)")

    private val alipayHeadsUpExpensePatterns = listOf(
        Regex("你有一笔(?:人民币|RMB|CNY)?[¥￥]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?的支出"),
        Regex("(?:(?:\\[[0-9]+条\\])?支付宝(?:账单|交易提醒|支付提醒|付款提醒|动账提醒)?[：:]|(?:交易提醒|支付提醒|付款提醒|动账提醒)[：:]?)(?:(?!向[你您]|给[你您])[^\\n]){0,16}(?:已支付|已付款|付款成功|支付成功|支出|消费|付款)\\s*(?:人民币|RMB|CNY)?[¥￥]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?(?![0-9.])"),
    )

    override fun isEphemeralNfcResultActivity(activityName: String): Boolean =
        activityName == EPHEMERAL_NFC_RESULT_ACTIVITY

    override fun isPaymentSessionInitiationActivity(activityName: String): Boolean =
        activityName in sessionInitiationActivities ||
            activityName.startsWith("com.alipay.mobile.verifyidentity.") ||
            activityName.startsWith("com.alipay.zoloz.") ||
            activityName.startsWith("com.alipay.facex.") ||
            activityName.startsWith("com.alipay.fusion.verify.")

    override fun isQrReceiveActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        if (lower.contains("billdetail") || lower.contains("billlist") || lower.contains("recorddetail") ||
            lower.contains("billhistory") || lower.contains("transactionrecord") || lower.contains("transferrecord")
        ) return false
        return (activityName.startsWith("com.alipay.") || activityName.startsWith("${PaymentApps.ALIPAY}.")) &&
            !lower.contains("payer") && !lower.contains("payform") &&
            !lower.contains("payresult") && !lower.contains("paysuccess") &&
            !lower.contains("scanpay") && !lower.contains("tradepay") &&
            (lower.contains("payee") || lower.contains("collectmoney") || lower.contains("receivemoney") ||
                (lower.contains("onsitepay") && (lower.contains("collect") || lower.contains("receive") ||
                    (lower.contains("qr") && !lower.contains("barcode") && !lower.contains("paycode")))))
    }

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return !lower.contains("nfcsetting") && !lower.contains("nfcguide") &&
            !lower.contains("nfcfeedback") && !lower.contains("nfcappdetail") &&
            (activityName.startsWith("com.alipay.") ||
                activityName.startsWith("${PaymentApps.ALIPAY}.") ||
                activityName.startsWith("com.flybird.app."))
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (isQrReceiveActivity(activityName)) return true
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return !nonPaymentAlipay.containsMatchIn(activityName) && (
            activityName in exactPaymentActivities ||
                activityName.startsWith("com.alipay.mobile.nebulacore.ui.H5Activity") ||
                activityName.startsWith("com.alipay.mobile.nebulacore.ui.H5TransActivity") ||
                activityName.startsWith("com.alipay.mobile.nebulax.xriver.activity.XRiverActivity") ||
                activityName.startsWith("com.alipay.mobile.nebulax.xriver.activity.XRiverTransActivity") ||
                activityName.startsWith("com.flybird.app.FBAppWindow") ||
                paymentHint.containsMatchIn(activityName)
            )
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
        val qrReceiveIncomeOnly = isQrReceiveActivity(page.activity)
        if (PlatformDetectionSupport.isHistoryActivity(page.activity)) {
            return DetectionDiagnostic(null, "history_activity")
        }
        val prepared = PlatformDetectionSupport.preparePage(page)
        PlatformDetectionSupport.checkCommonPrelude(
            page = page,
            prepared = prepared,
            blockedHeaders = PlatformDetectionSupport.generalHistoryHeaders,
        )?.let { return it }

        if (qrReceiveIncomeOnly) {
            return PlatformDetectionSupport.diagnoseQrReceiveIncome(page, prepared, ctx)
        }

        val success = prepared.texts.any { value ->
            val status = value.removePrefix("当前状态").removePrefix("交易状态").trimStart(':', '：')
            status in PlatformDetectionSupport.successStatuses ||
                PlatformDetectionSupport.successWithMessage.matches(status)
        }
        val genericWeb = listOf("webview", "webactivity", "h5", "nebula", "browser")
            .any(page.activity.lowercase()::contains) &&
            !page.activity.startsWith("com.alipay.android.msp.")

        if (!success) {
            diagnoseBannerOccludedExpense(page, prepared, ctx)?.let { return it }
            val income = diagnoseIncome(page, prepared, ctx, genericWeb)
            if (income.match != null || hasAlipayIncomeStatus(prepared.texts)) return income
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
            statusKind = "explicit_success",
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
                if (genericWeb && !(completionControl && (actualAmounts.size == 1 || transaction != null || hasTime))) {
                    "generic_web_structure"
                } else null
            },
        )
    }

    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (direction == Direction.INCOME) "支付宝收入" else "支付宝支出"

    private fun hasAlipayIncomeStatus(texts: List<String>): Boolean = texts.any { value ->
        val status = value.removePrefix("当前状态").removePrefix("交易状态").trimStart(':', '：')
        status in incomeStatuses || incomeWithMessage.matches(status)
    }

    private fun diagnoseIncome(
        page: PaymentPage,
        prepared: PreparedPage,
        ctx: DetectionContext,
        genericWeb: Boolean,
    ): DetectionDiagnostic {
        val prohibitedIndex = incomeProhibited.indexOfFirst(prepared.joined::contains)
        if (prohibitedIndex >= 0) return DetectionDiagnostic(null, "income_prohibited:$prohibitedIndex")
        if (!hasAlipayIncomeStatus(prepared.texts)) return DetectionDiagnostic(null, "no_income_status")
        val joinedNoSep = prepared.texts.joinToString("")
        val hasDepositMarker = incomeDepositMarkers.any(prepared.joined::contains) ||
            incomeDepositMarkers.any(joinedNoSep::contains)
        if (!hasDepositMarker) return DetectionDiagnostic(null, "no_deposit_marker")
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
            structureCheck = { transaction ->
                val hasTime = receivedAtMs != null ||
                    listOf("收款时间", "到账时间", "交易时间", "付款时间").any(prepared.joined::contains)
                if (genericWeb && transaction == null && !hasTime) "generic_web_structure" else null
            },
        )
    }

    /**
     * Handles Alipay scan-QR / NFC / cashier completion screens whose top "支付成功"/"付款成功"
     * header is physically occluded by a ColorOS heads-up notification banner (e.g. Alipay's own
     * "交易提醒 / 你有一笔4.00元的支出" or a bank/chat push banner).
     */
    private fun diagnoseBannerOccludedExpense(
        page: PaymentPage,
        prepared: PreparedPage,
        ctx: DetectionContext,
    ): DetectionDiagnostic? {
        if (!isAutoProbeActivity(page.activity) || isQrReceiveActivity(page.activity)) return null
        val hasCompletion = prepared.texts.any { it in alipayCompletionControls }
        if (!hasCompletion) return null
        if (alipayNonResultMarkers.any(prepared.joined::contains)) return null
        if (alipayOccludedIncomeExclusions.any(prepared.joined::contains) ||
            alipayIncomingPayerPattern.containsMatchIn(prepared.joined)
        ) return null
        if (incomeProhibited.any(prepared.joined::contains)) return null
        if (hasAlipayIncomeStatus(prepared.texts)) return null

        val bannerMatches = prepared.orderedTexts.mapIndexedNotNull { idx, line ->
            val raw = alipayHeadsUpExpensePatterns.firstNotNullOfOrNull { it.find(line)?.groupValues?.get(1) }
                ?: return@mapIndexedNotNull null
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
        if (page.activity !in alipayDedicatedResultHosts) return null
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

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

/**
 * Isolated payment platform rule for Taobao (`com.taobao.taobao`).
 * Enforces the 45s post-cashier window for `TMSActivity` / `TBMainActivity` (NEVER in `AUTO_PROBE`),
 * Taobao Flash Buy (淘宝闪购/爆品团/到店自取), `骑士` rebrand, dish-price & fee guards, and strict
 * 6-gate Alipay heads-up banner cross-check.
 */
object TaobaoPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.TAOBAO
    override val isEcommerce: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true
    override val supportsPostCashierWindow: Boolean = true
    override val postCashierWindowMs: Long = 45_000L
    override val streamPackagePatterns: List<String> = listOf(
        "*com.alibaba.android.ultron.*",
        "*com.alipay.android.msp.*",
    )
    override val wakeActivityTokens: List<String> = listOf(
        "*Buy*",
        "*Ultron*",
        "*Weex*",
    )
    override val inferredClassPrefixes: List<String> = listOf(
        "com.taobao.",
        "com.alibaba.android.ultron.",
        "com.alibaba.triver.",
    )

    override fun isPostCaptureBounceActivity(activity: String): Boolean =
        activity == "com.alipay.android.app.pay.MiniLaucherActivity" ||
            activity.startsWith("com.taobao.tao.alipay.cashdesk.")

    private val paymentHint = Regex(
        """\.msp\.|Cash|PayResult|PaySuccess|Cashier|TradePay|Purchase|TBBuy|Ultron""",
        RegexOption.IGNORE_CASE,
    )

    private val flashLiveStatusSet = OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES.toSet()

    private val flashLiveCompactSuffix = Regex(
        "^(?:[，,。.:：!！>〉›》＞»→⟩(（]|预计|约|正在|请|距|还有|已|将|商家|门店|骑手|骑士|\\d{1,2}:\\d{2}).{0,80}$",
    )

    private val flashFinishedMarkers = listOf("订单已完成", "已完成", "已送达", "商品已送达", "已签收", "交易完成")
    private val flashMenuMarkers = listOf("选规格", "去结算", "加入购物车", "立即购买")

    private val bannerOverridableProhibited = setOf(
        "去支付", "确认订单", "立即支付", "提交订单", "更多支付方式", "找朋友帮忙付",
    )
    internal val alipayBannerTitles = listOf("交易提醒", "支付提醒", "付款提醒", "动账提醒")
    internal val alipayBannerExpenseAmount = Regex(
        "你有一笔((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元的支出",
    )
    private val checkoutCtaAmount = Regex(
        "(?:立即支付|去支付|提交订单|确认订单)[：:]?[¥￥]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?(?![0-9.])",
    )
    internal val flashMerchantCue = Regex(
        "闪购|小时达|爆品团|饿了么|蜂鸟|城市骑士|骑士|骑手|商家.{0,2}接单|门店.{0,2}接单|送达|备餐|出餐|拣货|配货|" +
            "打包费|餐盒费|配送费|准时宝|吃货卡|催单|到店自取|自取时间|取餐码|核销码|食无忧|号码保护",
    )

    fun isDedicatedCashier(activityName: String): Boolean =
        activityName.startsWith("com.taobao.android.cash.activity.") ||
            activityName.startsWith("com.taobao.tao.alipay.cashdesk.") ||
            activityName.startsWith("com.taobao.tmgcashier.") ||
            activityName.startsWith("com.alipay.android.msp.") ||
            activityName.startsWith("com.alipay.sdk.app.") ||
            activityName.endsWith(".WXPayEntryActivity") ||
            activityName.startsWith("com.unionpay.")

    override fun isCashierInitiationActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (isDedicatedCashier(activityName)) return true
        return activityName == "com.alipay.android.app.pay.MiniLaucherActivity" ||
            activityName.startsWith("com.alipay.mobile.verifyidentity.") ||
            activityName.startsWith("com.alipay.zoloz.") ||
            activityName.startsWith("com.alipay.facex.") ||
            activityName.startsWith("com.alipay.fusion.verify.")
    }

    override fun isPostCashierResultActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        return activityName.startsWith("com.taobao.themis.") ||
            activityName.startsWith("com.alibaba.triver.") ||
            activityName == "com.taobao.tao.TBMainActivity" ||
            activityName == "com.taobao.tao.tbmainfragment.TBMainActivity"
    }

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return !lower.contains("tborderdetail") && !lower.contains("tbwaitpay") &&
            (activityName.startsWith("com.taobao.") ||
                activityName.startsWith("com.alibaba.") ||
                activityName.startsWith("com.alipay.") ||
                activityName.startsWith("com.unionpay."))
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        if (isPostCashierResultActivity(activityName)) return false
        return PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName) ||
            activityName == "com.taobao.taobao.wxapi.WXPayEntryActivity" ||
            activityName.startsWith("com.taobao.android.cash.activity.") ||
            activityName.startsWith("com.taobao.tao.alipay.cashdesk.") ||
            activityName.startsWith("com.taobao.tmgcashier.") ||
            activityName.startsWith("com.taobao.android.purchase.") ||
            activityName.startsWith("com.alibaba.android.ultron.") ||
            activityName == "com.taobao.weex.weexv2.page.WeexV2Activity" ||
            activityName.startsWith("com.taobao.browser.") ||
            ((activityName.startsWith("com.taobao.") || activityName.startsWith("com.alibaba.")) &&
                paymentHint.containsMatchIn(activityName))
    }

    override fun classifyActivity(activityName: String): ActivityRole = when {
        activityName.isBlank() -> ActivityRole.IGNORE
        CapturePrivacy.isSensitiveActivity(activityName) -> ActivityRole.SENSITIVE
        isDedicatedCashier(activityName) -> ActivityRole.CASHIER
        isPostCashierResultActivity(activityName) -> ActivityRole.POST_CASHIER_RESULT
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
            blockedHeaders = PlatformDetectionSupport.ecommerceBlockedHeaders,
            includeEcommerceSummary = true,
        )?.let { return it }

        val tier1ActualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.orderedTexts)
        val effectiveActualAmounts = if (tier1ActualAmounts.isNotEmpty()) {
            tier1ActualAmounts
        } else {
            PlatformAmountMatcher.extractEcommerceSummaryAmounts(prepared.orderedTexts)
        }

        val joinedForProhibited = prepared.joined.replace("已提交订单", "")
        val prohibitedMatches = PlatformDetectionSupport.ecommerceProhibited.indices.filter {
            joinedForProhibited.contains(PlatformDetectionSupport.ecommerceProhibited[it])
        }
        if (prohibitedMatches.isNotEmpty()) {
            // Strict 6-gate post-cashier Alipay heads-up banner cross-check for Taobao Flash Buy
            // checkout screens (TMSActivity) that briefly linger after fingerprint pay.
            if (ctx.recentCashierTransition &&
                prohibitedMatches.all { PlatformDetectionSupport.ecommerceProhibited[it] in bannerOverridableProhibited }
            ) {
                val bannerCents = extractAlipayHeadsUpExpenseCents(prepared.texts, prepared.joined)
                val pageTotalCents = effectiveActualAmounts.singleOrNull()
                    ?: extractCheckoutCtaAmounts(prepared.orderedTexts).singleOrNull()
                if (bannerCents != null && pageTotalCents != null && bannerCents == pageTotalCents) {
                    val bannerSelected = listOf(bannerCents)
                    val bannerSignals = PlatformDetectionSupport.buildSignals(
                        prepared = prepared,
                        statusKind = "banner_cross_check",
                        actualAmounts = effectiveActualAmounts,
                        selectedAmounts = bannerSelected,
                        hasBannerCrossCheck = true,
                        includeEcommerceSummary = true,
                    )
                    return PlatformDetectionSupport.finalizeSingleAmountMatch(
                        page = page,
                        texts = prepared.texts,
                        selectedAmounts = bannerSelected,
                        visitId = ctx.visitId,
                        direction = Direction.EXPENSE,
                        matchedReason = "matched_expense",
                        signals = bannerSignals,
                    )
                }
            }
            val selectedForDiag = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, effectiveActualAmounts)
            return DetectionDiagnostic(
                null,
                "ecommerce_prohibited:${prohibitedMatches.first()}",
                PlatformDetectionSupport.buildSignals(
                    prepared = prepared,
                    statusKind = "prohibited",
                    actualAmounts = effectiveActualAmounts,
                    selectedAmounts = selectedForDiag,
                    includeEcommerceSummary = true,
                ),
            )
        }

        val explicitSuccess = PlatformDetectionSupport.hasEcommerceSuccessStatus(page.texts, prepared.texts)
        val taobaoFlashLiveExplicit = !explicitSuccess &&
            ctx.recentCashierTransition &&
            hasTaobaoFlashLiveStatus(page.texts, prepared.texts)
        val taobaoFlashLiveHeuristic = !explicitSuccess &&
            !taobaoFlashLiveExplicit &&
            ctx.recentCashierTransition &&
            isPostCashierResultActivity(page.activity) &&
            effectiveActualAmounts.size == 1 &&
            flashFinishedMarkers.none(prepared.joined::contains) &&
            flashMenuMarkers.none(prepared.joined::contains) &&
            OcrTextLexicon.TAOBAO_FLASH_PROGRESS_CUE.containsMatchIn(prepared.joined) &&
            hasTaobaoFlashOrderControl(prepared.texts)
        val taobaoFlashLive = taobaoFlashLiveExplicit || taobaoFlashLiveHeuristic

        if (!explicitSuccess && !taobaoFlashLive) {
            val selectedForDiag = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, effectiveActualAmounts)
            return DetectionDiagnostic(
                null,
                "no_expense_status",
                PlatformDetectionSupport.buildSignals(
                    prepared = prepared,
                    statusKind = "none",
                    actualAmounts = effectiveActualAmounts,
                    selectedAmounts = selectedForDiag,
                    includeEcommerceSummary = true,
                ),
            )
        }

        val completionControl = prepared.texts.any {
            val stripped = PlatformDetectionSupport.stripTrailingArrows(it)
            stripped in PlatformDetectionSupport.ecommerceCompletionControls ||
                stripped in OcrTextLexicon.TAOBAO_FLASH_ORDER_CONTROLS
        }
        val bannerFallbackCents = if (explicitSuccess &&
            effectiveActualAmounts.isEmpty() &&
            completionControl &&
            (!isPostCashierResultActivity(page.activity) || ctx.recentCashierTransition)
        ) {
            extractAlipayHeadsUpExpenseCents(prepared.texts, prepared.joined)
        } else {
            null
        }
        val selectedAmounts = if (bannerFallbackCents != null) {
            listOf(bannerFallbackCents)
        } else {
            PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, effectiveActualAmounts)
        }
        val statusKind = if (explicitSuccess) "explicit_success" else "flash_live"
        val signals = PlatformDetectionSupport.buildSignals(
            prepared = prepared,
            statusKind = statusKind,
            actualAmounts = effectiveActualAmounts,
            selectedAmounts = selectedAmounts,
            hasBannerCrossCheck = bannerFallbackCents != null,
            includeEcommerceSummary = true,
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
                val hasTime = listOf("支付时间", "付款时间", "转账时间", "交易时间", "成交时间")
                    .any(prepared.joined::contains)
                val dedicatedCashier = isDedicatedCashier(page.activity)
                val taobaoFlashResultHost = ctx.recentCashierTransition || page.activity.startsWith("com.taobao.themis.")
                when {
                    // Require an explicit labeled order total (Tier-1 实付* or Tier-2 小计/合计)
                    // on live tracking pages so a single above-the-fold dish price is never booked.
                    taobaoFlashLive -> if (effectiveActualAmounts.size == 1) null else "taobao_flash_structure"
                    dedicatedCashier -> null
                    bannerFallbackCents != null -> null
                    effectiveActualAmounts.size != 1 && !(transaction != null && hasTime) &&
                        !(taobaoFlashResultHost && completionControl && prepared.texts.none { it.contains("商品价格") }) -> "taobao_structure"
                    else -> null
                }
            },
        )
    }

    override fun defaultMerchant(direction: Direction, compact: String): String =
        if (flashMerchantCue.containsMatchIn(compact)) "淘宝闪购" else "淘宝支出"

    private fun hasTaobaoFlashLiveStatus(rawTexts: List<String>, compactTexts: List<String>): Boolean {
        val candidates = rawTexts + compactTexts
        return candidates.any { raw ->
            val cleaned = PlatformDetectionSupport.cleanStatusLine(raw)
            if (cleaned.isEmpty()) return@any false
            val compact = cleaned.replace(PlatformDetectionSupport.whitespace, "")
            if (compact in flashLiveStatusSet) return@any true
            OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES.any { status ->
                when {
                    cleaned.startsWith(status) -> {
                        val rest = cleaned.removePrefix(status)
                        rest.isEmpty() ||
                            (rest.length <= 80 && (rest.first().isWhitespace() ||
                                flashLiveCompactSuffix.matches(rest.replace(PlatformDetectionSupport.whitespace, ""))))
                    }
                    compact.startsWith(status) -> {
                        val rest = compact.removePrefix(status)
                        rest.isEmpty() || flashLiveCompactSuffix.matches(rest)
                    }
                    else -> false
                }
            }
        }
    }

    private fun hasTaobaoFlashOrderControl(texts: List<String>): Boolean = texts.any {
        PlatformDetectionSupport.stripTrailingArrows(it) in OcrTextLexicon.TAOBAO_FLASH_ORDER_CONTROLS
    }

    private fun extractAlipayHeadsUpExpenseCents(texts: List<String>, joined: String): Long? {
        if (alipayBannerTitles.none(joined::contains)) return null
        if (texts.none { it == "刚刚" || it.startsWith("刚刚") } && !joined.contains("刚刚")) return null
        return alipayBannerExpenseAmount.findAll(joined)
            .mapNotNull { Money.parseCents(it.groupValues[1]) }
            .filter { it > 0L }
            .distinct()
            .singleOrNull()
    }

    private fun extractCheckoutCtaAmounts(orderedTexts: List<String>): List<Long> = orderedTexts.flatMap { text ->
        checkoutCtaAmount.findAll(text).mapNotNull { Money.parseCents(it.groupValues[1]) }.toList()
    }.distinct()
}

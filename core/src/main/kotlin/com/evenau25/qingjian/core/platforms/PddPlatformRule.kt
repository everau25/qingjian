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
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.OcrLineGeometry
import com.evenau25.qingjian.core.PaymentApp
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.normalize

/** Isolated payment platform rule for Pinduoduo (`com.xunmeng.pinduoduo`). */
object PddPlatformRule : PaymentPlatformRule {
    override val app: PaymentApp = PaymentApp.PINDUODUO
    override val isEcommerce: Boolean = true
    override val participatesInPostCashierDedup: Boolean = true
    override val wakeActivityTokens: List<String> = listOf(
        "*NewPage*",
        "*Lego*",
    )

    private const val PDD_MASK_ACTIVITY = "com.xunmeng.pinduoduo.activity.NewPageMaskActivity"
    private const val TOP_BANNER_MAX_Y_RATIO = 0.35

    private val exactContainers = setOf(
        "com.xunmeng.pinduoduo.wxapi.WXPayEntryActivity",
        "com.xunmeng.pinduoduo.activity.NewPageActivity",
        "com.xunmeng.pinduoduo.activity.NewPageFoldActivity",
        PDD_MASK_ACTIVITY,
        "com.xunmeng.pinduoduo.app_activity.lego.LegoContainerTitanActivity",
    )

    private val rootExact = setOf(
        "com.xunmeng.pinduoduo.app_pay.core.PayActivity",
        "com.xunmeng.pinduoduo.wallet.jsapi.WalletApiActivity",
    )

    private val wechatBannerSenderRegex = Regex(
        "^[✓√✔✅●○•·◉◎◆◇■□★☆|｜>〉›》<]*(?:\\[[0-9]+条\\])?微信支付(?:凭证)?" +
            "(?:$|[:：]?(?:已扣费|已支付|已付款|扣款成功|支付成功|付款成功).*|[·•|｜:：]?刚刚[⌄∨vV<>〈〉›»^⌃]?$)",
    )
    private val wechatBannerFreshRegex = Regex(
        "^(?:.{0,2}刚刚|(?:\\[[0-9]+条\\])?微信支付[·•|｜:：]?刚刚)[⌄∨vV<>〈〉›»^⌃]?$",
    )
    private val wechatBannerLineReject = Regex(
        "退款|退回|退还|到账|收款|收钱|领券|领取|免费领|待领|可领|最高|最多",
    )
    private val wechatBannerExpenseAmountRegex = Regex(
        "^(?:(?:\\[[0-9]+条\\])?(?:微信支付(?:凭证)?)?[:：]?)?(?:已扣费|已支付|已付款|扣款成功|付款成功|支付成功)[:：]?" +
            "(?:人民币|RMB|CNY)?(?:¥((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|" +
            "Y((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})\\.[0-9]{2})元?|" +
            "((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元)(?![0-9.])",
    )
    private val wechatBannerStandaloneChargeLabel = Regex(
        "^(?:(?:\\[[0-9]+条\\])?(?:微信支付(?:凭证)?)?[:：]?)?(?:已扣费|已支付|已付款|扣款成功)[:：]?$",
    )

    private val maskOrderSavedCue = Regex("本单(?:已省|共省|已优惠|共优惠|已减|共减)")
    private val maskGroupStatusCue = Regex(
        "还差[0-9]+人.{0,16}拼单|邀请好友.{0,10}拼单|邀请.{0,6}拼单|拼单成功|拼团成功|成团成功|承诺.{0,8}送达|超时必赔",
    )
    private val maskAnyPopupCue = Regex(
        "还差[0-9]+人|邀请好友|拼单成功|拼团成功|成团成功|微信好友|QQ好友|继续逛逛|查看订单详情|查看订单|承诺.{0,8}送达|超时必赔",
    )
    private val maskOrderDetailControls = setOf("查看订单详情", "查看订单")
    private val maskRefundOrUnpaidReject = Regex(
        "退款成功|已退款|已部分退款|已全额退款|累计退款|退款金额|退款处理中|退款中|先用后付|确认收货后再付款|尚未扣款|未扣款",
    )

    override fun isCashierInitiationActivity(activityName: String): Boolean =
        activityName.startsWith("com.xunmeng.pinduoduo.app_pay.") ||
            activityName.startsWith("com.xunmeng.pinduoduo.wallet.") ||
            activityName.startsWith("com.xunmeng.pinduoduo.auth_pay.") ||
            activityName.endsWith(".WXPayEntryActivity") ||
            activityName.startsWith("com.alipay.") ||
            activityName.startsWith("com.unionpay.")

    override fun isEligibleActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        val lower = activityName.lowercase()
        return !lower.contains(".sign.") && (
            activityName.startsWith("com.xunmeng.pinduoduo.app_pay.") ||
                activityName.startsWith("com.xunmeng.pinduoduo.wallet.") ||
                activityName.startsWith("com.xunmeng.pinduoduo.auth_pay.") ||
                activityName in exactContainers ||
                PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName)
            )
    }

    override fun isAutoProbeActivity(activityName: String): Boolean {
        if (activityName.isBlank()) return false
        if (CapturePrivacy.isSensitiveActivity(activityName)) return false
        if (PlatformDetectionSupport.isCommonNonPaymentActivity(activityName)) return false
        if (!isEligibleActivity(activityName)) return false
        if (PlatformDetectionSupport.isHistoryActivity(activityName)) return false
        return activityName in rootExact ||
            activityName in exactContainers ||
            activityName.startsWith("com.xunmeng.pinduoduo.wallet.pay.internal.") ||
            activityName.startsWith("com.xunmeng.pinduoduo.auth_pay.") ||
            PlatformDetectionSupport.isSharedThirdPartyPaySdk(activityName)
    }

    override fun classifyActivity(activityName: String): ActivityRole = when {
        activityName.isBlank() -> ActivityRole.IGNORE
        CapturePrivacy.isSensitiveActivity(activityName) -> ActivityRole.SENSITIVE
        isCashierInitiationActivity(activityName) -> ActivityRole.CASHIER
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
        val standard = PlatformDetectionSupport.diagnoseStandardEcommerce(
            page = page,
            prepared = prepared,
            ctx = ctx,
            dedicatedCashier = isCashierInitiationActivity(page.activity),
        )
        if (standard.match != null) return standard

        val allowMaskBannerFallback = page.activity == PDD_MASK_ACTIVITY &&
            (standard.reason == "no_expense_status" ||
                (standard.reason.startsWith("amounts_count:") && (standard.signals?.actualAmountCount ?: 0) == 0))
        if (allowMaskBannerFallback) {
            val bannerCents = extractWechatMaskBannerCents(
                lines = prepared.orderedTexts.map { LocalOcrLine(it, 0, 0, 0, 0) },
                height = 0,
            )
            if (bannerCents != null) {
                val bannerSelected = listOf(bannerCents)
                val signals = PlatformDetectionSupport.buildSignals(
                    prepared = prepared,
                    statusKind = "banner_cross_check",
                    actualAmounts = bannerSelected,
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
                    signals = signals,
                )
            }
        }
        return standard
    }

    override fun extractOverrides(
        lines: List<LocalOcrLine>,
        compact: String,
        ctx: ParseContext,
    ): PlatformParseHints {
        val bannerCents = extractWechatMaskBannerCents(lines, ctx.height) ?: return PlatformParseHints()
        return PlatformParseHints(
            preferredAmountCents = bannerCents,
            extraAcceptedExpense = true,
        )
    }

    override fun defaultMerchant(direction: Direction, compact: String): String = "拼多多消费"

    /**
     * SSOT cross-check for PDD WeChat passwordless payment popups (`NewPageMaskActivity`):
     * requires a top real-time WeChat Pay charge banner (`微信支付` + `刚刚` + `已扣费/已支付¥XX`),
     * genuine PDD post-order popup cues (`本单已省` + popup action/group cue, or zero-discount
     * group-buy cue + `查看订单详情`), zero unpaid/detail/refund blockers, and never overrides
     * an explicit on-page paid total.
     */
    private fun extractWechatMaskBannerCents(
        lines: List<LocalOcrLine>,
        height: Int,
    ): Long? {
        val compactLines = lines.map { line ->
            line to normalize(line.text).replace(PlatformDetectionSupport.whitespace, "")
        }.filter { it.second.isNotEmpty() }
        if (compactLines.isEmpty()) return null

        val allCompact = compactLines.map { it.second }
        val allJoined = allCompact.joinToString("|")
        if (allCompact.any { it in PlatformDetectionSupport.ecommerceBlockedHeaders }) return null
        if (PlatformDetectionSupport.prohibited.any(allJoined::contains)) return null
        val joinedForProhibited = allJoined.replace("已提交订单", "")
        if (PlatformDetectionSupport.ecommerceProhibited.any(joinedForProhibited::contains)) return null
        if (maskRefundOrUnpaidReject.containsMatchIn(allJoined)) return null

        val hasGeometry = height > 0 && compactLines.any { (line, _) -> line.bottom > line.top }
        val maxBannerTop = (height * TOP_BANNER_MAX_Y_RATIO).toInt()
        fun isInBannerZone(line: LocalOcrLine): Boolean =
            !hasGeometry || (line.bottom > line.top && line.top <= maxBannerTop)

        val bannerIndices = HashSet<Int>()
        var hasSender = false
        var hasFresh = false
        val bannerAmounts = mutableListOf<Long>()

        compactLines.forEachIndexed { idx, (line, text) ->
            if (!isInBannerZone(line)) return@forEachIndexed
            if (wechatBannerLineReject.containsMatchIn(text)) return@forEachIndexed
            if (wechatBannerSenderRegex.matches(text)) {
                hasSender = true
                bannerIndices.add(idx)
            }
            if (wechatBannerFreshRegex.matches(text)) {
                hasFresh = true
                bannerIndices.add(idx)
            }
            val amountMatch = wechatBannerExpenseAmountRegex.find(text)
            if (amountMatch != null) {
                val raw = amountMatch.groupValues[1]
                    .ifBlank { amountMatch.groupValues[2] }
                    .ifBlank { amountMatch.groupValues[3] }
                Money.parseCents(raw)?.takeIf { it > 0L }?.let {
                    bannerAmounts += it
                    bannerIndices.add(idx)
                }
            } else if (wechatBannerStandaloneChargeLabel.matches(text)) {
                val adjIdx = findAdjacentBannerAmountIndex(compactLines, idx, line, hasGeometry, ::isInBannerZone)
                if (adjIdx >= 0) {
                    val adjText = compactLines[adjIdx].second
                    if (!wechatBannerLineReject.containsMatchIn(adjText)) {
                        PlatformAmountMatcher.parseLabeledAmount(adjText)
                            .filter { it > 0L }
                            .singleOrNull()
                            ?.let {
                                bannerAmounts += it
                                bannerIndices.add(idx)
                                bannerIndices.add(adjIdx)
                            }
                    }
                }
            }
        }
        if (!hasSender || !hasFresh) return null
        val bannerCents = bannerAmounts.distinct().singleOrNull() ?: return null

        val nonBannerEntries = compactLines.filterIndexed { idx, _ -> idx !in bannerIndices }
        if (nonBannerEntries.isEmpty()) return null
        val nonBannerCompact = nonBannerEntries.map { it.second }
        val nonBannerRaw = nonBannerEntries.map { it.first.text }

        val nonBannerActual = PlatformAmountMatcher.extractActualAmounts(nonBannerCompact).ifEmpty {
            PlatformAmountMatcher.extractEcommerceSummaryAmounts(nonBannerCompact)
        }
        if (nonBannerActual.isNotEmpty() && nonBannerActual.singleOrNull() != bannerCents) return null
        if (PlatformDetectionSupport.hasEcommerceSuccessStatus(nonBannerRaw, nonBannerCompact) &&
            PlatformAmountMatcher.extractSuccessAnchoredAmounts(nonBannerCompact).isNotEmpty()
        ) {
            return null
        }

        val nonBannerJoined = nonBannerCompact.joinToString("|")
        val hasSavedCue = maskOrderSavedCue.containsMatchIn(nonBannerJoined)
        val hasAnyPopupCue = maskAnyPopupCue.containsMatchIn(nonBannerJoined)
        val hasGroupStatusCue = maskGroupStatusCue.containsMatchIn(nonBannerJoined)
        val hasOrderDetailControl = nonBannerCompact.any {
            PlatformDetectionSupport.stripTrailingArrows(it) in maskOrderDetailControls
        }
        if (!((hasSavedCue && hasAnyPopupCue) || (hasGroupStatusCue && hasOrderDetailControl))) return null
        return bannerCents
    }

    private fun findAdjacentBannerAmountIndex(
        compactLines: List<Pair<LocalOcrLine, String>>,
        labelIndex: Int,
        labelLine: LocalOcrLine,
        hasGeometry: Boolean,
        isInBannerZone: (LocalOcrLine) -> Boolean,
    ): Int {
        if (!hasGeometry || labelLine.bottom <= labelLine.top || labelLine.right <= labelLine.left) {
            return if (labelIndex + 1 < compactLines.size) labelIndex + 1 else -1
        }
        val labelH = (labelLine.bottom - labelLine.top).coerceAtLeast(1)
        var bestIdx = -1
        var bestDx = Int.MAX_VALUE
        compactLines.forEachIndexed { idx, (other, _) ->
            if (idx == labelIndex || !isInBannerZone(other)) return@forEachIndexed
            if (other.bottom <= other.top || other.right <= other.left) return@forEachIndexed
            if (!OcrLineGeometry.sameRowVertically(labelLine, other, 0.85)) return@forEachIndexed
            val dx = other.left - labelLine.right
            if (dx >= -labelH / 2 && dx < bestDx) {
                bestDx = dx
                bestIdx = idx
            }
        }
        return bestIdx
    }
}

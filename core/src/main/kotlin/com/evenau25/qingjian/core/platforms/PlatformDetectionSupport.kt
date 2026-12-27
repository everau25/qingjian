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

import com.evenau25.qingjian.core.DetectionDiagnostic
import com.evenau25.qingjian.core.DiagnosticSignals
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.OcrLineGeometry
import com.evenau25.qingjian.core.OcrTextLexicon
import com.evenau25.qingjian.core.PaymentMatch
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.normalize
import java.security.MessageDigest
import kotlin.math.abs

/** Normalized per-frame token view prepared once before platform rule evaluation. */
internal data class PreparedPage(
    val orderedTexts: List<String>,
    val texts: List<String>,
    val joined: String,
)

/** Shared detection, matching, QR-income, and standard e-commerce primitives for platform rules. */
internal object PlatformDetectionSupport {
    const val INCOME_RECENCY_WINDOW_MS = 10 * 60_000L

    val whitespace = Regex("\\s+")
    val trailingArrows = Regex("[>〉›》＞»→⟩]+$")
    private val clockText = Regex("\\d{1,2}:\\d{2}(:\\d{2})?")
    private val receivedTimePrefix = Regex("^\\s*(?:收钱时间|收款时间|到账时间)\\s*[：:]?\\s*")
    private val receivedTimeLabel = Regex("^(?:收钱时间|收款时间|到账时间)[：:]?")

    private val historyActivityPattern = Regex(
        "detail|orderinfo|billhistory|transactionrecord|billlist|recorddetail|collectbill|waitpay|transferrecord",
        RegexOption.IGNORE_CASE,
    )

    private val nonPaymentCommonPattern = Regex(
        "(?:^|\\.)(?:SplashActivity|MainActivity|DetailActivity|LivePlayActivity|SearchResultActivity|" +
            "FlowPageActivity|TBOrderDetailActivity|TBWaitPayActivity|MyOrderDetailActivity|" +
            "OrderDetailActivityTaro|UPActivityScanOrderDetail|UPActivityP2PTransferRecord)$",
        RegexOption.IGNORE_CASE,
    )

    val successStatuses = setOf(
        "支付成功", "付款成功", "交易成功", "转账成功",
        "支付完成", "付款完成", "转账完成", "已转入对方账户", "已转入对方支付宝账户",
        "碰一下支付成功", "碰一下付款成功", "碰一下支付完成",
        "对方已收钱", "对方已收款", "已被接收",
    )

    val successWithMessage = Regex(
        "^(支付成功|付款成功|转账成功|交易成功|支付完成|付款完成|转账完成|碰一下支付成功|碰一下付款成功|碰一下支付完成)[，,:：].{0,80}$",
    )

    val prohibited = listOf(
        "请输入支付密码", "输入密码", "确认支付", "确认付款", "支付失败", "付款失败",
        "转账失败", "交易失败", "交易关闭", "已退还", "退款中", "待支付", "等待付款",
    )

    val generalHistoryHeaders = setOf("全部账单", "账单详情", "交易详情", "交易记录", "转账详情")
    val remittanceDetailHistoryHeaders = setOf("全部账单", "账单详情", "交易详情", "交易记录")
    val ecommerceBlockedHeaders = setOf("全部账单", "账单详情", "交易详情", "交易记录", "转账详情", "订单详情", "商品详情", "购物车")

    val ecommerceSuccessStatusSet = OcrTextLexicon.ECOMMERCE_SUCCESS_STATUSES.toSet()
    val ecommerceSuccessSafeContinuation = Regex(
        "^(?:[，,。.:：!！>〉›》＞»→⟩(（]|(?:预计|正在|等待|商家|门店|骑手|骑士|查看|返回|请|已为您|取餐|自取|自提|核销)).{0,80}$",
    )

    val ecommerceProhibited = listOf(
        // Indices 0..8 preserved for backward-compatible diagnostic codes:
        "待付款", "去支付", "确认订单", "立即支付", "立即付款", "提交订单", "去结算", "加入购物车", "立即购买",
        // Indices 9..21: unpaid / cancelled-checkout / payment-selection guards:
        "等待支付", "去付款", "继续支付", "继续付款", "未支付", "未付款", "支付剩余", "剩余支付",
        "订单已取消", "订单已关闭", "交易已取消", "更多支付方式", "找朋友帮忙付",
    )

    val ecommerceCompletionControls = setOf(
        "完成", "返回商家", "返回商户", "返回应用", "完成付款", "完成支付",
        "继续购物", "查看订单", "查看訂单", "返回首页", "回首页", "继续逛逛", "再来一单", "催单", "联系商家", "查看详情",
    )

    private val qrReceiveProhibited = listOf(
        "正在付款", "输入金额", "待付款", "等待付款", "已退还", "退款中", "交易关闭", "支付失败", "付款失败",
    )

    private val qrArrivalCues = listOf(
        "收款到账", "微信收款到账", "二维码收款到账", "支付宝到账", "支付宝收款到账",
        "收款成功", "收钱成功", "已收款", "已收钱", "你已收款", "你已收钱", "己收款", "己收钱",
        "已到账", "向你付款", "扫码收款成功",
    )

    private val qrPayerPaidCues = listOf("已付款", "已支付", "付款成功", "支付成功")
    private val qrReceiptCountPattern = Regex("(?:今日收款|共收款|收款|共)([0-9]{1,6})笔")
    private val qrReceiptSummaryTotalPattern = Regex(
        "(?:共计|累计|今日合计|总计|累计收款)[：:]?¥?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?",
    )

    fun isSharedThirdPartyPaySdk(activity: String): Boolean =
        activity.startsWith("com.alipay.sdk.app.") ||
            activity.startsWith("com.alipay.android.msp.") ||
            activity.startsWith("com.unionpay.")

    fun isHistoryActivity(activity: String): Boolean =
        activity.isNotBlank() && historyActivityPattern.containsMatchIn(activity)

    fun isCommonNonPaymentActivity(activity: String): Boolean =
        activity.isNotBlank() && nonPaymentCommonPattern.containsMatchIn(activity)

    fun preparePage(page: PaymentPage): PreparedPage {
        val normalizedTokens = page.texts.map { normalize(it).replace(whitespace, "") }.filter(String::isNotBlank)
        val orderedTexts = OcrLineGeometry.mergeSplitCurrencyTokens(normalizedTokens)
        val texts = orderedTexts.distinct()
        return PreparedPage(orderedTexts, texts, texts.joinToString("|"))
    }

    fun checkCommonPrelude(
        page: PaymentPage,
        prepared: PreparedPage,
        blockedHeaders: Set<String>,
        allowHistoryHeaderOverride: Boolean = false,
        includeEcommerceSummary: Boolean = false,
    ): DetectionDiagnostic? {
        if (prepared.texts.isEmpty()) {
            return DetectionDiagnostic(null, "empty_texts", DiagnosticSignals(topLineKind = "empty"))
        }
        if (!allowHistoryHeaderOverride && prepared.texts.any { it in blockedHeaders }) {
            return DetectionDiagnostic(
                null,
                "history_header",
                buildSignals(prepared, statusKind = "history", includeEcommerceSummary = includeEcommerceSummary),
            )
        }
        val prohibitedIndex = prohibited.indexOfFirst(prepared.joined::contains)
        if (prohibitedIndex >= 0) {
            return DetectionDiagnostic(
                null,
                "prohibited:$prohibitedIndex",
                buildSignals(prepared, statusKind = "prohibited", includeEcommerceSummary = includeEcommerceSummary),
            )
        }
        return null
    }

    fun cleanStatusLine(raw: String): String = normalize(raw).trim()
        .removePrefix("当前状态")
        .removePrefix("交易状态")
        .removePrefix("订单状态")
        .trimStart(':', '：', ' ')
        .replace(OcrTextLexicon.STATUS_LEADING_DECORATIONS, "")
        .replace(OcrTextLexicon.STATUS_TRAILING_DECORATIONS, "")

    fun stripTrailingArrows(text: String): String = text.replace(trailingArrows, "")

    fun hasEcommerceSuccessStatus(rawTexts: List<String>, compactTexts: List<String>): Boolean {
        val candidates = rawTexts + compactTexts
        return candidates.any { raw ->
            val cleaned = cleanStatusLine(raw)
            if (cleaned.isEmpty()) return@any false
            val compact = cleaned.replace(whitespace, "")
            if (compact in ecommerceSuccessStatusSet) return@any true
            OcrTextLexicon.ECOMMERCE_SUCCESS_STATUSES.any { status ->
                if (!cleaned.startsWith(status) && !compact.startsWith(status)) return@any false
                val restRaw = if (cleaned.startsWith(status)) cleaned.removePrefix(status) else ""
                val restCompact = if (compact.startsWith(status)) compact.removePrefix(status) else ""
                if (restCompact.isEmpty()) return@any true
                if (restRaw.isNotEmpty() && restRaw.first().isWhitespace()) {
                    ecommerceSuccessSafeContinuation.matches(restRaw.trimStart().replace(whitespace, ""))
                } else {
                    ecommerceSuccessSafeContinuation.matches(restCompact)
                }
            }
        }
    }

    fun receivedTimeMs(rawTexts: List<String>): Long? {
        val lines = rawTexts.flatMap { it.lineSequence() }.map { normalize(it).trim() }.filter(String::isNotBlank)
        var foundReceivedLabel = false
        var adjacentAfterLabel: Long? = null
        lines.forEachIndexed { index, line ->
            val compact = line.replace(whitespace, "")
            val match = receivedTimeLabel.find(compact) ?: return@forEachIndexed
            foundReceivedLabel = true
            val inline = line.replaceFirst(receivedTimePrefix, "").trim()
            OcrTextLexicon.parseTimestamp(inline)?.let { return it }
            if (match.range.last == compact.lastIndex && adjacentAfterLabel == null) {
                adjacentAfterLabel = lines.getOrNull(index + 1)?.let { OcrTextLexicon.parseTimestamp(it) }
            }
        }
        if (!foundReceivedLabel) return null
        val allTimestamps = lines.mapNotNull { OcrTextLexicon.parseTimestamp(it) }
        return allTimestamps.maxOrNull() ?: adjacentAfterLabel
    }

    fun anyPaymentTimeMs(rawTexts: List<String>): Long? = rawTexts.flatMap { it.lineSequence() }
        .map { normalize(it).trim() }
        .mapNotNull { OcrTextLexicon.parseTimestamp(it) }
        .maxOrNull()

    fun diagnoseQrReceiveIncome(
        page: PaymentPage,
        prepared: PreparedPage,
        ctx: DetectionContext,
    ): DetectionDiagnostic {
        val prohibitedIndex = qrReceiveProhibited.indexOfFirst(prepared.joined::contains)
        if (prohibitedIndex >= 0) return DetectionDiagnostic(null, "qr_prohibited:$prohibitedIndex")
        val hasArrivalCue = prepared.texts.any { line ->
            qrArrivalCues.any(line::contains) || qrPayerPaidCues.any(line::contains)
        }
        if (!hasArrivalCue) return DetectionDiagnostic(null, "no_qr_arrival_status")
        val receivedAtMs = receivedTimeMs(page.texts)
        if (receivedAtMs != null && abs(ctx.nowMs - receivedAtMs) > INCOME_RECENCY_WINDOW_MS) {
            return DetectionDiagnostic(null, "stale_income_time")
        }
        val arrivalAmounts = PlatformAmountMatcher.extractQrArrivalAmounts(prepared.texts)
        val actualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.texts)
        val selectedAmounts = if (arrivalAmounts.size == 1) arrivalAmounts else PlatformAmountMatcher.selectSingleAmount(prepared.texts, actualAmounts)
        return finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = selectedAmounts,
            visitId = ctx.visitId,
            direction = Direction.INCOME,
            matchedReason = "matched_qr_income",
            receivedAtMs = receivedAtMs,
            qrFingerprint = qrReceiptFingerprint(prepared.texts),
        )
    }

    fun diagnoseStandardEcommerce(
        page: PaymentPage,
        prepared: PreparedPage,
        ctx: DetectionContext,
        dedicatedCashier: Boolean,
    ): DetectionDiagnostic {
        val tier1ActualAmounts = PlatformAmountMatcher.extractActualAmounts(prepared.orderedTexts)
        val effectiveActualAmounts = if (tier1ActualAmounts.isNotEmpty()) {
            tier1ActualAmounts
        } else {
            PlatformAmountMatcher.extractEcommerceSummaryAmounts(prepared.orderedTexts)
        }
        val joinedForProhibited = prepared.joined.replace("已提交订单", "")
        val prohibitedMatches = ecommerceProhibited.indices.filter { joinedForProhibited.contains(ecommerceProhibited[it]) }
        if (prohibitedMatches.isNotEmpty()) {
            val selectedForDiag = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, effectiveActualAmounts)
            return DetectionDiagnostic(
                null,
                "ecommerce_prohibited:${prohibitedMatches.first()}",
                buildSignals(prepared, "prohibited", effectiveActualAmounts, selectedForDiag, includeEcommerceSummary = true),
            )
        }
        val explicitSuccess = hasEcommerceSuccessStatus(page.texts, prepared.texts)
        if (!explicitSuccess) {
            val selectedForDiag = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, effectiveActualAmounts)
            return DetectionDiagnostic(
                null,
                "no_expense_status",
                buildSignals(prepared, "none", effectiveActualAmounts, selectedForDiag, includeEcommerceSummary = true),
            )
        }
        val anchoredAmounts = if (effectiveActualAmounts.isEmpty()) {
            PlatformAmountMatcher.extractSuccessAnchoredAmounts(prepared.orderedTexts)
        } else {
            emptyList()
        }
        val primaryActualAmounts = if (effectiveActualAmounts.isNotEmpty()) effectiveActualAmounts else anchoredAmounts
        val selectedAmounts = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, primaryActualAmounts)
        val signals = buildSignals(prepared, "explicit_success", primaryActualAmounts, selectedAmounts, includeEcommerceSummary = true)
        return finalizeSingleAmountMatch(
            page = page,
            texts = prepared.texts,
            selectedAmounts = selectedAmounts,
            visitId = ctx.visitId,
            direction = Direction.EXPENSE,
            matchedReason = "matched_expense",
            signals = signals,
            structureCheck = { transaction ->
                val hasTime = listOf("支付时间", "付款时间", "转账时间", "交易时间", "成交时间").any(prepared.joined::contains)
                val completionControl = prepared.texts.any {
                    val stripped = stripTrailingArrows(it)
                    stripped in ecommerceCompletionControls || stripped in OcrTextLexicon.TAOBAO_FLASH_ORDER_CONTROLS
                }
                when {
                    dedicatedCashier -> null
                    primaryActualAmounts.size != 1 && !(transaction != null && hasTime) &&
                        !(completionControl && prepared.texts.none { it.contains("商品价格") }) -> "ecommerce_structure"
                    else -> null
                }
            },
        )
    }

    fun qrReceiptFingerprint(texts: List<String>): String {
        val count = texts.firstNotNullOfOrNull { qrReceiptCountPattern.find(it)?.groupValues?.get(1) }
        val total = texts.firstNotNullOfOrNull { qrReceiptSummaryTotalPattern.find(it)?.groupValues?.get(1) }
        val arrivalLines = texts.filter { line ->
            !clockText.matches(line) && (qrArrivalCues.any(line::contains) || qrPayerPaidCues.any(line::contains))
        }.sorted().joinToString("|")
        val counter = listOfNotNull(count?.let { "c:$it" }, total?.let { "s:$it" }).joinToString("|")
        return if (counter.isNotEmpty()) "$counter|$arrivalLines" else "live|$arrivalLines"
    }

    fun buildSignals(
        prepared: PreparedPage,
        statusKind: String,
        actualAmounts: List<Long> = PlatformAmountMatcher.extractActualAmounts(prepared.orderedTexts),
        selectedAmounts: List<Long> = PlatformAmountMatcher.selectSingleAmount(prepared.orderedTexts, actualAmounts),
        hasBannerCrossCheck: Boolean = false,
        includeEcommerceSummary: Boolean = false,
    ): DiagnosticSignals {
        val texts = prepared.texts
        val orderedTexts = prepared.orderedTexts
        val joined = prepared.joined
        val topHalfCount = maxOf(1, (texts.size + 1) / 2)
        val hasArrowLine = texts.take(topHalfCount).any { trailingArrows.containsMatchIn(it) }
        val hasFlashCue = OcrTextLexicon.TAOBAO_FLASH_PROGRESS_CUE.containsMatchIn(joined) ||
            OcrTextLexicon.MEITUAN_PROGRESS_CUE.containsMatchIn(joined) ||
            texts.any { stripTrailingArrows(it) in OcrTextLexicon.TAOBAO_FLASH_ORDER_CONTROLS } ||
            listOf("闪购", "爆品团", "蜂鸟", "骑士", "骑手", "预计", "送达", "备餐", "取餐码", "核销码", "小计").any(joined::contains)
        val hasActualLabel = orderedTexts.any(PlatformAmountMatcher::containsActualAmountLabel) ||
            (includeEcommerceSummary && PlatformAmountMatcher.extractEcommerceSummaryAmounts(orderedTexts).isNotEmpty())
        val hasCompletionControl = texts.any {
            val stripped = stripTrailingArrows(it)
            stripped in ecommerceCompletionControls ||
                stripped in OcrTextLexicon.TAOBAO_FLASH_ORDER_CONTROLS ||
                stripped in OcrTextLexicon.MEITUAN_ORDER_CONTROLS
        }
        val hasOrderTime = listOf("支付时间", "付款时间", "转账时间", "交易时间", "成交时间", "收款时间", "收钱时间", "到账时间").any(joined::contains)
        val hasTxId = PlatformAmountMatcher.transactionId(orderedTexts) != null
        val first = texts.firstOrNull().orEmpty()
        val firstCleaned = cleanStatusLine(first).replace(whitespace, "")
        val topLineKind = when {
            first.isEmpty() -> "empty"
            first in ecommerceBlockedHeaders || first in generalHistoryHeaders -> "history"
            prohibited.any(first::contains) || ecommerceProhibited.any(first.replace("已提交订单", "")::contains) -> "prohibited"
            firstCleaned in successStatuses ||
                firstCleaned in ecommerceSuccessStatusSet ||
                firstCleaned in OcrTextLexicon.TAOBAO_FLASH_LIVE_STATUSES ||
                firstCleaned in OcrTextLexicon.MEITUAN_POST_CASHIER_STATUSES -> "status"
            OcrTextLexicon.TAOBAO_FLASH_PROGRESS_CUE.containsMatchIn(first) ||
                OcrTextLexicon.MEITUAN_PROGRESS_CUE.containsMatchIn(first) -> "flash_cue"
            trailingArrows.containsMatchIn(first) -> "arrow_text"
            PlatformAmountMatcher.amounts(first).isNotEmpty() -> "amount"
            else -> "other"
        }
        return DiagnosticSignals(
            statusKind = statusKind,
            hasFlashCue = hasFlashCue,
            hasArrowLine = hasArrowLine,
            hasActualAmountLabel = hasActualLabel,
            actualAmountCount = actualAmounts.size,
            candidateAmountCount = selectedAmounts.size,
            hasCompletionControl = hasCompletionControl,
            hasOrderTime = hasOrderTime,
            hasTxId = hasTxId,
            hasBannerCrossCheck = hasBannerCrossCheck,
            topLineKind = topLineKind,
        )
    }

    fun finalizeSingleAmountMatch(
        page: PaymentPage,
        texts: List<String>,
        selectedAmounts: List<Long>,
        visitId: String?,
        direction: Direction,
        matchedReason: String,
        receivedAtMs: Long? = null,
        qrFingerprint: String? = null,
        signals: DiagnosticSignals? = null,
        structureCheck: ((String?) -> String?)? = null,
    ): DetectionDiagnostic {
        if (selectedAmounts.size != 1) return DetectionDiagnostic(null, "amounts_count:${selectedAmounts.size}", signals)
        val amountCents = selectedAmounts.single()
        if (amountCents <= 0) return DetectionDiagnostic(null, "non_positive_amount", signals)
        val transaction = PlatformAmountMatcher.transactionId(texts)
        structureCheck?.invoke(transaction)?.let { failureReason ->
            return DetectionDiagnostic(null, failureReason, signals)
        }
        return DetectionDiagnostic(
            buildMatch(page, texts, transaction, amountCents, visitId, direction, receivedAtMs, qrFingerprint),
            matchedReason,
            signals,
        )
    }

    private fun buildMatch(
        page: PaymentPage,
        texts: List<String>,
        transaction: String?,
        amountCents: Long,
        visitId: String?,
        direction: Direction,
        receivedAtMs: Long?,
        qrFingerprint: String?,
    ): PaymentMatch {
        val canonical = if (transaction != null) "${page.packageName}|transaction:$transaction" else {
            val content = texts.filterNot { clockText.matches(it) }.sorted().joinToString("|")
            "${page.packageName}|${page.windowId}|${page.activity}|$content"
        }
        val signature = sha256Hex(canonical)
        val identity = when {
            transaction != null -> signature
            direction == Direction.INCOME && receivedAtMs != null ->
                sha256Hex("${page.packageName}|income|received:$receivedAtMs|amount:$amountCents")
            direction == Direction.INCOME && qrFingerprint != null ->
                if (qrFingerprint.startsWith("live|")) {
                    sha256Hex("${page.packageName}|qr_income|${visitId ?: "${page.windowId}|${page.activity}"}|amount:$amountCents|$qrFingerprint")
                } else {
                    sha256Hex("${page.packageName}|qr_income|${page.activity}|amount:$amountCents|$qrFingerprint")
                }
            direction == Direction.INCOME ->
                sha256Hex("${page.packageName}|${visitId ?: "${page.windowId}|${page.activity}"}|income|amount:$amountCents")
            else ->
                sha256Hex("${page.packageName}|${visitId ?: "${page.windowId}|${page.activity}"}|amount:$amountCents")
        }
        return PaymentMatch(
            signature = signature,
            transactionId = transaction,
            packageName = page.packageName,
            windowId = page.windowId,
            activity = page.activity,
            eventIdentity = identity,
            direction = direction,
            amountCents = amountCents,
        )
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

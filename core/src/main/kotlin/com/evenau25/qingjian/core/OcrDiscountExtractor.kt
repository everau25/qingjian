/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.core.platforms.PlatformAmountMatcher
import kotlin.math.abs

/**
 * Single Source of Truth for offline OCR applied-discount extraction across all 11 supported
 * payment platforms (Alipay, WeChat, Taobao/Flash Buy, Meituan, Meituan Waimai, Dianping,
 * JD, PDD, Douyin, Douyin Mall, and ABC Bank).
 *
 * Strictly extracts ONLY already-applied discounts on completed, non-transfer, non-refund
 * expenses. Primary amount extraction blacklists stay completely untouched.
 */
internal object OcrDiscountExtractor {
    private const val CURRENCY_OR_YUAN_TOKEN =
        "(?:[+\\-−]?(?:人民币|RMB|CNY)?[¥￥Y][+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元?|" +
            "[+\\-−]?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.[0-9]{1,2})?)元)"

    private val promoOrFutureReject = Regex(
        "最高(?:立减|减|优惠|省|返)|最多(?:立减|减|优惠|省|返)|领券|去领|点击领|立即领|免费领|待领|可领|可领取|" +
            "待使用|下次|下笔|下回|可抵扣|可用红包|可省|预计省|约省|年省|立省|再减|再省|开通.{0,12}(?:立减|优惠|省|享|领)|" +
            "下单成功(?:立减|满|返)|拼单返|全额返|晒单返|买即返|下单返|再拼[0-9]+单|立返|返现|拆红包|领现金|现金奖励|" +
            "支付奖励|限时奖励|今日下单奖励|月付福利|瓜分|抽免单|免单机会|体验金|券后价?|到手价|参考价|划线价|预估|" +
            "立得|可用于发红包|发红包|零钱通收益|余额宝收益|七日年化|年化|领金币|笔笔攒|微信支付有优惠|吃货卡预计|" +
            "膨胀至|待发放|即将过期|无门槛券|[0-9]+张[0-9.]+元|\\([0-9]+张|（[0-9]+张|" +
            "元包邮|首单价|全网热销|大促价",
    )
    private val screenPrepaidOrFeeCue = Regex(
        "京东E卡|(?<![A-Za-z])E卡|礼品卡|购物卡|猫超卡|储值卡|预付卡|余额抵扣|余额支付|钱包抵扣|零钱抵扣|" +
            "手续费|服务费|配送费(?!减免|优惠|立减|抵扣)|打包费|包装费|餐盒费|餐具费|冷链费|保温袋|运费险|" +
            "(?<!免)运费(?!减免|优惠|立减|抵扣)|快递费(?!减免|优惠|立减|抵扣)|附加费",
    )
    private val prepaidOrFeeReject = Regex(
        "京东E卡|(?<![A-Za-z])E卡|礼品卡|购物卡|猫超卡|储值卡|预付卡|卡内余额|零钱余额|账户余额|可用余额|余额抵扣|余额支付|钱包抵扣|零钱抵扣|" +
            "手续费|服务费|免手续费|配送费(?!减免|优惠|立减|抵扣)|打包费|包装费|餐盒费|餐具费|冷链费|保温袋|运费险|" +
            "(?<!免)运费(?!减免|优惠|立减|抵扣)|快递费(?!减免|优惠|立减|抵扣)|附加费|" +
            "商品总价|商品小计|商品金额|商品总计|实付价",
    )
    private val transferOrRepaymentScreen = Regex(
        "转账成功|汇款成功|转账完成|转账已受理|汇款已受理|跨行转账已受理|已转入对方(?:支付宝)?账户|还款成功|信用卡还款|" +
            "花呗还款|白条还款|零钱提现|提现到银行卡|余额提现|零钱充值|充值到零钱|转入余额宝|转出余额宝|转入零钱通|转出零钱通|" +
            "对方已收[款钱]|已被接收|待.{1,30}确认收款|等待.{0,10}收[款钱]|转账给|微信转账",
    )
    private val headsUpBannerLine = Regex(
        "你有一笔[0-9.,]+元?的支出|^(?:\\[[0-9]+条\\])?(?:支付宝|微信支付)(?:账单|凭证|交易提醒|支付提醒|付款提醒|动账提醒)?[：:]",
    )
    private val bareRuleTag = Regex("满[0-9.,]+减[0-9.,]+")
    private val negativeSign = Regex("[-−]\\s*(?:人民币|RMB|CNY)?[¥￥Y]?\\s*[0-9]")

    // Tier 1A: authoritative single-value total discount summary lines (incl. inline paired "已优惠¥X 实付¥A").
    private const val NON_CUMULATIVE_SUMMARY_PREFIX =
        "(?<!累计)(?<!历史)(?<!年度)(?<!全年)(?<!累计为你)(?<!累计帮你)(?<!历史为你)(?<!年度为你)(?<!全年为你)"
    private val summaryPrefixLabel = Regex(
        "^(?:本单已省|本单共省|本单已优惠|本单共优惠|本单优惠|本单已减|本单共减|" +
            "已优惠|共优惠|优惠合计|总优惠|合计优惠|优惠总额|共减|已减|已省|共省|优惠明细|优惠金额|总计优惠)[：:]?",
    )
    private val inlineSummaryPattern = Regex(
        "$NON_CUMULATIVE_SUMMARY_PREFIX(?:本单已省|本单共省|本单已优惠|本单共优惠|本单优惠|本单已减|本单共减|" +
            "已优惠|共优惠|优惠合计|总优惠|合计优惠|优惠总额|共减|已减|已省|共省|优惠明细|优惠金额|总计优惠)[：:]?$CURRENCY_OR_YUAN_TOKEN(?![0-9.])",
    )
    private val inlineSummaryUnsignedPattern = Regex(
        "$NON_CUMULATIVE_SUMMARY_PREFIX(?:本单已省|本单共省|本单已优惠|本单共优惠|本单优惠|本单已减|本单共减|" +
            "已优惠|共优惠|优惠合计|总优惠|合计优惠|优惠总额|共减|已减|已省|共省|优惠金额)[：:]?\\s*[-−]?([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.([0-9]{1,2}))?(?![0-9.%折张次笔])",
    )
    private val leadingSummaryMoneyPattern = Regex("^$CURRENCY_OR_YUAN_TOKEN(?![0-9.])")

    // Tier 1B: single payment-side applied discount rows & "优惠说明" prose rows.
    private val paymentDiscountPrefixLabel = Regex(
        "^(?:碰一下(?:立减|红包|优惠|立免|随机减)|支付宝(?:立减|优惠|红包)|微信支付(?:立减金?|优惠)|" +
            "京东支付立减|白条立减|多多支付(?:立减|已减)|多多钱包立减|抖音支付立减|抖音月付立减|" +
            "美团月付立减|美团支付立减|买单立减|银行卡立减|信用卡立减|银联优惠|农行立减|" +
            "商户优惠|商户立减|立减优惠|随机立减|随机减|积分抵扣|集分宝抵扣|淘金币抵扣|天猫积分抵扣|京豆抵扣|消费金抵扣|红包抵扣|" +
            "优惠说明|立减|优惠)[：:]?",
    )
    private val paymentDiscountInlinePattern = Regex(
        "(?:碰一下(?:立减|红包|优惠|立免|随机减)|支付宝(?:立减|优惠|红包)|微信支付(?:立减金?|优惠)|" +
            "京东支付立减|白条立减|多多支付(?:立减|已减)|多多钱包立减|抖音支付立减|抖音月付立减|" +
            "美团月付立减|美团支付立减|买单立减|银行卡立减|信用卡立减|银联优惠|农行立减|" +
            "商户优惠|商户立减|立减优惠|随机立减|随机减|积分抵扣|集分宝抵扣|淘金币抵扣|天猫积分抵扣|京豆抵扣|消费金抵扣|红包抵扣|" +
            "立减金抵扣|已抵扣|已立减|立减)[：:]?$CURRENCY_OR_YUAN_TOKEN(?![0-9.])",
    )
    private val discountNoteLabel = Regex("^优惠说明[：:]?")
    private val discountNoteAppliedAmount = Regex(
        "(?:抵扣|立减|减免|优惠|已减|省)$CURRENCY_OR_YUAN_TOKEN(?![0-9.])",
    )

    // Tier 2: itemized e-commerce / delivery deductions (MUST carry negative sign, explicit 减<amt>, or past-tense 抵扣/减免).
    private const val ITEMIZED_LABEL_NAMES =
        "美团神券|神券|美团红包|商家代金券|店铺优惠|商家优惠|平台优惠|平台红包|平台立减|平台满减|平台券|" +
            "店铺红包|商家红包|店铺立减|商家立减|品牌立减|品类券|满减券|叠加券|商品券|商品立减|官方立减|达人优惠|" +
            "跨店满减|门店满减|店铺满减|满减优惠|满减|百亿补贴|国补立减|政府补贴|以旧换新补贴|补贴|津贴|" +
            "超级红包|吃货卡红包|花呗红包|红包抵扣|红包|优惠券|京券|东券|点评券|月卡券|消费券|代金券|商家券|立减金|" +
            "88VIP优惠|PLUS会员优惠|会员优惠|折扣优惠|配送费减免|运费减免|淘金币抵扣|天猫积分抵扣|京豆抵扣|积分抵扣|集分宝抵扣|消费金抵扣"
    private val itemizedLabel = Regex("^(?:$ITEMIZED_LABEL_NAMES)[：:]?")
    private val itemizedInlineSignedPattern = Regex(
        "(?:$ITEMIZED_LABEL_NAMES)[：:]?(?=[-−]|减|(?:人民币|RMB|CNY)?[¥￥Y][-−])(?:减)?$CURRENCY_OR_YUAN_TOKEN(?![0-9.])",
    )
    private val pastTenseDeduction = Regex("抵扣|减免|已减|已优惠|立减")
    private val explicitMinusVerb = Regex("^减(?:人民币|RMB|CNY)?[¥￥Y]?[0-9]")

    // Tier 3: explicit gross order/original price (NEVER 商品总价 / 商品小计!).
    private val explicitGrossLabel = Regex("^(?:原价|原金额|订单金额|应付金额|订单总价|商品总额|原付款金额|原支付金额)[：:]?")

    private val actualClauseSplit = Regex("(?=实付款|实付金额|合计实付|实付合计|订单实付|实际付款|实际支付|已付金额|实付(?![价满])|合计|小计|总计)")

    fun extract(
        lines: List<LocalOcrLine>,
        actualAmountCents: Long?,
        direction: Direction,
        isRefund: Boolean,
        compact: String,
        originPkg: String,
        isFieldLabel: (String) -> Boolean,
    ): Long {
        if (actualAmountCents == null || actualAmountCents <= 0L) return 0L
        if (direction != Direction.EXPENSE || isRefund) return 0L
        if (transferOrRepaymentScreen.containsMatchIn(compact)) return 0L

        val filtered = lines.filterNot { line ->
            val compactLine = line.text.filterNot(Char::isWhitespace)
            headsUpBannerLine.containsMatchIn(compactLine)
        }
        val hasPrepaidOrFee = filtered.any { line ->
            screenPrepaidOrFeeCue.containsMatchIn(line.text.filterNot(Char::isWhitespace))
        }
        val explicitGross = extractExplicitGross(filtered, actualAmountCents, isFieldLabel)
        val allowGrossOverride = !hasPrepaidOrFee

        // Tier 1A: authoritative total discount summary (overrides itemized rows so subtotals never double-count).
        val tier1A = extractSummaryDiscounts(filtered, isFieldLabel)
        if (tier1A.isNotEmpty()) {
            return pickVerifiedDiscount(tier1A, actualAmountCents, explicitGross, allowGrossOverride)
        }

        // Tier 1B + Tier 2: individual payment-side & itemized applied discounts (each span counted at most once).
        val appliedItemsTotal = extractAppliedItemDiscounts(filtered, isFieldLabel, originPkg)
        if (appliedItemsTotal > 0L) {
            return verifyAgainstGross(appliedItemsTotal, actualAmountCents, explicitGross, allowGrossOverride)
        }

        // Tier 3: explicit gross - actual diff (disabled whenever prepaid cards / balance deductions / fees exist).
        if (!hasPrepaidOrFee && explicitGross != null && explicitGross > actualAmountCents) {
            val diff = explicitGross - actualAmountCents
            if (diff in 1L..(Money.MAX_CENTS - actualAmountCents)) return diff
        }
        return 0L
    }

    private fun extractSummaryDiscounts(
        lines: List<LocalOcrLine>,
        isFieldLabel: (String) -> Boolean,
    ): List<Long> {
        val found = LinkedHashSet<Long>()
        lines.forEachIndexed { index, line ->
            val clauses = splitBeforeActualTotal(line.text)
            for (clause in clauses) {
                val compactClause = clause.filterNot(Char::isWhitespace)
                if (isRejectedLine(compactClause)) continue
                inlineSummaryPattern.findAll(compactClause).forEach { m ->
                    parseMatchAmount(m)?.let { if (it > 0L) found.add(it) }
                }
                if (found.isEmpty() && PlatformAmountMatcher.extractChannelPaidAmounts(listOf(compactClause)).isNotEmpty()) {
                    inlineSummaryUnsignedPattern.findAll(compactClause).forEach { u ->
                        parseWholeFrac(u.groupValues[1], u.groupValues[2])?.let { if (it > 0L) found.add(it) }
                    }
                }
                if (found.isEmpty()) {
                    val mPrefix = summaryPrefixLabel.find(compactClause)
                    if (mPrefix != null) {
                        val remainder = compactClause.substring(mPrefix.range.last + 1).trimStart(':', '：')
                        if (remainder.isNotEmpty()) {
                            parseSafeMoney(remainder)?.let { if (it > 0L) found.add(it) }
                                ?: inlineSummaryUnsignedPattern.find(compactClause)?.let { u ->
                                    parseWholeFrac(u.groupValues[1], u.groupValues[2])?.let { if (it > 0L) found.add(it) }
                                }
                        } else {
                            adjacentValue(lines, index, line, isFieldLabel)?.let { adj ->
                                val compactAdj = adj.filterNot(Char::isWhitespace)
                                if (!isRejectedLine(compactAdj)) {
                                    parseSafeMoney(adj)?.let { if (it > 0L) found.add(it) }
                                        ?: leadingSummaryMoneyPattern.find(compactAdj)?.let { lm ->
                                            parseMatchAmount(lm)?.let { if (it > 0L) found.add(it) }
                                        }
                                }
                            }
                        }
                    }
                }
            }
        }
        return found.toList()
    }

    private fun extractAppliedItemDiscounts(
        lines: List<LocalOcrLine>,
        isFieldLabel: (String) -> Boolean,
        originPkg: String,
    ): Long {
        var total = 0L
        fun addSafe(cents: Long) {
            if (cents in 1L..(Money.MAX_CENTS - total)) {
                total += cents
            }
        }
        lines.forEachIndexed { index, line ->
            val clauses = splitBeforeActualTotal(line.text)
            for (clause in clauses) {
                val compactClause = clause.filterNot(Char::isWhitespace)
                if (isRejectedLine(compactClause)) continue
                if (bareRuleTag.containsMatchIn(compactClause) && !negativeSign.containsMatchIn(compactClause)) {
                    continue
                }
                if (discountNoteLabel.containsMatchIn(compactClause)) {
                    val noteBody = compactClause.replaceFirst(discountNoteLabel, "")
                        .ifEmpty { adjacentValue(lines, index, line, isFieldLabel).orEmpty().filterNot(Char::isWhitespace) }
                    if (!isRejectedLine(noteBody)) {
                        discountNoteAppliedAmount.findAll(noteBody).forEach { m ->
                            parseMatchAmount(m)?.let(::addSafe)
                        }
                    }
                    continue
                }
                val inlineSpans = (
                    paymentDiscountInlinePattern.findAll(compactClause).toList() +
                        itemizedInlineSignedPattern.findAll(compactClause).toList()
                    ).mapNotNull { m -> parseMatchAmount(m)?.takeIf { it > 0L }?.let { m.range to it } }
                    .sortedWith(compareBy<Pair<IntRange, Long>> { it.first.first }.thenByDescending { it.first.last })
                if (inlineSpans.isNotEmpty()) {
                    var lastEnd = -1
                    for ((range, cents) in inlineSpans) {
                        if (range.first > lastEnd) {
                            addSafe(cents)
                            lastEnd = range.last
                        }
                    }
                    continue
                }
                val paymentPrefix = paymentDiscountPrefixLabel.find(compactClause)
                if (paymentPrefix != null) {
                    val matchedLabel = compactClause.substring(paymentPrefix.range)
                    // Bare "优惠" / "立减" on noisy e-commerce screens must carry an explicit negative sign unless wallet/bank.
                    val bareAmbiguous = matchedLabel.trimEnd(':', '：') in setOf("优惠", "立减")
                    val remainder = compactClause.substring(paymentPrefix.range.last + 1).trimStart(':', '：')
                    val rawValue = remainder.ifEmpty { adjacentValue(lines, index, line, isFieldLabel).orEmpty() }
                    if (rawValue.isBlank() || isRejectedLine(rawValue.filterNot(Char::isWhitespace))) continue
                    if (bareAmbiguous && originPkg in PaymentPlatformRegistry.ecommercePackages &&
                        !negativeSign.containsMatchIn(rawValue)
                    ) {
                        continue
                    }
                    parseSafeMoney(rawValue)?.let(::addSafe)
                    continue
                }
                val itemPrefix = itemizedLabel.find(compactClause) ?: continue
                val remainder = compactClause.substring(itemPrefix.range.last + 1).trimStart(':', '：')
                val rawValue = remainder.ifEmpty { adjacentValue(lines, index, line, isFieldLabel).orEmpty() }
                if (rawValue.isBlank() || isRejectedLine(rawValue.filterNot(Char::isWhitespace))) continue
                val compactValue = rawValue.filterNot(Char::isWhitespace)
                val hasNegative = negativeSign.containsMatchIn(rawValue) || negativeSign.containsMatchIn(compactClause)
                val hasPastTense = pastTenseDeduction.containsMatchIn(compactClause)
                val hasMinusVerb = explicitMinusVerb.containsMatchIn(compactValue)
                if (!hasNegative && !hasPastTense && !hasMinusVerb) continue
                parseSafeMoney(rawValue)?.let(::addSafe)
            }
        }
        return total
    }

    private fun extractExplicitGross(
        lines: List<LocalOcrLine>,
        actualAmountCents: Long,
        isFieldLabel: (String) -> Boolean,
    ): Long? {
        val candidates = LinkedHashSet<Long>()
        lines.forEachIndexed { index, line ->
            val compactLine = line.text.filterNot(Char::isWhitespace)
            if (isRejectedLine(compactLine)) return@forEachIndexed
            val match = explicitGrossLabel.find(compactLine) ?: return@forEachIndexed
            val remainder = compactLine.substring(match.range.last + 1).trimStart(':', '：')
            val rawValue = remainder.ifEmpty { adjacentValue(lines, index, line, isFieldLabel).orEmpty() }
            if (rawValue.isBlank() || isRejectedLine(rawValue.filterNot(Char::isWhitespace))) return@forEachIndexed
            val cents = parseSafeMoney(rawValue) ?: return@forEachIndexed
            if (cents > actualAmountCents) candidates.add(cents)
        }
        return candidates.singleOrNull()
    }

    private fun pickVerifiedDiscount(
        candidates: List<Long>,
        actualAmountCents: Long,
        explicitGross: Long?,
        allowGrossOverride: Boolean,
    ): Long {
        if (allowGrossOverride && explicitGross != null) {
            val expected = explicitGross - actualAmountCents
            if (expected > 0L && expected in candidates) return expected
        }
        val single = candidates.singleOrNull() ?: return 0L
        return verifyAgainstGross(single, actualAmountCents, explicitGross, allowGrossOverride)
    }

    private fun verifyAgainstGross(
        discountCents: Long,
        actualAmountCents: Long,
        explicitGross: Long?,
        allowGrossOverride: Boolean,
    ): Long {
        if (discountCents <= 0L || discountCents > Money.MAX_CENTS - actualAmountCents) return 0L
        if (allowGrossOverride && explicitGross != null && actualAmountCents + discountCents != explicitGross) {
            val diff = explicitGross - actualAmountCents
            return if (diff in 1L..(Money.MAX_CENTS - actualAmountCents)) diff else 0L
        }
        return discountCents
    }

    private fun splitBeforeActualTotal(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parts = trimmed.split(actualClauseSplit).map(String::trim).filter(String::isNotEmpty)
        return parts.ifEmpty { listOf(trimmed) }
    }

    private fun isRejectedLine(compact: String): Boolean =
        compact.isEmpty() ||
            promoOrFutureReject.containsMatchIn(compact) ||
            prepaidOrFeeReject.containsMatchIn(compact)

    private fun parseMatchAmount(match: MatchResult): Long? {
        val raw = match.groupValues[1].ifBlank { match.groupValues.getOrNull(2).orEmpty() }
        return if (raw.isBlank()) null else Money.parseCents(raw)
    }

    private fun parseWholeFrac(whole: String, frac: String): Long? {
        if (whole.isBlank()) return null
        val raw = if (frac.isNotEmpty()) "$whole.$frac" else whole
        return Money.parseCents(raw)
    }

    private fun parseSafeMoney(raw: String): Long? {
        val stripped = raw.trim().removePrefix("优惠").removePrefix("减").removePrefix("省").trim()
        return OcrFieldExtractor.readMoney(stripped)?.takeIf { it > 0L }
    }

    private fun adjacentValue(
        lines: List<LocalOcrLine>,
        index: Int,
        line: LocalOcrLine,
        isFieldLabel: (String) -> Boolean,
    ): String? {
        val geometric = line.bottom > line.top && line.right > line.left
        if (geometric) {
            val h = (line.bottom - line.top).coerceAtLeast(1)
            val sameRow = lines.filter {
                it !== line && it.left >= line.right - h && OcrFieldExtractor.sameRowVertically(line, it)
            }.sortedBy { it.left }.joinToString(" ") { it.text }
            if (sameRow.isNotBlank()) return sameRow
            val below = lines.filter {
                it.top >= line.bottom && it.top - line.bottom <= h * 1.6 && abs(it.left - line.left) <= h * 2
            }.minByOrNull { it.top }
            if (below != null && !isFieldLabel(below.text)) return below.text
            return null
        }
        return lines.getOrNull(index + 1)?.takeIf { !isFieldLabel(it.text) }?.text
    }
}

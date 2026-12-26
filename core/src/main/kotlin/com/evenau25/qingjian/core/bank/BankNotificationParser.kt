/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bank

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantLexicon
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.normalize
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

enum class BankCardKind {
    CREDIT,
    DEBIT,
    UNKNOWN,
}

/** Explicit bank-card hint extracted from a bank notification or payment-method OCR row. */
data class BankCardHint(
    val bankId: String?,
    val bankName: String?,
    val channelKey: String?,
    val cardTail: String?,
    val cardKind: BankCardKind,
)

/** Structured transaction parsed from an offline bank app or bank SMS notification. */
data class ParsedBankNotification(
    val packageName: String,
    val bankId: String,
    val bankName: String,
    val channelKey: String,
    val cardTail: String?,
    val cardKind: BankCardKind,
    val direction: Direction,
    val amountCents: Long,
    val merchant: String,
    val occurredAtMs: Long,
    val timeExplicit: Boolean,
    val eventIdentity: String,
    val rawTitle: String,
    val rawBody: String,
    val discountCents: Long = 0L,
) {
    fun toCapture(receivedAtMs: Long): Capture = Capture(
        source = Source.NOTIFICATION,
        origin = "$ORIGIN_PREFIX$packageName",
        text = buildString {
            if (rawTitle.isNotBlank()) append(rawTitle).append('\n')
            append(rawBody)
        },
        receivedAt = receivedAtMs,
    )

    fun toParsedBill(): ParsedBill = ParsedBill(
        amountCents = amountCents,
        direction = direction,
        merchant = merchant,
        category = inferBankCategory(merchant, rawBody, direction),
        occurredAt = occurredAtMs,
        transactionId = null,
        reliable = true,
        reason = "已解析银行动账通知",
        timeExplicit = timeExplicit,
        discountCents = if (direction == Direction.EXPENSE) discountCents.coerceAtLeast(0L) else 0L,
    )

    companion object {
        const val ORIGIN_PREFIX: String = "bank_notify:"
    }
}

/** Outcome diagnostic for bank notification parsing (useful for manual debug sessions & PBTs). */
data class BankNotificationParseResult(
    val parsed: ParsedBankNotification?,
    val reason: String,
)

/** Extracts explicit bank + card-tail hints from either a bank notification or payment-method OCR text. */
object BankCardHintExtractor {
    private val explicitCardTailPatterns = listOf(
        Regex("尾号(?:为|是)?\\s*([0-9]{4})(?![0-9])"),
        Regex("(?:信用卡|储蓄卡|借记卡|贷记卡|银行卡|白金卡|卡号?|账户|账号)[\\s(（【*]*([0-9]{4})[)）】]?(?![0-9])"),
        Regex("[*＊]{2,}\\s*([0-9]{4})(?![0-9])"),
        Regex("(?:银行|农行|工行|建行|中行|交行|招行|邮储|中信|浦发|兴业|光大|民生|平安|广发|华夏|微众|银联)[^\\n]{0,12}[(（]([0-9]{4})[)）]"),
    )

    private val paymentMethodLineRegex = Regex(
        "(?:支付方式|付款方式|扣款方式|本单使用|银行卡|储蓄卡|信用卡|借记卡|尾号|农行|农业银行|工商银行|建设银行|中国银行|交通银行|招商银行|邮储银行|中信银行|浦发银行|兴业银行|光大银行|民生银行|平安银行|广发银行|华夏银行|北京银行|上海银行|宁波银行|江苏银行|浙商银行|微众银行|云闪付)",
    )

    private val creditCardCue = Regex("信用卡|贷记卡|白金卡|金卡|信用卡消费|掌上生活|买单吧|发现精彩")
    private val debitCardCue = Regex("储蓄卡|借记卡|活期|一类户|工资卡")

    fun extract(rawText: String, originPackage: String? = null): BankCardHint? {
        if (rawText.isBlank()) return null
        val normalized = normalize(rawText)
        val lines = normalized.lines().map(String::trim).filter(String::isNotEmpty)
        val originCarrier = originPackage?.let(BankNotificationApp::byPackage)
        val relevantText = if (originCarrier != null && !originCarrier.isWalletNotify) {
            normalized
        } else {
            // For screen OCR and wallet notifications, only scan explicit payment-method / card context
            // lines so a merchant named "农行食堂" or a random 4-digit store code never hijacks card routing.
            val relevant = lines.filterIndexed { idx, line ->
                paymentMethodLineRegex.containsMatchIn(line) ||
                    (idx > 0 && lines[idx - 1].trimEnd(':', '：') in setOf("支付方式", "付款方式", "扣款方式"))
            }
            if (relevant.isEmpty()) return null
            relevant.joinToString("\n")
        }

        val originApp = originCarrier?.takeUnless { it.isSmsCarrier || it.isWalletNotify }
        val bankFromText = BankNotificationApp.matchBankInText(relevantText)
        val bank = when {
            originApp != null && originApp != BankNotificationApp.UNIONPAY -> originApp
            else -> bankFromText ?: originApp
        }
        val cardTail = explicitCardTailPatterns.firstNotNullOfOrNull { pattern ->
            pattern.find(relevantText)?.groupValues?.get(1)
        }
        val cardKind = when {
            creditCardCue.containsMatchIn(relevantText) -> BankCardKind.CREDIT
            debitCardCue.containsMatchIn(relevantText) -> BankCardKind.DEBIT
            else -> BankCardKind.UNKNOWN
        }
        if (bank == null && cardTail == null) return null
        // Require either explicit card kind, explicit card tail, or notification origin from a bank app.
        if (originApp == null && cardTail == null && cardKind == BankCardKind.UNKNOWN) return null
        return BankCardHint(
            bankId = bank?.id,
            bankName = bank?.bankName,
            channelKey = bank?.channelKey,
            cardTail = cardTail,
            cardKind = cardKind,
        )
    }
}

/**
 * Pure-JVM parser for Chinese bank app & SMS transaction notifications.
 * Strictly ignores OTP codes, credit-limit alerts, monthly bill reminders, failed attempts,
 * balance queries, and promotional pushes; parses both completed expenses and clear inflows.
 */
object BankNotificationParser {
    private val hardNoiseKeywords = listOf(
        "验证码", "校验码", "动态码", "动态密码", "确认码", "安全码", "切勿告知", "请勿泄露", "切勿泄露",
        "账单已出", "本期账单", "应还金额", "最低还款", "最后还款日", "还款提醒", "到期还款", "即将到期",
        "额度调整", "额度提升", "固定额度", "临时额度", "提额", "预审批", "分期邀请", "账单分期",
        "登录提醒", "登录成功", "密码修改", "修改密码", "重置密码", "绑定成功", "解绑成功", "签约成功",
        "余额不足", "交易失败", "支付失败", "扣款失败", "转账失败", "汇款失败", "未成功", "已撤销", "已冲正",
        "抽奖", "福利", "免费领", "回T", "回复TD", "退订", "积分兑换", "限时活动",
    )

    private val balanceClauseRegex = Regex(
        "(?:当前|可用|账户|活期|卡内)?(?:余额|可用额度|剩余额度|本期应还|最低还款)[：:为是]?\\s*(?:人民币|RMB|CNY|¥|￥)?\\s*[+-]?[0-9,]+(?:\\.[0-9]{1,2})?\\s*元?",
    )

    /**
     * Right-hand numeric/date/time boundary preventing date/time tokens (e.g. `04月`, `12:00`,
     * `2026-04-01`, `100%`, or partial thousands `1,234`) from being misread as money amounts.
     */
    internal const val AMOUNT_RIGHT_BOUNDARY = "(?![0-9.%年月日时時分秒:/]|-[0-9]|,[0-9]{3}|\\s*[年月日时時分秒])"
    internal const val AMOUNT_NUMBER_BODY = "([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.([0-9]{1,2}))?$AMOUNT_RIGHT_BOUNDARY"

    private val smsBankShortcodeMap: Map<String, BankNotificationApp> = mapOf(
        "95599" to BankNotificationApp.ABC,
        "95588" to BankNotificationApp.ICBC,
        "95533" to BankNotificationApp.CCB,
        "95566" to BankNotificationApp.BOC,
        "95559" to BankNotificationApp.BOCOM,
        "95555" to BankNotificationApp.CMB,
        "95580" to BankNotificationApp.PSBC,
        "95558" to BankNotificationApp.CITIC,
        "95528" to BankNotificationApp.SPDB,
        "95561" to BankNotificationApp.CIB,
        "95595" to BankNotificationApp.CEB,
        "95568" to BankNotificationApp.CMBC,
        "95511" to BankNotificationApp.PINGAN,
        "95508" to BankNotificationApp.CGB,
        "95577" to BankNotificationApp.HXB,
    )

    private val expenseAmountPatterns = listOf(
        Regex("(?:发生一笔|完成一笔|成功)?(?:消费|刷卡消费|快捷支付|网上支付|线上支付|扫码支付|POS消费|预授权完成|支出|支取|扣款|扣费|代扣|转出|汇出|转账支出|付款|支付|缴费|取款|取现|消费支出)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[-－]){0,7}$AMOUNT_NUMBER_BODY\\s*元?"),
        Regex("(?:[-－]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[-－]\\s*)?$AMOUNT_NUMBER_BODY\\s*元?\\s*(?:消费|支出|扣款|扣费|转出|付款|支付)"),
        Regex("[-－]\\s*$AMOUNT_NUMBER_BODY\\s*元\\s*(?:消费|支出|扣款|扣费|转出|付款|支付)"),
    )

    private val incomeAmountPatterns = listOf(
        Regex("(?:发生一笔|完成一笔|成功)?(?:收入|入账|到账|转入|汇入|收款|存入|代发工资|工资入账|奖金入账|退款入账|退款到账|退货入账|消费退货|撤消退货|银联入账|网银转入|跨行转入)(?:金额)?(?:人民币|RMB|CNY|¥|￥|为|：|:|\\s|[+＋]){0,7}$AMOUNT_NUMBER_BODY\\s*元?"),
        Regex("(?:[+＋]\\s*)?(?:人民币|RMB|CNY|¥|￥)\\s*(?:[+＋]\\s*)?$AMOUNT_NUMBER_BODY\\s*元?\\s*(?:收入|入账|到账|转入|汇入|收款|存入|退款)"),
        Regex("[+＋]\\s*$AMOUNT_NUMBER_BODY\\s*元\\s*(?:收入|入账|到账|转入|汇入|收款|存入|退款)"),
    )

    private val expenseVerbCue = Regex("消费|支出|支取|扣款|扣费|代扣|转出|汇出|快捷支付|网上支付|扫码支付|付款|缴费|取款|取现")
    private val incomeVerbCue = Regex("收入|入账|到账|转入|汇入|收款|存入|工资|退款入账|退款到账|退货")

    private val fullDateTimeRegex = Regex(
        "(20[0-9]{2})[年/.-]([0-9]{1,2})[月/.-]([0-9]{1,2})日?\\s*([0-9]{1,2})[:：]([0-9]{2})(?:[:：]([0-9]{2}))?",
    )
    private val monthDayTimeRegex = Regex(
        "([0-9]{1,2})月([0-9]{1,2})日\\s*([0-9]{1,2})[:：]([0-9]{2})(?:[:：]([0-9]{2}))?",
    )

    private val merchantPatterns = listOf(
        Regex("(?:商户|商家|收款方|对方户名|对方账户|交易对方)[：:]\\s*([^，,。.;；\\n]{2,36})"),
        Regex("在\\s*([^，,。.;；\\n]{2,28})\\s*(?:消费|支付|付款|刷卡)"),
        Regex("向\\s*([^，,。.;；\\n]{2,28})\\s*(?:转账|汇款|支付|付款)"),
    )

    private val genericMerchantTrim = Regex("^(?:网上|快捷|POS|银联|移动)?(?:消费|支付|付款|交易)$")

    fun parse(
        packageName: String,
        title: String,
        body: String,
        postedAtMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): BankNotificationParseResult {
        val normTitle = normalize(title).trim()
        val normBody = normalize(body).trim()
        val combined = listOf(normTitle, normBody).filter(String::isNotEmpty).joinToString("\n")
        if (combined.isBlank()) return BankNotificationParseResult(null, "empty_notification")

        val carrier = BankNotificationApp.byPackage(packageName)
            ?: return BankNotificationParseResult(null, "unsupported_package")

        val noiseHit = hardNoiseKeywords.firstOrNull(combined::contains)
            ?: NotificationDiscountExtractor.promoCouponNoiseReason(combined)
        if (noiseHit != null) {
            return BankNotificationParseResult(null, "noise_keyword:$noiseHit")
        }

        if (carrier.isWalletNotify) {
            return WalletNotificationParser.parse(
                carrier = carrier,
                packageName = packageName,
                normTitle = normTitle,
                normBody = normBody,
                combined = combined,
                postedAtMs = postedAtMs,
                zoneId = zoneId,
            )
        }

        val matchedKnownBank = BankNotificationApp.matchBankInText(combined)
        val matchedSmsSenderBank = if (carrier.isSmsCarrier && matchedKnownBank == null) {
            matchSmsSenderBank(normTitle)
        } else {
            null
        }
        val genericSmsBankName = if (carrier.isSmsCarrier && matchedKnownBank == null && matchedSmsSenderBank == null) {
            BankNotificationApp.extractGenericSmsBankName(combined)
        } else {
            null
        }
        val resolvedBank = when {
            // Explicit issuing bank App carrier takes precedence over counterparty bank names mentioned in body.
            !carrier.isSmsCarrier && carrier != BankNotificationApp.UNIONPAY -> carrier
            carrier == BankNotificationApp.UNIONPAY -> matchedKnownBank ?: carrier
            matchedKnownBank != null -> matchedKnownBank
            matchedSmsSenderBank != null -> matchedSmsSenderBank
            genericSmsBankName != null -> null
            else -> return BankNotificationParseResult(null, "sms_no_bank_signature")
        }

        val bankId = resolvedBank?.id ?: "bank_sms_generic"
        val bankName = resolvedBank?.bankName ?: genericSmsBankName!!
        val bankLabel = resolvedBank?.label ?: genericSmsBankName!!
        val channelKey = resolvedBank?.channelKey ?: "bank_sms"

        // Strip trailing balance / credit-limit clauses BEFORE scanning transaction amounts
        // so "消费16.99元，余额5000.00元" never picks up the balance.
        val strippedForAmount = stripBalanceClauses(combined)
        val explicitActualPaid = NotificationDiscountExtractor.extractExplicitActualPaidCents(strippedForAmount)
        val strippedForFallback = NotificationDiscountExtractor.stripDiscountClauses(strippedForAmount)

        val expenseAmounts = if (explicitActualPaid != null) {
            listOf(explicitActualPaid)
        } else {
            extractAmounts(strippedForFallback, expenseAmountPatterns)
        }
        val incomeAmounts = extractAmounts(strippedForFallback, incomeAmountPatterns)

        val (direction, amountCents) = when {
            expenseAmounts.size == 1 && incomeAmounts.isEmpty() -> Direction.EXPENSE to expenseAmounts.single()
            incomeAmounts.size == 1 && expenseAmounts.isEmpty() -> Direction.INCOME to incomeAmounts.single()
            expenseAmounts.size == 1 && incomeAmounts.size == 1 -> {
                // Disambiguate rare phrasing like "退款入账" vs "消费扣款"
                if (combined.contains("退款") || combined.contains("退货") || combined.contains("入账")) {
                    Direction.INCOME to incomeAmounts.single()
                } else {
                    return BankNotificationParseResult(null, "ambiguous_direction")
                }
            }
            expenseAmounts.size > 1 || incomeAmounts.size > 1 ->
                return BankNotificationParseResult(null, "ambiguous_amounts")
            else -> {
                // Reject notifications without an explicit transaction verb + amount
                val hasVerb = expenseVerbCue.containsMatchIn(strippedForAmount) ||
                    incomeVerbCue.containsMatchIn(strippedForAmount)
                return BankNotificationParseResult(
                    null,
                    if (hasVerb) "no_tx_amount" else "no_tx_verb",
                )
            }
        }

        if (amountCents !in 1L..Money.MAX_CENTS) {
            return BankNotificationParseResult(null, "amount_out_of_range")
        }

        val hint = BankCardHintExtractor.extract(combined, originPackage = packageName)
        val cardTail = hint?.cardTail
        val cardKind = hint?.cardKind ?: BankCardKind.UNKNOWN
        val parsedTime = parseNotificationTimestamp(combined, postedAtMs, zoneId)
        val occurredAtMs = parsedTime ?: postedAtMs
        val merchant = extractMerchant(combined, bankLabel, cardKind, direction)
        val identity = buildEventIdentity(
            packageName = packageName,
            bankId = bankId,
            cardTail = cardTail,
            direction = direction,
            amountCents = amountCents,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            normBody = normBody,
        )

        val discountCents = NotificationDiscountExtractor.extractDiscountCents(
            strippedBalanceText = strippedForAmount,
            direction = direction,
            actualAmountCents = amountCents,
            hadExplicitActualPaid = explicitActualPaid != null,
        )

        val parsed = ParsedBankNotification(
            packageName = packageName,
            bankId = bankId,
            bankName = bankName,
            channelKey = channelKey,
            cardTail = cardTail,
            cardKind = cardKind,
            direction = direction,
            amountCents = amountCents,
            merchant = merchant,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            eventIdentity = identity,
            rawTitle = normTitle,
            rawBody = normBody,
            discountCents = discountCents,
        )
        return BankNotificationParseResult(parsed, "matched_${direction.name.lowercase()}")
    }

    private fun matchSmsSenderBank(title: String): BankNotificationApp? {
        val digits = title.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        return smsBankShortcodeMap.entries.firstOrNull { (code, _) ->
            digits == code || digits.endsWith(code)
        }?.value
    }

    internal fun stripBalanceClauses(text: String): String =
        balanceClauseRegex.replace(text, " ")

    internal fun extractAmounts(text: String, patterns: List<Regex>): List<Long> {
        val found = LinkedHashSet<Long>()
        for (pattern in patterns) {
            pattern.findAll(text).forEach { m ->
                val whole = m.groupValues[1]
                val frac = m.groupValues.getOrNull(2).orEmpty()
                val raw = if (frac.isNotEmpty()) "$whole.$frac" else whole
                Money.parseCents(raw)?.takeIf { it > 0L }?.let(found::add)
            }
        }
        return found.toList()
    }

    internal fun parseNotificationTimestamp(text: String, postedAtMs: Long, zoneId: ZoneId): Long? {
        fullDateTimeRegex.find(text)?.let { m ->
            val g = m.groupValues
            return runCatching {
                LocalDateTime.of(
                    g[1].toInt(),
                    g[2].toInt(),
                    g[3].toInt(),
                    g[4].toInt(),
                    g[5].toInt(),
                    g[6].toIntOrNull() ?: 0,
                ).atZone(zoneId).toInstant().toEpochMilli()
            }.getOrNull()
        }
        monthDayTimeRegex.find(text)?.let { m ->
            val g = m.groupValues
            val postedLocal = Instant.ofEpochMilli(postedAtMs).atZone(zoneId).toLocalDateTime()
            val month = g[1].toIntOrNull() ?: return null
            val day = g[2].toIntOrNull() ?: return null
            val hour = g[3].toIntOrNull() ?: return null
            val minute = g[4].toIntOrNull() ?: return null
            val second = g[5].toIntOrNull() ?: 0
            // Handle Dec 31 -> Jan 1 year rollover cleanly.
            val year = when {
                postedLocal.monthValue == 1 && month == 12 -> postedLocal.year - 1
                postedLocal.monthValue == 12 && month == 1 -> postedLocal.year + 1
                else -> postedLocal.year
            }
            return runCatching {
                LocalDateTime.of(year, month, day, hour, minute, second)
                    .atZone(zoneId).toInstant().toEpochMilli()
            }.getOrNull()
        }
        return null
    }

    private fun extractMerchant(
        text: String,
        bankLabel: String,
        cardKind: BankCardKind,
        direction: Direction,
    ): String {
        for (pattern in merchantPatterns) {
            val candidate = pattern.find(text)?.groupValues?.get(1)?.trim().orEmpty()
            if (candidate.length in 2..40 &&
                !genericMerchantTrim.matches(candidate) &&
                !candidate.contains("您尾号") &&
                !candidate.contains("尾号")
            ) {
                return candidate
            }
        }
        val cardLabel = when (cardKind) {
            BankCardKind.CREDIT -> "信用卡"
            BankCardKind.DEBIT -> "储蓄卡"
            BankCardKind.UNKNOWN -> ""
        }
        val suffix = if (direction == Direction.INCOME) "入账" else "消费"
        return "$bankLabel$cardLabel$suffix"
    }

    internal fun buildEventIdentity(
        packageName: String,
        bankId: String,
        cardTail: String?,
        direction: Direction,
        amountCents: Long,
        occurredAtMs: Long,
        timeExplicit: Boolean,
        normBody: String,
    ): String {
        val timeKey = if (timeExplicit) {
            // Minute precision matches the bank notification timestamp (e.g. 12月17日14:01).
            "t:${occurredAtMs / 60_000L}"
        } else {
            "b:${occurredAtMs / 120_000L}"
        }
        val raw = "bank_notify|$packageName|$bankId|${cardTail.orEmpty()}|${direction.name}|$amountCents|$timeKey|${normBody.take(96)}"
        return "bank_notify:${sha256Hex(raw)}"
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

private val smsBracketHeaderRegex = Regex("【[^】]{1,24}】")

private fun inferBankCategory(merchant: String, rawBody: String, direction: Direction): String {
    val byMerchant = MerchantLexicon.inferCategory(merchant, direction)
    if (byMerchant != "其他") return byMerchant
    val cleanedBody = smsBracketHeaderRegex.replace(
        BankNotificationParser.stripBalanceClauses(rawBody),
        " ",
    )
    return MerchantLexicon.inferCategory(cleanedBody, direction)
}

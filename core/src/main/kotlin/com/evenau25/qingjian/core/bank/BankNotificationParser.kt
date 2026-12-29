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
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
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
    val isRefund: Boolean = false,
    val requireReview: Boolean = false,
) {
    val kind: TransactionKind
        get() = when {
            isRefund -> TransactionKind.REFUND
            direction == Direction.INCOME -> TransactionKind.INCOME
            else -> TransactionKind.EXPENSE
        }

    fun toCapture(receivedAtMs: Long): Capture = Capture(
        source = Source.NOTIFICATION,
        origin = "$ORIGIN_PREFIX$packageName",
        text = buildString {
            if (rawTitle.isNotBlank()) append(rawTitle).append('\n')
            append(rawBody)
        },
        receivedAt = receivedAtMs,
    )

    fun toParsedBill(): ParsedBill {
        val effectiveDirection = if (isRefund) Direction.EXPENSE else direction
        return ParsedBill(
            amountCents = amountCents,
            direction = effectiveDirection,
            merchant = merchant,
            category = inferBankCategory(merchant, rawBody, effectiveDirection),
            occurredAt = occurredAtMs,
            transactionId = null,
            reliable = !isRefund && !requireReview,
            reason = if (isRefund) "已解析银行退款通知" else "已解析银行动账通知",
            timeExplicit = timeExplicit,
            refund = if (isRefund) {
                RefundInfo(
                    provider = bankId,
                    originalAmountCents = amountCents,
                    refundedCents = amountCents,
                    mode = "single",
                    refundId = eventIdentity,
                )
            } else {
                null
            },
            discountCents = if (!isRefund && direction == Direction.EXPENSE) discountCents.coerceAtLeast(0L) else 0L,
        )
    }

    fun disambiguateFoldedOccurrence(occ: Int): ParsedBankNotification =
        if (occ <= 1) this else copy(eventIdentity = BankNotificationParser.disambiguateFoldedEventIdentity(eventIdentity, occ))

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
    private const val CARD_TAIL_RIGHT_BOUNDARY =
        "(?![0-9%年月日时時分秒:：元块]|[./-][0-9]|,[0-9]{3}|\\s*(?:年|元|块|人民币|RMB|CNY))"

    private val explicitCardTailPatterns = listOf(
        Regex("尾号(?:为|是)?\\s*([0-9]{4})$CARD_TAIL_RIGHT_BOUNDARY"),
        Regex("(?:信用卡|储蓄卡|借记卡|贷记卡|银行卡|白金卡|卡号?|账户|账号)[\\s(（【*]*([0-9]{4})$CARD_TAIL_RIGHT_BOUNDARY"),
        Regex("[*＊]{2,}\\s*([0-9]{4})$CARD_TAIL_RIGHT_BOUNDARY"),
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
        val relevantText = if (originCarrier != null && !originCarrier.isWalletNotify && !originCarrier.isEcommerceNotify) {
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

        val originApp = originCarrier?.takeUnless { it.isSmsCarrier || it.isWalletNotify || it.isEcommerceNotify }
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
    /**
     * Right-hand numeric/date/time boundary preventing date/time tokens (e.g. `04月`, `12:00`,
     * `2026-04-01`, `100%`, or partial thousands `1,234`) from being misread as money amounts.
     */
    internal const val AMOUNT_RIGHT_BOUNDARY = "(?![0-9.%年月日时時分秒:/]|-[0-9]|,[0-9]{3}|\\s*[年月日时時分秒])"
    internal const val AMOUNT_NUMBER_BODY = "([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,9})(?:\\.([0-9]{1,2}))?$AMOUNT_RIGHT_BOUNDARY"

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

        val noiseHit = BankNotificationPatterns.hardNoiseKeywords.firstOrNull(combined::contains)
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
        if (carrier.isEcommerceNotify) {
            return EcommerceRefundNotificationParser.parse(
                carrier = carrier, packageName = packageName, normTitle = normTitle,
                normBody = normBody, combined = combined, postedAtMs = postedAtMs, zoneId = zoneId,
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
        val bankName = resolvedBank?.bankName ?: genericSmsBankName
            ?: return BankNotificationParseResult(null, "sms_no_bank_signature")
        val bankLabel = resolvedBank?.label ?: bankName
        val channelKey = resolvedBank?.channelKey ?: "bank_sms"

        // Strip trailing balance / credit-limit clauses BEFORE scanning transaction amounts
        // so "消费16.99元，余额5000.00元" never picks up the balance.
        val strippedForAmount = stripBalanceClauses(combined)
        val explicitActualPaid = NotificationDiscountExtractor.extractExplicitActualPaidCents(strippedForAmount)
        val strippedForFallback = NotificationDiscountExtractor.stripDiscountClauses(strippedForAmount)

        val refundAmounts = extractAmounts(strippedForFallback, BankNotificationPatterns.refundAmountPatterns)
        val expenseAmounts = if (explicitActualPaid != null) {
            listOf(explicitActualPaid)
        } else {
            extractAmounts(strippedForFallback, BankNotificationPatterns.expenseAmountPatterns)
        }
        val incomeAmounts = extractAmounts(strippedForFallback, BankNotificationPatterns.incomeAmountPatterns)
        val hasRefundCue = refundAmounts.isNotEmpty() ||
            BankNotificationPatterns.refundCueRegex.containsMatchIn(strippedForFallback)

        val (direction, amountCents, isRefund) = if (hasRefundCue) {
            val refundCents = when {
                refundAmounts.size == 1 && (incomeAmounts.isEmpty() || incomeAmounts == refundAmounts) ->
                    refundAmounts.single()
                refundAmounts.isEmpty() && incomeAmounts.size == 1 && expenseAmounts.isEmpty() ->
                    incomeAmounts.single()
                refundAmounts.size > 1 || incomeAmounts.size > 1 ->
                    return BankNotificationParseResult(null, "ambiguous_amounts")
                else ->
                    return BankNotificationParseResult(null, "no_tx_amount")
            }
            Triple(Direction.EXPENSE, refundCents, true)
        } else {
            when {
                expenseAmounts.size == 1 && incomeAmounts.isEmpty() ->
                    Triple(Direction.EXPENSE, expenseAmounts.single(), false)
                incomeAmounts.size == 1 && expenseAmounts.isEmpty() ->
                    Triple(Direction.INCOME, incomeAmounts.single(), false)
                expenseAmounts.size == 1 && incomeAmounts.size == 1 -> {
                    if (combined.contains("入账")) {
                        Triple(Direction.INCOME, incomeAmounts.single(), false)
                    } else {
                        return BankNotificationParseResult(null, "ambiguous_direction")
                    }
                }
                expenseAmounts.size > 1 || incomeAmounts.size > 1 ->
                    return BankNotificationParseResult(null, "ambiguous_amounts")
                else -> {
                    // Reject notifications without an explicit transaction verb + amount
                    val hasVerb = BankNotificationPatterns.expenseVerbCue.containsMatchIn(strippedForAmount) ||
                        BankNotificationPatterns.incomeVerbCue.containsMatchIn(strippedForAmount)
                    return BankNotificationParseResult(
                        null,
                        if (hasVerb) "no_tx_amount" else "no_tx_verb",
                    )
                }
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
        val merchant = extractMerchant(combined, bankLabel, cardKind, direction, isRefund)
        val identity = buildEventIdentity(
            packageName = packageName,
            bankId = bankId,
            cardTail = cardTail,
            direction = direction,
            amountCents = amountCents,
            occurredAtMs = occurredAtMs,
            timeExplicit = parsedTime != null,
            normBody = normBody,
            isRefund = isRefund,
        )

        val discountCents = if (isRefund) {
            0L
        } else {
            NotificationDiscountExtractor.extractDiscountCents(
                strippedBalanceText = strippedForAmount,
                direction = direction,
                actualAmountCents = amountCents,
                hadExplicitActualPaid = explicitActualPaid != null,
            )
        }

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
            isRefund = isRefund,
        )
        val outcomeReason = if (isRefund) "matched_refund" else "matched_${direction.name.lowercase()}"
        return BankNotificationParseResult(parsed, outcomeReason)
    }

    private fun matchSmsSenderBank(title: String): BankNotificationApp? {
        val digits = title.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        return BankNotificationPatterns.smsBankShortcodeMap.entries.firstOrNull { (code, _) ->
            digits == code || digits.endsWith(code)
        }?.value
    }

    internal fun stripBalanceClauses(text: String): String =
        BankNotificationPatterns.balanceClauseRegex.replace(text, " ")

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
        BankNotificationPatterns.fullDateTimeRegex.find(text)?.let { m ->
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
        BankNotificationPatterns.monthDayTimeRegex.find(text)?.let { m ->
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
        isRefund: Boolean,
    ): String {
        for (pattern in BankNotificationPatterns.merchantPatterns) {
            val candidate = pattern.find(text)?.groupValues?.get(1)?.trim().orEmpty()
            if (candidate.length in 2..40 &&
                !BankNotificationPatterns.genericMerchantTrim.matches(candidate) &&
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
        val suffix = when {
            isRefund -> "退款"
            direction == Direction.INCOME && cardKind == BankCardKind.CREDIT && text.contains("还款") -> "还款"
            direction == Direction.INCOME -> "入账"
            else -> "消费"
        }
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
        isRefund: Boolean = false,
    ): String {
        val timeKey = BankNotificationPatterns.formatEventTimeKey(occurredAtMs, timeExplicit, normBody)
        val kindTag = if (isRefund) "REFUND" else direction.name
        val raw = "bank_notify|$packageName|$bankId|${cardTail.orEmpty()}|$kindTag|$amountCents|$timeKey|${normBody.take(96)}"
        return "bank_notify:${sha256Hex(raw)}"
    }

    internal fun disambiguateFoldedEventIdentity(base: String, occ: Int): String =
        if (occ <= 1) base else "bank_notify:${sha256Hex("$base|folded_occ=$occ")}"

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

private fun inferBankCategory(merchant: String, rawBody: String, direction: Direction): String {
    val byMerchant = MerchantLexicon.inferCategory(merchant, direction)
    if (byMerchant != "其他") return byMerchant
    val cleanedBody = BankNotificationPatterns.smsBracketHeaderRegex.replace(
        BankNotificationParser.stripBalanceClauses(rawBody),
        " ",
    )
    return MerchantLexicon.inferCategory(cleanedBody, direction)
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

const val PRIVACY_MASK_TEXT: String = "****"

private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
private val DATE_ONLY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
private val SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日", Locale.ROOT)
private val BIGINT_MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE)
private val BIGINT_MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE)

fun formatDisplayMoney(
    cents: Long,
    privacyMask: Boolean,
    includeSymbol: Boolean = true,
): String = if (privacyMask) PRIVACY_MASK_TEXT else BookkeepingMath.formatCents(cents, includeSymbol)

fun formatSignedDisplayMoney(
    cents: Long,
    privacyMask: Boolean,
    includeSymbol: Boolean = true,
): String = if (privacyMask) PRIVACY_MASK_TEXT else BookkeepingMath.formatSignedCents(cents, includeSymbol)

/** Compact single-line calendar figure (`-48`, `+200`, `-1.2k` for >= 1,000 yuan, `-1.5w` for >= 10,000). */
fun formatCompactCalendarAmount(cents: Long, isIncome: Boolean, privacyMask: Boolean): String {
    if (cents <= 0L) return ""
    if (privacyMask) return if (isIncome) "+**" else "-**"
    val prefix = if (isIncome) "+" else "-"
    val yuan = BigDecimal.valueOf(cents, 2)
    val body = when {
        cents >= 100_000_000L -> yuan.divide(BigDecimal(10_000), 1, RoundingMode.DOWN)
            .stripTrailingZeros().toPlainString() + "w"
        cents >= 1_000_000L -> yuan.divide(BigDecimal(1_000), 1, RoundingMode.DOWN)
            .stripTrailingZeros().toPlainString() + "k"
        cents % 100L == 0L -> (cents / 100L).toString()
        cents >= 10_000L -> yuan.setScale(0, RoundingMode.HALF_UP).toPlainString()
        else -> yuan.stripTrailingZeros().toPlainString()
    }
    return prefix + body
}

fun formatMonthLabel(month: YearMonth): String = "${month.year}年${month.monthValue}月"

fun formatDayHeader(date: LocalDate, today: LocalDate): String {
    val base = "${date.monthValue}月${date.dayOfMonth}日 ${weekdayShortLabel(date.dayOfWeek)}"
    return when (date) {
        today -> "$base · 今天"
        today.minusDays(1) -> "$base · 昨天"
        else -> base
    }
}

fun formatFullTimestamp(tx: Transaction, zoneId: ZoneId): String {
    val zdt = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId)
    return if (tx.timeExplicit) zdt.format(DATE_TIME_FORMATTER) else zdt.format(DATE_ONLY_FORMATTER)
}

fun formatTimeOnly(tx: Transaction, zoneId: ZoneId): String {
    val zdt = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId)
    return if (tx.timeExplicit) zdt.format(TIME_FORMATTER) else zdt.format(SHORT_DATE_FORMATTER)
}

fun formatPeriodLabel(periodType: StatsPeriodType, anchorDate: LocalDate, weekStartsOn: DayOfWeek): String =
    when (periodType) {
        StatsPeriodType.WEEK -> {
            val start = anchorDate.with(TemporalAdjusters.previousOrSame(weekStartsOn))
            val end = start.plusDays(6)
            "${start.monthValue}月${start.dayOfMonth}日 - ${end.monthValue}月${end.dayOfMonth}日"
        }
        StatsPeriodType.MONTH -> "${anchorDate.year}年${anchorDate.monthValue}月"
        StatsPeriodType.YEAR -> "${anchorDate.year}年"
    }

fun weekdayShortLabel(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
    DayOfWeek.MONDAY -> "周一"
    DayOfWeek.TUESDAY -> "周二"
    DayOfWeek.WEDNESDAY -> "周三"
    DayOfWeek.THURSDAY -> "周四"
    DayOfWeek.FRIDAY -> "周五"
    DayOfWeek.SATURDAY -> "周六"
    DayOfWeek.SUNDAY -> "周日"
}

fun weekdaySingleChar(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
    DayOfWeek.MONDAY -> "一"
    DayOfWeek.TUESDAY -> "二"
    DayOfWeek.WEDNESDAY -> "三"
    DayOfWeek.THURSDAY -> "四"
    DayOfWeek.FRIDAY -> "五"
    DayOfWeek.SATURDAY -> "六"
    DayOfWeek.SUNDAY -> "日"
}

fun transactionKindLabel(kind: TransactionKind): String = when (kind) {
    TransactionKind.EXPENSE -> "支出"
    TransactionKind.INCOME -> "收入"
    TransactionKind.TRANSFER -> "转账"
    TransactionKind.REFUND -> "退款"
}

fun sourceBadgeLabel(source: TransactionSource): String? = when (source) {
    TransactionSource.OCR,
    TransactionSource.IMAGE,
    TransactionSource.SMS,
    TransactionSource.NOTIFICATION,
    -> "自动"
    TransactionSource.RECURRING -> "周期"
    TransactionSource.IMPORT -> "导入"
    TransactionSource.MANUAL -> null
}

fun channelDisplayLabel(channel: String): String = when (channel.lowercase(Locale.ROOT)) {
    "wechat" -> "微信"
    "alipay" -> "支付宝"
    "abc", "abc_bank" -> "农行"
    "default" -> "默认"
    else -> channel
}

fun accountKindGroupKey(account: Account): String {
    if (account.accountType == AccountType.LIABILITY || account.kind.contains("credit")) return "liability"
    return when {
        account.kind in setOf("wechat", "alipay", "ewallet") -> "mobile"
        account.kind.startsWith("bank") -> "bank"
        account.kind == "cash" -> "cash"
        else -> "other"
    }
}

fun accountGroupLabel(groupKey: String): String = when (groupKey) {
    "mobile" -> "移动支付"
    "bank" -> "银行储蓄"
    "cash" -> "现金"
    "liability" -> "信用负债"
    else -> "理财与其他"
}

fun accountKindOptions(type: AccountType): List<Pair<String, String>> = when (type) {
    AccountType.ASSET -> listOf(
        "wechat" to "微信",
        "alipay" to "支付宝",
        "ewallet" to "电子钱包",
        "bank" to "银行储蓄",
        "bank_abc" to "农业银行",
        "cash" to "现金",
        "invest" to "理财账户",
        "custom" to "其他资产",
    )
    AccountType.LIABILITY -> listOf(
        "credit_card" to "信用卡",
        "credit_huabei" to "信用消费",
        "custom" to "其他负债",
    )
}

fun resolveStatsWindow(
    periodType: StatsPeriodType,
    anchorDate: LocalDate,
    zoneId: ZoneId,
    weekStartsOn: DayOfWeek,
): Pair<Long, Long> {
    val (start, endExclusive) = when (periodType) {
        StatsPeriodType.WEEK -> {
            val s = anchorDate.with(TemporalAdjusters.previousOrSame(weekStartsOn))
            s to s.plusDays(7)
        }
        StatsPeriodType.MONTH -> {
            val ym = YearMonth.from(anchorDate)
            ym.atDay(1) to ym.plusMonths(1).atDay(1)
        }
        StatsPeriodType.YEAR -> LocalDate.of(anchorDate.year, 1, 1) to LocalDate.of(anchorDate.year + 1, 1, 1)
    }
    return start.atStartOfDay(zoneId).toInstant().toEpochMilli() to
        endExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli()
}

fun computeHomeSummary(
    monthTransactions: List<Transaction>,
    budgets: List<Budget>,
    selectedMonth: YearMonth,
): HomeSummary {
    var grossExp = BigInteger.ZERO
    var refunded = BigInteger.ZERO
    var income = BigInteger.ZERO
    for (tx in monthTransactions) {
        if (tx.reviewState != TransactionReviewState.POSTED) continue
        val amt = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
        when (tx.type) {
            TransactionKind.EXPENSE -> grossExp = grossExp.add(amt)
            TransactionKind.REFUND -> refunded = refunded.add(amt)
            TransactionKind.INCOME -> income = income.add(amt)
            TransactionKind.TRANSFER -> Unit
        }
    }
    val netExp = grossExp.subtract(refunded).max(BigInteger.ZERO)
    val netExpLong = netExp.clampLong()
    val targetYm = selectedMonth.year * 100 + selectedMonth.monthValue
    val totalBudget = budgets.firstOrNull {
        it.categoryId == null && it.periodType == BudgetPeriodType.MONTHLY && it.yearMonth == targetYm
    } ?: budgets.firstOrNull {
        it.categoryId == null && it.periodType == BudgetPeriodType.MONTHLY && it.yearMonth == 0
    }
    val evaluated = totalBudget?.let {
        ComputeStatsUseCase.evaluateBudget(it, netExpLong, "总预算")
    }
    return HomeSummary(
        grossExpenseCents = grossExp.clampLong(),
        refundedCents = refunded.clampLong(),
        netExpenseCents = netExpLong,
        totalIncomeCents = income.clampLong(),
        netBalanceCents = income.subtract(netExp).clampLong(),
        overallBudget = evaluated,
    )
}

fun computeNetWorthSummary(activeAccounts: List<Account>): NetWorthSummary {
    var assets = BigInteger.ZERO
    var liabilities = BigInteger.ZERO
    for (account in activeAccounts) {
        if (account.isArchived || !account.includeInNetWorth) continue
        val bal = BigInteger.valueOf(account.balanceCents)
        when (account.accountType) {
            AccountType.ASSET -> assets = assets.add(bal)
            AccountType.LIABILITY -> liabilities = liabilities.add(bal)
        }
    }
    return NetWorthSummary(
        netWorthCents = assets.subtract(liabilities).clampLong(),
        totalAssetsCents = assets.clampLong(),
        totalLiabilitiesCents = liabilities.clampLong(),
    )
}

fun groupAccountsForDisplay(activeAccounts: List<Account>): List<AccountGroup> {
    val order = listOf("mobile", "bank", "cash", "liability", "other")
    val byKey = activeAccounts
        .filterNot { it.isArchived }
        .groupBy(::accountKindGroupKey)
    return order.mapNotNull { key ->
        val list = byKey[key].orEmpty()
        if (list.isEmpty()) return@mapNotNull null
        var sum = BigInteger.ZERO
        for (acc in list) {
            sum = sum.add(BigInteger.valueOf(acc.balanceCents))
        }
        AccountGroup(
            key = key,
            label = accountGroupLabel(key),
            accounts = list.sortedWith(compareBy<Account> { it.sortOrder }.thenBy { it.id }),
            subtotalCents = sum.clampLong(),
        )
    }
}

fun filterTransactions(
    transactions: List<Transaction>,
    filter: TransactionFilter,
    categoriesById: Map<Long, Category>,
    accountsById: Map<Long, Account>,
): List<Transaction> {
    if (!filter.isActive) return transactions
    val needle = filter.searchQuery.trim().lowercase(Locale.ROOT)
    val amountNeedle = filter.searchQuery.trim().removePrefix("¥").removePrefix("￥")
    return transactions.filter { tx ->
        if (filter.kind != null && tx.type != filter.kind) return@filter false
        if (filter.accountId != null && tx.accountId != filter.accountId && tx.toAccountId != filter.accountId) {
            return@filter false
        }
        if (filter.categoryId != null && tx.categoryId != filter.categoryId) return@filter false
        if (filter.minCents != null && tx.amountCents < filter.minCents) return@filter false
        if (filter.maxCents != null && tx.amountCents > filter.maxCents) return@filter false
        if (needle.isEmpty()) return@filter true
        val catName = tx.categoryId?.let { categoriesById[it]?.name }.orEmpty().lowercase(Locale.ROOT)
        val accName = tx.accountId?.let { accountsById[it]?.name }.orEmpty().lowercase(Locale.ROOT)
        val toAccName = tx.toAccountId?.let { accountsById[it]?.name }.orEmpty().lowercase(Locale.ROOT)
        val amountText = BookkeepingMath.formatCents(tx.amountCents)
        tx.merchant.lowercase(Locale.ROOT).contains(needle) ||
            tx.note.lowercase(Locale.ROOT).contains(needle) ||
            catName.contains(needle) ||
            accName.contains(needle) ||
            toAccName.contains(needle) ||
            (amountNeedle.isNotEmpty() && amountText.contains(amountNeedle))
    }
}

fun groupTransactionsByDay(transactions: List<Transaction>, zoneId: ZoneId): List<DayGroup> {
    if (transactions.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<LocalDate, MutableList<Transaction>>()
    for (tx in transactions) {
        val date = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId).toLocalDate()
        grouped.getOrPut(date) { ArrayList() }.add(tx)
    }
    return grouped.entries
        .sortedByDescending { it.key }
        .map { (date, list) ->
            val totals = computeDayTotals(list)
            DayGroup(
                date = date,
                transactions = list,
                netExpenseCents = totals.netExpenseCents,
                totalIncomeCents = totals.totalIncomeCents,
            )
        }
}

fun computeCalendarDayTotals(
    transactions: List<Transaction>,
    zoneId: ZoneId,
): Map<LocalDate, DayTotals> {
    if (transactions.isEmpty()) return emptyMap()
    val byDate = HashMap<LocalDate, MutableList<Transaction>>()
    for (tx in transactions) {
        val date = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId).toLocalDate()
        byDate.getOrPut(date) { ArrayList() }.add(tx)
    }
    return byDate.mapValues { (_, list) -> computeDayTotals(list) }
}

private fun computeDayTotals(transactions: List<Transaction>): DayTotals {
    var grossExp = BigInteger.ZERO
    var refunded = BigInteger.ZERO
    var income = BigInteger.ZERO
    for (tx in transactions) {
        if (tx.reviewState != TransactionReviewState.POSTED) continue
        val amt = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
        when (tx.type) {
            TransactionKind.EXPENSE -> grossExp = grossExp.add(amt)
            TransactionKind.REFUND -> refunded = refunded.add(amt)
            TransactionKind.INCOME -> income = income.add(amt)
            TransactionKind.TRANSFER -> Unit
        }
    }
    return DayTotals(
        netExpenseCents = grossExp.subtract(refunded).max(BigInteger.ZERO).clampLong(),
        totalIncomeCents = income.clampLong(),
        count = transactions.size,
    )
}

fun computeRefundedMap(allTransactions: List<Transaction>): Map<Long, Long> {
    val result = HashMap<Long, Long>()
    for (tx in allTransactions) {
        val origId = tx.refundOfId ?: continue
        if (tx.type != TransactionKind.REFUND) continue
        result[origId] = (result[origId] ?: 0L) + tx.amountCents.coerceAtLeast(0L)
    }
    return result
}

fun parseSignedCentsInput(raw: String): Long? {
    val trimmed = raw.trim().replace("￥", "¥")
    if (trimmed.isEmpty()) return null
    val negative = trimmed.startsWith("-")
    val unsigned = if (negative || trimmed.startsWith("+")) trimmed.substring(1) else trimmed
    val cents = BookkeepingMath.parseCents(unsigned) ?: return null
    return if (negative) -cents else cents
}

private fun BigInteger.clampLong(): Long = this.max(BIGINT_MIN_LONG).min(BIGINT_MAX_LONG).toLong()

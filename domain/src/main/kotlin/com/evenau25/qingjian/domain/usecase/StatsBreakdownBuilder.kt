/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.CategoryStatItem
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TrendPoint
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Internal pure aggregation helper for [ComputeStatsUseCase]:
 * - Non-distorting expense, net-refund, and income category breakdowns
 *   (deleted/unknown category -> `"未分类"`; negative net-refund categories are reported separately
 *   and NEVER deducted from unrelated positive categories).
 * - Period trend bucket aggregation (`WEEK` daily, `MONTH` daily, `YEAR` monthly).
 */
internal data class ExpenseCategoryBreakdownResult(
    val positiveCategories: List<CategoryStatItem>,
    val netRefundCategories: List<CategoryStatItem>,
    val positiveTotalCents: Long,
)

internal object StatsBreakdownBuilder {
    private data class MutableCategoryAmount(
        val categoryId: Long?,
        val amount: BigInteger,
        val txCount: Int,
        val refundCount: Int,
    )

    private data class BucketSpec(
        val label: String,
        val startDay: LocalDate,
        val endDay: LocalDate,
    )

    fun buildExpenseCategoryBreakdown(
        transactions: List<Transaction>,
        categoriesById: Map<Long, Category>,
    ): ExpenseCategoryBreakdownResult {
        val grossByKey = LinkedHashMap<Long?, BigInteger>()
        val refundByKey = LinkedHashMap<Long?, BigInteger>()
        val countByKey = LinkedHashMap<Long?, Int>()
        val refundCountByKey = LinkedHashMap<Long?, Int>()

        for (tx in transactions) {
            if (tx.type != TransactionKind.EXPENSE && tx.type != TransactionKind.REFUND) continue
            val key = tx.categoryId?.takeIf { it in categoriesById }
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            if (tx.type == TransactionKind.EXPENSE) {
                grossByKey[key] = grossByKey.getOrDefault(key, BigInteger.ZERO).add(amount)
                countByKey[key] = countByKey.getOrDefault(key, 0) + 1
            } else {
                refundByKey[key] = refundByKey.getOrDefault(key, BigInteger.ZERO).add(amount)
                refundCountByKey[key] = refundCountByKey.getOrDefault(key, 0) + 1
            }
        }

        val allKeys = (grossByKey.keys + refundByKey.keys).toSet()
        val positiveEntries = mutableListOf<MutableCategoryAmount>()
        val netRefundEntries = mutableListOf<MutableCategoryAmount>()
        var positiveSum = BigInteger.ZERO
        for (key in allKeys) {
            val rawNet = grossByKey.getOrDefault(key, BigInteger.ZERO)
                .subtract(refundByKey.getOrDefault(key, BigInteger.ZERO))
            val expCount = countByKey.getOrDefault(key, 0)
            val refCount = refundCountByKey.getOrDefault(key, 0)
            when {
                rawNet > BigInteger.ZERO -> {
                    positiveEntries += MutableCategoryAmount(
                        categoryId = key,
                        amount = rawNet,
                        txCount = expCount,
                        refundCount = refCount,
                    )
                    positiveSum = positiveSum.add(rawNet)
                }
                rawNet < BigInteger.ZERO -> {
                    netRefundEntries += MutableCategoryAmount(
                        categoryId = key,
                        amount = rawNet,
                        txCount = expCount,
                        refundCount = refCount,
                    )
                }
            }
        }

        val positiveCategories = positiveEntries
            .asSequence()
            .sortedWith(
                compareByDescending<MutableCategoryAmount> { it.amount }
                    .thenBy { it.categoryId ?: Long.MAX_VALUE },
            )
            .map { entry ->
                val cents = clampBigIntToLong(entry.amount)
                val category = entry.categoryId?.let(categoriesById::get)
                CategoryStatItem(
                    categoryId = category?.id,
                    categoryName = category?.name ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME,
                    iconKey = category?.iconKey ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_ICON,
                    colorHex = category?.colorHex ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_COLOR,
                    amountCents = cents,
                    ratio = safeRatio(entry.amount, positiveSum),
                    transactionCount = entry.txCount,
                    refundCount = entry.refundCount,
                )
            }
            .toList()

        val netRefundCategories = netRefundEntries
            .asSequence()
            .sortedWith(
                compareBy<MutableCategoryAmount> { it.amount }
                    .thenBy { it.categoryId ?: Long.MAX_VALUE },
            )
            .map { entry ->
                val cents = clampBigIntToLong(entry.amount)
                val category = entry.categoryId?.let(categoriesById::get)
                CategoryStatItem(
                    categoryId = category?.id,
                    categoryName = category?.name ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME,
                    iconKey = category?.iconKey ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_ICON,
                    colorHex = category?.colorHex ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_COLOR,
                    amountCents = cents,
                    ratio = 0.0,
                    transactionCount = entry.txCount,
                    refundCount = entry.refundCount,
                )
            }
            .toList()

        return ExpenseCategoryBreakdownResult(
            positiveCategories = positiveCategories,
            netRefundCategories = netRefundCategories,
            positiveTotalCents = clampBigIntToLong(positiveSum),
        )
    }

    fun buildIncomeCategoryBreakdown(
        transactions: List<Transaction>,
        categoriesById: Map<Long, Category>,
        totalIncomeCents: Long,
    ): List<CategoryStatItem> {
        if (totalIncomeCents <= 0L) return emptyList()
        val sumByKey = LinkedHashMap<Long?, BigInteger>()
        val countByKey = LinkedHashMap<Long?, Int>()
        var incomeSum = BigInteger.ZERO
        for (tx in transactions) {
            if (tx.type != TransactionKind.INCOME) continue
            val key = tx.categoryId?.takeIf { it in categoriesById }
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            sumByKey[key] = sumByKey.getOrDefault(key, BigInteger.ZERO).add(amount)
            countByKey[key] = countByKey.getOrDefault(key, 0) + 1
            incomeSum = incomeSum.add(amount)
        }
        return sumByKey.entries
            .asSequence()
            .filter { it.value > BigInteger.ZERO }
            .sortedWith(
                compareByDescending<Map.Entry<Long?, BigInteger>> { it.value }
                    .thenBy { it.key ?: Long.MAX_VALUE },
            )
            .map { (key, amount) ->
                val cents = clampBigIntToLong(amount)
                val category = key?.let(categoriesById::get)
                CategoryStatItem(
                    categoryId = category?.id,
                    categoryName = category?.name ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME,
                    iconKey = category?.iconKey ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_ICON,
                    colorHex = category?.colorHex ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_COLOR,
                    amountCents = cents,
                    ratio = safeRatio(amount, incomeSum),
                    transactionCount = countByKey.getOrDefault(key, 0),
                )
            }
            .toList()
    }

    fun buildTrendPoints(
        periodType: StatsPeriodType,
        startDate: LocalDate,
        transactions: List<Transaction>,
        zoneId: ZoneId,
    ): List<TrendPoint> {
        val buckets = when (periodType) {
            StatsPeriodType.WEEK -> (0L..6L).map { offset ->
                val d = startDate.plusDays(offset)
                BucketSpec(label = "${d.monthValue}/${d.dayOfMonth}", startDay = d, endDay = d)
            }
            StatsPeriodType.MONTH -> {
                val ym = YearMonth.from(startDate)
                (1..ym.lengthOfMonth()).map { day ->
                    val d = ym.atDay(day)
                    BucketSpec(label = "${day}日", startDay = d, endDay = d)
                }
            }
            StatsPeriodType.YEAR -> (1..12).map { month ->
                val ym = YearMonth.of(startDate.year, month)
                BucketSpec(label = "${month}月", startDay = ym.atDay(1), endDay = ym.atEndOfMonth())
            }
        }

        val grossByIdx = Array(buckets.size) { BigInteger.ZERO }
        val refundByIdx = Array(buckets.size) { BigInteger.ZERO }
        val incomeByIdx = Array(buckets.size) { BigInteger.ZERO }

        for (tx in transactions) {
            val date = Instant.ofEpochMilli(tx.occurredAtMs).atZone(zoneId).toLocalDate()
            val idx = when (periodType) {
                StatsPeriodType.WEEK -> (date.toEpochDay() - startDate.toEpochDay()).toInt()
                StatsPeriodType.MONTH -> date.dayOfMonth - 1
                StatsPeriodType.YEAR -> date.monthValue - 1
            }
            if (idx !in buckets.indices) continue
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            when (tx.type) {
                TransactionKind.EXPENSE -> grossByIdx[idx] = grossByIdx[idx].add(amount)
                TransactionKind.REFUND -> refundByIdx[idx] = refundByIdx[idx].add(amount)
                TransactionKind.INCOME -> incomeByIdx[idx] = incomeByIdx[idx].add(amount)
                TransactionKind.TRANSFER -> Unit
            }
        }

        return buckets.mapIndexed { idx, spec ->
            val netExp = clampBigIntToLong(grossByIdx[idx].subtract(refundByIdx[idx]).max(BigInteger.ZERO))
            val inc = clampBigIntToLong(incomeByIdx[idx])
            TrendPoint(
                label = spec.label,
                startEpochDay = spec.startDay.toEpochDay(),
                endEpochDay = spec.endDay.toEpochDay(),
                expenseCents = netExp,
                incomeCents = inc,
                netCents = clampBigIntToLong(BigInteger.valueOf(inc).subtract(BigInteger.valueOf(netExp))),
            )
        }
    }

    fun clampBigIntToLong(value: BigInteger): Long = value
        .max(BigInteger.valueOf(Long.MIN_VALUE))
        .min(BigInteger.valueOf(Long.MAX_VALUE))
        .longValueExact()

    private fun safeRatio(part: BigInteger, total: BigInteger): Double {
        if (total <= BigInteger.ZERO || part <= BigInteger.ZERO) return 0.0
        return BigDecimal(part)
            .divide(BigDecimal(total), 6, RoundingMode.HALF_UP)
            .toDouble()
            .coerceIn(0.0, 1.0)
    }
}

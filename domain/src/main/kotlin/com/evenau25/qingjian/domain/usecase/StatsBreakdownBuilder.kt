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
 * - Cent-conserving expense & income category breakdowns (deleted/unknown category -> `"未分类"`).
 * - Period trend bucket aggregation (`WEEK` daily, `MONTH` daily, `YEAR` monthly).
 */
internal object StatsBreakdownBuilder {
    private data class MutableCategoryAmount(
        val categoryId: Long?,
        var amount: BigInteger,
        val txCount: Int,
    )

    private data class BucketSpec(
        val label: String,
        val startDay: LocalDate,
        val endDay: LocalDate,
    )

    fun buildExpenseCategoryBreakdown(
        transactions: List<Transaction>,
        categoriesById: Map<Long, Category>,
        netExpenseCents: Long,
    ): List<CategoryStatItem> {
        if (netExpenseCents <= 0L) return emptyList()

        val grossByKey = LinkedHashMap<Long?, BigInteger>()
        val refundByKey = LinkedHashMap<Long?, BigInteger>()
        val countByKey = LinkedHashMap<Long?, Int>()

        for (tx in transactions) {
            if (tx.type != TransactionKind.EXPENSE && tx.type != TransactionKind.REFUND) continue
            val key = tx.categoryId?.takeIf { it in categoriesById }
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            if (tx.type == TransactionKind.EXPENSE) {
                grossByKey[key] = grossByKey.getOrDefault(key, BigInteger.ZERO).add(amount)
                countByKey[key] = countByKey.getOrDefault(key, 0) + 1
            } else {
                refundByKey[key] = refundByKey.getOrDefault(key, BigInteger.ZERO).add(amount)
            }
        }

        val allKeys = (grossByKey.keys + refundByKey.keys).toSet()
        val positiveEntries = mutableListOf<MutableCategoryAmount>()
        var positiveSum = BigInteger.ZERO
        for (key in allKeys) {
            val rawNet = grossByKey.getOrDefault(key, BigInteger.ZERO)
                .subtract(refundByKey.getOrDefault(key, BigInteger.ZERO))
            if (rawNet > BigInteger.ZERO) {
                positiveEntries += MutableCategoryAmount(
                    categoryId = key,
                    amount = rawNet,
                    txCount = countByKey.getOrDefault(key, 0),
                )
                positiveSum = positiveSum.add(rawNet)
            }
        }

        // Preserve exact cent conservation even if a cross-period refund exceeds a single category's gross spend.
        val target = BigInteger.valueOf(netExpenseCents)
        var excess = positiveSum.subtract(target)
        if (excess > BigInteger.ZERO) {
            positiveEntries.sortByDescending { it.amount }
            for (entry in positiveEntries) {
                if (excess <= BigInteger.ZERO) break
                val deduction = entry.amount.min(excess)
                entry.amount = entry.amount.subtract(deduction)
                excess = excess.subtract(deduction)
            }
        }

        return positiveEntries
            .asSequence()
            .filter { it.amount > BigInteger.ZERO }
            .sortedByDescending { it.amount }
            .map { entry ->
                val cents = clampBigIntToLong(entry.amount)
                val category = entry.categoryId?.let(categoriesById::get)
                CategoryStatItem(
                    categoryId = category?.id,
                    categoryName = category?.name ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME,
                    iconKey = category?.iconKey ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_ICON,
                    colorHex = category?.colorHex ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_COLOR,
                    amountCents = cents,
                    ratio = safeRatio(cents, netExpenseCents),
                    transactionCount = entry.txCount,
                )
            }
            .toList()
    }

    fun buildIncomeCategoryBreakdown(
        transactions: List<Transaction>,
        categoriesById: Map<Long, Category>,
        totalIncomeCents: Long,
    ): List<CategoryStatItem> {
        if (totalIncomeCents <= 0L) return emptyList()
        val sumByKey = LinkedHashMap<Long?, BigInteger>()
        val countByKey = LinkedHashMap<Long?, Int>()
        for (tx in transactions) {
            if (tx.type != TransactionKind.INCOME) continue
            val key = tx.categoryId?.takeIf { it in categoriesById }
            val amount = BigInteger.valueOf(tx.amountCents.coerceAtLeast(0L))
            sumByKey[key] = sumByKey.getOrDefault(key, BigInteger.ZERO).add(amount)
            countByKey[key] = countByKey.getOrDefault(key, 0) + 1
        }
        return sumByKey.entries
            .asSequence()
            .filter { it.value > BigInteger.ZERO }
            .sortedByDescending { it.value }
            .map { (key, amount) ->
                val cents = clampBigIntToLong(amount)
                val category = key?.let(categoriesById::get)
                CategoryStatItem(
                    categoryId = category?.id,
                    categoryName = category?.name ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME,
                    iconKey = category?.iconKey ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_ICON,
                    colorHex = category?.colorHex ?: ComputeStatsUseCase.UNKNOWN_CATEGORY_COLOR,
                    amountCents = cents,
                    ratio = safeRatio(cents, totalIncomeCents),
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

    private fun safeRatio(partCents: Long, totalCents: Long): Double {
        if (totalCents <= 0L || partCents <= 0L) return 0.0
        return BigDecimal.valueOf(partCents)
            .divide(BigDecimal.valueOf(totalCents), 6, RoundingMode.HALF_UP)
            .toDouble()
            .coerceIn(0.0, 1.0)
    }
}

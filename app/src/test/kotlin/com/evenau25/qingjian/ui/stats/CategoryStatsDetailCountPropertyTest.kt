/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.stats

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * Unit & property-based tests for `BUG-030d`:
 * - `CategoryStatsDetailScreen` primary transaction count strictly matches `ComputeStatsUseCase`
 *   (`CategoryStatItem.transactionCount`) across expense and income modes, excluding `REFUND` rows
 *   from primary count while keeping them listed and separately summarized.
 * - Unknown/deleted `categoryId` aligns with `ComputeStatsUseCase`'s `"未分类"` (`null`) bucket.
 */
class CategoryStatsDetailCountPropertyTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private data class TxSpec(
        val kind: TransactionKind,
        val categoryId: Long?,
        val reviewState: TransactionReviewState,
        val dayOffset: Int,
        val amountCents: Long,
    )

    private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected port call: ${method.name}") } as T

    private val computeStats = ComputeStatsUseCase(
        txRepo = unusedPort<TransactionRepositoryPort>(),
        categoryRepo = unusedPort<CategoryRepositoryPort>(),
        budgetRepo = unusedPort<BudgetRepositoryPort>(),
    )

    private fun epochMs(date: LocalDate, hour: Int = 12): Long =
        date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    private fun category(id: Long, direction: Direction, isArchived: Boolean = false) = Category(
        id = id,
        uid = "cat-$id",
        name = "分类$id",
        direction = direction,
        isArchived = isArchived,
        sortOrder = id.toInt(),
    )

    private fun tx(
        id: Long,
        type: TransactionKind,
        amountCents: Long,
        categoryId: Long?,
        occurredAtMs: Long,
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
        refundOfId: Long? = null,
    ) = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = 1L,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = 1L,
        toAccountId = if (type == TransactionKind.TRANSFER) 2L else null,
        refundOfId = refundOfId,
        occurredAtMs = occurredAtMs,
        reviewState = reviewState,
    )

    @Test
    fun `BUG-030d primary count matches ComputeStatsUseCase category card across randomized periods and kinds`() =
        runBugProperty(
            bugId = "BUG-030d",
            testName = "category_detail_primary_count_matches_compute_stats",
        ) { config ->
            val categories = listOf(
                category(1L, Direction.EXPENSE),
                category(2L, Direction.EXPENSE, isArchived = true),
                category(3L, Direction.INCOME),
            )
            val categoriesById = categories.associateBy { it.id }
            val anchorDate = LocalDate.of(2026, 6, 15)
            // Includes valid IDs, null, and dangling deleted category ID (999L)
            val catIdArb = Arb.element(1L, 2L, 3L, null, 999L)
            val kindArb = Arb.enum<TransactionKind>()
            val reviewArb = Arb.element(TransactionReviewState.POSTED, TransactionReviewState.POSTED, TransactionReviewState.REVIEW)
            val dayOffsetArb = Arb.int(-40..40)
            val amountArb = Arb.long(100L..50_000L)
            val periodArb = Arb.enum<StatsPeriodType>()
            val weekStartArb = Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY)
            val txSpecArb = Arb.bind(kindArb, catIdArb, reviewArb, dayOffsetArb, amountArb) { k, c, r, d, a ->
                TxSpec(kind = k, categoryId = c, reviewState = r, dayOffset = d, amountCents = a)
            }

            checkAll(
                config,
                periodArb,
                weekStartArb,
                Arb.list(txSpecArb, 0..20),
            ) { periodType, weekStart, specs ->
                val transactions = specs.mapIndexed { idx, spec ->
                    tx(
                        id = idx + 1L,
                        type = spec.kind,
                        amountCents = spec.amountCents,
                        categoryId = if (spec.kind == TransactionKind.TRANSFER) null else spec.categoryId,
                        occurredAtMs = epochMs(anchorDate.plusDays(spec.dayOffset.toLong())),
                        reviewState = spec.reviewState,
                    )
                }

                val stats = computeStats.compute(
                    periodType = periodType,
                    anchorDate = anchorDate,
                    currentTransactions = transactions,
                    categories = categories,
                    zoneId = zone,
                    weekStartsOn = weekStart,
                )

                // Expense breakdown: every category card's transactionCount MUST equal detail primaryCount
                for (item in stats.categoryBreakdown) {
                    val detail = computeCategoryStatsDetailSummary(
                        allLedgerTransactions = transactions,
                        categoriesById = categoriesById,
                        categoryId = item.categoryId,
                        periodType = periodType,
                        anchorDate = anchorDate,
                        isIncome = false,
                        zoneId = zone,
                        weekStartsOn = weekStart,
                    )
                    detail.primaryCount shouldBe item.transactionCount
                    detail.transactions.count { it.type == TransactionKind.EXPENSE } shouldBe detail.primaryCount
                    detail.transactions.count { it.type == TransactionKind.REFUND } shouldBe detail.refundCount
                    (detail.primaryCount + detail.refundCount) shouldBe detail.transactions.size
                    detail.transactions.all { it.reviewState == TransactionReviewState.POSTED } shouldBe true
                }

                // Income breakdown: every category card's transactionCount & amount MUST equal detail
                for (item in stats.incomeCategoryBreakdown) {
                    val detail = computeCategoryStatsDetailSummary(
                        allLedgerTransactions = transactions,
                        categoriesById = categoriesById,
                        categoryId = item.categoryId,
                        periodType = periodType,
                        anchorDate = anchorDate,
                        isIncome = true,
                        zoneId = zone,
                        weekStartsOn = weekStart,
                    )
                    detail.primaryCount shouldBe item.transactionCount
                    detail.refundCount shouldBe 0
                    detail.totalCents shouldBe item.amountCents
                    detail.transactions shouldHaveSize detail.primaryCount
                }
            }
        }

    @Test
    fun `BUG-030d expense drill-down separates refund count from primary count and keeps refund rows visible`() {
        val anchorDate = LocalDate.of(2026, 6, 15)
        val food = category(10L, Direction.EXPENSE)
        val categories = listOf(food)
        val categoriesById = categories.associateBy { it.id }

        val txs = listOf(
            tx(1L, TransactionKind.EXPENSE, 10_000L, food.id, epochMs(LocalDate.of(2026, 6, 2))),
            tx(2L, TransactionKind.EXPENSE, 5_000L, food.id, epochMs(LocalDate.of(2026, 6, 5))),
            tx(3L, TransactionKind.REFUND, 2_000L, food.id, epochMs(LocalDate.of(2026, 6, 6)), refundOfId = 1L),
            // Must be excluded from both count and net total
            tx(4L, TransactionKind.EXPENSE, 99_900L, food.id, epochMs(LocalDate.of(2026, 6, 7)), reviewState = TransactionReviewState.REVIEW),
            tx(5L, TransactionKind.TRANSFER, 30_000L, null, epochMs(LocalDate.of(2026, 6, 8))),
            tx(6L, TransactionKind.INCOME, 20_000L, food.id, epochMs(LocalDate.of(2026, 6, 9))),
        )

        val stats = computeStats.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            currentTransactions = txs,
            categories = categories,
            zoneId = zone,
        )
        val foodCard = stats.categoryBreakdown.single { it.categoryId == food.id }
        foodCard.transactionCount shouldBe 2
        foodCard.amountCents shouldBe 13_000L

        val detail = computeCategoryStatsDetailSummary(
            allLedgerTransactions = txs,
            categoriesById = categoriesById,
            categoryId = food.id,
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            isIncome = false,
            zoneId = zone,
            weekStartsOn = DayOfWeek.MONDAY,
        )
        detail.primaryCount shouldBe 2
        detail.refundCount shouldBe 1
        detail.transactions shouldHaveSize 3
        detail.totalCents shouldBe 13_000L
        formatCategoryDetailCountLabel(detail.primaryCount, detail.refundCount) shouldBe "共 2 笔 · 退款 1 笔"
    }

    @Test
    fun `BUG-030d dangling deleted categoryId maps to uncategorized bucket consistently with ComputeStatsUseCase`() {
        val anchorDate = LocalDate.of(2026, 6, 15)
        val txs = listOf(
            tx(1L, TransactionKind.EXPENSE, 8_000L, 999L, epochMs(LocalDate.of(2026, 6, 10))),
            tx(2L, TransactionKind.REFUND, 1_500L, null, epochMs(LocalDate.of(2026, 6, 11)), refundOfId = 1L),
        )

        val stats = computeStats.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            currentTransactions = txs,
            categories = emptyList(),
            zoneId = zone,
        )
        val uncategorizedCard = stats.categoryBreakdown.single()
        uncategorizedCard.categoryId shouldBe null
        uncategorizedCard.transactionCount shouldBe 1
        uncategorizedCard.amountCents shouldBe 6_500L

        val detail = computeCategoryStatsDetailSummary(
            allLedgerTransactions = txs,
            categoriesById = emptyMap(),
            categoryId = null,
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            isIncome = false,
            zoneId = zone,
            weekStartsOn = DayOfWeek.MONDAY,
        )
        detail.primaryCount shouldBe 1
        detail.refundCount shouldBe 1
        detail.transactions shouldHaveSize 2
        detail.totalCents shouldBe 6_500L
    }

    @Test
    fun `BUG-030d formatCategoryDetailCountLabel never mixes refund count into primary count`() = runBugProperty(
        bugId = "BUG-030d",
        testName = "format_category_detail_count_label_never_mixes_refunds",
    ) { config ->
        checkAll(config, Arb.int(0..500), Arb.int(0..500), Arb.boolean()) { primary, refund, zeroRefund ->
            val effectiveRefund = if (zeroRefund) 0 else refund
            val label = formatCategoryDetailCountLabel(primary, effectiveRefund)
            if (effectiveRefund == 0) {
                label shouldBe "共 $primary 笔"
                label shouldNotContain "退款"
            } else {
                label shouldBe "共 $primary 笔 · 退款 $effectiveRefund 笔"
            }
        }
    }
}

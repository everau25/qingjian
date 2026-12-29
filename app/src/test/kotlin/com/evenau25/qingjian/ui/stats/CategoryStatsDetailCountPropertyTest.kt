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
import com.evenau25.qingjian.ui.components.computeDonutSweepAngles
import com.evenau25.qingjian.ui.state.PRIVACY_MASK_TEXT
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlin.math.abs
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
        discountCents: Long = 0L,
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
        discountCents = discountCents,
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

                // Expense positive & net-refund breakdowns: every category card MUST match detail count & signed amount
                for (item in stats.categoryBreakdown + stats.netRefundCategoryBreakdown) {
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
                    detail.refundCount shouldBe item.refundCount
                    detail.totalCents shouldBe item.amountCents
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

    @Test
    fun `B09 cross-month net refund keeps Food ranking-detail parity and leaves negative Shopping detail unclamped`() {
        val anchorDate = LocalDate.of(2026, 6, 15)
        val food = category(10L, Direction.EXPENSE)
        val shopping = category(20L, Direction.EXPENSE)
        val categories = listOf(food, shopping)
        val categoriesById = categories.associateBy { it.id }

        val txs = listOf(
            // Last month Shopping expense ¥100 -> refunded ¥40 this month; this month Food ¥100
            tx(1L, TransactionKind.EXPENSE, 10_000L, shopping.id, epochMs(LocalDate.of(2026, 5, 28))),
            tx(2L, TransactionKind.REFUND, 4_000L, shopping.id, epochMs(LocalDate.of(2026, 6, 2)), refundOfId = 1L),
            tx(3L, TransactionKind.EXPENSE, 10_000L, food.id, epochMs(LocalDate.of(2026, 6, 5))),
        )

        val stats = computeStats.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            currentTransactions = txs,
            categories = categories,
            zoneId = zone,
        )
        stats.netExpenseCents shouldBe 6_000L

        val foodCard = stats.categoryBreakdown.single { it.categoryId == food.id }
        val foodDetail = computeCategoryStatsDetailSummary(
            allLedgerTransactions = txs,
            categoriesById = categoriesById,
            categoryId = food.id,
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            isIncome = false,
            zoneId = zone,
            weekStartsOn = DayOfWeek.MONDAY,
        )
        foodDetail.totalCents shouldBe 10_000L
        foodCard.amountCents shouldBe foodDetail.totalCents

        val shoppingDetail = computeCategoryStatsDetailSummary(
            allLedgerTransactions = txs,
            categoriesById = categoriesById,
            categoryId = shopping.id,
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            isIncome = false,
            zoneId = zone,
            weekStartsOn = DayOfWeek.MONDAY,
        )
        shoppingDetail.primaryCount shouldBe 0
        shoppingDetail.refundCount shouldBe 1
        shoppingDetail.transactions shouldHaveSize 1
        shoppingDetail.totalCents shouldBe -4_000L

        val shoppingCard = stats.netRefundCategoryBreakdown.single { it.categoryId == shopping.id }
        shoppingCard.amountCents shouldBe shoppingDetail.totalCents
        shoppingCard.transactionCount shouldBe shoppingDetail.primaryCount
        shoppingCard.refundCount shouldBe shoppingDetail.refundCount
        shoppingCard.ratio shouldBe 0.0
    }

    @Test
    fun `B09 two net-refund categories and zero-net period keep detail signed totals matching ranking`() {
        val anchorDate = LocalDate.of(2026, 6, 15)
        val food = category(10L, Direction.EXPENSE)
        val transport = category(11L, Direction.EXPENSE)
        val shopping = category(20L, Direction.EXPENSE)
        val electronics = category(21L, Direction.EXPENSE)
        val categories = listOf(food, transport, shopping, electronics)
        val categoriesById = categories.associateBy { it.id }

        // Two net-refund categories: Shopping -40 (0 exp + 1 ref), Electronics -30 (1 discounted exp 10 + 1 ref 40)
        val multiTxs = listOf(
            tx(1L, TransactionKind.EXPENSE, 10_000L, shopping.id, epochMs(LocalDate.of(2026, 5, 25))),
            tx(2L, TransactionKind.EXPENSE, 10_000L, electronics.id, epochMs(LocalDate.of(2026, 5, 26))),
            tx(3L, TransactionKind.REFUND, 4_000L, shopping.id, epochMs(LocalDate.of(2026, 6, 2)), refundOfId = 1L),
            tx(4L, TransactionKind.EXPENSE, 1_000L, electronics.id, epochMs(LocalDate.of(2026, 6, 3)), discountCents = 200L),
            tx(5L, TransactionKind.REFUND, 4_000L, electronics.id, epochMs(LocalDate.of(2026, 6, 4)), refundOfId = 2L),
            tx(6L, TransactionKind.EXPENSE, 10_000L, food.id, epochMs(LocalDate.of(2026, 6, 5))),
            tx(7L, TransactionKind.EXPENSE, 5_000L, transport.id, epochMs(LocalDate.of(2026, 6, 6))),
        )
        val multiStats = computeStats.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            currentTransactions = multiTxs,
            categories = categories,
            zoneId = zone,
        )
        val foodDetail = computeCategoryStatsDetailSummary(multiTxs, categoriesById, food.id, StatsPeriodType.MONTH, anchorDate, false, zone, DayOfWeek.MONDAY)
        val transportDetail = computeCategoryStatsDetailSummary(multiTxs, categoriesById, transport.id, StatsPeriodType.MONTH, anchorDate, false, zone, DayOfWeek.MONDAY)
        val shoppingDetail = computeCategoryStatsDetailSummary(multiTxs, categoriesById, shopping.id, StatsPeriodType.MONTH, anchorDate, false, zone, DayOfWeek.MONDAY)
        val elecDetail = computeCategoryStatsDetailSummary(multiTxs, categoriesById, electronics.id, StatsPeriodType.MONTH, anchorDate, false, zone, DayOfWeek.MONDAY)

        multiStats.categoryBreakdown.single { it.categoryId == food.id }.amountCents shouldBe foodDetail.totalCents
        multiStats.categoryBreakdown.single { it.categoryId == transport.id }.amountCents shouldBe transportDetail.totalCents
        multiStats.netRefundCategoryBreakdown.single { it.categoryId == shopping.id }.amountCents shouldBe shoppingDetail.totalCents
        multiStats.netRefundCategoryBreakdown.single { it.categoryId == electronics.id }.amountCents shouldBe elecDetail.totalCents
        foodDetail.totalCents shouldBe 10_000L
        transportDetail.totalCents shouldBe 5_000L
        shoppingDetail.totalCents shouldBe -4_000L
        elecDetail.primaryCount shouldBe 1
        elecDetail.refundCount shouldBe 1
        elecDetail.totalCents shouldBe -3_000L
        elecDetail.transactions.single { it.type == TransactionKind.EXPENSE }.discountCents shouldBe 200L

        // Donut sweep angles use positiveExpenseTotalCents and sum strictly to 360° (never overdraw > 360°).
        val multiSweeps = computeDonutSweepAngles(
            multiStats.categoryBreakdown.map { it.amountCents },
            multiStats.positiveExpenseTotalCents,
        )
        (abs(multiSweeps.sum() - 360f) < 1e-3f) shouldBe true

        // Whole-period net == 0 (Food +100, Shopping -100)
        val zeroTxs = listOf(
            tx(1L, TransactionKind.EXPENSE, 10_000L, shopping.id, epochMs(LocalDate.of(2026, 5, 29))),
            tx(2L, TransactionKind.REFUND, 10_000L, shopping.id, epochMs(LocalDate.of(2026, 6, 2)), refundOfId = 1L),
            tx(3L, TransactionKind.EXPENSE, 10_000L, food.id, epochMs(LocalDate.of(2026, 6, 5))),
        )
        val zeroStats = computeStats.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            currentTransactions = zeroTxs,
            categories = listOf(food, shopping),
            zoneId = zone,
        )
        zeroStats.netExpenseCents shouldBe 0L
        zeroStats.positiveExpenseTotalCents shouldBe 10_000L
        val zeroFoodDetail = computeCategoryStatsDetailSummary(zeroTxs, categoriesById, food.id, StatsPeriodType.MONTH, anchorDate, false, zone, DayOfWeek.MONDAY)
        val zeroShopDetail = computeCategoryStatsDetailSummary(zeroTxs, categoriesById, shopping.id, StatsPeriodType.MONTH, anchorDate, false, zone, DayOfWeek.MONDAY)
        zeroStats.categoryBreakdown.single { it.categoryId == food.id }.amountCents shouldBe zeroFoodDetail.totalCents
        zeroStats.netRefundCategoryBreakdown.single { it.categoryId == shopping.id }.amountCents shouldBe zeroShopDetail.totalCents
        zeroFoodDetail.totalCents shouldBe 10_000L
        zeroShopDetail.totalCents shouldBe -10_000L
        computeDonutSweepAngles(
            zeroStats.categoryBreakdown.map { it.amountCents },
            zeroStats.positiveExpenseTotalCents,
        ) shouldBe listOf(360f)

        // Refund-only month with dangling deleted categoryId maps to "未分类" consistently in ranking & detail.
        val refundOnlyUncatTxs = listOf(
            tx(1L, TransactionKind.REFUND, 4_000L, 999L, epochMs(LocalDate.of(2026, 6, 8))),
        )
        val uncatStats = computeStats.compute(
            periodType = StatsPeriodType.MONTH,
            anchorDate = anchorDate,
            currentTransactions = refundOnlyUncatTxs,
            categories = emptyList(),
            zoneId = zone,
        )
        uncatStats.netExpenseCents shouldBe 0L
        uncatStats.signedNetExpenseCents shouldBe -4_000L
        uncatStats.netRefundExcessCents shouldBe 4_000L
        uncatStats.categoryBreakdown shouldBe emptyList()
        val uncatCard = uncatStats.netRefundCategoryBreakdown.single()
        uncatCard.categoryId shouldBe null
        uncatCard.categoryName shouldBe ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
        uncatCard.amountCents shouldBe -4_000L
        uncatCard.refundCount shouldBe 1
        val uncatDetail = computeCategoryStatsDetailSummary(
            refundOnlyUncatTxs,
            emptyMap(),
            null,
            StatsPeriodType.MONTH,
            anchorDate,
            false,
            zone,
            DayOfWeek.MONDAY,
        )
        uncatDetail.totalCents shouldBe uncatCard.amountCents
        uncatDetail.primaryCount shouldBe 0
        uncatDetail.refundCount shouldBe 1
    }

    @Test
    fun `B09 net-refund UI labels reconciliation note hero pill and privacy mask format cleanly`() {
        resolveCategoryDetailHeaderLabel("2026年6月", isIncome = false, totalCents = -4_000L) shouldBe "2026年6月 · 净退款"
        resolveCategoryDetailHeaderLabel("2026年6月", isIncome = false, totalCents = 10_000L) shouldBe "2026年6月 · 支出"
        resolveCategoryDetailHeaderLabel("2026年6月", isIncome = true, totalCents = 10_000L) shouldBe "2026年6月 · 收入"

        formatDisplayMoney(-4_000L, privacyMask = false) shouldBe "-¥40.00"
        formatDisplayMoney(-4_000L, privacyMask = true) shouldBe PRIVACY_MASK_TEXT

        formatNetRefundCategoryMeta(primaryCount = 0, refundCount = 1) shouldBe "退款 1 笔"
        formatNetRefundCategoryMeta(primaryCount = 1, refundCount = 2) shouldBe "1 笔 · 退款 2 笔"

        formatExpenseBreakdownReconciliationNote(
            positiveTotalCents = 10_000L,
            netRefundSignedSumCents = -4_000L,
            netExpenseCents = 6_000L,
            netRefundExcessCents = 0L,
            privacyMask = false,
        ) shouldBe "分类支出 ¥100.00 − 净退款 ¥40.00 = 本期净支出 ¥60.00"

        formatExpenseBreakdownReconciliationNote(
            positiveTotalCents = 4_000L,
            netRefundSignedSumCents = -10_000L,
            netExpenseCents = 0L,
            netRefundExcessCents = 6_000L,
            privacyMask = false,
        ) shouldBe "分类支出 ¥40.00 − 净退款 ¥100.00 = 本期净退 ¥60.00（净支出记 ¥0.00）"

        val maskedNote = formatExpenseBreakdownReconciliationNote(
            positiveTotalCents = 10_000L,
            netRefundSignedSumCents = -4_000L,
            netExpenseCents = 6_000L,
            netRefundExcessCents = 0L,
            privacyMask = true,
        )
        maskedNote shouldNotContain "100"
        maskedNote shouldNotContain "40"
        maskedNote shouldNotContain "60"

        resolveStatsHeroRefundPillText(isIncome = true, refundedCents = 4_000L, netRefundExcessCents = 0L, privacyMask = false) shouldBe null
        resolveStatsHeroRefundPillText(isIncome = false, refundedCents = 4_000L, netRefundExcessCents = 0L, privacyMask = false) shouldBe "已扣退款 ¥40.00"
        resolveStatsHeroRefundPillText(isIncome = false, refundedCents = 4_000L, netRefundExcessCents = 0L, privacyMask = true) shouldBe "已扣退款"
        resolveStatsHeroRefundPillText(isIncome = false, refundedCents = 10_000L, netRefundExcessCents = 6_000L, privacyMask = false) shouldBe "本期净退 ¥60.00"
        resolveStatsHeroRefundPillText(isIncome = false, refundedCents = 10_000L, netRefundExcessCents = 6_000L, privacyMask = true) shouldBe "本期净退"
    }
}

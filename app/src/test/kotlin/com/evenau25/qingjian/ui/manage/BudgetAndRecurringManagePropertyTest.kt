/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.manage

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.BudgetCycleCalculator
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.formatBudgetRemainingAndDaily
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * Unit & property-based tests covering `BUG-027`:
 * - Monthly budget progress in `BudgetManageScreen` computes strictly for current month (`today`)
 *   via [ComputeStatsUseCase], completely unaffected when Stats tab is on `YEAR`, `WEEK`, or a
 *   past year/month.
 * - Editing a [RecurringRule] belonging to ledger B while ledger A is active preserves ledger B's
 *   `ledgerId` and scheduling metadata; creating binds to active ledger A.
 * - Full non-archived category and account lists are exposed without `.take(3)` / `.take(8)`
 *   truncation, while keeping currently selected archived items visible/reachable during edits.
 */
class BudgetAndRecurringManagePropertyTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val today: LocalDate = LocalDate.of(2026, 12, 25)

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

    private fun sampleCategory(
        id: Long,
        direction: Direction = Direction.EXPENSE,
        isArchived: Boolean = false,
    ) = Category(
        id = id,
        uid = "cat-$id",
        name = "分类$id",
        direction = direction,
        isArchived = isArchived,
        sortOrder = id.toInt(),
    )

    private fun sampleAccount(
        id: Long,
        isArchived: Boolean = false,
    ) = Account(
        id = id,
        uid = "acc-$id",
        name = "账户$id",
        nameNormalized = normalizeAccountName("账户$id"),
        accountType = AccountType.ASSET,
        isArchived = isArchived,
        sortOrder = id.toInt(),
    )

    private fun sampleTx(
        id: Long,
        ledgerId: Long = 1L,
        type: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long,
        categoryId: Long? = 1L,
        date: LocalDate = today,
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    ) = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        accountId = 1L,
        toAccountId = if (type == TransactionKind.TRANSFER) 2L else null,
        categoryId = categoryId,
        occurredAtMs = epochMs(date),
        source = TransactionSource.MANUAL,
        reviewState = reviewState,
    )

    @Test
    fun `BUG-027 current month budget progress stays accurate when Stats tab is on YEAR WEEK or past month`() =
        runBugProperty(
            bugId = "BUG-027",
            testName = "currentMonthBudgetProgressDecoupledFromStatsPeriod",
            iterations = 80,
        ) { config ->
            val diningCat = sampleCategory(id = 1L, direction = Direction.EXPENSE)
            val housingCat = sampleCategory(id = 6L, direction = Direction.EXPENSE)
            val archivedCat = sampleCategory(id = 15L, direction = Direction.EXPENSE, isArchived = true)
            val categories = listOf(diningCat, housingCat, archivedCat)

            val totalBudget = Budget(
                id = 101L,
                ledgerId = 1L,
                categoryId = null,
                periodType = BudgetPeriodType.MONTHLY,
                yearMonth = 0,
                limitCents = 300_000L,
            )
            val diningBudget = Budget(
                id = 102L,
                ledgerId = 1L,
                categoryId = diningCat.id,
                periodType = BudgetPeriodType.MONTHLY,
                yearMonth = 0,
                limitCents = 100_000L,
            )
            val currentYmBudget = Budget(
                id = 103L,
                ledgerId = 1L,
                categoryId = housingCat.id,
                periodType = BudgetPeriodType.MONTHLY,
                yearMonth = 202612,
                limitCents = 200_000L,
            )
            val pastYmBudget = Budget(
                id = 104L,
                ledgerId = 1L,
                categoryId = diningCat.id,
                periodType = BudgetPeriodType.MONTHLY,
                yearMonth = 202506,
                limitCents = 50_000L,
            )
            val yearlyBudget = Budget(
                id = 105L,
                ledgerId = 1L,
                categoryId = null,
                periodType = BudgetPeriodType.YEARLY,
                yearMonth = 0,
                limitCents = 3_600_000L,
            )
            val budgets = listOf(totalBudget, diningBudget, currentYmBudget, pastYmBudget, yearlyBudget)

            val statsPeriodArb = Arb.enum<StatsPeriodType>()
            val statsAnchorArb = Arb.element(
                LocalDate.of(2025, 6, 15),
                LocalDate.of(2026, 1, 10),
                LocalDate.of(2026, 11, 20),
                LocalDate.of(2026, 12, 25),
            )
            val amountArb = Arb.long(1_000L..120_000L)

            checkAll(
                config,
                statsPeriodArb,
                statsAnchorArb,
                amountArb,
                amountArb,
                amountArb,
                amountArb,
            ) { statsPeriod, statsAnchor, diningSpent, diningRefund, housingSpent, pastYearSpent ->
                val refundCapped = diningRefund.coerceAtMost(diningSpent)
                val txs = listOf(
                    // Current month POSTED expenses & refund
                    sampleTx(id = 1L, type = TransactionKind.EXPENSE, amountCents = diningSpent, categoryId = diningCat.id, date = LocalDate.of(2026, 12, 2)),
                    sampleTx(id = 2L, type = TransactionKind.REFUND, amountCents = refundCapped, categoryId = diningCat.id, date = LocalDate.of(2026, 12, 5)),
                    sampleTx(id = 3L, type = TransactionKind.EXPENSE, amountCents = housingSpent, categoryId = housingCat.id, date = LocalDate.of(2026, 12, 18)),
                    // Current month non-budgetable items: TRANSFER, REVIEW, INCOME
                    sampleTx(id = 4L, type = TransactionKind.TRANSFER, amountCents = 99_900L, categoryId = null, date = LocalDate.of(2026, 12, 10)),
                    sampleTx(id = 5L, type = TransactionKind.EXPENSE, amountCents = 88_800L, categoryId = diningCat.id, date = LocalDate.of(2026, 12, 11), reviewState = TransactionReviewState.REVIEW),
                    sampleTx(id = 6L, type = TransactionKind.INCOME, amountCents = 500_000L, categoryId = null, date = LocalDate.of(2026, 12, 12)),
                    // Historical & future month expenses that MUST NOT leak into current month
                    sampleTx(id = 7L, type = TransactionKind.EXPENSE, amountCents = pastYearSpent, categoryId = diningCat.id, date = LocalDate.of(2025, 6, 15)),
                    sampleTx(id = 8L, type = TransactionKind.EXPENSE, amountCents = pastYearSpent, categoryId = diningCat.id, date = LocalDate.of(2026, 11, 30)),
                    sampleTx(id = 9L, type = TransactionKind.EXPENSE, amountCents = pastYearSpent, categoryId = diningCat.id, date = LocalDate.of(2027, 1, 1)),
                )

                // Simulate Stats tab showing YEAR / WEEK / past month — its budgetStatuses cannot drive BudgetManageScreen.
                val statsSummary = computeStats.compute(
                    periodType = statsPeriod,
                    anchorDate = statsAnchor,
                    currentTransactions = txs,
                    previousTransactions = txs,
                    categories = categories,
                    budgets = budgets,
                    zoneId = zone,
                )
                if (statsPeriod == StatsPeriodType.WEEK) {
                    statsSummary.budgetStatuses.shouldBeEmpty()
                } else if (statsPeriod == StatsPeriodType.YEAR) {
                    statsSummary.budgetStatuses.map { it.budget.id } shouldBe listOf(yearlyBudget.id)
                } else if (statsAnchor == LocalDate.of(2025, 6, 15)) {
                    statsSummary.budgetStatuses.first { it.budget.id == totalBudget.id }.spentCents shouldBe pastYearSpent
                }

                // Decoupled current-month calculation MUST always match Dec 2026 net POSTED expenses.
                val statuses = computeCurrentMonthBudgetStatuses(
                    computeStatsUseCase = computeStats,
                    today = today,
                    allLedgerTransactions = txs,
                    allCategories = categories,
                    budgets = budgets,
                    zoneId = zone,
                )

                val expectedDiningNet = diningSpent - refundCapped
                val expectedTotalNet = expectedDiningNet + housingSpent

                statuses[totalBudget.id].shouldNotBeNull().spentCents shouldBe expectedTotalNet
                statuses[diningBudget.id].shouldNotBeNull().spentCents shouldBe expectedDiningNet
                statuses[currentYmBudget.id].shouldNotBeNull().spentCents shouldBe housingSpent
                statuses[pastYmBudget.id].shouldBeNull()
                statuses[yearlyBudget.id].shouldBeNull()
            }

            // Empty budget list short-circuits cleanly.
            computeCurrentMonthBudgetStatuses(
                computeStatsUseCase = computeStats,
                today = today,
                allLedgerTransactions = emptyList(),
                allCategories = categories,
                budgets = emptyList(),
                zoneId = zone,
            ) shouldBe emptyMap()
        }

    @Test
    fun `BUG-027 editing recurring rule from ledger B while ledger A is active preserves ledger B`() =
        runBugProperty(
            bugId = "BUG-027",
            testName = "editingRecurringRulePreservesOriginalLedgerId",
            iterations = 80,
        ) { config ->
            val ledgerArb = Arb.long(1L..50L)
            val amountArb = Arb.long(100L..999_900L)
            val freqArb = Arb.enum<RecurrenceFrequency>()
            val kindArb = Arb.element(TransactionKind.EXPENSE, TransactionKind.INCOME)

            checkAll(
                config,
                ledgerArb,
                ledgerArb,
                amountArb,
                freqArb,
                kindArb,
                Arb.long(1L..20L),
            ) { activeLedgerA, rawLedgerB, nextAmount, nextFreq, nextKind, nextCatId ->
                val nextAccId = ((nextCatId + 5L) % 20L) + 1L
                val ruleLedgerB = if (rawLedgerB == activeLedgerA) activeLedgerA + 1L else rawLedgerB
                val original = RecurringRule(
                    id = 42L,
                    uid = "rec-ledger-b-42",
                    name = "旧房租",
                    ledgerId = ruleLedgerB,
                    type = TransactionKind.EXPENSE,
                    amountCents = 250_000L,
                    categoryId = 6L,
                    accountId = 3L,
                    merchant = "旧房租",
                    note = "保留备注",
                    frequency = RecurrenceFrequency.MONTHLY,
                    intervalCount = 2,
                    dayOfWeek = 3,
                    dayOfMonth = 15,
                    monthOfYear = 6,
                    timeOfDayMinutes = 630,
                    startEpochDay = LocalDate.of(2026, 1, 15).toEpochDay(),
                    endEpochDay = LocalDate.of(2027, 12, 15).toEpochDay(),
                    nextDueEpochDay = LocalDate.of(2027, 1, 15).toEpochDay(),
                    lastExecutedEpochDay = LocalDate.of(2026, 12, 15).toEpochDay(),
                    autoPost = false,
                    isEnabled = false,
                    createdAtMs = 1_700_000_000_000L,
                )

                val edited = buildSavedRecurringRule(
                    initial = original,
                    activeLedgerId = activeLedgerA,
                    name = "  新房租  ",
                    type = nextKind,
                    amountCents = nextAmount,
                    categoryId = nextCatId,
                    accountId = nextAccId,
                    frequency = nextFreq,
                    today = today,
                    nowMs = 1_800_000_000_000L,
                )

                // Must keep ledger B and all untouched scheduling/metadata fields.
                edited.ledgerId shouldBe ruleLedgerB
                edited.id shouldBe original.id
                edited.uid shouldBe original.uid
                edited.name shouldBe "新房租"
                edited.merchant shouldBe "新房租"
                edited.type shouldBe nextKind
                edited.amountCents shouldBe nextAmount
                edited.categoryId shouldBe nextCatId
                edited.accountId shouldBe nextAccId
                edited.frequency shouldBe nextFreq
                edited.note shouldBe original.note
                edited.intervalCount shouldBe original.intervalCount
                edited.dayOfMonth shouldBe original.dayOfMonth
                edited.dayOfWeek shouldBe original.dayOfWeek
                edited.monthOfYear shouldBe original.monthOfYear
                edited.timeOfDayMinutes shouldBe original.timeOfDayMinutes
                edited.startEpochDay shouldBe original.startEpochDay
                edited.endEpochDay shouldBe original.endEpochDay
                edited.nextDueEpochDay shouldBe original.nextDueEpochDay
                edited.lastExecutedEpochDay shouldBe original.lastExecutedEpochDay
                edited.autoPost shouldBe original.autoPost
                edited.isEnabled shouldBe original.isEnabled
                edited.createdAtMs shouldBe original.createdAtMs

                // Creating a brand-new rule MUST bind to activeLedgerA.
                val created = buildSavedRecurringRule(
                    initial = null,
                    activeLedgerId = activeLedgerA,
                    name = "  会员订阅 ",
                    type = nextKind,
                    amountCents = nextAmount,
                    categoryId = nextCatId,
                    accountId = nextAccId,
                    frequency = nextFreq,
                    today = today,
                    nowMs = 1_800_000_000_000L,
                    uidProvider = { "fixed-uid" },
                )
                created.id shouldBe 0L
                created.uid shouldBe "fixed-uid"
                created.ledgerId shouldBe activeLedgerA
                created.name shouldBe "会员订阅"
                created.startEpochDay shouldBe today.toEpochDay()
                created.nextDueEpochDay shouldBe today.toEpochDay()

                // Budget edit also preserves original ledgerId while create uses activeLedgerA.
                val existingBudget = Budget(
                    id = 9L,
                    ledgerId = ruleLedgerB,
                    categoryId = 6L,
                    periodType = BudgetPeriodType.MONTHLY,
                    yearMonth = 202612,
                    limitCents = 100_000L,
                    alertThresholdPct = 75,
                )
                val savedBudget = buildSavedBudget(
                    initial = existingBudget,
                    activeLedgerId = activeLedgerA,
                    categoryId = nextCatId,
                    limitCents = nextAmount,
                    nowMs = 1_800_000_000_000L,
                )
                savedBudget.ledgerId shouldBe ruleLedgerB
                savedBudget.yearMonth shouldBe 202612
                savedBudget.alertThresholdPct shouldBe 75
                savedBudget.categoryId shouldBe nextCatId
                savedBudget.limitCents shouldBe nextAmount

                val createdBudget = buildSavedBudget(
                    initial = null,
                    activeLedgerId = activeLedgerA,
                    categoryId = nextCatId,
                    limitCents = nextAmount,
                    nowMs = 1_800_000_000_000L,
                )
                createdBudget.id shouldBe 0L
                createdBudget.ledgerId shouldBe activeLedgerA
                createdBudget.periodType shouldBe BudgetPeriodType.MONTHLY
                createdBudget.yearMonth shouldBe 0
            }
        }

    @Test
    fun `BUG-027 exposes all non-archived categories and accounts without take3 or take8 truncation`() =
        runBugProperty(
            bugId = "BUG-027",
            testName = "fullNonArchivedCategoriesAndAccountsExposedWithoutTruncation",
            iterations = 80,
        ) { config ->
            checkAll(
                config,
                Arb.int(4..24),
                Arb.int(4..16),
                Arb.int(4..18),
            ) { expenseCount, incomeCount, accountCount ->
                val activeExpense = (1..expenseCount).map { sampleCategory(it.toLong(), Direction.EXPENSE, isArchived = false) }
                val archivedExpense = sampleCategory(id = 1001L, direction = Direction.EXPENSE, isArchived = true)
                val activeIncome = (1..incomeCount).map { sampleCategory(100L + it.toLong(), Direction.INCOME, isArchived = false) }
                val archivedIncome = sampleCategory(id = 2001L, direction = Direction.INCOME, isArchived = true)
                val allCategories = listOf(archivedExpense) + activeExpense + listOf(archivedIncome) + activeIncome

                val activeAccounts = (1..accountCount).map { sampleAccount(it.toLong(), isArchived = false) }
                val archivedAccount = sampleAccount(id = 3001L, isArchived = true)
                val allAccounts = listOf(archivedAccount) + activeAccounts

                // Create mode: ALL non-archived items exposed (never truncated at 3 or 8), zero archived items.
                val recurringExpense = selectableRecurringCategories(allCategories, Direction.EXPENSE, selectedCategoryId = null)
                recurringExpense.map { it.id } shouldContainExactly activeExpense.map { it.id }
                recurringExpense shouldNotContain archivedExpense

                val recurringIncome = selectableRecurringCategories(allCategories, Direction.INCOME, selectedCategoryId = null)
                recurringIncome.map { it.id } shouldContainExactly activeIncome.map { it.id }
                recurringIncome shouldNotContain archivedIncome

                val recurringAccounts = selectableRecurringAccounts(allAccounts, selectedAccountId = null)
                recurringAccounts.map { it.id } shouldContainExactly activeAccounts.map { it.id }
                recurringAccounts shouldNotContain archivedAccount

                val budgetExpense = selectableBudgetExpenseCategories(allCategories, selectedCategoryId = null)
                budgetExpense.map { it.id } shouldContainExactly activeExpense.map { it.id }
                budgetExpense shouldNotContain archivedExpense

                // Editing an item whose selection is past the old 3/8 cutoffs keeps the exact active list without duplicates.
                val lastExpenseId = activeExpense.last().id
                val lastAccountId = activeAccounts.last().id
                selectableRecurringCategories(allCategories, Direction.EXPENSE, selectedCategoryId = lastExpenseId)
                    .map { it.id } shouldContainExactly activeExpense.map { it.id }
                selectableBudgetExpenseCategories(allCategories, selectedCategoryId = lastExpenseId)
                    .map { it.id } shouldContainExactly activeExpense.map { it.id }
                selectableRecurringAccounts(allAccounts, selectedAccountId = lastAccountId)
                    .map { it.id } shouldContainExactly activeAccounts.map { it.id }

                // Editing an item whose current selection was archived keeps it prepended and reachable.
                selectableRecurringCategories(allCategories, Direction.EXPENSE, selectedCategoryId = archivedExpense.id)
                    .map { it.id } shouldContainExactly (listOf(archivedExpense.id) + activeExpense.map { it.id })
                selectableBudgetExpenseCategories(allCategories, selectedCategoryId = archivedExpense.id)
                    .map { it.id } shouldContainExactly (listOf(archivedExpense.id) + activeExpense.map { it.id })
                selectableRecurringAccounts(allAccounts, selectedAccountId = archivedAccount.id)
                    .map { it.id } shouldContainExactly (listOf(archivedAccount.id) + activeAccounts.map { it.id })

                // An archived category of the opposite direction must NEVER leak into the wrong direction's picker.
                selectableRecurringCategories(allCategories, Direction.EXPENSE, selectedCategoryId = archivedIncome.id)
                    .map { it.id } shouldContainExactly activeExpense.map { it.id }
                selectableBudgetExpenseCategories(allCategories, selectedCategoryId = archivedIncome.id)
                    .map { it.id } shouldContainExactly activeExpense.map { it.id }
            }
        }

    @Test
    fun `T4-MANAGE-BUDGET buildSavedBudget persists WEEKLY and computeBudgetStatuses evaluates monthly and weekly simultaneously`() =
        runBugProperty(
            bugId = "T4-MANAGE-BUDGET",
            testName = "weekly_and_custom_month_budget_manage_support",
            iterations = 60,
        ) { config ->
            val diningCat = sampleCategory(id = 1L, direction = Direction.EXPENSE)
            val categories = listOf(diningCat)

            checkAll(
                config,
                Arb.element(DayOfWeek.MONDAY, DayOfWeek.SUNDAY),
                Arb.long(1_000L..80_000L),
                Arb.long(1_000L..80_000L),
            ) { weekStart, todaySpent, prevMonthCycleSpent ->
                val anchor = LocalDate.of(2026, 12, 10)
                val customStartDay = 15
                // Custom monthly cycle for 2026-12-10 with startDay=15 is 2026-11-15..2026-12-14
                val monthWindow = BudgetCycleCalculator.resolveMonthlyCycle(anchor, customStartDay)
                val weekWindow = BudgetCycleCalculator.resolveWeeklyCycle(anchor, weekStart)

                val createdWeekly = buildSavedBudget(
                    initial = null,
                    activeLedgerId = 1L,
                    categoryId = diningCat.id,
                    limitCents = 100_000L,
                    periodType = BudgetPeriodType.WEEKLY,
                    nowMs = 1_800_000_000_000L,
                )
                createdWeekly.periodType shouldBe BudgetPeriodType.WEEKLY
                createdWeekly.yearMonth shouldBe 0
                createdWeekly.categoryId shouldBe diningCat.id
                budgetDisplayTitle(createdWeekly.copy(categoryId = null), null) shouldBe "每周总预算"
                budgetLimitFieldLabel(BudgetPeriodType.WEEKLY) shouldBe "每周限额（元）"

                // Switching existing MONTHLY (yearMonth=202612) budget to WEEKLY resets yearMonth to 0
                val switched = buildSavedBudget(
                    initial = Budget(
                        id = 77L,
                        ledgerId = 9L,
                        categoryId = null,
                        periodType = BudgetPeriodType.MONTHLY,
                        yearMonth = 202612,
                        limitCents = 200_000L,
                    ),
                    activeLedgerId = 1L,
                    categoryId = null,
                    limitCents = 50_000L,
                    periodType = BudgetPeriodType.WEEKLY,
                )
                switched.ledgerId shouldBe 9L
                switched.periodType shouldBe BudgetPeriodType.WEEKLY
                switched.yearMonth shouldBe 0

                val monthlyBudget = Budget(
                    id = 201L,
                    ledgerId = 1L,
                    categoryId = null,
                    periodType = BudgetPeriodType.MONTHLY,
                    yearMonth = 0,
                    limitCents = 300_000L,
                )
                val weeklyBudget = Budget(
                    id = 202L,
                    ledgerId = 1L,
                    categoryId = null,
                    periodType = BudgetPeriodType.WEEKLY,
                    yearMonth = 0,
                    limitCents = 100_000L,
                )
                val txs = listOf(
                    sampleTx(id = 1L, amountCents = todaySpent, categoryId = diningCat.id, date = anchor),
                    sampleTx(id = 2L, amountCents = prevMonthCycleSpent, categoryId = diningCat.id, date = LocalDate.of(2026, 11, 20)),
                )

                val statuses = computeBudgetStatuses(
                    today = anchor,
                    allLedgerTransactions = txs,
                    allCategories = categories,
                    budgets = listOf(monthlyBudget, weeklyBudget),
                    zoneId = zone,
                    monthStartDay = customStartDay,
                    weekStartsOn = weekStart,
                )

                val mStatus = statuses[monthlyBudget.id].shouldNotBeNull()
                mStatus.spentCents shouldBe (todaySpent + prevMonthCycleSpent)
                mStatus.cycleStartDate shouldBe monthWindow.startDate
                mStatus.cycleEndDate shouldBe monthWindow.endInclusiveDate
                mStatus.remainingDays shouldBe 5

                val wStatus = statuses[weeklyBudget.id].shouldNotBeNull()
                wStatus.spentCents shouldBe todaySpent
                wStatus.cycleStartDate shouldBe weekWindow.startDate
                wStatus.cycleEndDate shouldBe weekWindow.endInclusiveDate
                formatBudgetRemainingAndDaily(wStatus, privacyMask = false) shouldContain "日均"
                formatBudgetRemainingAndDaily(wStatus, privacyMask = true) shouldContain "****"
            }

            // Static security check: BudgetManageDialogs.kt must gate its AlertDialog on LocalAppLocked.
            var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
            var repoRoot: File? = null
            while (dir != null) {
                if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                    repoRoot = dir
                    break
                }
                val child = File(dir, "qingjian")
                if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                    repoRoot = child
                    break
                }
                dir = dir.parentFile
            }
            val dialogsFile = File(
                repoRoot.shouldNotBeNull(),
                "app/src/main/java/com/evenau25/qingjian/ui/manage/BudgetManageDialogs.kt",
            )
            dialogsFile.readText(Charsets.UTF_8) shouldContain "LocalAppLocked.current"
        }

    @Test
    fun `P1-6 buildSavedRecurringRule clears stale toAccountId when switching TRANSFER rule to EXPENSE or INCOME`() {
        val originalTransfer = RecurringRule(
            id = 55L,
            uid = "rec-transfer-55",
            name = "每月还房贷转账",
            ledgerId = 3L,
            type = TransactionKind.TRANSFER,
            amountCents = 300_000L,
            categoryId = null,
            accountId = 1L,
            toAccountId = 2L,
            merchant = "房贷转账",
            frequency = RecurrenceFrequency.MONTHLY,
            startEpochDay = today.toEpochDay(),
            nextDueEpochDay = today.toEpochDay(),
        )

        val editedToExpense = buildSavedRecurringRule(
            initial = originalTransfer,
            activeLedgerId = 1L,
            name = "每月房贷支出",
            type = TransactionKind.EXPENSE,
            amountCents = 300_000L,
            categoryId = 6L,
            accountId = 1L,
            frequency = RecurrenceFrequency.MONTHLY,
            today = today,
        )
        editedToExpense.type shouldBe TransactionKind.EXPENSE
        editedToExpense.ledgerId shouldBe 3L
        editedToExpense.categoryId shouldBe 6L
        editedToExpense.toAccountId.shouldBeNull()

        val editedToIncome = buildSavedRecurringRule(
            initial = originalTransfer,
            activeLedgerId = 1L,
            name = "每月返现",
            type = TransactionKind.INCOME,
            amountCents = 10_000L,
            categoryId = 11L,
            accountId = 1L,
            frequency = RecurrenceFrequency.MONTHLY,
            today = today,
        )
        editedToIncome.type shouldBe TransactionKind.INCOME
        editedToIncome.toAccountId.shouldBeNull()
        editedToIncome.categoryId shouldBe 11L
    }

    @Test
    fun `P1-13 RecurringManageScreen highlights archived accounts and categories on cards and surfaces toggle errors`() =
        runBugProperty(
            bugId = "P1-13",
            testName = "recurringCardArchivedDisplayAndNoticeInvariants",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.element(true, false),
                Arb.element(true, false),
                Arb.element(true, false),
            ) { accArchived, toAccArchived, catArchived ->
                val acc = sampleAccount(id = 1L, isArchived = accArchived)
                val toAcc = sampleAccount(id = 2L, isArchived = toAccArchived)
                val cat = sampleCategory(id = 3L, isArchived = catArchived)

                val singleDisplay = formatRecurringAccountDisplay(acc)
                if (accArchived) {
                    singleDisplay shouldContain "（已归档）"
                } else {
                    singleDisplay shouldBe acc.name
                }

                val transferDisplay = formatRecurringAccountDisplay(acc, toAcc)
                transferDisplay shouldContain "→"
                if (toAccArchived) {
                    transferDisplay shouldContain "${toAcc.name}（已归档）"
                }

                val notice = formatRecurringArchivedNotice(acc, if (toAccArchived) toAcc else null, cat)
                when {
                    (accArchived || toAccArchived) && catArchived -> {
                        notice.shouldNotBeNull().shouldContain("已归档")
                        notice shouldContain "更换账户"
                    }
                    accArchived || toAccArchived -> {
                        notice.shouldNotBeNull().shouldContain("关联账户")
                        notice shouldContain "已归档"
                    }
                    catArchived -> {
                        notice.shouldNotBeNull().shouldContain("关联分类")
                        notice shouldContain "已归档"
                    }
                    else -> notice.shouldBeNull()
                }
            }

            var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
            var repoRoot: File? = null
            while (dir != null) {
                if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                    repoRoot = dir
                    break
                }
                val child = File(dir, "qingjian")
                if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                    repoRoot = child
                    break
                }
                dir = dir.parentFile
            }
            val recurringScreenText = File(
                repoRoot.shouldNotBeNull(),
                "app/src/main/java/com/evenau25/qingjian/ui/manage/RecurringManageScreen.kt",
            ).readText(Charsets.UTF_8)
            recurringScreenText shouldContain "formatRecurringAccountDisplay("
            recurringScreenText shouldContain "formatRecurringArchivedNotice("
            recurringScreenText shouldContain "viewModel.toggleRecurringRule(rule.id, enabled)"
            recurringScreenText shouldContain "onFailure"
        }

    @Test
    fun `P2-6 BudgetManage detects duplicate scopes with privacy-safe copy and surfaces multi-ledger banner and switcher`() =
        runBugProperty(
            bugId = "P2-6",
            testName = "budget_duplicate_detection_privacy_notice_and_multi_ledger_wiring",
            iterations = 50,
        ) { config ->
            val foodBudgetMonthly = Budget(
                id = 10L,
                ledgerId = 1L,
                categoryId = 1L,
                periodType = BudgetPeriodType.MONTHLY,
                yearMonth = 0,
                limitCents = 150_000L,
            )
            val totalBudgetWeekly = Budget(
                id = 11L,
                ledgerId = 1L,
                categoryId = null,
                periodType = BudgetPeriodType.WEEKLY,
                yearMonth = 0,
                limitCents = 50_000L,
            )
            val otherLedgerFoodMonthly = Budget(
                id = 12L,
                ledgerId = 2L,
                categoryId = 1L,
                periodType = BudgetPeriodType.MONTHLY,
                yearMonth = 0,
                limitCents = 200_000L,
            )
            val existing = listOf(foodBudgetMonthly, totalBudgetWeekly, otherLedgerFoodMonthly)

            // Create mode (editingBudgetId = null) detects exact same-ledger collisions and ignores distinct dimensions.
            findConflictingBudget(existing, null, 1L, 1L, BudgetPeriodType.MONTHLY, 0) shouldBe foodBudgetMonthly
            findConflictingBudget(existing, null, 1L, null, BudgetPeriodType.WEEKLY, 0) shouldBe totalBudgetWeekly
            findConflictingBudget(existing, null, 1L, 1L, BudgetPeriodType.WEEKLY, 0).shouldBeNull()
            findConflictingBudget(existing, null, 1L, 2L, BudgetPeriodType.MONTHLY, 0).shouldBeNull()
            findConflictingBudget(existing, null, 3L, 1L, BudgetPeriodType.MONTHLY, 0).shouldBeNull()

            // Edit mode ignores self, yet still flags switching onto another existing budget's scope.
            findConflictingBudget(existing, foodBudgetMonthly.id, 1L, 1L, BudgetPeriodType.MONTHLY, 0).shouldBeNull()
            findConflictingBudget(existing, totalBudgetWeekly.id, 1L, 1L, BudgetPeriodType.MONTHLY, 0) shouldBe foodBudgetMonthly

            checkAll(
                config,
                Arb.enum<BudgetPeriodType>(),
                Arb.long(100L..500_000L),
            ) { periodType, limitCents ->
                val target = Budget(
                    id = 99L,
                    ledgerId = 1L,
                    categoryId = 1L,
                    periodType = periodType,
                    yearMonth = 0,
                    limitCents = limitCents,
                )
                val visibleNotice = formatBudgetDuplicateNotice(target, privacyMask = false)
                visibleNotice shouldContain budgetPeriodDisplayLabel(periodType)
                visibleNotice shouldContain "请直接编辑原预算"

                val maskedNotice = formatBudgetDuplicateNotice(target, privacyMask = true)
                maskedNotice shouldContain "****"
                maskedNotice shouldContain "请直接编辑原预算"
                Regex("\\d").containsMatchIn(maskedNotice) shouldBe false
            }

            // Structural guard: BudgetManageScreen shows multi-ledger switcher, ledger label in dialog, and duplicate edit shortcut.
            var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
            var repoRoot: File? = null
            while (dir != null) {
                if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                    repoRoot = dir
                    break
                }
                val child = File(dir, "qingjian")
                if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                    repoRoot = child
                    break
                }
                dir = dir.parentFile
            }
            val budgetScreenSrc = File(
                repoRoot.shouldNotBeNull(),
                "app/src/main/java/com/evenau25/qingjian/ui/manage/BudgetManageScreen.kt",
            ).readText(Charsets.UTF_8)
            budgetScreenSrc shouldContain "BudgetActiveLedgerCard("
            budgetScreenSrc shouldContain "LedgerPickerSheet("
            budgetScreenSrc shouldContain "findConflictingBudget("
            budgetScreenSrc shouldContain "去编辑原预算"
            budgetScreenSrc shouldContain "所属账本："
        }
}

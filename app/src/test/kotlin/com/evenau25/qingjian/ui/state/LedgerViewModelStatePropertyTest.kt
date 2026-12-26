/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.stats.resolveStatsBudgetCardCopy
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit & property-based tests covering `BUG-010`:
 * - Upstream transient errors do not permanently terminate the `uiState` flow; bumping `streamEpoch`
 *   (via `refresh()`) cleanly re-subscribes and resumes live updates.
 * - `buildMainUiState` isolates `budgets` strictly to `scoped.ledgerId == activeLedgerId`.
 * - `isLoaded` waits for DataStore (`prefsLoaded`), Room `globalFlow`, and active-ledger `ledgerScopedFlow`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LedgerViewModelStatePropertyTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 25)
    private val month = YearMonth.of(2026, 12)
    private val nowMs = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
    private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected port call: ${method.name}") } as T

    private val computeStats = ComputeStatsUseCase(
        txRepo = unusedPort<TransactionRepositoryPort>(),
        categoryRepo = unusedPort<CategoryRepositoryPort>(),
        budgetRepo = unusedPort<BudgetRepositoryPort>(),
    )

    private fun sampleLedger(id: Long, isDefault: Boolean = false) = Ledger(
        id = id,
        uid = "ledger-$id",
        name = "Ledger $id",
        isDefault = isDefault,
    )

    private fun sampleBudget(id: Long, ledgerId: Long, limitCents: Long) = Budget(
        id = id,
        ledgerId = ledgerId,
        categoryId = null,
        periodType = BudgetPeriodType.MONTHLY,
        yearMonth = 202612,
        limitCents = limitCents,
        alertThresholdPct = 80,
    )

    private fun sampleExpense(id: Long, ledgerId: Long, cents: Long) = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledgerId,
        type = TransactionKind.EXPENSE,
        amountCents = cents,
        accountId = 1L,
        categoryId = 1L,
        merchant = "测试商户",
        note = "",
        occurredAtMs = nowMs,
        createdAtMs = nowMs,
        updatedAtMs = nowMs,
        source = TransactionSource.MANUAL,
        reviewState = TransactionReviewState.POSTED,
    )

    @Test
    fun `BUG-010 recoverable uiState flow survives upstream transient errors and recovers on refresh`() =
        runTest {
            val streamEpoch = MutableStateFlow(0L)
            val errorMessage = MutableStateFlow<String?>(null)
            val upstreamFailed = AtomicBoolean(false)
            val subscriptions = AtomicInteger(0)
            val liveUpdates = MutableSharedFlow<MainUiState>(extraBufferCapacity = 8)

            val initial = MainUiState(
                isLoaded = false,
                selectedMonth = month,
                selectedDate = today,
                statsAnchorDate = today,
                today = today,
            )
            val loadedStateV1 = initial.copy(isLoaded = true, viewKey = "v1")
            val loadedStateV2 = initial.copy(isLoaded = true, viewKey = "v2")
            val loadedStateV3 = initial.copy(isLoaded = true, viewKey = "v3")

            val recoveredFlow = buildRecoverableUiStateFlow(
                initialState = initial,
                streamEpoch = streamEpoch,
                errorMessage = errorMessage,
                upstreamFailed = upstreamFailed,
            ) {
                val subIdx = subscriptions.incrementAndGet()
                flow {
                    when (subIdx) {
                        1 -> {
                            emit(loadedStateV1)
                            throw IOException("transient room lock #1")
                        }
                        2 -> {
                            throw IllegalStateException("transient room lock #2")
                        }
                        else -> {
                            emit(loadedStateV2)
                            liveUpdates.collect { emit(it) }
                        }
                    }
                }
            }

            val emissions = mutableListOf<MainUiState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                recoveredFlow.collect { emissions += it }
            }

            // Subscription #1 emits valid state v1 then fails -> error surfaced while preserving v1
            subscriptions.get() shouldBe 1
            upstreamFailed.get().shouldBeTrue()
            emissions.last().viewKey shouldBe "v1"
            emissions.last().isLoaded.shouldBeTrue()
            emissions.last().errorMessage shouldBe "transient room lock #1"

            // First refresh() triggers subscription #2 which also fails -> still recoverable
            errorMessage.value = null
            if (upstreamFailed.compareAndSet(true, false)) streamEpoch.update { it + 1L }
            subscriptions.get() shouldBe 2
            upstreamFailed.get().shouldBeTrue()
            emissions.last().viewKey shouldBe "v1"
            emissions.last().errorMessage shouldBe "transient room lock #2"

            // Second refresh() triggers subscription #3 which succeeds -> recovers and streams live updates
            errorMessage.value = null
            if (upstreamFailed.compareAndSet(true, false)) streamEpoch.update { it + 1L }
            subscriptions.get() shouldBe 3
            upstreamFailed.get().shouldBeFalse()
            emissions.last().viewKey shouldBe "v2"
            emissions.last().errorMessage.shouldBeNull()

            // Subsequent Room emissions continue updating uiState live
            liveUpdates.tryEmit(loadedStateV3).shouldBeTrue()
            emissions.last().viewKey shouldBe "v3"
            emissions.last().errorMessage.shouldBeNull()

            collector.cancel()
        }

    @Test
    fun `BUG-010 buildMainUiState isolates budgets across ledgers and gates isLoaded on DataStore and Room frames`() =
        runBugProperty(
            bugId = "BUG-010",
            testName = "ledgerSwitchIsolatesBudgetsAndGatesFirstFrameIsLoaded",
            iterations = 60,
        ) { config ->
            val limitArb = Arb.long(1_000L..500_000L)
            val txCountArb = Arb.int(0..4)

            checkAll(
                config,
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                limitArb,
                txCountArb,
            ) { prefsLoaded, globalLoaded, scopedLoaded, scopedMatchesLedger, oldLimit, txCount ->
                val ledgerA = sampleLedger(id = 1L, isDefault = true)
                val ledgerB = sampleLedger(id = 2L, isDefault = false)
                val global = GlobalSnapshot(
                    ledgers = listOf(ledgerA, ledgerB),
                    allAccounts = emptyList(),
                    allCategories = emptyList(),
                    channelDefaults = emptyList(),
                    recurringRules = emptyList(),
                    importBatches = emptyList(),
                    isLoaded = globalLoaded,
                )
                val prefs = AppPreferences(activeLedgerId = ledgerB.id)
                val scopedLedgerId = if (scopedMatchesLedger) ledgerB.id else ledgerA.id
                val txs = (1..txCount).map { idx -> sampleExpense(idx.toLong(), scopedLedgerId, 2_500L) }
                val budgets = listOf(sampleBudget(id = 10L, ledgerId = scopedLedgerId, limitCents = oldLimit))
                val scoped = LedgerScopedSnapshot(
                    ledgerId = scopedLedgerId,
                    transactions = txs,
                    budgets = budgets,
                    isLoaded = scopedLoaded,
                )
                val ctrl = UiControls(
                    selectedMonth = month,
                    selectedDate = today,
                    statsAnchorDate = today,
                )

                val state = buildMainUiState(
                    global = global,
                    prefs = prefs,
                    prefsLoaded = prefsLoaded,
                    scoped = scoped,
                    ctrl = ctrl,
                    rev = 1L,
                    err = null,
                    nowMs = nowMs,
                    zone = zone,
                    computeStatsUseCase = computeStats,
                )

                val expectedScopedMatch = scopedLoaded && scopedMatchesLedger
                state.isLoaded shouldBe (prefsLoaded && globalLoaded && expectedScopedMatch)

                if (!expectedScopedMatch) {
                    // During ledger switch or before scoped Room frame, old ledger's budgets/txs MUST NEVER bleed
                    state.allLedgerTransactions.shouldBeEmpty()
                    state.budgets.shouldBeEmpty()
                    state.homeSummary.overallBudget.shouldBeNull()
                    state.statsSummary.shouldNotBeNull().budgetStatuses.shouldBeEmpty()
                } else {
                    state.allLedgerTransactions shouldHaveSize txCount
                    state.budgets shouldHaveSize 1
                    state.homeSummary.overallBudget.shouldNotBeNull().budget.limitCents shouldBe oldLimit
                    state.statsSummary.shouldNotBeNull().budgetStatuses shouldHaveSize 1
                }
            }
        }

    @Test
    fun `computeHomeSummary sums POSTED EXPENSE discounts without altering actual-paid netExpenseCents or budget`() {
        val postedDiscounted = sampleExpense(1L, 1L, 2_334L).copy(discountCents = 26L)
        val heavyCoupon = sampleExpense(2L, 1L, 500L).copy(discountCents = 2_500L)
        val reviewDiscounted = sampleExpense(3L, 1L, 1_000L).copy(
            reviewState = TransactionReviewState.REVIEW,
            discountCents = 300L,
        )
        val income = sampleExpense(4L, 1L, 50_000L).copy(type = TransactionKind.INCOME, discountCents = 0L)
        val budget = sampleBudget(1L, 1L, 10_000L)

        val summary = computeHomeSummary(
            monthTransactions = listOf(postedDiscounted, heavyCoupon, reviewDiscounted, income),
            budgets = listOf(budget),
            selectedMonth = month,
        )
        summary.netExpenseCents shouldBe 2_834L
        summary.totalIncomeCents shouldBe 50_000L
        summary.netBalanceCents shouldBe 47_166L
        summary.totalDiscountCents shouldBe 2_526L
        summary.overallBudget.shouldNotBeNull().spentCents shouldBe 2_834L
    }

    @Test
    fun `T4-STATE buildMainUiState threads monthBudgetStartDay and weekStartDay into HomeSummary and StatsSummary`() {
        val ledger = sampleLedger(id = 1L, isDefault = true)
        val dec10 = LocalDate.of(2026, 12, 10)
        val dec10Ms = dec10.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val nov20Ms = LocalDate.of(2026, 11, 20).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val decTx = sampleExpense(1L, ledger.id, 15_000L).copy(occurredAtMs = dec10Ms)
        val novTx = sampleExpense(2L, ledger.id, 22_000L).copy(occurredAtMs = nov20Ms)
        val monthlyBudget = Budget(id = 10L, ledgerId = ledger.id, periodType = BudgetPeriodType.MONTHLY, limitCents = 100_000L)
        val weeklyBudget = Budget(id = 11L, ledgerId = ledger.id, periodType = BudgetPeriodType.WEEKLY, limitCents = 40_000L)

        val global = GlobalSnapshot(
            ledgers = listOf(ledger),
            allAccounts = emptyList(),
            allCategories = emptyList(),
            channelDefaults = emptyList(),
            recurringRules = emptyList(),
            importBatches = emptyList(),
            isLoaded = true,
        )
        val scoped = LedgerScopedSnapshot(
            ledgerId = ledger.id,
            transactions = listOf(decTx, novTx),
            budgets = listOf(monthlyBudget, weeklyBudget),
            isLoaded = true,
        )
        val prefs = AppPreferences(
            activeLedgerId = ledger.id,
            weekStartDay = WeekStartDay.SUNDAY,
            monthBudgetStartDay = 15,
        )

        val weekState = buildMainUiState(
            global = global,
            prefs = prefs,
            prefsLoaded = true,
            scoped = scoped,
            ctrl = UiControls(
                selectedMonth = YearMonth.of(2026, 12),
                selectedDate = dec10,
                statsPeriodType = StatsPeriodType.WEEK,
                statsAnchorDate = dec10,
            ),
            rev = 1L,
            err = null,
            nowMs = dec10Ms,
            zone = zone,
            computeStatsUseCase = computeStats,
        )

        weekState.homeSummary.netExpenseCents shouldBe 15_000L
        weekState.homeSummary.overallBudget.shouldNotBeNull().spentCents shouldBe 37_000L
        val weeklyOverall = weekState.homeSummary.weeklyOverallBudget.shouldNotBeNull()
        weeklyOverall.spentCents shouldBe 15_000L
        weeklyOverall.cycleStartDate shouldBe LocalDate.of(2026, 12, 6)
        val statsSummary = weekState.statsSummary.shouldNotBeNull()
        statsSummary.budgetStatuses.single().budget.id shouldBe weeklyBudget.id
        statsSummary.budgetStatuses.single().spentCents shouldBe 15_000L

        resolveStatsBudgetCardCopy(StatsPeriodType.WEEK).title shouldBe "本周预算"
        resolveStatsBudgetCardCopy(StatsPeriodType.MONTH).title shouldBe "月度预算"
        resolveStatsBudgetCardCopy(StatsPeriodType.YEAR).title shouldBe "年度预算"
    }
}

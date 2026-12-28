/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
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
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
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
    fun `P2-6 computeHomeSummary deducts discountCents on full and partial posted refunds`() {
        val fullExp = sampleExpense(10L, 1L, 10_000L).copy(discountCents = 2_000L)
        val fullRef = sampleExpense(11L, 1L, 10_000L).copy(type = TransactionKind.REFUND, refundOfId = 10L)
        val partExp = sampleExpense(12L, 1L, 10_000L).copy(discountCents = 2_000L)
        val partRef = sampleExpense(13L, 1L, 2_500L).copy(type = TransactionKind.REFUND, refundOfId = 12L)
        val revRefExp = sampleExpense(14L, 1L, 10_000L).copy(discountCents = 1_000L)
        val revRef = sampleExpense(15L, 1L, 10_000L).copy(
            type = TransactionKind.REFUND,
            refundOfId = 14L,
            reviewState = TransactionReviewState.REVIEW,
        )
        val all = listOf(fullExp, fullRef, partExp, partRef, revRefExp, revRef)
        val summary = computeHomeSummary(
            monthTransactions = all,
            budgets = emptyList(),
            selectedMonth = month,
            allTransactions = all,
        )
        summary.totalDiscountCents shouldBe 2_500L // 0 + 1_500 + 1_000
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

    @Test
    fun `P1-11 deleteLedger clears stale autoCaptureLedgerId preference alongside activeLedgerId`() = runTest {
        val current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val repoRoot = generateSequence(current) { it.parentFile }.firstNotNullOfOrNull { dir ->
            when {
                File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile -> dir
                File(dir, "qingjian/settings.gradle.kts").isFile &&
                    File(dir, "qingjian/app/build.gradle.kts").isFile -> File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")

        val mutationsSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/state/LedgerMutations.kt",
        ).readText(Charsets.UTF_8)
        mutationsSrc shouldContain "autoCaptureLedgerId"
        mutationsSrc shouldContain "setAutoCaptureLedgerId(0L)"
        mutationsSrc shouldContain "cleanupLedgerPreferencesAfterDelete"

        val inMemoryStore = object : DataStore<Preferences> {
            private val mutex = Mutex()
            private val state = MutableStateFlow(emptyPreferences())
            override val data: Flow<Preferences> = state
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                mutex.withLock {
                    val updated = transform(state.value)
                    state.value = updated
                    updated
                }
        }
        val prefsRepo = AppPreferencesRepository(dataStore = inMemoryStore, scope = backgroundScope)
        runCurrent()

        // 1. Both activeLedgerId and autoCaptureLedgerId point to deleted ledger -> active falls back, autoCapture resets to 0L.
        prefsRepo.setActiveLedgerId(2L)
        prefsRepo.setAutoCaptureLedgerId(2L)
        runCurrent()
        cleanupLedgerPreferencesAfterDelete(deletedLedgerId = 2L, fallbackLedgerId = 1L, prefsRepo = prefsRepo)
        runCurrent()
        prefsRepo.current.activeLedgerId shouldBe 1L
        prefsRepo.current.autoCaptureLedgerId shouldBe 0L

        // 2. Only autoCaptureLedgerId points to deleted ledger -> activeLedgerId stays intact, autoCapture resets to 0L.
        prefsRepo.setActiveLedgerId(1L)
        prefsRepo.setAutoCaptureLedgerId(3L)
        runCurrent()
        cleanupLedgerPreferencesAfterDelete(deletedLedgerId = 3L, fallbackLedgerId = 1L, prefsRepo = prefsRepo)
        runCurrent()
        prefsRepo.current.activeLedgerId shouldBe 1L
        prefsRepo.current.autoCaptureLedgerId shouldBe 0L

        // 3. Unrelated ledger deleted -> neither activeLedgerId nor autoCaptureLedgerId is modified.
        prefsRepo.setActiveLedgerId(4L)
        prefsRepo.setAutoCaptureLedgerId(5L)
        runCurrent()
        cleanupLedgerPreferencesAfterDelete(deletedLedgerId = 9L, fallbackLedgerId = 1L, prefsRepo = prefsRepo)
        runCurrent()
        prefsRepo.current.activeLedgerId shouldBe 4L
        prefsRepo.current.autoCaptureLedgerId shouldBe 5L
    }

    @Test
    fun `P1-7 applyPendingReviewFocus resets all prior search and facet filters so pending review bills are never hidden`() =
        runBugProperty(
            bugId = "P1-7",
            testName = "focus_pending_review_clears_existing_filters",
            iterations = 80,
        ) { config ->
            val current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
            val repoRoot = generateSequence(current) { it.parentFile }.firstNotNullOfOrNull { dir ->
                when {
                    File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile -> dir
                    File(dir, "qingjian/settings.gradle.kts").isFile &&
                        File(dir, "qingjian/app/build.gradle.kts").isFile -> File(dir, "qingjian")
                    else -> null
                }
            } ?: error("Unable to locate qingjian repository root")

            val vmSrc = File(
                repoRoot,
                "app/src/main/java/com/evenau25/qingjian/ui/state/LedgerViewModel.kt",
            ).readText(Charsets.UTF_8)
            val focusFnSrc = vmSrc.substringAfter("fun focusPendingReview()").substringBefore("fun clearFilters()")
            focusFnSrc shouldContain "applyPendingReviewFocus("

            val ledger = sampleLedger(id = 1L, isDefault = true)
            val feb2026 = YearMonth.of(2026, 2)
            val feb15Ms = LocalDate.of(2026, 2, 15).atTime(9, 30).atZone(zone).toInstant().toEpochMilli()
            val pendingReviewExpense = sampleExpense(id = 101L, ledgerId = 1L, cents = 2_800L).copy(
                accountId = 2L,
                categoryId = 3L,
                merchant = "瑞幸咖啡",
                occurredAtMs = feb15Ms,
                reviewState = TransactionReviewState.REVIEW,
            )
            val global = GlobalSnapshot(
                ledgers = listOf(ledger),
                allAccounts = emptyList(),
                allCategories = emptyList(),
                recurringRules = emptyList(),
                importBatches = emptyList(),
                isLoaded = true,
            )
            val scoped = LedgerScopedSnapshot(
                ledgerId = 1L,
                transactions = listOf(pendingReviewExpense),
                budgets = emptyList(),
                isLoaded = true,
            )

            checkAll(
                config,
                Arb.string(0..12),
                Arb.enum<TransactionKind>().orNull(),
                Arb.long(1L..20L).orNull(),
                Arb.long(1L..20L).orNull(),
                Arb.long(100L..50_000L).orNull(),
                Arb.long(50_000L..100_000L).orNull(),
            ) { query, kind, accId, catId, minCents, maxCents ->
                val dirtyCtrl = UiControls(
                    selectedMonth = YearMonth.of(2026, 12),
                    selectedDate = LocalDate.of(2026, 12, 31),
                    searchQuery = query.ifEmpty { "星巴克" },
                    filterKind = kind ?: TransactionKind.INCOME,
                    filterAccountId = accId ?: 99L,
                    filterCategoryId = catId ?: 88L,
                    filterMinCents = minCents ?: 90_000L,
                    filterMaxCents = maxCents ?: 99_000L,
                    filterReviewState = null,
                    statsPeriodType = StatsPeriodType.YEAR,
                    statsIsIncome = true,
                    statsAnchorDate = today,
                )

                val focused = applyPendingReviewFocus(dirtyCtrl, feb2026)

                focused.selectedMonth shouldBe feb2026
                focused.selectedDate shouldBe LocalDate.of(2026, 2, 28)
                focused.searchQuery shouldBe ""
                focused.filterKind.shouldBeNull()
                focused.filterAccountId.shouldBeNull()
                focused.filterCategoryId.shouldBeNull()
                focused.filterMinCents.shouldBeNull()
                focused.filterMaxCents.shouldBeNull()
                focused.filterReviewState shouldBe TransactionReviewState.REVIEW
                // Unrelated stats controls stay untouched.
                focused.statsPeriodType shouldBe StatsPeriodType.YEAR
                focused.statsIsIncome.shouldBeTrue()
                focused.statsAnchorDate shouldBe today

                val state = buildMainUiState(
                    global = global,
                    prefs = AppPreferences(activeLedgerId = 1L),
                    prefsLoaded = true,
                    scoped = scoped,
                    ctrl = focused,
                    rev = 1L,
                    err = null,
                    nowMs = nowMs,
                    zone = zone,
                    computeStatsUseCase = computeStats,
                )
                state.filteredMonthTransactions shouldHaveSize 1
                state.filteredMonthTransactions.single().id shouldBe pendingReviewExpense.id
            }
        }

    @Test
    fun `P2-2 buildMainUiState drops hard-deleted filterAccountId and filterCategoryId while keeping archived and pre-load filters`() =
        runBugProperty(
            bugId = "P2-2",
            testName = "stale_deleted_filter_account_and_category_sanitized",
            iterations = 60,
        ) { config ->
            val ledger = sampleLedger(id = 1L, isDefault = true)
            val today = LocalDate.of(2026, 12, 15)
            val nowMs = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
            val activeAcc = com.evenau25.qingjian.domain.model.Account(
                id = 1L,
                uid = "a1",
                name = "微信零钱",
                nameNormalized = com.evenau25.qingjian.domain.model.normalizeAccountName("微信零钱"),
                accountType = com.evenau25.qingjian.core.bookkeeping.AccountType.ASSET,
            )
            val archivedAcc = com.evenau25.qingjian.domain.model.Account(
                id = 2L,
                uid = "a2",
                name = "旧银行卡",
                nameNormalized = com.evenau25.qingjian.domain.model.normalizeAccountName("旧银行卡"),
                accountType = com.evenau25.qingjian.core.bookkeeping.AccountType.ASSET,
                isArchived = true,
            )
            val activeCat = com.evenau25.qingjian.domain.model.Category(
                id = 10L,
                uid = "c10",
                name = "餐饮",
                direction = com.evenau25.qingjian.core.Direction.EXPENSE,
            )
            val archivedCat = com.evenau25.qingjian.domain.model.Category(
                id = 11L,
                uid = "c11",
                name = "旧分类",
                direction = com.evenau25.qingjian.core.Direction.EXPENSE,
                isArchived = true,
            )
            val txActive = sampleExpense(1L, ledger.id, 3_000L).copy(
                accountId = activeAcc.id,
                categoryId = activeCat.id,
                occurredAtMs = nowMs,
            )
            val txArchived = sampleExpense(2L, ledger.id, 4_000L).copy(
                accountId = archivedAcc.id,
                categoryId = archivedCat.id,
                occurredAtMs = nowMs,
            )
            val loadedGlobal = GlobalSnapshot(
                ledgers = listOf(ledger),
                allAccounts = listOf(activeAcc, archivedAcc),
                allCategories = listOf(activeCat, archivedCat),
                recurringRules = emptyList(),
                importBatches = emptyList(),
                isLoaded = true,
            )
            val scoped = LedgerScopedSnapshot(
                ledgerId = ledger.id,
                transactions = listOf(txActive, txArchived),
                budgets = emptyList(),
                isLoaded = true,
            )

            checkAll(
                config,
                Arb.long(100L..9_999L),
                Arb.long(100L..9_999L),
            ) { deletedAccId, deletedCatId ->
                // 1. Loaded snapshot with hard-deleted filterAccountId / filterCategoryId clears stale filters.
                val deletedState = buildMainUiState(
                    global = loadedGlobal,
                    prefs = AppPreferences(activeLedgerId = ledger.id),
                    prefsLoaded = true,
                    scoped = scoped,
                    ctrl = UiControls(
                        selectedMonth = YearMonth.of(2026, 12),
                        selectedDate = today,
                        filterAccountId = deletedAccId,
                        filterCategoryId = deletedCatId,
                        statsAnchorDate = today,
                    ),
                    rev = 1L,
                    err = null,
                    nowMs = nowMs,
                    zone = zone,
                    computeStatsUseCase = computeStats,
                )
                deletedState.filterAccountId.shouldBeNull()
                deletedState.filterCategoryId.shouldBeNull()
                deletedState.activeFilter.isActive shouldBe false
                deletedState.filteredMonthTransactions shouldHaveSize 2

                // 2. Archived account & category remain filterable (never treated as deleted).
                val archivedState = buildMainUiState(
                    global = loadedGlobal,
                    prefs = AppPreferences(activeLedgerId = ledger.id),
                    prefsLoaded = true,
                    scoped = scoped,
                    ctrl = UiControls(
                        selectedMonth = YearMonth.of(2026, 12),
                        selectedDate = today,
                        filterAccountId = archivedAcc.id,
                        filterCategoryId = archivedCat.id,
                        statsAnchorDate = today,
                    ),
                    rev = 1L,
                    err = null,
                    nowMs = nowMs,
                    zone = zone,
                    computeStatsUseCase = computeStats,
                )
                archivedState.filterAccountId shouldBe archivedAcc.id
                archivedState.filterCategoryId shouldBe archivedCat.id
                archivedState.activeFilter.isActive shouldBe true
                archivedState.filteredMonthTransactions.map { it.id } shouldBe listOf(txArchived.id)

                // 3. Before global Room emission (isLoaded == false), pending filter IDs are preserved.
                val coldState = buildMainUiState(
                    global = GlobalSnapshot(
                        ledgers = emptyList(),
                        allAccounts = emptyList(),
                        allCategories = emptyList(),
                        recurringRules = emptyList(),
                        importBatches = emptyList(),
                        isLoaded = false,
                    ),
                    prefs = AppPreferences(activeLedgerId = ledger.id),
                    prefsLoaded = false,
                    scoped = LedgerScopedSnapshot(0L, emptyList(), emptyList(), isLoaded = false),
                    ctrl = UiControls(
                        selectedMonth = YearMonth.of(2026, 12),
                        selectedDate = today,
                        filterAccountId = deletedAccId,
                        filterCategoryId = deletedCatId,
                        statsAnchorDate = today,
                    ),
                    rev = 1L,
                    err = null,
                    nowMs = nowMs,
                    zone = zone,
                    computeStatsUseCase = computeStats,
                )
                coldState.filterAccountId shouldBe deletedAccId
                coldState.filterCategoryId shouldBe deletedCatId
            }
        }

    @Test
    fun `P2-2 LedgerViewModel uses MainUiStateProjector so search and filter changes do not recompute heavy stats`() {
        val current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val repoRoot = generateSequence(current) { it.parentFile }.firstNotNullOfOrNull { dir ->
            when {
                File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile -> dir
                File(dir, "qingjian/settings.gradle.kts").isFile &&
                    File(dir, "qingjian/app/build.gradle.kts").isFile -> File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")

        val vmSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/state/LedgerViewModel.kt",
        ).readText(Charsets.UTF_8)
        vmSrc shouldContain "MainUiStateProjector("

        var heavyCalls = 0
        val projector = MainUiStateProjector(
            computeStatsUseCase = computeStats,
            onHeavyRecompute = { heavyCalls++ },
        )
        val ledger = sampleLedger(id = 1L, isDefault = true)
        val txCoffee = sampleExpense(id = 11L, ledgerId = 1L, cents = 2_800L).copy(merchant = "瑞幸咖啡")
        val txTea = sampleExpense(id = 12L, ledgerId = 1L, cents = 1_600L).copy(merchant = "霸王茶姬")
        val global = GlobalSnapshot(
            ledgers = listOf(ledger),
            allAccounts = emptyList(),
            allCategories = emptyList(),
            recurringRules = emptyList(),
            importBatches = emptyList(),
            isLoaded = true,
        )
        val scoped = LedgerScopedSnapshot(
            ledgerId = 1L,
            transactions = listOf(txCoffee, txTea),
            budgets = emptyList(),
            isLoaded = true,
        )
        val baseCtrl = UiControls(
            selectedMonth = YearMonth.of(2026, 12),
            selectedDate = today,
            statsAnchorDate = today,
        )
        val basePrefs = AppPreferences(activeLedgerId = 1L)

        // 1. Initial frame computes heavy stats once.
        val s0 = projector.project(global, basePrefs, true, scoped, baseCtrl, 0L, null, nowMs, zone)
        heavyCalls shouldBe 1
        s0.filteredMonthTransactions shouldHaveSize 2

        // 2. Typing search keystrokes, toggling filters, toggling statsIsIncome or privacyMask MUST hit cache (0 recomputes).
        val s1 = projector.project(global, basePrefs, true, scoped, baseCtrl.copy(searchQuery = "瑞"), 0L, null, nowMs, zone)
        val s2 = projector.project(global, basePrefs, true, scoped, baseCtrl.copy(searchQuery = "瑞幸"), 0L, null, nowMs, zone)
        val s3 = projector.project(global, basePrefs, true, scoped, baseCtrl.copy(filterMinCents = 2_000L), 0L, null, nowMs, zone)
        val s4 = projector.project(global, basePrefs.copy(privacyMaskEnabled = true), true, scoped, baseCtrl.copy(statsIsIncome = true), 1L, null, nowMs, zone)
        heavyCalls shouldBe 1
        s1.filteredMonthTransactions.map { it.id } shouldBe listOf(11L)
        s2.filteredMonthTransactions.map { it.id } shouldBe listOf(11L)
        s3.filteredMonthTransactions.map { it.id } shouldBe listOf(11L)
        s4.filteredMonthTransactions shouldHaveSize 2
        s4.statsIsIncome.shouldBeTrue()
        s4.prefs.privacyMaskEnabled.shouldBeTrue()

        // 3. Changing selectedMonth or underlying transactions invalidates heavy cache cleanly.
        projector.project(global, basePrefs, true, scoped, baseCtrl.copy(selectedMonth = YearMonth.of(2026, 11)), 1L, null, nowMs, zone)
        heavyCalls shouldBe 2
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import com.evenau25.qingjian.core.bookkeeping.CalendarGrid
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val DEFAULT_LEDGER_LOAD_ERROR: String = "加载账本数据失败，请重试"

internal data class UiControls(
    val selectedMonth: YearMonth,
    val selectedDate: LocalDate,
    val searchQuery: String = "",
    val filterKind: TransactionKind? = null,
    val filterAccountId: Long? = null,
    val filterCategoryId: Long? = null,
    val filterMinCents: Long? = null,
    val filterMaxCents: Long? = null,
    val filterReviewState: TransactionReviewState? = null,
    val statsPeriodType: StatsPeriodType = StatsPeriodType.MONTH,
    val statsIsIncome: Boolean = false,
    val statsAnchorDate: LocalDate,
)

internal data class GlobalSnapshot(
    val ledgers: List<Ledger>,
    val allAccounts: List<Account>,
    val allCategories: List<Category>,
    val recurringRules: List<RecurringRule>,
    val importBatches: List<ImportBatch>,
    val isLoaded: Boolean = true,
)

internal data class LedgerScopedSnapshot(
    val ledgerId: Long,
    val transactions: List<Transaction>,
    val budgets: List<Budget>,
    val isLoaded: Boolean = true,
)

internal fun resolveActiveLedger(ledgers: List<Ledger>, preferredId: Long): Ledger? {
    if (ledgers.isEmpty()) return null
    if (preferredId > 0L) ledgers.firstOrNull { it.id == preferredId }?.let { return it }
    return ledgers.firstOrNull { it.isDefault } ?: ledgers.first()
}

/**
 * Resolves the target month when tapping the Home pending-review banner:
 * stays on [selectedMonth] if it already contains at least one `REVIEW` bill, otherwise jumps to
 * [latestPendingReviewMonth] so cross-month pending items are surfaced in a single tap.
 */
internal fun resolvePendingReviewJumpMonth(
    selectedMonth: YearMonth,
    monthTransactions: List<Transaction>,
    latestPendingReviewMonth: YearMonth?,
): YearMonth = if (monthTransactions.any { it.reviewState == TransactionReviewState.REVIEW }) {
    selectedMonth
} else {
    latestPendingReviewMonth ?: selectedMonth
}

/**
 * Transitions Home controls into pending-review focus for [targetMonth], resetting all prior
 * search/facet filters so pending `REVIEW` transactions are never hidden behind stale criteria.
 */
internal fun applyPendingReviewFocus(
    current: UiControls,
    targetMonth: YearMonth,
): UiControls = current.copy(
    selectedMonth = targetMonth,
    selectedDate = CalendarGrid.clampSelectedDateForMonth(current.selectedDate, targetMonth),
    searchQuery = "",
    filterKind = null,
    filterAccountId = null,
    filterCategoryId = null,
    filterMinCents = null,
    filterMaxCents = null,
    filterReviewState = TransactionReviewState.REVIEW,
)

/**
 * Wraps the upstream [MainUiState] pipeline inside `streamEpoch.flatMapLatest` so a transient
 * upstream error never permanently terminates `uiState`:
 * - Emits the last known valid state with the error message surfaced for retry UX.
 * - Marks [upstreamFailed] = `true` so `LedgerViewModel.refresh()` increments [streamEpoch]
 *   and cleanly re-subscribes all Room/DataStore upstream flows.
 * - Always rethrows [CancellationException].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun buildRecoverableUiStateFlow(
    initialState: MainUiState,
    streamEpoch: StateFlow<Long>,
    errorMessage: MutableStateFlow<String?>,
    upstreamFailed: AtomicBoolean,
    upstreamFactory: () -> Flow<MainUiState>,
): Flow<MainUiState> {
    val latestValid = AtomicReference(initialState)
    val recoveredUpstream: Flow<MainUiState> = streamEpoch.flatMapLatest {
        upstreamFactory()
            .onEach { state ->
                upstreamFailed.set(false)
                latestValid.set(state)
            }
            .catch { cause ->
                if (cause is CancellationException) throw cause
                upstreamFailed.set(true)
                val msg = cause.message?.ifBlank { null } ?: DEFAULT_LEDGER_LOAD_ERROR
                errorMessage.value = msg
                emit(latestValid.get().copy(errorMessage = msg))
            }
    }
    return combine(recoveredUpstream, errorMessage) { state, err ->
        if (state.errorMessage == err) state else state.copy(errorMessage = err)
    }
}

/**
 * Stateful memoizing projector for [MainUiState] that isolates expensive cross-ledger/period
 * aggregations (stats, home summary, budgets, net worth, calendar day totals) from cheap
 * search/filter edits so typing in Home search never recomputes full stats.
 */
internal class MainUiStateProjector(
    private val computeStatsUseCase: ComputeStatsUseCase,
    private val onHeavyRecompute: () -> Unit = {},
) {
    private data class HeavyKey(
        val global: GlobalSnapshot,
        val activeLedgerIdPref: Long,
        val weekStartDay: WeekStartDay,
        val monthBudgetStartDay: Int,
        val prefsLoaded: Boolean,
        val scoped: LedgerScopedSnapshot,
        val selectedMonth: YearMonth,
        val selectedDate: LocalDate,
        val statsPeriodType: StatsPeriodType,
        val statsAnchorDate: LocalDate,
        val today: LocalDate,
        val zone: ZoneId,
    )

    private data class HeavyProjection(
        val isLoaded: Boolean,
        val activeLedger: Ledger?,
        val activeLedgerId: Long,
        val activeAccounts: List<Account>,
        val activeCategories: List<Category>,
        val accountsById: Map<Long, Account>,
        val categoriesById: Map<Long, Category>,
        val allTxs: List<Transaction>,
        val ledgerBudgets: List<Budget>,
        val monthTxs: List<Transaction>,
        val pendingReviewCount: Int,
        val latestPendingReviewMonth: YearMonth?,
        val refundedByOriginalId: Map<Long, Long>,
        val existingTxIds: Set<Long>,
        val homeSummary: HomeSummary,
        val netWorthSummary: NetWorthSummary,
        val accountGroups: List<AccountGroup>,
        val calendarDayTotals: Map<LocalDate, DayTotals>,
        val selectedDayTransactions: List<Transaction>,
        val statsSummary: com.evenau25.qingjian.domain.model.PeriodStatsSummary,
    )

    private var cachedKey: HeavyKey? = null
    private var cachedHeavy: HeavyProjection? = null

    fun project(
        global: GlobalSnapshot,
        prefs: AppPreferences,
        prefsLoaded: Boolean,
        scoped: LedgerScopedSnapshot,
        ctrl: UiControls,
        rev: Long,
        err: String?,
        nowMs: Long,
        zone: ZoneId,
    ): MainUiState {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val key = HeavyKey(
            global = global,
            activeLedgerIdPref = prefs.activeLedgerId,
            weekStartDay = prefs.weekStartDay,
            monthBudgetStartDay = prefs.monthBudgetStartDay,
            prefsLoaded = prefsLoaded,
            scoped = scoped,
            selectedMonth = ctrl.selectedMonth,
            selectedDate = ctrl.selectedDate,
            statsPeriodType = ctrl.statsPeriodType,
            statsAnchorDate = ctrl.statsAnchorDate,
            today = today,
            zone = zone,
        )
        val heavy = if (cachedKey == key) {
            cachedHeavy
        } else {
            null
        } ?: computeHeavy(key).also {
            cachedKey = key
            cachedHeavy = it
        }

        val effectiveFilterAccountId = ctrl.filterAccountId?.takeIf { !global.isLoaded || it in heavy.accountsById }
        val effectiveFilterCategoryId = ctrl.filterCategoryId?.takeIf { !global.isLoaded || it in heavy.categoriesById }
        val filter = TransactionFilter(
            searchQuery = ctrl.searchQuery,
            kind = ctrl.filterKind,
            accountId = effectiveFilterAccountId,
            categoryId = effectiveFilterCategoryId,
            minCents = ctrl.filterMinCents,
            maxCents = ctrl.filterMaxCents,
            reviewState = ctrl.filterReviewState,
        )
        val filtered = filterTransactions(heavy.monthTxs, filter, heavy.categoriesById, heavy.accountsById)

        val viewKey = composeViewKey(
            revision = rev + heavy.allTxs.size.toLong(),
            monthKey = ctrl.selectedMonth.toString(),
            search = ctrl.searchQuery,
            filterType = ctrl.filterKind?.name,
            ledgerId = heavy.activeLedgerId,
            privacyMask = prefs.privacyMaskEnabled,
            nowMs = nowMs,
            zoneId = zone,
        )

        return MainUiState(
            isLoaded = heavy.isLoaded,
            ledgers = global.ledgers,
            activeLedger = heavy.activeLedger,
            accounts = heavy.activeAccounts,
            allAccounts = global.allAccounts,
            categories = heavy.activeCategories,
            allCategories = global.allCategories,
            budgets = heavy.ledgerBudgets,
            recurringRules = global.recurringRules,
            importBatches = global.importBatches,
            selectedMonth = ctrl.selectedMonth,
            selectedDate = ctrl.selectedDate,
            searchQuery = ctrl.searchQuery,
            filterKind = ctrl.filterKind,
            filterAccountId = effectiveFilterAccountId,
            filterCategoryId = effectiveFilterCategoryId,
            filterMinCents = ctrl.filterMinCents,
            filterMaxCents = ctrl.filterMaxCents,
            filterReviewState = ctrl.filterReviewState,
            pendingReviewCount = heavy.pendingReviewCount,
            latestPendingReviewMonth = heavy.latestPendingReviewMonth,
            allLedgerTransactions = heavy.allTxs,
            filteredMonthTransactions = filtered,
            homeDayGroups = groupTransactionsByDay(filtered, zone),
            refundedByOriginalId = heavy.refundedByOriginalId,
            existingTxIds = heavy.existingTxIds,
            accountsById = heavy.accountsById,
            categoriesById = heavy.categoriesById,
            homeSummary = heavy.homeSummary,
            netWorthSummary = heavy.netWorthSummary,
            accountGroups = heavy.accountGroups,
            calendarDayTotals = heavy.calendarDayTotals,
            selectedDayTransactions = heavy.selectedDayTransactions,
            statsSummary = heavy.statsSummary,
            statsPeriodType = ctrl.statsPeriodType,
            statsIsIncome = ctrl.statsIsIncome,
            statsAnchorDate = ctrl.statsAnchorDate,
            prefs = prefs,
            viewKey = viewKey,
            errorMessage = err,
            today = today,
        )
    }

    private fun computeHeavy(key: HeavyKey): HeavyProjection {
        onHeavyRecompute()
        val global = key.global
        val activeLedger = resolveActiveLedger(global.ledgers, key.activeLedgerIdPref)
        val activeLedgerId = activeLedger?.id ?: 0L
        val scopedMatchesActive = key.scoped.isLoaded && key.scoped.ledgerId == activeLedgerId
        val allTxs = if (scopedMatchesActive) key.scoped.transactions else emptyList()
        val ledgerBudgets = if (scopedMatchesActive) key.scoped.budgets else emptyList()
        val activeAccounts = global.allAccounts.filterNot { it.isArchived }
        val activeCategories = global.allCategories.filterNot { it.isArchived }
        val accountsById = global.allAccounts.associateBy { it.id }
        val categoriesById = global.allCategories.associateBy { it.id }

        val monthStartMs = key.selectedMonth.atDay(1).atStartOfDay(key.zone).toInstant().toEpochMilli()
        val monthEndMs = key.selectedMonth.plusMonths(1).atDay(1).atStartOfDay(key.zone).toInstant().toEpochMilli()
        val monthTxs = allTxs.filter { it.occurredAtMs in monthStartMs until monthEndMs }
        val pendingReviewTxs = allTxs.filter { it.reviewState == TransactionReviewState.REVIEW }
        val latestPendingReviewMonth = pendingReviewTxs
            .maxByOrNull { it.occurredAtMs }
            ?.let { YearMonth.from(Instant.ofEpochMilli(it.occurredAtMs).atZone(key.zone).toLocalDate()) }
        val weekStart = key.weekStartDay.toDayOfWeek()
        val selectedDayTxs = allTxs.filter {
            Instant.ofEpochMilli(it.occurredAtMs).atZone(key.zone).toLocalDate() == key.selectedDate
        }
        val statsSummary = computeStatsUseCase.compute(
            periodType = key.statsPeriodType,
            anchorDate = key.statsAnchorDate,
            currentTransactions = allTxs,
            previousTransactions = allTxs,
            categories = global.allCategories,
            budgets = ledgerBudgets,
            zoneId = key.zone,
            weekStartsOn = weekStart,
            monthBudgetStartDay = key.monthBudgetStartDay,
            today = key.today,
        )

        return HeavyProjection(
            isLoaded = key.prefsLoaded && global.isLoaded && scopedMatchesActive,
            activeLedger = activeLedger,
            activeLedgerId = activeLedgerId,
            activeAccounts = activeAccounts,
            activeCategories = activeCategories,
            accountsById = accountsById,
            categoriesById = categoriesById,
            allTxs = allTxs,
            ledgerBudgets = ledgerBudgets,
            monthTxs = monthTxs,
            pendingReviewCount = pendingReviewTxs.size,
            latestPendingReviewMonth = latestPendingReviewMonth,
            refundedByOriginalId = computeRefundedMap(allTxs),
            existingTxIds = allTxs.mapTo(HashSet(allTxs.size)) { it.id },
            homeSummary = computeHomeSummary(
                monthTransactions = monthTxs,
                budgets = ledgerBudgets,
                selectedMonth = key.selectedMonth,
                allTransactions = allTxs,
                categories = global.allCategories,
                today = key.today,
                zoneId = key.zone,
                monthBudgetStartDay = key.monthBudgetStartDay,
                weekStartsOn = weekStart,
            ),
            netWorthSummary = computeNetWorthSummary(activeAccounts),
            accountGroups = groupAccountsForDisplay(activeAccounts),
            calendarDayTotals = computeCalendarDayTotals(allTxs, key.zone),
            selectedDayTransactions = selectedDayTxs,
            statsSummary = statsSummary,
        )
    }
}

/**
 * Pure projection assembling [MainUiState] from global Room tables, DataStore prefs, and
 * active-ledger scoped Room streams:
 * - Enforces `scoped.ledgerId == activeLedgerId` on BOTH `transactions` and `budgets`
 *   (preventing cross-ledger budget bleed during ledger switch).
 * - Sets `isLoaded = true` ONLY once DataStore (`prefsLoaded`), Room `globalFlow` (`global.isLoaded`),
 *   and active-ledger `ledgerScopedFlow` (`scoped.isLoaded && scoped.ledgerId == activeLedgerId`)
 *   have all delivered their first frames.
 */
internal fun buildMainUiState(
    global: GlobalSnapshot,
    prefs: AppPreferences,
    prefsLoaded: Boolean,
    scoped: LedgerScopedSnapshot,
    ctrl: UiControls,
    rev: Long,
    err: String?,
    nowMs: Long,
    zone: ZoneId,
    computeStatsUseCase: ComputeStatsUseCase,
): MainUiState = MainUiStateProjector(computeStatsUseCase).project(
    global = global,
    prefs = prefs,
    prefsLoaded = prefsLoaded,
    scoped = scoped,
    ctrl = ctrl,
    rev = rev,
    err = err,
    nowMs = nowMs,
    zone = zone,
)

internal fun observeGlobalSnapshotFlow(data: QingJianDataLayer): Flow<GlobalSnapshot> = combine(
    combine(
        data.ledgerRepository.observeAll(),
        data.accountRepository.observeAll(includeArchived = true),
        data.categoryRepository.observeAll(includeArchived = true),
        ::Triple,
    ),
    combine(
        data.recurringRepository.observeAll(),
        data.importBatchRepository.observeAll(),
        ::Pair,
    ),
) { core, support ->
    GlobalSnapshot(
        ledgers = core.first,
        allAccounts = core.second,
        allCategories = core.third,
        recurringRules = support.first,
        importBatches = support.second,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeLedgerScopedSnapshotFlow(
    activeLedgerFlow: Flow<Triple<GlobalSnapshot, AppPreferences, Boolean>>,
    data: QingJianDataLayer,
): Flow<LedgerScopedSnapshot> = activeLedgerFlow
    .map { (global, prefs, _) -> resolveActiveLedger(global.ledgers, prefs.activeLedgerId)?.id ?: 0L }
    .distinctUntilChanged()
    .flatMapLatest { ledgerId ->
        if (ledgerId <= 0L) {
            flowOf(LedgerScopedSnapshot(0L, emptyList(), emptyList(), isLoaded = true))
        } else {
            combine(
                data.transactionRepository.observeByLedger(ledgerId, Long.MIN_VALUE, Long.MAX_VALUE),
                data.budgetRepository.observeByLedger(ledgerId),
            ) { txs, budgets ->
                LedgerScopedSnapshot(ledgerId, txs, budgets, isLoaded = true)
            }
        }
    }

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import com.evenau25.qingjian.core.bookkeeping.CalendarGrid
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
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
import kotlinx.coroutines.flow.flatMapLatest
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
): MainUiState {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val activeLedger = resolveActiveLedger(global.ledgers, prefs.activeLedgerId)
    val activeLedgerId = activeLedger?.id ?: 0L
    val scopedMatchesActive = scoped.isLoaded && scoped.ledgerId == activeLedgerId
    val allTxs = if (scopedMatchesActive) scoped.transactions else emptyList()
    val ledgerBudgets = if (scopedMatchesActive) scoped.budgets else emptyList()
    val activeAccounts = global.allAccounts.filterNot { it.isArchived }
    val activeCategories = global.allCategories.filterNot { it.isArchived }
    val accountsById = global.allAccounts.associateBy { it.id }
    val categoriesById = global.allCategories.associateBy { it.id }

    val monthStartMs = ctrl.selectedMonth.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val monthEndMs = ctrl.selectedMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val monthTxs = allTxs.filter { it.occurredAtMs in monthStartMs until monthEndMs }
    val pendingReviewTxs = allTxs.filter { it.reviewState == TransactionReviewState.REVIEW }
    val latestPendingReviewMonth = pendingReviewTxs
        .maxByOrNull { it.occurredAtMs }
        ?.let { YearMonth.from(Instant.ofEpochMilli(it.occurredAtMs).atZone(zone).toLocalDate()) }
    val effectiveFilterAccountId = ctrl.filterAccountId?.takeIf { !global.isLoaded || it in accountsById }
    val effectiveFilterCategoryId = ctrl.filterCategoryId?.takeIf { !global.isLoaded || it in categoriesById }
    val filter = TransactionFilter(
        searchQuery = ctrl.searchQuery,
        kind = ctrl.filterKind,
        accountId = effectiveFilterAccountId,
        categoryId = effectiveFilterCategoryId,
        minCents = ctrl.filterMinCents,
        maxCents = ctrl.filterMaxCents,
        reviewState = ctrl.filterReviewState,
    )
    val filtered = filterTransactions(monthTxs, filter, categoriesById, accountsById)
    val weekStart = prefs.weekStartDay.toDayOfWeek()
    val selectedDayTxs = allTxs.filter {
        Instant.ofEpochMilli(it.occurredAtMs).atZone(zone).toLocalDate() == ctrl.selectedDate
    }

    val statsSummary = computeStatsUseCase.compute(
        periodType = ctrl.statsPeriodType,
        anchorDate = ctrl.statsAnchorDate,
        currentTransactions = allTxs,
        previousTransactions = allTxs,
        categories = global.allCategories,
        budgets = ledgerBudgets,
        zoneId = zone,
        weekStartsOn = weekStart,
        monthBudgetStartDay = prefs.monthBudgetStartDay,
        today = today,
    )

    val viewKey = composeViewKey(
        revision = rev + allTxs.size.toLong(),
        monthKey = ctrl.selectedMonth.toString(),
        search = ctrl.searchQuery,
        filterType = ctrl.filterKind?.name,
        ledgerId = activeLedgerId,
        privacyMask = prefs.privacyMaskEnabled,
        nowMs = nowMs,
        zoneId = zone,
    )

    return MainUiState(
        isLoaded = prefsLoaded && global.isLoaded && scopedMatchesActive,
        ledgers = global.ledgers,
        activeLedger = activeLedger,
        accounts = activeAccounts,
        allAccounts = global.allAccounts,
        categories = activeCategories,
        allCategories = global.allCategories,
        budgets = ledgerBudgets,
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
        pendingReviewCount = pendingReviewTxs.size,
        latestPendingReviewMonth = latestPendingReviewMonth,
        allLedgerTransactions = allTxs,
        filteredMonthTransactions = filtered,
        homeDayGroups = groupTransactionsByDay(filtered, zone),
        refundedByOriginalId = computeRefundedMap(allTxs),
        existingTxIds = allTxs.mapTo(HashSet(allTxs.size)) { it.id },
        accountsById = accountsById,
        categoriesById = categoriesById,
        homeSummary = computeHomeSummary(
            monthTransactions = monthTxs,
            budgets = ledgerBudgets,
            selectedMonth = ctrl.selectedMonth,
            allTransactions = allTxs,
            categories = global.allCategories,
            today = today,
            zoneId = zone,
            monthBudgetStartDay = prefs.monthBudgetStartDay,
            weekStartsOn = weekStart,
        ),
        netWorthSummary = computeNetWorthSummary(activeAccounts),
        accountGroups = groupAccountsForDisplay(activeAccounts),
        calendarDayTotals = computeCalendarDayTotals(allTxs, zone),
        selectedDayTransactions = selectedDayTxs,
        statsSummary = statsSummary,
        statsPeriodType = ctrl.statsPeriodType,
        statsIsIncome = ctrl.statsIsIncome,
        statsAnchorDate = ctrl.statsAnchorDate,
        prefs = prefs,
        viewKey = viewKey,
        errorMessage = err,
        today = today,
    )
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.evenau25.qingjian.core.bookkeeping.CalendarGrid
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.ImportUndoSummary
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.domain.model.ReconcileResult
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

private const val CLOCK_TICK_MS: Long = 30_000L

private data class UiControls(
    val selectedMonth: YearMonth,
    val selectedDate: LocalDate,
    val searchQuery: String = "",
    val filterKind: TransactionKind? = null,
    val filterAccountId: Long? = null,
    val filterCategoryId: Long? = null,
    val filterMinCents: Long? = null,
    val filterMaxCents: Long? = null,
    val statsPeriodType: StatsPeriodType = StatsPeriodType.MONTH,
    val statsIsIncome: Boolean = false,
    val statsAnchorDate: LocalDate,
)

private data class GlobalSnapshot(
    val ledgers: List<Ledger>,
    val allAccounts: List<Account>,
    val allCategories: List<Category>,
    val channelDefaults: List<ChannelDefaultAccount>,
    val recurringRules: List<RecurringRule>,
    val importBatches: List<ImportBatch>,
)

private data class LedgerScopedSnapshot(
    val ledgerId: Long,
    val transactions: List<Transaction>,
    val templates: List<TransactionTemplate>,
    val budgets: List<Budget>,
)

/**
 * Activity-scoped shared ViewModel bridging Room/DataStore streams and `:domain` use cases into
 * a single immutable [MainUiState]. Never performs synchronous disk IO on the main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LedgerViewModel(
    val data: QingJianDataLayer,
    val prefsRepo: AppPreferencesRepository,
    val rootHealthy: StateFlow<Boolean?>,
) : ViewModel() {

    val zoneId: ZoneId
        get() = data.clock.zoneId()

    private val mutations = LedgerMutations(data, prefsRepo)
    private val initialToday: LocalDate = data.clock.today()
    private val initialMonth: YearMonth = YearMonth.from(initialToday)

    private val controls = MutableStateFlow(
        UiControls(
            selectedMonth = initialMonth,
            selectedDate = initialToday,
            statsAnchorDate = initialToday,
        ),
    )
    private val revision = MutableStateFlow(0L)
    private val errorMessage = MutableStateFlow<String?>(null)
    private val manualClockOverride = MutableStateFlow(data.clock.nowMillis())

    private val clockTicker: Flow<Long> = flow {
        while (true) {
            emit(data.clock.nowMillis())
            delay(CLOCK_TICK_MS)
        }
    }

    private val nowMsFlow: Flow<Long> = combine(clockTicker, manualClockOverride) { tick, manual ->
        maxOf(tick, manual)
    }

    private val globalFlow: Flow<GlobalSnapshot> = combine(
        combine(
            data.ledgerRepository.observeAll(),
            data.accountRepository.observeAll(includeArchived = true),
            data.categoryRepository.observeAll(includeArchived = true),
            ::Triple,
        ),
        combine(
            data.channelDefaultRepository.observeAll(),
            data.recurringRepository.observeAll(),
            data.importBatchRepository.observeAll(),
            ::Triple,
        ),
    ) { core, support ->
        GlobalSnapshot(
            ledgers = core.first,
            allAccounts = core.second,
            allCategories = core.third,
            channelDefaults = support.first,
            recurringRules = support.second,
            importBatches = support.third,
        )
    }

    private val activeLedgerFlow: Flow<Triple<GlobalSnapshot, AppPreferences, Boolean>> = combine(
        globalFlow,
        prefsRepo.state,
        prefsRepo.isLoaded,
        ::Triple,
    )

    private val ledgerScopedFlow: Flow<LedgerScopedSnapshot> = activeLedgerFlow
        .map { (global, prefs, _) -> resolveActiveLedger(global.ledgers, prefs.activeLedgerId)?.id ?: 0L }
        .flatMapLatest { ledgerId ->
            if (ledgerId <= 0L) {
                flowOf(LedgerScopedSnapshot(0L, emptyList(), emptyList(), emptyList()))
            } else {
                combine(
                    data.transactionRepository.observeByLedger(ledgerId, Long.MIN_VALUE, Long.MAX_VALUE),
                    data.templateRepository.observeByLedger(ledgerId),
                    data.budgetRepository.observeByLedger(ledgerId),
                ) { txs, templates, budgets ->
                    LedgerScopedSnapshot(ledgerId, txs, templates, budgets)
                }
            }
        }

    val uiState: StateFlow<MainUiState> = combine(
        activeLedgerFlow,
        ledgerScopedFlow,
        controls,
        combine(revision, errorMessage, nowMsFlow, ::Triple),
    ) { (global, prefs, prefsLoaded), scoped, ctrl, (rev, err, nowMs) ->
        buildState(global, prefs, prefsLoaded, scoped, ctrl, rev, err, nowMs)
    }
        .catch { cause ->
            if (cause is CancellationException) throw cause
            errorMessage.value = cause.message?.ifBlank { null } ?: "加载账本数据失败，请重试"
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = MainUiState(
                isLoaded = false,
                selectedMonth = initialMonth,
                selectedDate = initialToday,
                calendarMonthGrid = CalendarGrid.buildMonthGrid(initialMonth),
                statsAnchorDate = initialToday,
                today = initialToday,
            ),
        )

    fun observeAccountTransactions(accountId: Long): Flow<List<Transaction>> =
        data.transactionRepository.observeByAccount(accountId)

    fun selectLedger(id: Long) {
        viewModelScope.launch { prefsRepo.setActiveLedgerId(id) }
    }

    fun shiftMonth(delta: Int) {
        if (delta == 0) return
        controls.update { current ->
            val nextMonth = current.selectedMonth.plusMonths(delta.toLong())
            current.copy(
                selectedMonth = nextMonth,
                selectedDate = CalendarGrid.clampSelectedDateForMonth(current.selectedDate, nextMonth),
            )
        }
    }

    fun setMonth(ym: YearMonth) {
        controls.update { current ->
            current.copy(
                selectedMonth = ym,
                selectedDate = CalendarGrid.clampSelectedDateForMonth(current.selectedDate, ym),
            )
        }
    }

    fun setSearchQuery(q: String) = controls.update { it.copy(searchQuery = q) }
    fun setFilterKind(kind: TransactionKind?) = controls.update { it.copy(filterKind = kind) }
    fun setFilterAccountId(accountId: Long?) = controls.update { it.copy(filterAccountId = accountId) }
    fun setFilterCategoryId(categoryId: Long?) = controls.update { it.copy(filterCategoryId = categoryId) }
    fun setFilterAmountRange(minCents: Long?, maxCents: Long?) =
        controls.update { it.copy(filterMinCents = minCents, filterMaxCents = maxCents) }

    fun clearFilters() = controls.update {
        it.copy(
            searchQuery = "",
            filterKind = null,
            filterAccountId = null,
            filterCategoryId = null,
            filterMinCents = null,
            filterMaxCents = null,
        )
    }

    fun selectCalendarDate(date: LocalDate) = controls.update {
        it.copy(selectedDate = date, selectedMonth = YearMonth.from(date))
    }

    fun jumpCalendarToToday() = selectCalendarDate(data.clock.today())
    fun setStatsPeriod(type: StatsPeriodType) = controls.update { it.copy(statsPeriodType = type) }
    fun setStatsIsIncome(isIncome: Boolean) = controls.update { it.copy(statsIsIncome = isIncome) }

    fun shiftStatsPeriod(delta: Int) {
        if (delta == 0) return
        controls.update { current ->
            val next = when (current.statsPeriodType) {
                StatsPeriodType.WEEK -> current.statsAnchorDate.plusWeeks(delta.toLong())
                StatsPeriodType.MONTH -> current.statsAnchorDate.plusMonths(delta.toLong())
                StatsPeriodType.YEAR -> current.statsAnchorDate.plusYears(delta.toLong())
            }
            current.copy(statsAnchorDate = next)
        }
    }

    fun togglePrivacyMask() {
        val next = !prefsRepo.current.privacyMaskEnabled
        viewModelScope.launch { prefsRepo.setPrivacyMaskEnabled(next) }
    }

    fun saveTransaction(
        draft: TransactionDraft,
        editTransactionId: Long? = null,
        onResult: (Result<Transaction>) -> Unit = {},
    ) = runMutation(onResult) { mutations.saveTransaction(draft, editTransactionId) }

    fun deleteTransactionWithUndo(txId: Long, onDeleted: (Transaction) -> Unit = {}) =
        runMutation<Transaction>({ it.getOrNull()?.let(onDeleted) }) {
            mutations.deleteTransactionWithSnapshot(txId)
        }

    fun restoreDeletedTransaction(tx: Transaction, onResult: (Result<Transaction>) -> Unit = {}) =
        runMutation(onResult) { mutations.restoreTransaction(tx) }

    fun deleteTransactionsBatch(ids: Set<Long>, onResult: (Result<Int>) -> Unit = {}) {
        if (ids.isEmpty()) { onResult(Result.success(0)); return }
        runMutation(onResult) { mutations.deleteTransactionsBatch(ids) }
    }

    fun reconcileAccount(
        accountId: Long,
        actualBalanceCents: Long,
        mode: ReconcileMode,
        ledgerId: Long? = uiState.value.activeLedger?.id,
        note: String = "余额对账",
        onResult: (Result<ReconcileResult>) -> Unit = {},
    ) = runMutation(onResult) {
        data.reconcileAccountUseCase.reconcile(accountId, actualBalanceCents, mode, ledgerId, note)
    }

    fun saveAccount(account: Account, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveAccount(account) }
    fun deleteOrArchiveAccount(accountId: Long, onResult: (Result<Boolean>) -> Unit = {}) = runMutation(onResult) { mutations.deleteOrArchiveAccount(accountId) }
    fun saveCategory(category: Category, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveCategory(category) }
    fun deleteCategory(categoryId: Long, onResult: (Result<Boolean>) -> Unit = {}) = runMutation(onResult) { mutations.deleteCategory(categoryId) }
    fun saveLedger(ledger: Ledger, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveLedger(ledger) }
    fun deleteLedger(ledgerId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { mutations.deleteLedger(ledgerId) }
    fun saveTemplate(template: TransactionTemplate, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveTemplate(template) }
    fun deleteTemplate(templateId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { data.templateRepository.deleteById(templateId) }
    fun saveBudget(budget: Budget, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveBudget(budget) }
    fun deleteBudget(budgetId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { data.budgetRepository.deleteById(budgetId) }
    fun saveRecurringRule(rule: RecurringRule, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveRecurringRule(rule) }
    fun deleteRecurringRule(ruleId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { mutations.deleteRecurringRule(ruleId) }
    fun toggleRecurringRule(ruleId: Long, enabled: Boolean, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { mutations.toggleRecurringRule(ruleId, enabled) }
    fun undoImportBatch(batchId: Long, onResult: (Result<ImportUndoSummary>) -> Unit = {}) = runMutation(onResult) { data.importBillsUseCase.undoBatch(batchId) }
    fun clearError() { errorMessage.value = null }

    fun refresh() {
        errorMessage.value = null
        manualClockOverride.value = data.clock.nowMillis()
        revision.update { it + 1L }
    }

    private fun <T> runMutation(onResult: (Result<T>) -> Unit, block: suspend () -> T) {
        viewModelScope.launch {
            val outcome = try {
                val value = withContext(Dispatchers.IO) { block() }
                revision.update { it + 1L }
                errorMessage.value = null
                Result.success(value)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                errorMessage.value = mutations.friendlyErrorMessage(error)
                Result.failure(error)
            }
            onResult(outcome)
        }
    }

    private fun buildState(
        global: GlobalSnapshot,
        prefs: AppPreferences,
        prefsLoaded: Boolean,
        scoped: LedgerScopedSnapshot,
        ctrl: UiControls,
        rev: Long,
        err: String?,
        nowMs: Long,
    ): MainUiState {
        val zone = data.clock.zoneId()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val activeLedger = resolveActiveLedger(global.ledgers, prefs.activeLedgerId)
        val activeLedgerId = activeLedger?.id ?: 0L
        val allTxs = if (scoped.ledgerId == activeLedgerId) scoped.transactions else emptyList()
        val activeAccounts = global.allAccounts.filterNot { it.isArchived }
        val activeCategories = global.allCategories.filterNot { it.isArchived }
        val accountsById = global.allAccounts.associateBy { it.id }
        val categoriesById = global.allCategories.associateBy { it.id }

        val monthStartMs = ctrl.selectedMonth.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monthEndMs = ctrl.selectedMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monthTxs = allTxs.filter { it.occurredAtMs in monthStartMs until monthEndMs }
        val filter = TransactionFilter(
            searchQuery = ctrl.searchQuery,
            kind = ctrl.filterKind,
            accountId = ctrl.filterAccountId,
            categoryId = ctrl.filterCategoryId,
            minCents = ctrl.filterMinCents,
            maxCents = ctrl.filterMaxCents,
        )
        val filtered = filterTransactions(monthTxs, filter, categoriesById, accountsById)
        val weekStart = prefs.weekStartDay.toDayOfWeek()
        val selectedDayTxs = allTxs.filter {
            Instant.ofEpochMilli(it.occurredAtMs).atZone(zone).toLocalDate() == ctrl.selectedDate
        }

        val statsSummary = data.computeStatsUseCase.compute(
            periodType = ctrl.statsPeriodType,
            anchorDate = ctrl.statsAnchorDate,
            currentTransactions = allTxs,
            previousTransactions = allTxs,
            categories = global.allCategories,
            budgets = scoped.budgets,
            zoneId = zone,
            weekStartsOn = weekStart,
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
            isLoaded = prefsLoaded,
            ledgers = global.ledgers,
            activeLedger = activeLedger,
            accounts = activeAccounts,
            allAccounts = global.allAccounts,
            categories = activeCategories,
            allCategories = global.allCategories,
            channelDefaults = global.channelDefaults,
            templates = scoped.templates,
            budgets = scoped.budgets,
            recurringRules = global.recurringRules,
            importBatches = global.importBatches,
            selectedMonth = ctrl.selectedMonth,
            selectedDate = ctrl.selectedDate,
            searchQuery = ctrl.searchQuery,
            filterKind = ctrl.filterKind,
            filterAccountId = ctrl.filterAccountId,
            filterCategoryId = ctrl.filterCategoryId,
            filterMinCents = ctrl.filterMinCents,
            filterMaxCents = ctrl.filterMaxCents,
            monthTransactions = monthTxs,
            allLedgerTransactions = allTxs,
            filteredMonthTransactions = filtered,
            homeDayGroups = groupTransactionsByDay(filtered, zone),
            refundedByOriginalId = computeRefundedMap(allTxs),
            existingTxIds = allTxs.mapTo(HashSet(allTxs.size)) { it.id },
            accountsById = accountsById,
            categoriesById = categoriesById,
            homeSummary = computeHomeSummary(monthTxs, scoped.budgets, ctrl.selectedMonth),
            netWorthSummary = computeNetWorthSummary(activeAccounts),
            accountGroups = groupAccountsForDisplay(activeAccounts),
            calendarMonthGrid = CalendarGrid.buildMonthGrid(ctrl.selectedMonth, weekStart),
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

    private fun resolveActiveLedger(ledgers: List<Ledger>, preferredId: Long): Ledger? {
        if (ledgers.isEmpty()) return null
        if (preferredId > 0L) ledgers.firstOrNull { it.id == preferredId }?.let { return it }
        return ledgers.firstOrNull { it.isDefault } ?: ledgers.first()
    }

    /** ViewModelProvider factory requiring no reflection-based DI framework. */
    class Factory(
        private val data: QingJianDataLayer,
        private val prefsRepo: AppPreferencesRepository,
        private val rootHealthy: StateFlow<Boolean?>,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LedgerViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return LedgerViewModel(data, prefsRepo, rootHealthy) as T
        }
    }
}

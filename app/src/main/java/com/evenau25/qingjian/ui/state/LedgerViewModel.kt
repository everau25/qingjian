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
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.capture.CaptureFullEditSaveRequest
import com.evenau25.qingjian.capture.FullEditHandoffBridge
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.bookkeeping.CalendarGrid
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.WeekStartDay
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ImportUndoSummary
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.domain.model.ReconcileResult
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TrashedTransaction
import com.evenau25.qingjian.domain.usecase.AccountDeleteResult
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.domain.usecase.TrashRestoreResult
import com.evenau25.qingjian.ui.add.AddSheetDismissReason
import com.evenau25.qingjian.ui.add.AddSheetHostCoordinator
import com.evenau25.qingjian.ui.add.AddSheetRequest
import com.evenau25.qingjian.ui.add.ClaimedDraftHandle
import com.evenau25.qingjian.ui.add.LoadedEditTransaction
import com.evenau25.qingjian.ui.add.LoadedRefundOriginal
import com.evenau25.qingjian.ui.add.loadEditTransactionFromRepo
import com.evenau25.qingjian.ui.add.loadLedgerTransactionsFromRepo
import com.evenau25.qingjian.ui.add.loadRefundOriginalFromRepo
import com.evenau25.qingjian.ui.assets.AccountDetailTransactions
import com.evenau25.qingjian.ui.assets.observeAccountDetailTransactionsFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

internal const val MIN_MIDNIGHT_TICK_DELAY_MS: Long = 1_000L

/**
 * Computes milliseconds from [nowMs] until the next local calendar day start in [zoneId],
 * floored at [MIN_MIDNIGHT_TICK_DELAY_MS] so sub-second boundary or DST/clock jitter never
 * causes a tight loop.
 */
internal fun computeDelayUntilNextMidnightMs(nowMs: Long, zoneId: ZoneId): Long {
    val nowDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
    val nextMidnightMs = nowDate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
    return (nextMidnightMs - nowMs).coerceAtLeast(MIN_MIDNIGHT_TICK_DELAY_MS)
}

/**
 * Emits the current wall-clock timestamp immediately and then suspends until the next local
 * midnight in [zoneId], avoiding periodic recomputation of the entire ledger while idle.
 */
internal fun buildMidnightClockTicker(
    nowMillis: () -> Long,
    zoneId: () -> ZoneId,
): Flow<Long> = flow {
    while (true) {
        val now = nowMillis()
        emit(now)
        delay(computeDelayUntilNextMidnightMs(now, zoneId()))
    }
}

/**
 * Activity-scoped shared ViewModel bridging Room/DataStore streams and `:domain` use cases into
 * a single immutable [MainUiState]. Never performs synchronous disk IO on the main thread.
 */
class LedgerViewModel(
    val data: QingJianDataLayer,
    val prefsRepo: AppPreferencesRepository,
    val rootHealthy: StateFlow<Boolean?>,
    private val fullEditHandoff: FullEditHandoffBridge = FullEditHandoffBridge.NoOp,
) : ViewModel() {

    val zoneId: ZoneId
        get() = data.clock.zoneId()

    private val mutations = LedgerMutations(data, prefsRepo, fullEditHandoff)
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
    private val streamEpoch = MutableStateFlow(0L)
    private val upstreamFailed = AtomicBoolean(false)
    private val errorMessage = MutableStateFlow<String?>(null)
    private val manualClockOverride = MutableStateFlow(data.clock.nowMillis())
    private val addSheetHost = AddSheetHostCoordinator(
        onRequestOpened = { req -> req.prefill?.captureHandoff?.let(fullEditHandoff::onSheetOpened) },
        onRequestCancelled = { req, wasSaving -> req.prefill?.captureHandoff?.let { fullEditHandoff.onSheetCancelled(it, wasSaving) } },
        onRequestAbandoned = { req, wasSaving -> req.prefill?.captureHandoff?.let { fullEditHandoff.onSheetAbandoned(it, wasSaving) } },
    )
    val addSheetRequest: StateFlow<AddSheetRequest?> = addSheetHost.request

    private val clockTicker: Flow<Long> = buildMidnightClockTicker(
        nowMillis = { data.clock.nowMillis() },
        zoneId = { data.clock.zoneId() },
    )

    private val nowMsFlow: Flow<Long> = combine(clockTicker, manualClockOverride) { tick, manual ->
        maxOf(tick, manual)
    }

    private val globalFlow: Flow<GlobalSnapshot> = observeGlobalSnapshotFlow(data)

    private val activeLedgerFlow: Flow<Triple<GlobalSnapshot, AppPreferences, Boolean>> = combine(
        globalFlow,
        prefsRepo.state,
        prefsRepo.isLoaded,
        ::Triple,
    )

    private val ledgerScopedFlow: Flow<LedgerScopedSnapshot> =
        observeLedgerScopedSnapshotFlow(activeLedgerFlow, data)

    private val initialUiState = MainUiState(
        isLoaded = false,
        selectedMonth = initialMonth,
        selectedDate = initialToday,
        statsAnchorDate = initialToday,
        today = initialToday,
    )

    val uiState: StateFlow<MainUiState> = buildRecoverableUiStateFlow(
        initialState = initialUiState,
        streamEpoch = streamEpoch,
        errorMessage = errorMessage,
        upstreamFailed = upstreamFailed,
    ) {
        val projector = MainUiStateProjector(data.computeStatsUseCase)
        combine(
            activeLedgerFlow,
            ledgerScopedFlow,
            controls,
            combine(revision, nowMsFlow, ::Pair),
        ) { (global, prefs, prefsLoaded), scoped, ctrl, (rev, nowMs) ->
            projector.project(
                global = global,
                prefs = prefs,
                prefsLoaded = prefsLoaded,
                scoped = scoped,
                ctrl = ctrl,
                rev = rev,
                err = null,
                nowMs = nowMs,
                zone = data.clock.zoneId(),
            )
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = initialUiState,
        )

    fun observeAccountTransactions(accountId: Long): Flow<List<Transaction>> =
        data.transactionRepository.observeByAccount(accountId)

    fun observeAccountDetailTransactions(accountId: Long): Flow<AccountDetailTransactions> =
        observeAccountDetailTransactionsFlow(accountId, data.transactionRepository)

    fun observeMerchantRules(): Flow<List<MerchantRule>> =
        data.merchantRuleRepository.observeAll()

    fun observeTrashedTransactions(): Flow<List<TrashedTransaction>> =
        data.trashedTransactionRepository.observeAll()

    fun openAddSheet(
        editTxId: Long? = null,
        refundOfTxId: Long? = null,
        presetEpochDay: Long? = null,
        prefill: CaptureAddPrefill? = null,
    ) {
        addSheetHost.open(editTxId, refundOfTxId, presetEpochDay, prefill)
    }

    fun dismissAddSheet(
        expectedKey: Long? = null,
        reason: AddSheetDismissReason = AddSheetDismissReason.USER_CANCEL,
    ): Boolean = addSheetHost.dismiss(expectedKey, reason)

    internal fun acquireAddSheetController(req: AddSheetRequest, mainState: MainUiState, zone: ZoneId) =
        addSheetHost.acquireController(req, mainState, zone)

    internal fun isAddSheetRequestActive(key: Long): Boolean = addSheetHost.isRequestActive(key)

    fun onAppLockedChanged(appLocked: Boolean) = fullEditHandoff.onAppLockedChanged(appLocked)

    suspend fun loadEditTransaction(txId: Long): LoadedEditTransaction? =
        withContext(Dispatchers.IO) { loadEditTransactionFromRepo(data.transactionRepository, txId) }

    suspend fun loadRefundOriginal(originalTxId: Long, excludeRefundTxId: Long? = null): LoadedRefundOriginal? =
        withContext(Dispatchers.IO) {
            loadRefundOriginalFromRepo(data.transactionRepository, originalTxId, excludeRefundTxId)
        }

    suspend fun loadLedgerTransactions(ledgerId: Long): List<Transaction> =
        withContext(Dispatchers.IO) { loadLedgerTransactionsFromRepo(data.transactionRepository, ledgerId) }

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

    fun setFilterReviewState(reviewState: TransactionReviewState?) =
        controls.update { it.copy(filterReviewState = reviewState) }

    fun focusPendingReview() {
        val snapshot = uiState.value
        val zone = data.clock.zoneId()
        val startMs = snapshot.selectedMonth.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = snapshot.selectedMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monthTxs = snapshot.allLedgerTransactions.filter { it.occurredAtMs in startMs until endMs }
        val targetMonth = resolvePendingReviewJumpMonth(
            selectedMonth = snapshot.selectedMonth,
            monthTransactions = monthTxs,
            latestPendingReviewMonth = snapshot.latestPendingReviewMonth,
        )
        controls.update { current -> applyPendingReviewFocus(current, targetMonth) }
    }

    fun clearFilters() = controls.update {
        it.copy(
            searchQuery = "",
            filterKind = null,
            filterAccountId = null,
            filterCategoryId = null,
            filterMinCents = null,
            filterMaxCents = null,
            filterReviewState = null,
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

    fun setWeekStartDay(day: WeekStartDay) {
        viewModelScope.launch { prefsRepo.setWeekStartDay(day) }
    }

    fun setMonthBudgetStartDay(day: Int) {
        viewModelScope.launch { prefsRepo.setMonthBudgetStartDay(day) }
    }

    fun saveTransaction(
        draft: TransactionDraft,
        editTransactionId: Long? = null,
        fullEditSave: CaptureFullEditSaveRequest? = null,
        claimedDraft: ClaimedDraftHandle? = null,
        isSheetStillActive: () -> Boolean = { true },
        onResult: (Result<Transaction>) -> Unit = {},
    ) {
        val enteredSave = AtomicBoolean(false)
        val job = launchMutation(onResult) {
            executeSaveTransactionWithDraftSettlement(
                draft = draft,
                editTransactionId = editTransactionId,
                claimedDraft = claimedDraft,
                enteredSave = enteredSave,
                saveBlock = { mutations.saveTransaction(draft, editTransactionId, fullEditSave, isSheetStillActive) },
                isCommittedInDb = { uid -> data.transactionRepository.getByUid(uid) != null },
            )
        }
        if (claimedDraft != null) {
            job.invokeOnCompletion { if (!enteredSave.get()) claimedDraft.release() }
        }
    }

    fun deleteTransactionWithUndo(
        txId: Long,
        onFailure: (Throwable) -> Unit = {},
        onDeleted: (Transaction) -> Unit = {},
    ) = runMutation<Transaction>({ res -> res.onSuccess(onDeleted).onFailure(onFailure) }) {
        mutations.deleteTransactionWithSnapshot(txId)
    }

    fun restoreDeletedTransaction(tx: Transaction, onResult: (Result<Transaction>) -> Unit = {}) =
        runMutation(onResult) { mutations.restoreTransaction(tx) }

    fun deleteTransactionsBatch(ids: Set<Long>, onResult: (Result<Int>) -> Unit = {}) {
        if (ids.isEmpty()) { onResult(Result.success(0)); return }
        runMutation(onResult) { mutations.deleteTransactionsBatch(ids) }
    }

    fun updateTransactionReviewState(
        txId: Long,
        targetState: TransactionReviewState,
        onResult: (Result<Transaction>) -> Unit = {},
    ) = runMutation(onResult) { mutations.updateTransactionReviewState(txId, targetState) }

    fun confirmTransactionsPostedBatch(ids: Set<Long>, onResult: (Result<Int>) -> Unit = {}) {
        if (ids.isEmpty()) { onResult(Result.success(0)); return }
        runMutation(onResult) { mutations.confirmTransactionsPostedBatch(ids) }
    }

    fun reconcileAccount(
        accountId: Long,
        actualBalanceCents: Long,
        mode: ReconcileMode,
        ledgerId: Long? = uiState.value.activeLedger?.id,
        note: String = "余额对账",
        surfaceGlobalError: Boolean = true,
        onResult: (Result<ReconcileResult>) -> Unit = {},
    ) = runMutation(onResult, surfaceGlobalError = surfaceGlobalError) {
        data.reconcileAccountUseCase.reconcile(accountId, actualBalanceCents, mode, ledgerId, note)
    }

    fun saveAccount(account: Account, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveAccount(account) }
    fun restoreAccount(accountId: Long, onResult: (Result<Account>) -> Unit = {}) = runMutation(onResult) { mutations.restoreAccount(accountId) }
    fun deleteOrArchiveAccount(accountId: Long, onResult: (Result<AccountDeleteResult>) -> Unit = {}) = runMutation(onResult) { mutations.deleteOrArchiveAccount(accountId) }
    fun saveCategory(category: Category, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveCategory(category) }
    fun restoreCategory(categoryId: Long, onResult: (Result<Category>) -> Unit = {}) = runMutation(onResult) { mutations.restoreCategory(categoryId) }
    fun deleteCategory(categoryId: Long, onResult: (Result<Boolean>) -> Unit = {}) = runMutation(onResult) { mutations.deleteCategory(categoryId) }
    fun saveLedger(ledger: Ledger, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveLedger(ledger) }
    fun deleteLedger(ledgerId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { mutations.deleteLedger(ledgerId) }
    fun saveBudget(budget: Budget, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveBudget(budget) }
    fun deleteBudget(budgetId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { data.budgetRepository.deleteById(budgetId) }
    fun saveRecurringRule(rule: RecurringRule, onResult: (Result<Long>) -> Unit = {}) = runMutation(onResult) { mutations.saveRecurringRule(rule) }
    fun deleteRecurringRule(ruleId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { mutations.deleteRecurringRule(ruleId) }
    fun toggleRecurringRule(ruleId: Long, enabled: Boolean, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult, surfaceGlobalError = false) { mutations.toggleRecurringRule(ruleId, enabled) }
    fun saveMerchantRule(
        id: Long,
        direction: Direction,
        matchMode: MerchantMatchMode,
        pattern: String,
        categoryId: Long?,
        accountId: Long?,
        surfaceGlobalError: Boolean = true,
        onResult: (Result<Long>) -> Unit = {},
    ) = runMutation(onResult, surfaceGlobalError = surfaceGlobalError) {
        mutations.saveMerchantRule(id, direction, matchMode, pattern, categoryId, accountId)
    }
    fun deleteMerchantRule(ruleId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult) { mutations.deleteMerchantRule(ruleId) }
    fun restoreFromTrash(trashId: Long, onResult: (Result<TrashRestoreResult>) -> Unit = {}) = runMutation(onResult, surfaceGlobalError = false) { mutations.restoreFromTrash(trashId) }
    fun deleteTrashedPermanently(trashId: Long, onResult: (Result<Unit>) -> Unit = {}) = runMutation(onResult, surfaceGlobalError = false) { mutations.deleteTrashedPermanently(trashId) }
    fun emptyTrash(onResult: (Result<Int>) -> Unit = {}) = runMutation(onResult, surfaceGlobalError = false) { mutations.emptyTrash() }
    fun purgeExpiredTrash(onResult: (Result<Int>) -> Unit = {}) = runMutation(onResult, surfaceGlobalError = false) { mutations.purgeExpiredTrash() }
    fun undoImportBatch(batchId: Long, onResult: (Result<ImportUndoSummary>) -> Unit = {}) = runMutation(onResult) { data.importBillsUseCase.undoBatch(batchId) }
    fun clearError() { errorMessage.value = null }

    fun friendlyErrorMessage(error: Throwable): String = mutations.friendlyErrorMessage(error)

    fun refresh() {
        errorMessage.value = null
        manualClockOverride.value = data.clock.nowMillis()
        revision.update { it + 1L }
        if (upstreamFailed.compareAndSet(true, false)) {
            streamEpoch.update { it + 1L }
        }
    }

    private fun <T> runMutation(
        onResult: (Result<T>) -> Unit,
        surfaceGlobalError: Boolean = true,
        block: suspend () -> T,
    ) { launchMutation(onResult, surfaceGlobalError, block) }

    private fun <T> launchMutation(
        onResult: (Result<T>) -> Unit,
        surfaceGlobalError: Boolean = true,
        block: suspend () -> T,
    ): Job = viewModelScope.launch {
        val outcome = try {
            val value = withContext(Dispatchers.IO) { block() }
            revision.update { it + 1L }
            errorMessage.value = null
            if (upstreamFailed.compareAndSet(true, false)) {
                streamEpoch.update { it + 1L }
            }
            Result.success(value)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            if (surfaceGlobalError) {
                errorMessage.value = mutations.friendlyErrorMessage(error)
            }
            Result.failure(error)
        }
        onResult(outcome)
    }

    override fun onCleared() { addSheetHost.clearOnHostCleared(); super.onCleared() }

    /** ViewModelProvider factory requiring no reflection-based DI framework. */
    class Factory(
        private val data: QingJianDataLayer,
        private val prefsRepo: AppPreferencesRepository,
        private val rootHealthy: StateFlow<Boolean?>,
        private val fullEditHandoff: FullEditHandoffBridge = FullEditHandoffBridge.NoOp,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LedgerViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return LedgerViewModel(data, prefsRepo, rootHealthy, fullEditHandoff) as T
        }
    }
}

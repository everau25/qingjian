/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.capture.CaptureFullEditSaveRequest
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.core.bookkeeping.CalcState
import com.evenau25.qingjian.core.bookkeeping.CalculatorEngine
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.FullEditCaptureContext
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.maskMoneyInMessage
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Active modal picker dialog hosted by [AddTransactionSheet]. */
internal enum class ActiveSheetDialog { NONE, ACCOUNT, TO_ACCOUNT, LEDGER, REFUND, DATE, TIME, DISCOUNT }

/** Immutable snapshot of all form, picker, draft, and async-coordination state for [AddTransactionSheet]. */
internal data class AddSheetFormState(
    val editLoadState: EditLoadState,
    val kind: TransactionKind,
    val calcState: CalcState,
    val categoryId: Long?,
    val accountId: Long?,
    val toAccountId: Long?,
    val ledgerId: Long,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val discountCents: Long = 0L,
    val refundAutoFill: RefundAutoFillState,
    val occurredAtMs: Long,
    val timeEdited: Boolean = false,
    val pendingPickedDate: LocalDate? = null,
    val draftBannerVisible: Boolean = false,
    val consumedDraftVersion: Long? = null,
    val claimedDraftVersion: Long? = null,
    val activeDialog: ActiveSheetDialog = ActiveSheetDialog.NONE,
    val validationError: String? = null,
    val saving: Boolean = false,
    val skipDraftSaveOnDispose: Boolean = false,
    val refundSelectionEpoch: Long = 0L,
    val ledgerTxsReloadSeq: Long = 0L,
    val categoryEdited: Boolean = false,
    val accountEdited: Boolean = false,
    val editReviewStateOverride: TransactionReviewState? = null,
    val activePrefill: CaptureAddPrefill? = null,
    val continuedAfterKeepOpen: Boolean = false,
    val resolvedRefundOrigId: Long? = null,
    val resolvedRefundOrigEpoch: Long = -1L,
) {
    val loadedEdit: LoadedEditTransaction? get() = (editLoadState as? EditLoadState.Loaded)?.data
    val editingTx: Transaction? get() = loadedEdit?.transaction
    val effectiveEditReviewState: TransactionReviewState?
        get() = editingTx?.let { editReviewStateOverride ?: it.reviewState }

    fun toSavedAddDraft(): SavedAddDraft = SavedAddDraft(
        kind = kind, amountCents = calcState.valueCents ?: 0L, categoryId = categoryId,
        accountId = accountId, toAccountId = toAccountId, ledgerId = ledgerId.takeIf { it > 0L },
        refundOfId = if (kind == TransactionKind.REFUND) refundOfId else null,
        merchant = if (kind == TransactionKind.TRANSFER) "" else merchant.trim(), note = note.trim(),
        occurredAtMs = occurredAtMs, discountCents = if (kind == TransactionKind.EXPENSE) discountCents else 0L,
    )
}

/** Pure outcome of preparing a transaction submission from [AddSheetStateController]. */
internal sealed interface AddSheetSubmitDecision {
    data object Ignored : AddSheetSubmitDecision
    data object EvaluatedPendingOperator : AddSheetSubmitDecision
    data class ValidationFailed(val message: String) : AddSheetSubmitDecision
    data class ReadyToSave(
        val draft: TransactionDraft,
        val editTxId: Long?,
        val fullEditSave: CaptureFullEditSaveRequest? = null,
    ) : AddSheetSubmitDecision
}

/**
 * Pure-Kotlin form state controller for [AddTransactionSheet] (zero Compose/Android imports).
 * Owns [CalculatorEngine] and all synchronous form transitions so Compose only renders [state]
 * and drives async IO/lifecycle effects.
 */
internal class AddSheetStateController private constructor(
    val request: AddSheetRequest,
    private val engine: CalculatorEngine,
    initialState: AddSheetFormState,
    private val draftStorage: AddSheetDraftStorage,
    private var stateObserver: (AddSheetFormState) -> Unit,
) {
    val isEditRequest: Boolean get() = request.editTxId != null

    var state: AddSheetFormState = initialState
        private set

    fun setStateObserver(observer: (AddSheetFormState) -> Unit) { stateObserver = observer }

    fun clearStateObserver() { stateObserver = {} }

    fun needsEditLoad(targetId: Long): Boolean {
        if (request.editTxId != targetId) return false
        val current = state.editLoadState
        return !(current is EditLoadState.Loaded && current.data.transaction.id == targetId)
    }

    fun markEditLoading(targetId: Long) {
        if (needsEditLoad(targetId)) update { it.copy(editLoadState = EditLoadState.Loading(targetId)) }
    }

    fun onEditLoaded(targetId: Long, loaded: LoadedEditTransaction?) {
        if (request.editTxId != targetId) return
        if (loaded == null || loaded.transaction.id != targetId) {
            update { it.copy(editLoadState = EditLoadState.NotFound(targetId)) }
            return
        }
        val tx = loaded.transaction
        val nextCalc = engine.reset(tx.amountCents)
        update { it.copy(
            editLoadState = EditLoadState.Loaded(loaded), kind = tx.type, calcState = nextCalc,
            categoryId = tx.categoryId, accountId = tx.accountId, toAccountId = tx.toAccountId,
            ledgerId = tx.ledgerId, refundOfId = tx.refundOfId, merchant = tx.merchant, note = tx.note,
            discountCents = if (tx.type == TransactionKind.EXPENSE) tx.discountCents.coerceAtLeast(0L) else 0L,
            refundAutoFill = initialRefundAutoFillState(loaded.refundOriginal, tx.merchant, tx.note),
            occurredAtMs = tx.occurredAtMs, timeEdited = false, categoryEdited = false,
            accountEdited = false, editReviewStateOverride = null, validationError = null,
            resolvedRefundOrigId = null, resolvedRefundOrigEpoch = -1L,
        ) }
    }

    fun syncInitialLedgerIfUnset(activeLedgerId: Long?, firstLedgerId: Long?) {
        if (isEditRequest || state.ledgerId > 0L) return
        val nextLedgerId = activeLedgerId ?: firstLedgerId ?: 0L
        if (nextLedgerId != state.ledgerId) update { it.copy(ledgerId = nextLedgerId) }
    }

    fun onRefundOriginalResolved(loaded: LoadedRefundOriginal, categoriesById: Map<Long, Category>) {
        val cur = state
        if (cur.resolvedRefundOrigId == loaded.original.id && cur.resolvedRefundOrigEpoch == cur.refundSelectionEpoch) {
            if (cur.validationError == LOADING_REFUND_ORIG_ERROR) {
                update { it.copy(validationError = null) }
            }
            return
        }
        val m = mergeAsyncLoadedRefundOriginal(
            loaded, isEditRequest, cur.activePrefill != null, cur.categoryId, cur.accountId,
            cur.merchant, cur.note, cur.refundAutoFill, cur.calcState.valueCents,
            cur.categoryEdited, cur.accountEdited, categoriesById,
        )
        val nextCalc = m.amountCentsToReset?.let { engine.reset(it) } ?: cur.calcState
        val nextErr = if (cur.validationError == LOADING_REFUND_ORIG_ERROR) null else cur.validationError
        update { it.copy(
            ledgerId = m.ledgerId, categoryId = m.categoryId, accountId = m.accountId,
            merchant = m.merchant, refundAutoFill = m.refundAutoFill, calcState = nextCalc, validationError = nextErr,
            resolvedRefundOrigId = loaded.original.id, resolvedRefundOrigEpoch = cur.refundSelectionEpoch,
        ) }
    }

    fun onSelectKind(
        nextKind: TransactionKind, selectedRefundOrig: Transaction?,
        categoriesById: Map<Long, Category>, activeCategories: List<Category>,
        activeAccounts: List<Account> = emptyList(),
    ) {
        val cur = state
        if (nextKind == cur.kind) return
        val bumpEpoch = cur.kind == TransactionKind.REFUND || nextKind == TransactionKind.REFUND
        val nextCatId = resolveCategoryIdAfterKindSwitch(
            nextKind, cur.categoryId, cur.refundOfId, selectedRefundOrig, categoriesById, activeCategories,
        )
        val nextToAccountId = if (nextKind == TransactionKind.TRANSFER &&
            (cur.toAccountId == null || cur.toAccountId == cur.accountId)
        ) {
            activeAccounts.firstOrNull { !it.isArchived && it.id != cur.accountId }?.id
        } else {
            cur.toAccountId
        }
        update { it.copy(
            kind = nextKind, categoryId = nextCatId, toAccountId = nextToAccountId,
            discountCents = if (nextKind == TransactionKind.EXPENSE) it.discountCents else 0L,
            validationError = null,
            refundSelectionEpoch = if (bumpEpoch) it.refundSelectionEpoch + 1L else it.refundSelectionEpoch,
        ) }
    }

    fun onClearDraftBanner() {
        if (state.saving) return
        state.consumedDraftVersion?.let(draftStorage::clearIfVersion)
        val nextCalc = engine.reset(0L)
        update { it.copy(
            calcState = nextCalc, merchant = "", note = "", discountCents = 0L, refundOfId = null,
            refundSelectionEpoch = it.refundSelectionEpoch + 1L,
            refundAutoFill = RefundAutoFillState(), draftBannerVisible = false,
            consumedDraftVersion = null, claimedDraftVersion = null,
        ) }
    }

    fun onSelectCategory(categoryId: Long) = update { it.copy(categoryId = categoryId, categoryEdited = true) }
    fun onSwapTransferAccounts() = update { it.copy(accountId = it.toAccountId, toAccountId = it.accountId, accountEdited = true) }
    fun onMerchantChange(value: String) = update { it.copy(merchant = value) }
    fun onNoteChange(value: String) = update { it.copy(note = value) }
    fun onDiscountConfirmed(cents: Long) = update {
        it.copy(
            discountCents = if (it.kind == TransactionKind.EXPENSE) cents.coerceAtLeast(0L) else 0L,
            validationError = null,
            activeDialog = ActiveSheetDialog.NONE,
        )
    }
    fun onClearDiscount() = update { it.copy(discountCents = 0L, validationError = null) }
    fun onToggleEditReviewState(target: TransactionReviewState) = update {
        if (it.editingTx == null) it else it.copy(editReviewStateOverride = target, validationError = null)
    }
    fun openDialog(dialog: ActiveSheetDialog) = update { it.copy(activeDialog = dialog) }
    fun dismissDialog() = update { it.copy(activeDialog = ActiveSheetDialog.NONE) }
    fun onDatePicked(date: LocalDate) = update { it.copy(pendingPickedDate = date, activeDialog = ActiveSheetDialog.TIME) }
    fun onSelectAccount(accountId: Long) = update { it.copy(accountId = accountId, accountEdited = true, validationError = null, activeDialog = ActiveSheetDialog.NONE) }
    fun onSelectToAccount(toAccountId: Long) = update { it.copy(toAccountId = toAccountId, validationError = null, activeDialog = ActiveSheetDialog.NONE) }
    fun onTimeSettled(nextOccurredAtMs: Long) = update {
        it.copy(timeEdited = it.timeEdited || nextOccurredAtMs != it.occurredAtMs, occurredAtMs = nextOccurredAtMs, activeDialog = ActiveSheetDialog.NONE)
    }

    fun onCalcKey(key: CalcKey) {
        val nextCalc = engine.press(key)
        update { it.copy(calcState = nextCalc, validationError = nextCalc.error) }
    }

    fun onSelectLedger(pickedLedgerId: Long, selectedRefundOrig: Transaction?) {
        val cur = state
        val sw = applyLedgerSwitchForRefund(cur.ledgerId, pickedLedgerId, cur.kind, cur.refundOfId, selectedRefundOrig)
        update { it.copy(
            ledgerId = sw.ledgerId,
            refundOfId = if (sw.clearedRefundLink) null else it.refundOfId,
            refundSelectionEpoch = if (sw.clearedRefundLink) it.refundSelectionEpoch + 1L else it.refundSelectionEpoch,
            validationError = if (sw.clearedRefundLink) null else it.validationError,
            activeDialog = ActiveSheetDialog.NONE,
        ) }
    }

    fun onSelectRefundOriginal(orig: Transaction, remainingCents: Long) {
        val cur = state
        val u = applyRefundOriginalSelection(orig, cur.merchant, cur.note, cur.refundAutoFill)
        val nextCalc = if ((cur.calcState.valueCents ?: 0L) <= 0L) engine.reset(remainingCents) else cur.calcState
        update { it.copy(
            refundSelectionEpoch = it.refundSelectionEpoch + 1L, refundOfId = orig.id, ledgerId = u.ledgerId,
            categoryId = orig.categoryId, accountId = orig.accountId, merchant = u.merchant, note = u.note,
            refundAutoFill = u.autoFillState, validationError = null, calcState = nextCalc, activeDialog = ActiveSheetDialog.NONE,
        ) }
    }

    fun prepareSubmit(
        selectedRefundOrig: Transaction? = null, effectiveLedgerTxs: List<Transaction> = emptyList(),
        loadedRefundOriginal: LoadedRefundOriginal? = null, isLoadingRefundOrig: Boolean = false,
        privacyMask: Boolean = false, categoriesById: Map<Long, Category> = emptyMap(),
        newUidProvider: () -> String = { UUID.randomUUID().toString() },
    ): AddSheetSubmitDecision {
        val cur = state
        if (!canSubmitAddSheet(request, cur.editLoadState, cur.saving)) return AddSheetSubmitDecision.Ignored
        if (cur.calcState.hasPendingOperator) {
            val existingErr = cur.calcState.error
            if (existingErr != null) {
                update { it.copy(validationError = existingErr) }
                return AddSheetSubmitDecision.ValidationFailed(existingErr)
            }
            val evaluated = engine.press(CalcKey.EQUALS)
            update { it.copy(calcState = evaluated, validationError = evaluated.error) }
            val evalErr = evaluated.error
            return if (evalErr != null) {
                AddSheetSubmitDecision.ValidationFailed(evalErr)
            } else {
                AddSheetSubmitDecision.EvaluatedPendingOperator
            }
        }
        val cents = cur.calcState.valueCents ?: 0L
        val err = validateAddSheetDraft(
            cents, cur.ledgerId, cur.kind, cur.accountId, cur.toAccountId, selectedRefundOrig,
            effectiveLedgerTxs, cur.loadedEdit, cur.calcState.error, privacyMask,
            loadedRefundOriginal, isLoadingRefundOrig, cur.activePrefill, cur.discountCents,
            cur.editReviewStateOverride,
        )
        if (err != null) {
            update { it.copy(validationError = err) }
            return AddSheetSubmitDecision.ValidationFailed(err)
        }
        val draft = buildAddSheetTransactionDraft(
            editingTx = cur.editingTx, ledgerId = cur.ledgerId, kind = cur.kind, amountCents = cents,
            categoryId = cur.categoryId, accountId = cur.accountId, toAccountId = cur.toAccountId,
            refundOfId = cur.refundOfId, merchantInput = cur.merchant, noteInput = cur.note,
            occurredAtMs = cur.occurredAtMs, timeWasEditedByUser = cur.timeEdited, prefill = cur.activePrefill,
            refundOrig = selectedRefundOrig, categoriesById = categoriesById,
            discountCents = cur.discountCents, editReviewStateOverride = cur.editReviewStateOverride,
            newUidProvider = newUidProvider,
        )
        val fullEditSave = if (cur.editingTx == null) {
            cur.activePrefill?.captureHandoff?.let { handoff ->
                val origin = handoff.originCandidate
                CaptureFullEditSaveRequest(
                    handoff = handoff,
                    context = FullEditCaptureContext(
                        originCandidate = origin,
                        userEditedAmount = draft.amountCents != origin.amountCents,
                        userEditedAccount = cur.accountEdited || cur.activePrefill.accountId != origin.accountId,
                        userEditedMerchant = cur.merchant.trim() != origin.merchant.trim(),
                        userEditedType = draft.type != origin.type,
                        userEditedTime = cur.timeEdited || draft.occurredAtMs != origin.occurredAtMs,
                    ),
                )
            }
        } else {
            null
        }
        val claimedVersion = cur.consumedDraftVersion?.takeIf(draftStorage::claimForCommit)
        update { it.copy(saving = true, validationError = null, claimedDraftVersion = claimedVersion) }
        return AddSheetSubmitDecision.ReadyToSave(
            draft = draft,
            editTxId = cur.editingTx?.id,
            fullEditSave = fullEditSave,
        )
    }

    /**
     * Applies async save outcome; returns `true` only when the save succeeded with `keepOpen = false`
     * while this request is still active ([isRequestActive]). Only retires the exact draft version
     * consumed by this standalone manual sheet (never clearing unrelated or newer drafts).
     */
    fun onSaveResult(
        result: Result<Transaction>,
        keepOpen: Boolean,
        privacyMask: Boolean,
        isRequestActive: Boolean = true,
    ): Boolean = result.fold(
        onSuccess = {
            val claimedVersion = state.claimedDraftVersion
            if (claimedVersion != null) {
                draftStorage.commitClaim(claimedVersion)
            } else {
                state.consumedDraftVersion?.let(draftStorage::clearIfVersion)
            }
            if (!isRequestActive) {
                update {
                    it.copy(
                        saving = false,
                        skipDraftSaveOnDispose = true,
                        consumedDraftVersion = null,
                        claimedDraftVersion = null,
                        draftBannerVisible = false,
                        activePrefill = null,
                    )
                }
                return@fold false
            }
            if (!keepOpen) {
                update {
                    it.copy(
                        saving = false,
                        skipDraftSaveOnDispose = true,
                        consumedDraftVersion = null,
                        claimedDraftVersion = null,
                        draftBannerVisible = false,
                    )
                }
                return@fold true
            }
            val r = resolveKeepOpenReset(state.kind, state.refundSelectionEpoch, state.ledgerTxsReloadSeq)
            val nextCalc = engine.reset(0L)
            update {
                it.copy(
                    saving = false,
                    calcState = nextCalc,
                    merchant = "",
                    note = "",
                    discountCents = 0L,
                    refundOfId = r.refundOfId,
                    refundSelectionEpoch = r.refundSelectionEpoch,
                    ledgerTxsReloadSeq = r.ledgerTxsReloadSeq,
                    refundAutoFill = r.refundAutoFill,
                    draftBannerVisible = false,
                    consumedDraftVersion = null,
                    claimedDraftVersion = null,
                    categoryEdited = false,
                    accountEdited = false,
                    activePrefill = null,
                    continuedAfterKeepOpen = true,
                    resolvedRefundOrigId = null,
                    resolvedRefundOrigEpoch = -1L,
                )
            }
            false
        },
        onFailure = { err ->
            state.claimedDraftVersion?.let(draftStorage::releaseClaim)
            if (!isRequestActive) {
                update { it.copy(saving = false, claimedDraftVersion = null) }
                return@fold false
            }
            update {
                it.copy(
                    saving = false,
                    claimedDraftVersion = null,
                    validationError = maskMoneyInMessage(err.message ?: "保存失败，请检查输入", privacyMask),
                )
            }
            false
        },
    )

    /** Explicitly settles sheet closure, saving a non-empty plain new draft once without double-saving on dispose. */
    fun closeWithDraftCheck(): Boolean {
        val cur = state
        update { it.copy(skipDraftSaveOnDispose = true) }
        if (!canPersistAddSheetDraft(request, cur.continuedAfterKeepOpen) || cur.saving) return false
        val draft = cur.toSavedAddDraft()
        if (shouldRestoreSavedDraft(request)) {
            if (draft.hasContent) {
                draftStorage.save(draft)
                update { it.copy(consumedDraftVersion = null) }
                return true
            }
            cur.consumedDraftVersion?.let(draftStorage::clearIfVersion)
            update { it.copy(consumedDraftVersion = null) }
            return false
        }
        if (!draft.hasContent) return false
        return draftStorage.saveIfAbsent(draft) != null
    }

    /**
     * Persists an unsettled non-empty plain new draft when the sheet actually closes (idempotent).
     * When [retainInSession] is `true` (e.g. rotation / theme toggle / app-lock while the request
     * remains active in ViewModel), the cached controller keeps edits alive without touching [AddDraftStore].
     */
    fun onDispose(retainInSession: Boolean = false) {
        if (retainInSession) return
        val cur = state
        update { it.copy(skipDraftSaveOnDispose = true) }
        if (!canPersistAddSheetDraft(request, cur.continuedAfterKeepOpen)) return
        val draft = cur.toSavedAddDraft()
        if (!shouldPersistDraftOnDispose(isEditRequest, cur.saving, cur.skipDraftSaveOnDispose, draft)) return
        if (shouldRestoreSavedDraft(request)) {
            draftStorage.save(draft)
            update { it.copy(consumedDraftVersion = null) }
        } else {
            draftStorage.saveIfAbsent(draft)
        }
    }

    private fun update(transform: (AddSheetFormState) -> AddSheetFormState) {
        val next = transform(state)
        if (next == state) return
        state = next
        stateObserver(next)
    }

    companion object {
        fun create(
            request: AddSheetRequest, mainState: MainUiState, zoneId: ZoneId,
            nowMs: Long = System.currentTimeMillis(), draftStorage: AddSheetDraftStorage = AddDraftStore,
            onStateChanged: (AddSheetFormState) -> Unit = {},
        ): AddSheetStateController {
            val editLoadState = initialEditLoadState(request.editTxId, mainState.allLedgerTransactions)
            val loadedEdit = (editLoadState as? EditLoadState.Loaded)?.data
            val editingTx = loadedEdit?.transaction
            val initialRefundOrig = loadedEdit?.refundOriginal
                ?: (editingTx?.refundOfId ?: request.refundOfTxId ?: request.prefill?.refundOfId)
                    ?.let { id -> mainState.allLedgerTransactions.firstOrNull { it.id == id } }
            val restoredEntry = if (shouldRestoreSavedDraft(request)) draftStorage.peekVersioned() else null
            val restoredDraft = restoredEntry?.draft
            val init = resolveInitialAddSheetForm(request, mainState, editingTx, initialRefundOrig, restoredDraft, zoneId, nowMs)
            val engine = CalculatorEngine(init.amountCents)
            val initialState = AddSheetFormState(
                editLoadState = editLoadState, kind = init.kind, calcState = engine.state,
                categoryId = init.categoryId, accountId = init.accountId, toAccountId = init.toAccountId,
                ledgerId = init.ledgerId, refundOfId = init.refundOfId, merchant = init.merchant, note = init.note,
                discountCents = init.discountCents, refundAutoFill = init.refundAutoFill, occurredAtMs = init.occurredAtMs,
                draftBannerVisible = restoredDraft != null, consumedDraftVersion = restoredEntry?.version,
                categoryEdited = restoredDraft != null, accountEdited = restoredDraft != null,
                activePrefill = request.prefill,
            )
            return AddSheetStateController(request, engine, initialState, draftStorage, onStateChanged)
        }
    }
}

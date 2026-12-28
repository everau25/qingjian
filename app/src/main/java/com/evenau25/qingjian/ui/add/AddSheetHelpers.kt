/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.formatDisplayMoney
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Request payload opening [AddTransactionSheet]. */
@Immutable
data class AddSheetRequest(
    val key: Long,
    val editTxId: Long? = null,
    val refundOfTxId: Long? = null,
    val presetEpochDay: Long? = null,
    val prefill: CaptureAddPrefill? = null,
)

/** Transient in-memory draft retained when the user closes a non-empty new-entry sheet. */
@Immutable
data class SavedAddDraft(
    val kind: TransactionKind,
    val amountCents: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val toAccountId: Long?,
    val ledgerId: Long?,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val occurredAtMs: Long,
    val discountCents: Long = 0L,
) {
    val hasContent: Boolean
        get() = amountCents > 0L || discountCents > 0L || merchant.isNotBlank() || note.isNotBlank() || refundOfId != null
}

/** Process-local draft holder (never touches disk during composition, never used in edit mode). */
object AddDraftStore : AddSheetDraftStorage {
    @Volatile
    private var cached: SavedAddDraft? = null

    override fun peek(): SavedAddDraft? = cached?.takeIf { it.hasContent }

    override fun save(draft: SavedAddDraft?) {
        cached = draft?.takeIf { it.hasContent }
    }

    override fun clear() {
        cached = null
    }
}

private val DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM月dd日 HH:mm", Locale.CHINA)
private val SHORT_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

internal fun formatAddSheetTimestamp(epochMs: Long, today: LocalDate, zoneId: ZoneId): String {
    val ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneId)
    val date = ldt.toLocalDate()
    val timeStr = String.format(Locale.ROOT, "%02d:%02d", ldt.hour, ldt.minute)
    return when (date) {
        today -> "今天 $timeStr"
        today.minusDays(1) -> "昨天 $timeStr"
        else -> ldt.format(DATE_TIME_FMT)
    }
}

internal fun formatShortTxTime(epochMs: Long, zoneId: ZoneId): String =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneId).format(SHORT_DATE_FMT)

internal fun combineDateAndTime(date: LocalDate, hour: Int, minute: Int, zoneId: ZoneId): Long =
    LocalDateTime.of(date, LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59)))
        .atZone(zoneId)
        .toInstant()
        .toEpochMilli()

/** Cross-ledger transaction snapshot loaded by ID for edit mode (including linked refund parent). */
@Immutable
data class LoadedEditTransaction(
    val transaction: Transaction,
    val refundOriginal: Transaction? = null,
    val refundOriginalOtherRefundsCents: Long = 0L,
)

/** Loading lifecycle for [AddTransactionSheet] edit requests (`request.editTxId != null`). */
internal sealed interface EditLoadState {
    data object NotEditing : EditLoadState
    data class Loading(val editTxId: Long) : EditLoadState
    data class Loaded(val data: LoadedEditTransaction) : EditLoadState
    data class NotFound(val editTxId: Long) : EditLoadState
}

internal suspend fun loadEditTransactionFromRepo(
    txRepo: TransactionRepositoryPort,
    txId: Long,
): LoadedEditTransaction? {
    val tx = txRepo.getById(txId) ?: return null
    val orig = tx.refundOfId?.let { txRepo.getById(it) }
    val otherRefunds = orig?.let { parent ->
        txRepo.getLinkedRefunds(parent.id)
            .asSequence()
            .filter { it.id != tx.id }
            .sumOf { it.amountCents }
    } ?: 0L
    return LoadedEditTransaction(
        transaction = tx,
        refundOriginal = orig,
        refundOriginalOtherRefundsCents = otherRefunds,
    )
}

internal fun initialEditLoadState(
    editTxId: Long?,
    inMemoryTxs: List<Transaction>,
): EditLoadState {
    if (editTxId == null) return EditLoadState.NotEditing
    val cached = inMemoryTxs.firstOrNull { it.id == editTxId } ?: return EditLoadState.Loading(editTxId)
    val origId = cached.refundOfId
    if (origId == null) {
        return EditLoadState.Loaded(LoadedEditTransaction(transaction = cached))
    }
    val orig = inMemoryTxs.firstOrNull { it.id == origId } ?: return EditLoadState.Loading(editTxId)
    val otherRefunds = inMemoryTxs
        .asSequence()
        .filter { it.type == TransactionKind.REFUND && it.refundOfId == orig.id && it.id != cached.id }
        .sumOf { it.amountCents }
    return EditLoadState.Loaded(
        LoadedEditTransaction(
            transaction = cached,
            refundOriginal = orig,
            refundOriginalOtherRefundsCents = otherRefunds,
        ),
    )
}

internal fun shouldRestoreSavedDraft(request: AddSheetRequest): Boolean =
    request.editTxId == null &&
        request.refundOfTxId == null &&
        request.prefill == null &&
        request.presetEpochDay == null

internal fun shouldPersistDraftOnDispose(
    isEditRequest: Boolean,
    isSaving: Boolean,
    explicitlySettled: Boolean,
    draft: SavedAddDraft,
): Boolean = !isEditRequest && !isSaving && !explicitlySettled && draft.hasContent

internal fun canSubmitAddSheet(
    request: AddSheetRequest,
    editLoadState: EditLoadState,
    isSaving: Boolean,
): Boolean {
    if (isSaving) return false
    val targetEditId = request.editTxId ?: return true
    return editLoadState is EditLoadState.Loaded && editLoadState.data.transaction.id == targetEditId
}

/**
 * Resolves the effective [TransactionReviewState] for [AddTransactionSheet] validation and save:
 * - Edit mode (`editingTx != null`) preserves `editingTx.reviewState` verbatim (`BUG-023b`).
 * - Overlay full-edit handoff (`prefill != null`) of an auto-captured `REVIEW` refund stays `REVIEW`
 *   only while still linked to that same `REVIEW` original expense (`REG-16`); switching to a `POSTED`
 *   original expense or any non-`REFUND` kind falls back to `POSTED`.
 * - Pure manual entries (`editingTx == null && prefill == null`) always target `POSTED` (`BUG-003`).
 */
internal fun resolveAddSheetReviewState(
    editingTx: Transaction?,
    prefill: CaptureAddPrefill?,
    kind: TransactionKind,
    refundOrig: Transaction?,
    editReviewStateOverride: TransactionReviewState? = null,
): TransactionReviewState = when {
    editingTx != null -> editReviewStateOverride ?: editingTx.reviewState
    prefill != null &&
        prefill.reviewState == TransactionReviewState.REVIEW &&
        kind == TransactionKind.REFUND &&
        refundOrig != null &&
        refundOrig.reviewState == TransactionReviewState.REVIEW &&
        prefill.refundOfId == refundOrig.id -> TransactionReviewState.REVIEW
    else -> TransactionReviewState.POSTED
}

internal fun validateAddSheetDraft(
    cents: Long,
    ledgerId: Long,
    kind: TransactionKind,
    accountId: Long?,
    toAccountId: Long?,
    refundOrig: Transaction?,
    allTxs: List<Transaction>,
    loadedEdit: LoadedEditTransaction?,
    calcError: String?,
    privacyMask: Boolean = false,
    loadedRefundOriginal: LoadedRefundOriginal? = null,
    isLoadingRefundOrig: Boolean = false,
    prefill: CaptureAddPrefill? = null,
    discountCents: Long = 0L,
    editReviewStateOverride: TransactionReviewState? = null,
): String? {
    val editingTx = loadedEdit?.transaction
    val targetReviewState = resolveAddSheetReviewState(
        editingTx = editingTx,
        prefill = prefill,
        kind = kind,
        refundOrig = refundOrig,
        editReviewStateOverride = editReviewStateOverride,
    )
    val discountErr = if (cents in 1L..Money.MAX_CENTS) {
        runCatching { BookkeepingMath.validateDiscountCents(kind, cents, discountCents) }
            .exceptionOrNull()?.message
    } else {
        null
    }
    val hasPostedLinkedRefund = editingTx != null &&
        editingTx.type == TransactionKind.EXPENSE &&
        allTxs.any {
            it.type == TransactionKind.REFUND &&
                it.refundOfId == editingTx.id &&
                it.reviewState == TransactionReviewState.POSTED
        }
    return when {
        cents !in 1L..Money.MAX_CENTS -> calcError ?: "请输入大于 0 的金额"
        discountErr != null -> discountErr
        ledgerId <= 0L -> "账本尚未就绪，请稍候重试"
        hasPostedLinkedRefund && targetReviewState == TransactionReviewState.REVIEW ->
            "存在已入账关联退款的支出不可降级为待核对"
        kind == TransactionKind.TRANSFER && (accountId == null || toAccountId == null) -> "转账请选择转出与转入账户"
        kind == TransactionKind.TRANSFER && accountId == toAccountId -> "转出账户与转入账户不能相同"
        kind == TransactionKind.REFUND && isLoadingRefundOrig && refundOrig == null -> LOADING_REFUND_ORIG_ERROR
        kind == TransactionKind.REFUND && refundOrig == null -> "退款必须关联一笔原支出账单"
        kind == TransactionKind.REFUND && refundOrig != null && refundOrig.ledgerId != ledgerId ->
            "退款必须与原支出属于同一账本"
        kind == TransactionKind.REFUND &&
            refundOrig != null &&
            refundOrig.reviewState == TransactionReviewState.REVIEW &&
            targetReviewState == TransactionReviewState.POSTED ->
            "待核对的原支出不可关联已入账退款"
        kind == TransactionKind.REFUND && refundOrig != null -> {
            val remain = resolveRemainingRefundableForEdit(refundOrig, allTxs, loadedEdit, loadedRefundOriginal)
            if (cents > remain) {
                "退款金额超过还可退余额（${formatDisplayMoney(remain, privacyMask, includeSymbol = true)}）"
            } else {
                null
            }
        }
        else -> null
    }
}

internal fun defaultCategoryForKind(kind: TransactionKind, categories: List<Category>): Category? {
    val dir = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
    return categories.firstOrNull { !it.isArchived && it.direction == dir }
}

/** Resolves an account by [accountId] across ALL accounts (including archived historical accounts). */
internal fun resolveAccountById(
    accountId: Long?,
    accountsById: Map<Long, Account>,
    allAccounts: List<Account> = emptyList(),
): Account? {
    if (accountId == null) return null
    return accountsById[accountId] ?: allAccounts.firstOrNull { it.id == accountId }
}

/** Formats an account display name for [AddTransactionSheet], annotating archived accounts clearly. */
internal fun formatAddSheetAccountLabel(
    account: Account?,
    fallback: String,
): String = when {
    account == null -> fallback
    account.isArchived -> "${account.name}（已归档）"
    else -> account.name
}

/**
 * Returns accounts shown in [AccountPickerDialog]: all active accounts, plus the currently bound
 * archived account (if any) so editing historical transactions stays inspectable without exposing
 * unrelated archived accounts for new entries.
 */
internal fun selectableAddSheetAccounts(
    allAccounts: List<Account>,
    selectedAccountId: Long?,
): List<Account> {
    val active = allAccounts.filterNot { it.isArchived }
    val selectedArchived = selectedAccountId
        ?.let { id -> allAccounts.firstOrNull { it.id == id && it.isArchived } }
    return if (selectedArchived != null) active + selectedArchived else active
}

/** Initial field values computed once per [AddSheetRequest.key] when opening [AddTransactionSheet]. */
@Immutable
internal data class InitialAddSheetForm(
    val kind: TransactionKind,
    val amountCents: Long,
    val occurredAtMs: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val toAccountId: Long?,
    val ledgerId: Long,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val refundAutoFill: RefundAutoFillState,
    val discountCents: Long = 0L,
)

internal fun resolveInitialAddSheetForm(
    request: AddSheetRequest,
    state: MainUiState,
    editingTx: Transaction?,
    initialRefundOrig: Transaction?,
    restoredDraft: SavedAddDraft?,
    zoneId: ZoneId,
    nowMs: Long,
): InitialAddSheetForm {
    val isEditRequest = request.editTxId != null
    val kind = editingTx?.type ?: request.prefill?.type
        ?: if (request.refundOfTxId != null) TransactionKind.REFUND else restoredDraft?.kind ?: TransactionKind.EXPENSE
    val effectiveInitialRefundOrig = if (kind == TransactionKind.REFUND) initialRefundOrig else null
    val amountCents = editingTx?.amountCents ?: request.prefill?.amountCents
        ?: if (effectiveInitialRefundOrig != null && request.refundOfTxId != null) {
            remainingRefundableCents(effectiveInitialRefundOrig, state.allLedgerTransactions, null)
        } else {
            restoredDraft?.amountCents ?: 0L
        }
    val occurredAtMs = editingTx?.occurredAtMs ?: request.prefill?.occurredAtMs
        ?: request.presetEpochDay?.let { day ->
            val nowTime = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalTime()
            combineDateAndTime(LocalDate.ofEpochDay(day), nowTime.hour, nowTime.minute, zoneId)
        } ?: restoredDraft?.occurredAtMs ?: nowMs
    val categoryMap = state.categoriesById.ifEmpty { (state.allCategories.ifEmpty { state.categories }).associateBy { it.id } }
    val accountMap = state.accountsById.ifEmpty { (state.allAccounts.ifEmpty { state.accounts }).associateBy { it.id } }
    val draftCatId = restoredDraft?.categoryId?.takeIf { id ->
        val cat = categoryMap[id] ?: return@takeIf false
        !cat.isArchived && (
            (kind == TransactionKind.INCOME && cat.direction == Direction.INCOME) ||
                ((kind == TransactionKind.EXPENSE || kind == TransactionKind.REFUND) && cat.direction == Direction.EXPENSE)
            )
    }
    val rawCategoryId = editingTx?.categoryId ?: request.prefill?.categoryId ?: effectiveInitialRefundOrig?.categoryId
        ?: draftCatId ?: defaultCategoryForKind(kind, state.categories)?.id
    val categoryId = if (kind == TransactionKind.REFUND) {
        resolveRefundCategoryId(rawCategoryId, effectiveInitialRefundOrig, categoryMap)
            ?: defaultCategoryForKind(kind, state.categories)?.id
    } else {
        rawCategoryId
    }
    val draftAccId = restoredDraft?.accountId?.takeIf { id -> accountMap[id]?.isArchived == false }
    val draftToAccId = restoredDraft?.toAccountId?.takeIf { id -> accountMap[id]?.isArchived == false }
    val accountId = editingTx?.accountId ?: request.prefill?.accountId ?: effectiveInitialRefundOrig?.accountId
        ?: draftAccId ?: state.accounts.firstOrNull()?.id
    val toAccountId = editingTx?.toAccountId ?: draftToAccId
        ?: state.accounts.firstOrNull { it.id != accountId }?.id ?: state.accounts.getOrNull(1)?.id
    val draftLedgerId = restoredDraft?.ledgerId?.takeIf { id -> state.ledgers.any { it.id == id } }
    val ledgerId = if (isEditRequest) {
        editingTx?.ledgerId ?: 0L
    } else {
        effectiveInitialRefundOrig?.ledgerId?.takeIf { it > 0L }
            ?: request.prefill?.ledgerId?.takeIf { it > 0L }
            ?: draftLedgerId
            ?: state.activeLedger?.id ?: state.ledgers.firstOrNull()?.id ?: 0L
    }
    val refundOfId = if (kind == TransactionKind.REFUND) {
        editingTx?.refundOfId ?: request.prefill?.refundOfId ?: request.refundOfTxId ?: restoredDraft?.refundOfId
    } else {
        null
    }
    val merchant = editingTx?.merchant ?: request.prefill?.merchant ?: effectiveInitialRefundOrig?.merchant?.trim() ?: restoredDraft?.merchant ?: ""
    val note = editingTx?.note ?: request.prefill?.note ?: restoredDraft?.note ?: ""
    val discountCents = if (kind == TransactionKind.EXPENSE) {
        (editingTx?.discountCents ?: request.prefill?.discountCents ?: restoredDraft?.discountCents ?: 0L).coerceAtLeast(0L)
    } else {
        0L
    }
    return InitialAddSheetForm(
        kind = kind,
        amountCents = amountCents,
        occurredAtMs = occurredAtMs,
        categoryId = categoryId,
        accountId = accountId,
        toAccountId = toAccountId,
        ledgerId = ledgerId,
        refundOfId = refundOfId,
        merchant = merchant,
        note = note,
        refundAutoFill = initialRefundAutoFillState(effectiveInitialRefundOrig, merchant, note),
        discountCents = discountCents,
    )
}

/**
 * Builds a [TransactionDraft] from [AddTransactionSheet] inputs.
 * In edit mode, preserves all non-editable provenance/dedup/batch/recurring/review metadata verbatim
 * (never silently promoting `REVIEW` to `POSTED`), and preserves `timeExplicit` unless the user
 * actually modified date/time.
 */
internal fun buildAddSheetTransactionDraft(
    editingTx: Transaction?,
    hasPrefill: Boolean = false,
    ledgerId: Long,
    kind: TransactionKind,
    amountCents: Long,
    categoryId: Long?,
    accountId: Long?,
    toAccountId: Long?,
    refundOfId: Long?,
    merchantInput: String,
    noteInput: String,
    occurredAtMs: Long,
    timeWasEditedByUser: Boolean,
    prefill: CaptureAddPrefill? = null,
    refundOrig: Transaction? = null,
    categoriesById: Map<Long, Category> = emptyMap(),
    discountCents: Long = 0L,
    editReviewStateOverride: TransactionReviewState? = null,
    newUidProvider: () -> String = { UUID.randomUUID().toString() },
): TransactionDraft {
    val trimmedMerchant = merchantInput.trim()
    val trimmedNote = noteInput.trim()
    val resolvedMerchant = when {
        kind == TransactionKind.TRANSFER -> trimmedMerchant
        trimmedMerchant.isNotEmpty() -> trimmedMerchant
        editingTx == null -> trimmedNote
        else -> ""
    }
    val resolvedTimeExplicit = when {
        timeWasEditedByUser -> true
        editingTx != null -> editingTx.timeExplicit
        prefill != null -> prefill.timeExplicit
        else -> true
    }
    val effectiveRefundOrig = refundOrig?.takeIf { it.id == refundOfId }
    val resolvedReviewState = resolveAddSheetReviewState(
        editingTx = editingTx,
        prefill = prefill,
        kind = kind,
        refundOrig = effectiveRefundOrig,
        editReviewStateOverride = editReviewStateOverride,
    )
    val resolvedCategoryId = when (kind) {
        TransactionKind.TRANSFER -> null
        TransactionKind.REFUND -> resolveRefundCategoryId(categoryId, effectiveRefundOrig, categoriesById)
        TransactionKind.EXPENSE,
        TransactionKind.INCOME,
        -> categoryId
    }
    val activePrefill = prefill.takeIf { editingTx == null }
    return TransactionDraft(
        uid = editingTx?.uid ?: newUidProvider(),
        ledgerId = ledgerId,
        type = kind,
        amountCents = amountCents,
        categoryId = resolvedCategoryId,
        accountId = accountId,
        toAccountId = if (kind == TransactionKind.TRANSFER) toAccountId else null,
        refundOfId = if (kind == TransactionKind.REFUND) refundOfId else null,
        merchant = resolvedMerchant,
        note = trimmedNote,
        occurredAtMs = occurredAtMs,
        timeExplicit = resolvedTimeExplicit,
        source = editingTx?.source ?: activePrefill?.source ?: if (hasPrefill) TransactionSource.OCR else TransactionSource.MANUAL,
        origin = editingTx?.origin ?: activePrefill?.origin.orEmpty(),
        externalTxId = editingTx?.externalTxId ?: activePrefill?.externalTxId,
        externalRefundId = editingTx?.externalRefundId ?: activePrefill?.externalRefundId?.takeIf { kind == TransactionKind.REFUND },
        reviewState = resolvedReviewState,
        duplicateOfId = editingTx?.duplicateOfId,
        recurringRuleId = editingTx?.recurringRuleId,
        recurringDueDay = editingTx?.recurringDueDay,
        importBatchId = editingTx?.importBatchId,
        identities = if (activePrefill != null && kind != TransactionKind.REFUND) activePrefill.identities else emptyList(),
        discountCents = if (kind == TransactionKind.EXPENSE) discountCents.coerceAtLeast(0L) else 0L,
    )
}

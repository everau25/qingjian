/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.RefundCategoryPolicy

/** Cross-ledger refund original snapshot loaded by ID for prefill, direct-refund, or draft flows. */
@Immutable
data class LoadedRefundOriginal(
    val original: Transaction,
    val otherRefundsCents: Long = 0L,
)

/** Loading lifecycle for fetching a non-active ledger's transactions when picking/validating refunds. */
internal sealed interface RefundLedgerTxsState {
    data object UsingActiveLedger : RefundLedgerTxsState
    data class Loading(val ledgerId: Long) : RefundLedgerTxsState
    data class Loaded(val ledgerId: Long, val transactions: List<Transaction>) : RefundLedgerTxsState
}

/** Result of switching target ledger in [AddTransactionSheet] while a refund link may exist. */
@Immutable
internal data class RefundLedgerSwitchResult(
    val ledgerId: Long,
    val clearedRefundLink: Boolean,
)

/** Tracks the last merchant/note values auto-filled from a selected refund original expense. */
@Immutable
internal data class RefundAutoFillState(
    val merchant: String? = null,
    val note: String? = null,
)

/** Result of applying a newly selected refund original expense to ledger, merchant, and note state. */
@Immutable
internal data class RefundSelectionUpdate(
    val ledgerId: Long,
    val merchant: String,
    val note: String,
    val autoFillState: RefundAutoFillState,
)

internal suspend fun loadRefundOriginalFromRepo(
    txRepo: TransactionRepositoryPort,
    originalTxId: Long,
    excludeRefundTxId: Long? = null,
): LoadedRefundOriginal? {
    val orig = txRepo.getById(originalTxId) ?: return null
    if (orig.type != TransactionKind.EXPENSE || orig.refundOfId != null) return null
    val otherRefunds = txRepo.getLinkedRefunds(orig.id)
        .asSequence()
        .filter { it.id != excludeRefundTxId }
        .sumOf { it.amountCents }
    return LoadedRefundOriginal(
        original = orig,
        otherRefundsCents = otherRefunds,
    )
}

internal suspend fun loadLedgerTransactionsFromRepo(
    txRepo: TransactionRepositoryPort,
    ledgerId: Long,
): List<Transaction> = if (ledgerId <= 0L) {
    emptyList()
} else {
    txRepo.getByLedgerAndPeriod(ledgerId, Long.MIN_VALUE, Long.MAX_VALUE)
}

internal fun resolveRefundLedgerTransactions(
    targetLedgerId: Long,
    activeLedgerId: Long?,
    activeLedgerTransactions: List<Transaction>,
    loadedState: RefundLedgerTxsState,
): List<Transaction> = when {
    targetLedgerId <= 0L -> emptyList()
    activeLedgerId != null && targetLedgerId == activeLedgerId -> activeLedgerTransactions
    loadedState is RefundLedgerTxsState.Loaded && loadedState.ledgerId == targetLedgerId -> loadedState.transactions
    else -> emptyList()
}

internal fun applyLedgerSwitchForRefund(
    currentLedgerId: Long,
    nextLedgerId: Long,
    kind: TransactionKind,
    currentRefundOfId: Long?,
    selectedRefundOrig: Transaction?,
): RefundLedgerSwitchResult {
    if (currentRefundOfId == null) {
        return RefundLedgerSwitchResult(ledgerId = nextLedgerId, clearedRefundLink = false)
    }
    val mismatched = if (selectedRefundOrig != null) {
        selectedRefundOrig.ledgerId != nextLedgerId
    } else {
        nextLedgerId != currentLedgerId
    }
    val shouldClear = mismatched && (kind == TransactionKind.REFUND || nextLedgerId != currentLedgerId)
    return RefundLedgerSwitchResult(ledgerId = nextLedgerId, clearedRefundLink = shouldClear)
}

internal fun shouldApplyLoadedRefundOriginal(
    capturedRequestKey: Long,
    currentRequestKey: Long,
    capturedRefundOfId: Long,
    currentRefundOfId: Long?,
    capturedSelectionEpoch: Long,
    currentSelectionEpoch: Long,
    currentKind: TransactionKind,
): Boolean = currentRequestKey == capturedRequestKey &&
    currentRefundOfId == capturedRefundOfId &&
    currentSelectionEpoch == capturedSelectionEpoch &&
    currentKind == TransactionKind.REFUND

internal fun shouldApplyLoadedLedgerTransactions(
    capturedRequestKey: Long,
    currentRequestKey: Long,
    capturedLedgerId: Long,
    currentLedgerId: Long,
    currentKind: TransactionKind,
    currentActiveLedgerId: Long?,
): Boolean = currentRequestKey == capturedRequestKey &&
    currentKind == TransactionKind.REFUND &&
    currentLedgerId == capturedLedgerId &&
    (currentActiveLedgerId == null || currentActiveLedgerId != capturedLedgerId)

internal fun resolveSelectedRefundOriginal(
    refundOfId: Long?,
    loadedEdit: LoadedEditTransaction?,
    loadedRefundOriginal: LoadedRefundOriginal?,
    effectiveLedgerTxs: List<Transaction>,
): Transaction? {
    val id = refundOfId ?: return null
    return loadedEdit?.refundOriginal?.takeIf { it.id == id }
        ?: loadedRefundOriginal?.original?.takeIf { it.id == id }
        ?: effectiveLedgerTxs.firstOrNull { it.id == id }
}

internal fun resolveRemainingRefundableForEdit(
    original: Transaction,
    allTransactions: List<Transaction>,
    loadedEdit: LoadedEditTransaction?,
    loadedRefundOriginal: LoadedRefundOriginal? = null,
): Long = when {
    loadedEdit != null && loadedEdit.refundOriginal?.id == original.id ->
        (original.amountCents - loadedEdit.refundOriginalOtherRefundsCents).coerceAtLeast(0L)
    loadedRefundOriginal != null && loadedRefundOriginal.original.id == original.id ->
        (original.amountCents - loadedRefundOriginal.otherRefundsCents).coerceAtLeast(0L)
    else ->
        remainingRefundableCents(original, allTransactions, loadedEdit?.transaction?.id)
}

/** Computes remaining refundable cents for a root `EXPENSE` transaction, excluding an optional edited refund. */
internal fun remainingRefundableCents(
    original: Transaction,
    allTransactions: List<Transaction>,
    excludeRefundTxId: Long? = null,
): Long {
    val alreadyRefunded = allTransactions
        .asSequence()
        .filter { it.type == TransactionKind.REFUND && it.refundOfId == original.id && it.id != excludeRefundTxId }
        .sumOf { it.amountCents }
    return (original.amountCents - alreadyRefunded).coerceAtLeast(0L)
}

/**
 * Returns refundable root `POSTED` expenses with remaining refundable balance > 0.
 * Filters out `REVIEW` expenses (aligned with BUG-003) and excludes [excludeRefundTxId] from self-linking.
 */
internal fun filterRefundableExpenses(
    allTransactions: List<Transaction>,
    excludeRefundTxId: Long?,
    limit: Int = 50,
): List<Transaction> = allTransactions
    .filter {
        it.type == TransactionKind.EXPENSE &&
            it.refundOfId == null &&
            it.reviewState == TransactionReviewState.POSTED &&
            it.id != excludeRefundTxId
    }
    .sortedByDescending { it.occurredAtMs }
    .filter { remainingRefundableCents(it, allTransactions, excludeRefundTxId) > 0L }
    .take(limit)

internal fun defaultRefundNoteForMerchant(merchant: String): String {
    val clean = merchant.trim()
    return if (clean.isNotEmpty()) "$clean 退款" else ""
}

internal fun initialRefundAutoFillState(
    original: Transaction?,
    currentMerchant: String,
    currentNote: String,
): RefundAutoFillState {
    if (original == null) return RefundAutoFillState()
    val origMerchant = original.merchant.trim()
    if (origMerchant.isEmpty()) return RefundAutoFillState()
    val expectedNote = defaultRefundNoteForMerchant(origMerchant)
    return RefundAutoFillState(
        merchant = origMerchant.takeIf { currentMerchant == origMerchant },
        note = expectedNote.takeIf { currentNote == expectedNote },
    )
}

/**
 * Synchronizes `ledgerId`, `merchant`, and `note` when selecting or switching the linked original expense (`A -> B`):
 * - Always aligns `ledgerId` to `original.ledgerId`.
 * - Refreshes any field that is blank OR still equals the previous auto-filled value.
 * - Preserves any text the user manually edited.
 */
internal fun applyRefundOriginalSelection(
    original: Transaction,
    currentMerchant: String,
    currentNote: String,
    previousAutoFill: RefundAutoFillState,
): RefundSelectionUpdate {
    val nextAutoMerchant = original.merchant.trim()
    val nextAutoNote = defaultRefundNoteForMerchant(nextAutoMerchant)

    val canRefreshMerchant = currentMerchant.isBlank() ||
        (previousAutoFill.merchant != null && currentMerchant == previousAutoFill.merchant)
    val canRefreshNote = currentNote.isBlank() ||
        (previousAutoFill.note != null && currentNote == previousAutoFill.note)

    return RefundSelectionUpdate(
        ledgerId = original.ledgerId,
        merchant = if (canRefreshMerchant) nextAutoMerchant else currentMerchant,
        note = if (canRefreshNote) nextAutoNote else currentNote,
        autoFillState = RefundAutoFillState(
            merchant = if (canRefreshMerchant) nextAutoMerchant.takeIf { it.isNotEmpty() } else null,
            note = if (canRefreshNote) nextAutoNote.takeIf { it.isNotEmpty() } else null,
        ),
    )
}

internal const val LOADING_REFUND_ORIG_ERROR: String = "正在加载关联原支出，请稍候"

/** Merged form fields produced when an async cross-ledger refund original finishes loading. */
@Immutable
internal data class AsyncRefundOriginalMerge(
    val ledgerId: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val merchant: String,
    val refundAutoFill: RefundAutoFillState,
    val amountCentsToReset: Long?,
)

internal fun mergeAsyncLoadedRefundOriginal(
    loaded: LoadedRefundOriginal,
    isEditRequest: Boolean,
    hasPrefill: Boolean,
    currentCategoryId: Long?,
    currentAccountId: Long?,
    currentMerchant: String,
    currentNote: String,
    currentRefundAutoFill: RefundAutoFillState,
    currentAmountCents: Long?,
    categoryManuallyEdited: Boolean = false,
    accountManuallyEdited: Boolean = false,
    categoriesById: Map<Long, Category> = emptyMap(),
): AsyncRefundOriginalMerge {
    val orig = loaded.original
    val fillMissing = !isEditRequest && !hasPrefill
    val nextCategoryId = RefundCategoryPolicy.resolve(
        candidateCategoryId = currentCategoryId,
        originalCategoryId = orig.categoryId,
        categoriesById = categoriesById,
        preferOriginal = fillMissing && !categoryManuallyEdited,
        preserveUnknownLegacyId = false,
    )
    val nextAccountId = if (fillMissing && !accountManuallyEdited) {
        orig.accountId ?: currentAccountId
    } else {
        currentAccountId ?: orig.accountId
    }
    val nextMerchant = if (fillMissing && currentMerchant.isBlank()) orig.merchant.trim() else currentMerchant
    val nextAutoFill = if (currentRefundAutoFill == RefundAutoFillState()) {
        initialRefundAutoFillState(orig, nextMerchant, currentNote)
    } else {
        currentRefundAutoFill
    }
    val remain = (orig.amountCents - loaded.otherRefundsCents).coerceAtLeast(0L)
    val resetAmount = if (fillMissing && (currentAmountCents ?: 0L) <= 0L && remain > 0L) remain else null
    return AsyncRefundOriginalMerge(
        ledgerId = orig.ledgerId,
        categoryId = nextCategoryId,
        accountId = nextAccountId,
        merchant = nextMerchant,
        refundAutoFill = nextAutoFill,
        amountCentsToReset = resetAmount,
    )
}

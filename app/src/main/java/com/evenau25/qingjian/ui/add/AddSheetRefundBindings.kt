/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import kotlinx.coroutines.CancellationException

/** Loading lifecycle for resolving a linked refund original expense not present in active-ledger memory. */
internal sealed interface RefundOriginalLoadState {
    data object Idle : RefundOriginalLoadState
    data class Loading(val targetId: Long) : RefundOriginalLoadState
    data class Loaded(val data: LoadedRefundOriginal) : RefundOriginalLoadState
    data class NotFound(val targetId: Long) : RefundOriginalLoadState
}

/** Resolved cross-ledger refund state exposed to [AddTransactionSheet]. */
@Immutable
internal data class RefundCrossLedgerBindings(
    val effectiveLedgerTxs: List<Transaction>,
    val refundableExpenses: List<Transaction>,
    val selectedRefundOrig: Transaction?,
    val loadedRefundOriginal: LoadedRefundOriginal?,
    val isLoadingOriginal: Boolean,
    val isLoadingLedgerTxs: Boolean,
)

@Composable
internal fun rememberRefundCrossLedgerBindings(
    requestKey: Long,
    kind: TransactionKind,
    ledgerId: Long,
    activeLedgerId: Long?,
    activeLedgerTxs: List<Transaction>,
    refundOfId: Long?,
    editLoadState: EditLoadState,
    selectionEpoch: Long,
    ledgerTxsReloadSeq: Long,
    onLoadRefundOriginal: suspend (Long, Long?) -> LoadedRefundOriginal?,
    onLoadLedgerTransactions: suspend (Long) -> List<Transaction>,
    onRefundOriginalResolved: (LoadedRefundOriginal) -> Unit,
): RefundCrossLedgerBindings {
    val currentRequestKey by rememberUpdatedState(requestKey)
    val currentKind by rememberUpdatedState(kind)
    val currentLedgerId by rememberUpdatedState(ledgerId)
    val currentActiveLedgerId by rememberUpdatedState(activeLedgerId)
    val currentRefundOfId by rememberUpdatedState(refundOfId)
    val currentSelectionEpoch by rememberUpdatedState(selectionEpoch)
    val currentOnResolved by rememberUpdatedState(onRefundOriginalResolved)

    val isEditLoading = editLoadState is EditLoadState.Loading
    val loadedEdit = (editLoadState as? EditLoadState.Loaded)?.data
    val editingTxId = loadedEdit?.transaction?.id

    var ledgerTxsState by remember(requestKey) {
        mutableStateOf<RefundLedgerTxsState>(RefundLedgerTxsState.UsingActiveLedger)
    }
    var origLoadState by remember(requestKey, selectionEpoch) {
        mutableStateOf<RefundOriginalLoadState>(RefundOriginalLoadState.Idle)
    }

    LaunchedEffect(requestKey, kind, ledgerId, activeLedgerId, isEditLoading, ledgerTxsReloadSeq) {
        if (isEditLoading || kind != TransactionKind.REFUND || ledgerId <= 0L || (activeLedgerId != null && ledgerId == activeLedgerId)) {
            ledgerTxsState = RefundLedgerTxsState.UsingActiveLedger
            return@LaunchedEffect
        }
        val targetLedgerId = ledgerId
        ledgerTxsState = RefundLedgerTxsState.Loading(targetLedgerId)
        val fetched = try {
            onLoadLedgerTransactions(targetLedgerId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyList()
        }
        if (shouldApplyLoadedLedgerTransactions(
                requestKey, currentRequestKey, targetLedgerId, currentLedgerId, currentKind, currentActiveLedgerId,
            )
        ) {
            ledgerTxsState = RefundLedgerTxsState.Loaded(targetLedgerId, fetched)
        }
    }

    val effectiveLedgerTxs = resolveRefundLedgerTransactions(
        ledgerId, activeLedgerId, activeLedgerTxs, ledgerTxsState,
    )
    val loadedRefundOriginal = (origLoadState as? RefundOriginalLoadState.Loaded)
        ?.data
        ?.takeIf { it.original.id == refundOfId }
    val inMemoryOrig = refundOfId?.let { id ->
        loadedEdit?.refundOriginal?.takeIf { it.id == id }
            ?: effectiveLedgerTxs.firstOrNull { it.id == id }
    }

    LaunchedEffect(requestKey, kind, refundOfId, editingTxId, isEditLoading, selectionEpoch) {
        if (isEditLoading || kind != TransactionKind.REFUND) return@LaunchedEffect
        val targetId = refundOfId ?: return@LaunchedEffect
        if (inMemoryOrig != null) return@LaunchedEffect
        val cur = origLoadState
        if (cur is RefundOriginalLoadState.Loaded && cur.data.original.id == targetId) return@LaunchedEffect
        if (cur is RefundOriginalLoadState.NotFound && cur.targetId == targetId) return@LaunchedEffect
        val capturedEpoch = selectionEpoch
        origLoadState = RefundOriginalLoadState.Loading(targetId)
        val loaded = try {
            onLoadRefundOriginal(targetId, editingTxId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        if (!shouldApplyLoadedRefundOriginal(
                requestKey, currentRequestKey, targetId, currentRefundOfId, capturedEpoch, currentSelectionEpoch, currentKind,
            )
        ) return@LaunchedEffect
        if (loaded != null && loaded.original.id == targetId) {
            origLoadState = RefundOriginalLoadState.Loaded(loaded)
            currentOnResolved(loaded)
        } else {
            origLoadState = RefundOriginalLoadState.NotFound(targetId)
        }
    }

    val selectedRefundOrig = resolveSelectedRefundOriginal(refundOfId, loadedEdit, loadedRefundOriginal, effectiveLedgerTxs)
    val refundableExpenses = remember(effectiveLedgerTxs, editingTxId) { filterRefundableExpenses(effectiveLedgerTxs, editingTxId) }
    val notFoundMatchesCurrent = (origLoadState as? RefundOriginalLoadState.NotFound)?.targetId == refundOfId
    val isLoadingOriginal = !isEditLoading && kind == TransactionKind.REFUND &&
        refundOfId != null && selectedRefundOrig == null && !notFoundMatchesCurrent
    val loadedMatchesLedger = (ledgerTxsState as? RefundLedgerTxsState.Loaded)?.ledgerId == ledgerId
    val isLoadingLedgerTxs = !isEditLoading && kind == TransactionKind.REFUND &&
        ledgerId > 0L && (activeLedgerId == null || ledgerId != activeLedgerId) && !loadedMatchesLedger

    return RefundCrossLedgerBindings(
        effectiveLedgerTxs = effectiveLedgerTxs,
        refundableExpenses = refundableExpenses,
        selectedRefundOrig = selectedRefundOrig,
        loadedRefundOriginal = loadedRefundOriginal,
        isLoadingOriginal = isLoadingOriginal,
        isLoadingLedgerTxs = isLoadingLedgerTxs,
    )
}

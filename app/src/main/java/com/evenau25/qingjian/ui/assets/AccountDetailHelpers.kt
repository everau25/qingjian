/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 only (GPL-3.0-only).
 */
package com.evenau25.qingjian.ui.assets

import androidx.compose.runtime.Immutable
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.ui.state.formatSignedDisplayMoney
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest

/** Atomic account-ledger snapshot combining cross-ledger transactions with verified refund metadata. */
@Immutable
data class AccountDetailTransactions(
    val transactions: List<Transaction> = emptyList(),
    val refundParentsById: Map<Long, Transaction> = emptyMap(),
    val refundedByOriginalId: Map<Long, Long> = emptyMap(),
) {
    val existingRefundParentIds: Set<Long>
        get() = refundParentsById.keys
}

/** Semantic financial direction for reconciliation delta display. */
internal enum class ReconcileDiffTone {
    NEUTRAL,
    FAVORABLE_INCOME,
    UNFAVORABLE_EXPENSE,
}

/**
 * Resolves color semantics for a reconciliation diff (`actual - book`) matching `ReconcileAccountUseCase`:
 * - `ASSET`: positive diff increases net worth (`FAVORABLE_INCOME`), negative decreases (`UNFAVORABLE_EXPENSE`).
 * - `LIABILITY`: positive diff increases balance owed (`UNFAVORABLE_EXPENSE`), negative decreases owed (`FAVORABLE_INCOME`).
 */
internal fun resolveReconcileDiffTone(
    accountType: AccountType,
    diffCents: Long,
): ReconcileDiffTone = when {
    diffCents == 0L -> ReconcileDiffTone.NEUTRAL
    accountType == AccountType.ASSET ->
        if (diffCents > 0L) ReconcileDiffTone.FAVORABLE_INCOME else ReconcileDiffTone.UNFAVORABLE_EXPENSE
    else ->
        if (diffCents > 0L) ReconcileDiffTone.UNFAVORABLE_EXPENSE else ReconcileDiffTone.FAVORABLE_INCOME
}

internal fun formatReconcileDiffLabel(
    accountType: AccountType,
    diffCents: Long,
): String {
    if (diffCents == 0L) return "与当前账面一致，无需调整"
    val signed = formatSignedDisplayMoney(diffCents, privacyMask = false)
    return when {
        accountType == AccountType.LIABILITY && diffCents > 0L -> "待还增加 $signed"
        accountType == AccountType.LIABILITY -> "待还减少 $signed"
        else -> "差额 $signed"
    }
}

internal fun safeReconcileDiffCents(actualCents: Long, bookCents: Long): Long? =
    try {
        Math.subtractExact(actualCents, bookCents)
    } catch (_: ArithmeticException) {
        null
    }

internal fun isOrphanedAccountRefund(
    tx: Transaction,
    existingRefundParentIds: Set<Long>,
): Boolean = tx.refundOfId != null && tx.refundOfId !in existingRefundParentIds

/**
 * Resolves full parent [Transaction] records for every `refundOfId` referenced by
 * [accountTransactions] across ALL ledgers: uses an in-memory fast path for parents already
 * present in [accountTransactions], and queries [TransactionRepositoryPort.getById] only for
 * cross-account / cross-ledger parents.
 */
internal suspend fun resolveRefundParentsById(
    accountTransactions: List<Transaction>,
    txRepo: TransactionRepositoryPort,
): Map<Long, Transaction> {
    if (accountTransactions.isEmpty()) return emptyMap()
    val accountTxById = HashMap<Long, Transaction>(accountTransactions.size)
    val neededParentIds = HashSet<Long>()
    for (tx in accountTransactions) {
        accountTxById[tx.id] = tx
        tx.refundOfId?.let { neededParentIds.add(it) }
    }
    if (neededParentIds.isEmpty()) return emptyMap()
    val parentsById = HashMap<Long, Transaction>(neededParentIds.size)
    for (parentId in neededParentIds) {
        val parent = accountTxById[parentId] ?: txRepo.getById(parentId)
        if (parent != null) {
            parentsById[parentId] = parent
        }
    }
    return parentsById
}

/**
 * Verifies true existence of every `refundOfId` referenced by [accountTransactions] across ALL ledgers.
 */
internal suspend fun resolveExistingRefundParentIds(
    accountTransactions: List<Transaction>,
    txRepo: TransactionRepositoryPort,
): Set<Long> = resolveRefundParentsById(accountTransactions, txRepo).keys

internal suspend fun resolveAccountRefundedByOriginalId(
    accountTransactions: List<Transaction>,
    txRepo: TransactionRepositoryPort,
): Map<Long, Long> {
    if (accountTransactions.isEmpty()) return emptyMap()
    val expenseIds = accountTransactions.mapNotNull { tx ->
        if (tx.type == TransactionKind.EXPENSE && tx.refundOfId == null) tx.id else null
    }
    if (expenseIds.isEmpty()) return emptyMap()
    return txRepo.sumLinkedRefundsByOriginalIds(expenseIds)
}

internal suspend fun resolveAccountDetailTransactions(
    accountTransactions: List<Transaction>,
    txRepo: TransactionRepositoryPort,
): AccountDetailTransactions = AccountDetailTransactions(
    transactions = accountTransactions,
    refundParentsById = resolveRefundParentsById(accountTransactions, txRepo),
    refundedByOriginalId = resolveAccountRefundedByOriginalId(accountTransactions, txRepo),
)

internal fun resolveAccountDetailErrorSnackbarMessage(errorMessage: String?): String? =
    errorMessage?.trim()?.takeIf { it.isNotEmpty() }

internal fun shouldShowAccountDetailErrorEffectSnackbar(
    incomingError: String?,
    lastHandledError: String?,
): Boolean {
    val normalized = resolveAccountDetailErrorSnackbarMessage(incomingError) ?: return false
    return normalized != lastHandledError
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeAccountDetailTransactionsFlow(
    accountId: Long,
    txRepo: TransactionRepositoryPort,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Flow<AccountDetailTransactions> = txRepo.observeByAccount(accountId)
    .mapLatest { txs -> resolveAccountDetailTransactions(txs, txRepo) }
    .flowOn(ioDispatcher)

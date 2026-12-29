/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TrashedTransaction
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.ImportBatchRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TrashedTransactionRepositoryPort
import java.util.UUID

/**
 * Structured outcome of restoring a bill from the 30-day Recycle Bin, recording whether any
 * deleted ledger/account/category triggered fallback resolution and whether live balances changed.
 */
data class TrashRestoreResult(
    val transaction: Transaction,
    val accountCleared: Boolean = false,
    val accountFallback: Boolean = false,
    val categoryFallback: Boolean = false,
    val ledgerFallback: Boolean = false,
    val balanceUpdated: Boolean = false,
    val restoredLedgerName: String = "",
) {
    val hasReferenceFallback: Boolean
        get() = accountCleared || accountFallback || categoryFallback || ledgerFallback
}

/**
 * Archives [tx] (including dedup identities, `refundOfUid`, and display name snapshots) into
 * [trashRepo] inside an active DB transaction before [CommitTransactionUseCase.deleteInTransaction]
 * removes the live row. Any failure during deletion rolls back the archived row atomically.
 */
internal suspend fun archiveTransactionToTrashInTx(
    tx: Transaction,
    nowMs: Long,
    ledgerRepo: LedgerRepositoryPort,
    accountRepo: AccountRepositoryPort,
    categoryRepo: CategoryRepositoryPort,
    txRepo: TransactionRepositoryPort,
    identityRepo: IdentityRepositoryPort?,
    trashRepo: TrashedTransactionRepositoryPort,
): Long {
    val identities = identityRepo?.getByTransactionId(tx.id).orEmpty()
    val refundOfUid = tx.refundOfId?.let { origId -> txRepo.getById(origId)?.uid }
    val ledgerName = ledgerRepo.getById(tx.ledgerId)?.name.orEmpty()
    val categoryName = tx.categoryId?.let { categoryRepo.getById(it)?.name }.orEmpty()
    val accountName = tx.accountId?.let { accountRepo.getById(it)?.name }.orEmpty()
    val toAccountName = tx.toAccountId?.let { accountRepo.getById(it)?.name }.orEmpty()

    return trashRepo.insert(
        TrashedTransaction(
            id = 0L,
            uid = tx.uid,
            ledgerId = tx.ledgerId,
            ledgerNameSnapshot = ledgerName,
            type = tx.type,
            amountCents = tx.amountCents,
            discountCents = tx.discountCents,
            categoryId = tx.categoryId,
            categoryNameSnapshot = categoryName,
            accountId = tx.accountId,
            accountNameSnapshot = accountName,
            toAccountId = tx.toAccountId,
            toAccountNameSnapshot = toAccountName,
            refundOfId = tx.refundOfId,
            refundOfUid = refundOfUid,
            merchant = tx.merchant,
            note = tx.note,
            occurredAtMs = tx.occurredAtMs,
            timeExplicit = tx.timeExplicit,
            source = tx.source,
            origin = tx.origin,
            externalTxId = tx.externalTxId,
            externalRefundId = tx.externalRefundId,
            reviewState = tx.reviewState,
            duplicateOfId = tx.duplicateOfId,
            recurringRuleId = tx.recurringRuleId,
            recurringDueDay = tx.recurringDueDay,
            importBatchId = tx.importBatchId,
            identities = identities,
            deletedAtMs = nowMs,
        ),
    )
}

/**
 * UID-verified notification undo inside an active DB transaction:
 * - Rejects blank UID, missing row, or UID mismatch with zero side effects.
 * - Checks linked refunds BEFORE archiving so no orphan trash row is ever written even on failure.
 * - Archives the full snapshot into [trashRepo] (when wired) and deletes the live row + reverses
 *   balances atomically through [CommitTransactionUseCase.deleteInTransaction].
 */
internal suspend fun undoTransactionToTrashInTx(
    transactionId: Long,
    expectedUid: String,
    nowMs: Long,
    ledgerRepo: LedgerRepositoryPort,
    accountRepo: AccountRepositoryPort,
    categoryRepo: CategoryRepositoryPort,
    txRepo: TransactionRepositoryPort,
    identityRepo: IdentityRepositoryPort,
    trashRepo: TrashedTransactionRepositoryPort?,
    commitTransaction: CommitTransactionUseCase,
): Boolean {
    if (expectedUid.isBlank()) return false
    val existing = txRepo.getById(transactionId) ?: return false
    if (existing.uid != expectedUid) return false
    if (trashRepo != null) {
        if (txRepo.getLinkedRefunds(existing.id).isNotEmpty()) {
            throw DomainValidationException("该支出存在关联退款，请先删除退款或选择级联删除")
        }
        archiveTransactionToTrashInTx(
            tx = existing,
            nowMs = nowMs,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            txRepo = txRepo,
            identityRepo = identityRepo,
            trashRepo = trashRepo,
        )
    }
    return commitTransaction.deleteInTransaction(transactionId, cascadeRefunds = false)
}

/**
 * Single source of truth preventing trash/undo restore from silently re-UIDing or duplicating
 * a bill whose original non-blank UID already exists in the live ledger (e.g. re-imported via JSON/CSV).
 */
internal suspend fun ensureTrashUidNotAlreadyLive(
    rawUid: String,
    txRepo: TransactionRepositoryPort,
) {
    val trimmedUid = rawUid.trim()
    if (trimmedUid.isNotEmpty() && txRepo.getByUid(trimmedUid) != null) {
        throw DomainValidationException(
            "账本中已存在相同账单（可能已重新导入），无法重复恢复；可彻底删除此记录或撤销导入后再恢复",
        )
    }
}

/**
 * Restores a [TrashedTransaction] back into the live ledger through [CommitTransactionUseCase]
 * inside an active DB transaction, rejecting non-blank UIDs already present in the live ledger,
 * re-linking refunds via `refundOfUid`, guarding deleted ledgers/accounts/categories/recurring/
 * import-batches, and removing the trash row atomically.
 */
internal suspend fun restoreTrashedTransactionInTx(
    item: TrashedTransaction,
    ledgerRepo: LedgerRepositoryPort,
    accountRepo: AccountRepositoryPort,
    categoryRepo: CategoryRepositoryPort,
    recurringRepo: RecurringRepositoryPort,
    importBatchRepo: ImportBatchRepositoryPort?,
    txRepo: TransactionRepositoryPort,
    trashRepo: TrashedTransactionRepositoryPort,
    commitTransaction: CommitTransactionUseCase,
): TrashRestoreResult {
    ensureTrashUidNotAlreadyLive(item.uid, txRepo)

    val resolvedParent = if (item.type == TransactionKind.REFUND) {
        val byId = item.refundOfId?.let { txRepo.getById(it) }
        val byUid = item.refundOfUid?.takeIf { it.isNotBlank() }?.let { txRepo.getByUid(it) }
        (byId ?: byUid)
            ?: throw DomainValidationException("原支出账单仍在回收站或已删除，请先恢复原支出后再恢复退款")
    } else {
        null
    }

    val resolvedLedger = when {
        resolvedParent != null -> ledgerRepo.getById(resolvedParent.ledgerId)
        else -> ledgerRepo.getById(item.ledgerId)
            ?: ledgerRepo.getDefault()
            ?: ledgerRepo.getAll().firstOrNull()
    } ?: throw DomainValidationException("当前没有可用账本，无法恢复该账单")
    val resolvedLedgerId = resolvedLedger.id
    val ledgerFallback = resolvedParent == null && resolvedLedgerId != item.ledgerId

    val resolvedCategoryId = if (item.type == TransactionKind.TRANSFER) {
        null
    } else {
        item.categoryId?.takeIf { categoryRepo.getById(it) != null }
    }

    val resolvedAccountId = item.accountId?.takeIf { accountRepo.getById(it) != null }
    val resolvedToAccountId = if (item.type == TransactionKind.TRANSFER) {
        item.toAccountId?.takeIf { accountRepo.getById(it) != null }
    } else {
        null
    }
    if (item.type == TransactionKind.TRANSFER &&
        (resolvedAccountId == null || resolvedToAccountId == null || resolvedAccountId == resolvedToAccountId)
    ) {
        throw DomainValidationException("原转账账户已不存在，无法恢复该转账账单")
    }

    val resolvedUid = item.uid.trim().ifEmpty { UUID.randomUUID().toString() }

    val keepRecurring = item.recurringRuleId != null &&
        recurringRepo.getById(item.recurringRuleId) != null &&
        (item.recurringDueDay == null || !txRepo.existsRecurringOccurrence(item.recurringRuleId, item.recurringDueDay))
    val resolvedImportBatchId = item.importBatchId?.takeIf { importBatchRepo?.getById(it) != null }

    val draft = TransactionDraft(
        uid = resolvedUid,
        ledgerId = resolvedLedgerId,
        type = item.type,
        amountCents = item.amountCents,
        categoryId = resolvedCategoryId,
        accountId = resolvedAccountId,
        toAccountId = resolvedToAccountId,
        refundOfId = resolvedParent?.id,
        merchant = item.merchant,
        note = item.note,
        occurredAtMs = item.occurredAtMs,
        timeExplicit = item.timeExplicit,
        source = item.source,
        origin = item.origin,
        externalTxId = item.externalTxId,
        externalRefundId = item.externalRefundId,
        reviewState = item.reviewState,
        duplicateOfId = item.duplicateOfId,
        recurringRuleId = if (keepRecurring) item.recurringRuleId else null,
        recurringDueDay = if (keepRecurring) item.recurringDueDay else null,
        importBatchId = resolvedImportBatchId,
        identities = item.identities,
        discountCents = if (item.type == TransactionKind.EXPENSE) item.discountCents else 0L,
    )

    val restored = commitTransaction.addInTransaction(draft)
    trashRepo.deleteById(item.id)
    return TrashRestoreResult(
        transaction = restored,
        accountCleared = item.accountId != null && restored.accountId == null,
        accountFallback = item.accountId != null && restored.accountId != null && restored.accountId != item.accountId,
        categoryFallback = item.type != TransactionKind.TRANSFER &&
            item.categoryId != null &&
            restored.categoryId != item.categoryId,
        ledgerFallback = ledgerFallback,
        balanceUpdated = restored.accountEffectCents != 0L || restored.toAccountEffectCents != 0L,
        restoredLedgerName = resolvedLedger.name,
    )
}

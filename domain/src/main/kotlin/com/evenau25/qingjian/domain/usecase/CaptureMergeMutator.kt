/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort

/**
 * Atomic transactional mutation helpers for cross-app, cross-source bank/discount enrichment,
 * and internal-transfer merges executed inside [CaptureDedupResolver].
 *
 * Always delegates ledger updates to [CommitTransactionUseCase.updateInTransaction] so account
 * balances, discount invariants, and refund guards remain strictly conserved.
 */
internal class CaptureMergeMutator(
    private val accountRepo: AccountRepositoryPort,
    private val channelDefaultRepo: ChannelDefaultRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
) {
    /**
     * Atomically updates an existing `EXPENSE`/`INCOME` transaction with optional bank-card account
     * upgrade, discounted actual-paid amount correction, and/or structured `discountCents` enrichment.
     * Preserves `existing.discountCents` during account-only upgrades and NEVER writes legacy
     * `"原¥...·立减¥..."` text into `note`.
     */
    suspend fun applyEnrichmentInTx(
        txId: Long,
        incomingCapture: Capture?,
        upgradeAccount: Boolean,
        correctedAmountCents: Long? = null,
        newDiscountCents: Long? = null,
    ): String? {
        val existing = txRepo.getById(txId) ?: return null
        if (existing.type != TransactionKind.EXPENSE && existing.type != TransactionKind.INCOME) return null

        val resolved = if (upgradeAccount && incomingCapture != null) {
            AccountChannelResolver.resolve(
                origin = incomingCapture.origin,
                rawText = incomingCapture.text,
                channelDefaultRepo = channelDefaultRepo,
                accountRepo = accountRepo,
            )
        } else {
            null
        }
        val targetAccount = resolved?.account?.takeIf { resolved.isSpecificBankCard || existing.accountId == null }
        val newAccountId = if (targetAccount != null && existing.accountId != targetAccount.id) {
            targetAccount.id
        } else {
            existing.accountId
        }
        val newAmountCents = correctedAmountCents ?: existing.amountCents
        val effectiveDiscountCents = if (existing.type == TransactionKind.EXPENSE) {
            newDiscountCents ?: existing.discountCents
        } else {
            0L
        }

        var newNote = existing.note
        val unmatchedTail = resolved?.unmatchedCardTail
        if (unmatchedTail != null && !newNote.contains(unmatchedTail)) {
            val tailTag = "尾号$unmatchedTail"
            newNote = if (newNote.isBlank()) tailTag else "$newNote · $tailTag"
        }

        if (newAccountId == existing.accountId &&
            newNote == existing.note &&
            newAmountCents == existing.amountCents &&
            effectiveDiscountCents == existing.discountCents
        ) {
            return null
        }

        commitTransaction.updateInTransaction(
            transactionId = existing.id,
            draft = TransactionDraft(
                uid = existing.uid,
                ledgerId = existing.ledgerId,
                type = existing.type,
                amountCents = newAmountCents,
                discountCents = effectiveDiscountCents,
                categoryId = existing.categoryId,
                accountId = newAccountId,
                toAccountId = existing.toAccountId,
                refundOfId = existing.refundOfId,
                merchant = existing.merchant,
                note = newNote,
                occurredAtMs = existing.occurredAtMs,
                timeExplicit = existing.timeExplicit,
                source = existing.source,
                origin = existing.origin,
                externalTxId = existing.externalTxId,
                externalRefundId = existing.externalRefundId,
                reviewState = existing.reviewState,
                duplicateOfId = existing.duplicateOfId,
                recurringRuleId = existing.recurringRuleId,
                recurringDueDay = existing.recurringDueDay,
                importBatchId = existing.importBatchId,
            ),
        )
        return if (newAccountId != existing.accountId) targetAccount?.name else null
    }

    /**
     * Atomically upgrades an existing single-leg expense/income into a balanced `TRANSFER` between
     * [fromAccountId] and [toAccountId], forcing `discountCents = 0L` and conserving exact balances.
     */
    suspend fun applyTransferMergeInTx(
        existingTxId: Long,
        fromAccountId: Long,
        toAccountId: Long,
        label: String,
    ): Boolean {
        val existing = txRepo.getById(existingTxId) ?: return false
        if (existing.type == TransactionKind.TRANSFER || existing.type == TransactionKind.REFUND) return false
        if (existing.discountCents > 0L) return false
        if (fromAccountId == toAccountId) return false
        if (accountRepo.getById(fromAccountId) == null || accountRepo.getById(toAccountId) == null) return false
        if (existing.type == TransactionKind.EXPENSE && txRepo.getLinkedRefunds(existing.id).isNotEmpty()) {
            return false
        }
        val mergedNote = when {
            existing.note.isBlank() -> label
            existing.note.contains(label) -> existing.note.removePrefix("疑似").trim()
            else -> "$label · ${existing.note}"
        }
        commitTransaction.updateInTransaction(
            transactionId = existing.id,
            draft = TransactionDraft(
                uid = existing.uid,
                ledgerId = existing.ledgerId,
                type = TransactionKind.TRANSFER,
                amountCents = existing.amountCents,
                discountCents = 0L,
                categoryId = null,
                accountId = fromAccountId,
                toAccountId = toAccountId,
                refundOfId = null,
                merchant = existing.merchant.ifBlank { label },
                note = mergedNote,
                occurredAtMs = existing.occurredAtMs,
                timeExplicit = existing.timeExplicit,
                source = existing.source,
                origin = existing.origin,
                externalTxId = existing.externalTxId,
                externalRefundId = existing.externalRefundId,
                reviewState = TransactionReviewState.POSTED,
                duplicateOfId = null,
                recurringRuleId = existing.recurringRuleId,
                recurringDueDay = existing.recurringDueDay,
                importBatchId = existing.importBatchId,
            ),
        )
        return true
    }
}

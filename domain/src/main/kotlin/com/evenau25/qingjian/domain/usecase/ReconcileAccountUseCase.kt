/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ReconcileMode
import com.evenau25.qingjian.domain.model.ReconcilePreview
import com.evenau25.qingjian.domain.model.ReconcileResult
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import kotlin.math.abs

/**
 * Computes live reconciliation diffs (`actualBalanceCents - currentBalanceCents`) and executes
 * atomic balance reconciliation inside [TransactionRunner.inTransaction] via either:
 * 1. Opening-balance adjustment (conserving `initialBalance + sum(effects) == balance`), or
 * 2. Posting an explicit signed adjustment transaction.
 */
class ReconcileAccountUseCase(
    private val txRunner: TransactionRunner,
    private val accountRepo: AccountRepositoryPort,
    private val ledgerRepo: LedgerRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val clock: ClockPort = SystemClockPort,
) {
    suspend fun preview(accountId: Long, actualBalanceCents: Long): ReconcilePreview {
        validateTargetBalance(actualBalanceCents)
        val account = accountRepo.getById(accountId)
            ?: throw DomainValidationException("待对账账户不存在：$accountId")
        return buildPreview(account, actualBalanceCents)
    }

    suspend fun reconcile(
        accountId: Long,
        actualBalanceCents: Long,
        mode: ReconcileMode,
        ledgerId: Long? = null,
        note: String = "余额对账",
    ): ReconcileResult {
        validateTargetBalance(actualBalanceCents)
        return txRunner.inTransaction {
            val nowMs = clock.nowMillis()
            val account = accountRepo.getById(accountId)
                ?: throw DomainValidationException("待对账账户不存在：$accountId")
            val preview = buildPreview(account, actualBalanceCents)
            if (preview.diffCents == 0L) {
                return@inTransaction ReconcileResult(
                    account = account,
                    diffCents = 0L,
                    mode = mode,
                    adjustmentTransaction = null,
                )
            }

            when (mode) {
                ReconcileMode.ADJUST_OPENING_BALANCE -> {
                    val nextInitial = BookkeepingMath.safeAddBalance(account.initialBalanceCents, preview.diffCents)
                    accountRepo.updateOpeningAndBalance(
                        accountId = account.id,
                        newInitialBalanceCents = nextInitial,
                        newBalanceCents = actualBalanceCents,
                        updatedAtMs = nowMs,
                    )
                    val refreshed = accountRepo.getById(account.id)
                        ?: account.copy(
                            initialBalanceCents = nextInitial,
                            balanceCents = actualBalanceCents,
                            updatedAtMs = nowMs,
                        )
                    ReconcileResult(
                        account = refreshed,
                        diffCents = preview.diffCents,
                        mode = mode,
                        adjustmentTransaction = null,
                    )
                }

                ReconcileMode.POST_ADJUSTMENT_TRANSACTION -> {
                    if (preview.adjustmentAmountCents !in 1L..Money.MAX_CENTS) {
                        throw DomainValidationException("差额超出单笔对账账单允许上限，请改用调整期初余额")
                    }
                    val txKind = preview.suggestedTxKind
                        ?: throw DomainValidationException("无法确定对账调整方向")
                    val targetLedgerId = ledgerId
                        ?: ledgerRepo.getDefault()?.id
                        ?: ledgerRepo.getAll().firstOrNull()?.id
                        ?: throw DomainValidationException("未找到可用账本")
                    val direction = if (txKind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                    val fallbackCatId = categoryRepo.getFallbackCategory(direction)?.id
                    val tx = commitTransaction.addInTransaction(
                        TransactionDraft(
                            ledgerId = targetLedgerId,
                            type = txKind,
                            amountCents = preview.adjustmentAmountCents,
                            categoryId = fallbackCatId,
                            accountId = account.id,
                            merchant = "余额对账",
                            note = note.trim().ifBlank { "余额对账" },
                            occurredAtMs = nowMs,
                            timeExplicit = true,
                            source = TransactionSource.MANUAL,
                            origin = "reconcile",
                            reviewState = TransactionReviewState.POSTED,
                        ),
                    )
                    val refreshed = accountRepo.getById(account.id)
                        ?: account.copy(balanceCents = actualBalanceCents, updatedAtMs = nowMs)
                    ReconcileResult(
                        account = refreshed,
                        diffCents = preview.diffCents,
                        mode = mode,
                        adjustmentTransaction = tx,
                    )
                }
            }
        }
    }

    private fun validateTargetBalance(actualBalanceCents: Long) {
        if (actualBalanceCents !in -Money.MAX_CENTS..Money.MAX_CENTS) {
            throw DomainValidationException("目标余额超出允许范围：$actualBalanceCents")
        }
    }

    private fun buildPreview(account: Account, actualBalanceCents: Long): ReconcilePreview {
        val diffCents = Math.subtractExact(actualBalanceCents, account.balanceCents)
        val suggestedKind = when {
            diffCents == 0L -> null
            account.accountType == AccountType.ASSET ->
                if (diffCents > 0L) TransactionKind.INCOME else TransactionKind.EXPENSE
            else ->
                if (diffCents > 0L) TransactionKind.EXPENSE else TransactionKind.INCOME
        }
        return ReconcilePreview(
            accountId = account.id,
            accountName = account.name,
            accountType = account.accountType,
            currentBalanceCents = account.balanceCents,
            actualBalanceCents = actualBalanceCents,
            diffCents = diffCents,
            suggestedTxKind = suggestedKind,
            adjustmentAmountCents = abs(diffCents),
        )
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountEffect
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import java.math.BigInteger
import java.util.UUID

/** Input command for creating or updating a bookkeeping transaction. */
data class TransactionDraft(
    val uid: String = UUID.randomUUID().toString(),
    val ledgerId: Long,
    val type: TransactionKind,
    val amountCents: Long,
    val categoryId: Long? = null,
    val accountId: Long? = null,
    val toAccountId: Long? = null,
    val refundOfId: Long? = null,
    val merchant: String = "",
    val note: String = "",
    val occurredAtMs: Long,
    val timeExplicit: Boolean = true,
    val source: TransactionSource = TransactionSource.MANUAL,
    val origin: String = "",
    val externalTxId: String? = null,
    val externalRefundId: String? = null,
    val reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    val duplicateOfId: Long? = null,
    val recurringRuleId: Long? = null,
    val recurringDueDay: Long? = null,
    val importBatchId: Long? = null,
    val identities: List<TransactionIdentity> = emptyList(),
    val discountCents: Long = 0L,
    val importedCreatedAtMs: Long? = null,
)

/**
 * Atomic transaction write authority enforcing all QingJian bookkeeping invariants:
 * - Strict integer-cent range (`1..Money.MAX_CENTS`) and overflow-checked balance deltas.
 * - `TRANSFER` requires two distinct accounts (`accountId != toAccountId`) and `categoryId == null`.
 * - `REFUND` requires `refundOfId != null` targeting a root `EXPENSE` with `sum(refunds) <= orig.amountCents`.
 * - Editing an `EXPENSE` rejects reducing `amountCents < sum(linkedRefunds)` or changing its type.
 * - Computes exact signed `accountEffectCents` / `toAccountEffectCents` via [BookkeepingMath] and
 *   applies exact `delta = newEffect - oldEffect` inside [TransactionRunner.inTransaction].
 */
class CommitTransactionUseCase(
    private val txRunner: TransactionRunner,
    private val ledgerRepo: LedgerRepositoryPort,
    private val accountRepo: AccountRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
    private val categoryRepo: CategoryRepositoryPort? = null,
) {
    suspend fun add(draft: TransactionDraft): Transaction = txRunner.inTransaction {
        addInTransaction(draft)
    }

    suspend fun update(transactionId: Long, draft: TransactionDraft): Transaction = txRunner.inTransaction {
        updateInTransaction(transactionId, draft)
    }

    suspend fun delete(transactionId: Long, cascadeRefunds: Boolean = false): Boolean = txRunner.inTransaction {
        deleteInTransaction(transactionId, cascadeRefunds)
    }

    suspend fun undo(
        transactionId: Long,
        expectedUid: String,
        cascadeRefunds: Boolean = false,
    ): Boolean = txRunner.inTransaction {
        undoInTransaction(transactionId, expectedUid, cascadeRefunds)
    }

    internal suspend fun addInTransaction(draft: TransactionDraft): Transaction {
        val nowMs = clock.nowMillis()
        val createdAtMs = resolveCreatedAtMsForInsert(draft = draft, nowMs = nowMs)
        val resolved = validateAndResolve(draft = draft, existing = null)
        val deltas = buildBalanceDeltas(
            old = null,
            newAccountId = resolved.accountId,
            newToAccountId = resolved.toAccountId,
            newEffect = resolved.effect,
        )
        applyBalanceDeltas(deltas, nowMs)

        val entity = Transaction(
            id = 0L,
            uid = resolved.uid,
            ledgerId = draft.ledgerId,
            type = draft.type,
            amountCents = draft.amountCents,
            categoryId = resolved.categoryId,
            accountId = resolved.accountId,
            toAccountId = resolved.toAccountId,
            accountEffectCents = resolved.effect.fromAccountDeltaCents,
            toAccountEffectCents = resolved.effect.toAccountDeltaCents,
            refundOfId = resolved.refundOfId,
            merchant = draft.merchant.trim(),
            note = draft.note.trim(),
            occurredAtMs = draft.occurredAtMs,
            timeExplicit = draft.timeExplicit,
            source = draft.source,
            origin = draft.origin,
            externalTxId = draft.externalTxId?.trim()?.ifBlank { null },
            externalRefundId = draft.externalRefundId?.trim()?.ifBlank { null },
            reviewState = draft.reviewState,
            duplicateOfId = draft.duplicateOfId,
            recurringRuleId = draft.recurringRuleId,
            recurringDueDay = draft.recurringDueDay,
            importBatchId = draft.importBatchId,
            createdAtMs = createdAtMs,
            updatedAtMs = nowMs,
            discountCents = resolved.discountCents,
        )
        val insertedId = txRepo.insert(entity)
        persistIdentities(insertedId, draft.identities)
        return entity.copy(id = insertedId)
    }

    private fun resolveCreatedAtMsForInsert(draft: TransactionDraft, nowMs: Long): Long {
        val imported = draft.importedCreatedAtMs ?: return nowMs
        if (draft.source != TransactionSource.IMPORT) {
            throw DomainValidationException("仅导入账单可指定历史录入时间")
        }
        if (imported !in 1L..CsvCodecSupport.MAX_EPOCH_MS) {
            throw DomainValidationException("历史录入时间无效")
        }
        return imported
    }

    internal suspend fun updateInTransaction(transactionId: Long, draft: TransactionDraft): Transaction {
        val nowMs = clock.nowMillis()
        val old = txRepo.getById(transactionId)
            ?: throw DomainValidationException("待修改的账单不存在：$transactionId")

        if (old.type == TransactionKind.EXPENSE) {
            val linkedRefundSum = txRepo.sumLinkedRefunds(old.id)
            if (linkedRefundSum > 0L) {
                if (draft.type != TransactionKind.EXPENSE) {
                    throw DomainValidationException("存在关联退款的支出不可更改交易类型")
                }
                if (draft.ledgerId != old.ledgerId) {
                    throw DomainValidationException("存在关联退款的支出不可更改所属账本")
                }
                if (draft.reviewState == TransactionReviewState.REVIEW &&
                    txRepo.getLinkedRefunds(old.id).any { it.reviewState == TransactionReviewState.POSTED }
                ) {
                    throw DomainValidationException("存在已入账关联退款的支出不可降级为待核对")
                }
                if (draft.amountCents < linkedRefundSum) {
                    throw DomainValidationException("支出金额不能小于已关联退款总额")
                }
            }
        }

        val resolved = validateAndResolve(draft = draft, existing = old)
        val deltas = buildBalanceDeltas(
            old = old,
            newAccountId = resolved.accountId,
            newToAccountId = resolved.toAccountId,
            newEffect = resolved.effect,
        )
        applyBalanceDeltas(deltas, nowMs)

        val updated = old.copy(
            ledgerId = draft.ledgerId,
            type = draft.type,
            amountCents = draft.amountCents,
            categoryId = resolved.categoryId,
            accountId = resolved.accountId,
            toAccountId = resolved.toAccountId,
            accountEffectCents = resolved.effect.fromAccountDeltaCents,
            toAccountEffectCents = resolved.effect.toAccountDeltaCents,
            refundOfId = resolved.refundOfId,
            merchant = draft.merchant.trim(),
            note = draft.note.trim(),
            occurredAtMs = draft.occurredAtMs,
            timeExplicit = draft.timeExplicit,
            source = draft.source,
            origin = draft.origin,
            externalTxId = draft.externalTxId?.trim()?.ifBlank { null },
            externalRefundId = draft.externalRefundId?.trim()?.ifBlank { null },
            reviewState = draft.reviewState,
            duplicateOfId = draft.duplicateOfId,
            updatedAtMs = nowMs,
            discountCents = resolved.discountCents,
        )
        txRepo.update(updated)
        if (draft.identities.isNotEmpty()) {
            val existingIds = identityRepo.getByTransactionId(old.id)
            val merged = TransactionIdentities.mergeNonConflictingIdentities(existingIds, draft.identities)
            identityRepo.upsertAll(old.id, merged)
        }
        return updated
    }

    internal suspend fun deleteInTransaction(transactionId: Long, cascadeRefunds: Boolean): Boolean {
        val nowMs = clock.nowMillis()
        val old = txRepo.getById(transactionId) ?: return false
        val linkedRefunds = txRepo.getLinkedRefunds(old.id)
        if (linkedRefunds.isNotEmpty()) {
            if (!cascadeRefunds) {
                throw DomainValidationException("该支出存在关联退款，请先删除退款或选择级联删除")
            }
            for (child in linkedRefunds) {
                reverseAndDeleteSingle(child, nowMs)
            }
        }
        reverseAndDeleteSingle(old, nowMs)
        return true
    }

    internal suspend fun undoInTransaction(
        transactionId: Long,
        expectedUid: String,
        cascadeRefunds: Boolean,
    ): Boolean {
        if (expectedUid.isBlank()) return false
        val old = txRepo.getById(transactionId) ?: return false
        if (old.uid != expectedUid) return false
        return deleteInTransaction(transactionId, cascadeRefunds)
    }

    private suspend fun reverseAndDeleteSingle(tx: Transaction, nowMs: Long) {
        val deltas = buildBalanceDeltas(
            old = tx,
            newAccountId = null,
            newToAccountId = null,
            newEffect = AccountEffect(0L, 0L),
        )
        applyBalanceDeltas(deltas, nowMs)
        identityRepo.deleteByTransactionId(tx.id)
        txRepo.deleteById(tx.id)
    }

    private suspend fun validateAndResolve(
        draft: TransactionDraft,
        existing: Transaction?,
    ): ResolvedMutation {
        if (draft.amountCents !in 1L..Money.MAX_CENTS) {
            throw DomainValidationException("交易金额须在 0.01 元至上限范围内")
        }
        try {
            BookkeepingMath.validateDiscountCents(draft.type, draft.amountCents, draft.discountCents)
        } catch (e: IllegalArgumentException) {
            throw DomainValidationException(e.message ?: "优惠金额无效")
        }
        if (draft.occurredAtMs <= 0L) {
            throw DomainValidationException("交易时间无效")
        }
        val uid = (existing?.uid ?: draft.uid).trim()
        if (uid.isBlank()) {
            throw DomainValidationException("账单 UID 不能为空")
        }
        if (ledgerRepo.getById(draft.ledgerId) == null) {
            throw DomainValidationException("所属账本不存在：${draft.ledgerId}")
        }

        return when (draft.type) {
            TransactionKind.TRANSFER -> resolveTransfer(uid, draft)
            TransactionKind.REFUND -> resolveRefund(uid, draft, existing)
            TransactionKind.EXPENSE,
            TransactionKind.INCOME,
            -> resolveStandard(uid, draft)
        }
    }

    private suspend fun resolveTransfer(uid: String, draft: TransactionDraft): ResolvedMutation {
        if (draft.refundOfId != null) {
            throw DomainValidationException("转账不可关联原支出退款")
        }
        val fromId = draft.accountId ?: throw DomainValidationException("转账必须选择转出账户")
        val toId = draft.toAccountId ?: throw DomainValidationException("转账必须选择转入账户")
        if (fromId == toId) {
            throw DomainValidationException("转出账户与转入账户不能相同")
        }
        val fromAccount = accountRepo.getById(fromId)
            ?: throw DomainValidationException("转出账户不存在：$fromId")
        val toAccount = accountRepo.getById(toId)
            ?: throw DomainValidationException("转入账户不存在：$toId")
        val effect = if (draft.reviewState == TransactionReviewState.POSTED) {
            BookkeepingMath.computeAccountEffect(
                kind = TransactionKind.TRANSFER,
                amountCents = draft.amountCents,
                fromType = fromAccount.accountType,
                toType = toAccount.accountType,
                sameAccount = false,
            )
        } else {
            AccountEffect(0L, 0L)
        }
        return ResolvedMutation(
            uid = uid,
            categoryId = null,
            accountId = fromId,
            toAccountId = toId,
            refundOfId = null,
            effect = effect,
            discountCents = 0L,
        )
    }

    private suspend fun resolveRefund(
        uid: String,
        draft: TransactionDraft,
        existing: Transaction?,
    ): ResolvedMutation {
        if (draft.toAccountId != null) {
            throw DomainValidationException("退款不可指定转入账户")
        }
        val origId = draft.refundOfId ?: throw DomainValidationException("退款必须关联原支出账单")
        if (existing != null && origId == existing.id) {
            throw DomainValidationException("退款不能关联自身")
        }
        val orig = txRepo.getById(origId)
            ?: throw DomainValidationException("关联的原支出账单不存在：$origId")
        if (orig.type != TransactionKind.EXPENSE || orig.refundOfId != null) {
            throw DomainValidationException("退款只能关联根支出账单")
        }
        if (draft.ledgerId != orig.ledgerId) {
            throw DomainValidationException("退款必须与原支出属于同一账本")
        }
        if (orig.reviewState == TransactionReviewState.REVIEW && draft.reviewState == TransactionReviewState.POSTED) {
            throw DomainValidationException("待核对的原支出不可关联已入账退款")
        }

        val otherRefundTotal = if (existing == null) {
            BigInteger.valueOf(txRepo.sumLinkedRefunds(orig.id))
        } else {
            txRepo.getLinkedRefunds(orig.id)
                .asSequence()
                .filter { it.id != existing.id }
                .fold(BigInteger.ZERO) { acc, row -> acc.add(BigInteger.valueOf(row.amountCents)) }
        }
        val candidateTotal = otherRefundTotal.add(BigInteger.valueOf(draft.amountCents))
        if (candidateTotal > BigInteger.valueOf(orig.amountCents)) {
            throw DomainValidationException("累计退款金额不能超过原支出金额")
        }

        val resolvedAccountId = draft.accountId ?: orig.accountId
        val resolvedCategoryId = RefundCategoryPolicy.resolve(
            candidateCategoryId = draft.categoryId,
            originalCategoryId = orig.categoryId,
            categoryRepo = categoryRepo,
            preferOriginal = false,
            preserveUnknownLegacyId = true,
        )
        val effect = computeSingleAccountEffect(
            kind = TransactionKind.REFUND,
            amountCents = draft.amountCents,
            accountId = resolvedAccountId,
            reviewState = draft.reviewState,
        )
        return ResolvedMutation(
            uid = uid,
            categoryId = resolvedCategoryId,
            accountId = resolvedAccountId,
            toAccountId = null,
            refundOfId = orig.id,
            effect = effect,
            discountCents = 0L,
        )
    }

    private suspend fun resolveStandard(uid: String, draft: TransactionDraft): ResolvedMutation {
        if (draft.toAccountId != null) {
            throw DomainValidationException("普通收支不可指定转入账户")
        }
        if (draft.refundOfId != null) {
            throw DomainValidationException("仅退款类型可关联原支出")
        }
        val effect = computeSingleAccountEffect(
            kind = draft.type,
            amountCents = draft.amountCents,
            accountId = draft.accountId,
            reviewState = draft.reviewState,
        )
        return ResolvedMutation(
            uid = uid,
            categoryId = draft.categoryId,
            accountId = draft.accountId,
            toAccountId = null,
            refundOfId = null,
            effect = effect,
            discountCents = draft.discountCents,
        )
    }

    private suspend fun computeSingleAccountEffect(
        kind: TransactionKind,
        amountCents: Long,
        accountId: Long?,
        reviewState: TransactionReviewState,
    ): AccountEffect {
        if (accountId == null) return AccountEffect(0L, 0L)
        val account = accountRepo.getById(accountId)
            ?: throw DomainValidationException("关联账户不存在：$accountId")
        if (reviewState != TransactionReviewState.POSTED) return AccountEffect(0L, 0L)
        return BookkeepingMath.computeAccountEffect(
            kind = kind,
            amountCents = amountCents,
            fromType = account.accountType,
        )
    }

    private fun buildBalanceDeltas(
        old: Transaction?,
        newAccountId: Long?,
        newToAccountId: Long?,
        newEffect: AccountEffect,
    ): Map<Long, Long> {
        val deltas = LinkedHashMap<Long, Long>()
        fun addDelta(accountId: Long?, delta: Long) {
            if (accountId == null || delta == 0L) return
            val merged = Math.addExact(deltas.getOrDefault(accountId, 0L), delta)
            if (merged == 0L) deltas.remove(accountId) else deltas[accountId] = merged
        }
        if (old != null) {
            addDelta(old.accountId, Math.negateExact(old.accountEffectCents))
            addDelta(old.toAccountId, Math.negateExact(old.toAccountEffectCents))
        }
        addDelta(newAccountId, newEffect.fromAccountDeltaCents)
        addDelta(newToAccountId, newEffect.toAccountDeltaCents)
        return deltas
    }

    private suspend fun applyBalanceDeltas(deltas: Map<Long, Long>, nowMs: Long) {
        for ((accountId, delta) in deltas) {
            if (delta == 0L) continue
            val account = accountRepo.getById(accountId)
                ?: throw DomainValidationException("待更新余额的账户不存在：$accountId")
            BookkeepingMath.safeAddBalance(account.balanceCents, delta)
            accountRepo.applyBalanceDelta(accountId, delta, nowMs)
        }
    }

    private suspend fun persistIdentities(transactionId: Long, identities: List<TransactionIdentity>) {
        if (identities.isEmpty()) return
        val valid = TransactionIdentities.mergeNonConflictingIdentities(emptyList(), identities)
        if (valid.isNotEmpty()) {
            identityRepo.upsertAll(transactionId, valid)
        }
    }

    private data class ResolvedMutation(
        val uid: String,
        val categoryId: Long?,
        val accountId: Long?,
        val toAccountId: Long?,
        val refundOfId: Long?,
        val effect: AccountEffect,
        val discountCents: Long,
    )
}

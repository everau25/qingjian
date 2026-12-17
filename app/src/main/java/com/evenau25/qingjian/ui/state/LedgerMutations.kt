/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import android.database.sqlite.SQLiteConstraintException
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import java.util.UUID

/** Pure IO-thread domain mutation helpers invoked by [LedgerViewModel]. */
internal class LedgerMutations(
    private val data: QingJianDataLayer,
    private val prefsRepo: AppPreferencesRepository,
) {
    suspend fun saveTransaction(draft: TransactionDraft, editTransactionId: Long?): Transaction =
        if (editTransactionId != null && editTransactionId > 0L) {
            data.commitTransactionUseCase.update(editTransactionId, draft)
        } else {
            data.commitTransactionUseCase.add(draft)
        }

    suspend fun deleteTransactionWithSnapshot(txId: Long): Transaction {
        val snapshot = data.transactionRepository.getById(txId)
            ?: throw DomainValidationException("账单不存在或已被删除")
        data.commitTransactionUseCase.delete(txId, cascadeRefunds = false)
        return snapshot
    }

    suspend fun restoreTransaction(tx: Transaction): Transaction =
        data.commitTransactionUseCase.add(
            TransactionDraft(
                uid = tx.uid,
                ledgerId = tx.ledgerId,
                type = tx.type,
                amountCents = tx.amountCents,
                categoryId = tx.categoryId,
                accountId = tx.accountId,
                toAccountId = tx.toAccountId,
                refundOfId = tx.refundOfId,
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
            ),
        )

    suspend fun deleteTransactionsBatch(ids: Set<Long>): Int {
        val loaded = ids.mapNotNull { data.transactionRepository.getById(it) }
        val ordered = loaded.filter { it.type == TransactionKind.REFUND } +
            loaded.filter { it.type != TransactionKind.REFUND }
        var count = 0
        data.txRunner.inTransaction {
            for (tx in ordered) {
                if (data.commitTransactionUseCase.delete(tx.id, cascadeRefunds = false)) {
                    count += 1
                }
            }
        }
        return count
    }

    suspend fun saveAccount(account: Account): Long {
        val trimmedName = account.name.trim()
        if (trimmedName.isEmpty()) throw DomainValidationException("请输入账户名称")
        val normalized = normalizeAccountName(trimmedName)
        val nowMs = data.clock.nowMillis()
        return data.txRunner.inTransaction {
            val duplicate = data.accountRepository.getByNormalizedName(normalized)
            if (duplicate != null && duplicate.id != account.id) {
                throw DomainValidationException("已存在同名账户「${duplicate.name}」")
            }
            if (account.id > 0L) {
                val existing = data.accountRepository.getById(account.id)
                    ?: throw DomainValidationException("账户不存在")
                val diff = account.initialBalanceCents - existing.initialBalanceCents
                val nextBalance = BookkeepingMath.safeAddBalance(existing.balanceCents, diff)
                data.accountRepository.upsert(
                    existing.copy(
                        name = trimmedName,
                        nameNormalized = normalized,
                        accountType = account.accountType,
                        kind = account.kind,
                        iconKey = account.iconKey.ifBlank { existing.iconKey },
                        colorHex = account.colorHex.ifBlank { existing.colorHex },
                        initialBalanceCents = account.initialBalanceCents,
                        balanceCents = nextBalance,
                        creditLimitCents = account.creditLimitCents,
                        billDay = account.billDay,
                        repayDay = account.repayDay,
                        includeInNetWorth = account.includeInNetWorth,
                        isArchived = account.isArchived,
                        sortOrder = account.sortOrder,
                        note = account.note.trim(),
                        updatedAtMs = nowMs,
                    ),
                )
            } else {
                data.accountRepository.upsert(
                    account.copy(
                        uid = account.uid.ifBlank { "acc_${UUID.randomUUID()}" },
                        name = trimmedName,
                        nameNormalized = normalized,
                        balanceCents = account.initialBalanceCents,
                        note = account.note.trim(),
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                )
            }
        }
    }

    suspend fun deleteOrArchiveAccount(accountId: Long): Boolean {
        val existing = data.accountRepository.getById(accountId)
            ?: throw DomainValidationException("账户不存在")
        return try {
            data.accountRepository.deleteById(accountId)
            true
        } catch (_: SQLiteConstraintException) {
            data.accountRepository.upsert(
                existing.copy(isArchived = true, updatedAtMs = data.clock.nowMillis()),
            )
            false
        }
    }

    suspend fun saveCategory(category: Category): Long {
        val trimmed = category.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入分类名称")
        val duplicate = data.categoryRepository.findByDirectionAndName(category.direction, trimmed)
        if (duplicate != null && duplicate.id != category.id) {
            throw DomainValidationException("同方向下已存在分类「$trimmed」")
        }
        return data.categoryRepository.upsert(
            category.copy(
                uid = category.uid.ifBlank { "cat_${UUID.randomUUID()}" },
                name = trimmed,
            ),
        )
    }

    suspend fun deleteCategory(categoryId: Long): Boolean {
        val existing = data.categoryRepository.getById(categoryId)
            ?: throw DomainValidationException("分类不存在")
        if (existing.isSystem) throw DomainValidationException("系统默认兜底分类不可删除")
        return try {
            data.categoryRepository.deleteById(categoryId)
            true
        } catch (_: SQLiteConstraintException) {
            data.categoryRepository.upsert(existing.copy(isArchived = true))
            false
        }
    }

    suspend fun saveLedger(ledger: Ledger): Long {
        val trimmed = ledger.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入账本名称")
        return data.ledgerRepository.upsert(
            ledger.copy(
                uid = ledger.uid.ifBlank { "ledger_${UUID.randomUUID()}" },
                name = trimmed,
                createdAtMs = if (ledger.createdAtMs > 0L) ledger.createdAtMs else data.clock.nowMillis(),
            ),
        )
    }

    suspend fun deleteLedger(ledgerId: Long) {
        val all = data.ledgerRepository.getAll()
        if (all.size <= 1) throw DomainValidationException("至少保留一个账本")
        val target = all.firstOrNull { it.id == ledgerId }
            ?: throw DomainValidationException("账本不存在")
        if (target.isDefault) throw DomainValidationException("默认账本不可删除")
        try {
            data.ledgerRepository.deleteById(ledgerId)
        } catch (_: SQLiteConstraintException) {
            throw DomainValidationException("该账本下仍有账单或规则，请先清空后再删除")
        }
        if (prefsRepo.current.activeLedgerId == ledgerId) {
            all.firstOrNull { it.id != ledgerId }?.let { prefsRepo.setActiveLedgerId(it.id) }
        }
    }

    suspend fun saveTemplate(template: TransactionTemplate): Long {
        val trimmed = template.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入模板名称")
        return data.templateRepository.upsert(
            template.copy(
                uid = template.uid.ifBlank { "tpl_${UUID.randomUUID()}" },
                name = trimmed,
            ),
        )
    }

    suspend fun saveBudget(budget: Budget): Long {
        if (budget.limitCents <= 0L) throw DomainValidationException("预算金额必须大于 0")
        return data.budgetRepository.upsert(budget.copy(updatedAtMs = data.clock.nowMillis()))
    }

    suspend fun saveRecurringRule(rule: RecurringRule): Long {
        val trimmed = rule.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入规则名称")
        if (rule.amountCents <= 0L) throw DomainValidationException("金额必须大于 0")
        val id = data.recurringRepository.upsert(
            rule.copy(
                uid = rule.uid.ifBlank { "rec_${UUID.randomUUID()}" },
                name = trimmed,
                createdAtMs = if (rule.createdAtMs > 0L) rule.createdAtMs else data.clock.nowMillis(),
            ),
        )
        data.rescheduleAllAlarms()
        return id
    }

    suspend fun deleteRecurringRule(ruleId: Long) {
        data.recurringRepository.deleteById(ruleId)
        data.rescheduleAllAlarms()
    }

    suspend fun toggleRecurringRule(ruleId: Long, enabled: Boolean) {
        val existing = data.recurringRepository.getById(ruleId)
            ?: throw DomainValidationException("周期规则不存在")
        data.recurringRepository.upsert(existing.copy(isEnabled = enabled))
        data.rescheduleAllAlarms()
    }

    fun friendlyErrorMessage(error: Throwable): String = when (error) {
        is DomainValidationException -> error.message ?: "输入数据校验失败"
        is SQLiteConstraintException -> "操作违反数据约束，可能存在重名或关联记录"
        else -> error.message?.ifBlank { null } ?: "操作失败，请稍后重试"
    }
}

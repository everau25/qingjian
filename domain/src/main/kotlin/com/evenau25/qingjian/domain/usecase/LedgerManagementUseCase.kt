/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainConstraintException
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TRASH_RETENTION_MS
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.ImportBatchRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.port.TrashedTransactionRepositoryPort
import java.util.Locale
import java.util.UUID

/**
 * Pure-JVM domain management facade consolidating validation, lifecycle, archive-fallback,
 * batch-delete ordering, and edit-time merchant-learning rules across ledgers, accounts,
 * categories, budgets, recurring rules, merchant rules, and transactions.
 */
class LedgerManagementUseCase(
    private val txRunner: TransactionRunner,
    private val ledgerRepo: LedgerRepositoryPort,
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val channelDefaultRepo: ChannelDefaultRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val budgetRepo: BudgetRepositoryPort,
    private val recurringRepo: RecurringRepositoryPort,
    private val merchantRuleRepo: MerchantRuleRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val capturePipeline: CapturePipelineUseCase,
    private val clock: ClockPort = SystemClockPort,
    private val identityRepo: IdentityRepositoryPort? = null,
    private val importBatchRepo: ImportBatchRepositoryPort? = null,
    private val trashRepo: TrashedTransactionRepositoryPort? = null,
) {
    suspend fun saveTransaction(draft: TransactionDraft, editTransactionId: Long?): Transaction =
        saveTransactionWithLearning(
            draft = draft,
            editTransactionId = editTransactionId,
            transactionRepository = txRepo,
            commitAdd = { commitTransaction.add(it) },
            commitUpdate = { id, updatedDraft -> commitTransaction.update(id, updatedDraft) },
            learnMerchantCategory = { dir, merchant, categoryId ->
                capturePipeline.learnMerchantPreference(
                    direction = dir,
                    merchant = merchant,
                    categoryId = categoryId,
                    accountId = null,
                )
            },
        )

    suspend fun deleteTransactionWithSnapshot(txId: Long): Transaction = txRunner.inTransaction {
        val snapshot = txRepo.getById(txId)
            ?: throw DomainValidationException("账单不存在或已被删除")
        if (trashRepo != null) {
            archiveTransactionToTrashInTx(
                tx = snapshot,
                nowMs = clock.nowMillis(),
                ledgerRepo = ledgerRepo,
                accountRepo = accountRepo,
                categoryRepo = categoryRepo,
                txRepo = txRepo,
                identityRepo = identityRepo,
                trashRepo = trashRepo,
            )
        }
        commitTransaction.deleteInTransaction(txId, cascadeRefunds = false)
        snapshot
    }

    suspend fun restoreTransaction(tx: Transaction): Transaction = txRunner.inTransaction {
        val trashed = trashRepo?.findLatestByUid(tx.uid)
        if (trashRepo != null && trashed != null) {
            return@inTransaction restoreTrashedTransactionInTx(
                item = trashed,
                ledgerRepo = ledgerRepo,
                accountRepo = accountRepo,
                categoryRepo = categoryRepo,
                recurringRepo = recurringRepo,
                importBatchRepo = importBatchRepo,
                txRepo = txRepo,
                trashRepo = trashRepo,
                commitTransaction = commitTransaction,
            ).transaction
        }
        ensureTrashUidNotAlreadyLive(tx.uid, txRepo)
        commitTransaction.addInTransaction(tx.toReviewStateDraft(tx.reviewState))
    }

    suspend fun restoreFromTrash(trashId: Long): TrashRestoreResult = txRunner.inTransaction {
        val repo = trashRepo ?: throw DomainValidationException("回收站未就绪")
        val item = repo.getById(trashId)
            ?: throw DomainValidationException("回收站记录不存在或已被清理")
        restoreTrashedTransactionInTx(
            item = item,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            recurringRepo = recurringRepo,
            importBatchRepo = importBatchRepo,
            txRepo = txRepo,
            trashRepo = repo,
            commitTransaction = commitTransaction,
        )
    }

    suspend fun deleteTrashedPermanently(trashId: Long) {
        trashRepo?.deleteById(trashId)
    }

    suspend fun emptyTrash(): Int = trashRepo?.clearAll() ?: 0

    suspend fun purgeExpiredTrash(retentionMs: Long = TRASH_RETENTION_MS): Int {
        val repo = trashRepo ?: return 0
        val cutoffMs = (clock.nowMillis() - retentionMs).coerceAtLeast(0L)
        return repo.purgeOlderThan(cutoffMs)
    }

    suspend fun deleteTransactionsBatch(ids: Set<Long>): Int {
        if (ids.isEmpty()) return 0
        return txRunner.inTransaction {
            val loaded = ids.mapNotNull { txRepo.getById(it) }
            val ordered = loaded.filter { it.type == TransactionKind.REFUND } +
                loaded.filter { it.type != TransactionKind.REFUND }
            val nowMs = clock.nowMillis()
            var count = 0
            for (tx in ordered) {
                if (trashRepo != null) {
                    archiveTransactionToTrashInTx(
                        tx = tx,
                        nowMs = nowMs,
                        ledgerRepo = ledgerRepo,
                        accountRepo = accountRepo,
                        categoryRepo = categoryRepo,
                        txRepo = txRepo,
                        identityRepo = identityRepo,
                        trashRepo = trashRepo,
                    )
                }
                if (commitTransaction.deleteInTransaction(tx.id, cascadeRefunds = false)) {
                    count += 1
                }
            }
            count
        }
    }

    suspend fun updateTransactionReviewState(
        txId: Long,
        targetState: TransactionReviewState,
    ): Transaction = txRunner.inTransaction {
        val existing = txRepo.getById(txId)
            ?: throw DomainValidationException("账单不存在或已被删除")
        if (existing.reviewState == targetState) return@inTransaction existing
        commitTransaction.updateInTransaction(txId, existing.toReviewStateDraft(targetState))
    }

    suspend fun confirmTransactionsPostedBatch(ids: Set<Long>): Int {
        if (ids.isEmpty()) return 0
        return txRunner.inTransaction {
            val pending = ids.mapNotNull { txRepo.getById(it) }
                .filter { it.reviewState == TransactionReviewState.REVIEW }
            // Confirm parent expenses/non-refunds BEFORE linked refunds so refund invariants pass atomically.
            val ordered = pending.filter { it.type != TransactionKind.REFUND } +
                pending.filter { it.type == TransactionKind.REFUND }
            var count = 0
            for (tx in ordered) {
                commitTransaction.updateInTransaction(
                    tx.id,
                    tx.toReviewStateDraft(TransactionReviewState.POSTED),
                )
                count += 1
            }
            count
        }
    }

    private fun Transaction.toReviewStateDraft(targetState: TransactionReviewState): TransactionDraft =
        TransactionDraft(
            uid = uid,
            ledgerId = ledgerId,
            type = type,
            amountCents = amountCents,
            categoryId = categoryId,
            accountId = accountId,
            toAccountId = toAccountId,
            refundOfId = refundOfId,
            merchant = merchant,
            note = note,
            occurredAtMs = occurredAtMs,
            timeExplicit = timeExplicit,
            source = source,
            origin = origin,
            externalTxId = externalTxId,
            externalRefundId = externalRefundId,
            reviewState = targetState,
            duplicateOfId = duplicateOfId,
            recurringRuleId = recurringRuleId,
            recurringDueDay = recurringDueDay,
            importBatchId = importBatchId,
            discountCents = discountCents,
        )

    suspend fun saveAccount(account: Account): Long = saveAccountValidated(
        account = account,
        txRunner = txRunner,
        accountRepository = accountRepo,
        transactionRepository = txRepo,
        nowMs = clock.nowMillis(),
    )

    suspend fun restoreAccount(accountId: Long): Account = restoreAccountById(
        accountId = accountId,
        accountRepository = accountRepo,
        nowMs = clock.nowMillis(),
    )

    suspend fun setChannelDefault(channel: String, accountId: Long?) {
        val normalizedChannel = channel.trim().lowercase(Locale.ROOT)
        if (normalizedChannel !in CONFIGURABLE_CHANNELS) {
            throw DomainValidationException("不支持配置该自动记账渠道：$channel")
        }
        txRunner.inTransaction {
            if (accountId == null) {
                channelDefaultRepo.clearChannelDefault(normalizedChannel)
            } else {
                val target = accountRepo.getById(accountId)
                    ?: throw DomainValidationException("目标账户不存在")
                if (target.isArchived) {
                    throw DomainValidationException("已归档账户不可设为自动记账默认账户，请先恢复账户")
                }
                channelDefaultRepo.setChannelDefault(normalizedChannel, target.id)
            }
        }
    }

    suspend fun deleteOrArchiveAccountDetailed(accountId: Long): AccountDeleteResult =
        deleteOrArchiveAccountValidated(
            accountId = accountId,
            txRunner = txRunner,
            accountRepository = accountRepo,
            channelDefaultRepository = channelDefaultRepo,
            recurringRepository = recurringRepo,
            merchantRuleRepository = merchantRuleRepo,
            transactionRepository = txRepo,
            clock = clock,
        )

    suspend fun deleteOrArchiveAccount(accountId: Long): Boolean =
        deleteOrArchiveAccountDetailed(accountId).deleted

    suspend fun saveCategory(category: Category): Long {
        val trimmed = category.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入分类名称")
        return txRunner.inTransaction {
            val duplicate = categoryRepo.findByDirectionAndName(category.direction, trimmed)
            if (duplicate != null && duplicate.id != category.id) {
                val message = if (duplicate.isArchived) {
                    "同方向下已存在已归档分类「$trimmed」，可在已归档列表中恢复"
                } else {
                    "同方向下已存在分类「$trimmed」"
                }
                throw DomainValidationException(message)
            }
            categoryRepo.upsert(
                category.copy(
                    uid = category.uid.ifBlank { "cat_${UUID.randomUUID()}" },
                    name = trimmed,
                ),
            )
        }
    }

    suspend fun restoreCategory(categoryId: Long): Category = restoreCategoryById(
        categoryId = categoryId,
        categoryRepository = categoryRepo,
    )

    suspend fun deleteCategory(categoryId: Long): Boolean {
        val existing = categoryRepo.getById(categoryId)
            ?: throw DomainValidationException("分类不存在")
        if (existing.isSystem) throw DomainValidationException("系统默认兜底分类不可删除")
        return try {
            txRunner.inTransaction {
                categoryRepo.deleteById(categoryId)
                pruneOrphanedMerchantRules(merchantRuleRepo)
            }
            true
        } catch (_: DomainConstraintException) {
            categoryRepo.upsert(existing.copy(isArchived = true))
            false
        }
    }

    suspend fun saveLedger(ledger: Ledger): Long {
        val trimmed = ledger.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入账本名称")
        return ledgerRepo.upsert(
            ledger.copy(
                uid = ledger.uid.ifBlank { "ledger_${UUID.randomUUID()}" },
                name = trimmed,
                createdAtMs = if (ledger.createdAtMs > 0L) ledger.createdAtMs else clock.nowMillis(),
            ),
        )
    }

    /** Deletes a non-default, empty ledger and returns the first remaining fallback ledger ID. */
    suspend fun deleteLedger(ledgerId: Long): Long? {
        val all = ledgerRepo.getAll()
        if (all.size <= 1) throw DomainValidationException("至少保留一个账本")
        val target = all.firstOrNull { it.id == ledgerId }
            ?: throw DomainValidationException("账本不存在")
        if (target.isDefault) throw DomainValidationException("默认账本不可删除")
        try {
            ledgerRepo.deleteById(ledgerId)
        } catch (_: DomainConstraintException) {
            throw DomainValidationException("该账本下仍有账单或规则，请先清空后再删除")
        }
        return all.firstOrNull { it.id != ledgerId }?.id
    }

    suspend fun saveBudget(budget: Budget): Long {
        if (budget.limitCents <= 0L) throw DomainValidationException("预算金额必须大于 0")
        return txRunner.inTransaction {
            val conflict = budgetRepo.getByLedger(budget.ledgerId).any { other ->
                other.id != budget.id &&
                    other.categoryId == budget.categoryId &&
                    other.periodType == budget.periodType &&
                    other.yearMonth == budget.yearMonth
            }
            if (conflict) {
                throw DomainValidationException("该周期与分类下已存在预算，请直接编辑原预算")
            }
            budgetRepo.upsert(budget.copy(updatedAtMs = clock.nowMillis()))
        }
    }

    suspend fun deleteBudget(budgetId: Long) {
        budgetRepo.deleteById(budgetId)
    }

    suspend fun saveRecurringRule(rule: RecurringRule): Long {
        val trimmed = rule.name.trim()
        if (trimmed.isEmpty()) throw DomainValidationException("请输入规则名称")
        if (rule.type == TransactionKind.REFUND) {
            throw DomainValidationException("周期规则不支持退款类型")
        }
        if (rule.amountCents <= 0L) throw DomainValidationException("金额必须大于 0")
        if (rule.amountCents > Money.MAX_CENTS) throw DomainValidationException("金额超出允许范围")
        if (rule.intervalCount < 1) throw DomainValidationException("周期间隔必须大于 0")
        if (rule.timeOfDayMinutes !in 0..RunRecurringUseCase.END_OF_DAY_MINUTES) {
            throw DomainValidationException("执行时间无效")
        }
        if (rule.endEpochDay != null && rule.endEpochDay < rule.startEpochDay) {
            throw DomainValidationException("结束日期不可早于开始日期")
        }
        if (rule.nextDueEpochDay < rule.startEpochDay) {
            throw DomainValidationException("下次执行日期不可早于开始日期")
        }
        val sanitizedToAccountId: Long?
        val sanitizedCategoryId: Long?
        if (rule.type == TransactionKind.TRANSFER) {
            val toId = rule.toAccountId
            if (toId == null || toId <= 0L) {
                throw DomainValidationException("转账周期规则必须选择转入账户")
            }
            if (toId == rule.accountId) {
                throw DomainValidationException("转账转出与转入账户不能相同")
            }
            sanitizedToAccountId = toId
            sanitizedCategoryId = null
        } else {
            sanitizedToAccountId = null
            sanitizedCategoryId = rule.categoryId
        }
        return txRunner.inTransaction {
            if (ledgerRepo.getById(rule.ledgerId) == null) {
                throw DomainValidationException("所属账本不存在")
            }
            if (accountRepo.getById(rule.accountId) == null) {
                throw DomainValidationException("关联账户不存在")
            }
            if (sanitizedToAccountId != null && accountRepo.getById(sanitizedToAccountId) == null) {
                throw DomainValidationException("转入账户不存在")
            }
            if (rule.isEnabled) {
                val archived = findArchivedAccountForRecurring(rule.accountId, sanitizedToAccountId, accountRepo)
                if (archived != null) {
                    throw DomainValidationException(
                        "关联账户「${archived.name}」已归档，请先更换为启用账户或先暂停规则",
                    )
                }
            }
            if (sanitizedCategoryId != null) {
                val cat = categoryRepo.getById(sanitizedCategoryId)
                    ?: throw DomainValidationException("关联分类不存在")
                val expectedDir = if (rule.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                if (cat.direction != expectedDir) {
                    throw DomainValidationException("分类方向与周期规则类型不匹配")
                }
            }
            recurringRepo.upsert(
                rule.copy(
                    uid = rule.uid.ifBlank { "rec_${UUID.randomUUID()}" },
                    name = trimmed,
                    categoryId = sanitizedCategoryId,
                    toAccountId = sanitizedToAccountId,
                    createdAtMs = if (rule.createdAtMs > 0L) rule.createdAtMs else clock.nowMillis(),
                ),
            )
        }
    }

    suspend fun deleteRecurringRule(ruleId: Long) {
        recurringRepo.deleteById(ruleId)
    }

    suspend fun toggleRecurringRule(ruleId: Long, enabled: Boolean) {
        toggleRecurringRuleValidated(
            ruleId = ruleId,
            enabled = enabled,
            txRunner = txRunner,
            recurringRepository = recurringRepo,
            clock = clock,
            accountRepository = accountRepo,
        )
    }

    suspend fun saveMerchantRule(
        id: Long,
        direction: Direction,
        matchMode: MerchantMatchMode,
        pattern: String,
        categoryId: Long?,
        accountId: Long?,
    ): Long = saveMerchantRuleValidated(
        id = id,
        direction = direction,
        matchMode = matchMode,
        pattern = pattern,
        categoryId = categoryId,
        accountId = accountId,
        txRunner = txRunner,
        merchantRuleRepository = merchantRuleRepo,
        nowMs = clock.nowMillis(),
    )

    suspend fun deleteMerchantRule(ruleId: Long) {
        merchantRuleRepo.deleteById(ruleId)
    }

    companion object {
        const val CHANNEL_WECHAT: String = "wechat"
        const val CHANNEL_ALIPAY: String = "alipay"
        const val CHANNEL_ABC: String = "abc"

        val CONFIGURABLE_CHANNELS: Set<String> = setOf(
            CHANNEL_WECHAT,
            CHANNEL_ALIPAY,
            CHANNEL_ABC,
        )
    }
}

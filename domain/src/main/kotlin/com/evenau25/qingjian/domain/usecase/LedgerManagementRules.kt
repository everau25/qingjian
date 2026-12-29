/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.MerchantRuleMatcher
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainConstraintException
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.util.runSuspendCatching
import java.time.LocalDate
import java.util.UUID

/**
 * Atomic account create/update validation enforcing `BUG-024`:
 * - Rejects switching `ASSET <-> LIABILITY` when the account already has historical transactions,
 *   preserving historical `accountEffectCents` and balance invariants.
 * - Clears liability-only fields whenever persisted as [AccountType.ASSET].
 */
suspend fun saveAccountValidated(
    account: Account,
    txRunner: TransactionRunner,
    accountRepository: AccountRepositoryPort,
    transactionRepository: TransactionRepositoryPort,
    nowMs: Long,
): Long {
    val trimmedName = account.name.trim()
    if (trimmedName.isEmpty()) throw DomainValidationException("请输入账户名称")
    val normalized = normalizeAccountName(trimmedName)
    val isLiability = account.accountType == AccountType.LIABILITY
    val sanitizedLimit = if (isLiability) account.creditLimitCents else null
    val sanitizedBillDay = if (isLiability) account.billDay else null
    val sanitizedRepayDay = if (isLiability) account.repayDay else null

    return txRunner.inTransaction {
        val duplicate = accountRepository.getByNormalizedName(normalized)
        if (duplicate != null && duplicate.id != account.id) {
            val hint = if (duplicate.isArchived) {
                "已存在同名已归档账户「${duplicate.name}」，可在资产页已归档列表中恢复"
            } else {
                "已存在同名账户「${duplicate.name}」"
            }
            throw DomainValidationException(hint)
        }
        if (account.id > 0L) {
            val existing = accountRepository.getById(account.id)
                ?: throw DomainValidationException("账户不存在")
            if (account.accountType != existing.accountType) {
                if (transactionRepository.hasAnyForAccount(existing.id)) {
                    throw DomainValidationException("该账户已有历史流水，不可切换资产/负债属性，请新建对应账户并归档旧账户")
                }
            }
            val diff = account.initialBalanceCents - existing.initialBalanceCents
            val nextBalance = BookkeepingMath.safeAddBalance(existing.balanceCents, diff)
            accountRepository.upsert(
                existing.copy(
                    name = trimmedName,
                    nameNormalized = normalized,
                    accountType = account.accountType,
                    kind = account.kind,
                    iconKey = account.iconKey.ifBlank { existing.iconKey },
                    colorHex = account.colorHex.ifBlank { existing.colorHex },
                    initialBalanceCents = account.initialBalanceCents,
                    balanceCents = nextBalance,
                    creditLimitCents = sanitizedLimit,
                    billDay = sanitizedBillDay,
                    repayDay = sanitizedRepayDay,
                    includeInNetWorth = account.includeInNetWorth,
                    isArchived = account.isArchived,
                    sortOrder = account.sortOrder,
                    note = account.note.trim(),
                    updatedAtMs = nowMs,
                ),
            )
        } else {
            accountRepository.upsert(
                account.copy(
                    uid = account.uid.ifBlank { "acc_${UUID.randomUUID()}" },
                    name = trimmedName,
                    nameNormalized = normalized,
                    balanceCents = account.initialBalanceCents,
                    creditLimitCents = sanitizedLimit,
                    billDay = sanitizedBillDay,
                    repayDay = sanitizedRepayDay,
                    note = account.note.trim(),
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            )
        }
    }
}

/** Restores an archived account by ID, returning immediately if already active. */
suspend fun restoreAccountById(
    accountId: Long,
    accountRepository: AccountRepositoryPort,
    nowMs: Long,
): Account {
    val existing = accountRepository.getById(accountId)
        ?: throw DomainValidationException("账户不存在")
    if (!existing.isArchived) return existing
    val restored = existing.copy(isArchived = false, updatedAtMs = nowMs)
    accountRepository.upsert(restored)
    return restored
}

/** Restores an archived category by ID, returning immediately if already active. */
suspend fun restoreCategoryById(
    categoryId: Long,
    categoryRepository: CategoryRepositoryPort,
): Category {
    val existing = categoryRepository.getById(categoryId)
        ?: throw DomainValidationException("分类不存在")
    if (!existing.isArchived) return existing
    val restored = existing.copy(isArchived = false)
    categoryRepository.upsert(restored)
    return restored
}

/**
 * Returns `true` only when an existing transaction edit explicitly selected or changed the
 * category (or switched transaction type into an `EXPENSE`/`INCOME` with a concrete category).
 * Pure note/amount/account/time/merchant edits never overwrite or reinforce learned rules.
 */
fun shouldLearnMerchantCategoryOnSave(
    previous: Transaction?,
    saved: Transaction,
    editTransactionId: Long?,
): Boolean {
    if (editTransactionId == null || editTransactionId <= 0L) return false
    if (previous == null) return false
    if (saved.type != TransactionKind.EXPENSE && saved.type != TransactionKind.INCOME) return false
    if (saved.merchant.isBlank() || saved.categoryId == null) return false
    return saved.categoryId != previous.categoryId || saved.type != previous.type
}

/** Commits a new or edited transaction and silently learns merchant category only when explicitly changed. */
suspend fun saveTransactionWithLearning(
    draft: TransactionDraft,
    editTransactionId: Long?,
    transactionRepository: TransactionRepositoryPort,
    commitAdd: suspend (TransactionDraft) -> Transaction,
    commitUpdate: suspend (Long, TransactionDraft) -> Transaction,
    learnMerchantCategory: suspend (Direction, String, Long) -> Unit,
): Transaction {
    val editId = editTransactionId?.takeIf { it > 0L }
    val previous = editId?.let { transactionRepository.getById(it) }
    val saved = if (editId != null) {
        commitUpdate(editId, draft)
    } else {
        commitAdd(draft)
    }
    val learnedCategoryId = saved.categoryId
    if (learnedCategoryId != null && shouldLearnMerchantCategoryOnSave(previous, saved, editId)) {
        val dir = if (saved.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
        runSuspendCatching {
            learnMerchantCategory(dir, saved.merchant, learnedCategoryId)
        }
    }
    return saved
}

/**
 * Atomic merchant-rule create/update validation enforcing `BUG-030b`:
 * - Allows pure "merchant -> account" rules (`categoryId == null && accountId != null`).
 * - Validates unique key `(direction, matchMode, patternNormalized)` inside [TransactionRunner]
 *   BEFORE persistence `upsert` (`OnConflictStrategy.REPLACE`), rejecting collisions with another
 *   rule instead of silently overwriting and destroying it.
 */
suspend fun saveMerchantRuleValidated(
    id: Long,
    direction: Direction,
    matchMode: MerchantMatchMode,
    pattern: String,
    categoryId: Long?,
    accountId: Long?,
    txRunner: TransactionRunner,
    merchantRuleRepository: MerchantRuleRepositoryPort,
    nowMs: Long,
): Long {
    val trimmed = pattern.trim()
    if (trimmed.length < 2) throw DomainValidationException("商户或关键字至少 2 个字符")
    if (categoryId == null && accountId == null) throw DomainValidationException("请至少指定目标分类或账户")
    val normalized = if (matchMode == MerchantMatchMode.CONTAINS_KEYWORD) {
        MerchantRuleMatcher.normalizeKeywordKey(trimmed)
    } else {
        MerchantRuleMatcher.normalizeMerchantKey(trimmed)
    }
    if (normalized.length < 2) throw DomainValidationException("有效关键字字符不足")

    return txRunner.inTransaction {
        val existing = merchantRuleRepository.findByKey(direction, matchMode, normalized)
        if (existing != null && existing.id != id) {
            val hint = if (id > 0L) {
                "已存在相同方向与匹配方式的规则「${existing.pattern}」，请修改关键字或直接编辑原规则"
            } else {
                "已存在相同方向与匹配方式的规则「${existing.pattern}」，请直接编辑原规则"
            }
            throw DomainValidationException(hint)
        }
        val currentById = if (id > 0L) {
            existing ?: merchantRuleRepository.getAll().firstOrNull { it.id == id }
        } else {
            null
        }
        if (id > 0L && currentById == null) {
            throw DomainValidationException("待编辑的商户规则不存在或已被删除")
        }
        val effectiveId = if (id > 0L) id else 0L
        val preservedHitCount = (currentById?.hitCount ?: 1).coerceAtLeast(1)
        merchantRuleRepository.upsert(
            MerchantRule(
                id = effectiveId,
                direction = direction,
                matchMode = matchMode,
                pattern = trimmed.take(60),
                patternNormalized = normalized,
                categoryId = categoryId,
                accountId = accountId,
                isAutoLearned = false,
                hitCount = preservedHitCount,
                updatedAtMs = nowMs,
            ),
        )
    }
}

/** Detailed outcome of deleting or auto-archiving an account. */
data class AccountDeleteResult(
    val deleted: Boolean,
    val pausedRecurringCount: Int = 0,
    val hasTransactions: Boolean = false,
)

/** Returns the first archived account referenced by a recurring rule (`accountId` or `toAccountId`), or `null`. */
internal suspend fun findArchivedAccountForRecurring(
    accountId: Long,
    toAccountId: Long?,
    accountRepository: AccountRepositoryPort,
): Account? {
    accountRepository.getById(accountId)?.takeIf { it.isArchived }?.let { return it }
    if (toAccountId != null) {
        accountRepository.getById(toAccountId)?.takeIf { it.isArchived }?.let { return it }
    }
    return null
}

/**
 * Deletes an unreferenced account (pruning any empty-shell merchant rules in the same transaction)
 * or archives a referenced account while clearing non-default channel bindings and auto-pausing
 * any enabled recurring rules bound to that account so closed cards are never silently charged.
 */
internal suspend fun deleteOrArchiveAccountValidated(
    accountId: Long,
    txRunner: TransactionRunner,
    accountRepository: AccountRepositoryPort,
    channelDefaultRepository: ChannelDefaultRepositoryPort,
    recurringRepository: RecurringRepositoryPort,
    merchantRuleRepository: MerchantRuleRepositoryPort,
    transactionRepository: TransactionRepositoryPort,
    clock: ClockPort,
): AccountDeleteResult {
    val existing = accountRepository.getById(accountId)
        ?: throw DomainValidationException("账户不存在")
    return try {
        txRunner.inTransaction {
            accountRepository.deleteById(accountId)
            pruneOrphanedMerchantRules(merchantRuleRepository)
        }
        AccountDeleteResult(deleted = true)
    } catch (_: DomainConstraintException) {
        txRunner.inTransaction {
            val latest = accountRepository.getById(accountId) ?: existing
            accountRepository.upsert(
                latest.copy(isArchived = true, updatedAtMs = clock.nowMillis()),
            )
            val boundChannels = channelDefaultRepository.getAll()
                .filter { it.accountId == accountId && it.channel != AccountChannelResolver.CHANNEL_DEFAULT }
            for (binding in boundChannels) {
                channelDefaultRepository.clearChannelDefault(binding.channel)
            }
            val boundRecurring = recurringRepository.getAll()
                .filter { it.isEnabled && (it.accountId == accountId || it.toAccountId == accountId) }
            for (rule in boundRecurring) {
                recurringRepository.upsert(rule.copy(isEnabled = false))
            }
            AccountDeleteResult(
                deleted = false,
                pausedRecurringCount = boundRecurring.size,
                hasTransactions = transactionRepository.hasAnyForAccount(accountId),
            )
        }
    }
}

/**
 * Atomically toggles a recurring rule. When re-enabling a previously disabled rule whose
 * `nextDueEpochDay` fell behind `today`, advances `nextDueEpochDay` along its original anchor
 * schedule to the earliest due date `>= today` so paused periods are never backfilled in bulk.
 * Rejects enabling any rule whose bound account (`accountId` or `toAccountId`) is archived.
 */
suspend fun toggleRecurringRuleValidated(
    ruleId: Long,
    enabled: Boolean,
    txRunner: TransactionRunner,
    recurringRepository: RecurringRepositoryPort,
    clock: ClockPort,
    accountRepository: AccountRepositoryPort? = null,
) = txRunner.inTransaction {
    val existing = recurringRepository.getById(ruleId)
        ?: throw DomainValidationException("周期规则不存在")
    if (enabled && accountRepository != null) {
        val archived = findArchivedAccountForRecurring(
            accountId = existing.accountId,
            toAccountId = existing.toAccountId,
            accountRepository = accountRepository,
        )
        if (archived != null) {
            throw DomainValidationException(
                "关联账户「${archived.name}」已归档，请先编辑更换账户或恢复该账户后再启用",
            )
        }
    }
    val today = clock.today(clock.zoneId())
    val todayEpochDay = today.toEpochDay()
    val resolvedNextDue = if (enabled) {
        val baseDueDay = RecurringSchedule.effectiveNextDueEpochDay(
            startEpochDay = existing.startEpochDay,
            nextDueEpochDay = existing.nextDueEpochDay,
        )
        if (!existing.isEnabled && baseDueDay < todayEpochDay) {
            val anchorDay = (existing.dayOfMonth ?: LocalDate.ofEpochDay(existing.startEpochDay).dayOfMonth)
                .coerceIn(1, 31)
            RecurringSchedule.nextDueOnOrAfter(
                anchorDay = anchorDay,
                currentDue = LocalDate.ofEpochDay(baseDueDay),
                freq = existing.frequency,
                interval = existing.intervalCount.coerceAtLeast(1),
                minDate = today,
            ).toEpochDay()
        } else {
            baseDueDay
        }
    } else {
        existing.nextDueEpochDay
    }
    recurringRepository.upsert(existing.copy(isEnabled = enabled, nextDueEpochDay = resolvedNextDue))
    Unit
}

/**
 * Deletes any merchant rules left with neither a target category nor a target account
 * (for example after SQLite `ON DELETE SET NULL` fires on hard-deleting an unreferenced
 * category or account). Must be invoked inside the same DB transaction as the delete.
 */
internal suspend fun pruneOrphanedMerchantRules(
    merchantRuleRepository: MerchantRuleRepositoryPort,
): Int {
    val orphaned = merchantRuleRepository.getAll()
        .filter { it.categoryId == null && it.accountId == null }
    for (rule in orphaned) {
        merchantRuleRepository.deleteById(rule.id)
    }
    return orphaned.size
}

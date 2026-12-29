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
import com.evenau25.qingjian.core.bookkeeping.BackupLedger
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.BackupRestoreSummary
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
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
import java.time.LocalDate

/**
 * Manual plaintext full JSON export & config-first atomic restore.
 * - Validates and decodes JSON completely BEFORE opening a DB transaction so invalid backups NEVER wipe data.
 * - Restores strictly **config-first**:
 *   `ledgers -> accounts -> categories -> channelDefaults -> budgets -> recurringRules`,
 *   followed by `transactions` (parents before linked `REFUND`s) and `transactionIdentities`.
 */
class BackupRestoreUseCase(
    private val txRunner: TransactionRunner,
    private val ledgerRepo: LedgerRepositoryPort,
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val channelDefaultRepo: ChannelDefaultRepositoryPort,
    private val budgetRepo: BudgetRepositoryPort,
    private val recurringRepo: RecurringRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
    private val merchantRuleRepo: MerchantRuleRepositoryPort? = null,
    private val importBatchRepo: ImportBatchRepositoryPort? = null,
    private val captureEventRepo: CaptureEventRepositoryPort? = null,
    private val clearRecognitionTasks: (suspend () -> Unit)? = null,
    private val clearTrashedTransactions: (suspend () -> Unit)? = null,
) {
    /** Reads all 9 backup tables inside a single transaction; validates and encodes strictly outside. */
    suspend fun exportSnapshot(appVersion: String = ""): QingJianBackupSnapshot {
        val snapshot = txRunner.inTransaction {
            BackupSnapshotMapper.toSnapshot(
                nowMs = clock.nowMillis(),
                appVersion = appVersion,
                ledgers = ledgerRepo.getAll(),
                accounts = accountRepo.getAll(includeArchived = true),
                categories = categoryRepo.getAll(includeArchived = true),
                channelDefaults = channelDefaultRepo.getAll(),
                budgets = budgetRepo.getAll(),
                recurringRules = recurringRepo.getAll(),
                merchantRules = merchantRuleRepo?.getAll().orEmpty(),
                transactions = txRepo.getAll(),
                identitiesByTxId = identityRepo.getAllGroupedByTransactionId(),
            )
        }
        PlainBackupCodec.validateSnapshot(snapshot)
        return snapshot
    }

    suspend fun exportJson(appVersion: String = ""): String =
        PlainBackupCodec.encode(exportSnapshot(appVersion))

    /** Decodes and validates [rawJson] completely OUTSIDE the DB transaction before restoring. */
    suspend fun restoreFromJson(rawJson: String): BackupRestoreSummary {
        val decoded = PlainBackupCodec.decode(rawJson)
        return restoreSnapshot(snapshot = decoded.snapshot)
    }

    suspend fun restoreSnapshot(snapshot: QingJianBackupSnapshot): BackupRestoreSummary {
        // Pre-validate outside the transaction so invalid snapshots NEVER wipe existing data.
        PlainBackupCodec.validateSnapshot(snapshot)

        return txRunner.inTransaction {
            val nowMs = clock.nowMillis()
            clearAllTablesInDependencyOrder()

            // 1. Ledgers
            val ledgerIdByUid = LinkedHashMap<String, Long>()
            val sourceLedgers = snapshot.ledgers.ifEmpty {
                listOf(BackupLedger(id = "default", name = "日常账本", isDefault = true))
            }
            sourceLedgers.forEachIndexed { idx, ledger ->
                val id = ledgerRepo.upsert(
                    Ledger(
                        id = 0L,
                        uid = ledger.id,
                        name = ledger.name,
                        iconKey = ledger.iconKey,
                        colorHex = ledger.colorHex.ifBlank { "#1A7F72" },
                        isDefault = ledger.isDefault || (idx == 0 && sourceLedgers.none { it.isDefault }),
                        sortOrder = idx,
                        createdAtMs = nowMs,
                    ),
                )
                ledgerIdByUid[ledger.id] = id
            }
            val fallbackLedgerId = ledgerIdByUid.values.first()

            // 2. Accounts (preserve exact balanceCents AND initial + sum(effects) == balance conservation)
            val netEffectsByAccUid = BackupSnapshotMapper.computeAccountEffectSums(
                transactions = snapshot.transactions,
                accounts = snapshot.accounts,
            )
            val accountIdByUid = LinkedHashMap<String, Long>()
            val accountByUid = LinkedHashMap<String, Account>()
            snapshot.accounts.forEachIndexed { idx, acc ->
                val totalEffects = netEffectsByAccUid.getOrDefault(acc.id, 0L)
                val initialBalance = runCatching {
                    BookkeepingMath.safeAddBalance(acc.balanceCents, Math.negateExact(totalEffects))
                }.getOrDefault(0L)
                val entity = Account(
                    id = 0L,
                    uid = acc.id,
                    name = acc.name,
                    nameNormalized = normalizeAccountName(acc.name),
                    accountType = acc.type,
                    kind = acc.kind?.takeIf { it.isNotBlank() } ?: acc.iconKey.ifBlank { "custom" },
                    iconKey = acc.iconKey.ifBlank { "wallet" },
                    colorHex = acc.colorHex.ifBlank { "#1A7F72" },
                    initialBalanceCents = initialBalance,
                    balanceCents = acc.balanceCents,
                    creditLimitCents = acc.creditLimitCents,
                    billDay = acc.billDay,
                    repayDay = acc.repayDay,
                    includeInNetWorth = acc.includedInAssets,
                    isArchived = acc.isArchived,
                    sortOrder = idx,
                    note = acc.description,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
                val id = accountRepo.upsert(entity)
                accountIdByUid[acc.id] = id
                accountByUid[acc.id] = entity.copy(id = id)
            }

            // 3. Categories (restore root categories before child categories so parentId remaps cleanly)
            val categoryIdByUid = LinkedHashMap<String, Long>()
            val categoryIdByDirName = LinkedHashMap<Pair<Direction, String>, Long>()
            val orderedCategories = snapshot.categories.filter { it.parentId == null } +
                snapshot.categories.filter { it.parentId != null }
            orderedCategories.forEach { cat ->
                val resolvedParentId = cat.parentId?.let(categoryIdByUid::get)
                val id = categoryRepo.upsert(
                    Category(
                        id = 0L,
                        uid = cat.id,
                        name = cat.name,
                        direction = cat.direction,
                        iconKey = cat.iconKey,
                        colorHex = cat.colorHex.ifBlank { "#1A7F72" },
                        parentId = resolvedParentId,
                        isSystem = cat.isSystem,
                        isArchived = cat.isArchived,
                        sortOrder = cat.sortOrder,
                    ),
                )
                categoryIdByUid[cat.id] = id
                if (resolvedParentId == null) {
                    categoryIdByDirName[cat.direction to cat.name] = id
                }
            }

            // 4. Channel defaults
            var channelDefaultCount = 0
            snapshot.defaultAccountId?.let { defUid ->
                accountIdByUid[defUid]?.let { accId ->
                    channelDefaultRepo.setChannelDefault(CHANNEL_DEFAULT, accId)
                    channelDefaultCount += 1
                }
            }
            snapshot.channelDefaults.forEach { (channel, accUid) ->
                val accId = accountIdByUid[accUid] ?: return@forEach
                channelDefaultRepo.setChannelDefault(channel, accId)
                channelDefaultCount += 1
            }

            // 5. Budgets
            var budgetCount = 0
            snapshot.budgets.forEach { b ->
                val periodType = runCatching { BudgetPeriodType.valueOf(b.period) }
                    .getOrDefault(BudgetPeriodType.MONTHLY)
                budgetRepo.upsert(
                    Budget(
                        id = 0L,
                        ledgerId = ledgerIdByUid[b.ledgerId] ?: fallbackLedgerId,
                        categoryId = b.categoryId?.let(categoryIdByUid::get),
                        periodType = periodType,
                        yearMonth = b.yearMonth,
                        limitCents = b.limitCents,
                        alertThresholdPct = b.alertThresholdPct.coerceIn(1, 100),
                        updatedAtMs = nowMs,
                    ),
                )
                budgetCount += 1
            }

            // 7. Recurring Rules
            var recurringCount = 0
            val recurringRuleIdByUid = LinkedHashMap<String, Long>()
            snapshot.recurringRules.forEach { r ->
                val accId = r.accountId?.let(accountIdByUid::get)
                    ?: throw DomainValidationException("周期规则缺少有效关联账户：${r.id}")
                val toAccId = if (r.kind == TransactionKind.TRANSFER) {
                    r.toAccountId?.let(accountIdByUid::get)
                        ?: throw DomainValidationException("周期转账规则缺少有效转入账户：${r.id}")
                } else {
                    null
                }
                val nextDueDay = runCatching { LocalDate.parse(r.nextDueDateIso).toEpochDay() }
                    .getOrElse { throw DomainValidationException("周期规则下次执行日期无效：${r.nextDueDateIso}") }
                val resolvedStartDay = r.startEpochDay ?: minOf(nextDueDay, r.endEpochDay ?: nextDueDay)
                if (nextDueDay < resolvedStartDay) {
                    throw DomainValidationException("周期规则下次执行日期早于开始日期：${r.id}")
                }
                val insertedRuleId = recurringRepo.upsert(
                    RecurringRule(
                        id = 0L,
                        uid = r.id,
                        name = r.name.ifBlank { r.merchant.ifBlank { "周期账单" } },
                        ledgerId = ledgerIdByUid[r.ledgerId] ?: fallbackLedgerId,
                        type = r.kind,
                        amountCents = r.amountCents,
                        categoryId = r.categoryId?.let(categoryIdByUid::get),
                        accountId = accId,
                        toAccountId = toAccId,
                        merchant = r.merchant,
                        note = r.note,
                        frequency = r.frequency,
                        intervalCount = r.interval,
                        dayOfWeek = r.dayOfWeek,
                        dayOfMonth = r.anchorDay.coerceIn(1, 31),
                        monthOfYear = r.monthOfYear,
                        timeOfDayMinutes = r.timeOfDayMinutes.coerceIn(0, 1439),
                        startEpochDay = resolvedStartDay,
                        endEpochDay = r.endEpochDay,
                        nextDueEpochDay = nextDueDay,
                        lastExecutedEpochDay = r.lastExecutedEpochDay,
                        autoPost = r.autoPost,
                        isEnabled = r.enabled,
                        createdAtMs = nowMs,
                    ),
                )
                recurringRuleIdByUid[r.id] = insertedRuleId
                recurringCount += 1
            }

            // 7b. Merchant Rules (optional, backward-compatible with v1.0.x backups)
            var merchantRuleCount = 0
            if (merchantRuleRepo != null) {
                snapshot.merchantRules.forEach { mr ->
                    val catId = mr.categoryId?.let(categoryIdByUid::get)
                    val accId = mr.accountId?.let(accountIdByUid::get)
                    val key = if (mr.matchMode == MerchantMatchMode.CONTAINS_KEYWORD) {
                        MerchantRuleMatcher.normalizeKeywordKey(mr.pattern)
                    } else {
                        MerchantRuleMatcher.normalizeMerchantKey(mr.pattern)
                    }
                    if (key.isBlank() || (catId == null && accId == null)) return@forEach
                    merchantRuleRepo.upsert(
                        MerchantRule(
                            id = 0L,
                            direction = mr.direction,
                            matchMode = mr.matchMode,
                            pattern = mr.pattern.trim().take(60),
                            patternNormalized = key,
                            categoryId = catId,
                            accountId = accId,
                            isAutoLearned = mr.isAutoLearned,
                            hitCount = mr.hitCount.coerceAtLeast(1),
                            updatedAtMs = nowMs,
                        ),
                    )
                    merchantRuleCount += 1
                }
            }

            // 8. Transactions & Identities LAST
            val txCounts = BackupSnapshotMapper.restoreTransactionsAndIdentities(
                snapshot = snapshot,
                nowMs = nowMs,
                ledgerIdByUid = ledgerIdByUid,
                fallbackLedgerId = fallbackLedgerId,
                accountByUid = accountByUid,
                categoryIdByUid = categoryIdByUid,
                categoryIdByDirName = categoryIdByDirName,
                recurringRuleIdByUid = recurringRuleIdByUid,
                categoryRepo = categoryRepo,
                txRepo = txRepo,
                identityRepo = identityRepo,
            )

            BackupRestoreSummary(
                ledgerCount = ledgerIdByUid.size,
                accountCount = accountIdByUid.size,
                categoryCount = categoryIdByUid.size,
                channelDefaultCount = channelDefaultCount,
                budgetCount = budgetCount,
                recurringRuleCount = recurringCount,
                transactionCount = txCounts.transactionCount,
                identityCount = txCounts.identityCount,
                merchantRuleCount = merchantRuleCount,
            )
        }
    }

    private suspend fun clearAllTablesInDependencyOrder() {
        identityRepo.clearAll()
        clearRecognitionTasks?.invoke()
        clearTrashedTransactions?.invoke()
        captureEventRepo?.clearAll()
        txRepo.clearAll()
        importBatchRepo?.clearAll()
        merchantRuleRepo?.clearAll()
        recurringRepo.clearAll()
        budgetRepo.clearAll()
        channelDefaultRepo.clearAll()
        categoryRepo.clearAll()
        accountRepo.clearAll()
        ledgerRepo.clearAll()
    }

    companion object {
        const val CHANNEL_DEFAULT: String = "default"
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.BackupLedger
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.BackupRestoreSummary
import com.evenau25.qingjian.domain.model.BackupSnapshot
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.TransactionTemplate
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TemplateRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import java.time.LocalDate

/**
 * Manual plaintext full JSON export & config-first atomic restore.
 * - Validates and decodes JSON completely BEFORE opening a DB transaction so invalid backups NEVER wipe data.
 * - Restores strictly **config-first**:
 *   `ledgers -> accounts -> categories -> channelDefaults -> templates -> budgets -> recurringRules`,
 *   followed by `transactions` (parents before linked `REFUND`s) and `transactionIdentities`.
 */
class BackupRestoreUseCase(
    private val txRunner: TransactionRunner,
    private val ledgerRepo: LedgerRepositoryPort,
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val channelDefaultRepo: ChannelDefaultRepositoryPort,
    private val templateRepo: TemplateRepositoryPort,
    private val budgetRepo: BudgetRepositoryPort,
    private val recurringRepo: RecurringRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
) {
    suspend fun exportSnapshot(
        appVersion: String = "",
        platformSwitches: Map<String, Boolean> = emptyMap(),
    ): QingJianBackupSnapshot {
        val snapshot = BackupSnapshotMapper.toSnapshot(
            nowMs = clock.nowMillis(),
            appVersion = appVersion,
            platformSwitches = platformSwitches,
            ledgers = ledgerRepo.getAll(),
            accounts = accountRepo.getAll(includeArchived = true),
            categories = categoryRepo.getAll(includeArchived = true),
            channelDefaults = channelDefaultRepo.getAll(),
            templates = templateRepo.getAll(),
            budgets = budgetRepo.getAll(),
            recurringRules = recurringRepo.getAll(),
            transactions = txRepo.getAll(),
            identitiesByTxId = identityRepo.getAllGroupedByTransactionId(),
        )
        PlainBackupCodec.validateSnapshot(snapshot)
        return snapshot
    }

    suspend fun exportJson(
        appVersion: String = "",
        platformSwitches: Map<String, Boolean> = emptyMap(),
    ): String = PlainBackupCodec.encode(exportSnapshot(appVersion, platformSwitches))

    /** Decodes and validates [rawJson] completely OUTSIDE the DB transaction before restoring. */
    suspend fun restoreFromJson(rawJson: String): BackupRestoreSummary {
        val decoded = PlainBackupCodec.decode(rawJson)
        return restoreSnapshot(
            snapshot = decoded.snapshot,
            isLegacyYipu = decoded is DecodedBackup.LegacyYipu,
        )
    }

    suspend fun restore(backup: BackupSnapshot): BackupRestoreSummary =
        restoreSnapshot(snapshot = backup.core, isLegacyYipu = backup.isLegacyYipu)

    suspend fun restoreSnapshot(
        snapshot: QingJianBackupSnapshot,
        isLegacyYipu: Boolean = false,
    ): BackupRestoreSummary {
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
                        isDefault = ledger.isDefault || (idx == 0 && sourceLedgers.none { it.isDefault }),
                        sortOrder = idx,
                        createdAtMs = nowMs,
                    ),
                )
                ledgerIdByUid[ledger.id] = id
            }
            val fallbackLedgerId = ledgerIdByUid.values.first()

            // 2. Accounts (preserve exact balanceCents AND initial + sum(effects) == balance conservation)
            val netEffectsByAccUid = BackupSnapshotMapper.computeAccountEffectSums(snapshot.transactions)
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
                    kind = acc.iconKey.ifBlank { "custom" },
                    iconKey = acc.iconKey.ifBlank { "wallet" },
                    initialBalanceCents = initialBalance,
                    balanceCents = acc.balanceCents,
                    includeInNetWorth = acc.includedInAssets,
                    sortOrder = idx,
                    note = acc.description,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
                val id = accountRepo.upsert(entity)
                accountIdByUid[acc.id] = id
                accountByUid[acc.id] = entity.copy(id = id)
            }

            // 3. Categories
            val categoryIdByUid = LinkedHashMap<String, Long>()
            val categoryIdByDirName = LinkedHashMap<Pair<Direction, String>, Long>()
            snapshot.categories.forEach { cat ->
                val id = categoryRepo.upsert(
                    Category(
                        id = 0L,
                        uid = cat.id,
                        name = cat.name,
                        direction = cat.direction,
                        iconKey = cat.iconKey,
                        isSystem = cat.isSystem,
                        sortOrder = cat.sortOrder,
                    ),
                )
                categoryIdByUid[cat.id] = id
                categoryIdByDirName[cat.direction to cat.name] = id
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

            // 5. Templates
            var templateCount = 0
            snapshot.templates.forEachIndexed { idx, tpl ->
                templateRepo.upsert(
                    TransactionTemplate(
                        id = 0L,
                        uid = tpl.id,
                        name = tpl.name,
                        ledgerId = ledgerIdByUid[tpl.ledgerId] ?: fallbackLedgerId,
                        type = tpl.kind,
                        amountCents = tpl.amountCents,
                        categoryId = tpl.categoryId?.let(categoryIdByUid::get),
                        accountId = tpl.accountId?.let(accountIdByUid::get),
                        toAccountId = tpl.toAccountId?.let(accountIdByUid::get),
                        merchant = tpl.merchant,
                        note = tpl.note,
                        sortOrder = idx,
                    ),
                )
                templateCount += 1
            }

            // 6. Budgets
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
                        yearMonth = 0,
                        limitCents = b.limitCents,
                        updatedAtMs = nowMs,
                    ),
                )
                budgetCount += 1
            }

            // 7. Recurring Rules
            var recurringCount = 0
            snapshot.recurringRules.forEach { r ->
                val accId = r.accountId?.let(accountIdByUid::get) ?: return@forEach
                val nextDueDay = runCatching { LocalDate.parse(r.nextDueDateIso).toEpochDay() }
                    .getOrElse { throw DomainValidationException("周期规则下次执行日期无效：${r.nextDueDateIso}") }
                recurringRepo.upsert(
                    RecurringRule(
                        id = 0L,
                        uid = r.id,
                        name = r.merchant.ifBlank { "周期账单" },
                        ledgerId = ledgerIdByUid[r.ledgerId] ?: fallbackLedgerId,
                        type = r.kind,
                        amountCents = r.amountCents,
                        categoryId = r.categoryId?.let(categoryIdByUid::get),
                        accountId = accId,
                        toAccountId = r.toAccountId?.let(accountIdByUid::get),
                        merchant = r.merchant,
                        note = r.note,
                        frequency = r.frequency,
                        intervalCount = r.interval,
                        dayOfMonth = r.anchorDay.coerceIn(1, 31),
                        startEpochDay = nextDueDay,
                        nextDueEpochDay = nextDueDay,
                        isEnabled = r.enabled,
                        createdAtMs = nowMs,
                    ),
                )
                recurringCount += 1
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
                categoryRepo = categoryRepo,
                txRepo = txRepo,
                identityRepo = identityRepo,
            )

            BackupRestoreSummary(
                isLegacyYipu = isLegacyYipu,
                ledgerCount = ledgerIdByUid.size,
                accountCount = accountIdByUid.size,
                categoryCount = categoryIdByDirName.size,
                channelDefaultCount = channelDefaultCount,
                templateCount = templateCount,
                budgetCount = budgetCount,
                recurringRuleCount = recurringCount,
                transactionCount = txCounts.transactionCount,
                identityCount = txCounts.identityCount,
            )
        }
    }

    private suspend fun clearAllTablesInDependencyOrder() {
        identityRepo.clearAll()
        txRepo.clearAll()
        recurringRepo.clearAll()
        budgetRepo.clearAll()
        templateRepo.clearAll()
        channelDefaultRepo.clearAll()
        categoryRepo.clearAll()
        accountRepo.clearAll()
        ledgerRepo.clearAll()
    }

    companion object {
        const val CHANNEL_DEFAULT: String = "default"
    }
}

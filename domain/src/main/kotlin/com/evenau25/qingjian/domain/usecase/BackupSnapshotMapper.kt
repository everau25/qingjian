/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bookkeeping.AccountEffect
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BackupAccount
import com.evenau25.qingjian.core.bookkeeping.BackupBudget
import com.evenau25.qingjian.core.bookkeeping.BackupCategory
import com.evenau25.qingjian.core.bookkeeping.BackupLedger
import com.evenau25.qingjian.core.bookkeeping.BackupMerchantRule
import com.evenau25.qingjian.core.bookkeeping.BackupRecurringRule
import com.evenau25.qingjian.core.bookkeeping.BackupTransaction
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.RecurringSchedule
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.model.toTransactionSource
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import java.time.LocalDate
import java.util.UUID

/**
 * Internal snapshot mapper and transaction-restore helper for [BackupRestoreUseCase].
 * Keeps export serialization and transaction/identity replay clean and modular.
 */
internal object BackupSnapshotMapper {
    private val EXPORTABLE_CHANNELS: Set<String> = setOf("wechat", "alipay", "abc", "meituan") +
        BankNotificationApp.allChannelKeys +
        SubChannelResolver.allChannelKeys

    data class RestoredTxCounts(
        val transactionCount: Int,
        val identityCount: Int,
    )

    fun toSnapshot(
        nowMs: Long,
        appVersion: String,
        ledgers: List<Ledger>,
        accounts: List<Account>,
        categories: List<Category>,
        channelDefaults: List<ChannelDefaultAccount>,
        budgets: List<Budget>,
        recurringRules: List<RecurringRule>,
        merchantRules: List<MerchantRule> = emptyList(),
        transactions: List<Transaction>,
        identitiesByTxId: Map<Long, List<TransactionIdentity>>,
    ): QingJianBackupSnapshot {
        val ledgerUidById = ledgers.associate { it.id to it.uid }
        val accountUidById = accounts.associate { it.id to it.uid }
        val categoryById = categories.associateBy { it.id }
        val recurringUidById = recurringRules.associate { it.id to it.uid }
        val txUidById = transactions.associate { it.id to it.uid }

        val defaultAccountId = channelDefaults
            .firstOrNull { it.channel == BackupRestoreUseCase.CHANNEL_DEFAULT }
            ?.accountId
            ?.let(accountUidById::get)
        val exportChannels = channelDefaults
            .asSequence()
            .filter { it.channel in EXPORTABLE_CHANNELS }
            .mapNotNull { entry -> accountUidById[entry.accountId]?.let { entry.channel to it } }
            .toMap()

        val backupTxs = transactions.map { tx ->
            val category = tx.categoryId?.let(categoryById::get)
            BackupTransaction(
                uid = tx.uid,
                ledgerId = ledgerUidById[tx.ledgerId] ?: ledgers.firstOrNull()?.uid.orEmpty(),
                kind = tx.type,
                amountCents = tx.amountCents,
                occurredAtMs = tx.occurredAtMs.coerceIn(1L, PlainBackupCodec.MAX_EPOCH_MS),
                recordedAtMs = tx.createdAtMs.coerceIn(1L, PlainBackupCodec.MAX_EPOCH_MS),
                categoryId = category?.uid,
                categoryName = category?.name ?: if (tx.type == TransactionKind.TRANSFER) "转账" else "其他",
                accountId = tx.accountId?.let(accountUidById::get),
                toAccountId = tx.toAccountId?.let(accountUidById::get),
                accountEffectCents = tx.accountEffectCents,
                toAccountEffectCents = tx.toAccountEffectCents,
                refundOfUid = tx.refundOfId?.let(txUidById::get),
                merchant = tx.merchant,
                note = tx.note,
                source = tx.source.toCoreSource(),
                origin = tx.origin,
                transactionId = tx.externalTxId,
                timeExplicit = tx.timeExplicit,
                reviewState = tx.reviewState.name,
                externalRefundId = tx.externalRefundId,
                recurringRuleUid = tx.recurringRuleId?.let(recurringUidById::get),
                recurringDueDay = tx.recurringDueDay,
                discountCents = tx.discountCents,
            )
        }

        val exportIdentities = identitiesByTxId.entries
            .mapNotNull { (txId, ids) ->
                val uid = txUidById[txId] ?: return@mapNotNull null
                val clean = TransactionIdentities.mergeNonConflictingIdentities(emptyList(), ids)
                if (clean.isEmpty()) null else uid to clean
            }
            .toMap()

        return QingJianBackupSnapshot(
            exportedAtMs = nowMs.coerceIn(1L, PlainBackupCodec.MAX_EPOCH_MS),
            appVersion = appVersion,
            ledgers = ledgers.map {
                BackupLedger(
                    id = it.uid,
                    name = it.name,
                    iconKey = it.iconKey,
                    isDefault = it.isDefault,
                    colorHex = it.colorHex,
                )
            },
            accounts = accounts.map {
                BackupAccount(
                    id = it.uid,
                    name = it.name,
                    type = it.accountType,
                    balanceCents = it.balanceCents,
                    iconKey = it.iconKey,
                    description = it.note,
                    includedInAssets = it.includeInNetWorth,
                    kind = it.kind,
                    colorHex = it.colorHex,
                    creditLimitCents = it.creditLimitCents,
                    billDay = it.billDay,
                    repayDay = it.repayDay,
                    isArchived = it.isArchived,
                )
            },
            categories = categories.map {
                BackupCategory(
                    id = it.uid,
                    name = it.name,
                    direction = it.direction,
                    iconKey = it.iconKey,
                    isSystem = it.isSystem,
                    sortOrder = it.sortOrder,
                    colorHex = it.colorHex,
                    parentId = it.parentId?.let { pid -> categoryById[pid]?.uid },
                    isArchived = it.isArchived,
                )
            },
            defaultAccountId = defaultAccountId,
            channelDefaults = exportChannels,
            budgets = budgets.mapNotNull { b ->
                val ledgerUid = ledgerUidById[b.ledgerId] ?: return@mapNotNull null
                BackupBudget(
                    id = "${b.id}",
                    ledgerId = ledgerUid,
                    categoryId = b.categoryId?.let { categoryById[it]?.uid },
                    limitCents = b.limitCents,
                    period = b.periodType.name,
                    yearMonth = b.yearMonth,
                    alertThresholdPct = b.alertThresholdPct,
                )
            },
            recurringRules = recurringRules.mapNotNull { r ->
                val ledgerUid = ledgerUidById[r.ledgerId] ?: return@mapNotNull null
                val anchor = (r.dayOfMonth ?: LocalDate.ofEpochDay(r.startEpochDay).dayOfMonth).coerceIn(1, 31)
                val effectiveNextDue = RecurringSchedule.effectiveNextDueEpochDay(r.startEpochDay, r.nextDueEpochDay)
                BackupRecurringRule(
                    id = r.uid,
                    ledgerId = ledgerUid,
                    kind = r.type,
                    amountCents = r.amountCents,
                    categoryId = r.categoryId?.let { categoryById[it]?.uid },
                    accountId = accountUidById[r.accountId],
                    toAccountId = r.toAccountId?.let(accountUidById::get),
                    merchant = r.merchant.ifBlank { r.name },
                    note = r.note,
                    frequency = r.frequency,
                    interval = r.intervalCount,
                    anchorDay = anchor,
                    nextDueDateIso = LocalDate.ofEpochDay(effectiveNextDue).toString(),
                    enabled = r.isEnabled,
                    name = r.name,
                    dayOfWeek = r.dayOfWeek,
                    monthOfYear = r.monthOfYear,
                    timeOfDayMinutes = r.timeOfDayMinutes,
                    startEpochDay = r.startEpochDay,
                    endEpochDay = r.endEpochDay,
                    lastExecutedEpochDay = r.lastExecutedEpochDay,
                    autoPost = r.autoPost,
                )
            },
            merchantRules = merchantRules.mapNotNull { mr ->
                val catUid = mr.categoryId?.let { categoryById[it]?.uid }
                val accUid = mr.accountId?.let(accountUidById::get)
                if (mr.pattern.isBlank() || (catUid == null && accUid == null)) return@mapNotNull null
                BackupMerchantRule(
                    direction = mr.direction,
                    matchMode = mr.matchMode,
                    pattern = mr.pattern,
                    categoryId = catUid,
                    accountId = accUid,
                    isAutoLearned = mr.isAutoLearned,
                    hitCount = mr.hitCount.coerceAtLeast(1),
                )
            },
            transactions = backupTxs,
            transactionIdentities = exportIdentities,
        )
    }

    fun resolveCanonicalEffects(
        tx: BackupTransaction,
        accountTypesByUid: Map<String, AccountType>,
    ): AccountEffect {
        if (tx.reviewState == TransactionReviewState.REVIEW.name) return AccountEffect(0L, 0L)
        val fromType = tx.accountId?.let(accountTypesByUid::get)
        val toType = tx.toAccountId?.let(accountTypesByUid::get)
        val embeddedRefund = tx.refund
        return when {
            tx.kind == TransactionKind.EXPENSE && embeddedRefund != null -> {
                if (fromType == null) return AccountEffect(0L, 0L)
                val origDelta = BookkeepingMath.computeAccountEffect(
                    TransactionKind.EXPENSE, embeddedRefund.originalAmountCents, fromType,
                ).fromAccountDeltaCents
                val refDelta = BookkeepingMath.computeAccountEffect(
                    TransactionKind.REFUND, embeddedRefund.refundedCents, fromType,
                ).fromAccountDeltaCents
                AccountEffect(fromAccountDeltaCents = origDelta + refDelta, toAccountDeltaCents = 0L)
            }
            tx.kind == TransactionKind.TRANSFER -> {
                if (fromType == null || toType == null) AccountEffect(0L, 0L)
                else BookkeepingMath.computeAccountEffect(TransactionKind.TRANSFER, tx.amountCents, fromType, toType)
            }
            else -> {
                if (fromType == null) AccountEffect(0L, 0L)
                else BookkeepingMath.computeAccountEffect(tx.kind, tx.amountCents, fromType)
            }
        }
    }

    fun computeAccountEffectSums(
        transactions: List<BackupTransaction>,
        accounts: List<BackupAccount>,
    ): Map<String, Long> {
        val accountTypesByUid = accounts.associate { it.id to it.type }
        val sums = LinkedHashMap<String, Long>()
        for (tx in transactions) {
            val effect = resolveCanonicalEffects(tx, accountTypesByUid)
            val accId = tx.accountId
            if (accId != null && effect.fromAccountDeltaCents != 0L) {
                sums[accId] = sums.getOrDefault(accId, 0L) + effect.fromAccountDeltaCents
            }
            val toId = tx.toAccountId
            if (toId != null && effect.toAccountDeltaCents != 0L) {
                sums[toId] = sums.getOrDefault(toId, 0L) + effect.toAccountDeltaCents
            }
        }
        return sums
    }

    suspend fun restoreTransactionsAndIdentities(
        snapshot: QingJianBackupSnapshot,
        nowMs: Long,
        ledgerIdByUid: Map<String, Long>,
        fallbackLedgerId: Long,
        accountByUid: Map<String, Account>,
        categoryIdByUid: Map<String, Long>,
        categoryIdByDirName: MutableMap<Pair<Direction, String>, Long>,
        recurringRuleIdByUid: Map<String, Long> = emptyMap(),
        categoryRepo: CategoryRepositoryPort,
        txRepo: TransactionRepositoryPort,
        identityRepo: IdentityRepositoryPort,
    ): RestoredTxCounts {
        fun parseReviewState(raw: String): TransactionReviewState =
            if (raw == TransactionReviewState.REVIEW.name) TransactionReviewState.REVIEW else TransactionReviewState.POSTED

        suspend fun resolveCategoryForTx(tx: BackupTransaction): Long? {
            if (tx.kind == TransactionKind.TRANSFER) return null
            tx.categoryId?.let(categoryIdByUid::get)?.let { return it }
            val direction = if (tx.kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
            val name = tx.categoryName.trim().ifBlank { "其他" }
            categoryIdByDirName[direction to name]?.let { return it }
            val createdId = categoryRepo.upsert(
                Category(
                    id = 0L,
                    uid = UUID.randomUUID().toString(),
                    name = name,
                    direction = direction,
                    iconKey = "category_other",
                ),
            )
            categoryIdByDirName[direction to name] = createdId
            return createdId
        }

        val accountTypesByUid = accountByUid.mapValues { it.value.accountType }
        val txIdByUid = LinkedHashMap<String, Long>()
        var txCount = 0
        val rootTxs = snapshot.transactions.filter { it.kind != TransactionKind.REFUND }
        val refundTxs = snapshot.transactions.filter { it.kind == TransactionKind.REFUND }

        for (tx in rootTxs) {
            val ledgerId = ledgerIdByUid[tx.ledgerId] ?: fallbackLedgerId
            val account = tx.accountId?.let(accountByUid::get)
            val toAccount = tx.toAccountId?.let(accountByUid::get)
            val catId = resolveCategoryForTx(tx)
            val refundMeta = tx.refund
            val reviewState = parseReviewState(tx.reviewState)
            val recurringRuleId = tx.recurringRuleUid?.let(recurringRuleIdByUid::get)

            if (tx.kind == TransactionKind.EXPENSE && refundMeta != null) {
                val origEffect = if (account != null && reviewState == TransactionReviewState.POSTED) {
                    BookkeepingMath.computeAccountEffect(
                        TransactionKind.EXPENSE,
                        refundMeta.originalAmountCents,
                        account.accountType,
                    ).fromAccountDeltaCents
                } else 0L
                val refundEffect = if (account != null && reviewState == TransactionReviewState.POSTED) {
                    BookkeepingMath.computeAccountEffect(
                        TransactionKind.REFUND,
                        refundMeta.refundedCents,
                        account.accountType,
                    ).fromAccountDeltaCents
                } else 0L
                val origId = txRepo.insert(
                    Transaction(
                        uid = tx.uid,
                        ledgerId = ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = refundMeta.originalAmountCents,
                        categoryId = catId,
                        accountId = account?.id,
                        accountEffectCents = origEffect,
                        merchant = tx.merchant,
                        note = tx.note,
                        occurredAtMs = tx.occurredAtMs,
                        timeExplicit = tx.timeExplicit,
                        source = tx.source.toTransactionSource(),
                        origin = tx.origin,
                        externalTxId = tx.transactionId,
                        externalRefundId = tx.externalRefundId,
                        reviewState = reviewState,
                        recurringRuleId = recurringRuleId,
                        recurringDueDay = tx.recurringDueDay,
                        createdAtMs = tx.recordedAtMs,
                        updatedAtMs = nowMs,
                        discountCents = tx.discountCents,
                    ),
                )
                txIdByUid[tx.uid] = origId
                txCount += 1

                val childUid = UUID.nameUUIDFromBytes(
                    "qingjian:backup-refund:${tx.uid}".toByteArray(Charsets.UTF_8),
                ).toString()
                txRepo.insert(
                    Transaction(
                        uid = childUid,
                        ledgerId = ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundMeta.refundedCents,
                        categoryId = catId,
                        accountId = account?.id,
                        accountEffectCents = refundEffect,
                        refundOfId = origId,
                        merchant = tx.merchant,
                        note = tx.note,
                        occurredAtMs = tx.occurredAtMs,
                        timeExplicit = tx.timeExplicit,
                        source = tx.source.toTransactionSource(),
                        origin = tx.origin,
                        externalRefundId = refundMeta.refundId,
                        reviewState = reviewState,
                        createdAtMs = tx.recordedAtMs,
                        updatedAtMs = nowMs,
                    ),
                )
                txCount += 1
            } else {
                val effect = resolveCanonicalEffects(tx, accountTypesByUid)
                val insertedId = txRepo.insert(
                    Transaction(
                        uid = tx.uid,
                        ledgerId = ledgerId,
                        type = tx.kind,
                        amountCents = tx.amountCents,
                        categoryId = catId,
                        accountId = account?.id,
                        toAccountId = toAccount?.id,
                        accountEffectCents = effect.fromAccountDeltaCents,
                        toAccountEffectCents = effect.toAccountDeltaCents,
                        merchant = tx.merchant,
                        note = tx.note,
                        occurredAtMs = tx.occurredAtMs,
                        timeExplicit = tx.timeExplicit,
                        source = tx.source.toTransactionSource(),
                        origin = tx.origin,
                        externalTxId = tx.transactionId,
                        externalRefundId = tx.externalRefundId,
                        reviewState = reviewState,
                        recurringRuleId = recurringRuleId,
                        recurringDueDay = tx.recurringDueDay,
                        createdAtMs = tx.recordedAtMs,
                        updatedAtMs = nowMs,
                        discountCents = if (tx.kind == TransactionKind.EXPENSE) tx.discountCents else 0L,
                    ),
                )
                txIdByUid[tx.uid] = insertedId
                txCount += 1
            }
        }

        for (tx in refundTxs) {
            val parentId = tx.refundOfUid?.let(txIdByUid::get)
                ?: throw DomainValidationException("退款记录缺少关联原支出：${tx.uid}")
            val ledgerId = ledgerIdByUid[tx.ledgerId] ?: fallbackLedgerId
            val account = tx.accountId?.let(accountByUid::get)
            val catId = resolveCategoryForTx(tx)
            val effect = resolveCanonicalEffects(tx, accountTypesByUid)
            val insertedId = txRepo.insert(
                Transaction(
                    uid = tx.uid,
                    ledgerId = ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = tx.amountCents,
                    categoryId = catId,
                    accountId = account?.id,
                    accountEffectCents = effect.fromAccountDeltaCents,
                    refundOfId = parentId,
                    merchant = tx.merchant,
                    note = tx.note,
                    occurredAtMs = tx.occurredAtMs,
                    timeExplicit = tx.timeExplicit,
                    source = tx.source.toTransactionSource(),
                    origin = tx.origin,
                    externalTxId = tx.transactionId,
                    externalRefundId = tx.externalRefundId ?: tx.refund?.refundId,
                    reviewState = parseReviewState(tx.reviewState),
                    createdAtMs = tx.recordedAtMs,
                    updatedAtMs = nowMs,
                ),
            )
            txIdByUid[tx.uid] = insertedId
            txCount += 1
        }

        var identityCount = 0
        snapshot.transactionIdentities.forEach { (txUid, ids) ->
            val dbTxId = txIdByUid[txUid] ?: return@forEach
            val clean = TransactionIdentities.mergeNonConflictingIdentities(emptyList(), ids)
            if (clean.isNotEmpty()) {
                identityRepo.upsertAll(dbTxId, clean)
                identityCount += clean.size
            }
        }
        return RestoredTxCounts(transactionCount = txCount, identityCount = identityCount)
    }
}

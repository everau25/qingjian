/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.TrashedTransaction
import com.evenau25.qingjian.domain.model.decodeTrashedIdentities
import com.evenau25.qingjian.domain.model.encodeTrashedIdentities
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor

internal fun LedgerEntity.toDomain(): Ledger = Ledger(
    id = id,
    uid = uid,
    name = name,
    iconKey = iconKey,
    colorHex = colorHex,
    isDefault = isDefault,
    sortOrder = sortOrder,
    createdAtMs = createdAtMs,
)

internal fun Ledger.toEntity(): LedgerEntity = LedgerEntity(
    id = id,
    uid = uid,
    name = name,
    iconKey = iconKey,
    colorHex = colorHex,
    isDefault = isDefault,
    sortOrder = sortOrder,
    createdAtMs = createdAtMs,
)

internal fun AccountEntity.toDomain(): Account = Account(
    id = id,
    uid = uid,
    name = name,
    nameNormalized = nameNormalized,
    accountType = enumValueOrDefault(accountType, AccountType.ASSET),
    kind = kind,
    iconKey = iconKey,
    colorHex = colorHex,
    initialBalanceCents = initialBalanceCents,
    balanceCents = balanceCents,
    creditLimitCents = creditLimitCents,
    billDay = billDay,
    repayDay = repayDay,
    includeInNetWorth = includeInNetWorth,
    isArchived = isArchived,
    sortOrder = sortOrder,
    note = note,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)

internal fun Account.toEntity(): AccountEntity = AccountEntity(
    id = id,
    uid = uid,
    name = name,
    nameNormalized = nameNormalized,
    accountType = accountType.name,
    kind = kind,
    iconKey = iconKey,
    colorHex = colorHex,
    initialBalanceCents = initialBalanceCents,
    balanceCents = balanceCents,
    creditLimitCents = creditLimitCents,
    billDay = billDay,
    repayDay = repayDay,
    includeInNetWorth = includeInNetWorth,
    isArchived = isArchived,
    sortOrder = sortOrder,
    note = note,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)

internal fun CategoryEntity.toDomain(): Category = Category(
    id = id,
    uid = uid,
    name = name,
    direction = enumValueOrDefault(direction, Direction.EXPENSE),
    iconKey = iconKey,
    colorHex = colorHex,
    parentId = parentId,
    isSystem = isSystem,
    isArchived = isArchived,
    sortOrder = sortOrder,
)

internal fun Category.toEntity(): CategoryEntity = CategoryEntity(
    id = id,
    uid = uid,
    name = name,
    direction = direction.name,
    iconKey = iconKey,
    colorHex = colorHex,
    parentId = parentId,
    isSystem = isSystem,
    isArchived = isArchived,
    sortOrder = sortOrder,
)

internal fun TransactionEntity.toDomain(): Transaction = Transaction(
    id = id,
    uid = uid,
    ledgerId = ledgerId,
    type = enumValueOrDefault(type, TransactionKind.EXPENSE),
    amountCents = amountCents,
    categoryId = categoryId,
    accountId = accountId,
    toAccountId = toAccountId,
    accountEffectCents = accountEffectCents,
    toAccountEffectCents = toAccountEffectCents,
    refundOfId = refundOfId,
    merchant = merchant,
    note = note,
    occurredAtMs = occurredAtMs,
    timeExplicit = timeExplicit,
    source = enumValueOrDefault(source, TransactionSource.MANUAL),
    origin = origin,
    externalTxId = externalTxId,
    externalRefundId = externalRefundId,
    reviewState = enumValueOrDefault(reviewState, TransactionReviewState.POSTED),
    duplicateOfId = duplicateOfId,
    recurringRuleId = recurringRuleId,
    recurringDueDay = recurringDueDay,
    importBatchId = importBatchId,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
    discountCents = discountCents,
)

internal fun Transaction.toEntity(): TransactionEntity = TransactionEntity(
    id = id,
    uid = uid,
    ledgerId = ledgerId,
    type = type.name,
    amountCents = amountCents,
    categoryId = categoryId,
    accountId = accountId,
    toAccountId = toAccountId,
    accountEffectCents = accountEffectCents,
    toAccountEffectCents = toAccountEffectCents,
    refundOfId = refundOfId,
    merchant = merchant,
    note = note,
    occurredAtMs = occurredAtMs,
    timeExplicit = timeExplicit,
    source = source.name,
    origin = origin,
    externalTxId = externalTxId,
    externalRefundId = externalRefundId,
    reviewState = reviewState.name,
    duplicateOfId = duplicateOfId,
    recurringRuleId = recurringRuleId,
    recurringDueDay = recurringDueDay,
    importBatchId = importBatchId,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
    discountCents = discountCents,
)

internal fun BudgetEntity.toDomain(): Budget = Budget(
    id = id,
    ledgerId = ledgerId,
    categoryId = categoryId,
    periodType = enumValueOrDefault(periodType, BudgetPeriodType.MONTHLY),
    yearMonth = yearMonth,
    limitCents = limitCents,
    alertThresholdPct = alertThresholdPct,
    updatedAtMs = updatedAtMs,
)

internal fun Budget.toEntity(): BudgetEntity = BudgetEntity(
    id = id,
    ledgerId = ledgerId,
    categoryId = categoryId,
    periodType = periodType.name,
    yearMonth = yearMonth,
    limitCents = limitCents,
    alertThresholdPct = alertThresholdPct,
    updatedAtMs = updatedAtMs,
)

internal fun RecurringRuleEntity.toDomain(): RecurringRule = RecurringRule(
    id = id,
    uid = uid,
    name = name,
    ledgerId = ledgerId,
    type = enumValueOrDefault(type, TransactionKind.EXPENSE),
    amountCents = amountCents,
    categoryId = categoryId,
    accountId = accountId,
    toAccountId = toAccountId,
    merchant = merchant,
    note = note,
    frequency = enumValueOrDefault(frequency, RecurrenceFrequency.MONTHLY),
    intervalCount = intervalCount,
    dayOfWeek = dayOfWeek,
    dayOfMonth = dayOfMonth,
    monthOfYear = monthOfYear,
    timeOfDayMinutes = timeOfDayMinutes,
    startEpochDay = startEpochDay,
    endEpochDay = endEpochDay,
    nextDueEpochDay = nextDueEpochDay,
    lastExecutedEpochDay = lastExecutedEpochDay,
    autoPost = autoPost,
    isEnabled = isEnabled,
    createdAtMs = createdAtMs,
)

internal fun RecurringRule.toEntity(): RecurringRuleEntity = RecurringRuleEntity(
    id = id,
    uid = uid,
    name = name,
    ledgerId = ledgerId,
    type = type.name,
    amountCents = amountCents,
    categoryId = categoryId,
    accountId = accountId,
    toAccountId = toAccountId,
    merchant = merchant,
    note = note,
    frequency = frequency.name,
    intervalCount = intervalCount,
    dayOfWeek = dayOfWeek,
    dayOfMonth = dayOfMonth,
    monthOfYear = monthOfYear,
    timeOfDayMinutes = timeOfDayMinutes,
    startEpochDay = startEpochDay,
    endEpochDay = endEpochDay,
    nextDueEpochDay = nextDueEpochDay,
    lastExecutedEpochDay = lastExecutedEpochDay,
    autoPost = autoPost,
    isEnabled = isEnabled,
    createdAtMs = createdAtMs,
)

internal fun ImportBatchEntity.toDomain(): ImportBatch = ImportBatch(
    id = id,
    format = enumValueOrDefault(format, ImportBatchFormat.QINGJIAN_CSV),
    fileName = fileName,
    fileSha256 = fileSha256,
    totalRows = totalRows,
    importedCount = importedCount,
    duplicateCount = duplicateCount,
    skippedCount = skippedCount,
    errorCount = errorCount,
    createdAtMs = createdAtMs,
)

internal fun ImportBatch.toEntity(): ImportBatchEntity = ImportBatchEntity(
    id = id,
    format = format.name,
    fileName = fileName,
    fileSha256 = fileSha256,
    totalRows = totalRows,
    importedCount = importedCount,
    duplicateCount = duplicateCount,
    skippedCount = skippedCount,
    errorCount = errorCount,
    createdAtMs = createdAtMs,
)

internal fun RecognitionTaskEntity.toDomain(): RecognitionTask = RecognitionTask(
    id = id,
    source = enumValueOrDefault(source, Source.OCR),
    origin = origin,
    status = enumValueOrDefault(status, RecognitionTaskStatus.FAILED),
    message = message,
    transactionId = transactionId,
    allowIncome = allowIncome,
    paymentIdentity = paymentIdentity,
    livePaymentAtMs = livePaymentAtMs,
    diagnosticJson = diagnosticJson,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)

internal fun RecognitionTaskEntity.toQueuedDescriptor(): QueuedTaskDescriptor = QueuedTaskDescriptor(
    taskId = id,
    source = enumValueOrDefault(source, Source.OCR),
    origin = origin,
    allowIncome = allowIncome,
    paymentIdentity = paymentIdentity,
    livePaymentAtMs = livePaymentAtMs,
    createdAtMs = createdAtMs,
)

internal fun AccountChannelDefaultEntity.toDomain(): ChannelDefaultAccount =
    ChannelDefaultAccount(channel = channel, accountId = accountId)

internal fun TransactionIdentityEntity.toDomain(): TransactionIdentity =
    TransactionIdentity(scope = scope, value = value)

internal fun DiagnosticEventEntity.toDomain(): DiagnosticEvent = DiagnosticEvent(
    id = id,
    atMs = atMs,
    channel = channel,
    stage = stage,
    outcome = outcome,
    detailsJson = detailsJson,
)

internal fun DiagnosticEvent.toEntity(): DiagnosticEventEntity = DiagnosticEventEntity(
    id = id,
    atMs = atMs,
    channel = channel,
    stage = stage,
    outcome = outcome,
    detailsJson = detailsJson,
)

internal fun MerchantRuleEntity.toDomain(): MerchantRule = MerchantRule(
    id = id,
    direction = enumValueOrDefault(direction, Direction.EXPENSE),
    matchMode = enumValueOrDefault(matchMode, MerchantMatchMode.EXACT_MERCHANT),
    pattern = pattern,
    patternNormalized = patternNormalized,
    categoryId = categoryId,
    accountId = accountId,
    isAutoLearned = isAutoLearned,
    hitCount = hitCount,
    updatedAtMs = updatedAtMs,
)

internal fun MerchantRule.toEntity(): MerchantRuleEntity = MerchantRuleEntity(
    id = id,
    direction = direction.name,
    matchMode = matchMode.name,
    pattern = pattern,
    patternNormalized = patternNormalized,
    categoryId = categoryId,
    accountId = accountId,
    isAutoLearned = isAutoLearned,
    hitCount = hitCount,
    updatedAtMs = updatedAtMs,
)

internal fun TrashedTransactionEntity.toDomain(): TrashedTransaction = TrashedTransaction(
    id = id,
    uid = uid,
    ledgerId = ledgerId,
    ledgerNameSnapshot = ledgerNameSnapshot,
    type = enumValueOrDefault(type, TransactionKind.EXPENSE),
    amountCents = amountCents,
    discountCents = discountCents,
    categoryId = categoryId,
    categoryNameSnapshot = categoryNameSnapshot,
    accountId = accountId,
    accountNameSnapshot = accountNameSnapshot,
    toAccountId = toAccountId,
    toAccountNameSnapshot = toAccountNameSnapshot,
    refundOfId = refundOfId,
    refundOfUid = refundOfUid,
    merchant = merchant,
    note = note,
    occurredAtMs = occurredAtMs,
    timeExplicit = timeExplicit,
    source = enumValueOrDefault(source, TransactionSource.MANUAL),
    origin = origin,
    externalTxId = externalTxId,
    externalRefundId = externalRefundId,
    reviewState = enumValueOrDefault(reviewState, TransactionReviewState.POSTED),
    duplicateOfId = duplicateOfId,
    recurringRuleId = recurringRuleId,
    recurringDueDay = recurringDueDay,
    importBatchId = importBatchId,
    identities = decodeTrashedIdentities(identitiesSerialized),
    deletedAtMs = deletedAtMs,
)

internal fun TrashedTransaction.toEntity(): TrashedTransactionEntity = TrashedTransactionEntity(
    id = id,
    uid = uid,
    ledgerId = ledgerId,
    ledgerNameSnapshot = ledgerNameSnapshot,
    type = type.name,
    amountCents = amountCents,
    discountCents = discountCents,
    categoryId = categoryId,
    categoryNameSnapshot = categoryNameSnapshot,
    accountId = accountId,
    accountNameSnapshot = accountNameSnapshot,
    toAccountId = toAccountId,
    toAccountNameSnapshot = toAccountNameSnapshot,
    refundOfId = refundOfId,
    refundOfUid = refundOfUid,
    merchant = merchant,
    note = note,
    occurredAtMs = occurredAtMs,
    timeExplicit = timeExplicit,
    source = source.name,
    origin = origin,
    externalTxId = externalTxId,
    externalRefundId = externalRefundId,
    reviewState = reviewState.name,
    duplicateOfId = duplicateOfId,
    recurringRuleId = recurringRuleId,
    recurringDueDay = recurringDueDay,
    importBatchId = importBatchId,
    identitiesSerialized = encodeTrashedIdentities(identities),
    deletedAtMs = deletedAtMs,
)

internal inline fun <reified E : Enum<E>> enumValueOrDefault(raw: String, fallback: E): E =
    enumValues<E>().firstOrNull { it.name == raw } ?: fallback

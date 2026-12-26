/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.model

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind

/** Provenance source stored in Room `transactions.source`. */
enum class TransactionSource {
    MANUAL,
    OCR,
    IMAGE,
    RECURRING,
    IMPORT,
    SMS,
    NOTIFICATION,
}

fun Source.toTransactionSource(): TransactionSource = when (this) {
    Source.OCR -> TransactionSource.OCR
    Source.IMAGE -> TransactionSource.IMAGE
    Source.SMS -> TransactionSource.SMS
    Source.NOTIFICATION -> TransactionSource.NOTIFICATION
    Source.MANUAL -> TransactionSource.MANUAL
}

fun TransactionSource.toCoreSource(): Source = when (this) {
    TransactionSource.OCR -> Source.OCR
    TransactionSource.IMAGE -> Source.IMAGE
    TransactionSource.SMS -> Source.SMS
    TransactionSource.NOTIFICATION -> Source.NOTIFICATION
    TransactionSource.MANUAL,
    TransactionSource.RECURRING,
    TransactionSource.IMPORT,
    -> Source.MANUAL
}

enum class TransactionReviewState {
    POSTED,
    REVIEW,
}

enum class BudgetPeriodType {
    WEEKLY,
    MONTHLY,
    YEARLY,
}

enum class ImportBatchFormat {
    QINGJIAN_CSV,
    WECHAT_CSV,
    ALIPAY_CSV,
    QIANJI_CSV,
    QINGJIAN_BACKUP_JSON,
}

enum class RecognitionTaskStatus {
    CAPTURING,
    QUEUED,
    RECOGNIZING,
    PENDING_OVERLAY,
    SUCCEEDED,
    REVIEW,
    DUPLICATE,
    NO_BILL,
    SKIPPED,
    DISMISSED,
    CANCELLED,
    FAILED,
    ;

    val isTerminal: Boolean
        get() = this in terminalStatuses

    companion object {
        private val terminalStatuses = setOf(
            SUCCEEDED,
            REVIEW,
            DUPLICATE,
            NO_BILL,
            SKIPPED,
            DISMISSED,
            CANCELLED,
            FAILED,
        )
    }
}

enum class StatsPeriodType {
    WEEK,
    MONTH,
    YEAR,
}

enum class BudgetAlertLevel {
    NORMAL,
    WARNING,
    EXCEEDED,
}

enum class ReconcileMode {
    ADJUST_OPENING_BALANCE,
    POST_ADJUSTMENT_TRANSACTION,
}

/** Room v1 `ledgers` domain entity. */
data class Ledger(
    val id: Long = 0L,
    val uid: String,
    val name: String,
    val iconKey: String = "ledger_default",
    val colorHex: String = "#1A7F72",
    val isDefault: Boolean = false,
    val sortOrder: Int = 0,
    val createdAtMs: Long = 0L,
)

/** Room v1 `accounts` domain entity with O(1) rename cascade and immutable [iconKey]. */
data class Account(
    val id: Long = 0L,
    val uid: String,
    val name: String,
    val nameNormalized: String,
    val accountType: AccountType,
    val kind: String = "custom",
    val iconKey: String = "wallet",
    val colorHex: String = "#1A7F72",
    val initialBalanceCents: Long = 0L,
    val balanceCents: Long = 0L,
    val creditLimitCents: Long? = null,
    val billDay: Int? = null,
    val repayDay: Int? = null,
    val includeInNetWorth: Boolean = true,
    val isArchived: Boolean = false,
    val sortOrder: Int = 0,
    val note: String = "",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

/** Room v1 `categories` domain entity. */
data class Category(
    val id: Long = 0L,
    val uid: String,
    val name: String,
    val direction: Direction,
    val iconKey: String = "category_other",
    val colorHex: String = "#1A7F72",
    val parentId: Long? = null,
    val isSystem: Boolean = false,
    val isArchived: Boolean = false,
    val sortOrder: Int = 0,
)

/** Room v1 `transactions` domain entity (strict integer cents + signed account effects). */
data class Transaction(
    val id: Long = 0L,
    val uid: String,
    val ledgerId: Long,
    val type: TransactionKind,
    val amountCents: Long,
    val categoryId: Long? = null,
    val accountId: Long? = null,
    val toAccountId: Long? = null,
    val accountEffectCents: Long = 0L,
    val toAccountEffectCents: Long = 0L,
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
    val createdAtMs: Long = occurredAtMs,
    val updatedAtMs: Long = occurredAtMs,
    val discountCents: Long = 0L,
) {
    val hasDiscount: Boolean
        get() = discountCents > 0L

    val originalAmountCents: Long
        get() = BookkeepingMath.originalAmountCents(amountCents, discountCents)
}

/** Room `budgets` domain entity. */
data class Budget(
    val id: Long = 0L,
    val ledgerId: Long,
    val categoryId: Long? = null,
    val periodType: BudgetPeriodType = BudgetPeriodType.MONTHLY,
    val yearMonth: Int = 0,
    val limitCents: Long,
    val alertThresholdPct: Int = 80,
    val updatedAtMs: Long = 0L,
)

/** Room v1 `recurring_rules` domain entity. */
data class RecurringRule(
    val id: Long = 0L,
    val uid: String,
    val name: String,
    val ledgerId: Long,
    val type: TransactionKind,
    val amountCents: Long,
    val categoryId: Long? = null,
    val accountId: Long,
    val toAccountId: Long? = null,
    val merchant: String = "",
    val note: String = "",
    val frequency: RecurrenceFrequency,
    val intervalCount: Int = 1,
    val dayOfWeek: Int? = null,
    val dayOfMonth: Int? = null,
    val monthOfYear: Int? = null,
    val timeOfDayMinutes: Int = 540,
    val startEpochDay: Long,
    val endEpochDay: Long? = null,
    val nextDueEpochDay: Long,
    val lastExecutedEpochDay: Long? = null,
    val autoPost: Boolean = true,
    val isEnabled: Boolean = true,
    val createdAtMs: Long = 0L,
)

/** Room v1 `import_batches` domain entity. */
data class ImportBatch(
    val id: Long = 0L,
    val format: ImportBatchFormat,
    val fileName: String,
    val fileSha256: String,
    val totalRows: Int,
    val importedCount: Int,
    val duplicateCount: Int,
    val skippedCount: Int,
    val errorCount: Int,
    val createdAtMs: Long,
)

/** Room v1 `recognition_tasks` domain entity. */
data class RecognitionTask(
    val id: Long = 0L,
    val source: Source,
    val origin: String,
    val status: RecognitionTaskStatus,
    val message: String,
    val transactionId: Long? = null,
    val allowIncome: Boolean = false,
    val paymentIdentity: String? = null,
    val livePaymentAtMs: Long? = null,
    val diagnosticJson: String = "{}",
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/** Room v3 `merchant_rules` offline merchant-to-category/account learning & manual keyword rule. */
data class MerchantRule(
    val id: Long = 0L,
    val direction: Direction,
    val matchMode: MerchantMatchMode = MerchantMatchMode.EXACT_MERCHANT,
    val pattern: String,
    val patternNormalized: String,
    val categoryId: Long? = null,
    val accountId: Long? = null,
    val isAutoLearned: Boolean = true,
    val hitCount: Int = 1,
    val updatedAtMs: Long = 0L,
)

/** Room `account_channel_defaults` domain entity. */
data class ChannelDefaultAccount(
    val channel: String,
    val accountId: Long,
)

/** Room `diagnostic_events` domain entity (300-row Zero-PII ring). */
data class DiagnosticEvent(
    val id: Long = 0L,
    val atMs: Long,
    val channel: String,
    val stage: String,
    val outcome: String,
    val detailsJson: String = "{}",
)

/** Local offline blackbox crash log entry (rolling max 10, Zero-PII). */
data class CrashRecord(
    val id: String,
    val occurredAtMs: Long,
    val appVersion: String,
    val versionCode: Int,
    val deviceSummary: String,
    val threadName: String,
    val exceptionType: String,
    val summary: String,
    val stackTrace: String,
)

/** Domain-level validation failure (subtype of [IllegalArgumentException] for clean interoperability). */
class DomainValidationException(message: String) : IllegalArgumentException(message)

/** Domain-level persistence constraint violation (e.g. FK RESTRICT / UNIQUE conflict) decoupled from SQLite. */
class DomainConstraintException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Canonical account name normalization for uniqueness checks across spaces and casing. */
fun normalizeAccountName(name: String): String = name.trim().lowercase()

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.model

import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.QingJianBackupSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import java.io.IOException
import java.time.LocalDate

/** Category aggregation row for expense, net-refund, or income breakdowns. */
data class CategoryStatItem(
    val categoryId: Long?,
    val categoryName: String,
    val iconKey: String,
    val colorHex: String,
    val amountCents: Long,
    val ratio: Double,
    val transactionCount: Int,
    val refundCount: Int = 0,
)

/** Period-scoped single-category drill-down aggregation aligned 1:1 with stats breakdown rows. */
data class CategoryPeriodDetailSummary(
    val transactions: List<Transaction>,
    val primaryCount: Int,
    val refundCount: Int,
    val totalCents: Long,
)

/** Single time bucket in a WEEK / MONTH / YEAR trend series. */
data class TrendPoint(
    val label: String,
    val startEpochDay: Long,
    val endEpochDay: Long,
    val expenseCents: Long,
    val incomeCents: Long,
    val netCents: Long,
)

/** Evaluated budget progress and alert state for a period. */
data class BudgetStatusItem(
    val budget: Budget,
    val categoryName: String,
    val spentCents: Long,
    val limitCents: Long,
    val remainingCents: Long,
    val ratio: Double,
    val overBudget: Boolean,
    val alertLevel: BudgetAlertLevel,
    val cycleStartDate: LocalDate? = null,
    val cycleEndDate: LocalDate? = null,
    val remainingDays: Int = 0,
    val remainingDailyCents: Long? = null,
)

/** Aggregated analytics summary for a WEEK, MONTH, or YEAR window. */
data class PeriodStatsSummary(
    val periodType: StatsPeriodType,
    val startEpochMs: Long,
    val endExclusiveEpochMs: Long,
    val grossExpenseCents: Long,
    val refundedCents: Long,
    val netExpenseCents: Long,
    val totalIncomeCents: Long,
    val netBalanceCents: Long,
    val previousNetExpenseCents: Long,
    val previousTotalIncomeCents: Long,
    val expenseChangePct: Double?,
    val incomeChangePct: Double?,
    val categoryBreakdown: List<CategoryStatItem>,
    val incomeCategoryBreakdown: List<CategoryStatItem>,
    val trendPoints: List<TrendPoint>,
    val budgetStatuses: List<BudgetStatusItem>,
    val transactionCount: Int,
    val totalDiscountCents: Long = 0L,
    val netRefundCategoryBreakdown: List<CategoryStatItem> = emptyList(),
    val signedNetExpenseCents: Long = grossExpenseCents - refundedCents,
    val positiveExpenseTotalCents: Long = netExpenseCents,
) {
    /** Excess refund magnitude when period refunds exceed period gross spend (`0L` otherwise). */
    val netRefundExcessCents: Long
        get() = if (signedNetExpenseCents < 0L) {
            if (signedNetExpenseCents == Long.MIN_VALUE) Long.MAX_VALUE else -signedNetExpenseCents
        } else {
            0L
        }
}

/** Result of an atomic account reconciliation. */
data class ReconcileResult(
    val account: Account,
    val diffCents: Long,
    val mode: ReconcileMode,
    val adjustmentTransaction: Transaction? = null,
)

/** Normalized candidate row produced during step-1 bill import preview. */
data class ImportPreviewRow(
    val uid: String,
    val occurredAtMs: Long,
    val kind: TransactionKind,
    val amountCents: Long,
    val categoryName: String,
    val accountName: String = "",
    val toAccountName: String = "",
    val merchant: String = "",
    val note: String = "",
    val source: Source = Source.MANUAL,
    val origin: String = "",
    val externalTxId: String? = null,
    val recordedAtMs: Long = occurredAtMs,
    val timeExplicit: Boolean = true,
    val refund: RefundInfo? = null,
    val isDuplicate: Boolean = false,
    val refundOfUid: String? = null,
    val externalRefundId: String? = null,
    val discountCents: Long = 0L,
    val reviewState: TransactionReviewState = TransactionReviewState.POSTED,
)

/** Step-1 import preview report before modifying the database. */
data class ImportPreview(
    val format: ImportBatchFormat,
    val fileName: String,
    val fileSha256: String,
    val totalRows: Int,
    val rows: List<ImportPreviewRow>,
    val duplicateCount: Int,
    val errorMessages: List<String>,
    val backupSnapshot: QingJianBackupSnapshot? = null,
) {
    val newRowCount: Int get() = rows.count { !it.isDuplicate }
    val errorCount: Int get() = errorMessages.size
}

/** Step-2 import commit result linking back to the recorded [ImportBatch]. */
data class ImportCommitSummary(
    val batch: ImportBatch,
    val importedTransactionIds: List<Long>,
    val linkedRefundCount: Int,
    val createdAccountCount: Int,
    val createdCategoryCount: Int,
)

/** Result of undoing an imported batch atomically. */
data class ImportUndoSummary(
    val batchId: Long,
    val found: Boolean,
    val deletedTransactionCount: Int,
)

/** Result of a full plaintext backup restore operation. */
data class BackupRestoreSummary(
    val ledgerCount: Int,
    val accountCount: Int,
    val categoryCount: Int,
    val channelDefaultCount: Int,
    val budgetCount: Int,
    val recurringRuleCount: Int,
    val transactionCount: Int,
    val identityCount: Int,
    val merchantRuleCount: Int = 0,
)

/** Classifies why persisted AppLock configuration could not be read or written. */
enum class AppLockStorageFailureKind {
    IO_ERROR,
    CORRUPTED,
}

/**
 * Typed fail-closed storage exception thrown by [com.evenau25.qingjian.domain.port.AppLockRepositoryPort]
 * when persisted AppLock settings cannot be read due to transient I/O failure or file corruption.
 */
class AppLockStorageException(
    val kind: AppLockStorageFailureKind,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Snapshot of cold-start PIN/biometric app-lock state. */
data class AppLockState(
    val isEnabled: Boolean,
    val isLocked: Boolean,
    val failedAttempts: Int,
    val lockoutUntilMs: Long,
    val remainingLockoutMs: Long,
    val maxAttemptsBeforeLockout: Int = 5,
    val hasPin: Boolean = true,
    val storageFailure: AppLockStorageFailureKind? = null,
) {
    val isLockedOut: Boolean get() = remainingLockoutMs > 0L
    val hasStorageFailure: Boolean get() = storageFailure != null
}

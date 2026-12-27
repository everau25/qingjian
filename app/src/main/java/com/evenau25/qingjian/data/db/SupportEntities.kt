/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "recurring_rules",
    foreignKeys = [
        ForeignKey(
            entity = LedgerEntity::class,
            parentColumns = ["id"],
            childColumns = ["ledger_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = CategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["category_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["to_account_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["uid"], name = "idx_recurring_uid", unique = true),
        Index(value = ["is_enabled", "next_due_epoch_day"], name = "idx_recurring_due"),
        Index(value = ["ledger_id"], name = "idx_recurring_ledger"),
        Index(value = ["category_id"], name = "idx_recurring_category"),
        Index(value = ["account_id"], name = "idx_recurring_account"),
        Index(value = ["to_account_id"], name = "idx_recurring_to_account"),
    ],
)
data class RecurringRuleEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "uid")
    val uid: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "ledger_id")
    val ledgerId: Long,
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "amount_cents")
    val amountCents: Long,
    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,
    @ColumnInfo(name = "account_id")
    val accountId: Long,
    @ColumnInfo(name = "to_account_id")
    val toAccountId: Long? = null,
    @ColumnInfo(name = "merchant", defaultValue = "")
    val merchant: String = "",
    @ColumnInfo(name = "note", defaultValue = "")
    val note: String = "",
    @ColumnInfo(name = "frequency")
    val frequency: String,
    @ColumnInfo(name = "interval_count", defaultValue = "1")
    val intervalCount: Int = 1,
    @ColumnInfo(name = "day_of_week")
    val dayOfWeek: Int? = null,
    @ColumnInfo(name = "day_of_month")
    val dayOfMonth: Int? = null,
    @ColumnInfo(name = "month_of_year")
    val monthOfYear: Int? = null,
    @ColumnInfo(name = "time_of_day_minutes", defaultValue = "540")
    val timeOfDayMinutes: Int = 540,
    @ColumnInfo(name = "start_epoch_day")
    val startEpochDay: Long,
    @ColumnInfo(name = "end_epoch_day")
    val endEpochDay: Long? = null,
    @ColumnInfo(name = "next_due_epoch_day")
    val nextDueEpochDay: Long,
    @ColumnInfo(name = "last_executed_epoch_day")
    val lastExecutedEpochDay: Long? = null,
    @ColumnInfo(name = "auto_post", defaultValue = "1")
    val autoPost: Boolean = true,
    @ColumnInfo(name = "is_enabled", defaultValue = "1")
    val isEnabled: Boolean = true,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

@Entity(
    tableName = "import_batches",
    indices = [
        Index(
            value = ["created_at_ms"],
            orders = [Index.Order.DESC],
            name = "idx_import_batches_time",
        ),
    ],
)
data class ImportBatchEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "format")
    val format: String,
    @ColumnInfo(name = "file_name")
    val fileName: String,
    @ColumnInfo(name = "file_sha256")
    val fileSha256: String,
    @ColumnInfo(name = "total_rows")
    val totalRows: Int,
    @ColumnInfo(name = "imported_count")
    val importedCount: Int,
    @ColumnInfo(name = "duplicate_count")
    val duplicateCount: Int,
    @ColumnInfo(name = "skipped_count")
    val skippedCount: Int,
    @ColumnInfo(name = "error_count")
    val errorCount: Int,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

@Entity(
    tableName = "recognition_tasks",
    foreignKeys = [
        ForeignKey(
            entity = TransactionEntity::class,
            parentColumns = ["id"],
            childColumns = ["transaction_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["status", "id"], name = "idx_rec_tasks_status"),
        Index(value = ["payment_identity"], name = "idx_rec_tasks_identity"),
        Index(value = ["transaction_id"], name = "idx_rec_tasks_tx"),
    ],
)
data class RecognitionTaskEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "source")
    val source: String,
    @ColumnInfo(name = "origin")
    val origin: String,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "message")
    val message: String,
    @ColumnInfo(name = "transaction_id")
    val transactionId: Long? = null,
    @ColumnInfo(name = "allow_income", defaultValue = "0")
    val allowIncome: Boolean = false,
    @ColumnInfo(name = "payment_identity")
    val paymentIdentity: String? = null,
    @ColumnInfo(name = "live_payment_at_ms")
    val livePaymentAtMs: Long? = null,
    @ColumnInfo(name = "diagnostic_json", defaultValue = "{}")
    val diagnosticJson: String = "{}",
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(
    tableName = "account_channel_defaults",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["account_id"], name = "idx_channel_defaults_account")],
)
data class AccountChannelDefaultEntity(
    @PrimaryKey
    @ColumnInfo(name = "channel")
    val channel: String,
    @ColumnInfo(name = "account_id")
    val accountId: Long,
)

@Entity(
    tableName = "transaction_identities",
    primaryKeys = ["transaction_id", "scope"],
    foreignKeys = [
        ForeignKey(
            entity = TransactionEntity::class,
            parentColumns = ["id"],
            childColumns = ["transaction_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["scope", "value"], name = "idx_tx_identities_scope_val")],
)
data class TransactionIdentityEntity(
    @ColumnInfo(name = "transaction_id")
    val transactionId: Long,
    @ColumnInfo(name = "scope")
    val scope: String,
    @ColumnInfo(name = "value")
    val value: String,
)

@Entity(
    tableName = "capture_events",
    indices = [Index(value = ["received_at_ms"], name = "idx_capture_events_time")],
)
data class CaptureEventEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_key")
    val eventKey: String,
    @ColumnInfo(name = "received_at_ms")
    val receivedAtMs: Long,
)

@Entity(
    tableName = "diagnostic_events",
    indices = [
        Index(
            value = ["at_ms", "id"],
            orders = [Index.Order.DESC, Index.Order.DESC],
            name = "idx_diag_events_time",
        ),
    ],
)
data class DiagnosticEventEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "at_ms")
    val atMs: Long,
    @ColumnInfo(name = "channel")
    val channel: String,
    @ColumnInfo(name = "stage")
    val stage: String,
    @ColumnInfo(name = "outcome")
    val outcome: String,
    @ColumnInfo(name = "details_json", defaultValue = "{}")
    val detailsJson: String = "{}",
)

@Entity(
    tableName = "merchant_rules",
    foreignKeys = [
        ForeignKey(
            entity = CategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["category_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["account_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(
            value = ["direction", "match_mode", "pattern_normalized"],
            name = "idx_merchant_rules_unique",
            unique = true,
        ),
        Index(value = ["category_id"], name = "idx_merchant_rules_category"),
        Index(value = ["account_id"], name = "idx_merchant_rules_account"),
    ],
)
data class MerchantRuleEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "direction")
    val direction: String,
    @ColumnInfo(name = "match_mode", defaultValue = "EXACT_MERCHANT")
    val matchMode: String = "EXACT_MERCHANT",
    @ColumnInfo(name = "pattern")
    val pattern: String,
    @ColumnInfo(name = "pattern_normalized")
    val patternNormalized: String,
    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,
    @ColumnInfo(name = "account_id")
    val accountId: Long? = null,
    @ColumnInfo(name = "is_auto_learned", defaultValue = "1")
    val isAutoLearned: Boolean = true,
    @ColumnInfo(name = "hit_count", defaultValue = "1")
    val hitCount: Int = 1,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(
    tableName = "trashed_transactions",
    indices = [
        Index(
            value = ["deleted_at_ms", "id"],
            orders = [Index.Order.DESC, Index.Order.DESC],
            name = "idx_trashed_tx_deleted_at",
        ),
        Index(value = ["uid"], name = "idx_trashed_tx_uid"),
    ],
)
data class TrashedTransactionEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "uid")
    val uid: String,
    @ColumnInfo(name = "ledger_id")
    val ledgerId: Long,
    @ColumnInfo(name = "ledger_name_snapshot", defaultValue = "")
    val ledgerNameSnapshot: String = "",
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "amount_cents")
    val amountCents: Long,
    @ColumnInfo(name = "discount_cents", defaultValue = "0")
    val discountCents: Long = 0L,
    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,
    @ColumnInfo(name = "category_name_snapshot", defaultValue = "")
    val categoryNameSnapshot: String = "",
    @ColumnInfo(name = "account_id")
    val accountId: Long? = null,
    @ColumnInfo(name = "account_name_snapshot", defaultValue = "")
    val accountNameSnapshot: String = "",
    @ColumnInfo(name = "to_account_id")
    val toAccountId: Long? = null,
    @ColumnInfo(name = "to_account_name_snapshot", defaultValue = "")
    val toAccountNameSnapshot: String = "",
    @ColumnInfo(name = "refund_of_id")
    val refundOfId: Long? = null,
    @ColumnInfo(name = "refund_of_uid")
    val refundOfUid: String? = null,
    @ColumnInfo(name = "merchant", defaultValue = "")
    val merchant: String = "",
    @ColumnInfo(name = "note", defaultValue = "")
    val note: String = "",
    @ColumnInfo(name = "occurred_at_ms")
    val occurredAtMs: Long,
    @ColumnInfo(name = "time_explicit", defaultValue = "1")
    val timeExplicit: Boolean = true,
    @ColumnInfo(name = "source")
    val source: String,
    @ColumnInfo(name = "origin", defaultValue = "")
    val origin: String = "",
    @ColumnInfo(name = "external_tx_id")
    val externalTxId: String? = null,
    @ColumnInfo(name = "external_refund_id")
    val externalRefundId: String? = null,
    @ColumnInfo(name = "review_state", defaultValue = "POSTED")
    val reviewState: String = "POSTED",
    @ColumnInfo(name = "duplicate_of_id")
    val duplicateOfId: Long? = null,
    @ColumnInfo(name = "recurring_rule_id")
    val recurringRuleId: Long? = null,
    @ColumnInfo(name = "recurring_due_day")
    val recurringDueDay: Long? = null,
    @ColumnInfo(name = "import_batch_id")
    val importBatchId: Long? = null,
    @ColumnInfo(name = "identities_serialized", defaultValue = "")
    val identitiesSerialized: String = "",
    @ColumnInfo(name = "deleted_at_ms")
    val deletedAtMs: Long,
)

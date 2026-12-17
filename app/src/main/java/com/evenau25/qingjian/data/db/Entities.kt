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
    tableName = "ledgers",
    indices = [Index(value = ["uid"], name = "idx_ledgers_uid", unique = true)],
)
data class LedgerEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "uid")
    val uid: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "icon_key")
    val iconKey: String,
    @ColumnInfo(name = "color_hex")
    val colorHex: String,
    @ColumnInfo(name = "is_default", defaultValue = "0")
    val isDefault: Boolean = false,
    @ColumnInfo(name = "sort_order", defaultValue = "0")
    val sortOrder: Int = 0,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

@Entity(
    tableName = "accounts",
    indices = [
        Index(value = ["uid"], name = "idx_accounts_uid", unique = true),
        Index(value = ["name_normalized"], name = "idx_accounts_name_normalized", unique = true),
    ],
)
data class AccountEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "uid")
    val uid: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "name_normalized")
    val nameNormalized: String,
    @ColumnInfo(name = "account_type")
    val accountType: String,
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "icon_key")
    val iconKey: String,
    @ColumnInfo(name = "color_hex")
    val colorHex: String,
    @ColumnInfo(name = "initial_balance_cents", defaultValue = "0")
    val initialBalanceCents: Long = 0L,
    @ColumnInfo(name = "balance_cents", defaultValue = "0")
    val balanceCents: Long = 0L,
    @ColumnInfo(name = "credit_limit_cents")
    val creditLimitCents: Long? = null,
    @ColumnInfo(name = "bill_day")
    val billDay: Int? = null,
    @ColumnInfo(name = "repay_day")
    val repayDay: Int? = null,
    @ColumnInfo(name = "include_in_net_worth", defaultValue = "1")
    val includeInNetWorth: Boolean = true,
    @ColumnInfo(name = "is_archived", defaultValue = "0")
    val isArchived: Boolean = false,
    @ColumnInfo(name = "sort_order", defaultValue = "0")
    val sortOrder: Int = 0,
    @ColumnInfo(name = "note", defaultValue = "")
    val note: String = "",
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(
    tableName = "categories",
    foreignKeys = [
        ForeignKey(
            entity = CategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["parent_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["uid"], name = "idx_categories_uid", unique = true),
        Index(value = ["parent_id"], name = "idx_categories_parent"),
        Index(value = ["direction", "name"], name = "idx_categories_dir_name"),
    ],
)
data class CategoryEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "uid")
    val uid: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "direction")
    val direction: String,
    @ColumnInfo(name = "icon_key")
    val iconKey: String,
    @ColumnInfo(name = "color_hex")
    val colorHex: String,
    @ColumnInfo(name = "parent_id")
    val parentId: Long? = null,
    @ColumnInfo(name = "is_system", defaultValue = "0")
    val isSystem: Boolean = false,
    @ColumnInfo(name = "is_archived", defaultValue = "0")
    val isArchived: Boolean = false,
    @ColumnInfo(name = "sort_order", defaultValue = "0")
    val sortOrder: Int = 0,
)

@Entity(
    tableName = "transactions",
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
        ForeignKey(
            entity = TransactionEntity::class,
            parentColumns = ["id"],
            childColumns = ["refund_of_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = RecurringRuleEntity::class,
            parentColumns = ["id"],
            childColumns = ["recurring_rule_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
        ForeignKey(
            entity = ImportBatchEntity::class,
            parentColumns = ["id"],
            childColumns = ["import_batch_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["uid"], name = "idx_tx_uid", unique = true),
        Index(
            value = ["ledger_id", "occurred_at_ms", "id"],
            orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC],
            name = "idx_tx_ledger_time",
        ),
        Index(
            value = ["account_id", "occurred_at_ms", "id"],
            orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC],
            name = "idx_tx_account_time",
        ),
        Index(
            value = ["to_account_id", "occurred_at_ms"],
            orders = [Index.Order.ASC, Index.Order.DESC],
            name = "idx_tx_to_account_time",
        ),
        Index(
            value = ["category_id", "occurred_at_ms"],
            orders = [Index.Order.ASC, Index.Order.DESC],
            name = "idx_tx_category_time",
        ),
        Index(value = ["refund_of_id"], name = "idx_tx_refund_of"),
        Index(value = ["external_tx_id"], name = "idx_tx_external_id"),
        Index(value = ["amount_cents", "type", "occurred_at_ms"], name = "idx_tx_dedup_window"),
        Index(value = ["import_batch_id"], name = "idx_tx_import_batch"),
        Index(
            value = ["recurring_rule_id", "recurring_due_day"],
            name = "idx_tx_recurring_once",
            unique = true,
        ),
    ],
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "uid")
    val uid: String,
    @ColumnInfo(name = "ledger_id")
    val ledgerId: Long,
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "amount_cents")
    val amountCents: Long,
    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,
    @ColumnInfo(name = "account_id")
    val accountId: Long? = null,
    @ColumnInfo(name = "to_account_id")
    val toAccountId: Long? = null,
    @ColumnInfo(name = "account_effect_cents", defaultValue = "0")
    val accountEffectCents: Long = 0L,
    @ColumnInfo(name = "to_account_effect_cents", defaultValue = "0")
    val toAccountEffectCents: Long = 0L,
    @ColumnInfo(name = "refund_of_id")
    val refundOfId: Long? = null,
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
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(
    tableName = "templates",
    foreignKeys = [
        ForeignKey(
            entity = LedgerEntity::class,
            parentColumns = ["id"],
            childColumns = ["ledger_id"],
            onDelete = ForeignKey.CASCADE,
        ),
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
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["to_account_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["uid"], name = "idx_templates_uid", unique = true),
        Index(value = ["ledger_id"], name = "idx_templates_ledger"),
        Index(value = ["category_id"], name = "idx_templates_category"),
        Index(value = ["account_id"], name = "idx_templates_account"),
        Index(value = ["to_account_id"], name = "idx_templates_to_account"),
    ],
)
data class TemplateEntity(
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
    val amountCents: Long? = null,
    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,
    @ColumnInfo(name = "account_id")
    val accountId: Long? = null,
    @ColumnInfo(name = "to_account_id")
    val toAccountId: Long? = null,
    @ColumnInfo(name = "merchant", defaultValue = "")
    val merchant: String = "",
    @ColumnInfo(name = "note", defaultValue = "")
    val note: String = "",
    @ColumnInfo(name = "sort_order", defaultValue = "0")
    val sortOrder: Int = 0,
    @ColumnInfo(name = "usage_count", defaultValue = "0")
    val usageCount: Int = 0,
)

@Entity(
    tableName = "budgets",
    foreignKeys = [
        ForeignKey(
            entity = LedgerEntity::class,
            parentColumns = ["id"],
            childColumns = ["ledger_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = CategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["category_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["ledger_id", "category_id", "period_type", "year_month"],
            name = "idx_budgets_scope",
        ),
        Index(value = ["category_id"], name = "idx_budgets_category"),
    ],
)
data class BudgetEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,
    @ColumnInfo(name = "ledger_id")
    val ledgerId: Long,
    @ColumnInfo(name = "category_id")
    val categoryId: Long? = null,
    @ColumnInfo(name = "period_type", defaultValue = "MONTHLY")
    val periodType: String = "MONTHLY",
    @ColumnInfo(name = "year_month", defaultValue = "0")
    val yearMonth: Int = 0,
    @ColumnInfo(name = "limit_cents")
    val limitCents: Long,
    @ColumnInfo(name = "alert_threshold_pct", defaultValue = "80")
    val alertThresholdPct: Int = 80,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

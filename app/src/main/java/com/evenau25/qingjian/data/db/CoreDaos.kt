/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface LedgerDao {
    @Query("SELECT * FROM ledgers ORDER BY sort_order ASC, id ASC")
    fun observeAll(): Flow<List<LedgerEntity>>

    @Query("SELECT * FROM ledgers ORDER BY sort_order ASC, id ASC")
    suspend fun getAll(): List<LedgerEntity>

    @Query("SELECT * FROM ledgers WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): LedgerEntity?

    @Query("SELECT * FROM ledgers WHERE uid = :uid LIMIT 1")
    suspend fun getByUid(uid: String): LedgerEntity?

    @Query("SELECT * FROM ledgers ORDER BY is_default DESC, sort_order ASC, id ASC LIMIT 1")
    suspend fun getDefault(): LedgerEntity?

    @Query("SELECT COUNT(*) FROM ledgers")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: LedgerEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: LedgerEntity): Long

    @Update
    suspend fun update(entity: LedgerEntity)

    @Query("DELETE FROM ledgers WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM ledgers")
    suspend fun clearAll()
}

@Dao
interface AccountDao {
    @Query(
        "SELECT * FROM accounts WHERE (:includeArchived = 1 OR is_archived = 0) " +
            "ORDER BY is_archived ASC, sort_order ASC, id ASC",
    )
    fun observeAll(includeArchived: Boolean): Flow<List<AccountEntity>>

    @Query(
        "SELECT * FROM accounts WHERE (:includeArchived = 1 OR is_archived = 0) " +
            "ORDER BY is_archived ASC, sort_order ASC, id ASC",
    )
    suspend fun getAll(includeArchived: Boolean): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): AccountEntity?

    @Query("SELECT * FROM accounts WHERE uid = :uid LIMIT 1")
    suspend fun getByUid(uid: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE name_normalized = :nameNormalized LIMIT 1")
    suspend fun getByNormalizedName(nameNormalized: String): AccountEntity?

    @Query("SELECT COUNT(*) FROM accounts")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: AccountEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: AccountEntity): Long

    @Update
    suspend fun update(entity: AccountEntity)

    @Query(
        "UPDATE accounts SET balance_cents = balance_cents + :deltaCents, " +
            "updated_at_ms = :updatedAtMs WHERE id = :accountId",
    )
    suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long)

    @Query(
        "UPDATE accounts SET initial_balance_cents = :newInitialBalanceCents, " +
            "balance_cents = :newBalanceCents, updated_at_ms = :updatedAtMs WHERE id = :accountId",
    )
    suspend fun updateOpeningAndBalance(
        accountId: Long,
        newInitialBalanceCents: Long,
        newBalanceCents: Long,
        updatedAtMs: Long,
    )

    @Query(
        "UPDATE accounts SET name = :newName, name_normalized = :newNameNormalized, " +
            "updated_at_ms = :updatedAtMs WHERE id = :accountId",
    )
    suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM accounts")
    suspend fun clearAll()
}

@Dao
interface CategoryDao {
    @Query(
        "SELECT * FROM categories WHERE (:includeArchived = 1 OR is_archived = 0) " +
            "ORDER BY is_archived ASC, sort_order ASC, id ASC",
    )
    fun observeAll(includeArchived: Boolean): Flow<List<CategoryEntity>>

    @Query(
        "SELECT * FROM categories WHERE (:includeArchived = 1 OR is_archived = 0) " +
            "ORDER BY is_archived ASC, sort_order ASC, id ASC",
    )
    suspend fun getAll(includeArchived: Boolean): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): CategoryEntity?

    @Query("SELECT * FROM categories WHERE uid = :uid LIMIT 1")
    suspend fun getByUid(uid: String): CategoryEntity?

    @Query(
        "SELECT * FROM categories WHERE direction = :direction AND name = :name " +
            "ORDER BY CASE WHEN parent_id IS NULL THEN 0 ELSE 1 END, is_archived ASC, id ASC LIMIT 1",
    )
    suspend fun findByDirectionAndName(direction: String, name: String): CategoryEntity?

    @Query(
        "SELECT * FROM categories WHERE uid = :preferredUid " +
            "OR (direction = :direction AND name = '其他') " +
            "ORDER BY CASE WHEN uid = :preferredUid THEN 0 WHEN is_system = 1 THEN 1 " +
            "WHEN parent_id IS NULL THEN 2 ELSE 3 END, is_archived ASC, id ASC LIMIT 1",
    )
    suspend fun getFallbackCategory(direction: String, preferredUid: String): CategoryEntity?

    @Query("SELECT COUNT(*) FROM categories")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: CategoryEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: CategoryEntity): Long

    @Update
    suspend fun update(entity: CategoryEntity)

    @Query("DELETE FROM categories WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query(
        "DELETE FROM categories WHERE id NOT IN " +
            "(SELECT DISTINCT parent_id FROM categories WHERE parent_id IS NOT NULL)",
    )
    suspend fun deleteLeafCategories(): Int
}

@Dao
interface TemplateDao {
    @Query("SELECT * FROM templates WHERE ledger_id = :ledgerId ORDER BY sort_order ASC, id ASC")
    fun observeByLedger(ledgerId: Long): Flow<List<TemplateEntity>>

    @Query("SELECT * FROM templates ORDER BY sort_order ASC, id ASC")
    suspend fun getAll(): List<TemplateEntity>

    @Query("SELECT * FROM templates WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): TemplateEntity?

    @Query("SELECT * FROM templates WHERE uid = :uid LIMIT 1")
    suspend fun getByUid(uid: String): TemplateEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: TemplateEntity): Long

    @Update
    suspend fun update(entity: TemplateEntity)

    @Query("UPDATE templates SET usage_count = usage_count + 1 WHERE id = :id")
    suspend fun incrementUsage(id: Long)

    @Query("DELETE FROM templates WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM templates")
    suspend fun clearAll()
}

@Dao
interface BudgetDao {
    @Query(
        "SELECT * FROM budgets WHERE ledger_id = :ledgerId " +
            "ORDER BY CASE WHEN category_id IS NULL THEN 0 ELSE 1 END, year_month DESC, id ASC",
    )
    fun observeByLedger(ledgerId: Long): Flow<List<BudgetEntity>>

    @Query("SELECT * FROM budgets ORDER BY ledger_id ASC, year_month DESC, id ASC")
    suspend fun getAll(): List<BudgetEntity>

    @Query(
        "SELECT * FROM budgets WHERE ledger_id = :ledgerId " +
            "ORDER BY CASE WHEN category_id IS NULL THEN 0 ELSE 1 END, year_month DESC, id ASC",
    )
    suspend fun getByLedger(ledgerId: Long): List<BudgetEntity>

    @Query(
        "SELECT * FROM budgets WHERE ledger_id = :ledgerId AND period_type = :periodType " +
            "AND year_month = :yearMonth ORDER BY CASE WHEN category_id IS NULL THEN 0 ELSE 1 END, id ASC",
    )
    suspend fun getByLedgerAndPeriod(
        ledgerId: Long,
        periodType: String,
        yearMonth: Int,
    ): List<BudgetEntity>

    @Query(
        "SELECT * FROM budgets WHERE ledger_id = :ledgerId " +
            "AND COALESCE(category_id, -1) = COALESCE(:categoryId, -1) " +
            "AND period_type = :periodType AND year_month = :yearMonth LIMIT 1",
    )
    suspend fun findByScope(
        ledgerId: Long,
        categoryId: Long?,
        periodType: String,
        yearMonth: Int,
    ): BudgetEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: BudgetEntity): Long

    @Update
    suspend fun update(entity: BudgetEntity)

    @Query("DELETE FROM budgets WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM budgets")
    suspend fun clearAll()
}

@Dao
interface RecurringRuleDao {
    @Query("SELECT * FROM recurring_rules ORDER BY is_enabled DESC, next_due_epoch_day ASC, id ASC")
    fun observeAll(): Flow<List<RecurringRuleEntity>>

    @Query("SELECT * FROM recurring_rules ORDER BY is_enabled DESC, next_due_epoch_day ASC, id ASC")
    suspend fun getAll(): List<RecurringRuleEntity>

    @Query("SELECT * FROM recurring_rules WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): RecurringRuleEntity?

    @Query("SELECT * FROM recurring_rules WHERE uid = :uid LIMIT 1")
    suspend fun getByUid(uid: String): RecurringRuleEntity?

    @Query(
        "SELECT * FROM recurring_rules WHERE is_enabled = 1 AND next_due_epoch_day <= :upToEpochDay " +
            "ORDER BY next_due_epoch_day ASC, time_of_day_minutes ASC, id ASC",
    )
    suspend fun getDueRules(upToEpochDay: Long): List<RecurringRuleEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: RecurringRuleEntity): Long

    @Update
    suspend fun update(entity: RecurringRuleEntity)

    @Query(
        "UPDATE recurring_rules SET next_due_epoch_day = :nextDueEpochDay, " +
            "last_executed_epoch_day = :lastExecutedEpochDay WHERE id = :ruleId",
    )
    suspend fun advanceSchedule(ruleId: Long, nextDueEpochDay: Long, lastExecutedEpochDay: Long)

    @Query("DELETE FROM recurring_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM recurring_rules")
    suspend fun clearAll()
}

@Dao
interface ImportBatchDao {
    @Query("SELECT * FROM import_batches ORDER BY created_at_ms DESC, id DESC")
    fun observeAll(): Flow<List<ImportBatchEntity>>

    @Query("SELECT * FROM import_batches ORDER BY created_at_ms DESC, id DESC")
    suspend fun getAll(): List<ImportBatchEntity>

    @Query("SELECT * FROM import_batches WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): ImportBatchEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: ImportBatchEntity): Long

    @Update
    suspend fun update(entity: ImportBatchEntity)

    @Query("DELETE FROM import_batches WHERE id = :id")
    suspend fun deleteById(id: Long)
}

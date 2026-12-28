/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class RefundTotalRow(
    @ColumnInfo(name = "refund_of_id") val originalTxId: Long,
    @ColumnInfo(name = "total_refunded") val totalRefundedCents: Long,
)

@Dao
interface TransactionDao {
    @Query(
        "SELECT * FROM transactions WHERE ledger_id = :ledgerId " +
            "AND occurred_at_ms >= :startMs AND occurred_at_ms < :endExclusiveMs " +
            "ORDER BY occurred_at_ms DESC, id DESC",
    )
    fun observeByLedger(
        ledgerId: Long,
        startMs: Long,
        endExclusiveMs: Long,
    ): Flow<List<TransactionEntity>>

    @Query(
        "SELECT * FROM transactions WHERE account_id = :accountId OR to_account_id = :accountId " +
            "ORDER BY occurred_at_ms DESC, id DESC",
    )
    fun observeByAccount(accountId: Long): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions ORDER BY occurred_at_ms DESC, id DESC")
    suspend fun getAll(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE uid = :uid LIMIT 1")
    suspend fun getByUid(uid: String): TransactionEntity?

    @Query(
        "SELECT * FROM transactions WHERE ledger_id = :ledgerId " +
            "AND occurred_at_ms >= :startMs AND occurred_at_ms < :endExclusiveMs " +
            "ORDER BY occurred_at_ms DESC, id DESC",
    )
    suspend fun getByLedgerAndPeriod(
        ledgerId: Long,
        startMs: Long,
        endExclusiveMs: Long,
    ): List<TransactionEntity>

    @Query(
        "SELECT * FROM transactions WHERE occurred_at_ms >= :sinceMs " +
            "ORDER BY occurred_at_ms DESC, id DESC LIMIT :limit",
    )
    suspend fun getRecent(sinceMs: Long, limit: Int): List<TransactionEntity>

    @Query(
        "SELECT * FROM transactions WHERE import_batch_id = :batchId " +
            "ORDER BY CASE WHEN refund_of_id IS NOT NULL THEN 0 ELSE 1 END, id DESC",
    )
    suspend fun getByImportBatch(batchId: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE refund_of_id = :originalTxId ORDER BY occurred_at_ms ASC, id ASC")
    suspend fun getLinkedRefunds(originalTxId: Long): List<TransactionEntity>

    @Query("SELECT COALESCE(SUM(amount_cents), 0) FROM transactions WHERE refund_of_id = :originalTxId")
    suspend fun sumLinkedRefunds(originalTxId: Long): Long

    @Query(
        "SELECT refund_of_id, COALESCE(SUM(amount_cents), 0) AS total_refunded " +
            "FROM transactions WHERE refund_of_id IN (:originalTxIds) " +
            "GROUP BY refund_of_id",
    )
    suspend fun sumLinkedRefundsByOriginalIds(originalTxIds: List<Long>): List<RefundTotalRow>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM transactions " +
            "WHERE account_id = :accountId OR to_account_id = :accountId)",
    )
    suspend fun hasAnyForAccount(accountId: Long): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM transactions " +
            "WHERE recurring_rule_id = :ruleId AND recurring_due_day = :dueEpochDay)",
    )
    suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean

    @Query("SELECT * FROM transactions WHERE external_tx_id = :externalTxId ORDER BY id DESC")
    suspend fun findByExternalTxId(externalTxId: String): List<TransactionEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: TransactionEntity): Long

    @Update
    suspend fun update(entity: TransactionEntity)

    @Query(
        "UPDATE transactions SET merchant = :newMerchant, updated_at_ms = :updatedAtMs " +
            "WHERE id = :transactionId",
    )
    suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long)

    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM transactions WHERE refund_of_id IS NOT NULL")
    suspend fun deleteAllRefunds()

    @Query("UPDATE transactions SET refund_of_id = NULL WHERE refund_of_id IS NOT NULL")
    suspend fun detachRemainingRefundLinks()

    @Query("DELETE FROM transactions")
    suspend fun deleteAllRows()
}

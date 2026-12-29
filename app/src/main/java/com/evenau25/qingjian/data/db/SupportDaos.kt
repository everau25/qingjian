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
import kotlinx.coroutines.flow.Flow

@Dao
interface RecognitionTaskDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: RecognitionTaskEntity): Long

    @Query("SELECT * FROM recognition_tasks WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): RecognitionTaskEntity?

    @Query(
        "SELECT * FROM recognition_tasks WHERE status = 'QUEUED' " +
            "ORDER BY id ASC",
    )
    suspend fun getPendingQueued(): List<RecognitionTaskEntity>

    @Query(
        "SELECT * FROM recognition_tasks " +
            "WHERE status IN ('CAPTURING', 'QUEUED', 'RECOGNIZING', 'PENDING_OVERLAY') " +
            "ORDER BY id ASC",
    )
    suspend fun getNonTerminal(): List<RecognitionTaskEntity>

    @Query("SELECT * FROM recognition_tasks ORDER BY id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<RecognitionTaskEntity>>

    @Query("SELECT * FROM recognition_tasks ORDER BY id DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<RecognitionTaskEntity>

    @Query(
        "UPDATE recognition_tasks SET status = 'QUEUED', message = :message, " +
            "updated_at_ms = :updatedAtMs WHERE id = :taskId AND status = 'CAPTURING'",
    )
    suspend fun transitionCapturingToQueued(taskId: Long, message: String, updatedAtMs: Long): Int

    @Query(
        "UPDATE recognition_tasks SET status = :status, message = :message, " +
            "updated_at_ms = :updatedAtMs WHERE id = :taskId " +
            "AND status IN ('CAPTURING', 'QUEUED', 'RECOGNIZING', 'PENDING_OVERLAY')",
    )
    suspend fun updateActiveStatus(
        taskId: Long,
        status: String,
        message: String,
        updatedAtMs: Long,
    ): Int

    @Query(
        "UPDATE recognition_tasks SET status = :status, message = :message, " +
            "transaction_id = COALESCE(:transactionId, transaction_id), " +
            "diagnostic_json = COALESCE(:decisionJson, diagnostic_json), " +
            "updated_at_ms = :updatedAtMs WHERE id = :taskId " +
            "AND status IN ('CAPTURING', 'QUEUED', 'RECOGNIZING', 'PENDING_OVERLAY')",
    )
    suspend fun markTerminal(
        taskId: Long,
        status: String,
        message: String,
        transactionId: Long?,
        decisionJson: String?,
        updatedAtMs: Long,
    ): Int

    @Query(
        "DELETE FROM recognition_tasks " +
            "WHERE status NOT IN ('CAPTURING', 'QUEUED', 'RECOGNIZING', 'PENDING_OVERLAY') " +
            "AND updated_at_ms < :cutoffMs",
    )
    suspend fun purgeTerminalOlderThan(cutoffMs: Long): Int

    @Query(
        "DELETE FROM recognition_tasks " +
            "WHERE status NOT IN ('CAPTURING', 'QUEUED', 'RECOGNIZING', 'PENDING_OVERLAY') " +
            "AND id NOT IN (" +
            "SELECT id FROM recognition_tasks " +
            "WHERE status NOT IN ('CAPTURING', 'QUEUED', 'RECOGNIZING', 'PENDING_OVERLAY') " +
            "ORDER BY updated_at_ms DESC, id DESC LIMIT :maxRows" +
            ")",
    )
    suspend fun trimTerminalToLatest(maxRows: Int): Int

    @Query("DELETE FROM recognition_tasks")
    suspend fun clearAll()
}

@Dao
interface ChannelDefaultDao {
    @Query("SELECT * FROM account_channel_defaults ORDER BY channel ASC")
    fun observeAll(): Flow<List<AccountChannelDefaultEntity>>

    @Query("SELECT * FROM account_channel_defaults ORDER BY channel ASC")
    suspend fun getAll(): List<AccountChannelDefaultEntity>

    @Query("SELECT account_id FROM account_channel_defaults WHERE channel = :channel LIMIT 1")
    suspend fun getAccountId(channel: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AccountChannelDefaultEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: AccountChannelDefaultEntity): Long

    @Query("DELETE FROM account_channel_defaults WHERE channel = :channel")
    suspend fun deleteByChannel(channel: String)

    @Query("DELETE FROM account_channel_defaults")
    suspend fun clearAll()
}

@Dao
interface IdentityDao {
    @Query("SELECT * FROM transaction_identities WHERE transaction_id = :transactionId ORDER BY scope ASC")
    suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentityEntity>

    @Query("SELECT * FROM transaction_identities ORDER BY transaction_id ASC, scope ASC")
    suspend fun getAll(): List<TransactionIdentityEntity>

    @Query(
        "SELECT transaction_id FROM transaction_identities " +
            "WHERE scope = :scope AND value = :value ORDER BY transaction_id ASC LIMIT 1",
    )
    suspend fun findTransactionIdByIdentity(scope: String, value: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<TransactionIdentityEntity>)

    @Query("DELETE FROM transaction_identities WHERE transaction_id = :transactionId")
    suspend fun deleteByTransactionId(transactionId: Long)

    @Query("DELETE FROM transaction_identities")
    suspend fun clearAll()
}

@Dao
interface CaptureEventDao {
    @Query("SELECT EXISTS(SELECT 1 FROM capture_events WHERE event_key = :eventKey)")
    suspend fun exists(eventKey: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: CaptureEventEntity): Long

    @Query("DELETE FROM capture_events WHERE received_at_ms < :cutoffMs")
    suspend fun purgeOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM capture_events")
    suspend fun clearAll()
}

@Dao
interface DiagnosticEventDao {
    @Query("SELECT * FROM diagnostic_events ORDER BY at_ms DESC, id DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<DiagnosticEventEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: DiagnosticEventEntity): Long

    @Query(
        "DELETE FROM diagnostic_events WHERE id NOT IN " +
            "(SELECT id FROM diagnostic_events ORDER BY at_ms DESC, id DESC LIMIT :maxRows)",
    )
    suspend fun trimToLatest(maxRows: Int)
}

@Dao
interface MerchantRuleDao {
    @Query("SELECT * FROM merchant_rules ORDER BY is_auto_learned ASC, updated_at_ms DESC, id DESC")
    fun observeAll(): Flow<List<MerchantRuleEntity>>

    @Query("SELECT * FROM merchant_rules ORDER BY is_auto_learned ASC, updated_at_ms DESC, id DESC")
    suspend fun getAll(): List<MerchantRuleEntity>

    @Query("SELECT * FROM merchant_rules WHERE direction = :direction ORDER BY is_auto_learned ASC, updated_at_ms DESC, id DESC")
    suspend fun getByDirection(direction: String): List<MerchantRuleEntity>

    @Query(
        "SELECT * FROM merchant_rules WHERE direction = :direction AND match_mode = :matchMode " +
            "AND pattern_normalized = :patternNormalized LIMIT 1",
    )
    suspend fun findByKey(direction: String, matchMode: String, patternNormalized: String): MerchantRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MerchantRuleEntity): Long

    @Query("DELETE FROM merchant_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM merchant_rules")
    suspend fun clearAll()
}

@Dao
interface TrashedTransactionDao {
    @Query("SELECT * FROM trashed_transactions ORDER BY deleted_at_ms DESC, id DESC")
    fun observeAll(): Flow<List<TrashedTransactionEntity>>

    @Query("SELECT * FROM trashed_transactions ORDER BY deleted_at_ms DESC, id DESC")
    suspend fun getAll(): List<TrashedTransactionEntity>

    @Query("SELECT * FROM trashed_transactions WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): TrashedTransactionEntity?

    @Query("SELECT * FROM trashed_transactions WHERE uid = :uid ORDER BY deleted_at_ms DESC, id DESC LIMIT 1")
    suspend fun findLatestByUid(uid: String): TrashedTransactionEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: TrashedTransactionEntity): Long

    @Query("DELETE FROM trashed_transactions WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM trashed_transactions WHERE deleted_at_ms < :cutoffMs")
    suspend fun purgeOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM trashed_transactions")
    suspend fun clearAll(): Int
}

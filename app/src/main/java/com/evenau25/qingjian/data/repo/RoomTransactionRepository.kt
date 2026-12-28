/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.room.withTransaction
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.TransactionDao
import com.evenau25.qingjian.data.db.toDomain
import com.evenau25.qingjian.data.db.toEntity
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomTransactionRepository(
    private val database: QingJianDatabase,
    private val dao: TransactionDao = database.transactionDao(),
) : TransactionRepositoryPort {
    override fun observeByLedger(
        ledgerId: Long,
        startMs: Long,
        endExclusiveMs: Long,
    ): Flow<List<Transaction>> = dao.observeByLedger(ledgerId, startMs, endExclusiveMs)
        .map { rows -> rows.map { it.toDomain() } }

    override fun observeByAccount(accountId: Long): Flow<List<Transaction>> =
        dao.observeByAccount(accountId).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAll(): List<Transaction> = dao.getAll().map { it.toDomain() }

    override suspend fun getById(id: Long): Transaction? = dao.getById(id)?.toDomain()

    override suspend fun getByUid(uid: String): Transaction? = dao.getByUid(uid)?.toDomain()

    override suspend fun getByLedgerAndPeriod(
        ledgerId: Long,
        startMs: Long,
        endExclusiveMs: Long,
    ): List<Transaction> = dao.getByLedgerAndPeriod(ledgerId, startMs, endExclusiveMs)
        .map { it.toDomain() }

    override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> =
        dao.getRecent(sinceMs, limit.coerceAtLeast(0)).map { it.toDomain() }

    override suspend fun getByImportBatch(batchId: Long): List<Transaction> =
        dao.getByImportBatch(batchId).map { it.toDomain() }

    override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> =
        dao.getLinkedRefunds(originalTxId).map { it.toDomain() }

    override suspend fun sumLinkedRefunds(originalTxId: Long): Long =
        dao.sumLinkedRefunds(originalTxId)

    override suspend fun sumLinkedRefundsByOriginalIds(originalTxIds: Collection<Long>): Map<Long, Long> {
        if (originalTxIds.isEmpty()) return emptyMap()
        val distinctIds = originalTxIds.distinct()
        val result = LinkedHashMap<Long, Long>(distinctIds.size)
        for (chunk in distinctIds.chunked(500)) {
            for (row in dao.sumLinkedRefundsByOriginalIds(chunk)) {
                if (row.totalRefundedCents > 0L) {
                    result[row.originalTxId] = row.totalRefundedCents
                }
            }
        }
        return result
    }

    override suspend fun hasAnyForAccount(accountId: Long): Boolean =
        dao.hasAnyForAccount(accountId)

    override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean =
        dao.existsRecurringOccurrence(ruleId, dueEpochDay)

    override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> =
        dao.findByExternalTxId(externalTxId).map { it.toDomain() }

    override suspend fun insert(transaction: Transaction): Long = dao.insert(transaction.toEntity())

    override suspend fun update(transaction: Transaction) = dao.update(transaction.toEntity())

    override suspend fun updateMerchant(
        transactionId: Long,
        newMerchant: String,
        updatedAtMs: Long,
    ) {
        dao.updateMerchant(transactionId, newMerchant, updatedAtMs)
    }

    override suspend fun deleteById(id: Long) = dao.deleteById(id)

    /** Removes child refunds before parent expenses so `refund_of_id ON DELETE RESTRICT` succeeds. */
    override suspend fun clearAll() {
        database.withTransaction {
            dao.deleteAllRefunds()
            dao.detachRemainingRefundLinks()
            dao.deleteAllRows()
        }
    }
}

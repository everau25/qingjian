/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.port

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionTemplate
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Injectable time abstraction so domain logic and PBTs never depend on wall-clock flakiness. */
interface ClockPort {
    fun nowMillis(): Long
    fun today(zoneId: ZoneId = zoneId()): LocalDate
    fun zoneId(): ZoneId
    fun elapsedRealtimeMs(): Long
}

/** Default JVM wall-clock implementation of [ClockPort]. */
object SystemClockPort : ClockPort {
    override fun nowMillis(): Long = System.currentTimeMillis()
    override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowMillis()).atZone(zoneId).toLocalDate()
    override fun zoneId(): ZoneId = ZoneId.systemDefault()
    override fun elapsedRealtimeMs(): Long = System.nanoTime() / 1_000_000L
}

/** Atomic transaction boundary (backed by Room `withTransaction` in `:app` and in-memory snapshot/lock in PBT). */
interface TransactionRunner {
    suspend fun <T> inTransaction(block: suspend () -> T): T
}

interface LedgerRepositoryPort {
    fun observeAll(): Flow<List<Ledger>>
    suspend fun getAll(): List<Ledger>
    suspend fun getById(id: Long): Ledger?
    suspend fun getByUid(uid: String): Ledger?
    suspend fun getDefault(): Ledger?
    suspend fun upsert(ledger: Ledger): Long
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface AccountRepositoryPort {
    fun observeAll(includeArchived: Boolean = false): Flow<List<Account>>
    suspend fun getAll(includeArchived: Boolean = true): List<Account>
    suspend fun getById(id: Long): Account?
    suspend fun getByUid(uid: String): Account?
    suspend fun getByNormalizedName(nameNormalized: String): Account?
    suspend fun upsert(account: Account): Long
    suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long)
    suspend fun updateOpeningAndBalance(
        accountId: Long,
        newInitialBalanceCents: Long,
        newBalanceCents: Long,
        updatedAtMs: Long,
    )
    suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long)
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface CategoryRepositoryPort {
    fun observeAll(includeArchived: Boolean = false): Flow<List<Category>>
    suspend fun getAll(includeArchived: Boolean = true): List<Category>
    suspend fun getById(id: Long): Category?
    suspend fun getByUid(uid: String): Category?
    suspend fun findByDirectionAndName(direction: Direction, name: String): Category?
    suspend fun getFallbackCategory(direction: Direction): Category?
    suspend fun upsert(category: Category): Long
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface TransactionRepositoryPort {
    fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>>
    fun observeByAccount(accountId: Long): Flow<List<Transaction>>
    suspend fun getAll(): List<Transaction>
    suspend fun getById(id: Long): Transaction?
    suspend fun getByUid(uid: String): Transaction?
    suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction>
    suspend fun getRecent(sinceMs: Long, limit: Int = 200): List<Transaction>
    suspend fun getByImportBatch(batchId: Long): List<Transaction>
    suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction>
    suspend fun sumLinkedRefunds(originalTxId: Long): Long
    suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean
    suspend fun findByExternalTxId(externalTxId: String): List<Transaction>
    suspend fun insert(transaction: Transaction): Long
    suspend fun update(transaction: Transaction)
    suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long)
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface TemplateRepositoryPort {
    fun observeByLedger(ledgerId: Long): Flow<List<TransactionTemplate>>
    suspend fun getAll(): List<TransactionTemplate>
    suspend fun getById(id: Long): TransactionTemplate?
    suspend fun upsert(template: TransactionTemplate): Long
    suspend fun incrementUsage(id: Long)
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface BudgetRepositoryPort {
    fun observeByLedger(ledgerId: Long): Flow<List<Budget>>
    suspend fun getAll(): List<Budget>
    suspend fun getByLedger(ledgerId: Long): List<Budget>
    suspend fun getByLedgerAndPeriod(ledgerId: Long, periodType: BudgetPeriodType, yearMonth: Int): List<Budget>
    suspend fun upsert(budget: Budget): Long
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface RecurringRepositoryPort {
    fun observeAll(): Flow<List<RecurringRule>>
    suspend fun getAll(): List<RecurringRule>
    suspend fun getById(id: Long): RecurringRule?
    suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule>
    suspend fun upsert(rule: RecurringRule): Long
    suspend fun advanceSchedule(ruleId: Long, nextDueEpochDay: Long, lastExecutedEpochDay: Long)
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface ImportBatchRepositoryPort {
    fun observeAll(): Flow<List<ImportBatch>>
    suspend fun getAll(): List<ImportBatch>
    suspend fun getById(id: Long): ImportBatch?
    suspend fun insert(batch: ImportBatch): Long
    suspend fun update(batch: ImportBatch)
    suspend fun deleteById(id: Long)
}

interface ChannelDefaultRepositoryPort {
    fun observeAll(): Flow<List<ChannelDefaultAccount>>
    suspend fun getAll(): List<ChannelDefaultAccount>
    suspend fun getAccountId(channel: String): Long?
    suspend fun setChannelDefault(channel: String, accountId: Long)
    suspend fun removeChannelDefault(channel: String)
    suspend fun clearAll()
}

interface IdentityRepositoryPort {
    suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentity>
    suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>>
    suspend fun findTransactionIdByIdentity(scope: String, value: String): Long?
    suspend fun upsertAll(transactionId: Long, identities: List<TransactionIdentity>)
    suspend fun deleteByTransactionId(transactionId: Long)
    suspend fun clearAll()
}

interface CaptureEventRepositoryPort {
    suspend fun exists(eventKey: String): Boolean
    suspend fun remember(eventKey: String, receivedAtMs: Long)
    suspend fun purgeOlderThan(cutoffMs: Long): Int
    suspend fun clearAll()
}

interface DiagnosticRepositoryPort {
    fun observeRecent(limit: Int = 300): Flow<List<DiagnosticEvent>>
    suspend fun append(event: DiagnosticEvent)
    suspend fun getRecent(limit: Int = 300): List<DiagnosticEvent>
    suspend fun clearAll()
}

interface AppLockRepositoryPort {
    suspend fun isLockEnabled(): Boolean
    suspend fun getFailedAttempts(): Int
    suspend fun getLockoutUntilMs(): Long
    suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long)
    suspend fun resetFailures()
    suspend fun verifyPin(pin: String): Boolean
}

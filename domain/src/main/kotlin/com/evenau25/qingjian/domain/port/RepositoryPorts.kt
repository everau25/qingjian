/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.port

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TrashedTransaction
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
    suspend fun sumLinkedRefundsByOriginalIds(originalTxIds: Collection<Long>): Map<Long, Long> {
        if (originalTxIds.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Long, Long>(originalTxIds.size)
        for (id in originalTxIds) {
            val sum = sumLinkedRefunds(id)
            if (sum > 0L) result[id] = sum
        }
        return result
    }
    suspend fun hasAnyForAccount(accountId: Long): Boolean
    suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean
    suspend fun findByExternalTxId(externalTxId: String): List<Transaction>
    suspend fun insert(transaction: Transaction): Long
    suspend fun update(transaction: Transaction)
    suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long)
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface BudgetRepositoryPort {
    fun observeByLedger(ledgerId: Long): Flow<List<Budget>>
    suspend fun getAll(): List<Budget>
    suspend fun getByLedger(ledgerId: Long): List<Budget>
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
    suspend fun getById(id: Long): ImportBatch?
    suspend fun insert(batch: ImportBatch): Long
    suspend fun update(batch: ImportBatch)
    suspend fun deleteById(id: Long)
    suspend fun clearAll()
}

interface ChannelDefaultRepositoryPort {
    fun observeAll(): Flow<List<ChannelDefaultAccount>>
    suspend fun getAll(): List<ChannelDefaultAccount>
    suspend fun getAccountId(channel: String): Long?
    suspend fun setChannelDefault(channel: String, accountId: Long)
    suspend fun clearChannelDefault(channel: String)
    suspend fun clearAll()
}

interface MerchantRuleRepositoryPort {
    fun observeAll(): Flow<List<MerchantRule>>
    suspend fun getAll(): List<MerchantRule>
    suspend fun getByDirection(direction: Direction): List<MerchantRule>
    suspend fun findByKey(direction: Direction, matchMode: MerchantMatchMode, patternNormalized: String): MerchantRule?
    suspend fun upsert(rule: MerchantRule): Long
    suspend fun deleteById(id: Long)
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
    suspend fun append(event: DiagnosticEvent)
    suspend fun getRecent(limit: Int = 300): List<DiagnosticEvent>
}

interface TrashedTransactionRepositoryPort {
    fun observeAll(): Flow<List<TrashedTransaction>>
    suspend fun getAll(): List<TrashedTransaction>
    suspend fun getById(id: Long): TrashedTransaction?
    suspend fun findLatestByUid(uid: String): TrashedTransaction?
    suspend fun insert(item: TrashedTransaction): Long
    suspend fun deleteById(id: Long)
    suspend fun purgeOlderThan(cutoffMs: Long): Int
    suspend fun clearAll(): Int
}

/** Atomic read snapshot of persisted AppLock configuration and lockout counters. */
data class AppLockStorageSnapshot(
    val isEnabled: Boolean,
    val hasPin: Boolean,
    val failedAttempts: Int,
    val lockoutUntilMs: Long,
    val lockoutUntilElapsedMs: Long,
)

interface AppLockRepositoryPort {
    suspend fun isLockEnabled(): Boolean
    suspend fun hasPin(): Boolean = true
    suspend fun setLockEnabled(enabled: Boolean) {}
    suspend fun getFailedAttempts(): Int
    suspend fun getLockoutUntilMs(): Long
    suspend fun getLockoutUntilElapsedMs(): Long = 0L
    suspend fun readSnapshot(): AppLockStorageSnapshot {
        val enabled = isLockEnabled()
        val pinPresent = hasPin()
        return if (!enabled) {
            AppLockStorageSnapshot(
                isEnabled = false,
                hasPin = pinPresent,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                lockoutUntilElapsedMs = 0L,
            )
        } else {
            AppLockStorageSnapshot(
                isEnabled = true,
                hasPin = pinPresent,
                failedAttempts = getFailedAttempts(),
                lockoutUntilMs = getLockoutUntilMs(),
                lockoutUntilElapsedMs = getLockoutUntilElapsedMs(),
            )
        }
    }
    suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long)
    suspend fun saveFailureState(
        failedAttempts: Int,
        lockoutUntilMs: Long,
        lockoutUntilElapsedMs: Long,
    ) {
        saveFailureState(failedAttempts, lockoutUntilMs)
    }
    suspend fun resetFailures()
    suspend fun verifyPin(pin: String): Boolean

    /**
     * Atomically resets backing AppLock storage ONLY when genuine storage corruption is confirmed
     * during the reset operation. Returns `true` iff genuinely corrupted storage was reset;
     * returns `false` without modifying healthy storage. Throws `IOException` / `AppLockStorageException`
     * on transient I/O errors.
     */
    suspend fun resetCorruptedStorage(): Boolean = false
}

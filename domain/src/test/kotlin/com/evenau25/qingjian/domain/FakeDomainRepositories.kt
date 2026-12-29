/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.DomainConstraintException
import com.evenau25.qingjian.domain.model.ImportBatch
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.MerchantRule
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TrashedTransaction
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.DiagnosticRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.ImportBatchRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.port.TrashedTransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.BackupRestoreUseCase
import com.evenau25.qingjian.domain.usecase.CapturePipelineUseCase
import com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.domain.usecase.ImportBillsUseCase
import com.evenau25.qingjian.domain.usecase.LedgerManagementUseCase
import com.evenau25.qingjian.domain.usecase.ReconcileAccountUseCase
import com.evenau25.qingjian.domain.usecase.RunRecurringUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Controllable virtual clock for deterministic pure-JVM property-based tests. */
class TestClockPort(
    initialEpochMs: Long = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli(),
    private var zone: ZoneId = ZoneId.of("Asia/Shanghai"),
    initialElapsedMs: Long = 10_000L,
) : ClockPort {
    private var epochMs: Long = initialEpochMs
    private var elapsedMs: Long = initialElapsedMs

    override fun nowMillis(): Long = epochMs

    override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()

    override fun zoneId(): ZoneId = zone

    override fun elapsedRealtimeMs(): Long = elapsedMs

    fun setNow(newEpochMs: Long) {
        epochMs = newEpochMs
    }

    fun setElapsed(newElapsedMs: Long) {
        elapsedMs = newElapsedMs
    }

    fun setZone(newZone: ZoneId) {
        zone = newZone
    }

    fun advanceMillis(deltaMs: Long) {
        epochMs += deltaMs
        elapsedMs += deltaMs
    }

    fun advanceElapsed(deltaMs: Long) {
        elapsedMs += deltaMs
    }
}

/** Injected synthetic persistence fault simulating mid-transaction I/O or disk-full failures. */
class SimulatedDbFailureException(message: String = "Simulated mid-transaction DB failure") : RuntimeException(message)

/** Coroutine-local marker allowing re-entrant [TransactionRunner.inTransaction] calls on the owning coroutine. */
private class ActiveTxToken(val store: FakeDomainDatabase) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveTxToken>
}

/** Immutable deep snapshot of all in-memory domain tables for atomic rollback & exact-equality assertions. */
data class FakeDatabaseSnapshot(
    val nextId: Long,
    val ledgers: Map<Long, Ledger>,
    val accounts: Map<Long, Account>,
    val categories: Map<Long, Category>,
    val transactions: Map<Long, Transaction>,
    val budgets: Map<Long, Budget>,
    val recurringRules: Map<Long, RecurringRule>,
    val importBatches: Map<Long, ImportBatch>,
    val channelDefaults: Map<String, Long>,
    val identities: Map<Long, List<TransactionIdentity>>,
    val captureEvents: Map<String, Long>,
    val diagnostics: List<DiagnosticEvent>,
    val recognitionTasks: Map<Long, RecognitionTask>,
    val merchantRules: Map<Long, MerchantRule> = emptyMap(),
    val trashedTransactions: Map<Long, TrashedTransaction> = emptyMap(),
)

/**
 * Shared transactional in-memory database backing every `:domain` port with:
 * - Coroutine-safe [Mutex] serialization + re-entrant nested [inTransaction] support.
 * - Full atomic snapshot/restore rollback on ANY thrown exception inside [inTransaction].
 * - Countdown fault injection (`failOnWriteStep`) targeting exact post-mutation writes.
 * - Room-equivalent unique constraints: `transactions.uid`, `(recurringRuleId, recurringDueDay)`,
 *   `accounts.uid`, `accounts.nameNormalized`, `ledgers.uid`, `categories.uid`.
 * - Live [MutableStateFlow] version tracking so `observe*` flows emit on every mutation/rollback.
 * - Optional insert-order tracing for verifying config-first backup restore.
 */
class FakeDomainDatabase {
    private val txMutex = Mutex()
    private val revision = MutableStateFlow(0L)

    internal var nextId: Long = 1L
    internal val ledgers = LinkedHashMap<Long, Ledger>()
    internal val accounts = LinkedHashMap<Long, Account>()
    internal val categories = LinkedHashMap<Long, Category>()
    internal val transactions = LinkedHashMap<Long, Transaction>()
    internal val budgets = LinkedHashMap<Long, Budget>()
    internal val recurringRules = LinkedHashMap<Long, RecurringRule>()
    internal val importBatches = LinkedHashMap<Long, ImportBatch>()
    internal val channelDefaults = LinkedHashMap<String, Long>()
    internal val identities = LinkedHashMap<Long, List<TransactionIdentity>>()
    internal val captureEvents = LinkedHashMap<String, Long>()
    internal val diagnostics = ArrayDeque<DiagnosticEvent>()
    internal val recognitionTasks = LinkedHashMap<Long, RecognitionTask>()
    internal val recognitionImages = LinkedHashMap<Long, ByteArray>()
    internal val merchantRules = LinkedHashMap<Long, MerchantRule>()
    internal val trashedTransactions = LinkedHashMap<Long, TrashedTransaction>()

    /** If non-null, decrements on each write operation and throws [SimulatedDbFailureException] on reaching 0. */
    var failAfterWrites: Int? = null

    /** Optional hook invoked right before executing a write (e.g. `yield()` to stress concurrency). */
    var onBeforeWrite: (suspend (table: String, op: String) -> Unit)? = null

    /** Recorded write order `(table)` for verifying config-first backup restore sequencing. */
    val writeLog = mutableListOf<String>()
    var recordWriteLog: Boolean = false

    val txRunner: TransactionRunner = object : TransactionRunner {
        override suspend fun <T> inTransaction(block: suspend () -> T): T {
            if (coroutineContext[ActiveTxToken]?.store === this@FakeDomainDatabase) {
                return block()
            }
            return txMutex.withLock {
                val backup = snapshot()
                val backupImages = recognitionImages.mapValues { it.value.copyOf() }
                try {
                    kotlinx.coroutines.withContext(ActiveTxToken(this@FakeDomainDatabase)) {
                        block()
                    }
                } catch (t: Throwable) {
                    restore(backup)
                    recognitionImages.clear()
                    recognitionImages.putAll(backupImages)
                    throw t
                }
            }
        }
    }

    val ledgerRepo: FakeLedgerRepository = FakeLedgerRepository(this)
    val accountRepo: FakeAccountRepository = FakeAccountRepository(this)
    val categoryRepo: FakeCategoryRepository = FakeCategoryRepository(this)
    val txRepo: FakeTransactionRepository = FakeTransactionRepository(this)
    val budgetRepo: FakeBudgetRepository = FakeBudgetRepository(this)
    val recurringRepo: FakeRecurringRepository = FakeRecurringRepository(this)
    val importBatchRepo: FakeImportBatchRepository = FakeImportBatchRepository(this)
    val channelDefaultRepo: FakeChannelDefaultRepository = FakeChannelDefaultRepository(this)
    val identityRepo: FakeIdentityRepository = FakeIdentityRepository(this)
    val captureEventRepo: FakeCaptureEventRepository = FakeCaptureEventRepository(this)
    val diagnosticRepo: FakeDiagnosticRepository = FakeDiagnosticRepository(this)
    val recognitionTaskRepo: FakeRecognitionTaskRepository = FakeRecognitionTaskRepository(this)
    val merchantRuleRepo: FakeMerchantRuleRepository = FakeMerchantRuleRepository(this)
    val trashRepo: FakeTrashedTransactionRepository = FakeTrashedTransactionRepository(this)

    fun snapshot(): FakeDatabaseSnapshot = FakeDatabaseSnapshot(
        nextId = nextId,
        ledgers = LinkedHashMap(ledgers),
        accounts = LinkedHashMap(accounts),
        categories = LinkedHashMap(categories),
        transactions = LinkedHashMap(transactions),
        budgets = LinkedHashMap(budgets),
        recurringRules = LinkedHashMap(recurringRules),
        importBatches = LinkedHashMap(importBatches),
        channelDefaults = LinkedHashMap(channelDefaults),
        identities = identities.mapValues { it.value.toList() },
        captureEvents = LinkedHashMap(captureEvents),
        diagnostics = diagnostics.toList(),
        recognitionTasks = LinkedHashMap(recognitionTasks),
        merchantRules = LinkedHashMap(merchantRules),
        trashedTransactions = LinkedHashMap(trashedTransactions),
    )

    fun restore(snap: FakeDatabaseSnapshot) {
        nextId = snap.nextId
        ledgers.clear(); ledgers.putAll(snap.ledgers)
        accounts.clear(); accounts.putAll(snap.accounts)
        categories.clear(); categories.putAll(snap.categories)
        transactions.clear(); transactions.putAll(snap.transactions)
        budgets.clear(); budgets.putAll(snap.budgets)
        recurringRules.clear(); recurringRules.putAll(snap.recurringRules)
        importBatches.clear(); importBatches.putAll(snap.importBatches)
        channelDefaults.clear(); channelDefaults.putAll(snap.channelDefaults)
        identities.clear(); identities.putAll(snap.identities.mapValues { it.value.toList() })
        captureEvents.clear(); captureEvents.putAll(snap.captureEvents)
        diagnostics.clear(); diagnostics.addAll(snap.diagnostics)
        recognitionTasks.clear(); recognitionTasks.putAll(snap.recognitionTasks)
        merchantRules.clear(); merchantRules.putAll(snap.merchantRules)
        trashedTransactions.clear(); trashedTransactions.putAll(snap.trashedTransactions)
        bump()
    }

    internal suspend fun beforeWrite(table: String, op: String) {
        onBeforeWrite?.invoke(table, op)
        val remaining = failAfterWrites
        if (remaining != null) {
            if (remaining <= 0) {
                failAfterWrites = null
                throw SimulatedDbFailureException("Injected fault on $table.$op")
            }
            failAfterWrites = remaining - 1
        }
        if (recordWriteLog && (op == "insert" || op == "upsert" || op == "set")) {
            writeLog += table
        }
    }

    internal fun allocId(requested: Long): Long {
        if (requested > 0L) {
            if (requested >= nextId) nextId = requested + 1L
            return requested
        }
        return nextId++
    }

    internal fun bump() {
        revision.value += 1L
    }

    internal fun <T> observe(read: () -> T): Flow<T> = revision.map { read() }

    /** Builds a fully wired set of `:domain` use cases backed by this fake database and [clock]. */
    fun useCases(clock: ClockPort = TestClockPort()): DomainTestFixture {
        val commit = CommitTransactionUseCase(txRunner, ledgerRepo, accountRepo, txRepo, identityRepo, clock, categoryRepo)
        val reconcile = ReconcileAccountUseCase(txRunner, accountRepo, ledgerRepo, categoryRepo, commit, clock)
        val stats = ComputeStatsUseCase(txRepo, categoryRepo, budgetRepo, clock)
        val recurring = RunRecurringUseCase(txRunner, recurringRepo, txRepo, commit, clock, accountRepo)
        val importer = ImportBillsUseCase(
            txRunner = txRunner,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            txRepo = txRepo,
            identityRepo = identityRepo,
            importBatchRepo = importBatchRepo,
            commitTransaction = commit,
            clock = clock,
        )
        val backup = BackupRestoreUseCase(
            txRunner = txRunner,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            channelDefaultRepo = channelDefaultRepo,
            budgetRepo = budgetRepo,
            recurringRepo = recurringRepo,
            txRepo = txRepo,
            identityRepo = identityRepo,
            clock = clock,
            merchantRuleRepo = merchantRuleRepo,
            importBatchRepo = importBatchRepo,
            captureEventRepo = captureEventRepo,
            clearRecognitionTasks = { recognitionTaskRepo.clearAll() },
            clearTrashedTransactions = { trashRepo.clearAll() },
        )
        val capture = CapturePipelineUseCase(
            txRunner = txRunner,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            channelDefaultRepo = channelDefaultRepo,
            txRepo = txRepo,
            identityRepo = identityRepo,
            captureEventRepo = captureEventRepo,
            commitTransaction = commit,
            clock = clock,
            merchantRuleRepo = merchantRuleRepo,
            trashRepo = trashRepo,
        )
        val manage = LedgerManagementUseCase(
            txRunner = txRunner,
            ledgerRepo = ledgerRepo,
            accountRepo = accountRepo,
            categoryRepo = categoryRepo,
            channelDefaultRepo = channelDefaultRepo,
            txRepo = txRepo,
            budgetRepo = budgetRepo,
            recurringRepo = recurringRepo,
            merchantRuleRepo = merchantRuleRepo,
            commitTransaction = commit,
            capturePipeline = capture,
            clock = clock,
            identityRepo = identityRepo,
            importBatchRepo = importBatchRepo,
            trashRepo = trashRepo,
        )
        return DomainTestFixture(this, clock, commit, reconcile, stats, recurring, importer, backup, capture, manage)
    }

    /** Seeds a default ledger and fallback expense/income categories for concise test setup. */
    suspend fun seedBasicLedgerAndCategories(): SeededBasics {
        val ledgerId = ledgerRepo.upsert(Ledger(uid = "ledger_default", name = "日常账本", isDefault = true))
        val expCatId = categoryRepo.upsert(Category(uid = "cat_exp_other", name = "其他", direction = Direction.EXPENSE, isSystem = true))
        val foodCatId = categoryRepo.upsert(Category(uid = "cat_exp_food", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true))
        val incCatId = categoryRepo.upsert(Category(uid = "cat_inc_other", name = "其他", direction = Direction.INCOME, isSystem = true))
        return SeededBasics(ledgerId, expCatId, foodCatId, incCatId)
    }

    /** Seeds an account with [initialBalanceCents] (setting `balanceCents == initialBalanceCents`). */
    suspend fun seedAccount(
        uid: String,
        name: String,
        type: AccountType = AccountType.ASSET,
        initialBalanceCents: Long = 0L,
        iconKey: String = "wallet",
        includeInNetWorth: Boolean = true,
    ): Account {
        val account = Account(
            uid = uid,
            name = name,
            nameNormalized = normalizeAccountName(name),
            accountType = type,
            iconKey = iconKey,
            initialBalanceCents = initialBalanceCents,
            balanceCents = initialBalanceCents,
            includeInNetWorth = includeInNetWorth,
        )
        val id = accountRepo.upsert(account)
        return accountRepo.getById(id)!!
    }
}

data class SeededBasics(
    val ledgerId: Long,
    val fallbackExpenseCategoryId: Long,
    val foodCategoryId: Long,
    val fallbackIncomeCategoryId: Long,
)

data class DomainTestFixture(
    val db: FakeDomainDatabase,
    val clock: ClockPort,
    val commit: CommitTransactionUseCase,
    val reconcile: ReconcileAccountUseCase,
    val stats: ComputeStatsUseCase,
    val recurring: RunRecurringUseCase,
    val importer: ImportBillsUseCase,
    val backup: BackupRestoreUseCase,
    val capture: CapturePipelineUseCase,
    val manage: LedgerManagementUseCase,
)

class FakeLedgerRepository(private val db: FakeDomainDatabase) : LedgerRepositoryPort {
    override fun observeAll(): Flow<List<Ledger>> = db.observe { db.ledgers.values.sortedBy { it.sortOrder } }
    override suspend fun getAll(): List<Ledger> = db.ledgers.values.sortedBy { it.sortOrder }
    override suspend fun getById(id: Long): Ledger? = db.ledgers[id]
    override suspend fun getByUid(uid: String): Ledger? = db.ledgers.values.firstOrNull { it.uid == uid }
    override suspend fun getDefault(): Ledger? = db.ledgers.values.firstOrNull { it.isDefault }
    override suspend fun upsert(ledger: Ledger): Long {
        db.beforeWrite("ledgers", "upsert")
        val existingByUid = db.ledgers.values.firstOrNull { it.uid == ledger.uid && it.id != ledger.id }
        if (existingByUid != null) throw IllegalStateException("UNIQUE constraint failed: ledgers.uid=${ledger.uid}")
        val id = db.allocId(ledger.id)
        db.ledgers[id] = ledger.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("ledgers", "delete")
        if (db.transactions.values.any { it.ledgerId == id } ||
            db.recurringRules.values.any { it.ledgerId == id }
        ) {
            throw DomainConstraintException("FOREIGN KEY constraint failed: ledgers.id=$id")
        }
        db.budgets.entries.removeIf { it.value.ledgerId == id }
        db.ledgers.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("ledgers", "clear")
        db.ledgers.clear()
        db.bump()
    }
}

class FakeAccountRepository(private val db: FakeDomainDatabase) : AccountRepositoryPort {
    override fun observeAll(includeArchived: Boolean): Flow<List<Account>> = db.observe {
        db.accounts.values.filter { includeArchived || !it.isArchived }.sortedBy { it.sortOrder }
    }
    override suspend fun getAll(includeArchived: Boolean): List<Account> =
        db.accounts.values.filter { includeArchived || !it.isArchived }.sortedBy { it.sortOrder }
    override suspend fun getById(id: Long): Account? = db.accounts[id]
    override suspend fun getByUid(uid: String): Account? = db.accounts.values.firstOrNull { it.uid == uid }
    override suspend fun getByNormalizedName(nameNormalized: String): Account? =
        db.accounts.values.firstOrNull { it.nameNormalized == nameNormalized }
    override suspend fun upsert(account: Account): Long {
        db.beforeWrite("accounts", "upsert")
        if (db.accounts.values.any { it.uid == account.uid && it.id != account.id }) {
            throw IllegalStateException("UNIQUE constraint failed: accounts.uid=${account.uid}")
        }
        if (db.accounts.values.any { it.nameNormalized == account.nameNormalized && it.id != account.id }) {
            throw IllegalStateException("UNIQUE constraint failed: accounts.nameNormalized=${account.nameNormalized}")
        }
        val id = db.allocId(account.id)
        db.accounts[id] = account.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long) {
        db.beforeWrite("accounts", "applyBalanceDelta")
        val cur = db.accounts[accountId] ?: throw IllegalStateException("Account not found: $accountId")
        db.accounts[accountId] = cur.copy(
            balanceCents = Math.addExact(cur.balanceCents, deltaCents),
            updatedAtMs = updatedAtMs,
        )
        db.bump()
    }
    override suspend fun updateOpeningAndBalance(
        accountId: Long,
        newInitialBalanceCents: Long,
        newBalanceCents: Long,
        updatedAtMs: Long,
    ) {
        db.beforeWrite("accounts", "updateOpeningAndBalance")
        val cur = db.accounts[accountId] ?: throw IllegalStateException("Account not found: $accountId")
        db.accounts[accountId] = cur.copy(
            initialBalanceCents = newInitialBalanceCents,
            balanceCents = newBalanceCents,
            updatedAtMs = updatedAtMs,
        )
        db.bump()
    }
    override suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long) {
        db.beforeWrite("accounts", "rename")
        val cur = db.accounts[accountId] ?: throw IllegalStateException("Account not found: $accountId")
        if (db.accounts.values.any { it.nameNormalized == newNameNormalized && it.id != accountId }) {
            throw IllegalStateException("UNIQUE constraint failed: accounts.nameNormalized=$newNameNormalized")
        }
        db.accounts[accountId] = cur.copy(
            name = newName,
            nameNormalized = newNameNormalized,
            updatedAtMs = updatedAtMs,
        )
        db.bump()
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("accounts", "delete")
        if (db.transactions.values.any { it.accountId == id || it.toAccountId == id } ||
            db.recurringRules.values.any { it.accountId == id || it.toAccountId == id }
        ) {
            throw DomainConstraintException("FOREIGN KEY constraint failed: accounts.id=$id")
        }
        db.channelDefaults.entries.removeIf { it.value == id }
        db.merchantRules.replaceAll { _, rule ->
            if (rule.accountId == id) rule.copy(accountId = null) else rule
        }
        db.accounts.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("accounts", "clear")
        db.accounts.clear()
        db.bump()
    }
}

class FakeCategoryRepository(private val db: FakeDomainDatabase) : CategoryRepositoryPort {
    override fun observeAll(includeArchived: Boolean): Flow<List<Category>> = db.observe {
        db.categories.values.filter { includeArchived || !it.isArchived }.sortedBy { it.sortOrder }
    }
    override suspend fun getAll(includeArchived: Boolean): List<Category> =
        db.categories.values.filter { includeArchived || !it.isArchived }.sortedBy { it.sortOrder }
    override suspend fun getById(id: Long): Category? = db.categories[id]
    override suspend fun getByUid(uid: String): Category? = db.categories.values.firstOrNull { it.uid == uid }
    override suspend fun findByDirectionAndName(direction: Direction, name: String): Category? =
        db.categories.values.firstOrNull { it.direction == direction && it.name == name }
    override suspend fun getFallbackCategory(direction: Direction): Category? =
        db.categories.values.firstOrNull { it.direction == direction && it.name == "其他" }
            ?: db.categories.values.firstOrNull { it.direction == direction && it.isSystem }
    override suspend fun upsert(category: Category): Long {
        db.beforeWrite("categories", "upsert")
        if (db.categories.values.any { it.uid == category.uid && it.id != category.id }) {
            throw IllegalStateException("UNIQUE constraint failed: categories.uid=${category.uid}")
        }
        val id = db.allocId(category.id)
        db.categories[id] = category.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("categories", "delete")
        if (db.categories.values.any { it.parentId == id && it.id != id } ||
            db.transactions.values.any { it.categoryId == id } ||
            db.recurringRules.values.any { it.categoryId == id }
        ) {
            throw DomainConstraintException("FOREIGN KEY constraint failed: categories.id=$id")
        }
        db.budgets.entries.removeIf { it.value.categoryId == id }
        db.merchantRules.replaceAll { _, rule ->
            if (rule.categoryId == id) rule.copy(categoryId = null) else rule
        }
        db.categories.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("categories", "clear")
        db.categories.clear()
        db.bump()
    }
}

class FakeTransactionRepository(private val db: FakeDomainDatabase) : TransactionRepositoryPort {
    override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> = db.observe {
        db.transactions.values.filter {
            it.ledgerId == ledgerId && it.occurredAtMs >= startMs && it.occurredAtMs < endExclusiveMs
        }.sortedByDescending { it.occurredAtMs }
    }
    override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = db.observe {
        db.transactions.values.filter { it.accountId == accountId || it.toAccountId == accountId }
            .sortedByDescending { it.occurredAtMs }
    }
    override suspend fun getAll(): List<Transaction> = db.transactions.values.sortedBy { it.id }
    override suspend fun getById(id: Long): Transaction? = db.transactions[id]
    override suspend fun getByUid(uid: String): Transaction? = db.transactions.values.firstOrNull { it.uid == uid }
    override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> =
        db.transactions.values.filter {
            it.ledgerId == ledgerId && it.occurredAtMs >= startMs && it.occurredAtMs < endExclusiveMs
        }
    override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> =
        db.transactions.values
            .filter { it.occurredAtMs >= sinceMs }
            .sortedWith(compareByDescending<Transaction> { it.occurredAtMs }.thenByDescending { it.id })
            .take(limit)
    override suspend fun getByImportBatch(batchId: Long): List<Transaction> =
        db.transactions.values.filter { it.importBatchId == batchId }
    override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> =
        db.transactions.values.filter { it.type == TransactionKind.REFUND && it.refundOfId == originalTxId }
    override suspend fun sumLinkedRefunds(originalTxId: Long): Long =
        getLinkedRefunds(originalTxId).sumOf { it.amountCents }
    override suspend fun hasAnyForAccount(accountId: Long): Boolean =
        db.transactions.values.any { it.accountId == accountId || it.toAccountId == accountId }
    override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean =
        db.transactions.values.any { it.recurringRuleId == ruleId && it.recurringDueDay == dueEpochDay }
    override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> =
        db.transactions.values.filter { it.externalTxId == externalTxId }
    override suspend fun insert(transaction: Transaction): Long {
        db.beforeWrite("transactions", "insert")
        if (db.transactions.values.any { it.uid == transaction.uid }) {
            throw IllegalStateException("UNIQUE constraint failed: transactions.uid=${transaction.uid}")
        }
        val ruleId = transaction.recurringRuleId
        val dueDay = transaction.recurringDueDay
        if (ruleId != null && dueDay != null && existsRecurringOccurrence(ruleId, dueDay)) {
            throw IllegalStateException("UNIQUE constraint failed: (recurringRuleId=$ruleId, recurringDueDay=$dueDay)")
        }
        val id = db.allocId(transaction.id)
        db.transactions[id] = transaction.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun update(transaction: Transaction) {
        db.beforeWrite("transactions", "update")
        if (transaction.id !in db.transactions) {
            throw IllegalStateException("Transaction not found: ${transaction.id}")
        }
        if (db.transactions.values.any { it.uid == transaction.uid && it.id != transaction.id }) {
            throw IllegalStateException("UNIQUE constraint failed: transactions.uid=${transaction.uid}")
        }
        val ruleId = transaction.recurringRuleId
        val dueDay = transaction.recurringDueDay
        if (ruleId != null && dueDay != null &&
            db.transactions.values.any { it.id != transaction.id && it.recurringRuleId == ruleId && it.recurringDueDay == dueDay }
        ) {
            throw IllegalStateException("UNIQUE constraint failed: (recurringRuleId=$ruleId, recurringDueDay=$dueDay)")
        }
        db.transactions[transaction.id] = transaction
        db.bump()
    }
    override suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long) {
        db.beforeWrite("transactions", "updateMerchant")
        val cur = db.transactions[transactionId] ?: return
        db.transactions[transactionId] = cur.copy(merchant = newMerchant, updatedAtMs = updatedAtMs)
        db.bump()
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("transactions", "delete")
        db.transactions.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("transactions", "clear")
        db.transactions.clear()
        db.bump()
    }
}

class FakeBudgetRepository(private val db: FakeDomainDatabase) : BudgetRepositoryPort {
    override fun observeByLedger(ledgerId: Long): Flow<List<Budget>> = db.observe {
        db.budgets.values.filter { it.ledgerId == ledgerId }
    }
    override suspend fun getAll(): List<Budget> = db.budgets.values.sortedBy { it.id }
    override suspend fun getByLedger(ledgerId: Long): List<Budget> =
        db.budgets.values.filter { it.ledgerId == ledgerId }
    override suspend fun upsert(budget: Budget): Long {
        db.beforeWrite("budgets", "upsert")
        val id = db.allocId(budget.id)
        db.budgets[id] = budget.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("budgets", "delete")
        db.budgets.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("budgets", "clear")
        db.budgets.clear()
        db.bump()
    }
}

class FakeRecurringRepository(private val db: FakeDomainDatabase) : RecurringRepositoryPort {
    override fun observeAll(): Flow<List<RecurringRule>> = db.observe { db.recurringRules.values.sortedBy { it.id } }
    override suspend fun getAll(): List<RecurringRule> = db.recurringRules.values.sortedBy { it.id }
    override suspend fun getById(id: Long): RecurringRule? = db.recurringRules[id]
    override suspend fun getDueRules(upToEpochDay: Long): List<RecurringRule> =
        db.recurringRules.values.filter { it.isEnabled && it.nextDueEpochDay <= upToEpochDay }
    override suspend fun upsert(rule: RecurringRule): Long {
        db.beforeWrite("recurring_rules", "upsert")
        val id = db.allocId(rule.id)
        db.recurringRules[id] = rule.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun advanceSchedule(ruleId: Long, nextDueEpochDay: Long, lastExecutedEpochDay: Long) {
        db.beforeWrite("recurring_rules", "advanceSchedule")
        val cur = db.recurringRules[ruleId] ?: return
        db.recurringRules[ruleId] = cur.copy(
            nextDueEpochDay = nextDueEpochDay,
            lastExecutedEpochDay = lastExecutedEpochDay,
        )
        db.bump()
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("recurring_rules", "delete")
        db.recurringRules.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("recurring_rules", "clear")
        db.recurringRules.clear()
        db.bump()
    }
}

class FakeImportBatchRepository(private val db: FakeDomainDatabase) : ImportBatchRepositoryPort {
    override fun observeAll(): Flow<List<ImportBatch>> = db.observe { db.importBatches.values.sortedByDescending { it.id } }
    override suspend fun getById(id: Long): ImportBatch? = db.importBatches[id]
    override suspend fun insert(batch: ImportBatch): Long {
        db.beforeWrite("import_batches", "insert")
        val id = db.allocId(batch.id)
        db.importBatches[id] = batch.copy(id = id)
        db.bump()
        return id
    }
    override suspend fun update(batch: ImportBatch) {
        db.beforeWrite("import_batches", "update")
        db.importBatches[batch.id] = batch
        db.bump()
    }
    override suspend fun deleteById(id: Long) {
        db.beforeWrite("import_batches", "delete")
        db.importBatches.remove(id)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("import_batches", "clear")
        db.importBatches.clear()
        db.bump()
    }
}

class FakeChannelDefaultRepository(private val db: FakeDomainDatabase) : ChannelDefaultRepositoryPort {
    override fun observeAll(): Flow<List<ChannelDefaultAccount>> = db.observe {
        db.channelDefaults.entries.map { (ch, id) -> ChannelDefaultAccount(ch, id) }
    }
    override suspend fun getAll(): List<ChannelDefaultAccount> =
        db.channelDefaults.entries.map { (ch, id) -> ChannelDefaultAccount(ch, id) }
    override suspend fun getAccountId(channel: String): Long? = db.channelDefaults[channel]
    override suspend fun setChannelDefault(channel: String, accountId: Long) {
        db.beforeWrite("channel_defaults", "set")
        db.channelDefaults[channel] = accountId
        db.bump()
    }
    override suspend fun clearChannelDefault(channel: String) {
        db.beforeWrite("channel_defaults", "delete")
        db.channelDefaults.remove(channel)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("channel_defaults", "clear")
        db.channelDefaults.clear()
        db.bump()
    }
}

class FakeIdentityRepository(private val db: FakeDomainDatabase) : IdentityRepositoryPort {
    override suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentity> =
        db.identities[transactionId].orEmpty()
    override suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>> =
        db.identities.mapValues { it.value.toList() }
    override suspend fun findTransactionIdByIdentity(scope: String, value: String): Long? =
        db.identities.entries.firstOrNull { (_, list) -> list.any { it.scope == scope && it.value == value } }?.key
    override suspend fun upsertAll(transactionId: Long, identities: List<TransactionIdentity>) {
        db.beforeWrite("identities", "upsert")
        db.identities[transactionId] = identities.distinct()
        db.bump()
    }
    override suspend fun deleteByTransactionId(transactionId: Long) {
        db.beforeWrite("identities", "delete")
        db.identities.remove(transactionId)
        db.bump()
    }
    override suspend fun clearAll() {
        db.beforeWrite("identities", "clear")
        db.identities.clear()
        db.bump()
    }
}

class FakeCaptureEventRepository(private val db: FakeDomainDatabase) : CaptureEventRepositoryPort {
    override suspend fun exists(eventKey: String): Boolean = eventKey in db.captureEvents
    override suspend fun remember(eventKey: String, receivedAtMs: Long) {
        db.beforeWrite("capture_events", "insert")
        db.captureEvents.putIfAbsent(eventKey, receivedAtMs)
        db.bump()
    }
    override suspend fun purgeOlderThan(cutoffMs: Long): Int {
        db.beforeWrite("capture_events", "purge")
        val before = db.captureEvents.size
        db.captureEvents.entries.removeIf { it.value < cutoffMs }
        db.bump()
        return before - db.captureEvents.size
    }
    override suspend fun clearAll() {
        db.beforeWrite("capture_events", "clear")
        db.captureEvents.clear()
        db.bump()
    }
}

class FakeDiagnosticRepository(
    private val db: FakeDomainDatabase,
    private val maxRows: Int = 300,
) : DiagnosticRepositoryPort {
    override suspend fun append(event: DiagnosticEvent) {
        db.beforeWrite("diagnostics", "insert")
        val id = db.allocId(event.id)
        db.diagnostics.addLast(event.copy(id = id))
        while (db.diagnostics.size > maxRows) db.diagnostics.removeFirst()
        db.bump()
    }
    override suspend fun getRecent(limit: Int): List<DiagnosticEvent> =
        db.diagnostics.toList().takeLast(limit).reversed()
}

class FakeRecognitionTaskRepository(
    private val db: FakeDomainDatabase,
    private val clock: ClockPort = TestClockPort(),
) : RecognitionTaskPort {
    override suspend fun create(
        source: Source,
        origin: String,
        allowIncome: Boolean,
        paymentIdentity: String?,
        livePaymentAtMs: Long?,
    ): Long {
        db.beforeWrite("recognition_tasks", "insert")
        val now = clock.nowMillis()
        val id = db.allocId(0L)
        db.recognitionTasks[id] = RecognitionTask(
            id = id,
            source = source,
            origin = origin,
            status = RecognitionTaskStatus.CAPTURING,
            message = "",
            allowIncome = allowIncome,
            paymentIdentity = paymentIdentity,
            livePaymentAtMs = livePaymentAtMs,
            createdAtMs = now,
            updatedAtMs = now,
        )
        db.bump()
        return id
    }
    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean {
        db.beforeWrite("recognition_tasks", "update")
        val cur = db.recognitionTasks[taskId] ?: return false
        db.recognitionTasks[taskId] = cur.copy(status = RecognitionTaskStatus.QUEUED, updatedAtMs = clock.nowMillis())
        db.recognitionImages[taskId] = jpegBytes.copyOf()
        db.bump()
        return true
    }
    override suspend fun markRecognizing(taskId: Long) {
        db.beforeWrite("recognition_tasks", "update")
        val cur = db.recognitionTasks[taskId] ?: return
        db.recognitionTasks[taskId] = cur.copy(status = RecognitionTaskStatus.RECOGNIZING, updatedAtMs = clock.nowMillis())
        db.bump()
    }
    override suspend fun markPendingOverlay(taskId: Long, message: String) {
        db.beforeWrite("recognition_tasks", "update")
        val cur = db.recognitionTasks[taskId] ?: return
        db.recognitionTasks[taskId] = cur.copy(status = RecognitionTaskStatus.PENDING_OVERLAY, message = message, updatedAtMs = clock.nowMillis())
        db.bump()
    }
    override suspend fun markTerminal(
        taskId: Long,
        status: RecognitionTaskStatus,
        message: String,
        transactionId: Long?,
        decisionJson: String?,
    ) {
        db.beforeWrite("recognition_tasks", "update")
        val cur = db.recognitionTasks[taskId] ?: return
        db.recognitionTasks[taskId] = cur.copy(
            status = status,
            message = message,
            transactionId = transactionId,
            diagnosticJson = decisionJson ?: cur.diagnosticJson,
            updatedAtMs = clock.nowMillis(),
        )
        db.recognitionImages.remove(taskId)
        db.bump()
    }
    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> =
        db.recognitionTasks.values
            .filter { it.status == RecognitionTaskStatus.QUEUED }
            .sortedBy { it.id }
            .map {
                QueuedTaskDescriptor(
                    taskId = it.id,
                    source = it.source,
                    origin = it.origin,
                    allowIncome = it.allowIncome,
                    paymentIdentity = it.paymentIdentity,
                    livePaymentAtMs = it.livePaymentAtMs,
                    createdAtMs = it.createdAtMs,
                )
            }
    override suspend fun readImage(taskId: Long): ByteArray? = db.recognitionImages[taskId]?.copyOf()
    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) {
        val now = clock.nowMillis()
        db.recognitionTasks.replaceAll { _, task ->
            if (!task.status.isTerminal && (sessionMinTaskId == null || task.id < sessionMinTaskId)) {
                task.copy(status = RecognitionTaskStatus.FAILED, message = "interrupted", updatedAtMs = now)
            } else {
                task
            }
        }
        db.bump()
    }
    suspend fun clearAll() {
        db.beforeWrite("recognition_tasks", "clear")
        db.recognitionTasks.clear()
        db.bump()
    }
}

/** In-memory [AppLockRepositoryPort] tracking PIN verification count for lockout short-circuit assertions. */
class FakeAppLockRepository(
    var enabled: Boolean = true,
    var correctPin: String = "123456",
    var failedAttempts: Int = 0,
    var lockoutUntilMs: Long = 0L,
    var pinPresent: Boolean = true,
) : AppLockRepositoryPort {
    var verifyPinCallCount: Int = 0
        private set

    override suspend fun isLockEnabled(): Boolean = enabled
    override suspend fun hasPin(): Boolean = pinPresent
    override suspend fun setLockEnabled(enabled: Boolean) {
        this.enabled = enabled
    }
    override suspend fun getFailedAttempts(): Int = failedAttempts
    override suspend fun getLockoutUntilMs(): Long = lockoutUntilMs
    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) {
        this.failedAttempts = failedAttempts
        this.lockoutUntilMs = lockoutUntilMs
    }
    override suspend fun resetFailures() {
        failedAttempts = 0
        lockoutUntilMs = 0L
    }
    override suspend fun verifyPin(pin: String): Boolean {
        verifyPinCallCount += 1
        return pin == correctPin
    }
}

class FakeMerchantRuleRepository(private val db: FakeDomainDatabase) : MerchantRuleRepositoryPort {
    override fun observeAll(): Flow<List<MerchantRule>> = db.observe {
        db.merchantRules.values.sortedWith(
            compareBy<MerchantRule> { it.isAutoLearned }.thenByDescending { it.updatedAtMs }.thenByDescending { it.id },
        )
    }

    override suspend fun getAll(): List<MerchantRule> =
        db.merchantRules.values.sortedWith(
            compareBy<MerchantRule> { it.isAutoLearned }.thenByDescending { it.updatedAtMs }.thenByDescending { it.id },
        )

    override suspend fun getByDirection(direction: Direction): List<MerchantRule> =
        getAll().filter { it.direction == direction }

    override suspend fun findByKey(
        direction: Direction,
        matchMode: MerchantMatchMode,
        patternNormalized: String,
    ): MerchantRule? = db.merchantRules.values.firstOrNull {
        it.direction == direction && it.matchMode == matchMode && it.patternNormalized == patternNormalized
    }

    override suspend fun upsert(rule: MerchantRule): Long {
        db.beforeWrite("merchant_rules", "upsert")
        val existingByKey = findByKey(rule.direction, rule.matchMode, rule.patternNormalized)
        val id = if (rule.id > 0L) rule.id else (existingByKey?.id ?: db.allocId(0L))
        if (existingByKey != null && existingByKey.id != id) {
            db.merchantRules.remove(existingByKey.id)
        }
        db.merchantRules[id] = rule.copy(id = id)
        db.bump()
        return id
    }

    override suspend fun deleteById(id: Long) {
        db.beforeWrite("merchant_rules", "delete")
        db.merchantRules.remove(id)
        db.bump()
    }

    override suspend fun clearAll() {
        db.beforeWrite("merchant_rules", "clear")
        db.merchantRules.clear()
        db.bump()
    }
}

class FakeTrashedTransactionRepository(private val db: FakeDomainDatabase) : TrashedTransactionRepositoryPort {
    override fun observeAll(): Flow<List<TrashedTransaction>> = db.observe { sorted() }

    override suspend fun getAll(): List<TrashedTransaction> = sorted()

    override suspend fun getById(id: Long): TrashedTransaction? = db.trashedTransactions[id]

    override suspend fun findLatestByUid(uid: String): TrashedTransaction? =
        sorted().firstOrNull { it.uid == uid }

    override suspend fun insert(item: TrashedTransaction): Long {
        db.beforeWrite("trashed_transactions", "insert")
        val id = db.allocId(item.id)
        db.trashedTransactions[id] = item.copy(id = id)
        db.bump()
        return id
    }

    override suspend fun deleteById(id: Long) {
        db.beforeWrite("trashed_transactions", "delete")
        db.trashedTransactions.remove(id)
        db.bump()
    }

    override suspend fun purgeOlderThan(cutoffMs: Long): Int {
        db.beforeWrite("trashed_transactions", "purge")
        val expiredIds = db.trashedTransactions.values
            .filter { it.deletedAtMs < cutoffMs }
            .map { it.id }
        expiredIds.forEach { db.trashedTransactions.remove(it) }
        if (expiredIds.isNotEmpty()) db.bump()
        return expiredIds.size
    }

    override suspend fun clearAll(): Int {
        db.beforeWrite("trashed_transactions", "clear")
        val count = db.trashedTransactions.size
        db.trashedTransactions.clear()
        if (count > 0) db.bump()
        return count
    }

    private fun sorted(): List<TrashedTransaction> =
        db.trashedTransactions.values.sortedWith(
            compareByDescending<TrashedTransaction> { it.deletedAtMs }.thenByDescending { it.id },
        )
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.ChannelDefaultAccount
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.usecase.CapturePipelineUseCase
import com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import com.evenau25.qingjian.ui.add.AddSheetHostCoordinator
import com.evenau25.qingjian.ui.add.InMemoryAddSheetDraftStorage
import com.evenau25.qingjian.ui.state.MainUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

internal class FakeWallClock(
    initialWallMs: Long = 1_760_000_000_000L,
    initialElapsedMs: Long = 100_000L,
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai"),
) : ClockPort {
    private val wall = AtomicLong(initialWallMs)
    private val elapsed = AtomicLong(initialElapsedMs)
    override fun nowMillis(): Long = wall.get()
    override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(wall.get()).atZone(zoneId).toLocalDate()
    override fun zoneId(): ZoneId = zone
    override fun elapsedRealtimeMs(): Long = elapsed.get()
    fun advanceMs(deltaMs: Long) {
        wall.addAndGet(deltaMs)
        elapsed.addAndGet(deltaMs)
    }
}

private class TxActiveMarker(val owner: Any) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TxActiveMarker>
}

internal data class RecordedOverlayCard(
    val taskId: Long,
    val candidate: PendingCaptureCandidate,
    val onCommit: (CaptureUserOverrides?) -> Unit,
    val onDismiss: () -> Unit,
    val onProgrammaticDismiss: () -> Unit,
    val onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
)

internal class FullEditRecordingFeedback : CaptureFeedbackPort {
    val cards = CopyOnWriteArrayList<RecordedOverlayCard>()
    val savedFeedbacks = CopyOnWriteArrayList<CaptureIngestResult.Saved>()
    val notices = CopyOnWriteArrayList<String>()

    override fun showLoading(taskId: Long, message: String) = Unit

    override fun showPendingOverlay(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onHandoffToFullEdit: () -> Unit,
    ) {
        cards += RecordedOverlayCard(taskId, candidate, onCommit, onDismiss, onHandoffToFullEdit) { onHandoffToFullEdit() }
    }

    override fun showPendingOverlayWithFullEdit(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onProgrammaticDismiss: () -> Unit,
        onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
    ) {
        cards += RecordedOverlayCard(taskId, candidate, onCommit, onDismiss, onProgrammaticDismiss, onRequestFullEdit)
    }

    override fun showSavedFeedback(saved: CaptureIngestResult.Saved) { savedFeedbacks += saved }
    override fun showTerminalNotice(message: String) { notices += message }
    override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
}

internal class FullEditRecordingTasks : RecognitionTaskPort {
    private val nextId = AtomicLong(1000L)
    val pendingMessages = CopyOnWriteArrayList<Pair<Long, String>>()
    val terminals = CopyOnWriteArrayList<Triple<Long, RecognitionTaskStatus, String>>()

    override suspend fun create(
        source: Source, origin: String, allowIncome: Boolean, paymentIdentity: String?, livePaymentAtMs: Long?,
    ): Long = nextId.incrementAndGet()
    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = true
    override suspend fun markRecognizing(taskId: Long) = Unit
    override suspend fun markPendingOverlay(taskId: Long, message: String) { pendingMessages += taskId to message }
    override suspend fun markTerminal(
        taskId: Long, status: RecognitionTaskStatus, message: String, transactionId: Long?, decisionJson: String?,
    ) { terminals += Triple(taskId, status, message) }
    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
    override suspend fun readImage(taskId: Long): ByteArray? = null
    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
}

internal class SimpleTestLockRepo : AppLockRepositoryPort {
    private var enabled = true
    private var failed = 0
    private var lockoutWall = 0L
    private var lockoutElapsed = 0L
    override suspend fun isLockEnabled(): Boolean = enabled
    override suspend fun setLockEnabled(enabled: Boolean) { this.enabled = enabled }
    override suspend fun getFailedAttempts(): Int = failed
    override suspend fun getLockoutUntilMs(): Long = lockoutWall
    override suspend fun getLockoutUntilElapsedMs(): Long = lockoutElapsed
    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long) { failed = failedAttempts; lockoutWall = lockoutUntilMs }
    override suspend fun saveFailureState(failedAttempts: Int, lockoutUntilMs: Long, lockoutUntilElapsedMs: Long) {
        failed = failedAttempts; lockoutWall = lockoutUntilMs; lockoutElapsed = lockoutUntilElapsedMs
    }
    override suspend fun resetFailures() { failed = 0; lockoutWall = 0L; lockoutElapsed = 0L }
    override suspend fun verifyPin(pin: String): Boolean = pin == "1234"
}

/**
 * Full end-to-end pure-JVM integration harness wiring the REAL `:domain` `CapturePipelineUseCase` +
 * `FullEditCaptureCommitter` + `CommitTransactionUseCase` together with `:app`
 * `PendingOverlayDedupCoordinator` + `FullEditHandoffCoordinator` + `CaptureProcessor` +
 * `AddSheetHostCoordinator`.
 */
internal class FullEditHandoffWorld(
    val scope: CoroutineScope,
    val clock: FakeWallClock = FakeWallClock(),
) {
    private val txMutex = Mutex()
    private var nextId = 1L
    val ledgers = LinkedHashMap<Long, Ledger>()
    val accounts = LinkedHashMap<Long, Account>()
    val categories = LinkedHashMap<Long, Category>()
    val transactions = LinkedHashMap<Long, Transaction>()
    val channelDefaults = LinkedHashMap<String, Long>()
    val identities = LinkedHashMap<Long, List<TransactionIdentity>>()
    val captureEvents = LinkedHashMap<String, Long>()

    val overlayEnabled = AtomicBoolean(true)
    val allowActivityLaunch = AtomicBoolean(true)
    val launchedPrefillTokens = CopyOnWriteArrayList<Long>()
    val nextOcr = AtomicReference<RecognitionResult>(ocrResult(2850L, "瑞幸咖啡", clock.nowMillis()))
    val beforeCommitFullEdit = AtomicReference<(suspend () -> Unit)?>(null)
    val stateChanges = AtomicLong(0L)

    val txRunner = object : TransactionRunner {
        override suspend fun <T> inTransaction(block: suspend () -> T): T {
            if (coroutineContext[TxActiveMarker]?.owner === this@FullEditHandoffWorld) return block()
            return txMutex.withLock {
                val accSnap = LinkedHashMap(accounts)
                val txSnap = LinkedHashMap(transactions)
                val idSnap = identities.mapValues { it.value.toList() }
                val evSnap = LinkedHashMap(captureEvents)
                try {
                    kotlinx.coroutines.withContext(TxActiveMarker(this@FullEditHandoffWorld)) { block() }
                } catch (t: Throwable) {
                    accounts.clear(); accounts.putAll(accSnap)
                    transactions.clear(); transactions.putAll(txSnap)
                    identities.clear(); identities.putAll(idSnap)
                    captureEvents.clear(); captureEvents.putAll(evSnap)
                    throw t
                }
            }
        }
    }

    val ledgerRepo = object : LedgerRepositoryPort {
        override fun observeAll(): Flow<List<Ledger>> = emptyFlow()
        override suspend fun getAll(): List<Ledger> = ledgers.values.toList()
        override suspend fun getById(id: Long): Ledger? = ledgers[id]
        override suspend fun getByUid(uid: String): Ledger? = ledgers.values.firstOrNull { it.uid == uid }
        override suspend fun getDefault(): Ledger? = ledgers.values.firstOrNull { it.isDefault }
        override suspend fun upsert(ledger: Ledger): Long {
            val id = if (ledger.id > 0L) ledger.id else nextId++
            ledgers[id] = ledger.copy(id = id)
            return id
        }
        override suspend fun deleteById(id: Long) { ledgers.remove(id) }
        override suspend fun clearAll() { ledgers.clear() }
    }

    val accountRepo = object : AccountRepositoryPort {
        override fun observeAll(includeArchived: Boolean): Flow<List<Account>> = emptyFlow()
        override suspend fun getAll(includeArchived: Boolean): List<Account> =
            accounts.values.filter { includeArchived || !it.isArchived }
        override suspend fun getById(id: Long): Account? = accounts[id]
        override suspend fun getByUid(uid: String): Account? = accounts.values.firstOrNull { it.uid == uid }
        override suspend fun getByNormalizedName(nameNormalized: String): Account? =
            accounts.values.firstOrNull { it.nameNormalized == nameNormalized }
        override suspend fun upsert(account: Account): Long {
            val id = if (account.id > 0L) account.id else nextId++
            accounts[id] = account.copy(id = id)
            return id
        }
        override suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long) {
            val cur = accounts[accountId] ?: return
            accounts[accountId] = cur.copy(balanceCents = cur.balanceCents + deltaCents, updatedAtMs = updatedAtMs)
        }
        override suspend fun updateOpeningAndBalance(accountId: Long, newInitialBalanceCents: Long, newBalanceCents: Long, updatedAtMs: Long) {
            val cur = accounts[accountId] ?: return
            accounts[accountId] = cur.copy(initialBalanceCents = newInitialBalanceCents, balanceCents = newBalanceCents, updatedAtMs = updatedAtMs)
        }
        override suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long) {
            val cur = accounts[accountId] ?: return
            accounts[accountId] = cur.copy(name = newName, nameNormalized = newNameNormalized, updatedAtMs = updatedAtMs)
        }
        override suspend fun deleteById(id: Long) { accounts.remove(id) }
        override suspend fun clearAll() { accounts.clear() }
    }

    val categoryRepo = object : CategoryRepositoryPort {
        override fun observeAll(includeArchived: Boolean): Flow<List<Category>> = emptyFlow()
        override suspend fun getAll(includeArchived: Boolean): List<Category> =
            categories.values.filter { includeArchived || !it.isArchived }
        override suspend fun getById(id: Long): Category? = categories[id]
        override suspend fun getByUid(uid: String): Category? = categories.values.firstOrNull { it.uid == uid }
        override suspend fun findByDirectionAndName(direction: Direction, name: String): Category? =
            categories.values.firstOrNull { it.direction == direction && it.name == name }
        override suspend fun getFallbackCategory(direction: Direction): Category? =
            categories.values.firstOrNull { it.direction == direction && it.name == "其他" }
                ?: categories.values.firstOrNull { it.direction == direction }
        override suspend fun upsert(category: Category): Long {
            val id = if (category.id > 0L) category.id else nextId++
            categories[id] = category.copy(id = id)
            return id
        }
        override suspend fun deleteById(id: Long) { categories.remove(id) }
        override suspend fun clearAll() { categories.clear() }
    }

    val channelDefaultRepo = object : ChannelDefaultRepositoryPort {
        override fun observeAll(): Flow<List<ChannelDefaultAccount>> = emptyFlow()
        override suspend fun getAll(): List<ChannelDefaultAccount> =
            channelDefaults.entries.map { ChannelDefaultAccount(it.key, it.value) }
        override suspend fun getAccountId(channel: String): Long? = channelDefaults[channel]
        override suspend fun setChannelDefault(channel: String, accountId: Long) { channelDefaults[channel] = accountId }
        override suspend fun clearChannelDefault(channel: String) { channelDefaults.remove(channel) }
        override suspend fun clearAll() { channelDefaults.clear() }
    }

    val txRepo = object : TransactionRepositoryPort {
        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> = emptyFlow()
        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = emptyFlow()
        override suspend fun getAll(): List<Transaction> = transactions.values.toList()
        override suspend fun getById(id: Long): Transaction? = transactions[id]
        override suspend fun getByUid(uid: String): Transaction? = transactions.values.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> =
            transactions.values.filter { it.ledgerId == ledgerId && it.occurredAtMs in startMs until endExclusiveMs }
        override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> =
            transactions.values.filter { it.occurredAtMs >= sinceMs || it.createdAtMs >= sinceMs }
                .sortedByDescending { it.occurredAtMs }.take(limit)
        override suspend fun getByImportBatch(batchId: Long): List<Transaction> = emptyList()
        override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> =
            transactions.values.filter { it.refundOfId == originalTxId }
        override suspend fun sumLinkedRefunds(originalTxId: Long): Long =
            getLinkedRefunds(originalTxId).sumOf { it.amountCents }
        override suspend fun hasAnyForAccount(accountId: Long): Boolean =
            transactions.values.any { it.accountId == accountId || it.toAccountId == accountId }
        override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean = false
        override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> =
            transactions.values.filter { it.externalTxId == externalTxId }
        override suspend fun insert(transaction: Transaction): Long {
            val id = if (transaction.id > 0L) transaction.id else nextId++
            transactions[id] = transaction.copy(id = id)
            return id
        }
        override suspend fun update(transaction: Transaction) { transactions[transaction.id] = transaction }
        override suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long) {
            val cur = transactions[transactionId] ?: return
            transactions[transactionId] = cur.copy(merchant = newMerchant, updatedAtMs = updatedAtMs)
        }
        override suspend fun deleteById(id: Long) { transactions.remove(id) }
        override suspend fun clearAll() { transactions.clear() }
    }

    val identityRepo = object : IdentityRepositoryPort {
        override suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentity> =
            identities[transactionId].orEmpty()
        override suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>> = HashMap(identities)
        override suspend fun findTransactionIdByIdentity(scope: String, value: String): Long? =
            identities.entries.firstOrNull { (_, list) -> list.any { it.scope == scope && it.value == value } }?.key
        override suspend fun upsertAll(transactionId: Long, identities: List<TransactionIdentity>) {
            this@FullEditHandoffWorld.identities[transactionId] = identities.toList()
        }
        override suspend fun deleteByTransactionId(transactionId: Long) { identities.remove(transactionId) }
        override suspend fun clearAll() { identities.clear() }
    }

    val captureEventRepo = object : CaptureEventRepositoryPort {
        override suspend fun exists(eventKey: String): Boolean = captureEvents.containsKey(eventKey)
        override suspend fun remember(eventKey: String, receivedAtMs: Long) { captureEvents[eventKey] = receivedAtMs }
        override suspend fun purgeOlderThan(cutoffMs: Long): Int = 0
        override suspend fun clearAll() { captureEvents.clear() }
    }

    val commitTx = CommitTransactionUseCase(txRunner, ledgerRepo, accountRepo, txRepo, identityRepo, clock, categoryRepo)
    val pipeline = CapturePipelineUseCase(
        txRunner, ledgerRepo, accountRepo, categoryRepo, channelDefaultRepo, txRepo, identityRepo, captureEventRepo, commitTx, clock,
    )
    val feedback = FullEditRecordingFeedback()
    val tasks = FullEditRecordingTasks()
    val dedup = PendingOverlayDedupCoordinator()
    val ocrClient = OcrClient(
        object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
            ): RecognitionResult = nextOcr.get()
        },
    )

    lateinit var processor: CaptureProcessor
    val handoff = FullEditHandoffCoordinator(
        pendingOverlayDedup = dedup,
        runtimeScope = scope,
        ledgerProvider = { pipeline },
        tasksProvider = { tasks },
        commitFullEdit = { draft, ctx ->
            beforeCommitFullEdit.get()?.invoke()
            pipeline.commitFullEditHandoff(draft, ctx)
        },
        absorbFollowUp = { txId, ctx, cap, bill, key -> pipeline.absorbFullEditFollowUp(txId, ctx, cap, bill, key) },
        launchFullEditActivity = { token ->
            if (allowActivityLaunch.get()) {
                launchedPrefillTokens += token
                true
            } else {
                false
            }
        },
        replayFollowUp = { fu, parentSaved, allowAttach ->
            processor.replayDeferredFollowUp(fu, parentSaved, allowAttach)
        },
        onStateChanged = { stateChanges.incrementAndGet() },
        nowMs = clock::nowMillis,
        zoneId = clock::zoneId,
    )

    init {
        processor = CaptureProcessor(
            ledger = pipeline,
            tasks = tasks,
            feedback = feedback,
            client = ocrClient,
            settingsProvider = {
                CaptureSettingsSnapshot(
                    autoBookkeepingEnabled = true,
                    bankNotifyEnabled = true,
                    overlayEnabled = overlayEnabled.get(),
                    overlayCountdownSec = 5,
                )
            },
            runtimeScope = scope,
            onStateChanged = { stateChanges.incrementAndGet() },
            nowMs = clock::nowMillis,
            zoneId = clock::zoneId,
            pendingOverlayDedup = dedup,
            fullEditHandoff = handoff,
        )
    }

    val draftStorage = InMemoryAddSheetDraftStorage()
    val sheetHost = AddSheetHostCoordinator(
        draftStorage = draftStorage,
        onRequestOpened = { req -> req.prefill?.captureHandoff?.let(handoff::onSheetOpened) },
        onRequestCancelled = { req, wasSaving -> req.prefill?.captureHandoff?.let { handoff.onSheetCancelled(it, wasSaving) } },
        onRequestAbandoned = { req, wasSaving -> req.prefill?.captureHandoff?.let { handoff.onSheetAbandoned(it, wasSaving) } },
    )

    var ledgerId: Long = 0L
    var catFoodId: Long = 0L
    var catOfficeId: Long = 0L
    var catOtherExpId: Long = 0L
    var catOtherIncId: Long = 0L
    lateinit var accWechat: Account
    lateinit var accAlipay: Account
    lateinit var accCmb: Account
    lateinit var accAbc: Account
    lateinit var accIcbc: Account
    lateinit var accCash: Account

    suspend fun seedDefaults() {
        ledgerId = ledgerRepo.upsert(Ledger(uid = "l-def", name = "日常账本", isDefault = true))
        catOtherExpId = categoryRepo.upsert(Category(uid = "c-oe", name = "其他", direction = Direction.EXPENSE, isSystem = true))
        catFoodId = categoryRepo.upsert(Category(uid = "c-food", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true))
        catOfficeId = categoryRepo.upsert(Category(uid = "c-off", name = "办公用品", direction = Direction.EXPENSE))
        catOtherIncId = categoryRepo.upsert(Category(uid = "c-oi", name = "其他", direction = Direction.INCOME, isSystem = true))
        accWechat = seedAccount("a-wx", "微信零钱", 100_000L)
        accAlipay = seedAccount("a-ali", "支付宝", 100_000L)
        accCmb = seedAccount("a-cmb", "招商银行 1234", 200_000L)
        accAbc = seedAccount("a-abc", "农业银行 4321", 200_000L)
        accIcbc = seedAccount("a-icbc", "工商银行 5678", 200_000L)
        accCash = seedAccount("a-cash", "现金", 50_000L)
        channelDefaultRepo.setChannelDefault("wechat", accWechat.id)
        channelDefaultRepo.setChannelDefault("alipay", accAlipay.id)
    }

    suspend fun seedAccount(uid: String, name: String, balance: Long): Account {
        val id = accountRepo.upsert(
            Account(
                uid = uid, name = name, nameNormalized = normalizeAccountName(name),
                accountType = AccountType.ASSET, initialBalanceCents = balance, balanceCents = balance,
            ),
        )
        return accounts[id] ?: error("missing seeded account")
    }

    fun mainUiState(): MainUiState {
        val allAcc = accounts.values.toList()
        val allCat = categories.values.toList()
        val allLed = ledgers.values.toList()
        return MainUiState(
            ledgers = allLed,
            activeLedger = allLed.firstOrNull { it.isDefault },
            accounts = allAcc,
            allAccounts = allAcc,
            categories = allCat,
            allCategories = allCat,
            allLedgerTransactions = transactions.values.toList(),
            accountsById = allAcc.associateBy { it.id },
            categoriesById = allCat.associateBy { it.id },
        )
    }

    fun consumeLatestPrefill(): CaptureAddPrefill =
        handoff.consumePrefill(launchedPrefillTokens.last()) ?: error("Expected staged prefill")

    suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) delay(10L)
        }
    }

    fun ocrResult(
        amountCents: Long,
        merchant: String,
        atMs: Long = clock.nowMillis(),
        direction: Direction = Direction.EXPENSE,
        rawText: String = "支付成功\n¥${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}\n$merchant",
    ): RecognitionResult = RecognitionResult(
        rawText = rawText,
        bill = ParsedBill(
            amountCents = amountCents, direction = direction, merchant = merchant,
            category = if (direction == Direction.INCOME) "其他" else "餐饮美食",
            occurredAt = atMs, transactionId = null, reliable = true, reason = "ok", timeExplicit = true,
        ),
    )

    fun ocrTask(
        taskId: Long,
        eventKey: String,
        pkg: String = PaymentApps.WECHAT,
        allowIncome: Boolean = false,
        atMs: Long = clock.nowMillis(),
    ): QueuedTaskDescriptor = QueuedTaskDescriptor(
        taskId = taskId, source = Source.OCR, origin = "payment_auto:$pkg",
        allowIncome = allowIncome, paymentIdentity = eventKey, livePaymentAtMs = atMs, createdAtMs = atMs,
    )

    fun bankNotify(
        amountCents: Long,
        eventId: String,
        atMs: Long = clock.nowMillis(),
        pkg: String = "cmb.pb",
        bankId: String = "bank_cmb",
        bankName: String = "招商银行",
        channelKey: String = "cmb",
        cardTail: String? = "1234",
        merchant: String = "招商银行消费",
        direction: Direction = Direction.EXPENSE,
        rawBody: String = "您尾号${cardTail.orEmpty()}${if (direction == Direction.INCOME) "入账" else "支出"}${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}元",
        isRefund: Boolean = false,
    ): ParsedBankNotification = ParsedBankNotification(
        packageName = pkg, bankId = bankId, bankName = bankName, channelKey = channelKey,
        cardTail = cardTail, cardKind = BankCardKind.DEBIT, direction = direction,
        amountCents = amountCents, merchant = merchant, occurredAtMs = atMs, timeExplicit = true,
        eventIdentity = eventId, rawTitle = bankName, rawBody = rawBody, isRefund = isRefund,
    )
}

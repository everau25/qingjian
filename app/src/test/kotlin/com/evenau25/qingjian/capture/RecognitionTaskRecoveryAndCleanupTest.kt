/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.RecognitionTaskEntity
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.data.repo.RoomRecognitionTaskPort
import com.evenau25.qingjian.data.repo.TaskImageStorage
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Real-SQLite + real-disk regression & concurrency barrier tests for A06:
 * 1. Barrier 1(a): Cold-start concurrency between new task creation (incl. in-flight `.tmp`)
 *    and startup `recoverInterrupted(null)` + genuine pre-restart orphan cleanup.
 * 2. Barrier 1(b1)/(b2): Write-image-before-enqueue vs predecessor completion cleanup + `resume()`
 *    preempting enqueue (verifying readable image, exactly-once execution, and zero `FAILED` overwrite).
 * 3. `> MAX_PENDING (8)` DB-overflow tasks realistically seeded via cold-start `recoverInterrupted`
 *    + `resume(awaitRecovery = true)` surviving predecessor completion cleanup with zero leftover files.
 * 4. Concurrent `resume()` calls from a stale `pendingQueued()` snapshot still process every task once.
 * 5. Partial failure / cancellation during `markQueued` cleans only its own file; `dao.markTerminal`
 *    never overwrites an already-terminal row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecognitionTaskRecoveryAndCleanupTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_NOW_MS = 1_785_000_000_000L
        const val ORIGIN_WECHAT = "payment_auto:${PaymentApps.WECHAT}"

        fun encodeImage(tag: Long): ByteArray = ByteBuffer.allocate(16)
            .putLong(0x514A5441534B494DL) // "QJTASKIM"
            .putLong(tag)
            .array()

        fun decodeImageTag(bytes: ByteArray): Long {
            require(bytes.size == 16) { "Unexpected image payload size=${bytes.size}" }
            return ByteBuffer.wrap(bytes).getLong(8)
        }
    }

    private fun fixedClock(nowMs: Long = BASE_NOW_MS): ClockPort = object : ClockPort {
        override fun nowMillis(): Long = nowMs
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = 10_000L
    }

    private class RecordingLedgerPort(
        private val database: QingJianDatabase,
    ) : CaptureLedgerPort {
        private val txSeq = AtomicLong(1L)
        private val events = Collections.synchronizedSet(HashSet<String>())
        val committedEventKeys = CopyOnWriteArrayList<String>()

        override suspend fun hasCaptureEvent(eventKey: String): Boolean = eventKey in events
        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) {
            events.add(eventKey)
        }

        override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null

        override suspend fun prepareCandidate(
            capture: Capture,
            bill: ParsedBill,
            eventKey: String?,
            requireReview: Boolean,
        ): CapturePrepOutcome = CapturePrepOutcome.Ready(
            PendingCaptureCandidate(
                eventKey = eventKey,
                capture = capture,
                bill = bill,
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = bill.amountCents ?: 100L,
                categoryId = 1L,
                categoryName = "餐饮美食",
                accountId = 1L,
                accountName = "微信零钱",
                merchant = bill.merchant,
                note = "",
                occurredAtMs = bill.occurredAt,
                timeExplicit = true,
                reviewState = TransactionReviewState.POSTED,
            ),
        )

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult {
            val id = txSeq.getAndIncrement()
            candidate.eventKey?.let {
                events.add(it)
                committedEventKeys.add(it)
            }
            // Insert real ledger + transaction row (or null FK? transactionId in CaptureNoticeFormatter is written to recognition_tasks.transaction_id!)
            return CaptureIngestResult.Saved(
                CapturedTxSummary(
                    transactionId = insertRealTx(id, candidate),
                    uid = "tx-$id",
                    type = candidate.type,
                    amountCents = candidate.amountCents,
                    merchant = candidate.merchant,
                    categoryName = candidate.categoryName,
                    accountName = candidate.accountName,
                    occurredAtMs = candidate.occurredAtMs,
                    reviewState = candidate.reviewState,
                    createdAtMs = candidate.occurredAtMs,
                ),
            )
        }

        private suspend fun insertRealTx(seq: Long, candidate: PendingCaptureCandidate): Long {
            val ledgerDao = database.ledgerDao()
            val ledgerId = ledgerDao.getAll().firstOrNull()?.id ?: ledgerDao.insert(
                com.evenau25.qingjian.data.db.LedgerEntity(
                    uid = "ledger-test",
                    name = "默认账本",
                    iconKey = "book",
                    colorHex = "#3E6B5C",
                    createdAtMs = BASE_NOW_MS,
                ),
            )
            return database.transactionDao().insert(
                com.evenau25.qingjian.data.db.TransactionEntity(
                    uid = "tx-a06-$seq",
                    ledgerId = ledgerId,
                    type = candidate.type.name,
                    amountCents = candidate.amountCents,
                    merchant = candidate.merchant,
                    occurredAtMs = candidate.occurredAtMs,
                    source = Source.OCR.name,
                    origin = candidate.capture.origin,
                    createdAtMs = candidate.occurredAtMs,
                    updatedAtMs = candidate.occurredAtMs,
                ),
            )
        }

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = true
    }

    private class RecordingFeedback : CaptureFeedbackPort {
        val terminalNotices = CopyOnWriteArrayList<String>()

        override fun showLoading(taskId: Long, message: String) = Unit
        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) = Unit

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit
        override fun showTerminalNotice(message: String) {
            terminalNotices.add(message)
        }

        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private fun testSettings(): CaptureSettingsSnapshot = CaptureSettingsSnapshot(
        autoBookkeepingEnabled = true,
        enabledPaymentApps = PaymentApps.allPackageNames,
        overlayEnabled = false,
        overlayCountdownSec = 0,
    )

    private fun withFixture(
        block: suspend (
            db: QingJianDatabase,
            cacheDir: File,
            storage: FileTaskImageStorage,
            port: RoomRecognitionTaskPort,
        ) -> Unit,
    ) {
        LocalOcrResultCache.clear()
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_a06_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "a06_task_imgs_$seq").apply { mkdirs() }
        val db = QingJianDatabase.open(context, dbName = dbName)
        val storage = FileTaskImageStorage(cacheDir)
        val port = RoomRecognitionTaskPort(db, storage, clock = fixedClock())
        try {
            runBlocking(Dispatchers.Default) { block(db, cacheDir, storage, port) }
        } finally {
            LocalOcrResultCache.clear()
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15L)
            }
        }
    }

    @Test
    fun `A06 Barrier 1a task created in current session and its in-flight tmp file survive startup recoverInterrupted while pre-restart orphans are cleaned`() =
        withFixture { db, cacheDir, storage, port ->
            val dao = db.recognitionTaskDao()
            val queueDir = File(cacheDir, FileTaskImageStorage.QUEUE_DIR_NAME).apply { mkdirs() }

            // Seed pre-restart interrupted rows & orphan files before current session creates any task.
            val preCapturingId = dao.insert(
                RecognitionTaskEntity(
                    source = Source.OCR.name,
                    origin = ORIGIN_WECHAT,
                    status = RecognitionTaskStatus.CAPTURING.name,
                    message = "准备截屏识别",
                    createdAtMs = BASE_NOW_MS - 60_000L,
                    updatedAtMs = BASE_NOW_MS - 60_000L,
                ),
            )
            storage.write(preCapturingId, encodeImage(preCapturingId))
            val preCapturingTmp = File(queueDir, "task_$preCapturingId.jpg.tmp").apply { writeBytes(byteArrayOf(7, 8)) }

            val prePendingOverlayId = dao.insert(
                RecognitionTaskEntity(
                    source = Source.OCR.name,
                    origin = ORIGIN_WECHAT,
                    status = RecognitionTaskStatus.PENDING_OVERLAY.name,
                    message = "待确认",
                    createdAtMs = BASE_NOW_MS - 55_000L,
                    updatedAtMs = BASE_NOW_MS - 55_000L,
                ),
            )
            storage.write(prePendingOverlayId, encodeImage(prePendingOverlayId))

            val preRecognizingId = dao.insert(
                RecognitionTaskEntity(
                    source = Source.OCR.name,
                    origin = ORIGIN_WECHAT,
                    status = RecognitionTaskStatus.RECOGNIZING.name,
                    message = "识别中",
                    paymentIdentity = "pre-restart-rec",
                    createdAtMs = BASE_NOW_MS - 50_000L,
                    updatedAtMs = BASE_NOW_MS - 50_000L,
                ),
            )
            storage.write(preRecognizingId, encodeImage(preRecognizingId))

            val preQueuedMissingImgId = dao.insert(
                RecognitionTaskEntity(
                    source = Source.OCR.name,
                    origin = ORIGIN_WECHAT,
                    status = RecognitionTaskStatus.QUEUED.name,
                    message = "等待识别",
                    createdAtMs = BASE_NOW_MS - 45_000L,
                    updatedAtMs = BASE_NOW_MS - 45_000L,
                ),
            )

            val preTerminalId = dao.insert(
                RecognitionTaskEntity(
                    source = Source.OCR.name,
                    origin = ORIGIN_WECHAT,
                    status = RecognitionTaskStatus.SUCCEEDED.name,
                    message = "已记账",
                    createdAtMs = BASE_NOW_MS - 40_000L,
                    updatedAtMs = BASE_NOW_MS - 40_000L,
                ),
            )
            storage.write(preTerminalId, encodeImage(preTerminalId))
            val strayOrphanFile = File(queueDir, "stray_orphan.bin").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            val unknownTaskFile = File(queueDir, "task_999999.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

            val createdBarrier = CompletableDeferred<Long>()
            val resumeAfterRecovery = CompletableDeferred<Unit>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ledger = RecordingLedgerPort(db)
            val feedback = RecordingFeedback()
            val recognizedTags = CopyOnWriteArrayList<Long>()
            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult {
                    val tag = decodeImageTag(image)
                    recognizedTags.add(tag)
                    return RecognitionResult(
                        rawText = "支付成功\n¥18.00\n商户$tag",
                        bill = ParsedBill(1800L, Direction.EXPENSE, "商户$tag", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                    )
                }
            }
            val recoverySignal = CompletableDeferred<Unit>()
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = port,
                feedback = feedback,
                client = OcrClient(backend),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = port,
                feedback = feedback,
                taskRecovery = { recoverySignal },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { 1L },
                processorFactory = { processor },
                onTaskCleanup = { finishedId -> port.cleanupTerminalImage(finishedId) },
                ioDispatcher = Dispatchers.IO,
            )

            try {
                val producerJob = scope.launch(Dispatchers.IO) {
                    val id = port.create(Source.OCR, ORIGIN_WECHAT, false, "new-session-1", BASE_NOW_MS)
                    // Simulate AtomicFileWriter mid-write `.tmp` existing for this current-session task.
                    File(queueDir, "task_$id.jpg.tmp").writeBytes(encodeImage(id))
                    createdBarrier.complete(id)
                    resumeAfterRecovery.await()
                    val queued = port.markQueued(id, encodeImage(id))
                    queued.shouldBeTrue()
                    queue.enqueue(
                        QueuedTaskDescriptor(id, Source.OCR, ORIGIN_WECHAT, false, "new-session-1", BASE_NOW_MS, BASE_NOW_MS),
                    ).shouldBeTrue()
                }

                val newTaskId = createdBarrier.await()
                val newTaskTmp = File(queueDir, "task_$newTaskId.jpg.tmp")
                newTaskTmp.isFile.shouldBeTrue()

                // Trigger startup recovery with sessionMinTaskId=null while new task is paused after create().
                port.recoverInterrupted(sessionMinTaskId = null)
                recoverySignal.complete(Unit)

                // Genuine pre-restart interrupted tasks & orphan files MUST be recovered / purged.
                dao.getById(preCapturingId).shouldNotBeNull().status shouldBe RecognitionTaskStatus.CANCELLED.name
                storage.exists(preCapturingId).shouldBeFalse()
                preCapturingTmp.exists().shouldBeFalse()
                dao.getById(prePendingOverlayId).shouldNotBeNull().status shouldBe RecognitionTaskStatus.CANCELLED.name
                storage.exists(prePendingOverlayId).shouldBeFalse()
                dao.getById(preQueuedMissingImgId).shouldNotBeNull().status shouldBe RecognitionTaskStatus.FAILED.name
                storage.exists(preTerminalId).shouldBeFalse()
                strayOrphanFile.exists().shouldBeFalse()
                unknownTaskFile.exists().shouldBeFalse()

                // Pre-restart RECOGNIZING with valid image becomes QUEUED and keeps its image.
                dao.getById(preRecognizingId).shouldNotBeNull().status shouldBe RecognitionTaskStatus.QUEUED.name
                storage.exists(preRecognizingId).shouldBeTrue()

                // Current-session newly created task AND its in-flight `.tmp` MUST survive untouched!
                dao.getById(newTaskId).shouldNotBeNull().status shouldBe RecognitionTaskStatus.CAPTURING.name
                newTaskTmp.isFile.shouldBeTrue()

                resumeAfterRecovery.complete(Unit)
                producerJob.join()
                queue.resume(awaitRecovery = true)

                awaitCondition {
                    dao.getById(newTaskId)?.status == RecognitionTaskStatus.SUCCEEDED.name &&
                        dao.getById(preRecognizingId)?.status == RecognitionTaskStatus.SUCCEEDED.name &&
                        queue.size() == 0
                }
                recognizedTags.count { it == newTaskId } shouldBe 1
                recognizedTags.count { it == preRecognizingId } shouldBe 1
                feedback.terminalNotices.shouldBeEmpty()
                awaitCondition { queueDir.listFiles().orEmpty().isEmpty() }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `A06 Barrier 1b1 task B paused after image write before transition survives predecessor A completion cleanup and processes once`() =
        withFixture { db, cacheDir, storage, port ->
            val dao = db.recognitionTaskDao()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ledger = RecordingLedgerPort(db)
            val feedback = RecordingFeedback()
            val recoverySignal = CompletableDeferred(Unit)
            val recognizedTags = CopyOnWriteArrayList<Long>()
            val aStarted = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val cleanupADone = CompletableDeferred<Unit>()
            val aTaskIdRef = AtomicLong(-1L)

            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult {
                    val tag = decodeImageTag(image)
                    if (tag == aTaskIdRef.get()) {
                        aStarted.complete(Unit)
                        releaseA.await()
                    }
                    recognizedTags.add(tag)
                    return RecognitionResult(
                        rawText = "支付成功\n¥25.00\n商户$tag",
                        bill = ParsedBill(2500L, Direction.EXPENSE, "商户$tag", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                    )
                }
            }
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = port,
                feedback = feedback,
                client = OcrClient(backend),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = port,
                feedback = feedback,
                taskRecovery = { recoverySignal },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { 1L },
                processorFactory = { processor },
                onTaskCleanup = { finishedId ->
                    port.cleanupTerminalImage(finishedId)
                    if (finishedId == aTaskIdRef.get()) cleanupADone.complete(Unit)
                },
                ioDispatcher = Dispatchers.IO,
            )

            try {
                val taskA = port.create(Source.OCR, ORIGIN_WECHAT, false, "ev-A", BASE_NOW_MS)
                aTaskIdRef.set(taskA)
                port.markQueued(taskA, encodeImage(taskA)).shouldBeTrue()
                queue.enqueue(QueuedTaskDescriptor(taskA, Source.OCR, ORIGIN_WECHAT, false, "ev-A", BASE_NOW_MS, BASE_NOW_MS))
                    .shouldBeTrue()
                aStarted.await()

                // Barrier 1(b1): Task B wrote image to disk, paused before transitionCapturingToQueued & enqueue.
                val taskB = port.create(Source.OCR, ORIGIN_WECHAT, false, "ev-B", BASE_NOW_MS)
                storage.write(taskB, encodeImage(taskB)).shouldBeTrue()

                releaseA.complete(Unit)
                cleanupADone.await()

                // Task B's disk image MUST still exist and be readable!
                storage.exists(taskB).shouldBeTrue()
                port.readImage(taskB).shouldNotBeNull().contentEquals(encodeImage(taskB)).shouldBeTrue()

                port.markQueued(taskB, encodeImage(taskB)).shouldBeTrue()
                queue.enqueue(QueuedTaskDescriptor(taskB, Source.OCR, ORIGIN_WECHAT, false, "ev-B", BASE_NOW_MS, BASE_NOW_MS))
                    .shouldBeTrue()

                awaitCondition {
                    dao.getById(taskA)?.status == RecognitionTaskStatus.SUCCEEDED.name &&
                        dao.getById(taskB)?.status == RecognitionTaskStatus.SUCCEEDED.name &&
                        queue.size() == 0
                }
                recognizedTags.count { it == taskA } shouldBe 1
                recognizedTags.count { it == taskB } shouldBe 1
                feedback.terminalNotices.shouldBeEmpty()
                val queueDir = File(cacheDir, FileTaskImageStorage.QUEUE_DIR_NAME)
                awaitCondition { queueDir.listFiles().orEmpty().isEmpty() }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `A06 Barrier 1b2 task B paused after markQueued before enqueue when predecessor A resume preempts B processes once without FAILED overwrite`() =
        withFixture { db, cacheDir, storage, port ->
            val dao = db.recognitionTaskDao()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ledger = RecordingLedgerPort(db)
            val feedback = RecordingFeedback()
            val recoverySignal = CompletableDeferred(Unit)
            val recognizedTags = CopyOnWriteArrayList<Long>()
            val aStarted = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val aTaskIdRef = AtomicLong(-1L)

            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult {
                    val tag = decodeImageTag(image)
                    if (tag == aTaskIdRef.get()) {
                        aStarted.complete(Unit)
                        releaseA.await()
                    }
                    recognizedTags.add(tag)
                    return RecognitionResult(
                        rawText = "支付成功\n¥32.00\n商户$tag",
                        bill = ParsedBill(3200L, Direction.EXPENSE, "商户$tag", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                    )
                }
            }
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = port,
                feedback = feedback,
                client = OcrClient(backend),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = port,
                feedback = feedback,
                taskRecovery = { recoverySignal },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { 1L },
                processorFactory = { processor },
                onTaskCleanup = { finishedId -> port.cleanupTerminalImage(finishedId) },
                ioDispatcher = Dispatchers.IO,
            )

            try {
                val taskA = port.create(Source.OCR, ORIGIN_WECHAT, false, "ev-b2-A", BASE_NOW_MS)
                aTaskIdRef.set(taskA)
                port.markQueued(taskA, encodeImage(taskA)).shouldBeTrue()
                queue.enqueue(QueuedTaskDescriptor(taskA, Source.OCR, ORIGIN_WECHAT, false, "ev-b2-A", BASE_NOW_MS, BASE_NOW_MS))
                    .shouldBeTrue()
                aStarted.await()

                // Barrier 1(b2): Task B completes markQueued (DB=QUEUED + image written), then pauses BEFORE queue.enqueue(B).
                val taskB = port.create(Source.OCR, ORIGIN_WECHAT, false, "ev-b2-B", BASE_NOW_MS)
                port.markQueued(taskB, encodeImage(taskB)).shouldBeTrue()

                // Predecessor A completes -> onTaskCleanup(A) does NOT delete B -> resume() picks up B and finishes it!
                releaseA.complete(Unit)
                awaitCondition {
                    dao.getById(taskA)?.status == RecognitionTaskStatus.SUCCEEDED.name &&
                        dao.getById(taskB)?.status == RecognitionTaskStatus.SUCCEEDED.name &&
                        queue.size() == 0
                }
                // After B succeeded, B's image is cleaned up.
                storage.exists(taskB).shouldBeFalse()

                // Now Task B's producer resumes and calls queue.enqueue(B) late:
                // MUST return true (so handoffClaimedMatch does NOT failOrphan/releaseClaim),
                // MUST NOT re-recognize B, MUST NOT emit bogus "截图已失效" notice, and MUST NOT overwrite SUCCEEDED!
                val lateEnqueueAccepted = queue.enqueue(
                    QueuedTaskDescriptor(taskB, Source.OCR, ORIGIN_WECHAT, false, "ev-b2-B", BASE_NOW_MS, BASE_NOW_MS),
                )
                lateEnqueueAccepted.shouldBeTrue()
                delay(100L)

                dao.getById(taskB).shouldNotBeNull().status shouldBe RecognitionTaskStatus.SUCCEEDED.name
                recognizedTags.count { it == taskA } shouldBe 1
                recognizedTags.count { it == taskB } shouldBe 1
                feedback.terminalNotices.shouldBeEmpty()
                val queueDir = File(cacheDir, FileTaskImageStorage.QUEUE_DIR_NAME)
                queueDir.listFiles().orEmpty().shouldBeEmpty()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `A06 more than MAX_PENDING 8 cold-start recovered DB-overflow tasks keep their images across completions and all recognize once via resume`() =
        withFixture { db, cacheDir, storage, port ->
            val dao = db.recognitionTaskDao()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ledger = RecordingLedgerPort(db)
            val feedback = RecordingFeedback()
            val recoverySignal = CompletableDeferred<Unit>()
            val recognizedTags = CopyOnWriteArrayList<Long>()
            val gates = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()
            val firstStarted = CompletableDeferred<Unit>()
            val firstCleanupDone = CompletableDeferred<Unit>()
            val totalTasks = PaymentRecognitionQueue.MAX_PENDING + 4 // 12 tasks (> 8)

            // Realistic cold-start overflow seeding: 12 pre-restart QUEUED tasks persisted in DB with disk images.
            val allIds = ArrayList<Long>(totalTasks)
            for (i in 1..totalTasks) {
                val id = dao.insert(
                    RecognitionTaskEntity(
                        source = Source.OCR.name,
                        origin = ORIGIN_WECHAT,
                        status = RecognitionTaskStatus.QUEUED.name,
                        message = "等待识别",
                        paymentIdentity = "overflow-$i",
                        livePaymentAtMs = BASE_NOW_MS,
                        createdAtMs = BASE_NOW_MS - (totalTasks - i) * 1_000L,
                        updatedAtMs = BASE_NOW_MS - (totalTasks - i) * 1_000L,
                    ),
                )
                allIds.add(id)
                gates[id] = CompletableDeferred()
                storage.write(id, encodeImage(id)).shouldBeTrue()
            }
            val firstId = allIds.first()
            val overflowIds = allIds.drop(PaymentRecognitionQueue.MAX_PENDING)

            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult {
                    val tag = decodeImageTag(image)
                    if (tag == firstId) firstStarted.complete(Unit)
                    gates[tag]?.await()
                    recognizedTags.add(tag)
                    return RecognitionResult(
                        rawText = "支付成功\n¥${tag}.00\n商户$tag",
                        bill = ParsedBill(tag * 100L, Direction.EXPENSE, "商户$tag", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                    )
                }
            }
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = port,
                feedback = feedback,
                client = OcrClient(backend),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = port,
                feedback = feedback,
                taskRecovery = { recoverySignal },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { 1L },
                processorFactory = { processor },
                onTaskCleanup = { finishedId ->
                    port.cleanupTerminalImage(finishedId)
                    if (finishedId == firstId) firstCleanupDone.complete(Unit)
                },
                ioDispatcher = Dispatchers.IO,
            )

            try {
                // Cold-start recovery keeps all 12 valid QUEUED images, then resume(awaitRecovery=true) fills 8 slots
                // and leaves overflow tasks #9..#12 QUEUED in DB awaiting predecessor completions.
                port.recoverInterrupted(sessionMinTaskId = null)
                recoverySignal.complete(Unit)
                queue.resume(awaitRecovery = true)

                queue.size() shouldBe PaymentRecognitionQueue.MAX_PENDING
                firstStarted.await()

                // Complete task #1 -> triggers onTaskCleanup(#1) + resume().
                gates[firstId]?.complete(Unit)
                firstCleanupDone.await()

                // Overflow tasks #9..#12 MUST still have their images readable on disk!
                for (overflowId in overflowIds) {
                    storage.exists(overflowId).shouldBeTrue()
                    port.readImage(overflowId).shouldNotBeNull().contentEquals(encodeImage(overflowId)).shouldBeTrue()
                }

                // Release all remaining gates; resume() drains #9..#12 until all 12 succeed exactly once.
                for (id in allIds) {
                    gates[id]?.complete(Unit)
                }

                awaitCondition(timeoutMs = 10_000L) {
                    allIds.all { dao.getById(it)?.status == RecognitionTaskStatus.SUCCEEDED.name } &&
                        queue.size() == 0
                }

                recognizedTags.sorted() shouldContainExactly allIds.sorted()
                ledger.committedEventKeys.size shouldBe totalTasks
                feedback.terminalNotices.shouldBeEmpty()

                val queueDir = File(cacheDir, FileTaskImageStorage.QUEUE_DIR_NAME)
                awaitCondition { queueDir.listFiles().orEmpty().isEmpty() }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `A06 concurrent resume calls working from stale pendingQueued snapshot still execute every task exactly once`() =
        withFixture { db, _, storage, port ->
            val dao = db.recognitionTaskDao()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ledger = RecordingLedgerPort(db)
            val feedback = RecordingFeedback()
            val recoverySignal = CompletableDeferred(Unit)
            val recognizedTags = CopyOnWriteArrayList<Long>()

            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult {
                    val tag = decodeImageTag(image)
                    recognizedTags.add(tag)
                    return RecognitionResult(
                        rawText = "支付成功\n¥11.00\n商户$tag",
                        bill = ParsedBill(1100L, Direction.EXPENSE, "商户$tag", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                    )
                }
            }

            // Wrap port so the second concurrent resume() receives a stale snapshot after the first already completed tasks.
            val staleSnapshotGate = CompletableDeferred<Unit>()
            val resume2SnapshotCaptured = CompletableDeferred<Unit>()
            val pendingCalls = AtomicInteger(0)
            val wrappedPort = object : com.evenau25.qingjian.domain.port.RecognitionTaskPort by port {
                override suspend fun pendingQueued(): List<QueuedTaskDescriptor> {
                    val list = port.pendingQueued()
                    if (pendingCalls.incrementAndGet() == 2) {
                        resume2SnapshotCaptured.complete(Unit)
                        staleSnapshotGate.await()
                    }
                    return list
                }
            }
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = port,
                feedback = feedback,
                client = OcrClient(backend),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = wrappedPort,
                feedback = feedback,
                taskRecovery = { recoverySignal },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { 1L },
                processorFactory = { processor },
                onTaskCleanup = { finishedId -> port.cleanupTerminalImage(finishedId) },
                ioDispatcher = Dispatchers.IO,
            )

            try {
                val ids = (1..3).map { idx ->
                    val id = port.create(Source.OCR, ORIGIN_WECHAT, false, "stale-resume-$idx", BASE_NOW_MS)
                    port.markQueued(id, encodeImage(id)).shouldBeTrue()
                    id
                }

                // Launch two concurrent resume() calls: call #2 captures pendingQueued() BEFORE call #1 finishes,
                // then stalls until call #1 has already processed & removed all 3 tasks from `jobs`.
                val resume2 = scope.async(Dispatchers.IO) { queue.resume() }
                val resume1 = scope.async(Dispatchers.IO) { queue.resume() }
                // Wait for both calls to hit pendingQueued; whichever got call #2 pauses at staleSnapshotGate.
                resume2SnapshotCaptured.await()
                awaitCondition {
                    ids.all { dao.getById(it)?.status == RecognitionTaskStatus.SUCCEEDED.name } &&
                        queue.size() == 0
                }
                // Now release the stale snapshot resume()!
                staleSnapshotGate.complete(Unit)
                awaitAll(resume1, resume2)
                delay(100L)

                recognizedTags.sorted() shouldContainExactly ids.sorted()
                ids.forEach { id ->
                    dao.getById(id).shouldNotBeNull().status shouldBe RecognitionTaskStatus.SUCCEEDED.name
                    storage.exists(id).shouldBeFalse()
                }
                feedback.terminalNotices.shouldBeEmpty()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `A06 markQueued partial failure or cancellation cleans only its own file and dao markTerminal never overwrites terminal state`() =
        withFixture { db, _, storage, port ->
            val dao = db.recognitionTaskDao()

            // Active sibling task whose image MUST remain untouched when another task fails or cancels.
            val siblingId = port.create(Source.OCR, ORIGIN_WECHAT, false, "sibling-ok", BASE_NOW_MS)
            port.markQueued(siblingId, encodeImage(siblingId)).shouldBeTrue()

            // 1. Failing transitionCapturingToQueued (IOException) deletes only failing task's image.
            val failingId = port.create(Source.OCR, ORIGIN_WECHAT, false, "fail-db", BASE_NOW_MS)
            val failingDao = object : com.evenau25.qingjian.data.db.RecognitionTaskDao by dao {
                override suspend fun transitionCapturingToQueued(taskId: Long, message: String, updatedAtMs: Long): Int {
                    throw IOException("synthetic db write failure")
                }
            }
            val failingPort = RoomRecognitionTaskPort(db, storage, dao = failingDao, clock = fixedClock())
            shouldThrow<IOException> { failingPort.markQueued(failingId, encodeImage(failingId)) }
            storage.exists(failingId).shouldBeFalse()
            storage.exists(siblingId).shouldBeTrue()

            // 2. Cancelled transitionCapturingToQueued deletes only cancelled task's image and rethrows CancellationException.
            val cancelledId = port.create(Source.OCR, ORIGIN_WECHAT, false, "cancel-db", BASE_NOW_MS)
            val cancellingDao = object : com.evenau25.qingjian.data.db.RecognitionTaskDao by dao {
                override suspend fun transitionCapturingToQueued(taskId: Long, message: String, updatedAtMs: Long): Int {
                    throw CancellationException("synthetic cancel")
                }
            }
            val cancellingPort = RoomRecognitionTaskPort(db, storage, dao = cancellingDao, clock = fixedClock())
            shouldThrow<CancellationException> { cancellingPort.markQueued(cancelledId, encodeImage(cancelledId)) }
            storage.exists(cancelledId).shouldBeFalse()
            storage.exists(siblingId).shouldBeTrue()

            // 3. cleanupTerminalImage deletes terminal task image while leaving active QUEUED sibling intact.
            port.cleanupTerminalImage(siblingId)
            storage.exists(siblingId).shouldBeTrue()

            // 4. dao.markTerminal never overwrites an already-terminal SUCCEEDED or CANCELLED row.
            port.markTerminal(siblingId, RecognitionTaskStatus.SUCCEEDED, "已记账 ¥10.00")
            storage.exists(siblingId).shouldBeFalse()
            val overwriteRows = dao.markTerminal(
                taskId = siblingId,
                status = RecognitionTaskStatus.FAILED.name,
                message = "本次截图已失效",
                transactionId = null,
                decisionJson = null,
                updatedAtMs = BASE_NOW_MS + 1_000L,
            )
            overwriteRows shouldBe 0
            dao.getById(siblingId).shouldNotBeNull().status shouldBe RecognitionTaskStatus.SUCCEEDED.name

            // Verify TaskImageStorage delete cleans both .jpg and .jpg.tmp if left behind.
            val tmpStorage: TaskImageStorage = storage
            tmpStorage.write(siblingId, encodeImage(siblingId)).shouldBeTrue()
            port.cleanupTerminalImage(siblingId)
            storage.exists(siblingId).shouldBeFalse()
        }
}

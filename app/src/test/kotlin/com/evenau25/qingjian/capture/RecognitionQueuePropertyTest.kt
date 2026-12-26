/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.yield
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Stateful property-based tests for [PaymentRecognitionQueue] covering `BUG-ROOT-11`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecognitionQueuePropertyTest {

    private sealed interface QueueOp {
        data class EnqueueAuto(val pkg: String) : QueueOp
        data object CompleteNext : QueueOp
        data class CancelAuto(val pkg: String?) : QueueOp
        data object CancelAll : QueueOp
        data object Step : QueueOp
    }

    private data class TaskRow(
        val descriptor: QueuedTaskDescriptor,
        var status: RecognitionTaskStatus,
        val image: ByteArray,
    )

    private class FakeTaskPort(
        private val eventLog: MutableList<String>,
        private val cancelledIds: MutableSet<Long>,
    ) : RecognitionTaskPort {
        private val lock = Any()
        private val seq = AtomicLong(1L)
        val rows = LinkedHashMap<Long, TaskRow>()

        override suspend fun create(
            source: Source,
            origin: String,
            allowIncome: Boolean,
            paymentIdentity: String?,
            livePaymentAtMs: Long?,
        ): Long = synchronized(lock) {
            val id = seq.getAndIncrement()
            rows[id] = TaskRow(
                descriptor = QueuedTaskDescriptor(id, source, origin, allowIncome, paymentIdentity, livePaymentAtMs, 1_760_000_000_000L),
                status = RecognitionTaskStatus.CAPTURING,
                image = ByteArray(0),
            )
            id
        }

        override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = synchronized(lock) {
            val row = rows[taskId] ?: return@synchronized false
            if (row.status != RecognitionTaskStatus.CAPTURING) return@synchronized false
            rows[taskId] = row.copy(status = RecognitionTaskStatus.QUEUED, image = jpegBytes)
            true
        }

        override suspend fun markRecognizing(taskId: Long) {
            synchronized(lock) {
                rows[taskId]?.let { if (!it.status.isTerminal) it.status = RecognitionTaskStatus.RECOGNIZING }
            }
        }

        override suspend fun markPendingOverlay(taskId: Long, message: String) {
            synchronized(lock) {
                rows[taskId]?.let { if (!it.status.isTerminal) it.status = RecognitionTaskStatus.PENDING_OVERLAY }
            }
        }

        override suspend fun markTerminal(
            taskId: Long,
            status: RecognitionTaskStatus,
            message: String,
            transactionId: Long?,
            decisionJson: String?,
        ) {
            synchronized(lock) {
                if (status == RecognitionTaskStatus.CANCELLED) {
                    cancelledIds.add(taskId)
                    eventLog.add("MARK_CANCELLED:$taskId")
                }
                val row = rows[taskId] ?: return@synchronized
                if (row.status == RecognitionTaskStatus.CANCELLED && status != RecognitionTaskStatus.CANCELLED) {
                    eventLog.add("OVERWRITE_CANCELLED:$taskId:$status")
                }
                row.status = status
            }
        }

        override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = synchronized(lock) {
            rows.values.filter { it.status == RecognitionTaskStatus.QUEUED }.map { it.descriptor }
        }

        override suspend fun readImage(taskId: Long): ByteArray? = synchronized(lock) {
            rows[taskId]?.image
        }

        override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
    }

    private class FakeLedgerPort : CaptureLedgerPort {
        private val txSeq = AtomicLong(1L)
        private val events = Collections.synchronizedSet(HashSet<String>())
        val persistedEventKeys = Collections.synchronizedList(ArrayList<String>())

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
            candidate.eventKey?.let(persistedEventKeys::add)
            return CaptureIngestResult.Saved(
                CapturedTxSummary(
                    transactionId = id,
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

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = true
    }

    private object NoOpFeedback : CaptureFeedbackPort {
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
        override fun showTerminalNotice(message: String) = Unit
        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    @Test
    fun queueMarksCancelledBeforeCancelAndNeverPersistsCancelledBills() = runBugProperty(
        bugId = "BUG-ROOT-11",
        testName = "queueMarksCancelledBeforeCancelAndNeverPersistsCancelledBills",
    ) { config ->
        val pkgs = listOf(PaymentApps.WECHAT, PaymentApps.ALIPAY, PaymentApps.MEITUAN)
        val pkgArb = Arb.element(pkgs)
        val opArb: Arb<QueueOp> = Arb.choice(
            pkgArb.map { QueueOp.EnqueueAuto(it) },
            Arb.element(QueueOp.CompleteNext),
            Arb.boolean().map { specific -> QueueOp.CancelAuto(if (specific) PaymentApps.WECHAT else null) },
            Arb.element(QueueOp.CancelAll),
            Arb.element(QueueOp.Step),
        )
        val opsArb = Arb.list(opArb, 1..40).withEdgecases(
            listOf(
                QueueOp.EnqueueAuto(PaymentApps.WECHAT),
                QueueOp.Step,
                QueueOp.CancelAuto(PaymentApps.WECHAT),
            ),
            List(12) { QueueOp.EnqueueAuto(PaymentApps.ALIPAY) } + QueueOp.CancelAll,
            listOf(
                QueueOp.EnqueueAuto(PaymentApps.MEITUAN),
                QueueOp.Step,
                QueueOp.CancelAuto(null),
            ),
        )

        checkAll(config, opsArb) { ops ->
            LocalOcrResultCache.clear()
            val dispatcher = StandardTestDispatcher()
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            val eventLog = Collections.synchronizedList(ArrayList<String>())
            val cancelledIds = Collections.synchronizedSet(HashSet<Long>())
            val taskPort = FakeTaskPort(eventLog, cancelledIds)
            val ledger = FakeLedgerPort()
            val gates = Collections.synchronizedMap(LinkedHashMap<Long, CompletableDeferred<Unit>>())
            val recovery = CompletableDeferred(Unit)
            val settings = CaptureSettingsSnapshot(
                autoBookkeepingEnabled = true,
                enabledPaymentApps = PaymentApps.allPackageNames,
                overlayEnabled = false,
                overlayCountdownSec = 0,
            )

            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult = recognizeWithContext(
                    image, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin, false, null,
                )

                override suspend fun recognizeWithContext(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                    automatic: Boolean,
                    taskId: Long?,
                ): RecognitionResult {
                    val gate = taskId?.let { synchronized(gates) { gates[it] } }
                    try {
                        gate?.await()
                        if (!stillAllowed()) throw CancellationException("not allowed")
                        yield()
                        return RecognitionResult(
                            rawText = "支付成功\n¥19.90\n青禾面馆",
                            bill = ParsedBill(
                                amountCents = 1990L,
                                direction = Direction.EXPENSE,
                                merchant = "青禾面馆",
                                category = "餐饮美食",
                                occurredAt = 1_760_000_000_000L,
                                transactionId = null,
                                reliable = true,
                                reason = "ok",
                                timeExplicit = true,
                            ),
                        )
                    } catch (c: CancellationException) {
                        if (taskId != null) eventLog.add("JOB_CANCELLED:$taskId")
                        throw c
                    }
                }
            }
            val ocrClient = OcrClient(backend)
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = taskPort,
                feedback = NoOpFeedback,
                client = ocrClient,
                settingsProvider = { settings },
                runtimeScope = scope,
                nowMs = { 1_760_000_000_000L },
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = taskPort,
                feedback = NoOpFeedback,
                taskRecovery = { recovery },
                settingsProvider = { settings },
                hasCapturePermission = { true },
                autoGeneration = { 1L },
                processorFactory = { processor },
                ioDispatcher = dispatcher,
            )

            val taskKeyById = HashMap<Long, String>()

            try {
                for (op in ops) {
                    when (op) {
                        is QueueOp.EnqueueAuto -> {
                            val origin = "payment_auto:${op.pkg}"
                            val id = taskPort.create(Source.OCR, origin, false, null, null)
                            val key = "ev-$id"
                            val desc = QueuedTaskDescriptor(id, Source.OCR, origin, false, key, null, 1_760_000_000_000L)
                            taskPort.rows[id] = TaskRow(desc, RecognitionTaskStatus.QUEUED, byteArrayOf(1, 2, 3))
                            taskKeyById[id] = key
                            gates[id] = CompletableDeferred()
                            val accepted = queue.enqueue(desc)
                            queue.size() shouldBeLessThanOrEqual PaymentRecognitionQueue.MAX_PENDING
                            if (!accepted) {
                                queue.size() shouldBe PaymentRecognitionQueue.MAX_PENDING
                            }
                        }

                        QueueOp.CompleteNext -> {
                            synchronized(gates) {
                                gates.entries.firstOrNull { (id, d) ->
                                    id !in cancelledIds && !d.isCompleted
                                }?.value?.complete(Unit)
                            }
                            dispatcher.scheduler.runCurrent()
                        }

                        is QueueOp.CancelAuto -> {
                            val job = scope.launch(dispatcher) { queue.cancelAutomatic(op.pkg) }
                            dispatcher.scheduler.runCurrent()
                            job.isCompleted.shouldBeTrue()
                            val remaining = taskPort.pendingQueued().filter {
                                it.origin.startsWith("payment_auto:") &&
                                    (op.pkg == null || it.origin == "payment_auto:${op.pkg}")
                            }
                            remaining.isEmpty().shouldBeTrue()
                        }

                        QueueOp.CancelAll -> {
                            val job = scope.launch(dispatcher) { queue.cancelAll() }
                            dispatcher.scheduler.runCurrent()
                            job.isCompleted.shouldBeTrue()
                            taskPort.pendingQueued().isEmpty().shouldBeTrue()
                        }

                        QueueOp.Step -> {
                            dispatcher.scheduler.runCurrent()
                        }
                    }
                    queue.size() shouldBeLessThanOrEqual PaymentRecognitionQueue.MAX_PENDING
                }

                // Release any remaining uncancelled gates and settle
                synchronized(gates) { gates.values.forEach { it.complete(Unit) } }
                dispatcher.scheduler.advanceUntilIdle()

                // Verify MARK_CANCELLED happened strictly before JOB_CANCELLED for every cancelled running task
                for (id in cancelledIds) {
                    val markIdx = eventLog.indexOf("MARK_CANCELLED:$id")
                    val jobIdx = eventLog.indexOf("JOB_CANCELLED:$id")
                    if (markIdx >= 0 && jobIdx >= 0) {
                        (markIdx < jobIdx).shouldBeTrue()
                    }
                    val key = taskKeyById[id]
                    if (key != null) {
                        (key in ledger.persistedEventKeys).shouldBeFalse()
                    }
                    taskPort.rows[id]?.status shouldBe RecognitionTaskStatus.CANCELLED
                }
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }
    }

    @Test
    fun `BUG-005 cold-start resume awaits taskRecovery and re-enqueues surviving queued tasks`() = runBugProperty(
        bugId = "BUG-005",
        testName = "cold_start_resume_awaits_task_recovery_and_re_enqueues",
        iterations = 1,
    ) { _ ->
        LocalOcrResultCache.clear()
        val dispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val taskPort = FakeTaskPort(Collections.synchronizedList(ArrayList()), Collections.synchronizedSet(HashSet()))
        val ledger = FakeLedgerPort()
        val recovery = CompletableDeferred<Unit>()
        val settings = CaptureSettingsSnapshot(
            autoBookkeepingEnabled = true,
            enabledPaymentApps = PaymentApps.allPackageNames,
            overlayEnabled = false,
            overlayCountdownSec = 0,
        )
        val recognizedCount = AtomicLong(0L)
        val backend = object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
            ): RecognitionResult {
                recognizedCount.incrementAndGet()
                return RecognitionResult(
                    rawText = "支付成功\n¥12.50\n测试商户",
                    bill = ParsedBill(1250L, Direction.EXPENSE, "测试商户", "餐饮美食", 1_760_000_000_000L, null, true, "ok", true),
                )
            }
        }
        val processor = CaptureProcessor(
            ledger = ledger,
            tasks = taskPort,
            feedback = NoOpFeedback,
            client = OcrClient(backend),
            settingsProvider = { settings },
            runtimeScope = scope,
            nowMs = { 1_760_000_000_000L },
        )
        val queue = PaymentRecognitionQueue(scope, taskPort, NoOpFeedback, { recovery }, { settings }, { true }, { 1L }, { processor }, ioDispatcher = dispatcher)
        try {
            val origin = "payment_auto:${PaymentApps.WECHAT}"
            val id = taskPort.create(Source.OCR, origin, false, "surviving-1", null)
            val desc = QueuedTaskDescriptor(id, Source.OCR, origin, false, "surviving-1", null, 1_760_000_000_000L)
            taskPort.rows[id] = TaskRow(desc, RecognitionTaskStatus.QUEUED, byteArrayOf(1, 2, 3))

            // Non-waiting resume while recovery is in-flight does not start prematurely.
            val nonWaiting = scope.launch(dispatcher) { queue.resume(awaitRecovery = false) }
            dispatcher.scheduler.runCurrent()
            nonWaiting.isCompleted.shouldBeTrue()
            recognizedCount.get() shouldBe 0L

            // Waiting cold-start resume suspends until taskRecovery finishes, then re-enqueues & runs surviving tasks.
            val coldStartResume = scope.launch(dispatcher) { queue.resume(awaitRecovery = true) }
            dispatcher.scheduler.runCurrent()
            coldStartResume.isCompleted.shouldBeFalse()
            recognizedCount.get() shouldBe 0L

            recovery.complete(Unit)
            dispatcher.scheduler.advanceUntilIdle()
            coldStartResume.isCompleted.shouldBeTrue()
            recognizedCount.get() shouldBe 1L

            // Cancelled recovery must never resume queued tasks.
            val cancelledRecovery = CompletableDeferred<Unit>().apply { cancel() }
            val cancelledQueue = PaymentRecognitionQueue(scope, taskPort, NoOpFeedback, { cancelledRecovery }, { settings }, { true }, { 1L }, { processor }, ioDispatcher = dispatcher)
            val id2 = taskPort.create(Source.OCR, origin, false, "surviving-2", null)
            taskPort.rows[id2] = TaskRow(desc.copy(taskId = id2, paymentIdentity = "surviving-2"), RecognitionTaskStatus.QUEUED, byteArrayOf(1, 2, 3))
            val cancelledResume = scope.launch(dispatcher) { cancelledQueue.resume(awaitRecovery = true) }
            dispatcher.scheduler.advanceUntilIdle()
            cancelledResume.isCompleted.shouldBeTrue()
            recognizedCount.get() shouldBe 1L
        } finally {
            scope.cancel()
            LocalOcrResultCache.clear()
        }
    }
}

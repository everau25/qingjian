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
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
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
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression tests for `REG-01` ([CaptureProcessor.dispatchPendingOverlay] exception & cancellation guards):
 * - Non-cancellation exceptions in `onCommit` / `onDismiss` MUST NOT escape `runtimeScope`, MUST mark
 *   the recognition task terminal (`FAILED`), emit failure feedback, and still invoke `onStateChanged()`.
 * - Secondary failures inside `tasks.markTerminal` MUST NOT prevent failure feedback or `onStateChanged()`.
 * - [CancellationException] thrown in `onCommit` / `onDismiss` MUST propagate normally (cancelling the
 *   settlement job without being swallowed as a failure).
 */
class CaptureProcessorOverlayFailureTest {

    private data class OverlayCall(
        val taskId: Long,
        val candidate: PendingCaptureCandidate,
        val onCommit: (CaptureUserOverrides?) -> Unit,
        val onDismiss: () -> Unit,
        val onHandoffToFullEdit: () -> Unit,
    )

    private data class TerminalCall(
        val taskId: Long,
        val status: RecognitionTaskStatus,
        val message: String,
    )

    private class RecordingFeedback : CaptureFeedbackPort {
        val overlayCalls = CopyOnWriteArrayList<OverlayCall>()
        val terminalNotices = CopyOnWriteArrayList<String>()

        override fun showLoading(taskId: Long, message: String) = Unit

        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) {
            overlayCalls += OverlayCall(taskId, candidate, onCommit, onDismiss, onHandoffToFullEdit)
        }

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit

        override fun showTerminalNotice(message: String) {
            terminalNotices += message
        }

        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private class ConfigurableLedgerPort(
        private val onCommitAction: suspend (PendingCaptureCandidate, CaptureUserOverrides?) -> CaptureIngestResult = { cand, _ ->
            CaptureIngestResult.Saved(
                CapturedTxSummary(
                    transactionId = 100L,
                    uid = "tx-100",
                    type = cand.type,
                    amountCents = cand.amountCents,
                    merchant = cand.merchant,
                    categoryName = cand.categoryName,
                    accountName = cand.accountName,
                    occurredAtMs = cand.occurredAtMs,
                    reviewState = cand.reviewState,
                    createdAtMs = cand.occurredAtMs,
                ),
            )
        },
        private val onDismissAction: suspend (String?, Long) -> Unit = { _, _ -> },
    ) : CaptureLedgerPort {
        override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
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
                amountCents = bill.amountCents ?: 2850L,
                categoryId = 1L,
                categoryName = "餐饮美食",
                accountId = 1L,
                accountName = "微信零钱",
                merchant = bill.merchant.ifBlank { "瑞幸咖啡" },
                note = "",
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = TransactionReviewState.POSTED,
            ),
        )

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult = onCommitAction(candidate, overrides)

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) {
            onDismissAction(eventKey, receivedAtMs)
        }

        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = true
    }

    private class RecordingTaskPort(
        private val failMarkTerminal: Boolean = false,
    ) : RecognitionTaskPort {
        val terminalCalls = CopyOnWriteArrayList<TerminalCall>()
        val terminalSignal = CompletableDeferred<TerminalCall>()

        override suspend fun create(
            source: Source,
            origin: String,
            allowIncome: Boolean,
            paymentIdentity: String?,
            livePaymentAtMs: Long?,
        ): Long = 1L

        override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = true
        override suspend fun markRecognizing(taskId: Long) = Unit
        override suspend fun markPendingOverlay(taskId: Long, message: String) = Unit

        override suspend fun markTerminal(
            taskId: Long,
            status: RecognitionTaskStatus,
            message: String,
            transactionId: Long?,
            decisionJson: String?,
        ) {
            if (failMarkTerminal) throw IllegalStateException("secondary db error")
            val call = TerminalCall(taskId, status, message)
            terminalCalls += call
            terminalSignal.complete(call)
        }

        override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
        override suspend fun readImage(taskId: Long): ByteArray? = null
        override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
    }

    private fun stubOcrClient(): OcrClient = OcrClient(
        object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray,
                onPrepared: (ByteArray) -> Unit,
                stillAllowed: () -> Boolean,
                livePaymentAt: Long?,
                expenseOnly: Boolean,
                origin: String,
            ): RecognitionResult = RecognitionResult(
                rawText = "支付成功\n¥28.50\n瑞幸咖啡",
                bill = ParsedBill(
                    amountCents = 2850L,
                    direction = Direction.EXPENSE,
                    merchant = "瑞幸咖啡",
                    category = "餐饮美食",
                    occurredAt = 1_760_000_000_000L,
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                ),
            )
        },
    )

    private fun sampleDescriptor(taskId: Long = 11L): QueuedTaskDescriptor = QueuedTaskDescriptor(
        taskId = taskId,
        source = Source.OCR,
        origin = "payment_auto:${PaymentApps.WECHAT}",
        allowIncome = false,
        paymentIdentity = "ev-$taskId",
        livePaymentAtMs = 1_760_000_000_000L,
        createdAtMs = 1_760_000_000_000L,
    )

    private fun sampleBankNotification(): ParsedBankNotification = ParsedBankNotification(
        packageName = "cmb.pb",
        bankId = "cmb",
        bankName = "招商银行",
        channelKey = "bank:cmb",
        cardTail = "1234",
        cardKind = BankCardKind.DEBIT,
        direction = Direction.EXPENSE,
        amountCents = 2850L,
        merchant = "瑞幸咖啡",
        occurredAtMs = 1_760_000_000_000L,
        timeExplicit = true,
        eventIdentity = "bank-ev-1",
        rawTitle = "招商银行动账通知",
        rawBody = "尾号1234借记卡支出28.50元",
    )

    @Test
    fun `REG-01 onCommit DomainValidationException marks task failed, emits notice, updates state, and never crashes`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val uncaught = CopyOnWriteArrayList<Throwable>()
            val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            val feedback = RecordingFeedback()
            val tasks = RecordingTaskPort()
            val diagnosticsEvents = CopyOnWriteArrayList<Triple<String, String, String>>()
            val stateChangedAfterOverlay = AtomicReference<CompletableDeferred<Unit>?>(null)
            val stateChangedCount = AtomicInteger(0)
            val ledger = ConfigurableLedgerPort(
                onCommitAction = { _, _ -> throw DomainValidationException("退款必须与原支出属于同一账本") },
            )
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
                runtimeScope = scope,
                diagnostics = CaptureDiagnosticSink { cat, stage, outcome, _ -> diagnosticsEvents += Triple(cat, stage, outcome) },
                onStateChanged = {
                    stateChangedCount.incrementAndGet()
                    stateChangedAfterOverlay.get()?.complete(Unit)
                },
                nowMs = { 1_760_000_000_000L },
            )
            try {
                processor.processPrepared(byteArrayOf(1, 2), sampleDescriptor(11L), allowed = { true })
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                val call = feedback.overlayCalls.single()

                val settledStateChanged = CompletableDeferred<Unit>()
                stateChangedAfterOverlay.set(settledStateChanged)
                call.onCommit(null)

                withTimeout(3_000L) {
                    tasks.terminalSignal.await()
                    settledStateChanged.await()
                }

                uncaught.shouldBeEmpty()
                tasks.terminalCalls shouldBe listOf(TerminalCall(11L, RecognitionTaskStatus.FAILED, "退款必须与原支出属于同一账本"))
                feedback.terminalNotices shouldBe listOf("退款必须与原支出属于同一账本")
                diagnosticsEvents shouldBe listOf(Triple("capture", "overlay_commit", "failed"))
                stateChangedCount.get() shouldBe 2 // once for PENDING_OVERLAY, once after settlement
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `REG-01 onCommit generic exception uses safe fallback message and survives secondary markTerminal failure`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val uncaught = CopyOnWriteArrayList<Throwable>()
            val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            val feedback = RecordingFeedback()
            val tasks = RecordingTaskPort(failMarkTerminal = true)
            val stateChangedAfterOverlay = AtomicReference<CompletableDeferred<Unit>?>(null)
            val ledger = ConfigurableLedgerPort(
                onCommitAction = { _, _ -> throw RuntimeException("SQLite error /internal/path") },
            )
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
                runtimeScope = scope,
                onStateChanged = { stateChangedAfterOverlay.get()?.complete(Unit) },
                nowMs = { 1_760_000_000_000L },
            )
            try {
                processor.processPrepared(byteArrayOf(1, 2), sampleDescriptor(12L), allowed = { true })
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                val call = feedback.overlayCalls.single()

                val settledStateChanged = CompletableDeferred<Unit>()
                stateChangedAfterOverlay.set(settledStateChanged)
                call.onCommit(null)

                withTimeout(3_000L) { settledStateChanged.await() }

                uncaught.shouldBeEmpty()
                feedback.terminalNotices shouldBe listOf(CaptureProcessor.COMMIT_FAILED_MESSAGE)
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `REG-01 bank overlay onCommit exception emits notice and updates state without touching task port`(): Unit =
        runBlocking {
            val uncaught = CopyOnWriteArrayList<Throwable>()
            val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            val feedback = RecordingFeedback()
            val tasks = RecordingTaskPort()
            val settledStateChanged = CompletableDeferred<Unit>()
            val ledger = ConfigurableLedgerPort(
                onCommitAction = { _, _ -> throw IllegalStateException("db busy") },
            )
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
                runtimeScope = scope,
                onStateChanged = { settledStateChanged.complete(Unit) },
                nowMs = { 1_760_000_000_000L },
            )
            try {
                processor.processBankNotification(sampleBankNotification())
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                val call = feedback.overlayCalls.single()
                call.onCommit(null)

                withTimeout(3_000L) { settledStateChanged.await() }

                uncaught.shouldBeEmpty()
                tasks.terminalCalls.shouldBeEmpty()
                feedback.terminalNotices shouldBe listOf(CaptureProcessor.COMMIT_FAILED_MESSAGE)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `REG-01 onDismiss non-cancellation exception marks task failed, emits notice, updates state, and never crashes`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val uncaught = CopyOnWriteArrayList<Throwable>()
            val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            val feedback = RecordingFeedback()
            val tasks = RecordingTaskPort()
            val diagnosticsEvents = CopyOnWriteArrayList<Triple<String, String, String>>()
            val stateChangedAfterOverlay = AtomicReference<CompletableDeferred<Unit>?>(null)
            val stateChangedCount = AtomicInteger(0)
            val ledger = ConfigurableLedgerPort(
                onDismissAction = { _, _ -> throw IllegalStateException("disk full") },
            )
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
                runtimeScope = scope,
                diagnostics = CaptureDiagnosticSink { cat, stage, outcome, _ -> diagnosticsEvents += Triple(cat, stage, outcome) },
                onStateChanged = {
                    stateChangedCount.incrementAndGet()
                    stateChangedAfterOverlay.get()?.complete(Unit)
                },
                nowMs = { 1_760_000_000_000L },
            )
            try {
                processor.processPrepared(byteArrayOf(3, 4), sampleDescriptor(13L), allowed = { true })
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                val call = feedback.overlayCalls.single()

                val settledStateChanged = CompletableDeferred<Unit>()
                stateChangedAfterOverlay.set(settledStateChanged)
                call.onDismiss()

                withTimeout(3_000L) {
                    tasks.terminalSignal.await()
                    settledStateChanged.await()
                }

                uncaught.shouldBeEmpty()
                tasks.terminalCalls shouldBe listOf(TerminalCall(13L, RecognitionTaskStatus.FAILED, CaptureProcessor.DISMISS_FAILED_MESSAGE))
                feedback.terminalNotices shouldBe listOf(CaptureProcessor.DISMISS_FAILED_MESSAGE)
                diagnosticsEvents shouldBe listOf(Triple("capture", "overlay_dismiss", "failed"))
                stateChangedCount.get() shouldBe 2
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `REG-01 CancellationException in onCommit and onDismiss propagates normally without marking failed`(): Unit =
        runBlocking {
            for (testCommit in listOf(true, false)) {
                LocalOcrResultCache.clear()
                val uncaught = CopyOnWriteArrayList<Throwable>()
                val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
                val feedback = RecordingFeedback()
                val tasks = RecordingTaskPort()
                val launchedJob = CompletableDeferred<Job>()
                val ledger = ConfigurableLedgerPort(
                    onCommitAction = { _, _ ->
                        launchedJob.complete(currentCoroutineContext()[Job]!!)
                        throw CancellationException("commit cancelled")
                    },
                    onDismissAction = { _, _ ->
                        launchedJob.complete(currentCoroutineContext()[Job]!!)
                        throw CancellationException("dismiss cancelled")
                    },
                )
                val processor = CaptureProcessor(
                    ledger = ledger,
                    tasks = tasks,
                    feedback = feedback,
                    client = stubOcrClient(),
                    settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
                    runtimeScope = scope,
                    onStateChanged = {
                        // Even if observer throws in finally, CancellationException must not be masked.
                        if (launchedJob.isCompleted) throw IllegalStateException("observer glitch")
                    },
                    nowMs = { 1_760_000_000_000L },
                )
                try {
                    processor.processPrepared(byteArrayOf(5, 6), sampleDescriptor(if (testCommit) 14L else 15L), allowed = { true })
                        .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                    val call = feedback.overlayCalls.single()
                    if (testCommit) call.onCommit(null) else call.onDismiss()

                    val childJob = withTimeout(3_000L) { launchedJob.await() }
                    withTimeout(3_000L) { childJob.join() }

                    childJob.isCancelled.shouldBeTrue()
                    uncaught.shouldBeEmpty()
                    tasks.terminalCalls.shouldBeEmpty()
                    feedback.terminalNotices.shouldBeEmpty()
                } finally {
                    scope.cancel()
                    LocalOcrResultCache.clear()
                }
            }
        }

    @Test
    fun `REG-01 happy path onCommit invokes onStateChanged once after settlement`(): Unit = runBlocking {
        LocalOcrResultCache.clear()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val feedback = RecordingFeedback()
        val tasks = RecordingTaskPort()
        val stateChangedAfterOverlay = AtomicReference<CompletableDeferred<Unit>?>(null)
        val stateChangedCount = AtomicInteger(0)
        val processor = CaptureProcessor(
            ledger = ConfigurableLedgerPort(),
            tasks = tasks,
            feedback = feedback,
            client = stubOcrClient(),
            settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
            runtimeScope = scope,
            onStateChanged = {
                stateChangedCount.incrementAndGet()
                stateChangedAfterOverlay.get()?.complete(Unit)
            },
            nowMs = { 1_760_000_000_000L },
        )
        try {
            processor.processPrepared(byteArrayOf(7, 8), sampleDescriptor(16L), allowed = { true })
                .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
            val call = feedback.overlayCalls.single()

            val settledStateChanged = CompletableDeferred<Unit>()
            stateChangedAfterOverlay.set(settledStateChanged)
            call.onCommit(null)

            withTimeout(3_000L) {
                tasks.terminalSignal.await()
                settledStateChanged.await()
            }

            tasks.terminalCalls.single().status shouldBe RecognitionTaskStatus.SUCCEEDED
            stateChangedCount.get() shouldBe 2 // once for PENDING_OVERLAY, once for settlement
        } finally {
            scope.cancel()
            LocalOcrResultCache.clear()
        }
    }
}

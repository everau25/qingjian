/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureFullEditHandoff
import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.FullEditHandoffCoordinator
import com.evenau25.qingjian.capture.PendingOverlayDedupCoordinator
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.DataOpenResult
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.diag.PiiScrubber
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.toTransactionSource
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.DiagnosticRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** In-process handoff payload from the floating overlay "完整编辑" action (never placed in Intent extras). */
data class CaptureAddPrefill(
    val type: TransactionKind,
    val amountCents: Long,
    val ledgerId: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val occurredAtMs: Long,
    val reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    val source: TransactionSource = TransactionSource.OCR,
    val origin: String = "",
    val externalTxId: String? = null,
    val externalRefundId: String? = null,
    val timeExplicit: Boolean = true,
    val identities: List<TransactionIdentity> = emptyList(),
    val discountCents: Long = 0L,
    val captureHandoff: CaptureFullEditHandoff? = null,
)

internal fun buildCaptureAddPrefill(
    candidate: PendingCaptureCandidate,
    overrides: CaptureUserOverrides?,
    captureHandoff: CaptureFullEditHandoff? = null,
): CaptureAddPrefill {
    val effectiveType = overrides?.type ?: candidate.type
    val effectiveRefundOfId = candidate.refundOfId.takeIf { effectiveType == TransactionKind.REFUND }
    val isRefund = effectiveType == TransactionKind.REFUND
    return CaptureAddPrefill(
        type = effectiveType,
        amountCents = overrides?.amountCents ?: candidate.amountCents,
        ledgerId = candidate.ledgerId,
        categoryId = overrides?.categoryId ?: candidate.categoryId.takeIf { effectiveType == candidate.type },
        accountId = overrides?.accountId ?: candidate.accountId,
        refundOfId = effectiveRefundOfId,
        merchant = overrides?.merchant ?: candidate.merchant,
        note = overrides?.note ?: candidate.note,
        occurredAtMs = candidate.occurredAtMs,
        reviewState = if (effectiveRefundOfId != null) candidate.reviewState else TransactionReviewState.POSTED,
        source = candidate.capture.source.toTransactionSource(),
        origin = candidate.capture.origin,
        externalTxId = candidate.bill.transactionId,
        externalRefundId = candidate.externalRefundId.takeIf { isRefund },
        timeExplicit = candidate.timeExplicit,
        identities = if (isRefund) emptyList() else candidate.identities,
        discountCents = if (effectiveType == TransactionKind.EXPENSE) {
            (overrides?.discountCents ?: candidate.discountCents).coerceAtLeast(0L)
        } else {
            0L
        },
        captureHandoff = captureHandoff,
    )
}

internal fun createAppDiagnosticSink(
    applicationScope: CoroutineScope,
    clock: ClockPort,
    diagnosticRepository: DiagnosticRepositoryPort,
    onFallbackLog: (String, Throwable) -> Unit,
): CaptureDiagnosticSink = CaptureDiagnosticSink { category, stage, outcome, detailJson ->
    applicationScope.launch(Dispatchers.IO) {
        try {
            diagnosticRepository.append(
                DiagnosticEvent(
                    atMs = clock.nowMillis(),
                    channel = category,
                    stage = stage,
                    outcome = outcome,
                    detailsJson = detailJson,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Throwable) {
            onFallbackLog("diag_append/$stage ${formatSanitizedErrorJson(error)}", error)
        }
    }
}

internal fun createAppFullEditHandoffCoordinator(
    host: CaptureRuntimeHost,
    pendingOverlayDedup: PendingOverlayDedupCoordinator,
    clock: ClockPort,
    readyDataProvider: () -> QingJianDataLayer?,
    launchFullEditActivity: (Long) -> Boolean,
): FullEditHandoffCoordinator = FullEditHandoffCoordinator(
    pendingOverlayDedup = pendingOverlayDedup,
    runtimeScope = host.applicationScope,
    ledgerProvider = { host.captureLedger },
    tasksProvider = { host.recognitionTasks },
    commitFullEdit = { draft, ctx -> readyDataProvider()?.capturePipelineUseCase?.commitFullEditHandoff(draft, ctx) },
    absorbFollowUp = { txId, ctx, cap, bill, key ->
        readyDataProvider()?.capturePipelineUseCase?.absorbFullEditFollowUp(txId, ctx, cap, bill, key)
    },
    launchFullEditActivity = launchFullEditActivity,
    replayFollowUp = { fu, parentSaved, allowAttach ->
        CaptureProcessor(host).replayDeferredFollowUp(fu, parentSaved, allowAttach)
    },
    onStateChanged = host::onCaptureStateChanged,
    nowMs = clock::nowMillis,
    zoneId = clock::zoneId,
)

/** Escapes characters for compact single-line diagnostic JSON string values. */
private fun escapeDiagJsonString(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code >= 0x20) append(ch)
        }
    }
}

/** Builds a strictly Zero-PII JSON object describing an unexpected background failure. */
internal fun formatSanitizedErrorJson(error: Throwable, stage: String? = null): String {
    val type = PiiScrubber.scrub(
        input = error.javaClass.simpleName.ifBlank { "Throwable" },
        redactCjk = true,
        maxLength = 64,
    )
    val summary = PiiScrubber.scrub(
        input = error.message.orEmpty(),
        redactCjk = true,
        maxLength = 160,
    )
    val stagePart = stage?.takeIf { it.isNotBlank() }?.let { raw ->
        val safeStage = PiiScrubber.scrub(raw, redactCjk = true, maxLength = 48)
        """"stage":"${escapeDiagJsonString(safeStage)}","""
    }.orEmpty()
    return """{$stagePart"errorType":"${escapeDiagJsonString(type)}","summary":"${escapeDiagJsonString(summary)}"}"""
}

/**
 * Runs startup task recovery while guaranteeing [recoverySignal] (and any [previousSignal]
 * handed over from pre-open startup) always settles without deadlock:
 * - Completes both signals normally once [block] finishes (or throws a non-cancellation error,
 *   which is logged by callers via [runGuardedStep]).
 * - Cancels both signals and rethrows on [CancellationException].
 */
internal suspend inline fun runTaskRecoveryGate(
    recoverySignal: CompletableDeferred<Unit>,
    previousSignal: CompletableDeferred<Unit>? = null,
    block: suspend () -> Unit,
) {
    try {
        block()
        recoverySignal.complete(Unit)
        previousSignal?.complete(Unit)
    } catch (ce: CancellationException) {
        recoverySignal.cancel(ce)
        previousSignal?.cancel(ce)
        throw ce
    } finally {
        if (!recoverySignal.isCompleted) recoverySignal.complete(Unit)
        if (previousSignal != null && !previousSignal.isCompleted) previousSignal.complete(Unit)
    }
}

/**
 * Awaits startup [recovery] before creating a new capture task.
 * Returns `false` if [recovery] itself was cancelled, rethrows caller [CancellationException],
 * and never deadlocks if [recovery] completed exceptionally with a non-cancellation failure.
 */
internal suspend fun awaitTaskRecoveryGate(recovery: Deferred<Unit>): Boolean {
    return try {
        recovery.await()
        !recovery.isCancelled
    } catch (ce: CancellationException) {
        if (recovery.isCancelled) false else throw ce
    } catch (_: Throwable) {
        // Non-cancellation failure (completeExceptionally with non-CancellationException):
        // do not deadlock or permanently block new captures.
        true
    }
}

/**
 * Executes a background startup/maintenance step without silently swallowing exceptions:
 * - Always rethrows [CancellationException].
 * - Records a Zero-PII diagnostic event into [diagnostics] on any other [Throwable].
 * - Falls back to [onFallbackLog] if recording into [diagnostics] itself throws.
 */
internal suspend inline fun runGuardedStep(
    diagnostics: CaptureDiagnosticSink,
    category: String,
    stage: String,
    onFallbackLog: (String, Throwable) -> Unit = { _, _ -> },
    block: suspend () -> Unit,
) {
    try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (error: Throwable) {
        val detail = formatSanitizedErrorJson(error)
        try {
            diagnostics.recordEvent(category, stage, "error", detail)
        } catch (diagCancel: CancellationException) {
            throw diagCancel
        } catch (diagError: Throwable) {
            onFallbackLog("[$category/$stage] $detail", diagError)
        }
    }
}

/**
 * Thread-safe state machine reconciling foreground Activity resume with asynchronous Room DB open
 * so cold-start `tryAutoHealOnResume()` is never dropped when `MainActivity.onResume()` runs
 * before `QingJianDataLayer.openGuarded` finishes, while preventing background-only cold starts
 * (Boot/Watchdog/Recurring receivers) from issuing foreground-only FGS starts.
 */
internal class ColdStartAutoHealCoordinator {
    private val lock = Any()
    private var databaseReady: Boolean = false
    private var pendingOnReady: Boolean = false
    private val resumedInstances = LinkedHashSet<Long>()

    fun onActivityResumed(instanceId: Long): Boolean = synchronized(lock) {
        resumedInstances.add(instanceId)
        if (databaseReady) {
            pendingOnReady = false
            true
        } else {
            pendingOnReady = true
            false
        }
    }

    fun onActivityPaused(instanceId: Long) = synchronized(lock) {
        resumedInstances.remove(instanceId)
        if (resumedInstances.isEmpty()) {
            pendingOnReady = false
        }
    }

    fun onDatabaseReady(): Boolean = synchronized(lock) {
        databaseReady = true
        if (resumedInstances.isNotEmpty() && pendingOnReady) {
            pendingOnReady = false
            true
        } else {
            false
        }
    }
}

/**
 * Pure coroutine coordinator serializing asynchronous database open & retry attempts.
 * Keeps `_state` at [DataOpenResult.Opening] while an open attempt is in flight, exposes
 * [awaitSettled] for cold-started receivers/services, and prevents overlapping retries via [Mutex].
 */
internal class AsyncDatabaseOpenCoordinator<T : Any>(
    private val openAction: suspend () -> T,
    private val isOpening: (T) -> Boolean,
    private val isRetryableFailure: (T) -> Boolean,
    private val openingState: T,
    private val onUnexpectedException: (Exception) -> T,
    private val onSuccess: (T) -> Unit = {},
) {
    private val openMutex = Mutex()
    private val _state = MutableStateFlow(openingState)
    val state: StateFlow<T> = _state.asStateFlow()

    suspend fun openOrRetry(forceRetry: Boolean = false): T = openMutex.withLock {
        val current = _state.value
        if (!isOpening(current) && !isRetryableFailure(current)) {
            return@withLock current
        }
        if (isRetryableFailure(current) && !forceRetry) {
            return@withLock current
        }
        _state.value = openingState
        val outcome = try {
            openAction()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onUnexpectedException(error)
        }
        if (!isOpening(outcome) && !isRetryableFailure(outcome)) {
            onSuccess(outcome)
        }
        _state.value = outcome
        outcome
    }

    suspend fun awaitSettled(): T = state.first { !isOpening(it) }

    companion object {
        fun forDataOpen(
            openAction: suspend () -> DataOpenResult,
            onReady: (DataOpenResult.Ready) -> Unit = {},
        ): AsyncDatabaseOpenCoordinator<DataOpenResult> = AsyncDatabaseOpenCoordinator(
            openAction = openAction,
            isOpening = { it is DataOpenResult.Opening },
            isRetryableFailure = { it is DataOpenResult.BackupFailed },
            openingState = DataOpenResult.Opening,
            onUnexpectedException = { error ->
                DataOpenResult.BackupFailed(
                    reason = "打开账本数据库失败（${error.javaClass.simpleName}），原数据未受影响，请检查存储后重试。",
                )
            },
            onSuccess = { outcome ->
                if (outcome is DataOpenResult.Ready) onReady(outcome)
            },
        )
    }
}

/** Thread-safe live-delegating wrapper so ports wired in `onCreate()` switch atomically once DB opens. */
internal class LiveCaptureLedgerPort(
    private val delegateProvider: () -> CaptureLedgerPort,
) : CaptureLedgerPort {
    override suspend fun hasCaptureEvent(eventKey: String): Boolean = delegateProvider().hasCaptureEvent(eventKey)
    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) =
        delegateProvider().rememberCaptureEvent(eventKey, receivedAtMs)
    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long, expectedGeneration: Long) =
        delegateProvider().rememberCaptureEvent(eventKey, receivedAtMs, expectedGeneration)
    override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = delegateProvider().findSummary(transactionId)
    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome = delegateProvider().prepareCandidate(capture, bill, eventKey, requireReview)
    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
        expectedGeneration: Long,
    ): CapturePrepOutcome = delegateProvider().prepareCandidate(capture, bill, eventKey, requireReview, expectedGeneration)
    override suspend fun commitCandidate(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
    ): CaptureIngestResult = delegateProvider().commitCandidate(candidate, overrides)
    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) =
        delegateProvider().dismissCandidate(eventKey, receivedAtMs)
    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long, expectedGeneration: Long) =
        delegateProvider().dismissCandidate(eventKey, receivedAtMs, expectedGeneration)
    override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean =
        delegateProvider().undoTransaction(transactionId, expectedUid)
}

/** Thread-safe live-delegating wrapper for [RecognitionTaskPort] before and after async DB open. */
internal class LiveRecognitionTaskPort(
    private val delegateProvider: () -> RecognitionTaskPort,
) : RecognitionTaskPort {
    override suspend fun create(
        source: Source,
        origin: String,
        allowIncome: Boolean,
        paymentIdentity: String?,
        livePaymentAtMs: Long?,
    ): Long = delegateProvider().create(source, origin, allowIncome, paymentIdentity, livePaymentAtMs)
    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean =
        delegateProvider().markQueued(taskId, jpegBytes)
    override suspend fun markRecognizing(taskId: Long) = delegateProvider().markRecognizing(taskId)
    override suspend fun markPendingOverlay(taskId: Long, message: String) =
        delegateProvider().markPendingOverlay(taskId, message)
    override suspend fun markTerminal(
        taskId: Long,
        status: RecognitionTaskStatus,
        message: String,
        transactionId: Long?,
        decisionJson: String?,
    ) = delegateProvider().markTerminal(taskId, status, message, transactionId, decisionJson)
    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = delegateProvider().pendingQueued()
    override suspend fun readImage(taskId: Long): ByteArray? = delegateProvider().readImage(taskId)
    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) =
        delegateProvider().recoverInterrupted(sessionMinTaskId)
    override suspend fun snapshotNonTerminalTaskIdsForRestore(): Set<Long> =
        delegateProvider().snapshotNonTerminalTaskIdsForRestore()
    override suspend fun recoverInterruptedAfterRestoreRollback(
        activeRestoredTaskIds: Set<Long>,
        candidateTaskIds: Set<Long>?,
    ) = delegateProvider().recoverInterruptedAfterRestoreRollback(activeRestoredTaskIds, candidateTaskIds)
}

internal object DisabledCaptureLedgerPort : CaptureLedgerPort {
    override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
    override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null
    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome = CapturePrepOutcome.Skipped(CaptureProcessor.DATABASE_UNAVAILABLE_MESSAGE)
    override suspend fun commitCandidate(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
    ): CaptureIngestResult = CaptureIngestResult.Skipped(CaptureProcessor.DATABASE_UNAVAILABLE_MESSAGE)
    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
    override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
}

internal object DisabledRecognitionTaskPort : RecognitionTaskPort {
    override suspend fun create(
        source: Source,
        origin: String,
        allowIncome: Boolean,
        paymentIdentity: String?,
        livePaymentAtMs: Long?,
    ): Long = -1L
    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = false
    override suspend fun markRecognizing(taskId: Long) = Unit
    override suspend fun markPendingOverlay(taskId: Long, message: String) = Unit
    override suspend fun markTerminal(
        taskId: Long,
        status: RecognitionTaskStatus,
        message: String,
        transactionId: Long?,
        decisionJson: String?,
    ) = Unit
    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
    override suspend fun readImage(taskId: Long): ByteArray? = null
    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
}

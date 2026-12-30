/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** Outcome produced by [CaptureProcessor.processPrepared] / [CaptureProcessor.processBankNotification]. */
sealed class CaptureProcessOutcome {
    data class Finalized(val result: CaptureIngestResult) : CaptureProcessOutcome()
    data class PendingOverlay(val candidate: PendingCaptureCandidate) : CaptureProcessOutcome()
    data object DuplicateBeforeModel : CaptureProcessOutcome()
    data object Ignored : CaptureProcessOutcome()
    data class Skipped(val reason: String) : CaptureProcessOutcome()
}

/**
 * Shared local two-phase capture pipeline connecting [OcrClient], [CapturePrivacy],
 * [CaptureLedgerPort], and [CaptureFeedbackPort].
 *
 * Phase 1 (`prepareCandidate`) is read-only (except safe generic-merchant enrichment on an existing
 * cross-app duplicate). When the floating overlay is enabled (`overlayEnabled == true`, including
 * manual mode `countdownSec == 0`), the candidate is handed to [CaptureFeedbackPort.showPendingOverlay]
 * and Phase 2 (`commitCandidate`) executes only on user confirmation or countdown expiry; otherwise
 * it commits immediately.
 */
class CaptureProcessor(
    private val ledger: CaptureLedgerPort,
    private val tasks: RecognitionTaskPort,
    private val feedback: CaptureFeedbackPort,
    private val client: OcrClient,
    private val settingsProvider: () -> CaptureSettingsSnapshot,
    private val runtimeScope: CoroutineScope,
    private val diagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink.NoOp,
    private val onStateChanged: () -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val zoneId: () -> ZoneId = { ZoneId.systemDefault() },
    private val isDatabaseAvailable: () -> Boolean = { true },
    private val pendingOverlayDedup: PendingOverlayDedupCoordinator = PendingOverlayDedupCoordinator(),
    private val fullEditHandoff: FullEditHandoffCoordinator? = null,
    private val captureGeneration: () -> Long = { 0L },
    private val isCapturePaused: () -> Boolean = { false },
    private val onTrackSettlementJob: (Job) -> Unit = {},
) {
    constructor(host: CaptureRuntimeHost) : this(
        ledger = host.captureLedger, tasks = host.recognitionTasks, feedback = host.captureFeedback,
        client = host.ocrClient, settingsProvider = host::settingsSnapshot, runtimeScope = host.applicationScope,
        diagnostics = host.diagnostics, onStateChanged = host::onCaptureStateChanged,
        isDatabaseAvailable = { host.isDatabaseAvailable },
        pendingOverlayDedup = host.pendingOverlayDedup ?: PendingOverlayDedupCoordinator(),
        fullEditHandoff = host.fullEditHandoff,
        captureGeneration = host::captureGeneration,
        isCapturePaused = host::isCapturePausedForRestore,
        onTrackSettlementJob = host::trackCaptureSettlementJob,
    )

    private fun isGenerationStale(expectedGen: Long): Boolean = isCapturePaused() || captureGeneration() != expectedGen

    private fun isRestoreSkipped(reason: String, expectedGen: Long): Boolean =
        reason == CaptureGenerationPort.RESTORE_FENCE_MESSAGE || isGenerationStale(expectedGen)

    /**
     * Direct offline ingestion path for Pure-Root UID-0 bank notifications (zero screenshot/OCR).
     * Silently merges into an already-booked screen transaction within 120s without spamming UI,
     * and shows normal floating confirm card / Live Update when acting as a standalone fallback.
     */
    suspend fun processBankNotification(
        parsed: ParsedBankNotification,
        allowed: () -> Boolean = { true },
        expectedGeneration: Long = captureGeneration(),
    ): CaptureProcessOutcome {
        if (!isDatabaseAvailable()) return CaptureProcessOutcome.Skipped(DATABASE_UNAVAILABLE_MESSAGE)
        if (isGenerationStale(expectedGeneration)) return CaptureProcessOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
        if (!allowed()) return CaptureProcessOutcome.Skipped(NOTIFY_DISABLED_MESSAGE)
        val now = nowMs()
        val identity = parsed.eventIdentity
        if (ledger.hasCaptureEvent(identity)) {
            return CaptureProcessOutcome.DuplicateBeforeModel
        }
        val capture = parsed.toCapture(receivedAtMs = now)
        val bill = parsed.toParsedBill()
        val decisionMeta = CaptureNoticeFormatter.buildDecisionJson(
            bill.reliable, bill.amountCents != null, bill.direction != null, bill.timeExplicit,
        )
        return when (val prep = ledger.prepareCandidate(capture, bill, identity, false, expectedGeneration)) {
            CapturePrepOutcome.Ignored -> CaptureProcessOutcome.Ignored
            is CapturePrepOutcome.Skipped -> CaptureProcessOutcome.Skipped(prep.reason)
            is CapturePrepOutcome.DuplicateSkipped -> {
                if (isGenerationStale(expectedGeneration)) return CaptureProcessOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                val msg = CaptureNoticeFormatter.formatPrepDuplicateMessage(prep, now, zoneId())
                CaptureNoticeFormatter.recordNotificationTerminalTask(
                    tasks, capture.origin, parsed.direction == Direction.INCOME, identity, bill.occurredAt,
                    RecognitionTaskStatus.DUPLICATE, msg, prep.existing.transactionId, decisionMeta,
                )
                if (!prep.silentMerge) feedback.showTerminalNotice(msg)
                onStateChanged()
                CaptureProcessOutcome.Finalized(CaptureNoticeFormatter.toDuplicateIngestResult(prep))
            }
            is CapturePrepOutcome.Ready -> {
                if (isGenerationStale(expectedGeneration)) return CaptureProcessOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                handleReadyCandidate(null, prep.candidate, decisionMeta, requireReview = false)
            }
        }
    }

    suspend fun processPrepared(
        image: ByteArray, task: QueuedTaskDescriptor, allowed: () -> Boolean,
    ): CaptureProcessOutcome = processPrepared(image, task, captureGeneration(), allowed)

    suspend fun processPrepared(
        image: ByteArray, task: QueuedTaskDescriptor, expectedGeneration: Long, allowed: () -> Boolean,
    ): CaptureProcessOutcome {
        require(task.source == Source.OCR || task.source == Source.IMAGE) { "Unsupported capture source: ${task.source}" }
        val taskId = task.taskId.takeIf { it > 0L }
        val automatic = task.origin.startsWith("payment_auto:")
        val originPkg = task.origin.substringAfter(':', task.origin)
        fun stillValid(): Boolean = allowed() && !isGenerationStale(expectedGeneration)

        return try {
            val identity = task.paymentIdentity
            if (identity != null && ledger.hasCaptureEvent(identity)) {
                if (!stillValid()) throw CancellationException("识别已停止")
                val now = nowMs()
                ledger.rememberCaptureEvent(identity, now, expectedGeneration)
                val msg = duplicateTaskMessage(null, nowMs = now, zone = zoneId())
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DUPLICATE, msg) }
                feedback.showTerminalNotice(msg)
                onStateChanged()
                return CaptureProcessOutcome.DuplicateBeforeModel
            }

            taskId?.let { tasks.markRecognizing(it) }
            val recognized = client.recognizePrepared(
                image = image, stillAllowed = ::stillValid, livePaymentAt = task.livePaymentAtMs,
                expenseOnly = automatic && !task.allowIncome, origin = task.origin, automatic = automatic, taskId = taskId,
            )
            currentCoroutineContext().ensureActive()
            if (!stillValid()) throw CancellationException("识别已停止")

            val rawLines = recognized.rawText.lines()
            if (CapturePrivacy.sensitive(PaymentPage(originPkg, 0, "", rawLines, editable = false))) {
                val msg = "支付验证页，暂不记账"
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, msg) }
                onStateChanged()
                return CaptureProcessOutcome.Skipped(msg)
            }

            val rejection = recognized.skipReason
                ?: recognized.bill?.takeIf { it.refund != null && it.amountCents == 0L }
                    ?.let { "已全额退款，不予记账" }
            if (rejection != null) {
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, rejection) }
                feedback.showTerminalNotice(rejection)
                onStateChanged()
                return CaptureProcessOutcome.Skipped(rejection)
            }

            val bill = recognized.bill
            if (bill == null) {
                val msg = NO_BILL_MESSAGE
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.NO_BILL, msg) }
                feedback.showTerminalNotice(msg)
                onStateChanged()
                return CaptureProcessOutcome.Ignored
            }

            val now = nowMs()
            val capture = Capture(task.source, task.origin, recognized.rawText, receivedAt = now)
            val decisionMeta = CaptureNoticeFormatter.buildDecisionJson(
                bill.reliable, bill.amountCents != null, bill.direction != null, bill.timeExplicit,
            )
            when (val prep = ledger.prepareCandidate(capture, bill, identity, !bill.reliable, expectedGeneration)) {
                CapturePrepOutcome.Ignored -> {
                    taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.NO_BILL, NO_BILL_MESSAGE, decisionJson = decisionMeta) }
                    feedback.showTerminalNotice(NO_BILL_MESSAGE)
                    onStateChanged()
                    CaptureProcessOutcome.Ignored
                }

                is CapturePrepOutcome.Skipped -> {
                    if (!isRestoreSkipped(prep.reason, expectedGeneration)) {
                        taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, prep.reason, decisionJson = decisionMeta) }
                        feedback.showTerminalNotice(prep.reason)
                        onStateChanged()
                    }
                    CaptureProcessOutcome.Skipped(prep.reason)
                }

                is CapturePrepOutcome.DuplicateSkipped -> {
                    if (isGenerationStale(expectedGeneration)) return CaptureProcessOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                    val msg = CaptureNoticeFormatter.formatPrepDuplicateMessage(prep, now, zoneId())
                    taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DUPLICATE, msg, prep.existing.transactionId, decisionMeta) }
                    if (!prep.silentMerge) feedback.showTerminalNotice(msg)
                    onStateChanged()
                    CaptureProcessOutcome.Finalized(CaptureNoticeFormatter.toDuplicateIngestResult(prep))
                }

                is CapturePrepOutcome.Ready -> {
                    if (!stillValid()) throw CancellationException("识别已停止")
                    handleReadyCandidate(taskId, prep.candidate, decisionMeta, requireReview = !bill.reliable)
                }
            }
        } catch (cancelled: CancellationException) {
            taskId?.let { id ->
                LocalOcrResultCache.remove(id)
                if (!isGenerationStale(expectedGeneration)) {
                    withContext(NonCancellable) {
                        runSuspendCatching { tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, "识别已停止，未新增账单") }
                    }
                }
            }
            onStateChanged()
            throw cancelled
        } catch (error: Exception) {
            taskId?.let { id ->
                LocalOcrResultCache.remove(id)
                if (!isGenerationStale(expectedGeneration)) {
                    val msg = (error as? RecognitionException)?.userMessage ?: "识别失败，请换一张清晰截图重试"
                    runSuspendCatching { tasks.markTerminal(id, RecognitionTaskStatus.FAILED, msg) }
                }
            }
            diagnostics.recordEvent(
                category = "model",
                stage = "local",
                outcome = "failed",
                detailJson = buildJsonObject { put("errorType", error.javaClass.simpleName) }.toString(),
            )
            onStateChanged()
            throw error
        } finally {
            taskId?.let { id -> LocalOcrResultCache.remove(id) }
        }
    }

    private suspend fun handleReadyCandidate(
        taskId: Long?, candidate: PendingCaptureCandidate, decisionMeta: String,
        requireReview: Boolean, allowPendingDedup: Boolean = true, commitOnDisplayFailure: Boolean = true,
    ): CaptureProcessOutcome {
        val settings = settingsProvider()
        val followUp = DeferredOverlayFollowUp(
            taskId, candidate.capture, candidate.bill, candidate.eventKey, requireReview, decisionMeta,
            captureGeneration = candidate.captureGeneration,
        )
        if (!settings.overlayEnabled) {
            if (allowPendingDedup) {
                val attached = pendingOverlayDedup.tryAttachToPending(candidate, followUp, nowMs(), ::handleExpiredHandoffsAsync)
                if (attached != null) {
                    taskId?.let { tasks.markPendingOverlay(it, "等待关联账单确认") }
                    onStateChanged()
                    return CaptureProcessOutcome.PendingOverlay(attached.matchedCandidate)
                }
            }
            return CaptureProcessOutcome.Finalized(commitAndFinalize(taskId, candidate, null, decisionMeta))
        }
        val countdown = settings.overlayCountdownSec.coerceAtLeast(0)
        val display = OverlayDisplayMetadata(taskId, countdown, decisionMeta, requireReview)
        if (!allowPendingDedup) {
            val standaloneToken = pendingOverlayDedup.registerStandaloneOverlay(candidate, display, nowMs())
            dispatchPendingOverlay(taskId, candidate, countdown, decisionMeta, standaloneToken, commitOnDisplayFailure)
            return CaptureProcessOutcome.PendingOverlay(candidate)
        }
        return when (val claim = pendingOverlayDedup.claimOrDefer(candidate, followUp, nowMs(), display = display, onExpiredHandoffs = ::handleExpiredHandoffsAsync)) {
            is OverlayClaimDecision.Claimed -> {
                dispatchPendingOverlay(taskId, candidate, countdown, decisionMeta, claim.token, commitOnDisplayFailure)
                CaptureProcessOutcome.PendingOverlay(candidate)
            }
            is OverlayClaimDecision.AttachedToPending -> {
                taskId?.let { tasks.markPendingOverlay(it, "等待关联账单确认") }
                onStateChanged()
                CaptureProcessOutcome.PendingOverlay(claim.matchedCandidate)
            }
            is OverlayClaimDecision.SuppressedByDismissed -> {
                ledger.dismissCandidate(candidate.eventKey, candidate.capture.receivedAt, candidate.captureGeneration)
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DISMISSED, "关联账单已忽略，未记账", decisionJson = decisionMeta) }
                onStateChanged()
                CaptureProcessOutcome.Ignored
            }
            OverlayClaimDecision.ReCheckCommitted -> replayFollowUp(followUp, parentSaved = false, allowAttach = false, commitOnDisplayFailure = commitOnDisplayFailure)
        }
    }

    private suspend fun dispatchPendingOverlay(
        taskId: Long?, candidate: PendingCaptureCandidate, countdownSec: Int, decisionMeta: String,
        pendingToken: Long?, commitOnDisplayFailure: Boolean = true,
    ) {
        if (taskId != null) {
            tasks.markPendingOverlay(taskId, "待确认 ¥${Money.display(candidate.amountCents)}")
            onStateChanged()
        }
        val settled = AtomicBoolean(false)
        val validTaskId = taskId?.takeIf { it > 0L }
        feedback.showPendingOverlayWithFullEdit(
            taskId = taskId ?: 0L, candidate = candidate, countdownSec = countdownSec,
            onCommit = { overrides ->
                if (!settled.compareAndSet(false, true)) return@showPendingOverlayWithFullEdit
                launchOverlaySettlement(validTaskId, isCommit = true, decisionMeta = decisionMeta, pendingToken = pendingToken, commitOnDisplayFailure = commitOnDisplayFailure) {
                    val committed = commitAndFinalize(validTaskId, candidate, overrides, decisionMeta, notifyStateChanged = false)
                    val followUps = pendingToken?.let { tok ->
                        if (committed is CaptureIngestResult.Saved || committed is CaptureIngestResult.DuplicateSkipped) {
                            pendingOverlayDedup.finishCommitted(tok, nowMs())
                        } else {
                            pendingOverlayDedup.finishFailedCommit(tok)
                        }
                    }.orEmpty()
                    followUps.forEach { replayFollowUp(it, parentSaved = committed is CaptureIngestResult.Saved, allowAttach = false, commitOnDisplayFailure = commitOnDisplayFailure) }
                }
            },
            onDismiss = {
                if (!settled.compareAndSet(false, true)) return@showPendingOverlayWithFullEdit
                launchOverlaySettlement(validTaskId, isCommit = false, decisionMeta = decisionMeta, pendingToken = pendingToken, commitOnDisplayFailure = commitOnDisplayFailure) {
                    ledger.dismissCandidate(candidate.eventKey, candidate.capture.receivedAt, candidate.captureGeneration)
                    validTaskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DISMISSED, "已忽略，未记账", decisionJson = decisionMeta) }
                    feedback.showTerminalNotice("已忽略，未记账")
                    settleFollowUps(pendingToken?.let { pendingOverlayDedup.finishDismissed(it, nowMs()) }, dismissedByUser = true, commitOnDisplayFailure = commitOnDisplayFailure)
                }
            },
            onProgrammaticDismiss = {
                if (!settled.compareAndSet(false, true)) return@showPendingOverlayWithFullEdit
                launchOverlaySettlement(validTaskId, isCommit = false, decisionMeta = decisionMeta, pendingToken = pendingToken, commitOnDisplayFailure = commitOnDisplayFailure) {
                    validTaskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DISMISSED, "已关闭悬浮确认卡", decisionJson = decisionMeta) }
                    val stranded = pendingToken?.let { pendingOverlayDedup.finishProgrammaticDismiss(it) }.orEmpty()
                    stranded.forEach { replayFollowUp(it, parentSaved = false, allowAttach = false, commitOnDisplayFailure = commitOnDisplayFailure) }
                }
            },
            onRequestFullEdit = { overrides ->
                if (!settled.compareAndSet(false, true)) return@showPendingOverlayWithFullEdit
                routeOverlayFullEditRequest(
                    fullEditHandoff, pendingOverlayDedup, pendingToken, candidate, overrides,
                    validTaskId, decisionMeta, nowMs,
                ) {
                    launchOverlaySettlement(validTaskId, isCommit = false, decisionMeta = decisionMeta, pendingToken = null, commitOnDisplayFailure = commitOnDisplayFailure) {
                        validTaskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DISMISSED, "已转入完整编辑", decisionJson = decisionMeta) }
                    }
                }
            },
            commitOnDisplayFailure = commitOnDisplayFailure,
            onDisplayFailed = {
                if (settled.compareAndSet(false, true)) {
                    try { onStateChanged() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { }
                }
            },
        )
    }

    internal suspend fun replayDeferredFollowUp(
        fu: DeferredOverlayFollowUp, parentSaved: Boolean, allowAttach: Boolean,
    ): CaptureProcessOutcome = replayFollowUp(fu, parentSaved, allowAttach)

    /** Re-verifies and re-displays stashed pre-restore pending overlays on true rollback without auto-commit on display failure (F03/P0-3). */
    internal suspend fun restoreStashedOverlaysAfterRollback(): Set<Long> = restoreStashedOverlaysAfterRollback(
        pendingOverlayDedup, ledger, tasks, nowMs, captureGeneration(), isCapturePaused,
        { tid, cand, sec, meta, tok -> dispatchPendingOverlay(tid, cand, sec, meta, tok, commitOnDisplayFailure = false) },
        { fu, saved, attach -> replayFollowUp(fu, saved, attach, commitOnDisplayFailure = false) },
    )

    private fun handleExpiredHandoffsAsync(expired: List<ExpiredPendingHandoff>) {
        if (expired.isEmpty()) return
        fullEditHandoff?.let { it.handleExpiredHandoffs(expired); return }
        launchExpiredHandoffsFallback(runtimeScope, expired, ::replayDeferredFollowUp, onStateChanged)
    }

    private suspend fun settleFollowUps(
        followUps: List<DeferredOverlayFollowUp>?, dismissedByUser: Boolean, commitOnDisplayFailure: Boolean = true,
    ) {
        if (followUps.isNullOrEmpty()) return
        pendingOverlayDedup.settleAfterDismissOrHandoff(followUps, dismissedByUser, ledger, tasks) {
            replayFollowUp(it, parentSaved = false, allowAttach = true, commitOnDisplayFailure = commitOnDisplayFailure)
        }
    }

    private suspend fun replayFollowUp(
        fu: DeferredOverlayFollowUp, parentSaved: Boolean, allowAttach: Boolean,
        commitOnDisplayFailure: Boolean = true,
    ): CaptureProcessOutcome = pendingOverlayDedup.replayFollowUp(
        fu = fu, ledger = ledger, tasks = tasks, feedback = feedback,
        nowMs = nowMs(), zone = zoneId(), parentSaved = parentSaved,
    ) { cand -> handleReadyCandidate(fu.taskId, cand, fu.decisionMeta, fu.requireReview, allowPendingDedup = allowAttach, commitOnDisplayFailure = commitOnDisplayFailure) }

    private fun launchOverlaySettlement(
        taskId: Long?, isCommit: Boolean, decisionMeta: String, pendingToken: Long? = null,
        commitOnDisplayFailure: Boolean = true, action: suspend () -> Unit,
    ) {
        val job = runtimeScope.launch(Dispatchers.IO) {
            try {
                action()
            } catch (cancelled: CancellationException) {
                pendingToken?.let { pendingOverlayDedup.finishFailedCommit(it) }
                throw cancelled
            } catch (error: Exception) {
                val stranded = pendingToken?.let { pendingOverlayDedup.finishFailedCommit(it) }.orEmpty()
                if (!isCapturePaused()) {
                    val msg = CaptureNoticeFormatter.overlayFailureMessage(isCommit, error)
                    taskId?.let { id -> CaptureNoticeFormatter.guardOverlayRecovery { tasks.markTerminal(id, RecognitionTaskStatus.FAILED, msg, decisionJson = decisionMeta) } }
                    CaptureNoticeFormatter.guardOverlayRecovery { feedback.showTerminalNotice(msg) }
                    CaptureNoticeFormatter.guardOverlayRecovery {
                        diagnostics.recordEvent(
                            "capture", if (isCommit) "overlay_commit" else "overlay_dismiss", "failed",
                            buildJsonObject { put("errorType", error.javaClass.simpleName) }.toString(),
                        )
                    }
                    stranded.forEach { fu -> CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, parentSaved = false, allowAttach = false, commitOnDisplayFailure = commitOnDisplayFailure) } }
                }
            } finally {
                try { onStateChanged() } catch (_: Exception) { }
            }
        }
        onTrackSettlementJob(job)
    }

    private suspend fun commitAndFinalize(
        taskId: Long?, candidate: PendingCaptureCandidate, overrides: CaptureUserOverrides?,
        decisionMeta: String, notifyStateChanged: Boolean = true,
    ): CaptureIngestResult {
        val result = ledger.commitCandidate(candidate, overrides)
        val shouldNotify = CaptureNoticeFormatter.recordCommitIngestOutcome(
            result, taskId, candidate, decisionMeta, tasks, feedback, nowMs(), zoneId(),
            isStaleGeneration = isGenerationStale(candidate.captureGeneration),
        )
        if (notifyStateChanged && shouldNotify) onStateChanged()
        return result
    }

    companion object {
        const val STALE_DUPLICATE_WINDOW_MS = CaptureNoticeFormatter.STALE_DUPLICATE_WINDOW_MS
        const val STALE_DUPLICATE_MESSAGE = CaptureNoticeFormatter.STALE_DUPLICATE_MESSAGE
        const val FRESH_DUPLICATE_MESSAGE = CaptureNoticeFormatter.FRESH_DUPLICATE_MESSAGE
        const val ENRICHED_DUPLICATE_MESSAGE = CaptureNoticeFormatter.ENRICHED_DUPLICATE_MESSAGE
        const val MERGED_TRANSFER_MESSAGE = CaptureNoticeFormatter.MERGED_TRANSFER_MESSAGE
        const val NO_BILL_MESSAGE = CaptureNoticeFormatter.NO_BILL_MESSAGE
        const val COMMIT_FAILED_MESSAGE = CaptureNoticeFormatter.COMMIT_FAILED_MESSAGE
        const val DISMISS_FAILED_MESSAGE = CaptureNoticeFormatter.DISMISS_FAILED_MESSAGE
        const val DATABASE_UNAVAILABLE_MESSAGE = "数据库不可用"
        const val NOTIFY_DISABLED_MESSAGE = "通知监听已关闭"

        fun isStaleDuplicateRecord(
            receivedAtMs: Long, occurredAtMs: Long,
            nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
        ): Boolean = CaptureNoticeFormatter.isStaleDuplicateRecord(receivedAtMs, occurredAtMs, nowMs, zone)

        fun isStaleDuplicate(
            record: CapturedTxSummary?, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
        ): Boolean = CaptureNoticeFormatter.isStaleDuplicate(record, nowMs, zone)

        fun duplicateTaskMessage(
            record: CapturedTxSummary? = null, enrichedMerchant: String? = null,
            nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
            correctedAmountCents: Long? = null, enrichedDiscountCents: Long? = null,
        ): String = CaptureNoticeFormatter.duplicateTaskMessage(
            record, enrichedMerchant, nowMs, zone, correctedAmountCents, enrichedDiscountCents,
        )
    }
}

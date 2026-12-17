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

import android.graphics.Bitmap
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.StandaloneRefundReceipt
import com.evenau25.qingjian.core.TransactionRejection
import com.evenau25.qingjian.core.bank.ParsedBankNotification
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
import com.evenau25.qingjian.ocr.RecognitionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** Outcome produced by [CaptureProcessor.processPrepared] / [CaptureProcessor.process]. */
sealed class CaptureProcessOutcome {
    data class Finalized(val result: CaptureIngestResult) : CaptureProcessOutcome()
    data class PendingOverlay(val candidate: PendingCaptureCandidate) : CaptureProcessOutcome()
    data object DuplicateBeforeModel : CaptureProcessOutcome()
    data object Ignored : CaptureProcessOutcome()
    data class Skipped(val reason: String) : CaptureProcessOutcome()
}

/**
 * Shared local two-phase capture pipeline connecting [OcrClient], [CapturePrivacy],
 * [TransactionRejection], [StandaloneRefundReceipt], [CaptureLedgerPort], and [CaptureFeedbackPort].
 *
 * Phase 1 (`prepareCandidate`) is read-only (except safe generic-merchant enrichment on an existing
 * cross-app duplicate). When the floating countdown overlay is enabled (`countdownSec > 0`), the
 * candidate is handed to [CaptureFeedbackPort.showPendingOverlay] and Phase 2 (`commitCandidate`)
 * executes only on user confirmation or countdown expiry; otherwise it commits immediately.
 */
class CaptureProcessor(
    private val ledger: CaptureLedgerPort,
    private val tasks: RecognitionTaskPort,
    private val feedback: CaptureFeedbackPort,
    private val client: OcrClient,
    private val settingsProvider: () -> CaptureSettingsSnapshot,
    private val runtimeScope: CoroutineScope,
    private val onDeleteImage: (Long) -> Unit = {},
    private val onRecordHealthSuccess: (CapturedTxSummary, String) -> Unit = { _, _ -> },
    private val diagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink.NoOp,
    private val onStateChanged: () -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val zoneId: () -> ZoneId = { ZoneId.systemDefault() },
) {
    constructor(host: CaptureRuntimeHost) : this(
        ledger = host.captureLedger,
        tasks = host.recognitionTasks,
        feedback = host.captureFeedback,
        client = host.ocrClient,
        settingsProvider = host::settingsSnapshot,
        runtimeScope = host.applicationScope,
        onDeleteImage = { id -> host.taskImageCache.delete(id) },
        onRecordHealthSuccess = { summary, origin -> host.captureHealth.recordSuccess(summary, origin) },
        diagnostics = host.diagnostics,
        onStateChanged = host::onCaptureStateChanged,
    )

    suspend fun process(
        bitmap: Bitmap,
        source: Source,
        origin: String,
        allowIncome: Boolean = false,
        allowed: () -> Boolean = { true },
    ): CaptureProcessOutcome {
        val jpeg = client.prepareScreenshot(bitmap)
        val descriptor = QueuedTaskDescriptor(
            taskId = -1L,
            source = source,
            origin = origin,
            allowIncome = allowIncome,
            paymentIdentity = null,
            livePaymentAtMs = null,
            createdAtMs = nowMs(),
        )
        return processPrepared(jpeg, descriptor, allowed)
    }

    /**
     * Direct offline ingestion path for Pure-Root UID-0 bank notifications (zero screenshot/OCR).
     * Silently merges into an already-booked screen transaction within 120s without spamming UI,
     * and shows normal floating confirm card / Live Update when acting as a standalone fallback.
     */
    suspend fun processBankNotification(
        parsed: ParsedBankNotification,
        allowed: () -> Boolean = { true },
    ): CaptureProcessOutcome {
        if (!allowed()) return CaptureProcessOutcome.Skipped("通知监听已关闭")
        val now = nowMs()
        val identity = parsed.eventIdentity
        if (ledger.hasCaptureEvent(identity)) {
            return CaptureProcessOutcome.DuplicateBeforeModel
        }
        val capture = parsed.toCapture(receivedAtMs = now)
        val bill = parsed.toParsedBill()
        val decisionMeta = buildDecisionJson(bill.reliable, bill.amountCents != null, bill.direction != null, bill.timeExplicit)
        return when (val prep = ledger.prepareCandidate(capture, bill, eventKey = identity, requireReview = false)) {
            CapturePrepOutcome.Ignored -> CaptureProcessOutcome.Ignored
            is CapturePrepOutcome.Skipped -> CaptureProcessOutcome.Skipped(prep.reason)
            is CapturePrepOutcome.DuplicateSkipped -> {
                if (!prep.silentMerge) {
                    val msg = duplicateTaskMessage(prep.existing, prep.enrichedMerchant, now, zoneId())
                    feedback.showTerminalNotice(msg)
                }
                onStateChanged()
                CaptureProcessOutcome.Finalized(
                    CaptureIngestResult.DuplicateSkipped(
                        existing = prep.existing,
                        enrichedMerchant = prep.enrichedMerchant,
                        silentMerge = prep.silentMerge,
                        upgradedAccountName = prep.upgradedAccountName,
                    ),
                )
            }
            is CapturePrepOutcome.Ready -> {
                val settings = settingsProvider()
                val countdown = settings.overlayCountdownSec
                if (settings.overlayEnabled && countdown > 0) {
                    dispatchPendingOverlay(0L, prep.candidate, countdown, decisionMeta)
                    CaptureProcessOutcome.PendingOverlay(prep.candidate)
                } else {
                    val committed = commitAndFinalize(null, prep.candidate, null, decisionMeta)
                    CaptureProcessOutcome.Finalized(committed)
                }
            }
        }
    }

    suspend fun processPrepared(
        image: ByteArray,
        task: QueuedTaskDescriptor,
        allowed: () -> Boolean,
    ): CaptureProcessOutcome {
        require(task.source == Source.OCR || task.source == Source.IMAGE) {
            "Unsupported capture source: ${task.source}"
        }
        val taskId = task.taskId.takeIf { it > 0L }
        val automatic = task.origin.startsWith("payment_auto:")
        val originPkg = task.origin.substringAfter(':', task.origin)
        var awaitingOverlay = false

        return try {
            val identity = task.paymentIdentity
            if (identity != null && ledger.hasCaptureEvent(identity)) {
                if (!allowed()) throw CancellationException("识别已停止")
                val now = nowMs()
                ledger.rememberCaptureEvent(identity, now)
                val msg = duplicateTaskMessage(null, nowMs = now, zone = zoneId())
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DUPLICATE, msg) }
                feedback.showTerminalNotice(msg)
                onStateChanged()
                return CaptureProcessOutcome.DuplicateBeforeModel
            }

            taskId?.let { tasks.markRecognizing(it) }
            val recognized = client.recognizePrepared(
                image = image,
                stillAllowed = allowed,
                livePaymentAt = task.livePaymentAtMs,
                expenseOnly = automatic && !task.allowIncome,
                origin = task.origin,
                automatic = automatic,
                taskId = taskId,
            )
            currentCoroutineContext().ensureActive()
            if (!allowed()) throw CancellationException("识别已停止")

            val rawLines = recognized.rawText.lines()
            if (CapturePrivacy.sensitive(PaymentPage(originPkg, 0, "", rawLines, editable = false))) {
                val msg = "支付验证页，暂不记账"
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, msg) }
                onStateChanged()
                return CaptureProcessOutcome.Skipped(msg)
            }

            val rejection = recognized.skipReason
                ?: TransactionRejection.reason(recognized.rawText, manualCapture = !automatic)
                ?: recognized.rawText.takeIf(StandaloneRefundReceipt::matches)
                    ?.let(StandaloneRefundReceipt::message)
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
            val decisionMeta = buildDecisionJson(bill.reliable, bill.amountCents != null, bill.direction != null, bill.timeExplicit)
            when (val prep = ledger.prepareCandidate(capture, bill, eventKey = identity, requireReview = !bill.reliable)) {
                CapturePrepOutcome.Ignored -> {
                    taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.NO_BILL, NO_BILL_MESSAGE, decisionJson = decisionMeta) }
                    feedback.showTerminalNotice(NO_BILL_MESSAGE)
                    onStateChanged()
                    CaptureProcessOutcome.Ignored
                }

                is CapturePrepOutcome.Skipped -> {
                    taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, prep.reason, decisionJson = decisionMeta) }
                    feedback.showTerminalNotice(prep.reason)
                    onStateChanged()
                    CaptureProcessOutcome.Skipped(prep.reason)
                }

                is CapturePrepOutcome.DuplicateSkipped -> {
                    val msg = duplicateTaskMessage(prep.existing, prep.enrichedMerchant, now, zoneId())
                    taskId?.let {
                        tasks.markTerminal(it, RecognitionTaskStatus.DUPLICATE, msg, prep.existing.transactionId, decisionMeta)
                    }
                    if (!prep.silentMerge) {
                        feedback.showTerminalNotice(msg)
                    }
                    onStateChanged()
                    CaptureProcessOutcome.Finalized(
                        CaptureIngestResult.DuplicateSkipped(
                            existing = prep.existing,
                            enrichedMerchant = prep.enrichedMerchant,
                            silentMerge = prep.silentMerge,
                            upgradedAccountName = prep.upgradedAccountName,
                        ),
                    )
                }

                is CapturePrepOutcome.Ready -> {
                    val settings = settingsProvider()
                    val countdown = settings.overlayCountdownSec
                    if (settings.overlayEnabled && countdown > 0) {
                        awaitingOverlay = true
                        val pendingMsg = "待确认 ¥${Money.display(prep.candidate.amountCents)}"
                        taskId?.let { tasks.markPendingOverlay(it, pendingMsg) }
                        onStateChanged()
                        dispatchPendingOverlay(taskId ?: 0L, prep.candidate, countdown, decisionMeta)
                        CaptureProcessOutcome.PendingOverlay(prep.candidate)
                    } else {
                        val committed = commitAndFinalize(taskId, prep.candidate, null, decisionMeta)
                        CaptureProcessOutcome.Finalized(committed)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            taskId?.let { id ->
                LocalOcrResultCache.remove(id)
                withContext(NonCancellable) {
                    runCatching { tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, "识别已停止，未新增账单") }
                }
                onDeleteImage(id)
            }
            onStateChanged()
            throw cancelled
        } catch (error: Exception) {
            taskId?.let { id ->
                LocalOcrResultCache.remove(id)
                val msg = (error as? RecognitionException)?.userMessage ?: "识别失败，请换一张清晰截图重试"
                runCatching { tasks.markTerminal(id, RecognitionTaskStatus.FAILED, msg) }
                onDeleteImage(id)
            }
            diagnostics.recordEvent(
                category = "model",
                stage = "local",
                outcome = "failed",
                detailJson = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
            )
            onStateChanged()
            throw error
        } finally {
            taskId?.let { id ->
                LocalOcrResultCache.remove(id)
                if (!awaitingOverlay) {
                    onDeleteImage(id)
                }
            }
        }
    }

    private fun dispatchPendingOverlay(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        decisionMeta: String,
    ) {
        val settled = AtomicBoolean(false)
        feedback.showPendingOverlay(
            taskId = taskId,
            candidate = candidate,
            countdownSec = countdownSec,
            onCommit = { overrides ->
                if (!settled.compareAndSet(false, true)) return@showPendingOverlay
                runtimeScope.launch(Dispatchers.IO) {
                    try {
                        commitAndFinalize(taskId.takeIf { it > 0L }, candidate, overrides, decisionMeta)
                    } finally {
                        if (taskId > 0L) onDeleteImage(taskId)
                    }
                }
            },
            onDismiss = {
                if (!settled.compareAndSet(false, true)) return@showPendingOverlay
                runtimeScope.launch(Dispatchers.IO) {
                    try {
                        ledger.dismissCandidate(candidate.eventKey, candidate.capture.receivedAt)
                        if (taskId > 0L) {
                            tasks.markTerminal(taskId, RecognitionTaskStatus.DISMISSED, "已忽略，未记账", decisionJson = decisionMeta)
                        }
                        feedback.showTerminalNotice("已忽略，未记账")
                        onStateChanged()
                    } finally {
                        if (taskId > 0L) onDeleteImage(taskId)
                    }
                }
            },
        )
    }

    private suspend fun commitAndFinalize(
        taskId: Long?,
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        decisionMeta: String,
    ): CaptureIngestResult {
        val result = ledger.commitCandidate(candidate, overrides)
        val now = nowMs()
        when (result) {
            is CaptureIngestResult.Saved -> {
                val summary = result.summary
                val status = if (summary.reviewState == TransactionReviewState.REVIEW) {
                    RecognitionTaskStatus.REVIEW
                } else {
                    RecognitionTaskStatus.SUCCEEDED
                }
                val msg = if (summary.reviewState == TransactionReviewState.REVIEW) {
                    "金额待核对 ¥${Money.display(summary.amountCents)}"
                } else {
                    "已记账 ¥${Money.display(summary.amountCents)}"
                }
                taskId?.let { tasks.markTerminal(it, status, msg, summary.transactionId, decisionMeta) }
                if (PaymentRecognitionQueue.shouldRecordCaptureHealthSuccess(result, msg)) {
                    onRecordHealthSuccess(summary, candidate.capture.origin)
                }
                feedback.showSavedFeedback(result)
            }

            is CaptureIngestResult.DuplicateSkipped -> {
                val msg = duplicateTaskMessage(result.existing, result.enrichedMerchant, now, zoneId())
                taskId?.let {
                    tasks.markTerminal(it, RecognitionTaskStatus.DUPLICATE, msg, result.existing.transactionId, decisionMeta)
                }
                if (!result.silentMerge) {
                    feedback.showTerminalNotice(msg)
                }
            }

            is CaptureIngestResult.Skipped -> {
                taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, result.reason, decisionJson = decisionMeta) }
                feedback.showTerminalNotice(result.reason)
            }
        }
        onStateChanged()
        return result
    }

    companion object {
        const val STALE_DUPLICATE_WINDOW_MS = 2 * 60_000L
        const val STALE_DUPLICATE_MESSAGE = "疑似重复账单，未新增记账"
        const val FRESH_DUPLICATE_MESSAGE = "该笔已记录，未重复记账"
        const val ENRICHED_DUPLICATE_MESSAGE = "已补全商户，未重复记账"
        const val NO_BILL_MESSAGE = "未识别到单笔账单，可换到账单详情页重试"

        /**
         * Distinguishes short same-transaction dedup (`|now - t| <= 2 min` AND same local calendar day)
         * from stale/cross-day duplicate collisions so we never fake a fresh save.
         */
        fun isStaleDuplicateRecord(
            receivedAtMs: Long,
            occurredAtMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): Boolean {
            if (!isWithinAbsoluteWindow(nowMs, receivedAtMs, STALE_DUPLICATE_WINDOW_MS) ||
                !isWithinAbsoluteWindow(nowMs, occurredAtMs, STALE_DUPLICATE_WINDOW_MS)
            ) {
                return true
            }
            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val receivedDay = Instant.ofEpochMilli(receivedAtMs).atZone(zone).toLocalDate()
            val occurredDay = Instant.ofEpochMilli(occurredAtMs).atZone(zone).toLocalDate()
            return receivedDay != today || occurredDay != today
        }

        private fun isWithinAbsoluteWindow(a: Long, b: Long, windowMs: Long): Boolean =
            if (a >= b) (a - b) in 0L..windowMs else (b - a) in 0L..windowMs

        fun isStaleDuplicate(
            record: CapturedTxSummary?,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): Boolean = record == null || isStaleDuplicateRecord(record.createdAtMs, record.occurredAtMs, nowMs, zone)

        /**
         * Returns a concise duplicate-task notice strictly `<= 20` chars that NEVER starts with `"已记账"`.
         */
        fun duplicateTaskMessage(
            record: CapturedTxSummary? = null,
            enrichedMerchant: String? = null,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): String = when {
            !enrichedMerchant.isNullOrBlank() -> ENRICHED_DUPLICATE_MESSAGE
            isStaleDuplicate(record, nowMs, zone) -> STALE_DUPLICATE_MESSAGE
            else -> FRESH_DUPLICATE_MESSAGE
        }

        private fun buildDecisionJson(
            reliable: Boolean,
            hasAmount: Boolean,
            hasDirection: Boolean,
            timeExplicit: Boolean,
        ): String = JSONObject()
            .put("validated", reliable)
            .put("hasAmount", hasAmount)
            .put("hasDirection", hasDirection)
            .put("timeExplicit", timeExplicit)
            .toString()
    }
}

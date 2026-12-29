/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.port

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import java.util.concurrent.atomic.AtomicBoolean

/** Lightweight read-only transaction summary surfaced to overlay, notifications, and dedup feedback. */
data class CapturedTxSummary(
    val transactionId: Long,
    val uid: String,
    val type: TransactionKind,
    val amountCents: Long,
    val merchant: String,
    val categoryName: String,
    val accountName: String,
    val occurredAtMs: Long,
    val reviewState: TransactionReviewState,
    val createdAtMs: Long,
    val origin: String = "",
    val discountCents: Long = 0L,
)

/**
 * Phase-1 prepared candidate held in memory during the deferred-commit countdown overlay.
 * Nothing has been written to `transactions` yet, so swiping up "忽略" leaves the DB untouched.
 */
data class PendingCaptureCandidate(
    val eventKey: String?,
    val capture: Capture,
    val bill: ParsedBill,
    val ledgerId: Long,
    val type: TransactionKind,
    val amountCents: Long,
    val categoryId: Long?,
    val categoryName: String,
    val accountId: Long?,
    val accountName: String,
    val merchant: String,
    val note: String,
    val occurredAtMs: Long,
    val timeExplicit: Boolean,
    val reviewState: TransactionReviewState,
    val refundOfId: Long? = null,
    val externalRefundId: String? = null,
    val duplicateOfId: Long? = null,
    val identities: List<TransactionIdentity> = emptyList(),
    val discountCents: Long = 0L,
)

/** Optional inline quick-edits applied by the user on the floating confirm overlay before commit. */
data class CaptureUserOverrides(
    val type: TransactionKind? = null,
    val categoryId: Long? = null,
    val accountId: Long? = null,
    val merchant: String? = null,
    val note: String? = null,
    val amountCents: Long? = null,
    val confirmPosted: Boolean = true,
    val discountCents: Long? = null,
)

/** Outcome of Phase 1 ([CaptureLedgerPort.prepareCandidate]). */
sealed class CapturePrepOutcome {
    data class Ready(val candidate: PendingCaptureCandidate) : CapturePrepOutcome()

    data class DuplicateSkipped(
        val existing: CapturedTxSummary,
        val enrichedMerchant: String? = null,
        val silentMerge: Boolean = false,
        val upgradedAccountName: String? = null,
        val mergedAsTransfer: Boolean = false,
        val correctedAmountCents: Long? = null,
        val enrichedDiscountCents: Long? = null,
    ) : CapturePrepOutcome()

    data class Skipped(val reason: String) : CapturePrepOutcome()

    data object Ignored : CapturePrepOutcome()
}

/** Outcome of Phase 2 ([CaptureLedgerPort.commitCandidate]). */
sealed class CaptureIngestResult {
    data class Saved(
        val summary: CapturedTxSummary,
        val isRefundDelta: Boolean = false,
    ) : CaptureIngestResult()

    data class DuplicateSkipped(
        val existing: CapturedTxSummary,
        val enrichedMerchant: String? = null,
        val silentMerge: Boolean = false,
        val upgradedAccountName: String? = null,
        val mergedAsTransfer: Boolean = false,
        val correctedAmountCents: Long? = null,
        val enrichedDiscountCents: Long? = null,
    ) : CaptureIngestResult()

    data class Skipped(val reason: String) : CaptureIngestResult()
}

/** Queued recognition task descriptor used by `PaymentRecognitionQueue` without Room coupling. */
data class QueuedTaskDescriptor(
    val taskId: Long,
    val source: Source,
    val origin: String,
    val allowIncome: Boolean,
    val paymentIdentity: String?,
    val livePaymentAtMs: Long?,
    val createdAtMs: Long,
)

/**
 * Connects Pure-Root capture pipeline to Room without coupling `CaptureProcessor` to DAOs or Android Context.
 * Implements the two-phase deferred-commit overlay contract, cross-app dedup enrichment, and atomic undo.
 */
interface CaptureLedgerPort {
    suspend fun hasCaptureEvent(eventKey: String): Boolean

    suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long)

    suspend fun findSummary(transactionId: Long): CapturedTxSummary?

    /**
     * Phase 1 (Read-only dedup + auto-matching for Deferred-Commit Countdown Overlay):
     * Resolves ledger, category, channel account, refund target, cross-app dedup, and [DuplicateDetector].
     * Writes NOTHING to `transactions` (except safe merchant enrichment on an already-recorded
     * generic external payment when cross-app dedup suppresses a duplicate) so swiping up "忽略"
     * leaves ledger balances completely untouched.
     */
    suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome

    /**
     * Phase 2 (Atomic DB transaction): re-checks `capture_events` + scoped identities + cross-app dedup
     * + `DuplicateDetector` under DB lock, inserts `EXPENSE`/`INCOME` or linked `REFUND` (`refundOfId`),
     * updates account `balance_cents` atomically, persists `transaction_identities` + `capture_events`,
     * and returns [CaptureIngestResult.Saved] or [CaptureIngestResult.DuplicateSkipped].
     */
    suspend fun commitCandidate(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides? = null,
    ): CaptureIngestResult

    /** Records `capture_events` ONLY (when user swipes up / taps 忽略) so the same screen won't re-pop. */
    suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long)

    /** Atomic undo for Android 16 Live Update notification "撤销" button (verifies uid + reverses balance). */
    suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean
}

/** Persistence abstraction for queued OCR recognition tasks and ephemeral task JPEGs. */
interface RecognitionTaskPort {
    suspend fun create(
        source: Source,
        origin: String,
        allowIncome: Boolean,
        paymentIdentity: String?,
        livePaymentAtMs: Long?,
    ): Long

    suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean

    suspend fun markRecognizing(taskId: Long)

    suspend fun markPendingOverlay(taskId: Long, message: String)

    suspend fun markTerminal(
        taskId: Long,
        status: RecognitionTaskStatus,
        message: String,
        transactionId: Long? = null,
        decisionJson: String? = null,
    )

    suspend fun pendingQueued(): List<QueuedTaskDescriptor>

    suspend fun readImage(taskId: Long): ByteArray?

    suspend fun recoverInterrupted(sessionMinTaskId: Long?)
}

/**
 * Token-scoped lease representing one screenshot capture's temporary overlay hide request.
 * Callers MUST always call [release] in a `finally` block; [release] is non-suspending,
 * thread-safe, and idempotent so coroutine cancellation or double-release can never leave an
 * overlay stuck hidden or prematurely restore another capture's active hide.
 */
interface ScreenshotHideLease : AutoCloseable {
    /**
     * `true` when an attached confirmation overlay is currently hidden on screen and the caller
     * should wait a brief compositor settle delay before capturing the frame.
     */
    val overlayHidden: Boolean

    fun release()

    override fun close() = release()

    companion object {
        val NO_OP: ScreenshotHideLease = object : ScreenshotHideLease {
            override val overlayHidden: Boolean = false
            override fun release() = Unit
        }
    }
}

private class LegacyScreenshotHideLease(
    private val port: CaptureFeedbackPort,
) : ScreenshotHideLease {
    private val released = AtomicBoolean(false)

    override val overlayHidden: Boolean = true

    override fun release() {
        if (released.compareAndSet(false, true)) {
            port.setOverlayHiddenForScreenshot(false)
        }
    }
}

/** UI feedback port bridging capture pipeline to floating countdown overlay & API 36 Live Update notifications. */
interface CaptureFeedbackPort {
    fun showLoading(taskId: Long, message: String)

    fun showPendingOverlay(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onHandoffToFullEdit: () -> Unit = onDismiss,
    )

    /**
     * Separates explicit user "完整编辑" handoff (carrying any quick-edit overrides) from
     * programmatic overlay teardown ([onProgrammaticDismiss]). Default implementation delegates to
     * [showPendingOverlay] so existing implementations and test fakes stay source-compatible.
     */
    fun showPendingOverlayWithFullEdit(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onProgrammaticDismiss: () -> Unit,
        onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
    ) = showPendingOverlay(
        taskId = taskId,
        candidate = candidate,
        countdownSec = countdownSec,
        onCommit = onCommit,
        onDismiss = onDismiss,
        onHandoffToFullEdit = { onRequestFullEdit(null) },
    )

    fun showSavedFeedback(saved: CaptureIngestResult.Saved)

    fun showTerminalNotice(message: String)

    /**
     * Temporarily hides or restores any visible floating confirmation overlay around `screencap`
     * without dismissing or losing the pending candidate. Returns `true` when visibility changed.
     * Prefer [acquireScreenshotHideLease] for token-scoped, cancellation-safe screenshot hiding.
     */
    fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean

    /**
     * Acquires a token-scoped temporary hide lease for a single screenshot capture.
     * Waits up to a bounded timeout for the main thread to apply the hide; on timeout or
     * cancellation the lease is automatically revoked and reconciled so a late main-thread task
     * can never leave the confirmation overlay stuck invisible.
     */
    suspend fun acquireScreenshotHideLease(): ScreenshotHideLease =
        if (setOverlayHiddenForScreenshot(true)) {
            LegacyScreenshotHideLease(this)
        } else {
            ScreenshotHideLease.NO_OP
        }
}

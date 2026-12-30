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
    val captureGeneration: Long = 0L,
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

    suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long, expectedGeneration: Long) =
        rememberCaptureEvent(eventKey, receivedAtMs)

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

    /** Generation-fenced overload stamping [expectedGeneration] onto any ready candidate (R05). */
    suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
        expectedGeneration: Long,
    ): CapturePrepOutcome = prepareCandidate(capture, bill, eventKey, requireReview)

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

    suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long, expectedGeneration: Long) =
        dismissCandidate(eventKey, receivedAtMs)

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

    /**
     * Snapshots all currently non-terminal task IDs under the implementation's lifecycle lock
     * before a fenced backup restore opens DB replacement, so a subsequent rollback sweep never
     * touches brand-new tasks created after global capture unpauses (P1-1).
     */
    suspend fun snapshotNonTerminalTaskIdsForRestore(): Set<Long> = emptySet()

    /**
     * Recovers non-terminal tasks (`RECOGNIZING`, `PENDING_OVERLAY`, `CAPTURING`, `QUEUED`) after
     * a failed/rolled-back full backup restore without stranding zombies (R05/F03). Tasks whose
     * IDs are in [activeRestoredTaskIds] remain `PENDING_OVERLAY` because their confirmation card
     * or attached follow-up was actively restored. When [candidateTaskIds] is non-null, ONLY tasks
     * present in that pre-restore snapshot are swept so newly created post-unpause tasks are never
     * cancelled or image-deleted (P1-1).
     */
    suspend fun recoverInterruptedAfterRestoreRollback(
        activeRestoredTaskIds: Set<Long> = emptySet(),
        candidateTaskIds: Set<Long>? = null,
    ) {}
}

/** Three-state outcome for temporarily hiding a floating confirmation overlay before `screencap` (R08). */
enum class ScreenshotHideState {
    /** No confirmation overlay is mounted on screen; capture may proceed immediately. */
    NO_OVERLAY,

    /** Confirmation overlay is confirmed hidden; caller should wait settle delay before capture. */
    HIDDEN,

    /** Hide confirmation timed out or failed; caller MUST skip `screencap` for this frame. */
    HIDE_FAILED,
}

/**
 * Token-scoped lease representing one screenshot capture's temporary overlay hide request.
 * Callers MUST always call [release] in a `finally` block; [release] is non-suspending,
 * thread-safe, and idempotent so coroutine cancellation or double-release can never leave an
 * overlay stuck hidden or prematurely restore another capture's active hide.
 */
interface ScreenshotHideLease : AutoCloseable {
    /** Three-state hide outcome distinguishing no-overlay, confirmed-hidden, and hide-failed (R08). */
    val state: ScreenshotHideState

    /**
     * `true` when an attached confirmation overlay is currently hidden on screen and the caller
     * should wait a brief compositor settle delay before capturing the frame.
     */
    val overlayHidden: Boolean
        get() = state == ScreenshotHideState.HIDDEN

    /** `true` when `screencap` is safe to execute (never `true` on [ScreenshotHideState.HIDE_FAILED]). */
    val canCapture: Boolean
        get() = state != ScreenshotHideState.HIDE_FAILED

    fun release()

    override fun close() = release()

    companion object {
        private class StaticLease(override val state: ScreenshotHideState) : ScreenshotHideLease {
            override fun release() = Unit
        }

        val NO_OP: ScreenshotHideLease = StaticLease(ScreenshotHideState.NO_OVERLAY)
        val HIDE_FAILED: ScreenshotHideLease = StaticLease(ScreenshotHideState.HIDE_FAILED)
    }
}

private class LegacyScreenshotHideLease(
    private val port: CaptureFeedbackPort,
) : ScreenshotHideLease {
    private val released = AtomicBoolean(false)

    override val state: ScreenshotHideState = ScreenshotHideState.HIDDEN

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

    /**
     * Policy-aware overload allowing callers (such as restore-rollback re-display) to opt out of
     * display-failure auto-commit ([commitOnDisplayFailure] = `false`) and receive [onDisplayFailed]
     * instead so unconfirmed manual cards remain pending without unintended DB writes (P0-3).
     * Default implementation delegates to the 7-parameter overload so existing test fakes stay
     * 100% source-compatible.
     */
    fun showPendingOverlayWithFullEdit(
        taskId: Long,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        onCommit: (CaptureUserOverrides?) -> Unit,
        onDismiss: () -> Unit,
        onProgrammaticDismiss: () -> Unit,
        onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
        commitOnDisplayFailure: Boolean,
        onDisplayFailed: () -> Unit = {},
    ) = showPendingOverlayWithFullEdit(
        taskId = taskId,
        candidate = candidate,
        countdownSec = countdownSec,
        onCommit = onCommit,
        onDismiss = onDismiss,
        onProgrammaticDismiss = onProgrammaticDismiss,
        onRequestFullEdit = onRequestFullEdit,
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

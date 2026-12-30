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
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.ZoneId

/** Attachment relationship between a deferred follow-up and its active overlay/full-edit reservation. */
internal enum class FollowUpAttachmentKind {
    SAME_PAYMENT,
    TRANSFER_PAIR,
    DEFERRED_REPLAY,
}

/** Incoming capture attached to an uncommitted overlay or full-edit candidate so it reconciles/replays on settlement. */
internal data class DeferredOverlayFollowUp(
    val taskId: Long?,
    val capture: Capture,
    val bill: ParsedBill,
    val eventKey: String?,
    val requireReview: Boolean,
    val decisionMeta: String,
    val attachmentKind: FollowUpAttachmentKind = FollowUpAttachmentKind.SAME_PAYMENT,
    val captureGeneration: Long = 0L,
) {
    val samePayment: Boolean
        get() = attachmentKind == FollowUpAttachmentKind.SAME_PAYMENT
}

/** Explicit lifecycle phase of a pending dedup reservation in [PendingOverlayDedupCoordinator]. */
internal enum class PendingEntryPhase {
    OVERLAY,
    HANDING_OFF,
    EDITING,
    COMMITTING,
}

/** Snapshot of an expired full-edit handoff reservation whose attached follow-ups must replay cleanly. */
internal data class ExpiredPendingHandoff(
    val token: Long,
    val candidate: PendingCaptureCandidate,
    val followUps: List<DeferredOverlayFollowUp>,
)

/** Snapshot of a settled/abandoned reservation removed from [PendingOverlayDedupCoordinator]. */
internal data class SettledPendingEntry(
    val token: Long,
    val candidate: PendingCaptureCandidate,
    val followUps: List<DeferredOverlayFollowUp>,
)

/** Decision returned by [PendingOverlayDedupCoordinator.claimOrDefer]. */
internal sealed class OverlayClaimDecision {
    data class Claimed(val token: Long) : OverlayClaimDecision()
    data class AttachedToPending(
        val matchedCandidate: PendingCaptureCandidate,
        val samePayment: Boolean,
    ) : OverlayClaimDecision()
    data class SuppressedByDismissed(val dismissedCandidate: PendingCaptureCandidate) : OverlayClaimDecision()
    data object ReCheckCommitted : OverlayClaimDecision()
}

/** Display metadata retained alongside an active overlay reservation so failed restores can re-show it cleanly. */
internal data class OverlayDisplayMetadata(
    val taskId: Long?,
    val countdownSec: Int,
    val decisionMeta: String,
    val requireReview: Boolean,
)

/** Immutable snapshot of one pending confirmation overlay card and its attached follow-ups stashed during restore. */
internal data class StashedPendingOverlayEntry(
    val candidate: PendingCaptureCandidate,
    val display: OverlayDisplayMetadata,
    val participatesInDedup: Boolean,
    val followUps: List<DeferredOverlayFollowUp>,
    val attachedSamePayments: List<PendingCaptureCandidate>,
)

/** Full in-memory overlay stash captured before DB restore; discarded on commit, re-verified & restored on rollback (F03). */
internal data class PendingOverlayRestoreStash(
    val overlays: List<StashedPendingOverlayEntry>,
    val orphanIndependentFollowUps: List<DeferredOverlayFollowUp>,
)

/**
 * Single Source of Truth (SSOT) rollback recovery for stashed pending confirmation overlays and
 * their attached follow-ups (F03):
 * - Re-verifies every stashed candidate under [restoredGeneration] against DB `capture_events` and
 *   read-only `prepareCandidate` so already-saved events produce ZERO duplicates.
 * - Re-stamps restored candidates, `attachedSamePayments`, and `followUps` with [restoredGeneration]
 *   so subsequent user confirmation/replay never trips stale-generation rejection.
 * - Re-dispatches confirmation cards with their original `countdownSec` (including `0` manual mode)
 *   and NEVER auto-commits a pending confirmation card on rollback.
 * - Returns all screenshot `taskId`s actively restored to pending overlay or attached follow-ups so
 *   `RoomRecognitionTaskPort.recoverInterruptedAfterRestoreRollback` leaves them `PENDING_OVERLAY`.
 */
internal suspend fun restoreStashedOverlaysAfterRollback(
    pendingOverlayDedup: PendingOverlayDedupCoordinator,
    ledger: CaptureLedgerPort,
    tasks: RecognitionTaskPort,
    nowMs: () -> Long,
    restoredGeneration: Long,
    isCapturePaused: () -> Boolean,
    dispatchOverlay: suspend (
        taskId: Long?,
        candidate: PendingCaptureCandidate,
        countdownSec: Int,
        decisionMeta: String,
        pendingToken: Long,
    ) -> Unit,
    replayFollowUp: suspend (
        followUp: DeferredOverlayFollowUp,
        parentSaved: Boolean,
        allowAttach: Boolean,
    ) -> CaptureProcessOutcome,
): Set<Long> {
    if (isCapturePaused()) return emptySet()
    val stash = pendingOverlayDedup.takeRestoreStashForRollback(nowMs()) ?: return emptySet()

    val activeRestoredTaskIds = LinkedHashSet<Long>()
    val deferredToReplay = ArrayList<Pair<DeferredOverlayFollowUp, Boolean>>()

    for (entry in stash.overlays) {
        val cand = entry.candidate
        val candEventKey = cand.eventKey
        val alreadyRecorded = !candEventKey.isNullOrBlank() && ledger.hasCaptureEvent(candEventKey)
        if (alreadyRecorded) {
            entry.display.taskId?.takeIf { it > 0L }?.let { id ->
                CaptureNoticeFormatter.guardOverlayRecovery {
                    tasks.markTerminal(
                        id,
                        RecognitionTaskStatus.DUPLICATE,
                        "账单已处理，未重复记账",
                        decisionJson = entry.display.decisionMeta,
                    )
                }
            }
            for (fu in entry.followUps) {
                val fuRecorded = !fu.eventKey.isNullOrBlank() && ledger.hasCaptureEvent(fu.eventKey)
                if (!fuRecorded) {
                    deferredToReplay += fu.copy(captureGeneration = restoredGeneration) to true
                }
            }
            continue
        }

        when (
            val prep = ledger.prepareCandidate(
                capture = cand.capture,
                bill = cand.bill,
                eventKey = cand.eventKey,
                requireReview = entry.display.requireReview,
                expectedGeneration = restoredGeneration,
            )
        ) {
            is CapturePrepOutcome.Ready -> {
                val restoredCandidate = prep.candidate.copy(captureGeneration = restoredGeneration)
                val validFollowUps = ArrayList<DeferredOverlayFollowUp>(entry.followUps.size)
                for (fu in entry.followUps) {
                    val fuRecorded = !fu.eventKey.isNullOrBlank() && ledger.hasCaptureEvent(fu.eventKey)
                    if (fuRecorded) {
                        fu.taskId?.takeIf { it > 0L }?.let { id ->
                            CaptureNoticeFormatter.guardOverlayRecovery {
                                tasks.markTerminal(
                                    id,
                                    RecognitionTaskStatus.DUPLICATE,
                                    "账单已处理，未重复记账",
                                    decisionJson = fu.decisionMeta,
                                )
                            }
                        }
                    } else {
                        val updatedFu = fu.copy(captureGeneration = restoredGeneration)
                        validFollowUps.add(updatedFu)
                        updatedFu.taskId?.takeIf { it > 0L }?.let(activeRestoredTaskIds::add)
                    }
                }
                val restoredSamePayments = entry.attachedSamePayments
                    .filter { sp ->
                        val spKey = sp.eventKey
                        spKey.isNullOrBlank() || !ledger.hasCaptureEvent(spKey)
                    }
                    .map { it.copy(captureGeneration = restoredGeneration) }
                val newToken = pendingOverlayDedup.restoreStashedOverlay(
                    candidate = restoredCandidate,
                    display = entry.display,
                    participatesInDedup = entry.participatesInDedup,
                    followUps = validFollowUps,
                    attachedSamePayments = restoredSamePayments,
                    nowMs = nowMs(),
                )
                entry.display.taskId?.takeIf { it > 0L }?.let(activeRestoredTaskIds::add)
                dispatchOverlay(
                    entry.display.taskId,
                    restoredCandidate,
                    entry.display.countdownSec,
                    entry.display.decisionMeta,
                    newToken,
                )
            }
            is CapturePrepOutcome.DuplicateSkipped -> {
                entry.display.taskId?.takeIf { it > 0L }?.let { id ->
                    CaptureNoticeFormatter.guardOverlayRecovery {
                        tasks.markTerminal(
                            id,
                            RecognitionTaskStatus.DUPLICATE,
                            "账单已处理，未重复记账",
                            transactionId = prep.existing.transactionId,
                            decisionJson = entry.display.decisionMeta,
                        )
                    }
                }
                for (fu in entry.followUps) {
                    val fuRecorded = !fu.eventKey.isNullOrBlank() && ledger.hasCaptureEvent(fu.eventKey)
                    if (!fuRecorded) {
                        deferredToReplay += fu.copy(captureGeneration = restoredGeneration) to true
                    }
                }
            }
            CapturePrepOutcome.Ignored, is CapturePrepOutcome.Skipped -> {
                for (fu in entry.followUps) {
                    if (!fu.samePayment) {
                        val fuRecorded = !fu.eventKey.isNullOrBlank() && ledger.hasCaptureEvent(fu.eventKey)
                        if (!fuRecorded) {
                            deferredToReplay += fu.copy(captureGeneration = restoredGeneration) to false
                        }
                    }
                }
            }
        }
    }

    for (fu in stash.orphanIndependentFollowUps) {
        val fuRecorded = !fu.eventKey.isNullOrBlank() && ledger.hasCaptureEvent(fu.eventKey)
        if (!fuRecorded) {
            deferredToReplay += fu.copy(captureGeneration = restoredGeneration) to false
        }
    }

    for ((fu, parentSaved) in deferredToReplay) {
        var outcome: CaptureProcessOutcome? = null
        CaptureNoticeFormatter.guardOverlayRecovery {
            outcome = replayFollowUp(fu, parentSaved, !fu.samePayment)
        }
        if (outcome is CaptureProcessOutcome.PendingOverlay) {
            fu.taskId?.takeIf { it > 0L }?.let(activeRestoredTaskIds::add)
        }
    }

    return activeRestoredTaskIds
}

/** Pure stateless follow-up replay extracted from [PendingOverlayDedupCoordinator] to stay under 500 LOC. */
internal suspend fun executeReplayDeferredFollowUp(
    fu: DeferredOverlayFollowUp,
    ledger: CaptureLedgerPort,
    tasks: RecognitionTaskPort,
    feedback: CaptureFeedbackPort,
    nowMs: Long,
    zone: ZoneId,
    parentSaved: Boolean,
    onReadyFallback: suspend (PendingCaptureCandidate) -> CaptureProcessOutcome,
): CaptureProcessOutcome = when (
    val prep = ledger.prepareCandidate(fu.capture, fu.bill, fu.eventKey, fu.requireReview, fu.captureGeneration)
) {
    CapturePrepOutcome.Ignored -> {
        fu.taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.NO_BILL, CaptureNoticeFormatter.NO_BILL_MESSAGE, decisionJson = fu.decisionMeta) }
        CaptureProcessOutcome.Ignored
    }
    is CapturePrepOutcome.Skipped -> {
        if (prep.reason != CaptureGenerationPort.RESTORE_FENCE_MESSAGE) {
            fu.taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, prep.reason, decisionJson = fu.decisionMeta) }
        }
        CaptureProcessOutcome.Skipped(prep.reason)
    }
    is CapturePrepOutcome.DuplicateSkipped -> {
        val msg = CaptureNoticeFormatter.formatPrepDuplicateMessage(prep, nowMs, zone)
        CaptureNoticeFormatter.recordOrMarkTerminalTask(
            tasks = tasks,
            taskId = fu.taskId,
            capture = fu.capture,
            allowIncome = fu.bill.direction == Direction.INCOME,
            paymentIdentity = fu.eventKey,
            occurredAtMs = fu.bill.occurredAt,
            status = RecognitionTaskStatus.DUPLICATE,
            message = msg,
            transactionId = prep.existing.transactionId,
            decisionJson = fu.decisionMeta,
        )
        val enriched = prep.upgradedAccountName != null || prep.enrichedMerchant != null ||
            prep.correctedAmountCents != null || prep.mergedAsTransfer
        if (parentSaved && enriched) {
            feedback.showSavedFeedback(CaptureIngestResult.Saved(prep.existing))
        }
        if (!prep.silentMerge) feedback.showTerminalNotice(msg)
        CaptureProcessOutcome.Finalized(CaptureNoticeFormatter.toDuplicateIngestResult(prep))
    }
    is CapturePrepOutcome.Ready -> onReadyFallback(prep.candidate)
}

/** Pure stateless dismiss/handoff follow-up settlement extracted from [PendingOverlayDedupCoordinator]. */
internal suspend fun executeSettleFollowUpsAfterDismissOrHandoff(
    followUps: List<DeferredOverlayFollowUp>,
    dismissedByUser: Boolean,
    ledger: CaptureLedgerPort,
    tasks: RecognitionTaskPort,
    onReplayIndependent: suspend (DeferredOverlayFollowUp) -> Unit,
) {
    val label = if (dismissedByUser) "关联账单已忽略，未记账" else "已转入完整编辑"
    for (fu in followUps) {
        if (fu.samePayment) {
            if (dismissedByUser) ledger.dismissCandidate(fu.eventKey, fu.capture.receivedAt, fu.captureGeneration)
            fu.taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DISMISSED, label, decisionJson = fu.decisionMeta) }
        } else {
            onReplayIndependent(fu)
        }
    }
}

/** Routes overlay "完整编辑" requests through [FullEditHandoffCoordinator] or legacy fallback (keeps CaptureProcessor <= 500L). */
internal fun routeOverlayFullEditRequest(
    coordinator: FullEditHandoffCoordinator?,
    pendingOverlayDedup: PendingOverlayDedupCoordinator,
    pendingToken: Long?,
    candidate: PendingCaptureCandidate,
    overrides: CaptureUserOverrides?,
    validTaskId: Long?,
    decisionMeta: String,
    nowMs: () -> Long,
    onFallbackMarkDismissed: () -> Unit,
) {
    if (coordinator != null) {
        if (pendingToken != null && pendingOverlayDedup.isDedupParticipant(pendingToken)) {
            coordinator.startHandoff(pendingToken, candidate, overrides, validTaskId, decisionMeta)
        } else {
            pendingToken?.let(pendingOverlayDedup::finishHandedOff)
            coordinator.startStandaloneHandoff(candidate, overrides, validTaskId, decisionMeta)
        }
    } else {
        if (pendingToken != null) pendingOverlayDedup.beginFullEditHandoff(pendingToken, nowMs())
        onFallbackMarkDismissed()
    }
}

/** Replays expired full-edit handoff follow-ups when no [FullEditHandoffCoordinator] is attached. */
internal fun launchExpiredHandoffsFallback(
    runtimeScope: CoroutineScope,
    expired: List<ExpiredPendingHandoff>,
    replayFollowUp: suspend (DeferredOverlayFollowUp, Boolean, Boolean) -> CaptureProcessOutcome,
    onStateChanged: () -> Unit,
) {
    runtimeScope.launch(Dispatchers.IO) {
        for (exp in expired) {
            for (fu in exp.followUps) {
                CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, false, !fu.samePayment) }
            }
        }
        try { onStateChanged() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { }
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.buildCaptureAddPrefill
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.StaleCaptureGenerationException
import com.evenau25.qingjian.domain.usecase.FullEditCaptureContext
import com.evenau25.qingjian.domain.usecase.FullEditCommitOutcome
import com.evenau25.qingjian.domain.usecase.FullEditFollowUpResult
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.domain.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Provenance carried inside [CaptureAddPrefill] from floating overlay "完整编辑" to full-edit save. */
data class CaptureFullEditHandoff(
    val dedupToken: Long,
    val originCandidate: PendingCaptureCandidate,
    val taskId: Long?,
    val decisionMeta: String,
)

/** Save payload assembled by `AddSheetStateController` when submitting an overlay full-edit handoff. */
data class CaptureFullEditSaveRequest(
    val handoff: CaptureFullEditHandoff,
    val context: FullEditCaptureContext,
)

/** Narrow UI-facing lifecycle & save bridge injected into `LedgerViewModel` / `LedgerMutations`. */
interface FullEditHandoffBridge {
    fun onSheetOpened(handoff: CaptureFullEditHandoff) {}
    fun onSheetCancelled(handoff: CaptureFullEditHandoff, wasSaving: Boolean) {}
    fun onSheetAbandoned(handoff: CaptureFullEditHandoff, wasSaving: Boolean) {}
    fun onAppLockedChanged(appLocked: Boolean) {}
    suspend fun commitFullEditSave(
        draft: TransactionDraft,
        request: CaptureFullEditSaveRequest,
        isSheetStillActive: () -> Boolean,
    ): Transaction? = null

    companion object {
        val NoOp: FullEditHandoffBridge = object : FullEditHandoffBridge {}
    }
}

/**
 * Pure-Kotlin Layer-1 coordinator bridging floating overlay "完整编辑" handoffs, single-slot
 * prefill staging, bounded active/passive TTL timers, relock/cancel/overwrite convergence, and
 * Layer-2 atomic DB commit/reconciliation.
 */
class FullEditHandoffCoordinator internal constructor(
    private val pendingOverlayDedup: PendingOverlayDedupCoordinator,
    private val runtimeScope: CoroutineScope,
    private val ledgerProvider: () -> CaptureLedgerPort,
    private val tasksProvider: () -> RecognitionTaskPort,
    private val commitFullEdit: suspend (TransactionDraft, FullEditCaptureContext) -> FullEditCommitOutcome?,
    private val absorbFollowUp: suspend (Long, FullEditCaptureContext, Capture, ParsedBill, String?) -> FullEditFollowUpResult?,
    private val launchFullEditActivity: (prefillToken: Long) -> Boolean,
    private val replayFollowUp: suspend (DeferredOverlayFollowUp, parentSaved: Boolean, allowAttach: Boolean) -> Unit,
    private val onStateChanged: () -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val zoneId: () -> ZoneId = { ZoneId.systemDefault() },
) : FullEditHandoffBridge {

    private val prefillSeq = AtomicLong(0L)
    private val pendingPrefill = AtomicReference<Pair<Long, CaptureAddPrefill>?>(null)
    /** Tracks every handoff whose recognition task has not yet reached a terminal status (decoupled from dedup TTL/relock). */
    private val unfinalizedHandoffs = ConcurrentHashMap<Long, CaptureFullEditHandoff>()
    private val expiryTimers = ConcurrentHashMap<Long, Job>()
    private val backgroundJobs = Collections.synchronizedSet(HashSet<Job>())
    private val appLocked = AtomicBoolean(false)

    private fun launchBackground(block: suspend CoroutineScope.() -> Unit) {
        val job = runtimeScope.launch(Dispatchers.IO, block = block)
        backgroundJobs.add(job)
        job.invokeOnCompletion { backgroundJobs.remove(job) }
    }

    /** Cancels timers, clears prefill/handoff state, and drains background jobs without DB replay (R05). */
    suspend fun resetAndDrainForRestore(drainTimeoutMs: Long = 3_000L) {
        pendingPrefill.set(null)
        unfinalizedHandoffs.clear()
        val timers = expiryTimers.values.toList()
        expiryTimers.clear()
        timers.forEach { it.cancel() }
        val jobs = synchronized(backgroundJobs) { backgroundJobs.toList().also { backgroundJobs.clear() } }
        jobs.forEach { it.cancel() }
        if (jobs.isNotEmpty()) {
            withTimeoutOrNull(drainTimeoutMs) { jobs.forEach { it.join() } }
        }
    }

    /**
     * Synchronously transitions [dedupToken] from `OVERLAY -> HANDING_OFF` (30s TTL), stages the
     * [CaptureAddPrefill], launches `MainActivity`, and rolls back immediately if launch fails.
     */
    fun startHandoff(
        dedupToken: Long,
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        taskId: Long?,
        decisionMeta: String,
    ): Boolean {
        val now = nowMs()
        if (!pendingOverlayDedup.beginFullEditHandoff(dedupToken, now)) return false
        return stageAndLaunchHandoff(dedupToken, candidate, overrides, taskId, decisionMeta)
    }

    /** Allocates a fresh `HANDING_OFF` reservation when handoff originates from an untokenized overlay. */
    fun startStandaloneHandoff(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        taskId: Long? = null,
        decisionMeta: String = "{}",
    ): Boolean {
        val token = pendingOverlayDedup.claimHandoffDirectly(candidate, nowMs())
        return stageAndLaunchHandoff(token, candidate, overrides, taskId, decisionMeta)
    }

    private fun stageAndLaunchHandoff(
        dedupToken: Long,
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        taskId: Long?,
        decisionMeta: String,
    ): Boolean {
        val handoff = CaptureFullEditHandoff(dedupToken, candidate, taskId, decisionMeta)
        val prefill = buildCaptureAddPrefill(candidate, overrides, captureHandoff = handoff)
        unfinalizedHandoffs[dedupToken] = handoff

        val prefillToken = prefillSeq.incrementAndGet()
        val displaced = pendingPrefill.getAndSet(prefillToken to prefill)
        displaced?.second?.captureHandoff?.let { old ->
            if (old.dedupToken != dedupToken) {
                abandonToken(old.dedupToken, old.taskId, old.decisionMeta, markTaskDismissed = true)
            }
        }

        scheduleExpiryTimer(dedupToken, PendingOverlayDedupCoordinator.HANDOFF_LAUNCH_TTL_MS)
        val launched = runCatching { launchFullEditActivity(prefillToken) }.getOrDefault(false)
        if (!launched) {
            pendingPrefill.compareAndSet(prefillToken to prefill, null)
            abandonToken(dedupToken, taskId, decisionMeta, markTaskDismissed = true)
            return false
        }

        if (taskId != null && taskId > 0L) {
            launchBackground {
                if (unfinalizedHandoffs.containsKey(dedupToken)) {
                    runSuspendCatching { tasksProvider().markPendingOverlay(taskId, "已转入完整编辑") }
                    onStateChanged()
                }
            }
        }
        return true
    }

    fun consumePrefill(prefillToken: Long): CaptureAddPrefill? {
        val current = pendingPrefill.get() ?: return null
        if (current.first != prefillToken) return null
        return if (pendingPrefill.compareAndSet(current, null)) current.second else null
    }

    /** Discards an unconsumed prefill slot (e.g. displaced deep link or Activity destroy) & replays follow-ups. */
    fun discardUnconsumedPrefill(prefillToken: Long): Boolean {
        val current = pendingPrefill.get() ?: return false
        if (current.first != prefillToken) return false
        if (!pendingPrefill.compareAndSet(current, null)) return false
        current.second.captureHandoff?.let { h ->
            abandonToken(h.dedupToken, h.taskId, h.decisionMeta, markTaskDismissed = true)
        }
        return true
    }

    override fun onSheetOpened(handoff: CaptureFullEditHandoff) {
        unfinalizedHandoffs.putIfAbsent(handoff.dedupToken, handoff)
        if (pendingOverlayDedup.activateFullEdit(handoff.dedupToken, nowMs())) {
            scheduleExpiryTimer(handoff.dedupToken, PendingOverlayDedupCoordinator.FULL_EDIT_TTL_MS)
        }
    }

    override fun onSheetCancelled(handoff: CaptureFullEditHandoff, wasSaving: Boolean) {
        if (wasSaving) return
        cancelTimer(handoff.dedupToken)
        val removedMeta = unfinalizedHandoffs.remove(handoff.dedupToken)
        val settled = pendingOverlayDedup.finishFullEditCancelled(handoff.dedupToken)
        if (removedMeta == null && settled == null) return
        val followUps = settled?.followUps.orEmpty()
        launchBackground {
            val ledger = ledgerProvider()
            val tasks = tasksProvider()
            if (removedMeta != null) {
                CaptureNoticeFormatter.guardOverlayRecovery {
                    ledger.dismissCandidate(
                        handoff.originCandidate.eventKey, handoff.originCandidate.capture.receivedAt,
                        handoff.originCandidate.captureGeneration,
                    )
                }
                handoff.taskId?.let { id ->
                    CaptureNoticeFormatter.guardOverlayRecovery {
                        tasks.markTerminal(id, RecognitionTaskStatus.DISMISSED, "已取消完整编辑", decisionJson = handoff.decisionMeta)
                    }
                }
            }
            for (fu in followUps) {
                if (fu.samePayment) {
                    CaptureNoticeFormatter.guardOverlayRecovery {
                        ledger.dismissCandidate(fu.eventKey, fu.capture.receivedAt, fu.captureGeneration)
                    }
                    fu.taskId?.let { id ->
                        CaptureNoticeFormatter.guardOverlayRecovery {
                            tasks.markTerminal(id, RecognitionTaskStatus.DISMISSED, "关联账单已取消，未记账", decisionJson = fu.decisionMeta)
                        }
                    }
                } else {
                    CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, false, true) }
                }
            }
            onStateChanged()
        }
    }

    override fun onSheetAbandoned(handoff: CaptureFullEditHandoff, wasSaving: Boolean) {
        if (wasSaving) return
        abandonToken(handoff.dedupToken, handoff.taskId, handoff.decisionMeta, markTaskDismissed = true)
    }

    override fun onAppLockedChanged(appLocked: Boolean) {
        val prev = this.appLocked.getAndSet(appLocked)
        if (!prev && appLocked) {
            onAppRelocked(includeHandingOff = false)
        }
    }

    /**
     * Abandons active full-edit reservations on relock without writing `dismissedEntries`:
     * - `includeHandingOff = true` (`SCREEN_OFF` / `ACTIVITY_FINISH`): abandons both `HANDING_OFF` and `EDITING`.
     * - `includeHandingOff = false` (`BACKGROUND_TIMEOUT` / lock veil): abandons stale `EDITING` while
     *   preserving a fresh `HANDING_OFF` reservation across its 30s unlock window.
     */
    fun onAppRelocked(includeHandingOff: Boolean) {
        val settled = pendingOverlayDedup.abandonHandoffsOnRelock(includeHandingOff)
        if (settled.isEmpty()) return
        for (entry in settled) {
            cancelTimer(entry.token)
            val clearedPrefill = clearPrefillIfMatchesDedupToken(entry.token)
            // Keep open-sheet task tracking alive when prefill was already consumed so post-unlock cancel/replace still finalizes it (R06).
            val dismissedMeta = if (clearedPrefill) unfinalizedHandoffs.remove(entry.token) else null
            replayAbandonedFollowUpsAsync(
                followUps = entry.followUps,
                dismissTask = dismissedMeta,
            )
        }
    }

    /** Replays any passively expired handoffs returned by [PendingOverlayDedupCoordinator.sweepExpiredHandoffs]. */
    internal fun handleExpiredHandoffs(expired: List<ExpiredPendingHandoff>) {
        if (expired.isEmpty()) return
        for (exp in expired) {
            cancelTimer(exp.token)
            val clearedPrefill = clearPrefillIfMatchesDedupToken(exp.token)
            val dismissedMeta = if (clearedPrefill) unfinalizedHandoffs.remove(exp.token) else null
            replayAbandonedFollowUpsAsync(
                followUps = exp.followUps,
                dismissTask = dismissedMeta,
            )
        }
    }

    /** Synchronous passive expiry sweep (deterministic in pure-JVM fake-clock tests). */
    internal fun sweepExpired(now: Long = nowMs()): List<ExpiredPendingHandoff> {
        val expired = pendingOverlayDedup.sweepExpiredHandoffs(now)
        handleExpiredHandoffs(expired)
        return expired
    }

    override suspend fun commitFullEditSave(
        draft: TransactionDraft,
        request: CaptureFullEditSaveRequest,
        isSheetStillActive: () -> Boolean,
    ): Transaction? {
        val handoff = request.handoff
        cancelTimer(handoff.dedupToken)
        pendingOverlayDedup.markFullEditCommitting(handoff.dedupToken)
        val outcome = try {
            commitFullEdit(draft, request.context) ?: run {
                abandonToken(handoff.dedupToken, handoff.taskId, handoff.decisionMeta, markTaskDismissed = !isSheetStillActive())
                return null
            }
        } catch (cancel: CancellationException) {
            abandonToken(handoff.dedupToken, handoff.taskId, handoff.decisionMeta, markTaskDismissed = !isSheetStillActive())
            throw cancel
        } catch (stale: StaleCaptureGenerationException) {
            unfinalizedHandoffs.remove(handoff.dedupToken)
            pendingOverlayDedup.finishFullEditAbandoned(handoff.dedupToken)
            throw stale
        } catch (error: Throwable) {
            if (isSheetStillActive() && !appLocked.get() &&
                pendingOverlayDedup.revertFullEditCommittingToEditing(handoff.dedupToken, nowMs())
            ) {
                scheduleExpiryTimer(handoff.dedupToken, PendingOverlayDedupCoordinator.FULL_EDIT_TTL_MS)
            } else {
                abandonToken(handoff.dedupToken, handoff.taskId, handoff.decisionMeta, markTaskDismissed = !isSheetStillActive())
            }
            throw error
        }

        unfinalizedHandoffs.remove(handoff.dedupToken)
        val followUps = pendingOverlayDedup.finishFullEditCommitted(handoff.dedupToken, nowMs())
        var finalTx = outcome.transaction
        val tasks = tasksProvider()
        val ledger = ledgerProvider()
        val now = nowMs()
        val zone = zoneId()

        for (fu in followUps) {
            when (fu.attachmentKind) {
                FollowUpAttachmentKind.SAME_PAYMENT -> {
                    val absorbed = runSuspendCatching {
                        absorbFollowUp(finalTx.id, request.context, fu.capture, fu.bill, fu.eventKey)
                    }.getOrNull()
                    if (absorbed != null) {
                        finalTx = absorbed.transaction
                        val dupMsg = CaptureNoticeFormatter.duplicateTaskMessage(
                            record = null,
                            enrichedMerchant = absorbed.enrichedMerchant,
                            nowMs = now,
                            zone = zone,
                            correctedAmountCents = absorbed.correctedAmountCents,
                            enrichedDiscountCents = absorbed.enrichedDiscountCents,
                        )
                        CaptureNoticeFormatter.guardOverlayRecovery {
                            CaptureNoticeFormatter.recordOrMarkTerminalTask(
                                tasks = tasks,
                                taskId = fu.taskId,
                                capture = fu.capture,
                                allowIncome = fu.bill.direction == Direction.INCOME,
                                paymentIdentity = fu.eventKey,
                                occurredAtMs = fu.bill.occurredAt,
                                status = RecognitionTaskStatus.DUPLICATE,
                                message = dupMsg,
                                transactionId = finalTx.id,
                                decisionJson = fu.decisionMeta,
                            )
                        }
                    } else {
                        // Layer-2 rejected or failed absorption: never mark DUPLICATE; replay cleanly through full dedup.
                        CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, true, false) }
                    }
                }
                FollowUpAttachmentKind.TRANSFER_PAIR -> {
                    if (finalTx.type == TransactionKind.TRANSFER && finalTx.amountCents == fu.bill.amountCents) {
                        fu.eventKey?.let { key ->
                            CaptureNoticeFormatter.guardOverlayRecovery {
                                ledger.rememberCaptureEvent(key, fu.capture.receivedAt, fu.captureGeneration)
                            }
                        }
                        CaptureNoticeFormatter.guardOverlayRecovery {
                            CaptureNoticeFormatter.recordOrMarkTerminalTask(
                                tasks = tasks,
                                taskId = fu.taskId,
                                capture = fu.capture,
                                allowIncome = fu.bill.direction == Direction.INCOME,
                                paymentIdentity = fu.eventKey,
                                occurredAtMs = fu.bill.occurredAt,
                                status = RecognitionTaskStatus.DUPLICATE,
                                message = CaptureNoticeFormatter.MERGED_TRANSFER_MESSAGE,
                                transactionId = finalTx.id,
                                decisionJson = fu.decisionMeta,
                            )
                        }
                    } else {
                        CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, true, false) }
                    }
                }
                FollowUpAttachmentKind.DEFERRED_REPLAY -> {
                    CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, true, false) }
                }
            }
        }

        handoff.taskId?.let { id ->
            val status = if (finalTx.reviewState == TransactionReviewState.REVIEW) {
                RecognitionTaskStatus.REVIEW
            } else {
                RecognitionTaskStatus.SUCCEEDED
            }
            val msg = if (finalTx.reviewState == TransactionReviewState.REVIEW) {
                "金额待核对 ¥${Money.display(finalTx.amountCents)}"
            } else {
                "已记账 ¥${Money.display(finalTx.amountCents)}"
            }
            CaptureNoticeFormatter.guardOverlayRecovery {
                tasks.markTerminal(id, status, msg, transactionId = finalTx.id, decisionJson = handoff.decisionMeta)
            }
        }
        onStateChanged()
        return finalTx
    }

    private fun abandonToken(
        dedupToken: Long,
        taskId: Long?,
        decisionMeta: String,
        markTaskDismissed: Boolean,
    ) {
        cancelTimer(dedupToken)
        clearPrefillIfMatchesDedupToken(dedupToken)
        val removedMeta = if (markTaskDismissed) unfinalizedHandoffs.remove(dedupToken) else null
        val settled = pendingOverlayDedup.finishFullEditAbandoned(dedupToken)
        if (removedMeta == null && settled == null) return
        val followUps = settled?.followUps.orEmpty()
        launchBackground {
            if (removedMeta != null && taskId != null && taskId > 0L) {
                CaptureNoticeFormatter.guardOverlayRecovery {
                    tasksProvider().markTerminal(taskId, RecognitionTaskStatus.DISMISSED, "已结束完整编辑", decisionJson = decisionMeta)
                }
            }
            for (fu in followUps) {
                CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, false, !fu.samePayment) }
            }
            onStateChanged()
        }
    }

    private fun replayAbandonedFollowUpsAsync(
        followUps: List<DeferredOverlayFollowUp>,
        dismissTask: CaptureFullEditHandoff? = null,
    ) {
        val taskId = dismissTask?.taskId?.takeIf { it > 0L }
        val decisionMeta = dismissTask?.decisionMeta
        if (followUps.isEmpty() && taskId == null) return
        launchBackground {
            if (taskId != null) {
                CaptureNoticeFormatter.guardOverlayRecovery {
                    tasksProvider().markTerminal(taskId, RecognitionTaskStatus.DISMISSED, "已结束完整编辑", decisionJson = decisionMeta)
                }
            }
            for (fu in followUps) {
                CaptureNoticeFormatter.guardOverlayRecovery { replayFollowUp(fu, false, !fu.samePayment) }
            }
            onStateChanged()
        }
    }

    private fun scheduleExpiryTimer(dedupToken: Long, ttlMs: Long) {
        val job = runtimeScope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            delay(ttlMs)
            coroutineContext[Job]?.let { expiryTimers.remove(dedupToken, it) }
            val expired = pendingOverlayDedup.sweepExpiredHandoffs(nowMs())
            handleExpiredHandoffs(expired)
        }
        expiryTimers.put(dedupToken, job)?.cancel()
        job.start()
    }

    private fun cancelTimer(dedupToken: Long) {
        expiryTimers.remove(dedupToken)?.cancel()
    }

    private fun clearPrefillIfMatchesDedupToken(dedupToken: Long): Boolean {
        val current = pendingPrefill.get() ?: return false
        return current.second.captureHandoff?.dedupToken == dedupToken &&
            pendingPrefill.compareAndSet(current, null)
    }
}

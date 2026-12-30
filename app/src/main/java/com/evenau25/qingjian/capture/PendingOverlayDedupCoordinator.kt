/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import java.time.ZoneId

/**
 * Host-scoped thread-safe coordinator bridging the Phase-1 deferred-commit overlay & full-edit
 * handoff gap (`P0-5` + `A02`):
 * - Tracks live uncommitted candidates across `OVERLAY`, `HANDING_OFF` (30s TTL), `EDITING`
 *   (120s TTL), and `COMMITTING` (expiry paused during IO DB write).
 * - Preserves pre-handoff attached follow-ups across `OVERLAY -> HANDING_OFF -> EDITING -> COMMITTING`.
 * - Tracks explicitly dismissed overlay candidates for 120s (`dismissedEntries`), while NEVER
 *   writing `dismissedEntries` on full-edit save, cancel, abandon, relock, or timeout expiration.
 * - Delegates all matching strictly to `:core` SSOT rules via [PendingOverlayMatchSupport].
 */
class PendingOverlayDedupCoordinator {
    private class PendingEntry(
        val token: Long,
        val candidate: PendingCaptureCandidate,
        val createdAtMs: Long,
        var phase: PendingEntryPhase = PendingEntryPhase.OVERLAY,
        var expiresAtMs: Long? = null,
        var display: OverlayDisplayMetadata? = null,
        val participatesInDedup: Boolean = true,
        val followUps: ArrayDeque<DeferredOverlayFollowUp> = ArrayDeque(),
        val attachedSamePayments: MutableList<PendingCaptureCandidate> = mutableListOf(),
    )

    private data class DismissedEntry(
        val candidate: PendingCaptureCandidate,
        val dismissedAtMs: Long,
    )

    private data class RecentCommittedEntry(
        val candidate: PendingCaptureCandidate,
        val committedAtMs: Long,
    )

    private val lock = Any()
    private var tokenSeq: Long = 0L
    private val pendingEntries = LinkedHashMap<Long, PendingEntry>()
    private val dismissedEntries = ArrayDeque<DismissedEntry>()
    private val recentCommitted = ArrayDeque<RecentCommittedEntry>()
    private var restoreStash: PendingOverlayRestoreStash? = null
    private var stashedDismissed: List<DismissedEntry> = emptyList()
    private var stashedRecentCommitted: List<RecentCommittedEntry> = emptyList()

    internal fun claimOrDefer(
        candidate: PendingCaptureCandidate,
        followUp: DeferredOverlayFollowUp,
        nowMs: Long,
        checkRecentCommitted: Boolean = true,
        display: OverlayDisplayMetadata? = null,
        onExpiredHandoffs: (List<ExpiredPendingHandoff>) -> Unit = {},
    ): OverlayClaimDecision {
        var expired: List<ExpiredPendingHandoff> = emptyList()
        val decision = synchronized(lock) {
            expired = drainExpiredHandoffsLocked(nowMs)

            for (entry in pendingEntries.values) {
                if (!entry.participatesInDedup) continue
                val match = PendingOverlayMatchSupport.matchCandidates(
                    existing = entry.candidate,
                    incoming = candidate,
                    includeTransfer = true,
                    attachedSamePayments = entry.attachedSamePayments,
                ) ?: continue
                return@synchronized attachToEntryLocked(entry, candidate, followUp, match)
            }

            if (checkRecentCommitted) {
                for (committed in recentCommitted) {
                    if (PendingOverlayMatchSupport.matchCandidates(committed.candidate, candidate, includeTransfer = true) != null) {
                        return@synchronized OverlayClaimDecision.ReCheckCommitted
                    }
                }
            }

            for (dismissed in dismissedEntries) {
                if (PendingOverlayMatchSupport.matchCandidates(dismissed.candidate, candidate, includeTransfer = false) == OverlayMatchKind.SAME_PAYMENT) {
                    return@synchronized OverlayClaimDecision.SuppressedByDismissed(dismissed.candidate)
                }
            }

            evictOldestIfFullLocked()
            val token = ++tokenSeq
            pendingEntries[token] = PendingEntry(token = token, candidate = candidate, createdAtMs = nowMs, display = display)
            OverlayClaimDecision.Claimed(token)
        }
        if (expired.isNotEmpty()) onExpiredHandoffs(expired)
        return decision
    }

    /**
     * Checks live pending reservations (e.g. an active full-edit handoff) when overlay UI is
     * disabled so auto-committing notifications attach instead of racing into duplicate DB inserts.
     */
    internal fun tryAttachToPending(
        candidate: PendingCaptureCandidate,
        followUp: DeferredOverlayFollowUp,
        nowMs: Long,
        onExpiredHandoffs: (List<ExpiredPendingHandoff>) -> Unit = {},
    ): OverlayClaimDecision.AttachedToPending? {
        var expired: List<ExpiredPendingHandoff> = emptyList()
        val attached = synchronized(lock) {
            if (pendingEntries.isEmpty()) return@synchronized null
            expired = drainExpiredHandoffsLocked(nowMs)
            for (entry in pendingEntries.values) {
                if (!entry.participatesInDedup) continue
                val match = PendingOverlayMatchSupport.matchCandidates(
                    existing = entry.candidate,
                    incoming = candidate,
                    includeTransfer = true,
                    attachedSamePayments = entry.attachedSamePayments,
                ) ?: continue
                return@synchronized attachToEntryLocked(entry, candidate, followUp, match)
            }
            null
        }
        if (expired.isNotEmpty()) onExpiredHandoffs(expired)
        return attached
    }

    internal fun beginFullEditHandoff(token: Long, nowMs: Long): Boolean = synchronized(lock) {
        val entry = pendingEntries[token] ?: return@synchronized false
        if (entry.phase != PendingEntryPhase.OVERLAY) return@synchronized false
        entry.phase = PendingEntryPhase.HANDING_OFF
        entry.expiresAtMs = nowMs + HANDOFF_LAUNCH_TTL_MS
        true
    }

    internal fun claimHandoffDirectly(candidate: PendingCaptureCandidate, nowMs: Long): Long = synchronized(lock) {
        evictOldestIfFullLocked()
        val token = ++tokenSeq
        pendingEntries[token] = PendingEntry(
            token = token,
            candidate = candidate,
            createdAtMs = nowMs,
            phase = PendingEntryPhase.HANDING_OFF,
            expiresAtMs = nowMs + HANDOFF_LAUNCH_TTL_MS,
        )
        token
    }

    internal fun activateFullEdit(token: Long, nowMs: Long): Boolean = synchronized(lock) {
        val entry = pendingEntries[token] ?: return@synchronized false
        val expiresAt = entry.expiresAtMs
        if (expiresAt != null && nowMs >= expiresAt && entry.phase != PendingEntryPhase.COMMITTING) {
            return@synchronized false
        }
        if (entry.phase != PendingEntryPhase.HANDING_OFF && entry.phase != PendingEntryPhase.EDITING) {
            return@synchronized false
        }
        entry.phase = PendingEntryPhase.EDITING
        entry.expiresAtMs = nowMs + FULL_EDIT_TTL_MS
        true
    }

    internal fun markFullEditCommitting(token: Long): Boolean = synchronized(lock) {
        val entry = pendingEntries[token] ?: return@synchronized false
        if (entry.phase != PendingEntryPhase.EDITING && entry.phase != PendingEntryPhase.HANDING_OFF) {
            return@synchronized false
        }
        entry.phase = PendingEntryPhase.COMMITTING
        entry.expiresAtMs = null
        true
    }

    internal fun revertFullEditCommittingToEditing(token: Long, nowMs: Long): Boolean = synchronized(lock) {
        val entry = pendingEntries[token] ?: return@synchronized false
        if (entry.phase != PendingEntryPhase.COMMITTING) return@synchronized false
        entry.phase = PendingEntryPhase.EDITING
        entry.expiresAtMs = nowMs + FULL_EDIT_TTL_MS
        true
    }

    internal fun finishFullEditCommitted(token: Long, nowMs: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        pruneExpiredMetaLocked(nowMs)
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        if (entry.participatesInDedup) {
            recentCommitted.addLast(RecentCommittedEntry(entry.candidate, nowMs))
            while (recentCommitted.size > MAX_RECENT_COMMITTED) recentCommitted.removeFirst()
        }
        entry.followUps.toList()
    }

    /** Removes a cancelled full-edit reservation immediately WITHOUT writing [dismissedEntries]. */
    internal fun finishFullEditCancelled(token: Long): SettledPendingEntry? = synchronized(lock) {
        val entry = pendingEntries.remove(token) ?: return@synchronized null
        SettledPendingEntry(entry.token, entry.candidate, entry.followUps.toList())
    }

    /** Removes an abandoned full-edit reservation immediately WITHOUT writing [dismissedEntries]. */
    internal fun finishFullEditAbandoned(token: Long): SettledPendingEntry? = synchronized(lock) {
        val entry = pendingEntries.remove(token) ?: return@synchronized null
        SettledPendingEntry(entry.token, entry.candidate, entry.followUps.toList())
    }

    /** Removes ONLY an `OVERLAY`-phase entry during programmatic teardown (never touches active full-edit). */
    internal fun finishProgrammaticDismiss(token: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        val entry = pendingEntries[token] ?: return@synchronized emptyList()
        if (entry.phase != PendingEntryPhase.OVERLAY) return@synchronized emptyList()
        pendingEntries.remove(token)
        entry.followUps.toList()
    }

    /**
     * Abandons full-edit reservations on relock without writing [dismissedEntries] and without
     * disturbing `OVERLAY` or in-flight `COMMITTING` entries.
     */
    internal fun abandonHandoffsOnRelock(includeHandingOff: Boolean): List<SettledPendingEntry> = synchronized(lock) {
        val removed = mutableListOf<SettledPendingEntry>()
        val iter = pendingEntries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            val shouldDrop = entry.phase == PendingEntryPhase.EDITING ||
                (includeHandingOff && entry.phase == PendingEntryPhase.HANDING_OFF)
            if (shouldDrop) {
                iter.remove()
                removed += SettledPendingEntry(entry.token, entry.candidate, entry.followUps.toList())
            }
        }
        removed
    }

    internal fun sweepExpiredHandoffs(nowMs: Long): List<ExpiredPendingHandoff> = synchronized(lock) {
        drainExpiredHandoffsLocked(nowMs)
    }

    internal fun phaseOf(token: Long): PendingEntryPhase? = synchronized(lock) { pendingEntries[token]?.phase }

    internal fun activePendingCount(): Int = synchronized(lock) {
        pendingEntries.values.count { it.participatesInDedup }
    }

    internal fun isDedupParticipant(token: Long): Boolean = synchronized(lock) {
        pendingEntries[token]?.participatesInDedup == true
    }

    /** Tracks an `allowPendingDedup = false` overlay in the same SSOT table for restore rollback stashing (F03). */
    internal fun registerStandaloneOverlay(
        candidate: PendingCaptureCandidate,
        display: OverlayDisplayMetadata,
        nowMs: Long,
    ): Long = synchronized(lock) {
        val token = ++tokenSeq
        pendingEntries[token] = PendingEntry(
            token = token,
            candidate = candidate,
            createdAtMs = nowMs,
            display = display,
            participatesInDedup = false,
        )
        token
    }

    /** Re-claims a rollback-verified overlay candidate along with its re-stamped follow-ups (F03). */
    internal fun restoreStashedOverlay(
        candidate: PendingCaptureCandidate,
        display: OverlayDisplayMetadata,
        participatesInDedup: Boolean,
        followUps: List<DeferredOverlayFollowUp>,
        attachedSamePayments: List<PendingCaptureCandidate>,
        nowMs: Long,
    ): Long = synchronized(lock) {
        if (participatesInDedup) evictOldestIfFullLocked()
        val token = ++tokenSeq
        val entry = PendingEntry(
            token = token,
            candidate = candidate,
            createdAtMs = nowMs,
            display = display,
            participatesInDedup = participatesInDedup,
        )
        entry.followUps.addAll(followUps)
        entry.attachedSamePayments.addAll(attachedSamePayments)
        pendingEntries[token] = entry
        token
    }

    /**
     * Snapshots live pending overlays, attached follow-ups, and dedup history before full restore
     * without permanently destroying them; discarded on DB commit or re-verified on rollback (F03).
     */
    fun stashForRestore() {
        synchronized(lock) {
            if (pendingEntries.isEmpty() && dismissedEntries.isEmpty() && recentCommitted.isEmpty() && restoreStash != null) {
                return
            }
            val overlays = ArrayList<StashedPendingOverlayEntry>()
            val orphanFollowUps = ArrayList<DeferredOverlayFollowUp>()
            for (entry in pendingEntries.values) {
                val meta = entry.display
                if (entry.phase == PendingEntryPhase.OVERLAY && meta != null) {
                    overlays += StashedPendingOverlayEntry(
                        candidate = entry.candidate,
                        display = meta,
                        participatesInDedup = entry.participatesInDedup,
                        followUps = entry.followUps.toList(),
                        attachedSamePayments = entry.attachedSamePayments.toList(),
                    )
                } else {
                    entry.followUps.filterNot { it.samePayment }.forEach(orphanFollowUps::add)
                }
            }
            restoreStash = PendingOverlayRestoreStash(overlays, orphanFollowUps)
            stashedDismissed = dismissedEntries.toList()
            stashedRecentCommitted = recentCommitted.toList()
            pendingEntries.clear()
            dismissedEntries.clear()
            recentCommitted.clear()
        }
    }

    /** Permanently discards stashed pre-restore overlay/dedup state once DB restore commits (F03). */
    fun discardRestoreStash() {
        synchronized(lock) {
            restoreStash = null
            stashedDismissed = emptyList()
            stashedRecentCommitted = emptyList()
            pendingEntries.clear()
            dismissedEntries.clear()
            recentCommitted.clear()
        }
    }

    /** Consumes the restore stash on true rollback and restores unexpired dismissed/recent-committed metadata. */
    internal fun takeRestoreStashForRollback(nowMs: Long): PendingOverlayRestoreStash? = synchronized(lock) {
        val taken = restoreStash
        restoreStash = null
        for (d in stashedDismissed) {
            if (nowMs - d.dismissedAtMs <= DISMISSED_TTL_MS) dismissedEntries.addLast(d)
        }
        while (dismissedEntries.size > MAX_DISMISSED_ENTRIES) dismissedEntries.removeFirst()
        for (c in stashedRecentCommitted) {
            if (nowMs - c.committedAtMs <= RECENT_COMMIT_RACE_TTL_MS) recentCommitted.addLast(c)
        }
        while (recentCommitted.size > MAX_RECENT_COMMITTED) recentCommitted.removeFirst()
        stashedDismissed = emptyList()
        stashedRecentCommitted = emptyList()
        taken
    }

    /** Clears all in-memory overlay/handoff reservations & dedup history for full backup restore (R05). */
    fun clearAll() = discardRestoreStash()

    internal fun finishCommitted(token: Long, nowMs: Long): List<DeferredOverlayFollowUp> =
        finishFullEditCommitted(token, nowMs)

    internal fun finishFailedCommit(token: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        entry.followUps.toList()
    }

    internal fun finishDismissed(token: Long, nowMs: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        pruneExpiredMetaLocked(nowMs)
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        if (entry.participatesInDedup) {
            dismissedEntries.addLast(DismissedEntry(entry.candidate, nowMs))
            while (dismissedEntries.size > MAX_DISMISSED_ENTRIES) {
                dismissedEntries.removeFirst()
            }
        }
        entry.followUps.toList()
    }

    internal fun finishHandedOff(token: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        entry.followUps.toList()
    }

    internal suspend fun replayFollowUp(
        fu: DeferredOverlayFollowUp,
        ledger: CaptureLedgerPort,
        tasks: RecognitionTaskPort,
        feedback: CaptureFeedbackPort,
        nowMs: Long,
        zone: ZoneId,
        parentSaved: Boolean,
        onReadyFallback: suspend (PendingCaptureCandidate) -> CaptureProcessOutcome,
    ): CaptureProcessOutcome = executeReplayDeferredFollowUp(
        fu, ledger, tasks, feedback, nowMs, zone, parentSaved, onReadyFallback,
    )

    internal suspend fun settleAfterDismissOrHandoff(
        followUps: List<DeferredOverlayFollowUp>,
        dismissedByUser: Boolean,
        ledger: CaptureLedgerPort,
        tasks: RecognitionTaskPort,
        onReplayIndependent: suspend (DeferredOverlayFollowUp) -> Unit,
    ) = executeSettleFollowUpsAfterDismissOrHandoff(
        followUps, dismissedByUser, ledger, tasks, onReplayIndependent,
    )

    private fun attachToEntryLocked(
        entry: PendingEntry,
        incoming: PendingCaptureCandidate,
        followUp: DeferredOverlayFollowUp,
        match: OverlayMatchKind,
    ): OverlayClaimDecision.AttachedToPending {
        val kind = when (match) {
            OverlayMatchKind.SAME_PAYMENT -> {
                val alreadyTrackedByKey = !incoming.eventKey.isNullOrBlank() &&
                    (entry.candidate.eventKey == incoming.eventKey ||
                        entry.attachedSamePayments.any { it.eventKey == incoming.eventKey })
                if (!alreadyTrackedByKey) {
                    entry.attachedSamePayments.add(incoming)
                }
                FollowUpAttachmentKind.SAME_PAYMENT
            }
            OverlayMatchKind.TRANSFER_PAIR -> FollowUpAttachmentKind.TRANSFER_PAIR
            OverlayMatchKind.DEFERRED_REPLAY -> FollowUpAttachmentKind.DEFERRED_REPLAY
        }
        entry.followUps.addLast(followUp.copy(attachmentKind = kind))
        return OverlayClaimDecision.AttachedToPending(entry.candidate, kind == FollowUpAttachmentKind.SAME_PAYMENT)
    }

    private fun drainExpiredHandoffsLocked(nowMs: Long): List<ExpiredPendingHandoff> {
        pruneExpiredMetaLocked(nowMs)
        val expired = mutableListOf<ExpiredPendingHandoff>()
        val iter = pendingEntries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            val expiresAt = entry.expiresAtMs
            val isTimedHandoff = entry.phase == PendingEntryPhase.HANDING_OFF || entry.phase == PendingEntryPhase.EDITING
            if (isTimedHandoff && expiresAt != null && nowMs >= expiresAt) {
                iter.remove()
                expired += ExpiredPendingHandoff(entry.token, entry.candidate, entry.followUps.toList())
            }
        }
        return expired
    }

    private fun pruneExpiredMetaLocked(nowMs: Long) {
        while (dismissedEntries.isNotEmpty() && nowMs - dismissedEntries.first().dismissedAtMs > DISMISSED_TTL_MS) {
            dismissedEntries.removeFirst()
        }
        while (recentCommitted.isNotEmpty() && nowMs - recentCommitted.first().committedAtMs > RECENT_COMMIT_RACE_TTL_MS) {
            recentCommitted.removeFirst()
        }
    }

    private fun evictOldestIfFullLocked() {
        while (pendingEntries.values.count { it.participatesInDedup } >= MAX_PENDING_ENTRIES) {
            val victim = pendingEntries.values.firstOrNull {
                it.participatesInDedup && it.phase != PendingEntryPhase.COMMITTING
            } ?: pendingEntries.values.firstOrNull { it.participatesInDedup }
                ?: break
            pendingEntries.remove(victim.token)
        }
    }

    companion object {
        const val DISMISSED_TTL_MS: Long = CrossAppDedupCoordinator.CROSS_APP_DEDUP_WINDOW_MS
        const val HANDOFF_LAUNCH_TTL_MS: Long = 30_000L
        const val FULL_EDIT_TTL_MS: Long = CrossAppDedupCoordinator.CROSS_APP_DEDUP_WINDOW_MS
        private const val RECENT_COMMIT_RACE_TTL_MS: Long = 15_000L
        private const val MAX_PENDING_ENTRIES: Int = 16
        private const val MAX_DISMISSED_ENTRIES: Int = 32
        private const val MAX_RECENT_COMMITTED: Int = 16
    }
}

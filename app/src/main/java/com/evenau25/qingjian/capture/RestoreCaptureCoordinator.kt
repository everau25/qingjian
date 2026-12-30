/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.root.RootCaptureService
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates full JSON backup restore against all background auto-capture producers, in-flight
 * OCR queue workers, floating overlays, full-edit handoffs, and notification baselines (R05).
 *
 * Invariants:
 * - Never holds a database transaction while awaiting or draining coroutines.
 * - Advances [currentGeneration] (starting at `1L`) and sets [isCapturePaused] BEFORE cancelling
 *   and draining in-flight capture work and BEFORE opening `BackupRestoreUseCase.restoreSnapshot`.
 * - Separates DB commit (`dbCommitted` + `restoreFloorMs`, recorded atomically inside
 *   `NonCancellable` so `withContext` resumption cancellation cannot drop the commit fact) from
 *   post-commit cleanup: once DB commits, `finally` ALWAYS completes new-ledger notification
 *   isolation and NEVER triggers rollback rescan of pre-restore notifications (F01).
 * - Releases global [paused] BEFORE watcher unpause+drain so post-floor scans never drop in the
 *   global-paused tail window (F02).
 * - Stashes (suspends without destroying) pending overlays/dedup before DB restore; permanently
 *   discards ONLY on DB commit, and restores/recovers cleanly on true rollback (F03).
 */
class RestoreCaptureCoordinator(
    private val onGenerationBumped: () -> Unit = {},
    private val onPauseAndDrainProducers: suspend () -> Unit = {},
    private val onDiscardOverlays: () -> Unit = {},
    private val onResetAndDrainHandoffs: suspend () -> Unit = {},
    private val onCancelAndDrainQueue: suspend () -> Unit = {},
    private val onRestoreSucceededNotifications: suspend (restoreFloorMs: Long) -> Unit = {},
    private val onRestoreFailedNotifications: suspend () -> Unit = {},
    private val onFenceReleased: suspend (succeeded: Boolean) -> Unit = {},
    private val nowWallMs: () -> Long = System::currentTimeMillis,
    private val settlementDrainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS,
    private val onSuspendOverlaysForRestore: suspend () -> Unit = { onDiscardOverlays() },
    private val onCommitRestoreState: suspend () -> Unit = {},
    private val onRollbackRestoreState: suspend () -> Unit = {},
    private val onSnapshotInterruptedTaskIds: suspend () -> Set<Long>? = { null },
    private val onRollbackRestoreStateWithSnapshot: (suspend (Set<Long>?) -> Unit)? = null,
) : CaptureGenerationPort {

    private val restoreMutex = Mutex()
    private val generation = AtomicLong(1L)
    private val paused = AtomicBoolean(false)
    private val settlementJobs = Collections.synchronizedSet(HashSet<Job>())

    override fun currentGeneration(): Long = generation.get()

    override fun isCapturePaused(): Boolean = paused.get()

    /** Registers an overlay-settlement coroutine so restore fencing can cancel and drain it cleanly. */
    fun trackSettlementJob(job: Job) {
        if (paused.get()) {
            job.cancel()
            return
        }
        settlementJobs.add(job)
        job.invokeOnCompletion { settlementJobs.remove(job) }
        if (paused.get()) {
            job.cancel()
        }
    }

    /**
     * Executes [restoreDb] and [postRestoreInsideFence] inside an exclusive capture restore fence.
     * Callers MUST pre-validate the backup snapshot before invoking this method so malformed files
     * never interrupt active background capture.
     */
    suspend fun <T> runFencedRestore(
        restoreDb: suspend () -> T,
        postRestoreInsideFence: suspend (T) -> Unit = {},
    ): T = restoreMutex.withLock {
        paused.set(true)
        generation.incrementAndGet()
        onGenerationBumped()

        var dbCommitted = false
        var restoreFloorMs = 0L
        var commitStateFinalized = false
        var preRestoreTaskIds: Set<Long>? = null
        try {
            // Strictly outside any DB transaction: pause producers and stash (not destroy) overlays/dedup
            // BEFORE cancelling settlement jobs so cancelled settlement cleanups cannot wipe the stash.
            onPauseAndDrainProducers()
            onSuspendOverlaysForRestore()
            onResetAndDrainHandoffs()
            cancelAndDrainSettlementJobs()
            onCancelAndDrainQueue()
            LocalOcrResultCache.clear()
            preRestoreTaskIds = onSnapshotInterruptedTaskIds()

            currentCoroutineContext().ensureActive()
            // Record dbCommitted + restoreFloorMs inside the same NonCancellable boundary as restoreDb
            // so coroutine cancellation during Room `withTransaction` (`withContext`) return can never
            // drop the commit fact and misroute to rollback rescan (F01).
            val result = withContext(NonCancellable) {
                val committed = restoreDb()
                dbCommitted = true
                restoreFloorMs = nowWallMs()
                committed
            }

            // DB committed: permanently discard stashed pre-restore overlays/dedup now.
            withContext(NonCancellable) {
                onCommitRestoreState()
                commitStateFinalized = true
            }

            // Still fenced: purge old images under lifecycleMutex, remap prefs, reschedule alarms, clear UI state.
            postRestoreInsideFence(result)
            LocalOcrResultCache.clear()
            result
        } finally {
            withContext(NonCancellable) {
                if (dbCommitted) {
                    if (!commitStateFinalized) {
                        runSuspendCatching { onCommitRestoreState() }
                    }
                    LocalOcrResultCache.clear()
                    // Release global paused BEFORE watcher unpause+drain so post-floor scans scheduled
                    // by resumeAfterRestoreSuccess never drop on isCapturePaused() == true (F02).
                    paused.set(false)
                    runSuspendCatching { onRestoreSucceededNotifications(restoreFloorMs) }
                    runSuspendCatching { onFenceReleased(true) }
                } else {
                    val rollbackCandidates = preRestoreTaskIds
                        ?: runSuspendCatching { onSnapshotInterruptedTaskIds() }.getOrNull()
                        ?: emptySet()
                    paused.set(false)
                    runSuspendCatching {
                        val rollbackWithSnapshot = onRollbackRestoreStateWithSnapshot
                        if (rollbackWithSnapshot != null) {
                            rollbackWithSnapshot(rollbackCandidates)
                        } else {
                            onRollbackRestoreState()
                        }
                    }
                    runSuspendCatching { onRestoreFailedNotifications() }
                    runSuspendCatching { onFenceReleased(false) }
                }
            }
        }
    }

    private suspend fun cancelAndDrainSettlementJobs() {
        val snapshot = synchronized(settlementJobs) {
            settlementJobs.toList().also { settlementJobs.clear() }
        }
        snapshot.forEach { it.cancel() }
        if (snapshot.isNotEmpty()) {
            withTimeoutOrNull(settlementDrainTimeoutMs) {
                snapshot.forEach { it.join() }
            }
        }
    }

    companion object {
        private const val DEFAULT_DRAIN_TIMEOUT_MS = 3_000L
    }
}

/** Process-lifetime wiring factory keeping [QingJianApp] cleanly below the 500-line soft limit. */
internal fun createAppRestoreCaptureCoordinator(app: QingJianApp): RestoreCaptureCoordinator =
    RestoreCaptureCoordinator(
        onGenerationBumped = { app.bumpAutoGeneration() },
        onPauseAndDrainProducers = { RootCaptureService.pauseAndDrainForRestore() },
        onSuspendOverlaysForRestore = {
            app.overlayController.suspendAllForRestore()
            app.pendingOverlayDedup.stashForRestore()
        },
        onResetAndDrainHandoffs = {
            app.fullEditHandoff.resetAndDrainForRestore()
        },
        onCancelAndDrainQueue = { app.captureQueue.cancelAndDrainForRestore() },
        onCommitRestoreState = {
            app.pendingOverlayDedup.discardRestoreStash()
            app.overlayController.discardAllForRestore()
        },
        onSnapshotInterruptedTaskIds = {
            app.recognitionTasks.snapshotNonTerminalTaskIdsForRestore()
        },
        onRollbackRestoreStateWithSnapshot = { candidateTaskIds ->
            val restoredTaskIds = CaptureProcessor(app).restoreStashedOverlaysAfterRollback()
            app.recognitionTasks.recoverInterruptedAfterRestoreRollback(
                activeRestoredTaskIds = restoredTaskIds,
                candidateTaskIds = candidateTaskIds,
            )
        },
        onRestoreSucceededNotifications = { floorMs ->
            RootCaptureService.finishRestoreFence(succeeded = true, floorMs = floorMs)
        },
        onRestoreFailedNotifications = {
            RootCaptureService.finishRestoreFence(succeeded = false, floorMs = 0L)
        },
        onFenceReleased = { succeeded ->
            app.onCaptureStateChanged()
            if (!succeeded) {
                runSuspendCatching { app.captureQueue.resume() }
            }
        },
        nowWallMs = app.clock::nowMillis,
    )

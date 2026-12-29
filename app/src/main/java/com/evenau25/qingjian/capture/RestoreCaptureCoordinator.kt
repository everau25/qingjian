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
 * - Releases the restore fence unconditionally in `finally` on both success and failure/rollback
 *   so a failed restore leaves background capture 100% operational.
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

        var succeeded = false
        try {
            // Strictly outside any DB transaction: pause producers and drain all in-flight work.
            onPauseAndDrainProducers()
            onDiscardOverlays()
            onResetAndDrainHandoffs()
            cancelAndDrainSettlementJobs()
            onCancelAndDrainQueue()
            LocalOcrResultCache.clear()

            val result = restoreDb()

            // Still fenced: purge old images under lifecycleMutex, remap prefs, clear UI state.
            postRestoreInsideFence(result)
            LocalOcrResultCache.clear()
            onRestoreSucceededNotifications(nowWallMs())
            succeeded = true
            result
        } finally {
            withContext(NonCancellable) {
                paused.set(false)
                if (!succeeded) {
                    runSuspendCatching { onRestoreFailedNotifications() }
                }
                runSuspendCatching { onFenceReleased(succeeded) }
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
        onDiscardOverlays = { app.overlayController.discardAllForRestore() },
        onResetAndDrainHandoffs = {
            app.fullEditHandoff.resetAndDrainForRestore()
            app.pendingOverlayDedup.clearAll()
        },
        onCancelAndDrainQueue = { app.captureQueue.cancelAndDrainForRestore() },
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

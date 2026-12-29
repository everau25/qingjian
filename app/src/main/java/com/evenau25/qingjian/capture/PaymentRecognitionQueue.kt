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

import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.util.runSuspendCatching
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.RecognitionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections

/**
 * Bounded (`MAX_PENDING = 8`), single-permit (`Semaphore(1)`) offline recognition queue.
 *
 * - Launches work with [CoroutineStart.LAZY] so cancellation before body entry still triggers
 *   `invokeOnCompletion` cleanup.
 * - Strictly marks tasks [RecognitionTaskStatus.CANCELLED] in [RecognitionTaskPort] BEFORE
 *   calling `job.cancel()` on [cancelAutomatic] / [cancelAll].
 * - Runs ephemeral image cleanup and [resume] strictly on `Dispatchers.IO`.
 */
class PaymentRecognitionQueue(
    private val scope: CoroutineScope,
    private val tasks: RecognitionTaskPort,
    private val feedback: CaptureFeedbackPort,
    private val taskRecovery: () -> Deferred<Unit>,
    private val settingsProvider: () -> CaptureSettingsSnapshot,
    private val hasCapturePermission: () -> Boolean,
    private val autoGeneration: (String) -> Long,
    private val processorFactory: () -> CaptureProcessor,
    private val onTaskCleanup: suspend (Long) -> Unit = {},
    private val onStateChanged: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isCapturePaused: () -> Boolean = { false },
    private val captureGeneration: () -> Long = { 0L },
) {
    constructor(
        host: CaptureRuntimeHost,
        hasCapturePermission: () -> Boolean,
    ) : this(
        scope = host.applicationScope,
        tasks = host.recognitionTasks,
        feedback = host.captureFeedback,
        taskRecovery = { host.taskRecovery },
        settingsProvider = host::settingsSnapshot,
        hasCapturePermission = hasCapturePermission,
        autoGeneration = host::autoGeneration,
        processorFactory = { CaptureProcessor(host) },
        onTaskCleanup = { taskId -> host.cleanupTerminalTaskImage(taskId) },
        onStateChanged = host::onCaptureStateChanged,
        isCapturePaused = host::isCapturePausedForRestore,
        captureGeneration = host::captureGeneration,
    )

    private data class Entry(
        val pkg: String,
        val job: Job,
    )

    private val jobs = LinkedHashMap<Long, Entry>()
    private val finishedTaskIds = LinkedHashSet<Long>()
    private val externallyCancelled = Collections.synchronizedSet(HashSet<Long>())
    private val modelPermit = Semaphore(1)

    private fun recordFinishedLocked(taskId: Long) {
        finishedTaskIds.remove(taskId)
        finishedTaskIds.add(taskId)
        while (finishedTaskIds.size > MAX_RECENT_FINISHED_IDS) {
            val oldest = finishedTaskIds.iterator().next()
            finishedTaskIds.remove(oldest)
        }
    }

    @Synchronized
    fun hasCapacity(): Boolean = jobs.size < MAX_PENDING

    @Synchronized
    fun size(): Int = jobs.size

    @Synchronized
    fun activeTaskIds(): Set<Long> = jobs.keys.toSet()

    @Synchronized
    fun enqueue(
        descriptor: QueuedTaskDescriptor,
        factory: () -> CaptureProcessor = processorFactory,
    ): Boolean {
        if (isCapturePaused()) return false
        val id = descriptor.taskId
        if (jobs.containsKey(id) || id in finishedTaskIds) return true
        if (!hasCapacity()) return false
        val automatic = descriptor.origin.startsWith("payment_auto:")
        val pkg = descriptor.origin.substringAfter(':', descriptor.origin)
        val epoch = autoGeneration(pkg)
        val captureGen = captureGeneration()

        fun allowed(): Boolean {
            if (isCapturePaused() || captureGeneration() != captureGen) return false
            if (id in externallyCancelled) return false
            if (!hasCapturePermission()) return false
            if (!automatic) return false
            return settingsProvider().autoAllowed(pkg) && autoGeneration(pkg) == epoch
        }

        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                taskRecovery().await()
                modelPermit.withPermit {
                    if (!allowed()) throw CancellationException("识别授权已关闭")
                    val image = tasks.readImage(id)
                        ?: throw RecognitionException("本次截图已失效，请重新补录")
                    if (!allowed()) throw CancellationException("识别授权已关闭")
                    feedback.showLoading(id, "正在识别…")
                    factory().processPrepared(image, descriptor, captureGen, ::allowed)
                }
            } catch (_: CancellationException) {
                if (externallyCancelled.add(id) && !isCapturePaused() && captureGeneration() == captureGen) {
                    withContext(NonCancellable) {
                        runSuspendCatching {
                            tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, "识别已停止，未新增账单")
                        }
                    }
                }
            } catch (error: Exception) {
                val message = (error as? RecognitionException)?.userMessage ?: "识别失败，请重新补录"
                if (id !in externallyCancelled && !isCapturePaused() && captureGeneration() == captureGen) {
                    runSuspendCatching { tasks.markTerminal(id, RecognitionTaskStatus.FAILED, message) }
                    if (allowed()) feedback.showTerminalNotice(message)
                }
            }
        }

        jobs[id] = Entry(pkg = pkg, job = work)
        work.invokeOnCompletion {
            synchronized(this@PaymentRecognitionQueue) {
                jobs.remove(id)
                if (!isCapturePaused() && captureGeneration() == captureGen) {
                    recordFinishedLocked(id)
                }
            }
            externallyCancelled.remove(id)
            onStateChanged()
            if (!isCapturePaused() && captureGeneration() == captureGen) {
                scope.launch(ioDispatcher) {
                    if (isCapturePaused() || captureGeneration() != captureGen) return@launch
                    runSuspendCatching { onTaskCleanup(id) }
                    if (!isCapturePaused() && captureGeneration() == captureGen) {
                        runSuspendCatching { resume() }
                    }
                }
            }
        }
        work.start()
        return true
    }

    /** Re-enqueues surviving queued tasks after recovery completes and permission is active. */
    suspend fun resume(
        factory: () -> CaptureProcessor = processorFactory,
        awaitRecovery: Boolean = false,
    ) {
        if (isCapturePaused()) return
        val recovery = taskRecovery()
        if (awaitRecovery && !recovery.isCompleted) {
            try {
                recovery.await()
            } catch (cancelled: CancellationException) {
                if (!recovery.isCancelled) throw cancelled
                return
            } catch (_: Throwable) {
                return
            }
        }
        if (!recovery.isCompleted || recovery.isCancelled) return
        if (!hasCapturePermission()) return
        val pending = tasks.pendingQueued()
        val settings = settingsProvider()
        for (descriptor in pending) {
            val id = descriptor.taskId
            val alreadyTrackedOrDone = synchronized(this) { jobs.containsKey(id) || id in finishedTaskIds }
            if (alreadyTrackedOrDone) continue
            val pkg = descriptor.origin.substringAfter(':', "")
            val allowed = descriptor.origin.startsWith("payment_auto:") && settings.autoAllowed(pkg)
            if (!allowed) {
                synchronized(this) { recordFinishedLocked(id) }
                tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, "识别授权已关闭，未新增账单")
                continue
            }
            if (!hasCapacity()) break
            enqueue(descriptor, factory)
        }
    }

    /** Marks matching automatic tasks `CANCELLED` in [RecognitionTaskPort] strictly BEFORE cancelling jobs. */
    suspend fun cancelAutomatic(pkg: String? = null) {
        val pendingIds = tasks.pendingQueued()
            .filter { it.origin.startsWith("payment_auto:") && (pkg == null || it.origin == "payment_auto:$pkg") }
            .map { it.taskId }
        val activeMatches = synchronized(this) {
            jobs.entries
                .filter { pkg == null || it.value.pkg == pkg }
                .map { it.key to it.value.job }
        }
        val allIds = LinkedHashSet<Long>(pendingIds.size + activeMatches.size).apply {
            addAll(pendingIds)
            activeMatches.forEach { add(it.first) }
        }
        for (id in allIds) {
            externallyCancelled.add(id)
            synchronized(this) { recordFinishedLocked(id) }
            LocalOcrResultCache.remove(id)
            runSuspendCatching { tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, "自动识别已关闭，未新增账单") }
        }
        for ((_, job) in activeMatches) {
            job.cancel()
        }
    }

    suspend fun cancelAll() = cancelAutomatic()

    /**
     * Cancels and drains all active queue jobs before full backup restore (R05), clearing
     * in-memory finished-ID tracking so restored/post-restore tasks never collide.
     */
    suspend fun cancelAndDrainForRestore(drainTimeoutMs: Long = RESTORE_DRAIN_TIMEOUT_MS) {
        val activeJobs = synchronized(this) {
            jobs.entries.map { (id, entry) ->
                externallyCancelled.add(id)
                LocalOcrResultCache.remove(id)
                entry.job
            }
        }
        LocalOcrResultCache.clear()
        activeJobs.forEach { it.cancel() }
        if (activeJobs.isNotEmpty()) {
            withTimeoutOrNull(drainTimeoutMs) {
                activeJobs.forEach { it.join() }
            }
        }
        synchronized(this) {
            finishedTaskIds.clear()
            externallyCancelled.clear()
        }
    }

    companion object {
        const val MAX_PENDING = 8
        private const val MAX_RECENT_FINISHED_IDS = 512
        private const val RESTORE_DRAIN_TIMEOUT_MS = 3_000L
    }
}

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

import com.evenau25.qingjian.core.CapturePrivacy
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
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
import java.time.ZoneId
import java.util.Collections

/**
 * Bounded (`MAX_PENDING = 8`), single-permit (`Semaphore(1)`) offline recognition queue.
 *
 * - Launches work with [CoroutineStart.LAZY] so cancellation before body entry still triggers
 *   `invokeOnCompletion` cleanup.
 * - Strictly marks tasks [RecognitionTaskStatus.CANCELLED] in [RecognitionTaskPort] BEFORE
 *   calling `job.cancel()` on [cancelAutomatic] / [cancelShake] / [cancelAll].
 * - Runs ephemeral image cleanup and [resume] strictly on `Dispatchers.IO`.
 */
class PaymentRecognitionQueue(
    private val scope: CoroutineScope,
    private val tasks: RecognitionTaskPort,
    private val feedback: CaptureFeedbackPort,
    private val taskRecovery: () -> Deferred<Unit>,
    private val settingsProvider: () -> CaptureSettingsSnapshot,
    private val hasCapturePermission: () -> Boolean,
    private val recognitionGeneration: () -> Long,
    private val autoGeneration: (String) -> Long,
    private val shakeGeneration: () -> Long,
    private val processorFactory: () -> CaptureProcessor,
    private val onCleanup: suspend (Set<Long>) -> Unit = {},
    private val onStateChanged: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
        recognitionGeneration = { host.recognitionSession.generation },
        autoGeneration = host::autoGeneration,
        shakeGeneration = host::shakeGeneration,
        processorFactory = { CaptureProcessor(host) },
        onCleanup = { activeIds -> host.taskImageCache.cleanup(activeIds) },
        onStateChanged = host::onCaptureStateChanged,
    )

    private data class Entry(
        val automatic: Boolean,
        val pkg: String,
        val job: Job,
    )

    private val jobs = LinkedHashMap<Long, Entry>()
    private val externallyCancelled = Collections.synchronizedSet(HashSet<Long>())
    private val modelPermit = Semaphore(1)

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
        val id = descriptor.taskId
        if (jobs.containsKey(id)) return true
        if (!hasCapacity()) return false
        val automatic = descriptor.origin.startsWith("payment_auto:")
        val isManualTile = descriptor.origin.startsWith("qs_tile:")
        val pkg = descriptor.origin.substringAfter(':', descriptor.origin)
        val epoch = if (automatic) autoGeneration(pkg) else shakeGeneration()
        val recEpoch = recognitionGeneration()

        fun allowed(): Boolean {
            if (id in externallyCancelled) return false
            if (recognitionGeneration() != recEpoch) return false
            if (!hasCapturePermission()) return false
            val settings = settingsProvider()
            return when {
                automatic -> settings.autoAllowed(pkg) && autoGeneration(pkg) == epoch
                isManualTile -> CapturePrivacy.manualPackageAllowed(pkg)
                else -> settings.shakeEnabled && shakeGeneration() == epoch
            }
        }

        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                taskRecovery().await()
                modelPermit.withPermit {
                    if (!allowed()) throw CancellationException("识别授权已关闭")
                    val image = tasks.readImage(id)
                        ?: throw RecognitionException("本次截图已失效，请重新补录")
                    feedback.showLoading(id, "正在识别…")
                    factory().processPrepared(image, descriptor, ::allowed)
                }
            } catch (_: CancellationException) {
                if (externallyCancelled.add(id)) {
                    withContext(NonCancellable) {
                        runCatching {
                            tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, "识别已停止，未新增账单")
                        }
                    }
                }
            } catch (error: Exception) {
                val message = (error as? RecognitionException)?.userMessage ?: "识别失败，请重新补录"
                if (id !in externallyCancelled) {
                    runCatching { tasks.markTerminal(id, RecognitionTaskStatus.FAILED, message) }
                    if (allowed()) feedback.showTerminalNotice(message)
                }
            }
        }

        jobs[id] = Entry(automatic = automatic, pkg = pkg, job = work)
        work.invokeOnCompletion {
            synchronized(this@PaymentRecognitionQueue) {
                jobs.remove(id)
            }
            externallyCancelled.remove(id)
            onStateChanged()
            scope.launch(ioDispatcher) {
                val active = activeTaskIds()
                runCatching { onCleanup(active) }
                runCatching { resume() }
            }
        }
        work.start()
        return true
    }

    /** Re-enqueues surviving queued tasks after recovery completes and permission is active. */
    suspend fun resume(factory: () -> CaptureProcessor = processorFactory) {
        val recovery = taskRecovery()
        if (!recovery.isCompleted || recovery.isCancelled) return
        if (!hasCapturePermission()) return
        val pending = tasks.pendingQueued()
        val settings = settingsProvider()
        for (descriptor in pending) {
            val id = descriptor.taskId
            val alreadyTracked = synchronized(this) { jobs.containsKey(id) }
            if (alreadyTracked) continue
            val automatic = descriptor.origin.startsWith("payment_auto:")
            val isManualTile = descriptor.origin.startsWith("qs_tile:")
            val pkg = descriptor.origin.substringAfter(':', "")
            val allowed = when {
                automatic -> settings.autoAllowed(pkg)
                isManualTile -> CapturePrivacy.manualPackageAllowed(pkg)
                else -> descriptor.origin.startsWith("shake:") &&
                    CapturePrivacy.manualPackageAllowed(pkg) &&
                    settings.shakeEnabled
            }
            if (!allowed) {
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
                .filter { it.value.automatic && (pkg == null || it.value.pkg == pkg) }
                .map { it.key to it.value.job }
        }
        cancelTargets(pendingIds, activeMatches, "自动识别已关闭，未新增账单")
    }

    /** Marks matching shake/manual tasks `CANCELLED` in [RecognitionTaskPort] strictly BEFORE cancelling jobs. */
    suspend fun cancelShake() {
        val pendingIds = tasks.pendingQueued()
            .filter { it.origin.startsWith("shake:") }
            .map { it.taskId }
        val activeMatches = synchronized(this) {
            jobs.entries
                .filter { !it.value.automatic }
                .map { it.key to it.value.job }
        }
        cancelTargets(pendingIds, activeMatches, "摇一摇已关闭，未新增账单")
    }

    suspend fun cancelAll() {
        cancelAutomatic()
        cancelShake()
    }

    private suspend fun cancelTargets(
        pendingIds: List<Long>,
        activeMatches: List<Pair<Long, Job>>,
        message: String,
    ) {
        val allIds = LinkedHashSet<Long>(pendingIds.size + activeMatches.size).apply {
            addAll(pendingIds)
            activeMatches.forEach { add(it.first) }
        }
        for (id in allIds) {
            externallyCancelled.add(id)
            LocalOcrResultCache.remove(id)
            runCatching { tasks.markTerminal(id, RecognitionTaskStatus.CANCELLED, message) }
        }
        for ((_, job) in activeMatches) {
            job.cancel()
        }
    }

    companion object {
        const val MAX_PENDING = 8

        /** Only freshly saved posted bills advance `CaptureHealth` last-success metadata. */
        fun shouldRecordCaptureHealthSuccess(result: CaptureIngestResult, message: String): Boolean =
            result is CaptureIngestResult.Saved && message.startsWith("已记账 ¥")

        /**
         * Pure completion-message formatter shared by runtime delivery and JVM tests.
         * Duplicate results NEVER emit a misleading `"已记账 ¥..."` message.
         */
        fun formatCompletedMessage(
            result: CaptureIngestResult,
            linkedRecordId: Long? = null,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): String = when (result) {
            is CaptureIngestResult.Saved -> {
                val summary = result.summary
                when {
                    linkedRecordId != null && summary.transactionId != linkedRecordId -> "账单已移除，未新增记账"
                    summary.reviewState == TransactionReviewState.REVIEW -> "金额待核对，请打开账单"
                    else -> "已记账 ¥${Money.display(summary.amountCents)}"
                }
            }

            is CaptureIngestResult.DuplicateSkipped ->
                CaptureProcessor.duplicateTaskMessage(
                    record = result.existing,
                    enrichedMerchant = result.enrichedMerchant,
                    nowMs = nowMs,
                    zone = zone,
                )

            is CaptureIngestResult.Skipped -> result.reason
        }
    }
}

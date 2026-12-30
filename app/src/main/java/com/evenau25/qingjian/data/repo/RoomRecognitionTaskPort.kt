/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.data.repo

import androidx.room.withTransaction
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.data.AtomicFileWriter
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.db.RecognitionTaskDao
import com.evenau25.qingjian.data.db.RecognitionTaskEntity
import com.evenau25.qingjian.data.db.toDomain
import com.evenau25.qingjian.data.db.toQueuedDescriptor
import com.evenau25.qingjian.domain.model.RecognitionTask
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Ephemeral image storage contract for active OCR tasks under `cacheDir/ocr_queue/task_<id>.jpg`. */
interface TaskImageStorage {
    fun write(taskId: Long, jpegBytes: ByteArray): Boolean
    fun read(taskId: Long): ByteArray?
    fun exists(taskId: Long): Boolean
    fun delete(taskId: Long)
    fun purgeExcept(keepTaskIds: Set<Long>)
}

/** Default ephemeral JPEG store under `<cacheDir>/ocr_queue/task_<id>.jpg`. */
class FileTaskImageStorage(
    cacheDir: File,
) : TaskImageStorage {
    private val queueDir: File = File(cacheDir, QUEUE_DIR_NAME)

    override fun write(taskId: Long, jpegBytes: ByteArray): Boolean = runCatching {
        if (jpegBytes.isEmpty()) return false
        AtomicFileWriter.writeBytes(fileFor(taskId), jpegBytes)
        true
    }.getOrDefault(false)

    override fun read(taskId: Long): ByteArray? = runCatching {
        val file = fileFor(taskId)
        if (file.isFile) file.readBytes() else null
    }.getOrNull()

    override fun exists(taskId: Long): Boolean = fileFor(taskId).let { it.isFile && it.length() > 0L }

    override fun delete(taskId: Long) {
        runCatching { fileFor(taskId).delete() }
        runCatching { File(queueDir, "task_$taskId.jpg.tmp").delete() }
    }

    override fun purgeExcept(keepTaskIds: Set<Long>) {
        val files = queueDir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val match = TASK_FILE_REGEX.matchEntire(file.name)
            val id = match?.groupValues?.get(1)?.toLongOrNull()
            if (id == null || id !in keepTaskIds) {
                runCatching { file.delete() }
            }
        }
    }

    private fun fileFor(taskId: Long): File = File(queueDir, "task_$taskId.jpg")

    companion object {
        const val QUEUE_DIR_NAME: String = "ocr_queue"
        private val TASK_FILE_REGEX: Regex = Regex("""^task_(\d+)\.jpg(?:\.tmp)?$""")
    }
}

/** Room-backed [RecognitionTaskPort] with automatic ephemeral JPEG cleanup on terminal states. */
class RoomRecognitionTaskPort(
    private val database: QingJianDatabase,
    private val imageStorage: TaskImageStorage,
    private val dao: RecognitionTaskDao = database.recognitionTaskDao(),
    private val clock: ClockPort = SystemClockPort,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RecognitionTaskPort {

    private val lifecycleMutex = Mutex()
    private val sessionFirstTaskId = AtomicLong(Long.MAX_VALUE)

    /**
     * Inserts a new `CAPTURING` task and records the current session's lower task-id watermark
     * atomically under [lifecycleMutex]. Must not be called from inside an active Room transaction.
     */
    override suspend fun create(
        source: Source,
        origin: String,
        allowIncome: Boolean,
        paymentIdentity: String?,
        livePaymentAtMs: Long?,
    ): Long = lifecycleMutex.withLock {
        val nowMs = clock.nowMillis()
        val id = dao.insert(
            RecognitionTaskEntity(
                source = source.name,
                origin = origin,
                status = RecognitionTaskStatus.CAPTURING.name,
                message = "准备截屏识别",
                allowIncome = allowIncome,
                paymentIdentity = paymentIdentity,
                livePaymentAtMs = livePaymentAtMs,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            ),
        )
        sessionFirstTaskId.updateAndGet { prev -> minOf(prev, id) }
        id
    }

    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean {
        val current = dao.getById(taskId) ?: return false
        if (current.status != RecognitionTaskStatus.CAPTURING.name) return false

        val written = withContext(ioDispatcher) { imageStorage.write(taskId, jpegBytes) }
        if (!written) return false

        val updated = try {
            dao.transitionCapturingToQueued(
                taskId = taskId,
                message = "等待识别",
                updatedAtMs = clock.nowMillis(),
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + ioDispatcher) { imageStorage.delete(taskId) }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable + ioDispatcher) { imageStorage.delete(taskId) }
            throw error
        }
        if (updated == 0) {
            withContext(ioDispatcher) { imageStorage.delete(taskId) }
            return false
        }
        return true
    }

    override suspend fun markRecognizing(taskId: Long) {
        dao.updateActiveStatus(
            taskId = taskId,
            status = RecognitionTaskStatus.RECOGNIZING.name,
            message = "识别中",
            updatedAtMs = clock.nowMillis(),
        )
    }

    override suspend fun markPendingOverlay(taskId: Long, message: String) {
        dao.updateActiveStatus(
            taskId = taskId,
            status = RecognitionTaskStatus.PENDING_OVERLAY.name,
            message = message,
            updatedAtMs = clock.nowMillis(),
        )
    }

    override suspend fun markTerminal(
        taskId: Long,
        status: RecognitionTaskStatus,
        message: String,
        transactionId: Long?,
        decisionJson: String?,
    ) {
        require(status.isTerminal) { "Expected terminal RecognitionTaskStatus, got $status" }
        dao.markTerminal(
            taskId = taskId,
            status = status.name,
            message = message,
            transactionId = transactionId,
            decisionJson = decisionJson,
            updatedAtMs = clock.nowMillis(),
        )
        withContext(ioDispatcher) { imageStorage.delete(taskId) }
    }

    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> =
        dao.getPendingQueued().map { it.toQueuedDescriptor() }

    override suspend fun readImage(taskId: Long): ByteArray? =
        withContext(ioDispatcher) { imageStorage.read(taskId) }

    /**
     * Deletes ONLY [taskId]'s ephemeral image if the task is already terminal (or absent in DB).
     * Never scans the directory or touches any other in-flight or DB-queued task's image.
     */
    suspend fun cleanupTerminalImage(taskId: Long) {
        val row = dao.getById(taskId)
        val status = row?.let { raw ->
            RecognitionTaskStatus.entries.firstOrNull { it.name == raw.status }
        }
        if (row == null || status == null || status.isTerminal) {
            withContext(ioDispatcher) { imageStorage.delete(taskId) }
        }
    }

    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = lifecycleMutex.withLock {
        val nowMs = clock.nowMillis()
        val recordedMin = sessionFirstTaskId.get().takeIf { it != Long.MAX_VALUE }
        val effectiveMinTaskId = when {
            sessionMinTaskId != null && recordedMin != null -> minOf(sessionMinTaskId, recordedMin)
            sessionMinTaskId != null -> sessionMinTaskId
            else -> recordedMin
        }
        val keepIds = database.withTransaction {
            val active = dao.getNonTerminal()
            val survivingQueued = LinkedHashSet<Long>()
            for (task in active) {
                if (effectiveMinTaskId != null && task.id >= effectiveMinTaskId) {
                    survivingQueued += task.id
                    continue
                }
                val hasImage = imageStorage.exists(task.id)
                when (task.status) {
                    RecognitionTaskStatus.QUEUED.name -> {
                        if (hasImage) {
                            survivingQueued += task.id
                        } else {
                            dao.markTerminal(
                                taskId = task.id,
                                status = RecognitionTaskStatus.FAILED.name,
                                message = "待识别图片已失效",
                                transactionId = null,
                                decisionJson = null,
                                updatedAtMs = nowMs,
                            )
                        }
                    }
                    RecognitionTaskStatus.RECOGNIZING.name -> {
                        if (hasImage) {
                            dao.updateActiveStatus(
                                taskId = task.id,
                                status = RecognitionTaskStatus.QUEUED.name,
                                message = "重启后等待重试",
                                updatedAtMs = nowMs,
                            )
                            survivingQueued += task.id
                        } else {
                            dao.markTerminal(
                                taskId = task.id,
                                status = RecognitionTaskStatus.FAILED.name,
                                message = "待识别图片已失效",
                                transactionId = null,
                                decisionJson = null,
                                updatedAtMs = nowMs,
                            )
                        }
                    }
                    else -> {
                        dao.markTerminal(
                            taskId = task.id,
                            status = RecognitionTaskStatus.CANCELLED.name,
                            message = "应用重启已中断",
                            transactionId = null,
                            decisionJson = null,
                            updatedAtMs = nowMs,
                        )
                    }
                }
            }
            survivingQueued
        }
        withContext(ioDispatcher) { imageStorage.purgeExcept(keepIds) }
    }

    /** Prunes terminal recognition tasks older than [cutoffMs] and trims remaining terminal rows to [maxRows]. */
    suspend fun pruneTerminalTasks(cutoffMs: Long, maxRows: Int): Int {
        val safeMax = maxRows.coerceAtLeast(0)
        return database.withTransaction {
            val expired = dao.purgeTerminalOlderThan(cutoffMs)
            val trimmed = dao.trimTerminalToLatest(safeMax)
            expired + trimmed
        }
    }

    /** Deletes all recognition task rows and purges every cached ephemeral task image. */
    suspend fun clearAll() = lifecycleMutex.withLock {
        dao.clearAll()
        sessionFirstTaskId.set(Long.MAX_VALUE)
        withContext(ioDispatcher) { imageStorage.purgeExcept(emptySet()) }
    }

    /**
     * Purges stale pre-restore ephemeral task images under [lifecycleMutex] after `restoreSnapshot`
     * commits while preserving any post-restore non-terminal task images (R05).
     */
    suspend fun purgeImagesAfterRestore() = lifecycleMutex.withLock {
        sessionFirstTaskId.set(Long.MAX_VALUE)
        val keepIds = dao.getNonTerminal().map { it.id }.toSet()
        withContext(ioDispatcher) { imageStorage.purgeExcept(keepIds) }
    }

    override suspend fun snapshotNonTerminalTaskIdsForRestore(): Set<Long> = lifecycleMutex.withLock {
        dao.getNonTerminal().map { it.id }.toSet()
    }

    /**
     * Recovers screenshot tasks interrupted by a failed/rolled-back full restore under
     * [lifecycleMutex] so `RECOGNIZING` / un-restored `PENDING_OVERLAY` / `CAPTURING` tasks never
     * remain stranded as zombies when `PaymentRecognitionQueue.resume()` only polls `QUEUED` (F03).
     * When [candidateTaskIds] is provided (P1-1), ONLY tasks snapshotted before global capture
     * unpaused are swept so brand-new post-unpause `CAPTURING` tasks are never cancelled or purged;
     * an empty set short-circuits immediately without opening a DB transaction or touching images.
     */
    override suspend fun recoverInterruptedAfterRestoreRollback(
        activeRestoredTaskIds: Set<Long>,
        candidateTaskIds: Set<Long>?,
    ) {
        if (candidateTaskIds != null && candidateTaskIds.isEmpty()) return
        lifecycleMutex.withLock {
            val nowMs = clock.nowMillis()
            val imagesToDelete = mutableListOf<Long>()
            database.withTransaction {
                val active = dao.getNonTerminal()
                for (task in active) {
                    if (candidateTaskIds != null && task.id !in candidateTaskIds) continue
                    val hasImage = imageStorage.exists(task.id)
                    when (task.status) {
                        RecognitionTaskStatus.QUEUED.name -> {
                            if (!hasImage) {
                                dao.markTerminal(
                                    taskId = task.id,
                                    status = RecognitionTaskStatus.FAILED.name,
                                    message = "待识别图片已失效",
                                    transactionId = null,
                                    decisionJson = null,
                                    updatedAtMs = nowMs,
                                )
                                imagesToDelete += task.id
                            }
                        }
                        RecognitionTaskStatus.RECOGNIZING.name -> {
                            if (hasImage) {
                                dao.updateActiveStatus(
                                    taskId = task.id,
                                    status = RecognitionTaskStatus.QUEUED.name,
                                    message = "恢复取消后等待重试",
                                    updatedAtMs = nowMs,
                                )
                            } else {
                                dao.markTerminal(
                                    taskId = task.id,
                                    status = RecognitionTaskStatus.FAILED.name,
                                    message = "待识别图片已失效",
                                    transactionId = null,
                                    decisionJson = null,
                                    updatedAtMs = nowMs,
                                )
                                imagesToDelete += task.id
                            }
                        }
                        RecognitionTaskStatus.PENDING_OVERLAY.name -> {
                            if (task.id in activeRestoredTaskIds) continue
                            if (hasImage) {
                                dao.updateActiveStatus(
                                    taskId = task.id,
                                    status = RecognitionTaskStatus.QUEUED.name,
                                    message = "恢复取消后等待重试",
                                    updatedAtMs = nowMs,
                                )
                            } else {
                                dao.markTerminal(
                                    taskId = task.id,
                                    status = RecognitionTaskStatus.CANCELLED.name,
                                    message = "恢复中断，请重新补录",
                                    transactionId = null,
                                    decisionJson = null,
                                    updatedAtMs = nowMs,
                                )
                                imagesToDelete += task.id
                            }
                        }
                        else -> {
                            dao.markTerminal(
                                taskId = task.id,
                                status = RecognitionTaskStatus.CANCELLED.name,
                                message = "恢复中断，未完成截屏",
                                transactionId = null,
                                decisionJson = null,
                                updatedAtMs = nowMs,
                            )
                            imagesToDelete += task.id
                        }
                    }
                }
            }
            if (imagesToDelete.isNotEmpty()) {
                withContext(ioDispatcher) { imagesToDelete.forEach(imageStorage::delete) }
            }
        }
    }

    /** Recent task stream for the Root Center diagnostics card. */
    fun observeRecent(limit: Int = 5): Flow<List<RecognitionTask>> =
        dao.observeRecent(limit.coerceAtLeast(0)).map { rows -> rows.map { it.toDomain() } }

    /** One-shot recent task snapshot for Zero-PII diagnostic bundle exports. */
    suspend fun getRecent(limit: Int = 50): List<RecognitionTask> =
        dao.getRecent(limit.coerceAtLeast(0)).map { it.toDomain() }
}

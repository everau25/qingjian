/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * Ephemeral on-disk JPEG store under `cacheDir/ocr_queue/task_<id>.jpg`.
 * Holds compressed screenshots strictly while a recognition task is active;
 * files are deleted immediately on terminal task status and purged on app startup.
 */
class TaskImageCache(
    private val directory: File,
) {
    constructor(context: Context) : this(File(context.applicationContext.cacheDir, QUEUE_DIR_NAME))

    @Synchronized
    fun write(taskId: Long, jpegBytes: ByteArray): Boolean {
        val target = fileFor(taskId) ?: return false
        return try {
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                return false
            }
            val tmp = File(directory, "${target.name}.tmp")
            tmp.writeBytes(jpegBytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(jpegBytes)
                tmp.delete()
            }
            true
        } catch (_: IOException) {
            target.delete()
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @Synchronized
    fun read(taskId: Long): ByteArray? {
        val target = fileFor(taskId) ?: return null
        if (!target.isFile) return null
        return runCatching { target.readBytes() }.getOrNull()
    }

    @Synchronized
    fun delete(taskId: Long): Boolean {
        val target = fileFor(taskId) ?: return false
        if (!target.exists()) return true
        return runCatching { target.delete() }.getOrDefault(false)
    }

    @Synchronized
    fun exists(taskId: Long): Boolean {
        val target = fileFor(taskId) ?: return false
        return target.isFile
    }

    /** Deletes every queued JPEG whose task ID is not in [activeTaskIds], plus stray `.tmp` files. */
    @Synchronized
    fun cleanup(activeTaskIds: Set<Long> = emptySet()): Int {
        if (!directory.isDirectory) return 0
        val children = directory.listFiles() ?: return 0
        var removed = 0
        for (child in children) {
            if (!child.isFile) continue
            val taskId = parseTaskId(child.name)
            if (taskId == null || taskId !in activeTaskIds) {
                if (runCatching { child.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        return removed
    }

    /** Removes all ephemeral queued screenshots (used on cold startup after recovery or shutdown). */
    fun purgeAll(): Int = cleanup(emptySet())

    internal fun fileFor(taskId: Long): File? {
        if (taskId <= 0L) return null
        return File(directory, "$FILE_PREFIX$taskId$FILE_SUFFIX")
    }

    companion object {
        const val QUEUE_DIR_NAME = "ocr_queue"
        private const val FILE_PREFIX = "task_"
        private const val FILE_SUFFIX = ".jpg"

        internal fun parseTaskId(fileName: String): Long? {
            if (!fileName.startsWith(FILE_PREFIX) || !fileName.endsWith(FILE_SUFFIX)) return null
            val raw = fileName.substring(FILE_PREFIX.length, fileName.length - FILE_SUFFIX.length)
            return raw.toLongOrNull()?.takeIf { it > 0L }
        }
    }
}

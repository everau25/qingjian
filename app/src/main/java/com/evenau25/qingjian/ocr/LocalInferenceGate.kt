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
package com.evenau25.qingjian.ocr

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Ephemeral in-memory cache of RAM-only [LocalOcrResult] keyed by `taskId` so
 * [LocalRecognitionClient] skips a redundant second full-frame PP-OCRv6 pass right after
 * `RootCaptureService` already ran OCR on the same frame.
 * Entries are single-use (removed on [take]), bounded to [maxEntries], and expire after [ttlMs].
 */
class EphemeralOcrResultCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(ttlMs >= 0L) { "ttlMs must be non-negative" }
        require(maxEntries >= 1) { "maxEntries must be at least 1" }
    }

    private data class Entry(val result: LocalOcrResult, val expiresAtMs: Long)

    private val entries = LinkedHashMap<Long, Entry>()

    @Synchronized
    fun put(taskId: Long, result: LocalOcrResult) {
        val now = nowMs()
        pruneExpiredLocked(now)
        entries.remove(taskId)
        val expiresAt = if (Long.MAX_VALUE - now < ttlMs) Long.MAX_VALUE else now + ttlMs
        entries[taskId] = Entry(result, expiresAt)
        while (entries.size > maxEntries) {
            val eldest = entries.entries.iterator().next().key
            entries.remove(eldest)
        }
    }

    @Synchronized
    fun take(taskId: Long): LocalOcrResult? {
        val now = nowMs()
        val entry = entries.remove(taskId)
        pruneExpiredLocked(now)
        return entry?.takeIf { now <= it.expiresAtMs }?.result
    }

    @Synchronized
    fun remove(taskId: Long) {
        entries.remove(taskId)
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int {
        pruneExpiredLocked(nowMs())
        return entries.size
    }

    private fun pruneExpiredLocked(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (now > iterator.next().value.expiresAtMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 30_000L
        const val MAX_ENTRIES = 16
    }
}

/** Process-wide ephemeral OCR result pass-through cache. */
object LocalOcrResultCache {
    private val store = EphemeralOcrResultCache()

    fun put(taskId: Long, result: LocalOcrResult) = store.put(taskId, result)
    fun take(taskId: Long): LocalOcrResult? = store.take(taskId)
    fun remove(taskId: Long) = store.remove(taskId)
    fun clear() = store.clear()
    fun size(): Int = store.size()
}

/**
 * Serializes offline PP-OCRv6 inference behind a single [Semaphore] permit across imports,
 * live captures, and startup recovery.
 *
 * The operation is intentionally synchronous inside the permit so cancellation cannot recycle
 * native buffers while inference still executes. Maintains a single warm engine that
 * auto-releases after [idleTimeoutMs] of inactivity, on screen-off, or when [onTrimMemory]
 * receives `level >= 40`. Calling [releaseWarmEngine] while inference is active defers closing
 * until the active call exits.
 */
class LocalInferenceGate(
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    private val permit = Semaphore(1)
    private val engineLock = Any()
    private var warmResource: Closeable? = null
    private var warmResourceType: Class<*>? = null
    private var inUse = false
    private var releaseAfterUse = false
    private var idleFuture: ScheduledFuture<*>? = null

    suspend fun <T> run(operation: () -> T): T = permit.withPermit {
        currentCoroutineContext().ensureActive()
        val result = operation()
        currentCoroutineContext().ensureActive()
        result
    }

    suspend fun <T> runWithWarmOcr(context: Context, operation: (LocalOcr) -> T): T =
        runWithWarmResource(
            type = LocalOcr::class.java,
            create = { LocalOcr(context.applicationContext) },
            operation = operation,
        )

    @Suppress("UNCHECKED_CAST")
    internal suspend fun <R : Closeable, T> runWithWarmResource(
        type: Class<R>,
        create: () -> R,
        operation: (R) -> T,
    ): T = permit.withPermit {
        currentCoroutineContext().ensureActive()
        var staleToClose: Closeable? = null
        val existing: R? = synchronized(engineLock) {
            idleFuture?.cancel(false)
            idleFuture = null
            inUse = true
            releaseAfterUse = false
            val current = warmResource
            if (current != null && warmResourceType == type) {
                current as R
            } else {
                staleToClose = current
                warmResource = null
                warmResourceType = null
                null
            }
        }
        staleToClose?.let { runCatching { it.close() } }

        var resource: R? = existing
        var failed = false
        try {
            val active = existing ?: create().also { resource = it }
            val result = operation(active)
            currentCoroutineContext().ensureActive()
            result
        } catch (error: Throwable) {
            if (error !is CancellationException) {
                failed = true
            }
            throw error
        } finally {
            var toClose: Closeable? = null
            synchronized(engineLock) {
                inUse = false
                val current = resource
                if (current == null || failed || releaseAfterUse) {
                    warmResource = null
                    warmResourceType = null
                    releaseAfterUse = false
                    toClose = current
                } else {
                    warmResource = current
                    warmResourceType = type
                    scheduleIdleReleaseLocked()
                }
            }
            toClose?.let { runCatching { it.close() } }
        }
    }

    /** Triggers [releaseWarmEngine] strictly when `level >= TRIM_MEMORY_RELEASE_THRESHOLD` (40). */
    fun onTrimMemory(level: Int): Boolean {
        if (level < TRIM_MEMORY_RELEASE_THRESHOLD) return false
        releaseWarmEngine()
        return true
    }

    /** Immediately schedules closing of an idle warm engine, or defers close until active inference ends. */
    fun releaseWarmEngine() {
        val toClose = synchronized(engineLock) {
            idleFuture?.cancel(false)
            idleFuture = null
            if (inUse) {
                releaseAfterUse = true
                null
            } else {
                val existing = warmResource
                warmResource = null
                warmResourceType = null
                existing
            }
        }
        toClose?.let { resource ->
            idleReaper.execute { runCatching { resource.close() } }
        }
    }

    internal fun hasWarmEngine(): Boolean = synchronized(engineLock) { warmResource != null }

    internal fun isInUse(): Boolean = synchronized(engineLock) { inUse }

    private fun scheduleIdleReleaseLocked() {
        idleFuture?.cancel(false)
        val delayMs = idleTimeoutMs.coerceAtLeast(1L)
        idleFuture = idleReaper.schedule({
            val toClose = synchronized(engineLock) {
                if (inUse) {
                    null
                } else {
                    idleFuture = null
                    val existing = warmResource
                    warmResource = null
                    warmResourceType = null
                    existing
                }
            }
            toClose?.let { runCatching { it.close() } }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 12_000L
        const val TRIM_MEMORY_RELEASE_THRESHOLD = 40

        private val idleReaper: ScheduledThreadPoolExecutor = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "qingjian-ocr-idle-reaper").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
        }

        val shared = LocalInferenceGate()
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.overlay

import android.os.Handler
import android.os.Looper
import com.evenau25.qingjian.domain.port.ScreenshotHideLease
import com.evenau25.qingjian.domain.port.ScreenshotHideState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Minimal main-thread posting seam allowing deterministic pure-JVM concurrency/timeout tests. */
internal interface OverlayMainThreadScheduler {
    fun isMainThread(): Boolean
    fun post(task: Runnable): Boolean
    fun removeCallbacks(task: Runnable)
}

internal class HandlerMainThreadScheduler(
    private val handler: Handler,
) : OverlayMainThreadScheduler {
    override fun isMainThread(): Boolean = Looper.myLooper() == handler.looper
    override fun post(task: Runnable): Boolean = handler.post(task)
    override fun removeCallbacks(task: Runnable) = handler.removeCallbacks(task)
}

/**
 * Single source of truth for temporary overlay hiding around automatic screenshots (B08).
 *
 * Invariants:
 * - Every capture acquires a unique monotonic token held in [activeTokens] guarded by [lock].
 * - Main-thread visibility is reconciled idempotently against the LIVE `activeTokens.isNotEmpty()`
 *   state rather than applying a stale boolean argument captured before a timeout or race.
 * - Timeout (> [waitTimeoutMs]) or mid-wait coroutine cancellation immediately revokes ONLY the
 *   caller's token, removes any pending hide callback, and posts a reconcile task so a late or
 *   concurrently-starting hide task can never leave the confirmation overlay stuck `View.INVISIBLE`.
 * - Overlapping or back-to-back captures only restore visibility once ALL active tokens release.
 */
internal class OverlayScreenshotHideCoordinator(
    private val mainScheduler: OverlayMainThreadScheduler,
    private val applyHiddenOnMain: (shouldHide: Boolean) -> Boolean,
    private val waitTimeoutMs: Long = DEFAULT_HIDE_WAIT_TIMEOUT_MS,
) {
    private val lock = Any()
    private var nextToken: Long = 0L
    private val activeTokens = LinkedHashSet<Long>()
    private var legacyToken: Long? = null

    private val reconcileTask = Runnable { syncOnMain() }

    /** Live SSOT: true iff at least one un-released screenshot capture lease is active. */
    fun isHidden(): Boolean = synchronized(lock) { activeTokens.isNotEmpty() }

    internal fun activeLeaseCount(): Int = synchronized(lock) { activeTokens.size }

    /** Reconciles main-thread presentation + view visibility against live [activeTokens]. */
    fun syncOnMain(): Boolean = applyHiddenOnMain(isHidden())

    /**
     * Token-scoped, cancellation-safe suspending acquire for screenshot capture.
     * Always returns a [ScreenshotHideLease] whose [ScreenshotHideLease.release] is non-suspending
     * and idempotent; on timeout or failed post, revokes immediately and returns [ScreenshotHideLease.HIDE_FAILED].
     */
    suspend fun acquireLease(timeoutMs: Long = waitTimeoutMs): ScreenshotHideLease {
        val token = activateNewToken()
        if (mainScheduler.isMainThread()) {
            val overlayHidden = try {
                syncOnMain()
            } catch (t: Throwable) {
                releaseToken(token, postReconcile = true)
                throw t
            }
            val state = if (overlayHidden) ScreenshotHideState.HIDDEN else ScreenshotHideState.NO_OVERLAY
            return TokenLease(token, state)
        }

        val applied = CompletableDeferred<Boolean>()
        val hideTask = Runnable {
            try {
                applied.complete(syncOnMain())
            } catch (t: Throwable) {
                applied.completeExceptionally(t)
            }
        }

        var handedOff = false
        try {
            if (!mainScheduler.post(hideTask)) {
                return ScreenshotHideLease.HIDE_FAILED
            }
            val overlayHidden = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                applied.await()
            } ?: return ScreenshotHideLease.HIDE_FAILED
            val state = if (overlayHidden) ScreenshotHideState.HIDDEN else ScreenshotHideState.NO_OVERLAY
            val lease = TokenLease(token, state)
            handedOff = true
            return lease
        } finally {
            if (!handedOff) {
                mainScheduler.removeCallbacks(hideTask)
                releaseToken(token, postReconcile = true)
            }
        }
    }

    /**
     * Timeout-safe compatibility path for legacy boolean [CaptureFeedbackPort.setOverlayHiddenForScreenshot].
     * Uses an isolated [legacyToken] slot so it cannot leak hidden state on timeout or disturb active leases.
     */
    fun setLegacyHiddenSync(hidden: Boolean, timeoutMs: Long = waitTimeoutMs): Boolean {
        if (!hidden) {
            val popped = synchronized(lock) {
                val tok = legacyToken
                legacyToken = null
                if (tok != null) activeTokens.remove(tok) else false
            }
            if (mainScheduler.isMainThread()) {
                syncOnMain()
                return popped
            }
            val latch = CountDownLatch(1)
            val posted = mainScheduler.post {
                try {
                    syncOnMain()
                } finally {
                    latch.countDown()
                }
            }
            if (posted) {
                try {
                    latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            return popped
        }

        val token = synchronized(lock) {
            legacyToken?.let(activeTokens::remove)
            val allocated = ++nextToken
            legacyToken = allocated
            activeTokens.add(allocated)
            allocated
        }

        if (mainScheduler.isMainThread()) {
            val hid = syncOnMain()
            if (!hid) revokeLegacyToken(token, postReconcile = false)
            return hid
        }

        val hidResult = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val hideTask = Runnable {
            try {
                hidResult.set(syncOnMain())
            } finally {
                latch.countDown()
            }
        }
        if (!mainScheduler.post(hideTask)) {
            revokeLegacyToken(token, postReconcile = false)
            return false
        }
        val completed = try {
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed || !hidResult.get()) {
            mainScheduler.removeCallbacks(hideTask)
            revokeLegacyToken(token, postReconcile = true)
            return false
        }
        return true
    }

    private fun activateNewToken(): Long = synchronized(lock) {
        val token = ++nextToken
        activeTokens.add(token)
        token
    }

    private fun revokeLegacyToken(token: Long, postReconcile: Boolean) {
        synchronized(lock) {
            if (legacyToken == token) legacyToken = null
            activeTokens.remove(token)
        }
        if (postReconcile) dispatchReconcile()
    }

    private fun releaseToken(token: Long, postReconcile: Boolean) {
        val removed = synchronized(lock) { activeTokens.remove(token) }
        if (removed || postReconcile) dispatchReconcile()
    }

    private fun dispatchReconcile() {
        if (mainScheduler.isMainThread()) {
            syncOnMain()
        } else {
            mainScheduler.post(reconcileTask)
        }
    }

    private inner class TokenLease(
        private val token: Long,
        override val state: ScreenshotHideState,
    ) : ScreenshotHideLease {
        private val released = AtomicBoolean(false)

        override fun release() {
            if (!released.compareAndSet(false, true)) return
            releaseToken(token, postReconcile = true)
        }
    }

    companion object {
        internal const val DEFAULT_HIDE_WAIT_TIMEOUT_MS: Long = 300L
    }
}

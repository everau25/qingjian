/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.evenau25.qingjian.domain.port.CapturedTxSummary

/** Three-state presence result of querying system active notifications for slot 4701 (F05). */
internal enum class SavedNotificationPresence {
    POSTED,
    DISMISSED,
    UNKNOWN,
}

/** Snapshot of an active notification 4701 currently exposing a "撤销" action button. */
internal data class ActiveUndoNotification(
    val generation: Long,
    val summary: CapturedTxSummary,
    val editIntent: Intent?,
    val privacyMask: Boolean,
    val expiresAtElapsedMs: Long,
)

/**
 * Generation-scoped lifecycle tracker and bounded 8-second watchdog for notification 4701's
 * "撤销" action button (R13):
 * - Coordinates with `BackgroundRelockTracker` and `undoActionAllowedProvider` to strip or
 *   withdraw stale "撤销" actions on screen-off relock, 30s background grace expiry, or
 *   `CONFIG_ERROR` without waiting for a new `showSaved` call.
 * - Uses monotonic generation tokens + callback cancellation so stale timers can never delete or
 *   clobber a newer notification 4701.
 */
internal class SavedNotificationUndoTracker(
    private val undoActionAllowedProvider: () -> Boolean,
    private val savedNotificationPresenceProvider: () -> SavedNotificationPresence,
    private val refreshWithoutUndo: (ActiveUndoNotification, Long) -> Boolean,
    private val cancelSavedNotification: () -> Unit,
    private val savedTimeoutMs: Long = RecognitionLiveUpdate.SAVED_TIMEOUT_MS,
    private val watchdogIntervalMs: Long = RecognitionLiveUpdate.UNDO_WATCHDOG_INTERVAL_MS,
) {
    private val notificationPostLock = Any()
    private val stateLock = Any()
    private val mainHandler: Handler? = Looper.getMainLooper()?.let(::Handler)
    private var savedNotificationGen: Long = 0L
    private var activeUndoNotification: ActiveUndoNotification? = null
    private var pendingUndoWatchdog: Runnable? = null

    @Volatile
    private var elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    private var remainingGraceMsProvider: () -> Long? = { null }

    @Volatile
    private var reconcileBeforeCheck: () -> Unit = {}

    fun bindLifecycle(
        elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime,
        remainingGraceMsProvider: () -> Long? = { null },
        reconcileBeforeCheck: () -> Unit = {},
    ) {
        this.elapsedRealtimeProvider = elapsedRealtimeProvider
        this.remainingGraceMsProvider = remainingGraceMsProvider
        this.reconcileBeforeCheck = reconcileBeforeCheck
    }

    fun currentGeneration(): Long = synchronized(stateLock) { savedNotificationGen }

    /** Runs a notification-slot replacement or cancellation under [notificationPostLock] and invalidates prior undo state. */
    fun <T> replaceNonUndoSlot(action: () -> T): T = synchronized(notificationPostLock) {
        invalidateLocked()
        action()
    }

    /** Posts a saved notification under [notificationPostLock] and arms the bounded undo watchdog when [allowUndoAction] is true. */
    fun postSavedSlot(
        summary: CapturedTxSummary,
        editIntent: Intent?,
        privacyMask: Boolean,
        allowUndoAction: Boolean,
        postAction: () -> Boolean,
    ): Boolean {
        var postedGen = 0L
        var shouldReconcileNow = false
        val posted = synchronized(notificationPostLock) {
            val ok = postAction()
            if (ok) {
                val nowElapsed = elapsedRealtimeProvider()
                val expiresAt = nowElapsed + savedTimeoutMs
                synchronized(stateLock) {
                    cancelPendingWatchdogLocked()
                    val gen = ++savedNotificationGen
                    postedGen = gen
                    if (allowUndoAction) {
                        activeUndoNotification = ActiveUndoNotification(
                            generation = gen,
                            summary = summary,
                            editIntent = editIntent,
                            privacyMask = privacyMask,
                            expiresAtElapsedMs = expiresAt,
                        )
                        val delayMs = computeNextWatchdogDelayMs(nowElapsed, expiresAt)
                        if (delayMs == 0L) {
                            shouldReconcileNow = true
                        } else {
                            scheduleUndoWatchdogLocked(gen, delayMs)
                        }
                    } else {
                        activeUndoNotification = null
                    }
                }
            }
            ok
        }
        if (posted && shouldReconcileNow) {
            reconcile(expectedGeneration = postedGen)
        }
        return posted
    }

    fun onAppBackgrounded() {
        val nowElapsed = elapsedRealtimeProvider()
        val immediateGen = synchronized(stateLock) {
            val active = activeUndoNotification ?: return
            val delayMs = computeNextWatchdogDelayMs(nowElapsed, active.expiresAtElapsedMs)
            if (delayMs == 0L) {
                cancelPendingWatchdogLocked()
                active.generation
            } else {
                scheduleUndoWatchdogLocked(active.generation, delayMs)
                null
            }
        }
        if (immediateGen != null) {
            reconcile(expectedGeneration = immediateGen)
        }
    }

    fun reconcile(expectedGeneration: Long? = null): Boolean {
        val candidate = synchronized(stateLock) {
            val active = activeUndoNotification ?: return false
            if (expectedGeneration != null && active.generation != expectedGeneration) return false
            active
        }
        runCatching { reconcileBeforeCheck() }

        val nowElapsed = elapsedRealtimeProvider()
        val stillAllowed = runCatching { undoActionAllowedProvider() }.getOrDefault(false)
        if (stillAllowed) {
            val presence = querySavedNotificationPresence()
            synchronized(stateLock) {
                val current = activeUndoNotification
                if (current == null || current.generation != candidate.generation) return false
                if (presence == SavedNotificationPresence.DISMISSED || nowElapsed >= current.expiresAtElapsedMs) {
                    cancelPendingWatchdogLocked()
                    activeUndoNotification = null
                } else {
                    val delayMs = computeNextWatchdogDelayMs(nowElapsed, current.expiresAtElapsedMs)
                    scheduleUndoWatchdogLocked(current.generation, delayMs.coerceAtLeast(1L))
                }
            }
            return false
        }

        return synchronized(notificationPostLock) {
            val toRevoke = synchronized(stateLock) {
                val current = activeUndoNotification ?: return@synchronized null
                if (current.generation != candidate.generation) return@synchronized null
                if (expectedGeneration != null && current.generation != expectedGeneration) return@synchronized null
                cancelPendingWatchdogLocked()
                activeUndoNotification = null
                current
            } ?: return@synchronized false

            when (querySavedNotificationPresence()) {
                SavedNotificationPresence.DISMISSED -> false
                SavedNotificationPresence.UNKNOWN -> {
                    runCatching { cancelSavedNotification() }
                    true
                }
                SavedNotificationPresence.POSTED -> {
                    val remainingMs = toRevoke.expiresAtElapsedMs - elapsedRealtimeProvider()
                    val refreshed = if (remainingMs > 0L) {
                        refreshWithoutUndo(toRevoke, remainingMs)
                    } else {
                        false
                    }
                    if (!refreshed) {
                        runCatching { cancelSavedNotification() }
                    }
                    true
                }
            }
        }
    }

    private fun querySavedNotificationPresence(): SavedNotificationPresence =
        runCatching { savedNotificationPresenceProvider() }.getOrDefault(SavedNotificationPresence.UNKNOWN)

    private fun invalidateLocked() {
        synchronized(stateLock) {
            cancelPendingWatchdogLocked()
            activeUndoNotification = null
            savedNotificationGen += 1L
        }
    }

    private fun cancelPendingWatchdogLocked() {
        val pending = pendingUndoWatchdog ?: return
        pendingUndoWatchdog = null
        mainHandler?.removeCallbacks(pending)
    }

    private fun computeNextWatchdogDelayMs(nowElapsed: Long, expiresAtElapsedMs: Long): Long {
        val remainingTtl = (expiresAtElapsedMs - nowElapsed).coerceAtLeast(0L)
        if (remainingTtl == 0L) return 0L
        val remainingGrace = remainingGraceMsProvider()?.coerceAtLeast(0L)
        if (remainingGrace == 0L) return 0L
        val bounded = minOf(remainingTtl, watchdogIntervalMs)
        return if (remainingGrace != null) minOf(bounded, remainingGrace) else bounded
    }

    private fun scheduleUndoWatchdogLocked(generation: Long, delayMs: Long) {
        cancelPendingWatchdogLocked()
        val handler = mainHandler ?: return
        val task = Runnable { reconcile(expectedGeneration = generation) }
        pendingUndoWatchdog = task
        handler.postDelayed(task, delayMs.coerceAtLeast(0L))
    }
}

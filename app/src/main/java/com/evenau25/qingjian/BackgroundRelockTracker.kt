/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import com.evenau25.qingjian.domain.usecase.AppLockUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArraySet

/** Categorizes why [BackgroundRelockTracker] triggered a session relock or lifecycle teardown. */
internal enum class RelockReason {
    SCREEN_OFF,
    BACKGROUND_TIMEOUT,
    ACTIVITY_FINISH,
}

/**
 * Process-scoped monotonic background-relock tracker shared across [MainActivity] instances
 * (aligned with the process-singleton [AppLockUseCase] lifecycle):
 * - Relocks immediately (`0ms` grace) on any process-level `ACTION_SCREEN_OFF` (whether the app
 *   is in foreground or already in background after pressing Home, completely independent of
 *   `RootCaptureService`) and invalidates all in-flight authentication callbacks.
 * - Ignores configuration changes (`isChangingConfigurations`) and in-flight `BiometricPrompt`
 *   / `DEVICE_CREDENTIAL` verification flows during normal screen-on transitions.
 * - Applies a 30-second monotonic grace period for normal screen-on foreground-to-background trips
 *   (e.g. SAF file picker / share chooser / system settings) before calling `lockSession()`.
 * - Synchronously locks the session on genuine non-config `finish()` (or `onStop(isFinishing)` /
 *   `onDestroy(isFinishing)` fallback) when no other started [MainActivity] instance owns the
 *   session, while ignoring stale callbacks from retired or superseded instances so overlapping
 *   recreates/relaunches never pollute background timestamps or relock a freshly active instance.
 */
internal class BackgroundRelockTracker(
    private val gracePeriodMs: Long = DEFAULT_GRACE_PERIOD_MS,
) {
    private var backgroundedAtElapsedMs: Long? = null
    private var forceImmediateRelock: Boolean = false
    private var pendingScreenOffRelock: Boolean = false
    private var authGeneration: Long = 0L
    private val startedInstanceIds: LinkedHashSet<Long> = LinkedHashSet()
    private val retiredInstanceIds: MutableSet<Long> = HashSet()
    private var activeOwnerInstanceId: Long? = null
    private val authInvalidationListeners = CopyOnWriteArraySet<(Long) -> Unit>()
    private val relockListeners = CopyOnWriteArraySet<(RelockReason) -> Unit>()
    private val backgroundedListeners = CopyOnWriteArraySet<() -> Unit>()
    private val _lockRefreshSeq = MutableStateFlow(0L)
    val lockRefreshSeq: StateFlow<Long> = _lockRefreshSeq.asStateFlow()

    @Synchronized
    fun currentAuthGeneration(): Long = authGeneration

    /**
     * Non-mutating snapshot indicating whether a screen-off relock or background grace expiry
     * (`>= gracePeriodMs` or backward clock jump) is currently pending while no Activity is started.
     */
    @Synchronized
    fun isBackgroundRelockPending(elapsedRealtimeMs: Long): Boolean {
        if (pendingScreenOffRelock) return true
        if (startedInstanceIds.isNotEmpty()) return false
        if (forceImmediateRelock) return true
        val bgAt = backgroundedAtElapsedMs ?: return false
        val awayMs = elapsedRealtimeMs - bgAt
        return awayMs >= gracePeriodMs || awayMs < 0L
    }

    /**
     * Returns remaining milliseconds before background grace expires while no Activity is started
     * (`0L` if already expired or immediate relock is forced), or `null` while active in foreground.
     */
    @Synchronized
    fun remainingBackgroundGraceMs(elapsedRealtimeMs: Long): Long? {
        if (pendingScreenOffRelock || forceImmediateRelock) return 0L
        if (startedInstanceIds.isNotEmpty()) return null
        val bgAt = backgroundedAtElapsedMs ?: return null
        val awayMs = elapsedRealtimeMs - bgAt
        if (awayMs < 0L || awayMs >= gracePeriodMs) return 0L
        return gracePeriodMs - awayMs
    }

    /**
     * Evaluates pending background/screen-off relock even before the next `MainActivity.onStart()`
     * (e.g. when a background notification receiver checks lock state after >= 30s in background).
     * Leaves active `< gracePeriodMs` windows untouched.
     */
    fun enforceRelockIfBackgroundExpired(
        elapsedRealtimeMs: Long,
        lockUseCase: AppLockUseCase?,
    ): Boolean {
        var invalidatedGen: Long? = null
        var relockReason: RelockReason? = null
        val relocked = synchronized(this) {
            if (startedInstanceIds.isNotEmpty() && !pendingScreenOffRelock) return@synchronized false
            val reason = when {
                pendingScreenOffRelock || forceImmediateRelock -> RelockReason.SCREEN_OFF
                else -> {
                    val bgAt = backgroundedAtElapsedMs ?: return@synchronized false
                    val awayMs = elapsedRealtimeMs - bgAt
                    if (awayMs >= gracePeriodMs || awayMs < 0L) {
                        RelockReason.BACKGROUND_TIMEOUT
                    } else {
                        return@synchronized false
                    }
                }
            }
            if (lockUseCase == null) return@synchronized false
            relockReason = reason
            pendingScreenOffRelock = false
            forceImmediateRelock = false
            backgroundedAtElapsedMs = null
            authGeneration += 1L
            invalidatedGen = authGeneration
            lockUseCase.lockSession()
            _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
            true
        }
        invalidatedGen?.let(::notifyAuthInvalidated)
        if (relocked) relockReason?.let(::notifyRelocked)
        return relocked
    }

    fun addAuthInvalidationListener(listener: (Long) -> Unit) {
        authInvalidationListeners.add(listener)
    }

    fun removeAuthInvalidationListener(listener: (Long) -> Unit) {
        authInvalidationListeners.remove(listener)
    }

    fun addRelockListener(listener: (RelockReason) -> Unit) {
        relockListeners.add(listener)
    }

    fun removeRelockListener(listener: (RelockReason) -> Unit) {
        relockListeners.remove(listener)
    }

    fun addBackgroundedListener(listener: () -> Unit) {
        backgroundedListeners.add(listener)
    }

    fun removeBackgroundedListener(listener: () -> Unit) {
        backgroundedListeners.remove(listener)
    }

    /**
     * Unconditionally handles a process-level `ACTION_SCREEN_OFF` broadcast:
     * - Immediately locks [lockUseCase] (invalidating session + in-flight auth) and increments
     *   [lockRefreshSeq] when available.
     * - Latches [pendingScreenOffRelock] + [forceImmediateRelock] when [lockUseCase] is not yet
     *   ready during cold start so [onLockUseCaseReady] or subsequent [onActivityStart] still locks.
     * - Always bumps [authGeneration] and notifies registered prompt-cancellation listeners.
     */
    fun onScreenOff(lockUseCase: AppLockUseCase?): Boolean {
        val invalidatedGen: Long
        val relockedNow: Boolean
        synchronized(this) {
            authGeneration += 1L
            invalidatedGen = authGeneration
            backgroundedAtElapsedMs = null
            if (lockUseCase != null) {
                forceImmediateRelock = false
                pendingScreenOffRelock = false
                lockUseCase.lockSession()
                _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
                relockedNow = true
            } else {
                forceImmediateRelock = true
                pendingScreenOffRelock = true
                relockedNow = false
            }
        }
        notifyAuthInvalidated(invalidatedGen)
        notifyRelocked(RelockReason.SCREEN_OFF)
        return relockedNow
    }

    /**
     * Completes any screen-off relock that arrived during cold start before [AppLockUseCase] was
     * initialized, even if an earlier `onActivityStart(lockUseCase = null)` already ran.
     */
    fun onLockUseCaseReady(lockUseCase: AppLockUseCase): Boolean {
        val invalidatedGen: Long
        synchronized(this) {
            if (!pendingScreenOffRelock) return false
            pendingScreenOffRelock = false
            forceImmediateRelock = false
            backgroundedAtElapsedMs = null
            authGeneration += 1L
            invalidatedGen = authGeneration
            lockUseCase.lockSession()
            _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
        }
        notifyAuthInvalidated(invalidatedGen)
        notifyRelocked(RelockReason.SCREEN_OFF)
        return true
    }

    fun onStop(
        elapsedRealtimeMs: Long,
        isChangingConfigurations: Boolean,
        isBiometricPromptActive: Boolean,
        isScreenInteractive: Boolean,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ) {
        onActivityStop(
            elapsedRealtimeMs = elapsedRealtimeMs,
            isChangingConfigurations = isChangingConfigurations,
            isBiometricPromptActive = isBiometricPromptActive,
            isScreenInteractive = isScreenInteractive,
            isFinishing = false,
            lockUseCase = null,
            instanceId = instanceId,
        )
    }

    fun onActivityStop(
        elapsedRealtimeMs: Long,
        isChangingConfigurations: Boolean,
        isBiometricPromptActive: Boolean,
        isScreenInteractive: Boolean,
        isFinishing: Boolean,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        var invalidatedGen: Long? = null
        var finishedSession = false
        var enteredBackground = false
        val relocked = synchronized(this) {
            releaseStartedAndUpdateOwner(instanceId)
            if (instanceId in retiredInstanceIds) return@synchronized false
            if (startedInstanceIds.isNotEmpty() || isSupersededByOtherOwner(instanceId)) return@synchronized false
            if (isChangingConfigurations) return@synchronized false
            if (isFinishing) {
                retiredInstanceIds.add(instanceId)
                finishedSession = true
                return@synchronized relockAndResetLocked(lockUseCase) { invalidatedGen = it }
            }
            if (isBiometricPromptActive) return@synchronized false
            if (!isScreenInteractive) {
                forceImmediateRelock = true
                enteredBackground = true
            }
            if (backgroundedAtElapsedMs == null) {
                backgroundedAtElapsedMs = elapsedRealtimeMs
                enteredBackground = true
            }
            false
        }
        invalidatedGen?.let(::notifyAuthInvalidated)
        if (finishedSession) notifyRelocked(RelockReason.ACTIVITY_FINISH)
        if (enteredBackground) notifyBackgrounded()
        return relocked
    }

    fun onActivityFinish(
        isChangingConfigurations: Boolean,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        var invalidatedGen: Long? = null
        var finishedSession = false
        val relocked = synchronized(this) {
            if (isChangingConfigurations) return@synchronized false
            releaseStartedAndUpdateOwner(instanceId)
            if (!retiredInstanceIds.add(instanceId)) return@synchronized false
            if (startedInstanceIds.isNotEmpty() || isSupersededByOtherOwner(instanceId)) return@synchronized false
            finishedSession = true
            relockAndResetLocked(lockUseCase) { invalidatedGen = it }
        }
        invalidatedGen?.let(::notifyAuthInvalidated)
        if (finishedSession) notifyRelocked(RelockReason.ACTIVITY_FINISH)
        return relocked
    }

    @Synchronized
    fun consumeShouldRelockOnStart(
        elapsedRealtimeMs: Long,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean = consumeRelockReasonOnStartLocked(elapsedRealtimeMs, instanceId) != null

    private fun consumeRelockReasonOnStartLocked(
        elapsedRealtimeMs: Long,
        instanceId: Long,
    ): RelockReason? {
        if (instanceId == DEFAULT_INSTANCE_ID) {
            retiredInstanceIds.remove(DEFAULT_INSTANCE_ID)
        } else if (instanceId in retiredInstanceIds) {
            return null
        }
        startedInstanceIds.add(instanceId)
        activeOwnerInstanceId = instanceId
        val forced = forceImmediateRelock
        val bgAt = backgroundedAtElapsedMs
        forceImmediateRelock = false
        backgroundedAtElapsedMs = null
        if (forced) return RelockReason.SCREEN_OFF
        if (bgAt == null) return null
        val awayMs = elapsedRealtimeMs - bgAt
        return if (awayMs >= gracePeriodMs || awayMs < 0L) RelockReason.BACKGROUND_TIMEOUT else null
    }

    @Synchronized
    fun consumeShouldRelockOnDestroy(
        isFinishing: Boolean,
        isChangingConfigurations: Boolean,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        releaseStartedAndUpdateOwner(instanceId)
        val wasRetired = retiredInstanceIds.remove(instanceId)
        val superseded = isSupersededByOtherOwner(instanceId)
        if (activeOwnerInstanceId == instanceId && startedInstanceIds.isEmpty()) {
            activeOwnerInstanceId = null
        }
        if (wasRetired || !isFinishing || isChangingConfigurations) return false
        if (startedInstanceIds.isNotEmpty() || superseded) return false
        forceImmediateRelock = false
        backgroundedAtElapsedMs = null
        return true
    }

    fun onActivityStart(
        elapsedRealtimeMs: Long,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        var invalidatedGen: Long? = null
        var relockReason: RelockReason? = null
        val relocked = synchronized(this) {
            val reason = consumeRelockReasonOnStartLocked(
                elapsedRealtimeMs = elapsedRealtimeMs,
                instanceId = instanceId,
            )
            relockReason = reason
            if (reason != null && lockUseCase != null) {
                pendingScreenOffRelock = false
                authGeneration += 1L
                invalidatedGen = authGeneration
                lockUseCase.lockSession()
                _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
                true
            } else {
                false
            }
        }
        invalidatedGen?.let(::notifyAuthInvalidated)
        relockReason?.let(::notifyRelocked)
        return relocked
    }

    fun onActivityDestroy(
        isFinishing: Boolean,
        isChangingConfigurations: Boolean,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        var invalidatedGen: Long? = null
        var finishedSession = false
        val relocked = synchronized(this) {
            val shouldRelock = consumeShouldRelockOnDestroy(
                isFinishing = isFinishing,
                isChangingConfigurations = isChangingConfigurations,
                instanceId = instanceId,
            )
            finishedSession = shouldRelock
            if (shouldRelock && lockUseCase != null) {
                pendingScreenOffRelock = false
                authGeneration += 1L
                invalidatedGen = authGeneration
                lockUseCase.lockSession()
                _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
                true
            } else {
                false
            }
        }
        invalidatedGen?.let(::notifyAuthInvalidated)
        if (finishedSession) notifyRelocked(RelockReason.ACTIVITY_FINISH)
        return relocked
    }

    private fun releaseStartedAndUpdateOwner(instanceId: Long) {
        startedInstanceIds.remove(instanceId)
        if (activeOwnerInstanceId == instanceId && startedInstanceIds.isNotEmpty()) {
            activeOwnerInstanceId = startedInstanceIds.last()
        }
    }

    private fun isSupersededByOtherOwner(instanceId: Long): Boolean {
        val owner = activeOwnerInstanceId
        return owner != null && owner != instanceId
    }

    private fun relockAndResetLocked(
        lockUseCase: AppLockUseCase?,
        onInvalidatedGen: (Long) -> Unit,
    ): Boolean {
        forceImmediateRelock = false
        backgroundedAtElapsedMs = null
        activeOwnerInstanceId = null
        if (lockUseCase != null) {
            pendingScreenOffRelock = false
            authGeneration += 1L
            onInvalidatedGen(authGeneration)
            lockUseCase.lockSession()
            _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
            return true
        }
        return false
    }

    private fun notifyAuthInvalidated(invalidatedGen: Long) {
        for (listener in authInvalidationListeners) {
            listener(invalidatedGen)
        }
    }

    private fun notifyRelocked(reason: RelockReason) {
        for (listener in relockListeners) {
            listener(reason)
        }
    }

    private fun notifyBackgrounded() {
        for (listener in backgroundedListeners) {
            listener()
        }
    }

    companion object {
        const val DEFAULT_GRACE_PERIOD_MS: Long = 30_000L
        const val DEFAULT_INSTANCE_ID: Long = 0L
    }
}

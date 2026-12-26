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

/**
 * Process-scoped monotonic background-relock tracker shared across [MainActivity] instances
 * (aligned with the process-singleton [AppLockUseCase] lifecycle):
 * - Ignores configuration changes (`isChangingConfigurations`) and in-flight `BiometricPrompt`
 *   / `DEVICE_CREDENTIAL` verification flows.
 * - Relocks immediately (`0ms` grace) when the screen turns off (`!isScreenInteractive`).
 * - Applies a 30-second monotonic grace period for normal foreground-to-background trips (e.g. SAF
 *   file picker / share chooser / system settings) before calling `AppLockUseCase.lockSession()`.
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
    private val startedInstanceIds: LinkedHashSet<Long> = LinkedHashSet()
    private val retiredInstanceIds: MutableSet<Long> = HashSet()
    private var activeOwnerInstanceId: Long? = null
    private val _lockRefreshSeq = MutableStateFlow(0L)
    val lockRefreshSeq: StateFlow<Long> = _lockRefreshSeq.asStateFlow()

    @Synchronized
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

    @Synchronized
    fun onActivityStop(
        elapsedRealtimeMs: Long,
        isChangingConfigurations: Boolean,
        isBiometricPromptActive: Boolean,
        isScreenInteractive: Boolean,
        isFinishing: Boolean,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        releaseStartedAndUpdateOwner(instanceId)
        if (instanceId in retiredInstanceIds) return false
        if (startedInstanceIds.isNotEmpty() || isSupersededByOtherOwner(instanceId)) return false
        if (isChangingConfigurations) return false
        if (isFinishing) {
            retiredInstanceIds.add(instanceId)
            return relockAndResetLocked(lockUseCase)
        }
        if (isBiometricPromptActive) return false
        if (!isScreenInteractive) {
            forceImmediateRelock = true
        }
        if (backgroundedAtElapsedMs == null) {
            backgroundedAtElapsedMs = elapsedRealtimeMs
        }
        return false
    }

    @Synchronized
    fun onActivityFinish(
        isChangingConfigurations: Boolean,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        if (isChangingConfigurations) return false
        releaseStartedAndUpdateOwner(instanceId)
        if (!retiredInstanceIds.add(instanceId)) return false
        if (startedInstanceIds.isNotEmpty() || isSupersededByOtherOwner(instanceId)) return false
        return relockAndResetLocked(lockUseCase)
    }

    @Synchronized
    fun consumeShouldRelockOnStart(
        elapsedRealtimeMs: Long,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        if (instanceId == DEFAULT_INSTANCE_ID) {
            retiredInstanceIds.remove(DEFAULT_INSTANCE_ID)
        } else if (instanceId in retiredInstanceIds) {
            return false
        }
        startedInstanceIds.add(instanceId)
        activeOwnerInstanceId = instanceId
        val forced = forceImmediateRelock
        val bgAt = backgroundedAtElapsedMs
        forceImmediateRelock = false
        backgroundedAtElapsedMs = null
        if (forced) return true
        if (bgAt == null) return false
        val awayMs = elapsedRealtimeMs - bgAt
        return awayMs >= gracePeriodMs || awayMs < 0L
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

    @Synchronized
    fun onActivityStart(
        elapsedRealtimeMs: Long,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        val shouldRelock = consumeShouldRelockOnStart(
            elapsedRealtimeMs = elapsedRealtimeMs,
            instanceId = instanceId,
        )
        if (shouldRelock && lockUseCase != null) {
            lockUseCase.lockSession()
            _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
            return true
        }
        return false
    }

    @Synchronized
    fun onActivityDestroy(
        isFinishing: Boolean,
        isChangingConfigurations: Boolean,
        lockUseCase: AppLockUseCase?,
        instanceId: Long = DEFAULT_INSTANCE_ID,
    ): Boolean {
        val shouldRelock = consumeShouldRelockOnDestroy(
            isFinishing = isFinishing,
            isChangingConfigurations = isChangingConfigurations,
            instanceId = instanceId,
        )
        if (shouldRelock && lockUseCase != null) {
            lockUseCase.lockSession()
            _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
            return true
        }
        return false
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

    private fun relockAndResetLocked(lockUseCase: AppLockUseCase?): Boolean {
        forceImmediateRelock = false
        backgroundedAtElapsedMs = null
        activeOwnerInstanceId = null
        if (lockUseCase != null) {
            lockUseCase.lockSession()
            _lockRefreshSeq.value = _lockRefreshSeq.value + 1L
            return true
        }
        return false
    }

    companion object {
        const val DEFAULT_GRACE_PERIOD_MS: Long = 30_000L
        const val DEFAULT_INSTANCE_ID: Long = 0L
    }
}

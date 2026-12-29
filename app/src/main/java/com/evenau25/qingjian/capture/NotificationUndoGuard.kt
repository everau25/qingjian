/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.BackgroundRelockTracker
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.port.ClockPort

/** Access decision for notification-triggered transaction undo (`B04` `B2b`). */
enum class NotificationUndoAccess {
    ALLOWED,
    LOCKED,
    CONFIG_ERROR,
}

/**
 * Pure non-blocking UI gate deciding whether `RecognitionLiveUpdate.showSaved` should include
 * the "撤销" action button (hides fail-closed whenever preferences are not yet loaded, storage
 * errors were observed, or app lock is enabled while locked/expired/uninitialized).
 */
internal fun shouldIncludeNotificationUndoAction(
    preferencesLoaded: Boolean,
    lockEnabled: Boolean,
    hasLockUseCase: Boolean,
    sessionUnlocked: Boolean,
    backgroundRelockPending: Boolean,
    hasObservedStorageFailure: Boolean,
): Boolean {
    if (!preferencesLoaded || hasObservedStorageFailure) return false
    if (!lockEnabled) return true
    if (!hasLockUseCase) return false
    return sessionUnlocked && !backgroundRelockPending
}

/** Pure fail-closed access gate for `CaptureNotificationActionReceiver.executeUndo`. */
internal fun resolveNotificationUndoAccess(
    lockState: AppLockState?,
    lockSettingEnabled: Boolean,
): NotificationUndoAccess = when {
    lockState == null -> if (lockSettingEnabled) NotificationUndoAccess.LOCKED else NotificationUndoAccess.ALLOWED
    lockState.hasStorageFailure -> NotificationUndoAccess.CONFIG_ERROR
    lockState.isEnabled && lockState.isLocked -> NotificationUndoAccess.LOCKED
    else -> NotificationUndoAccess.ALLOWED
}

internal fun isHostNotificationUndoActionAllowed(
    preferencesRepository: AppPreferencesRepository,
    dataLayer: QingJianDataLayer?,
    relockTracker: BackgroundRelockTracker,
    clock: ClockPort,
): Boolean {
    val lockUseCase = dataLayer?.appLockUseCase
    return shouldIncludeNotificationUndoAction(
        preferencesLoaded = preferencesRepository.isLoaded.value,
        lockEnabled = preferencesRepository.current.biometricLockEnabled,
        hasLockUseCase = lockUseCase != null,
        sessionUnlocked = lockUseCase?.isSessionUnlockedSnapshot() == true,
        backgroundRelockPending = relockTracker.isBackgroundRelockPending(clock.elapsedRealtimeMs()),
        hasObservedStorageFailure = lockUseCase?.hasObservedStorageFailure() == true,
    )
}

internal suspend fun evaluateHostNotificationUndoAccess(
    preferencesRepository: AppPreferencesRepository,
    dataLayer: QingJianDataLayer?,
    relockTracker: BackgroundRelockTracker,
    clock: ClockPort,
): NotificationUndoAccess {
    val lockUseCase = dataLayer?.appLockUseCase
        ?: return if (preferencesRepository.isLoaded.value && !preferencesRepository.current.biometricLockEnabled) {
            NotificationUndoAccess.ALLOWED
        } else {
            NotificationUndoAccess.LOCKED
        }
    relockTracker.enforceRelockIfBackgroundExpired(
        elapsedRealtimeMs = clock.elapsedRealtimeMs(),
        lockUseCase = lockUseCase,
    )
    return resolveNotificationUndoAccess(
        lockState = lockUseCase.currentState(),
        lockSettingEnabled = preferencesRepository.current.biometricLockEnabled,
    )
}

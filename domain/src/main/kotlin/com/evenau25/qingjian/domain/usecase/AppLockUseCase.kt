/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.model.AppLockStorageException
import com.evenau25.qingjian.domain.model.AppLockStorageFailureKind
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** Outcome of a single PIN or biometric verification attempt. */
sealed class PinVerifyResult {
    data class Unlocked(val state: AppLockState) : PinVerifyResult()
    data class WrongPin(val state: AppLockState, val remainingAttempts: Int) : PinVerifyResult()
    data class LockedOut(val state: AppLockState) : PinVerifyResult()
    data class StorageError(
        val state: AppLockState,
        val failure: AppLockStorageFailureKind,
    ) : PinVerifyResult()
    data class Stale(val state: AppLockState) : PinVerifyResult()
}

/** Outcome of an explicit, protected recovery attempt for corrupted AppLock storage. */
sealed class CorruptionRecoveryResult {
    data class Recovered(val state: AppLockState) : CorruptionRecoveryResult()
    data object RequiresSystemAuth : CorruptionRecoveryResult()
    data class LockedOut(val state: AppLockState) : CorruptionRecoveryResult()
    data class NotCorrupted(val state: AppLockState) : CorruptionRecoveryResult()
    data object StaleGeneration : CorruptionRecoveryResult()
    data class Failed(
        val state: AppLockState,
        val failure: AppLockStorageFailureKind,
    ) : CorruptionRecoveryResult()
}

/**
 * Cold-start & background PIN/biometric application lock state machine backed by
 * [AppLockRepositoryPort], serialized via [Mutex], and anchored to [ClockPort.elapsedRealtimeMs]
 * to resist system wall-clock tampering. Fails closed whenever persisted lock storage cannot
 * be read (`IOException` / `CorruptionException`).
 */
class AppLockUseCase(
    private val repo: AppLockRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
    private val maxAttempts: Int = AppLockPolicy.MAX_FAILED_ATTEMPTS,
    private val lockoutDurationMs: Long = AppLockPolicy.LOCKOUT_DURATION_MS,
) {
    private val verifyMutex = Mutex()
    private val sessionLock = Any()
    private var sessionUnlocked: Boolean = false
    private var lockGeneration: Long = 0L
    private var lastObservedStorageFailure: AppLockStorageFailureKind? = null

    private var monotonicLockoutUntilMs: Long = 0L

    fun currentLockGeneration(): Long = synchronized(sessionLock) { lockGeneration }

    fun isSessionUnlockedSnapshot(): Boolean = isSessionUnlocked()

    fun hasObservedStorageFailure(): Boolean = synchronized(sessionLock) { lastObservedStorageFailure != null }

    private fun isSessionUnlocked(): Boolean = synchronized(sessionLock) { sessionUnlocked }

    private fun setObservedStorageFailure(failure: AppLockStorageFailureKind?) {
        synchronized(sessionLock) { lastObservedStorageFailure = failure }
    }

    private fun clearSessionUnlocked() {
        synchronized(sessionLock) { sessionUnlocked = false }
    }

    private fun tryUnlockIfGenerationMatches(expectedLockGeneration: Long): Boolean =
        synchronized(sessionLock) {
            if (lockGeneration == expectedLockGeneration) {
                sessionUnlocked = true
                true
            } else {
                false
            }
        }

    suspend fun currentState(): AppLockState = verifyMutex.withLock { readCurrentStateLocked() }

    private suspend fun readCurrentStateLocked(): AppLockState {
        val snapshot = try {
            repo.readSnapshot()
        } catch (error: IOException) {
            return failClosedStorageState(classifyStorageFailure(error))
        }
        setObservedStorageFailure(null)
        if (!snapshot.isEnabled) {
            monotonicLockoutUntilMs = 0L
            return AppLockState(
                isEnabled = false,
                isLocked = false,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                remainingLockoutMs = 0L,
                maxAttemptsBeforeLockout = maxAttempts,
                hasPin = snapshot.hasPin,
            )
        }
        val nowWall = clock.nowMillis()
        val nowElapsed = clock.elapsedRealtimeMs()
        val remainingLockout = resolveAndSyncRemainingLockout(
            storedWallUntil = snapshot.lockoutUntilMs,
            storedElapsedUntil = snapshot.lockoutUntilElapsedMs,
            nowWall = nowWall,
            nowElapsed = nowElapsed,
        )
        val hadPriorLockout = snapshot.lockoutUntilMs > 0L || snapshot.lockoutUntilElapsedMs > 0L
        val effectiveFailed = if (hadPriorLockout && remainingLockout == 0L && snapshot.failedAttempts >= maxAttempts) {
            0
        } else {
            snapshot.failedAttempts.coerceIn(0, maxAttempts)
        }
        val effectiveUntilWall = if (remainingLockout > 0L) nowWall + remainingLockout else 0L
        return AppLockState(
            isEnabled = true,
            isLocked = !isSessionUnlocked(),
            failedAttempts = effectiveFailed,
            lockoutUntilMs = effectiveUntilWall,
            remainingLockoutMs = remainingLockout,
            maxAttemptsBeforeLockout = maxAttempts,
            hasPin = snapshot.hasPin,
        )
    }

    suspend fun verifyPin(
        pin: String,
        relockOnFailure: Boolean = true,
        expectedLockGeneration: Long = currentLockGeneration(),
    ): PinVerifyResult = verifyMutex.withLock {
        if (currentLockGeneration() != expectedLockGeneration) {
            return@withLock PinVerifyResult.Stale(readCurrentStateLocked())
        }
        try {
            val snapshot = repo.readSnapshot()
            setObservedStorageFailure(null)
            if (!snapshot.isEnabled) {
                monotonicLockoutUntilMs = 0L
                tryUnlockIfGenerationMatches(expectedLockGeneration)
                return@withLock PinVerifyResult.Unlocked(readCurrentStateLocked())
            }
            val nowWall = clock.nowMillis()
            val nowElapsed = clock.elapsedRealtimeMs()
            val remainingLockout = resolveAndSyncRemainingLockout(
                storedWallUntil = snapshot.lockoutUntilMs,
                storedElapsedUntil = snapshot.lockoutUntilElapsedMs,
                nowWall = nowWall,
                nowElapsed = nowElapsed,
            )
            val hadPriorLockout = snapshot.lockoutUntilMs > 0L || snapshot.lockoutUntilElapsedMs > 0L
            val effectiveFailed = if (hadPriorLockout && remainingLockout == 0L && snapshot.failedAttempts >= maxAttempts) {
                0
            } else {
                snapshot.failedAttempts.coerceIn(0, maxAttempts)
            }
            val effectiveUntilWall = if (remainingLockout > 0L) nowWall + remainingLockout else 0L

            // Short-circuit while locked out without invoking PIN verification or extending the timer.
            val pinMatches = if (remainingLockout > 0L) false else repo.verifyPin(pin)
            val transition = AppLockPolicy.evaluateAttempt(
                currentFailedAttempts = effectiveFailed,
                currentLockoutUntilMs = effectiveUntilWall,
                pinMatches = pinMatches,
                nowMs = nowWall,
                maxAttempts = maxAttempts,
                lockoutDurationMs = lockoutDurationMs,
            )

            when {
                transition.unlocked -> {
                    if (currentLockGeneration() != expectedLockGeneration) {
                        return@withLock PinVerifyResult.Stale(readCurrentStateLocked())
                    }
                    monotonicLockoutUntilMs = 0L
                    repo.resetFailures()
                    if (!tryUnlockIfGenerationMatches(expectedLockGeneration)) {
                        return@withLock PinVerifyResult.Stale(readCurrentStateLocked())
                    }
                    PinVerifyResult.Unlocked(
                        AppLockState(
                            isEnabled = true,
                            isLocked = false,
                            failedAttempts = 0,
                            lockoutUntilMs = 0L,
                            remainingLockoutMs = 0L,
                            maxAttemptsBeforeLockout = maxAttempts,
                            hasPin = snapshot.hasPin,
                        ),
                    )
                }

                transition.lockedOut -> {
                    if (remainingLockout <= 0L) {
                        val monoUntil = nowElapsed + lockoutDurationMs
                        monotonicLockoutUntilMs = monoUntil
                        repo.saveFailureState(transition.nextFailedAttempts, transition.nextLockoutUntilMs, monoUntil)
                    }
                    clearSessionUnlocked()
                    PinVerifyResult.LockedOut(
                        AppLockState(
                            isEnabled = true,
                            isLocked = true,
                            failedAttempts = transition.nextFailedAttempts,
                            lockoutUntilMs = transition.nextLockoutUntilMs,
                            remainingLockoutMs = transition.remainingLockoutMs,
                            maxAttemptsBeforeLockout = maxAttempts,
                            hasPin = snapshot.hasPin,
                        ),
                    )
                }

                else -> {
                    monotonicLockoutUntilMs = 0L
                    repo.saveFailureState(transition.nextFailedAttempts, 0L, 0L)
                    if (relockOnFailure) {
                        clearSessionUnlocked()
                    }
                    PinVerifyResult.WrongPin(
                        state = AppLockState(
                            isEnabled = true,
                            isLocked = !isSessionUnlocked(),
                            failedAttempts = transition.nextFailedAttempts,
                            lockoutUntilMs = 0L,
                            remainingLockoutMs = 0L,
                            maxAttemptsBeforeLockout = maxAttempts,
                            hasPin = snapshot.hasPin,
                        ),
                        remainingAttempts = transition.remainingAttempts,
                    )
                }
            }
        } catch (error: IOException) {
            if (relockOnFailure) {
                clearSessionUnlocked()
            }
            val failure = classifyStorageFailure(error)
            PinVerifyResult.StorageError(failClosedStorageState(failure), failure)
        }
    }

    suspend fun unlockWithBiometric(
        expectedLockGeneration: Long = currentLockGeneration(),
    ): PinVerifyResult = verifyMutex.withLock {
        if (currentLockGeneration() != expectedLockGeneration) {
            return@withLock PinVerifyResult.Stale(readCurrentStateLocked())
        }
        try {
            val snapshot = repo.readSnapshot()
            setObservedStorageFailure(null)
            if (!snapshot.isEnabled) {
                monotonicLockoutUntilMs = 0L
                tryUnlockIfGenerationMatches(expectedLockGeneration)
                return@withLock PinVerifyResult.Unlocked(readCurrentStateLocked())
            }
            val nowWall = clock.nowMillis()
            val nowElapsed = clock.elapsedRealtimeMs()
            val remainingLockout = resolveAndSyncRemainingLockout(
                storedWallUntil = snapshot.lockoutUntilMs,
                storedElapsedUntil = snapshot.lockoutUntilElapsedMs,
                nowWall = nowWall,
                nowElapsed = nowElapsed,
            )
            if (remainingLockout > 0L) {
                clearSessionUnlocked()
                return@withLock PinVerifyResult.LockedOut(
                    AppLockState(
                        isEnabled = true,
                        isLocked = true,
                        failedAttempts = snapshot.failedAttempts.coerceAtLeast(maxAttempts),
                        lockoutUntilMs = nowWall + remainingLockout,
                        remainingLockoutMs = remainingLockout,
                        maxAttemptsBeforeLockout = maxAttempts,
                        hasPin = snapshot.hasPin,
                    ),
                )
            }
            if (currentLockGeneration() != expectedLockGeneration) {
                return@withLock PinVerifyResult.Stale(readCurrentStateLocked())
            }
            monotonicLockoutUntilMs = 0L
            repo.resetFailures()
            if (!tryUnlockIfGenerationMatches(expectedLockGeneration)) {
                return@withLock PinVerifyResult.Stale(readCurrentStateLocked())
            }
            PinVerifyResult.Unlocked(
                AppLockState(
                    isEnabled = true,
                    isLocked = false,
                    failedAttempts = 0,
                    lockoutUntilMs = 0L,
                    remainingLockoutMs = 0L,
                    maxAttemptsBeforeLockout = maxAttempts,
                    hasPin = snapshot.hasPin,
                ),
            )
        } catch (error: IOException) {
            clearSessionUnlocked()
            val failure = classifyStorageFailure(error)
            PinVerifyResult.StorageError(failClosedStorageState(failure), failure)
        }
    }

    /**
     * Marks the active foreground session as unlocked immediately after the user enables app lock
     * or saves a PIN from an already-unlocked session, preventing immediate relock on subsequent
     * configuration changes (rotation / dark mode).
     *
     * Guarded by [expectedLockGeneration] and active lockout checks so a concurrent [lockSession]
     * (e.g. non-config exit or screen-off during async PBKDF2 persistence) can never be overwritten.
     */
    suspend fun markSessionUnlockedOnEnable(
        expectedLockGeneration: Long = currentLockGeneration(),
    ): AppLockState = verifyMutex.withLock {
        val snapshot = try {
            repo.readSnapshot()
        } catch (error: IOException) {
            return@withLock failClosedStorageState(classifyStorageFailure(error))
        }
        val remainingLockout = resolveAndSyncRemainingLockout(
            storedWallUntil = snapshot.lockoutUntilMs,
            storedElapsedUntil = snapshot.lockoutUntilElapsedMs,
            nowWall = clock.nowMillis(),
            nowElapsed = clock.elapsedRealtimeMs(),
        )
        if (remainingLockout == 0L && tryUnlockIfGenerationMatches(expectedLockGeneration)) {
            monotonicLockoutUntilMs = 0L
        }
        readCurrentStateLocked()
    }

    /**
     * Safe legacy-deadlock recovery: disables app lock ONLY when lock is enabled, NO backup PIN
     * exists (`!repo.hasPin()`), AND the host confirms NO biometric or device-credential lock is
     * available (`!canUseBiometric`). Always fails closed when a PIN, biometric/screen lock,
     * stale generation, or unreadable storage failure exists.
     */
    suspend fun recoverFromNoCredentialDeadlock(
        canUseBiometric: Boolean,
        expectedLockGeneration: Long = currentLockGeneration(),
    ): Boolean = verifyMutex.withLock {
        if (canUseBiometric || currentLockGeneration() != expectedLockGeneration) return@withLock false
        try {
            val snapshot = repo.readSnapshot()
            setObservedStorageFailure(null)
            if (!snapshot.isEnabled) {
                monotonicLockoutUntilMs = 0L
                tryUnlockIfGenerationMatches(expectedLockGeneration)
                return@withLock false
            }
            if (snapshot.hasPin || currentLockGeneration() != expectedLockGeneration) return@withLock false
            repo.setLockEnabled(false)
            repo.resetFailures()
            monotonicLockoutUntilMs = 0L
            tryUnlockIfGenerationMatches(expectedLockGeneration)
            true
        } catch (_: IOException) {
            clearSessionUnlocked()
            false
        }
    }

    /**
     * Explicit, protected recovery from genuinely corrupted AppLock storage (`CorruptionException`):
     * - Rejects stale generation (e.g. concurrent screen-off / exit) without touching storage.
     * - Rejects while an in-memory monotonic lockout window is still active.
     * - Enforces Android system biometric/device-credential verification whenever available
     *   (`canUseBiometric && !systemAuthVerified -> RequiresSystemAuth`).
     * - Delegates to [AppLockRepositoryPort.resetCorruptedStorage], which resets storage ONLY if
     *   genuine corruption is encountered during the locked DataStore reset (healthy storage is
     *   never modified and returns [CorruptionRecoveryResult.NotCorrupted]).
     */
    suspend fun recoverFromCorruptedStorage(
        systemAuthVerified: Boolean,
        canUseBiometric: Boolean,
        expectedLockGeneration: Long = currentLockGeneration(),
    ): CorruptionRecoveryResult = verifyMutex.withLock {
        if (currentLockGeneration() != expectedLockGeneration) {
            return@withLock CorruptionRecoveryResult.StaleGeneration
        }
        val nowWall = clock.nowMillis()
        val nowElapsed = clock.elapsedRealtimeMs()
        val inMemoryRemaining = resolveAndSyncRemainingLockout(
            storedWallUntil = 0L,
            storedElapsedUntil = 0L,
            nowWall = nowWall,
            nowElapsed = nowElapsed,
        )
        if (inMemoryRemaining > 0L) {
            clearSessionUnlocked()
            return@withLock CorruptionRecoveryResult.LockedOut(
                AppLockState(
                    isEnabled = true,
                    isLocked = true,
                    failedAttempts = maxAttempts,
                    lockoutUntilMs = nowWall + inMemoryRemaining,
                    remainingLockoutMs = inMemoryRemaining,
                    maxAttemptsBeforeLockout = maxAttempts,
                    hasPin = false,
                    storageFailure = AppLockStorageFailureKind.CORRUPTED,
                ),
            )
        }
        if (canUseBiometric && !systemAuthVerified) {
            return@withLock CorruptionRecoveryResult.RequiresSystemAuth
        }
        if (currentLockGeneration() != expectedLockGeneration) {
            return@withLock CorruptionRecoveryResult.StaleGeneration
        }
        val didReset = try {
            repo.resetCorruptedStorage()
        } catch (error: IOException) {
            clearSessionUnlocked()
            val failure = classifyStorageFailure(error)
            return@withLock CorruptionRecoveryResult.Failed(failClosedStorageState(failure), failure)
        }
        if (!didReset) {
            val refreshed = readCurrentStateLocked()
            val refreshedFailure = refreshed.storageFailure
            return@withLock if (refreshedFailure != null) {
                CorruptionRecoveryResult.Failed(refreshed, refreshedFailure)
            } else {
                CorruptionRecoveryResult.NotCorrupted(refreshed)
            }
        }
        if (!tryUnlockIfGenerationMatches(expectedLockGeneration)) {
            return@withLock CorruptionRecoveryResult.StaleGeneration
        }
        monotonicLockoutUntilMs = 0L
        CorruptionRecoveryResult.Recovered(readCurrentStateLocked())
    }

    fun lockSession() {
        synchronized(sessionLock) {
            sessionUnlocked = false
            lockGeneration += 1L
        }
    }

    private fun failClosedStorageState(failure: AppLockStorageFailureKind): AppLockState {
        setObservedStorageFailure(failure)
        return AppLockState(
            isEnabled = true,
            isLocked = true,
            failedAttempts = 0,
            lockoutUntilMs = 0L,
            remainingLockoutMs = 0L,
            maxAttemptsBeforeLockout = maxAttempts,
            hasPin = false,
            storageFailure = failure,
        )
    }

    private fun classifyStorageFailure(error: IOException): AppLockStorageFailureKind =
        if (error is AppLockStorageException) error.kind else AppLockStorageFailureKind.IO_ERROR

    private fun resolveAndSyncRemainingLockout(
        storedWallUntil: Long,
        storedElapsedUntil: Long,
        nowWall: Long,
        nowElapsed: Long,
    ): Long {
        val rem = AppLockPolicy.resolveRemainingLockoutMs(
            storedWallUntilMs = storedWallUntil,
            storedElapsedUntilMs = storedElapsedUntil,
            inMemoryElapsedUntilMs = monotonicLockoutUntilMs,
            nowWallMs = nowWall,
            nowElapsedMs = nowElapsed,
            lockoutDurationMs = lockoutDurationMs,
        )
        monotonicLockoutUntilMs = if (rem > 0L) {
            if (monotonicLockoutUntilMs > 0L) monotonicLockoutUntilMs else nowElapsed + rem
        } else {
            0L
        }
        return rem
    }
}

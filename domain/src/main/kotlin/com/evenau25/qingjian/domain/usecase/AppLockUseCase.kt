/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.domain.model.AppLockState
import com.evenau25.qingjian.domain.port.AppLockRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.SystemClockPort
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Outcome of a single PIN or biometric verification attempt. */
sealed class PinVerifyResult {
    data class Unlocked(val state: AppLockState) : PinVerifyResult()
    data class WrongPin(val state: AppLockState, val remainingAttempts: Int) : PinVerifyResult()
    data class LockedOut(val state: AppLockState) : PinVerifyResult()
}

/**
 * Pure, side-effect-free PIN/lockout transition rules:
 * - Failures `1..4` allow immediate retry (`lockoutUntilMs == 0L`).
 * - The 5th consecutive failure locks for exact `30_000L` ms (`nowMs + 30_000L`).
 * - Attempts while `nowMs < lockoutUntilMs` are rejected without extending the lockout window.
 * - Any valid attempt once unlocked/expired resets `failedAttempts` to `0`.
 */
object AppLockPolicy {
    const val MAX_FAILED_ATTEMPTS: Int = 5
    const val LOCKOUT_DURATION_MS: Long = 30_000L

    data class Transition(
        val nextFailedAttempts: Int,
        val nextLockoutUntilMs: Long,
        val unlocked: Boolean,
        val lockedOut: Boolean,
        val remainingAttempts: Int,
        val remainingLockoutMs: Long,
    )

    fun evaluateAttempt(
        currentFailedAttempts: Int,
        currentLockoutUntilMs: Long,
        pinMatches: Boolean,
        nowMs: Long,
        maxAttempts: Int = MAX_FAILED_ATTEMPTS,
        lockoutDurationMs: Long = LOCKOUT_DURATION_MS,
    ): Transition {
        require(maxAttempts >= 1) { "maxAttempts 必须大于等于 1" }
        require(lockoutDurationMs >= 0L) { "lockoutDurationMs 不可为负" }

        if (currentLockoutUntilMs > nowMs) {
            return Transition(
                nextFailedAttempts = currentFailedAttempts.coerceAtLeast(maxAttempts),
                nextLockoutUntilMs = currentLockoutUntilMs,
                unlocked = false,
                lockedOut = true,
                remainingAttempts = 0,
                remainingLockoutMs = currentLockoutUntilMs - nowMs,
            )
        }

        val effectivePrior = if (currentLockoutUntilMs > 0L && currentFailedAttempts >= maxAttempts) {
            0
        } else {
            currentFailedAttempts.coerceIn(0, maxAttempts)
        }

        if (pinMatches) {
            return Transition(
                nextFailedAttempts = 0,
                nextLockoutUntilMs = 0L,
                unlocked = true,
                lockedOut = false,
                remainingAttempts = maxAttempts,
                remainingLockoutMs = 0L,
            )
        }

        val nextFailed = effectivePrior + 1
        return if (nextFailed >= maxAttempts) {
            val until = nowMs + lockoutDurationMs
            Transition(
                nextFailedAttempts = maxAttempts,
                nextLockoutUntilMs = until,
                unlocked = false,
                lockedOut = true,
                remainingAttempts = 0,
                remainingLockoutMs = lockoutDurationMs,
            )
        } else {
            Transition(
                nextFailedAttempts = nextFailed,
                nextLockoutUntilMs = 0L,
                unlocked = false,
                lockedOut = false,
                remainingAttempts = maxAttempts - nextFailed,
                remainingLockoutMs = 0L,
            )
        }
    }

    /**
     * Resolves tamper-resistant remaining lockout duration:
     * - Prefers the in-process monotonic deadline (`elapsedRealtimeMs`) so wall-clock forward jumps
     *   cannot bypass lockout and backward rollbacks cannot extend lockout beyond [lockoutDurationMs].
     * - Across cold restarts within the same boot, prefers persisted monotonic `storedElapsedUntilMs`.
     * - Falls back to wall-clock bounded to `[0, lockoutDurationMs]` after a reboot or for legacy storage.
     */
    fun resolveRemainingLockoutMs(
        storedWallUntilMs: Long,
        storedElapsedUntilMs: Long,
        inMemoryElapsedUntilMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        lockoutDurationMs: Long = LOCKOUT_DURATION_MS,
    ): Long {
        require(lockoutDurationMs >= 0L) { "lockoutDurationMs 不可为负" }
        if (inMemoryElapsedUntilMs > 0L) {
            return (inMemoryElapsedUntilMs - nowElapsedMs).coerceIn(0L, lockoutDurationMs)
        }
        if (storedElapsedUntilMs > 0L) {
            val elapsedRem = storedElapsedUntilMs - nowElapsedMs
            if (elapsedRem <= lockoutDurationMs) {
                return elapsedRem.coerceAtLeast(0L)
            }
        }
        if (storedWallUntilMs > 0L) {
            return (storedWallUntilMs - nowWallMs).coerceIn(0L, lockoutDurationMs)
        }
        return 0L
    }
}

/**
 * Cold-start & background PIN/biometric application lock state machine backed by
 * [AppLockRepositoryPort], serialized via [Mutex], and anchored to [ClockPort.elapsedRealtimeMs]
 * to resist system wall-clock tampering.
 */
class AppLockUseCase(
    private val repo: AppLockRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
    private val maxAttempts: Int = AppLockPolicy.MAX_FAILED_ATTEMPTS,
    private val lockoutDurationMs: Long = AppLockPolicy.LOCKOUT_DURATION_MS,
) {
    private val verifyMutex = Mutex()

    @Volatile
    private var sessionUnlocked: Boolean = false

    private val lockGeneration = AtomicLong(0L)

    private var monotonicLockoutUntilMs: Long = 0L

    fun currentLockGeneration(): Long = lockGeneration.get()

    suspend fun currentState(): AppLockState = verifyMutex.withLock { readCurrentStateLocked() }

    private suspend fun readCurrentStateLocked(): AppLockState {
        val enabled = repo.isLockEnabled()
        if (!enabled) {
            monotonicLockoutUntilMs = 0L
            return AppLockState(
                isEnabled = false,
                isLocked = false,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                remainingLockoutMs = 0L,
                maxAttemptsBeforeLockout = maxAttempts,
            )
        }
        val nowWall = clock.nowMillis()
        val nowElapsed = clock.elapsedRealtimeMs()
        val storedFailed = repo.getFailedAttempts()
        val storedWallUntil = repo.getLockoutUntilMs()
        val storedElapsedUntil = repo.getLockoutUntilElapsedMs()
        val remainingLockout = resolveAndSyncRemainingLockout(storedWallUntil, storedElapsedUntil, nowWall, nowElapsed)
        val hadPriorLockout = storedWallUntil > 0L || storedElapsedUntil > 0L
        val effectiveFailed = if (hadPriorLockout && remainingLockout == 0L && storedFailed >= maxAttempts) {
            0
        } else {
            storedFailed.coerceIn(0, maxAttempts)
        }
        val effectiveUntilWall = if (remainingLockout > 0L) nowWall + remainingLockout else 0L
        return AppLockState(
            isEnabled = true,
            isLocked = !sessionUnlocked,
            failedAttempts = effectiveFailed,
            lockoutUntilMs = effectiveUntilWall,
            remainingLockoutMs = remainingLockout,
            maxAttemptsBeforeLockout = maxAttempts,
        )
    }

    suspend fun verifyPin(
        pin: String,
        relockOnFailure: Boolean = true,
    ): PinVerifyResult = verifyMutex.withLock {
        val enabled = repo.isLockEnabled()
        if (!enabled) {
            monotonicLockoutUntilMs = 0L
            sessionUnlocked = true
            return@withLock PinVerifyResult.Unlocked(readCurrentStateLocked())
        }
        val nowWall = clock.nowMillis()
        val nowElapsed = clock.elapsedRealtimeMs()
        val storedFailed = repo.getFailedAttempts()
        val storedWallUntil = repo.getLockoutUntilMs()
        val storedElapsedUntil = repo.getLockoutUntilElapsedMs()
        val remainingLockout = resolveAndSyncRemainingLockout(storedWallUntil, storedElapsedUntil, nowWall, nowElapsed)
        val hadPriorLockout = storedWallUntil > 0L || storedElapsedUntil > 0L
        val effectiveFailed = if (hadPriorLockout && remainingLockout == 0L && storedFailed >= maxAttempts) {
            0
        } else {
            storedFailed.coerceIn(0, maxAttempts)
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
                monotonicLockoutUntilMs = 0L
                repo.resetFailures()
                sessionUnlocked = true
                PinVerifyResult.Unlocked(
                    AppLockState(
                        isEnabled = true,
                        isLocked = false,
                        failedAttempts = 0,
                        lockoutUntilMs = 0L,
                        remainingLockoutMs = 0L,
                        maxAttemptsBeforeLockout = maxAttempts,
                    ),
                )
            }

            transition.lockedOut -> {
                if (remainingLockout <= 0L) {
                    val monoUntil = nowElapsed + lockoutDurationMs
                    monotonicLockoutUntilMs = monoUntil
                    repo.saveFailureState(transition.nextFailedAttempts, transition.nextLockoutUntilMs, monoUntil)
                }
                sessionUnlocked = false
                PinVerifyResult.LockedOut(
                    AppLockState(
                        isEnabled = true,
                        isLocked = true,
                        failedAttempts = transition.nextFailedAttempts,
                        lockoutUntilMs = transition.nextLockoutUntilMs,
                        remainingLockoutMs = transition.remainingLockoutMs,
                        maxAttemptsBeforeLockout = maxAttempts,
                    ),
                )
            }

            else -> {
                monotonicLockoutUntilMs = 0L
                repo.saveFailureState(transition.nextFailedAttempts, 0L, 0L)
                if (relockOnFailure) {
                    sessionUnlocked = false
                }
                PinVerifyResult.WrongPin(
                    state = AppLockState(
                        isEnabled = true,
                        isLocked = !sessionUnlocked,
                        failedAttempts = transition.nextFailedAttempts,
                        lockoutUntilMs = 0L,
                        remainingLockoutMs = 0L,
                        maxAttemptsBeforeLockout = maxAttempts,
                    ),
                    remainingAttempts = transition.remainingAttempts,
                )
            }
        }
    }

    suspend fun unlockWithBiometric(): PinVerifyResult = verifyMutex.withLock {
        val enabled = repo.isLockEnabled()
        if (!enabled) {
            monotonicLockoutUntilMs = 0L
            sessionUnlocked = true
            return@withLock PinVerifyResult.Unlocked(readCurrentStateLocked())
        }
        val nowWall = clock.nowMillis()
        val nowElapsed = clock.elapsedRealtimeMs()
        val storedWallUntil = repo.getLockoutUntilMs()
        val storedElapsedUntil = repo.getLockoutUntilElapsedMs()
        val remainingLockout = resolveAndSyncRemainingLockout(storedWallUntil, storedElapsedUntil, nowWall, nowElapsed)
        if (remainingLockout > 0L) {
            sessionUnlocked = false
            return@withLock PinVerifyResult.LockedOut(
                AppLockState(
                    isEnabled = true,
                    isLocked = true,
                    failedAttempts = repo.getFailedAttempts().coerceAtLeast(maxAttempts),
                    lockoutUntilMs = nowWall + remainingLockout,
                    remainingLockoutMs = remainingLockout,
                    maxAttemptsBeforeLockout = maxAttempts,
                ),
            )
        }
        monotonicLockoutUntilMs = 0L
        repo.resetFailures()
        sessionUnlocked = true
        PinVerifyResult.Unlocked(
            AppLockState(
                isEnabled = true,
                isLocked = false,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                remainingLockoutMs = 0L,
                maxAttemptsBeforeLockout = maxAttempts,
            ),
        )
    }

    /**
     * Marks the active foreground session as unlocked immediately after the user enables app lock
     * or saves a PIN from an already-unlocked session, preventing immediate relock on subsequent
     * configuration changes (rotation / dark mode).
     *
     * Guarded by [expectedLockGeneration] and active lockout checks so a concurrent [lockSession]
     * (e.g. non-config exit during async PBKDF2 persistence) can never be overwritten.
     */
    suspend fun markSessionUnlockedOnEnable(
        expectedLockGeneration: Long = lockGeneration.get(),
    ): AppLockState = verifyMutex.withLock {
        val remainingLockout = resolveAndSyncRemainingLockout(
            storedWallUntil = repo.getLockoutUntilMs(),
            storedElapsedUntil = repo.getLockoutUntilElapsedMs(),
            nowWall = clock.nowMillis(),
            nowElapsed = clock.elapsedRealtimeMs(),
        )
        if (remainingLockout == 0L && lockGeneration.get() == expectedLockGeneration) {
            monotonicLockoutUntilMs = 0L
            sessionUnlocked = true
            if (lockGeneration.get() != expectedLockGeneration) {
                sessionUnlocked = false
            }
        }
        readCurrentStateLocked()
    }

    /**
     * Safe legacy-deadlock recovery: disables app lock ONLY when lock is enabled, NO backup PIN
     * exists (`!repo.hasPin()`), AND the host confirms NO biometric or device-credential lock is
     * available (`!canUseBiometric`). Always fails closed when a PIN or biometric/screen lock exists.
     */
    suspend fun recoverFromNoCredentialDeadlock(canUseBiometric: Boolean): Boolean = verifyMutex.withLock {
        if (canUseBiometric) return@withLock false
        if (!repo.isLockEnabled()) {
            monotonicLockoutUntilMs = 0L
            sessionUnlocked = true
            return@withLock false
        }
        if (repo.hasPin()) return@withLock false
        repo.setLockEnabled(false)
        repo.resetFailures()
        monotonicLockoutUntilMs = 0L
        sessionUnlocked = true
        true
    }

    fun lockSession() {
        sessionUnlocked = false
        lockGeneration.incrementAndGet()
    }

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

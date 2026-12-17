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
}

/**
 * Cold-start PIN & biometric application lock state machine backed by [AppLockRepositoryPort]
 * and an injectable [ClockPort] for deterministic testing.
 */
class AppLockUseCase(
    private val repo: AppLockRepositoryPort,
    private val clock: ClockPort = SystemClockPort,
    private val maxAttempts: Int = AppLockPolicy.MAX_FAILED_ATTEMPTS,
    private val lockoutDurationMs: Long = AppLockPolicy.LOCKOUT_DURATION_MS,
) {
    private var sessionUnlocked: Boolean = false

    suspend fun currentState(): AppLockState {
        val enabled = repo.isLockEnabled()
        if (!enabled) {
            return AppLockState(
                isEnabled = false,
                isLocked = false,
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                remainingLockoutMs = 0L,
                maxAttemptsBeforeLockout = maxAttempts,
            )
        }
        val nowMs = clock.nowMillis()
        val storedFailed = repo.getFailedAttempts()
        val storedUntil = repo.getLockoutUntilMs()
        val remainingLockout = (storedUntil - nowMs).coerceAtLeast(0L)
        val effectiveFailed = if (storedUntil > 0L && remainingLockout == 0L && storedFailed >= maxAttempts) {
            0
        } else {
            storedFailed.coerceIn(0, maxAttempts)
        }
        return AppLockState(
            isEnabled = true,
            isLocked = !sessionUnlocked,
            failedAttempts = effectiveFailed,
            lockoutUntilMs = if (remainingLockout > 0L) storedUntil else 0L,
            remainingLockoutMs = remainingLockout,
            maxAttemptsBeforeLockout = maxAttempts,
        )
    }

    suspend fun verifyPin(pin: String): PinVerifyResult {
        val enabled = repo.isLockEnabled()
        if (!enabled) {
            sessionUnlocked = true
            return PinVerifyResult.Unlocked(currentState())
        }
        val nowMs = clock.nowMillis()
        val storedFailed = repo.getFailedAttempts()
        val storedUntil = repo.getLockoutUntilMs()

        // Short-circuit while locked out without invoking PIN verification or extending the timer.
        val pinMatches = if (storedUntil > nowMs) false else repo.verifyPin(pin)
        val transition = AppLockPolicy.evaluateAttempt(
            currentFailedAttempts = storedFailed,
            currentLockoutUntilMs = storedUntil,
            pinMatches = pinMatches,
            nowMs = nowMs,
            maxAttempts = maxAttempts,
            lockoutDurationMs = lockoutDurationMs,
        )

        return when {
            transition.unlocked -> {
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
                if (storedUntil <= nowMs) {
                    repo.saveFailureState(transition.nextFailedAttempts, transition.nextLockoutUntilMs)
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
                repo.saveFailureState(transition.nextFailedAttempts, 0L)
                sessionUnlocked = false
                PinVerifyResult.WrongPin(
                    state = AppLockState(
                        isEnabled = true,
                        isLocked = true,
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

    suspend fun unlockWithBiometric(): PinVerifyResult {
        val enabled = repo.isLockEnabled()
        if (!enabled) {
            sessionUnlocked = true
            return PinVerifyResult.Unlocked(currentState())
        }
        val nowMs = clock.nowMillis()
        val storedUntil = repo.getLockoutUntilMs()
        if (storedUntil > nowMs) {
            sessionUnlocked = false
            return PinVerifyResult.LockedOut(
                AppLockState(
                    isEnabled = true,
                    isLocked = true,
                    failedAttempts = repo.getFailedAttempts().coerceAtLeast(maxAttempts),
                    lockoutUntilMs = storedUntil,
                    remainingLockoutMs = storedUntil - nowMs,
                    maxAttemptsBeforeLockout = maxAttempts,
                ),
            )
        }
        repo.resetFailures()
        sessionUnlocked = true
        return PinVerifyResult.Unlocked(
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

    fun lockSession() {
        sessionUnlocked = false
    }
}

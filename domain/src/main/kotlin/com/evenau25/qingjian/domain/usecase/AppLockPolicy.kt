/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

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

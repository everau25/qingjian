/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import com.evenau25.qingjian.capture.CaptureRuntimeHost
import kotlinx.coroutines.delay

/** Outcome of one overlay-guarded screen capture attempt (R08). */
internal sealed class ScreenCaptureAttempt {
    data class Captured(val frame: CapturedFrame) : ScreenCaptureAttempt()
    data object HideFailed : ScreenCaptureAttempt()
    data object ScreencapFailed : ScreenCaptureAttempt()
}

/**
 * Acquires a token-scoped 3-state temporary hide lease around `screencap` (R08):
 * - `HIDE_FAILED`: skips `screencap` completely (0 captures) while still releasing the lease in `finally`.
 * - `NO_OVERLAY`: captures immediately without compositor settle delay, still holding the lease across capture.
 * - `HIDDEN`: waits [overlaySettleDelayMs] before capturing, then restores debug pill and releases lease in `finally`.
 */
internal suspend fun captureScreenFrameAttemptWithOverlaysHidden(
    host: CaptureRuntimeHost,
    shell: ShellRunner,
    state: RootCaptureState,
    overlaySettleDelayMs: Long,
    capture: (suspend () -> CapturedFrame?)? = null,
): ScreenCaptureAttempt {
    val hideLease = host.captureFeedback.acquireScreenshotHideLease()
    return try {
        if (!hideLease.canCapture) return ScreenCaptureAttempt.HideFailed
        val frame = try {
            host.setDebugPillTemporarilyHidden(true)
            if (hideLease.overlayHidden) delay(overlaySettleDelayMs)
            if (capture != null) capture() else RootCaptureProbeHelpers.captureScreenFrame(shell, state)
        } finally {
            host.setDebugPillTemporarilyHidden(false)
        }
        if (frame != null) ScreenCaptureAttempt.Captured(frame) else ScreenCaptureAttempt.ScreencapFailed
    } finally {
        hideLease.release()
    }
}

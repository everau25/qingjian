/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.AppLockUseCase

/**
 * Connects [RecognitionLiveUpdate] active-undo reconciliation to [BackgroundRelockTracker] so
 * screen-off relocks, activity finishes, and 30-second background grace timeouts immediately strip
 * or withdraw stale notification 4701 "撤销" actions (R13).
 */
internal fun bindNotificationUndoLifecycle(
    liveUpdate: RecognitionLiveUpdate,
    relockTracker: BackgroundRelockTracker,
    lockUseCaseProvider: () -> AppLockUseCase?,
    clock: ClockPort,
) {
    liveUpdate.bindUndoLifecycle(
        elapsedRealtimeProvider = clock::elapsedRealtimeMs,
        remainingGraceMsProvider = { relockTracker.remainingBackgroundGraceMs(clock.elapsedRealtimeMs()) },
        reconcileBeforeCheck = {
            relockTracker.enforceRelockIfBackgroundExpired(
                elapsedRealtimeMs = clock.elapsedRealtimeMs(),
                lockUseCase = lockUseCaseProvider(),
            )
        },
    )
    relockTracker.addRelockListener { liveUpdate.reconcileUndoAction() }
    relockTracker.addBackgroundedListener { liveUpdate.onAppBackgrounded() }
}

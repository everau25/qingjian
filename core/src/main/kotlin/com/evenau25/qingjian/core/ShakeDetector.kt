/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.core

/** Three separated strong movements in 700 ms, with a 3 second cooldown and stale-batch guard. */
class ShakeDetector {
    private var first = -1L
    private var lastPeak = -1L
    private var lastTrigger = -3000L
    private var count = 0

    fun sample(timeMs: Long, x: Float, y: Float, z: Float, receivedAtMs: Long = timeMs): Boolean {
        if (receivedAtMs - timeMs !in 0..1500L) {
            first = -1L
            lastPeak = -1L
            count = 0
            return false
        }
        if (timeMs - lastTrigger < 3000L || x * x + y * y + z * z < 24f * 24f) return false
        if (lastPeak >= 0L && timeMs - lastPeak < 120L) return false
        if (first < 0L || timeMs - first > 700L) {
            first = timeMs
            count = 0
        }
        lastPeak = timeMs
        if (++count < 3) return false
        lastTrigger = timeMs
        first = -1L
        count = 0
        return true
    }
}

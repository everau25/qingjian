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

enum class CaptureBlocker { DISABLED, PERMISSION, CONNECTION, RUNTIME, NONE }

/** A saved feature switch is intent, not proof that the capture pipeline is usable. */
data class CaptureReadiness(
    val enabled: Boolean,
    val permitted: Boolean,
    val connected: Boolean,
    val runtimeRunning: Boolean,
) {
    val blocker: CaptureBlocker
        get() = when {
            !enabled -> CaptureBlocker.DISABLED
            !permitted -> CaptureBlocker.PERMISSION
            !connected -> CaptureBlocker.CONNECTION
            !runtimeRunning -> CaptureBlocker.RUNTIME
            else -> CaptureBlocker.NONE
        }
}

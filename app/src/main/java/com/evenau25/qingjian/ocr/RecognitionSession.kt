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
package com.evenau25.qingjian.ocr

import java.util.concurrent.atomic.AtomicLong

/** User-facing offline recognition error carrying a localized message safe to surface. */
class RecognitionException(val userMessage: String) : Exception(userMessage)

/**
 * Monotonic generation counter guarding in-flight offline recognition work.
 * Incrementing via [invalidate] prevents stale queued/in-flight captures from publishing after reset.
 */
class RecognitionSession {
    private val epoch = AtomicLong(0L)

    val generation: Long
        get() = epoch.get()

    fun invalidate(): Long = epoch.incrementAndGet()
}

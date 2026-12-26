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

/** Sanitizes device/diagnostic strings by stripping control characters and enforcing length limits. */
object ColorOsGuidance {
    private val controlChars = Regex("[\\p{Cntrl}]")

    fun sanitize(value: String, maxLength: Int): String =
        value.replace(controlChars, " ").trim().take(maxLength)
}

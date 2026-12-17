/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.state

import java.time.Instant
import java.time.ZoneId

private const val VIEW_KEY_BUCKET_MS: Long = 30_000L

/**
 * Composes a collision-free cache/snapshot key for ledger views.
 * Includes BOTH the resolved local calendar date and the 30-second epoch bucket so crossing
 * midnight inside the same 30-second bucket (e.g. UTC+8 / half-hour zones / DST) always
 * invalidates "今天 / 昨天" relative labels and today indicators.
 */
fun composeViewKey(
    revision: Long,
    monthKey: String,
    search: String,
    filterType: String?,
    ledgerId: Long,
    privacyMask: Boolean,
    nowMs: Long,
    zoneId: ZoneId,
): String {
    val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().toString()
    val bucket = Math.floorDiv(nowMs, VIEW_KEY_BUCKET_MS)
    val filterToken = filterType ?: ""
    return buildString(96) {
        append("r=").append(revision)
        append("|l=").append(ledgerId)
        append("|m=").append(monthKey.length).append(':').append(monthKey)
        append("|s=").append(search.length).append(':').append(search)
        append("|f=").append(filterToken.length).append(':').append(filterToken)
        append("|fn=").append(if (filterType == null) '0' else '1')
        append("|p=").append(if (privacyMask) '1' else '0')
        append("|d=").append(localDate)
        append("|b=").append(bucket)
    }
}

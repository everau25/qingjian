/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.port

/**
 * Monotonic capture epoch port fencing background auto-capture writes against full JSON backup
 * restore (R05) without ever holding a database transaction across coroutine awaits.
 *
 * Implementations used in production start at generation `1L` and increment before every restore
 * database transaction. Capture write transactions verify `!isGenerationStale(expectedGeneration)`
 * inside `TransactionRunner.inTransaction`; because SQLite serializes transactions, any in-flight
 * capture either commits before restore wipes all tables or runs after restore and aborts cleanly
 * with zero writes.
 */
interface CaptureGenerationPort {
    fun currentGeneration(): Long

    fun isCapturePaused(): Boolean = false

    fun isGenerationStale(expectedGeneration: Long): Boolean =
        isCapturePaused() || currentGeneration() != expectedGeneration

    companion object {
        const val RESTORE_FENCE_MESSAGE: String = "账本已恢复，旧识别已取消"

        /** Default unfenced port for pure domain tests that do not exercise backup-restore fencing. */
        val Unfenced: CaptureGenerationPort = object : CaptureGenerationPort {
            override fun currentGeneration(): Long = 0L
        }
    }
}

/**
 * Thrown inside an atomic DB transaction when an in-flight full-edit capture commit discovers its
 * starting [expectedGeneration] has been superseded by a full backup restore.
 */
class StaleCaptureGenerationException(
    val expectedGeneration: Long,
    val actualGeneration: Long,
) : IllegalStateException("账本已恢复，旧识别记录已作废")

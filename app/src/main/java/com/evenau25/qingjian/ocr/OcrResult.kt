/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-only).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License only.
 */
package com.evenau25.qingjian.ocr

import android.graphics.Rect

/** Single detected text line with optional bounding box in bitmap pixel coordinates. */
data class OcrLine(
    val text: String,
    val box: Rect? = null,
)

/** Ephemeral in-memory output of a single offline PP-OCRv6 pass. */
data class LocalOcrResult(
    val width: Int,
    val height: Int,
    val elapsedMs: Long,
    val lines: List<OcrLine>,
) {
    val rawText: String
        get() = lines.joinToString("\n") { it.text }
}

/** User-facing failure raised by offline OCR preparation or inference. */
class RecognitionException(
    val userMessage: String,
    cause: Throwable? = null,
) : RuntimeException(userMessage, cause)

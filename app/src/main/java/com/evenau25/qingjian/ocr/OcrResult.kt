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

import android.graphics.Rect
import com.evenau25.qingjian.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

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

    fun json(): JSONObject = JSONObject()
        .put("engine", BuildConfig.LOCAL_OCR_ENGINE)
        .put("width", width)
        .put("height", height)
        .put("elapsedMs", elapsedMs)
        .put("lineCount", lines.size)
        .put("lines", JSONArray().apply {
            lines.forEach { line ->
                put(
                    JSONObject().put(
                        "box",
                        line.box?.let { JSONArray(listOf(it.left, it.top, it.right, it.bottom)) }
                            ?: JSONObject.NULL,
                    ),
                )
            }
        })
}

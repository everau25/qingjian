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

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.engine.OCREngine
import com.paddle.ocr.util.OpenCVUtils
import java.io.Closeable
import kotlin.math.roundToInt

/**
 * Bundled offline PP-OCRv6 Tiny recognizer backed by `:paddle-ocr-sdk` and ONNX Runtime.
 * Must always be invoked on a background thread and managed via [LocalInferenceGate].
 */
class LocalOcr(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private var engine: OCREngine? = null
    private var closed = false

    @Synchronized
    fun recognize(bitmap: Bitmap): LocalOcrResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "本地识别必须在后台线程运行" }
        check(!closed) { "本地识别已关闭" }
        val started = SystemClock.elapsedRealtime()
        val active = engine ?: run {
            check(OpenCVUtils.init(appContext)) { "本地识别组件加载失败" }
            OCREngine(
                context = appContext,
                config = PaddleOCRConfig(),
                engineConfig = EngineConfig(numThreads = DEFAULT_NUM_THREADS),
                detModelAsset = DET_MODEL_ASSET,
                recModelAsset = REC_MODEL_ASSET,
                recConfigAsset = REC_CONFIG_ASSET,
            ).also { engine = it }
        }
        val result = active.run(bitmap)
        return LocalOcrResult(
            width = bitmap.width,
            height = bitmap.height,
            elapsedMs = SystemClock.elapsedRealtime() - started,
            lines = result.results.map { reading ->
                val points = reading.box.points
                val box = points.takeIf { it.isNotEmpty() }?.let { pts ->
                    Rect(
                        pts.minOf { it.x }.roundToInt().coerceIn(0, bitmap.width),
                        pts.minOf { it.y }.roundToInt().coerceIn(0, bitmap.height),
                        pts.maxOf { it.x }.roundToInt().coerceIn(0, bitmap.width),
                        pts.maxOf { it.y }.roundToInt().coerceIn(0, bitmap.height),
                    )
                }
                OcrLine(reading.text, box)
            },
        )
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            try {
                engine?.release()
            } finally {
                engine = null
            }
        }
    }

    companion object {
        const val DET_MODEL_ASSET = "models/v6/det/inference.onnx"
        const val REC_MODEL_ASSET = "models/v6/rec/inference.onnx"
        const val REC_CONFIG_ASSET = "models/v6/rec/inference.yml"
        private const val DEFAULT_NUM_THREADS = 4
    }
}

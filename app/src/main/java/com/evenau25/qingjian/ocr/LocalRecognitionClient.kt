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
import android.graphics.BitmapFactory
import com.evenau25.qingjian.core.LocalOcrBillParser
import com.evenau25.qingjian.core.LocalOcrLine
import com.evenau25.qingjian.core.TransactionRejection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Bundled offline recognition client with zero network dependency.
 * Skips JPEG decoding and PP-OCRv6 completely when a valid `cachedOcr` hit is supplied.
 */
class LocalRecognitionClient internal constructor(
    private val decodeBounds: (ByteArray) -> Pair<Int, Int>,
    private val decodeAndRecognize: suspend (ByteArray, () -> Unit) -> LocalOcrResult,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        context: Context,
        gate: LocalInferenceGate = LocalInferenceGate.shared,
    ) : this(
        decodeBounds = ::readImageBounds,
        decodeAndRecognize = { bytes, checkAllowed ->
            val appContext = context.applicationContext
            gate.runWithWarmOcr(appContext) { engine ->
                checkAllowed()
                val bitmap: Bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw RecognitionException("图片无法读取，请重新截图")
                try {
                    val ocr = engine.recognize(bitmap)
                    checkAllowed()
                    ocr
                } finally {
                    bitmap.recycle()
                }
            }
        },
    )

    suspend fun recognizePrepared(
        submitted: ByteArray,
        receivedAt: Long = System.currentTimeMillis(),
        onPrepared: (ByteArray) -> Unit = {},
        stillAllowed: () -> Boolean = { true },
        livePaymentAt: Long? = null,
        expenseOnly: Boolean = false,
        origin: String = "",
        automatic: Boolean = expenseOnly || livePaymentAt != null,
        cachedOcr: LocalOcrResult? = null,
    ): RecognitionResult = withContext(dispatcher) {
        val taskContext = currentCoroutineContext()
        fun checkAllowed() {
            taskContext.ensureActive()
            if (!stillAllowed()) throw CancellationException("识别已停止")
        }
        checkAllowed()
        if (submitted.isEmpty() || submitted.size > MAX_IMAGE_BYTES) {
            throw RecognitionException("图片过大或已失效，请重新截图")
        }

        val effectiveCapturedAt = clampCapturedAtForSkew(receivedAt, livePaymentAt)
        val manualCapture = !automatic

        // Fast path: skip JPEG decoding and PP-OCRv6 completely when EphemeralOcrResultCache hits.
        val reusable = cachedOcr?.takeIf {
            it.width in 1..MAX_IMAGE_EDGE && it.height in 1..MAX_IMAGE_EDGE
        }
        if (reusable != null) {
            onPrepared(submitted)
            checkAllowed()
            return@withContext finalizeFromOcr(
                ocr = reusable,
                effectiveCapturedAt = effectiveCapturedAt,
                livePaymentAt = livePaymentAt,
                expenseOnly = expenseOnly,
                origin = origin,
                automatic = automatic,
                manualCapture = manualCapture,
            )
        }

        val (width, height) = decodeBounds(submitted)
        if (width !in 1..MAX_IMAGE_EDGE || height !in 1..MAX_IMAGE_EDGE) {
            throw RecognitionException("图片尺寸无效，请重新截图")
        }
        onPrepared(submitted)
        checkAllowed()

        val ocr = decodeAndRecognize(submitted, ::checkAllowed)
        checkAllowed()
        finalizeFromOcr(
            ocr = ocr,
            effectiveCapturedAt = effectiveCapturedAt,
            livePaymentAt = livePaymentAt,
            expenseOnly = expenseOnly,
            origin = origin,
            automatic = automatic,
            manualCapture = manualCapture,
        )
    }

    private fun finalizeFromOcr(
        ocr: LocalOcrResult,
        effectiveCapturedAt: Long,
        livePaymentAt: Long?,
        expenseOnly: Boolean,
        origin: String,
        automatic: Boolean,
        manualCapture: Boolean,
    ): RecognitionResult {
        val raw = ocr.rawText.take(MAX_RAW_TEXT_CHARS)
        TransactionRejection.reason(ocr.rawText, manualCapture = manualCapture)?.let { reason ->
            return RecognitionResult(rawText = raw, bill = null, skipReason = reason)
        }
        val lines = ocr.lines.map { line ->
            val box = line.box
            LocalOcrLine(line.text, box?.left ?: 0, box?.top ?: 0, box?.right ?: 0, box?.bottom ?: 0)
        }
        val bill = LocalOcrBillParser.parse(
            lines = lines,
            width = ocr.width,
            height = ocr.height,
            capturedAt = effectiveCapturedAt,
            livePaymentAt = livePaymentAt,
            expenseOnly = expenseOnly,
            origin = origin,
            automatic = automatic,
        )
        return RecognitionResult(rawText = raw, bill = bill)
    }

    companion object {
        const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
        const val MAX_IMAGE_EDGE = 1800
        private const val MAX_RAW_TEXT_CHARS = 16_384
        private const val MIN_EPOCH_MS = 946_656_000_000L
        const val MAX_BACKWARD_CLOCK_SKEW_MS = 60_000L

        /**
         * Absorbs up to 60s of backward NTP/NITZ wall-clock skew between live capture and queued
         * recognition while preserving `LocalOcrBillParser`'s `livePaymentAt <= capturedAt` invariant.
         */
        fun clampCapturedAtForSkew(receivedAt: Long, livePaymentAt: Long?): Long =
            if (livePaymentAt != null &&
                receivedAt <= Long.MAX_VALUE - MAX_BACKWARD_CLOCK_SKEW_MS &&
                livePaymentAt in MIN_EPOCH_MS..(receivedAt + MAX_BACKWARD_CLOCK_SKEW_MS)
            ) {
                maxOf(receivedAt, livePaymentAt)
            } else {
                receivedAt
            }

        private fun readImageBounds(bytes: ByteArray): Pair<Int, Int> {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            return bounds.outWidth to bounds.outHeight
        }
    }
}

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
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream

/** Single bundled offline recognizer facade for live capture, shake, QS tile, and image import. */
class OcrClient(
    private val backend: RecognitionBackend,
) {
    constructor(context: Context) : this(defaultBackend(LocalRecognitionClient(context.applicationContext)))

    suspend fun recognize(
        bitmap: Bitmap,
        onPrepared: (ByteArray) -> Unit = {},
        stillAllowed: () -> Boolean = { true },
        origin: String = "",
    ): RecognitionResult = recognizePrepared(
        image = prepareScreenshot(bitmap),
        onPrepared = onPrepared,
        stillAllowed = stillAllowed,
        origin = origin,
    )

    suspend fun recognizePrepared(
        image: ByteArray,
        onPrepared: (ByteArray) -> Unit = {},
        stillAllowed: () -> Boolean = { true },
        livePaymentAt: Long? = null,
        expenseOnly: Boolean = false,
        origin: String = "",
        automatic: Boolean = expenseOnly || livePaymentAt != null,
        taskId: Long? = null,
    ): RecognitionResult = backend.recognizeWithContext(
        image = image,
        onPrepared = onPrepared,
        stillAllowed = stillAllowed,
        livePaymentAt = livePaymentAt,
        expenseOnly = expenseOnly,
        origin = origin,
        automatic = automatic,
        taskId = taskId,
    )

    fun prepareScreenshot(bitmap: Bitmap): ByteArray {
        if (bitmap.isRecycled || bitmap.width < 1 || bitmap.height < 1) {
            throw RecognitionException("截图已失效，请重新截图")
        }
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > LocalRecognitionClient.MAX_IMAGE_EDGE) {
            val targetW = maxOf(1, bitmap.width * LocalRecognitionClient.MAX_IMAGE_EDGE / longest)
            val targetH = maxOf(1, bitmap.height * LocalRecognitionClient.MAX_IMAGE_EDGE / longest)
            bitmap.scale(targetW, targetH)
        } else {
            bitmap
        }
        return try {
            val bytes = ByteArrayOutputStream().use { stream ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) {
                    throw RecognitionException("截图处理失败，请重试")
                }
                stream.toByteArray()
            }
            if (bytes.size > LocalRecognitionClient.MAX_IMAGE_BYTES) {
                throw RecognitionException("图片过大，请裁剪后重试")
            }
            bytes
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    companion object {
        private const val JPEG_QUALITY = 88

        private fun defaultBackend(client: LocalRecognitionClient): RecognitionBackend =
            object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult = client.recognizePrepared(
                    submitted = image,
                    onPrepared = onPrepared,
                    stillAllowed = stillAllowed,
                    livePaymentAt = livePaymentAt,
                    expenseOnly = expenseOnly,
                    origin = origin,
                )

                override suspend fun recognizeWithContext(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                    automatic: Boolean,
                    taskId: Long?,
                ): RecognitionResult = client.recognizePrepared(
                    submitted = image,
                    onPrepared = onPrepared,
                    stillAllowed = stillAllowed,
                    livePaymentAt = livePaymentAt,
                    expenseOnly = expenseOnly,
                    origin = origin,
                    automatic = automatic,
                    cachedOcr = taskId?.let(LocalOcrResultCache::take),
                )
            }
    }
}

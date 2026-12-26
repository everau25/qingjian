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

import com.evenau25.qingjian.core.ParsedBill

/** Result of offline OCR and rule parsing for a single screenshot. */
data class RecognitionResult(
    val rawText: String,
    val bill: ParsedBill?,
    val skipReason: String? = null,
)

/** In-process seam for cancellation/queue tests; production always uses the bundled offline engine. */
fun interface RecognitionBackend {
    suspend fun recognize(
        image: ByteArray,
        onPrepared: (ByteArray) -> Unit,
        stillAllowed: () -> Boolean,
        livePaymentAt: Long?,
        expenseOnly: Boolean,
        origin: String,
    ): RecognitionResult

    suspend fun recognizeWithContext(
        image: ByteArray,
        onPrepared: (ByteArray) -> Unit,
        stillAllowed: () -> Boolean,
        livePaymentAt: Long?,
        expenseOnly: Boolean,
        origin: String,
        automatic: Boolean,
        taskId: Long?,
    ): RecognitionResult = recognize(image, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin)
}

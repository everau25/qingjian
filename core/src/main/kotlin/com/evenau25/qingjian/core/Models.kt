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

enum class Source { OCR, IMAGE, SMS, NOTIFICATION, MANUAL }

enum class Direction { EXPENSE, INCOME }

data class Capture(
    val source: Source,
    val origin: String,
    val text: String,
    val receivedAt: Long = System.currentTimeMillis(),
)

/** Completed refund evidence; net amountCents is always computed locally from these integer cents. */
data class RefundInfo(
    val provider: String,
    val originalAmountCents: Long,
    val refundedCents: Long,
    val mode: String = "cumulative",
    val refundId: String? = null,
)

data class ParsedBill(
    val amountCents: Long?,
    val direction: Direction?,
    val merchant: String,
    val category: String,
    val occurredAt: Long,
    val transactionId: String?,
    val reliable: Boolean,
    val reason: String,
    val timeExplicit: Boolean = false,
    val refund: RefundInfo? = null,
    val discountCents: Long = 0L,
)

data class ExistingBill(
    val id: Long,
    val source: Source,
    val origin: String,
    val text: String,
    val amountCents: Long?,
    val direction: Direction?,
    val merchant: String,
    val occurredAt: Long,
    val transactionId: String?,
    val timeExplicit: Boolean? = null,
)

sealed class Duplicate {
    data object None : Duplicate()
    data class Exact(val id: Long) : Duplicate()
    data class Possible(val id: Long) : Duplicate()
}

/** Coordinates refer to the exact bitmap passed to OCR. Reading order from OCR is not trusted. */
data class LocalOcrLine(
    val text: String,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
)

data class PaymentPage(
    val packageName: String,
    val windowId: Int,
    val activity: String,
    val texts: List<String>,
    val editable: Boolean = false,
)

data class PaymentMatch(
    val signature: String,
    val transactionId: String?,
    val packageName: String,
    val windowId: Int,
    val activity: String,
    val eventIdentity: String = signature,
    val direction: Direction = Direction.EXPENSE,
    val amountCents: Long? = null,
)

/** Zero-PII abstract rule/layout signals attached to non-sensitive diagnostics only. */
data class DiagnosticSignals(
    val statusKind: String = "none",
    val hasFlashCue: Boolean = false,
    val hasArrowLine: Boolean = false,
    val hasActualAmountLabel: Boolean = false,
    val actualAmountCount: Int = 0,
    val candidateAmountCount: Int = 0,
    val hasCompletionControl: Boolean = false,
    val hasOrderTime: Boolean = false,
    val hasTxId: Boolean = false,
    val hasBannerCrossCheck: Boolean = false,
    val topLineKind: String = "other",
)

/** Zero-PII detection result carrying only abstract rule codes (never raw text, amounts, or merchants). */
data class DetectionDiagnostic(
    val match: PaymentMatch?,
    val reason: String,
    val signals: DiagnosticSignals? = null,
)

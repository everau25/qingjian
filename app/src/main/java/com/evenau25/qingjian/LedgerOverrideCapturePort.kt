/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome

/**
 * Applies the configured auto-capture target ledger to ready candidates while keeping refund
 * candidates bound to their original expense's ledger.
 */
internal class LedgerOverrideCapturePort(
    private val delegate: CaptureLedgerPort,
    private val overrideLedgerId: suspend () -> Long?,
) : CaptureLedgerPort by delegate {
    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome = applyLedgerOverride(delegate.prepareCandidate(capture, bill, eventKey, requireReview))

    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
        expectedGeneration: Long,
    ): CapturePrepOutcome = applyLedgerOverride(
        delegate.prepareCandidate(capture, bill, eventKey, requireReview, expectedGeneration),
    )

    private suspend fun applyLedgerOverride(outcome: CapturePrepOutcome): CapturePrepOutcome {
        if (outcome !is CapturePrepOutcome.Ready) return outcome
        val candidate = outcome.candidate
        if (candidate.refundOfId != null || candidate.type == TransactionKind.REFUND) return outcome
        val targetId = overrideLedgerId() ?: return outcome
        return outcome.copy(candidate = candidate.copy(ledgerId = targetId))
    }
}

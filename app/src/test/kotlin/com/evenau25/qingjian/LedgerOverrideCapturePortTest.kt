/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for `REG-01` ([LedgerOverrideCapturePort]):
 * - Refund candidates (`refundOfId != null` or `type == TransactionKind.REFUND`) MUST preserve the
 *   original expense's `ledgerId` instead of being overwritten with the auto-capture target ledger.
 * - Normal non-refund candidates (`EXPENSE`, `INCOME`, `TRANSFER`) MUST apply the target ledger override.
 */
class LedgerOverrideCapturePortTest {

    private class StubDelegatePort(
        private val outcome: CapturePrepOutcome,
    ) : CaptureLedgerPort {
        override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
        override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null
        override suspend fun prepareCandidate(
            capture: Capture,
            bill: ParsedBill,
            eventKey: String?,
            requireReview: Boolean,
        ): CapturePrepOutcome = outcome

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult = CaptureIngestResult.Skipped("stub")

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
    }

    private fun sampleCapture(): Capture = Capture(
        source = Source.OCR,
        origin = "payment_auto:com.tencent.mm",
        text = "账单详情 ¥18.50",
        receivedAt = 1_760_000_000_000L,
    )

    private fun sampleBill(direction: Direction = Direction.EXPENSE): ParsedBill = ParsedBill(
        amountCents = 1850L,
        direction = direction,
        merchant = "青禾面馆",
        category = "餐饮美食",
        occurredAt = 1_760_000_000_000L,
        transactionId = null,
        reliable = true,
        reason = "ok",
        timeExplicit = true,
    )

    private fun sampleCandidate(
        ledgerId: Long = 10L,
        type: TransactionKind = TransactionKind.EXPENSE,
        refundOfId: Long? = null,
    ): PendingCaptureCandidate = PendingCaptureCandidate(
        eventKey = "ev-1",
        capture = sampleCapture(),
        bill = sampleBill(),
        ledgerId = ledgerId,
        type = type,
        amountCents = 1850L,
        categoryId = 1L,
        categoryName = "餐饮美食",
        accountId = 2L,
        accountName = "微信零钱",
        merchant = "青禾面馆",
        note = "",
        occurredAtMs = 1_760_000_000_000L,
        timeExplicit = true,
        reviewState = TransactionReviewState.POSTED,
        refundOfId = refundOfId,
    )

    @Test
    fun `REG-01 refund candidate preserves original ledgerId when auto-capture target ledger differs`(): Unit = runBlocking {
        val ledgerA = 10L
        val ledgerB = 20L
        val overrideCalls = AtomicInteger(0)

        val cases = listOf(
            sampleCandidate(ledgerId = ledgerA, type = TransactionKind.REFUND, refundOfId = 99L),
            sampleCandidate(ledgerId = ledgerA, type = TransactionKind.REFUND, refundOfId = null),
            sampleCandidate(ledgerId = ledgerA, type = TransactionKind.EXPENSE, refundOfId = 99L),
        )

        for (refundCandidate in cases) {
            val port = LedgerOverrideCapturePort(StubDelegatePort(CapturePrepOutcome.Ready(refundCandidate))) {
                overrideCalls.incrementAndGet()
                ledgerB
            }
            val result = port.prepareCandidate(sampleCapture(), sampleBill(), eventKey = "ev-ref", requireReview = false)
            val ready = result.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            ready.candidate.ledgerId shouldBe ledgerA
            ready.candidate.refundOfId shouldBe refundCandidate.refundOfId
            ready.candidate.type shouldBe refundCandidate.type
        }
        overrideCalls.get() shouldBe 0
    }

    @Test
    fun `REG-01 non-refund candidates still override ledgerId when target ledger is configured`(): Unit = runBlocking {
        val ledgerA = 10L
        val ledgerB = 20L

        for (kind in listOf(TransactionKind.EXPENSE, TransactionKind.INCOME, TransactionKind.TRANSFER)) {
            val candidate = sampleCandidate(ledgerId = ledgerA, type = kind, refundOfId = null)
            val port = LedgerOverrideCapturePort(StubDelegatePort(CapturePrepOutcome.Ready(candidate))) { ledgerB }
            val result = port.prepareCandidate(sampleCapture(), sampleBill(), eventKey = "ev-$kind", requireReview = false)
            val ready = result.shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            ready.candidate.ledgerId shouldBe ledgerB
        }
    }

    @Test
    fun `REG-01 null target ledger and non-ready outcomes pass through unchanged`(): Unit = runBlocking {
        val candidate = sampleCandidate(ledgerId = 10L, type = TransactionKind.EXPENSE, refundOfId = null)
        val nullTargetPort = LedgerOverrideCapturePort(StubDelegatePort(CapturePrepOutcome.Ready(candidate))) { null }
        val ready = nullTargetPort.prepareCandidate(sampleCapture(), sampleBill(), eventKey = "ev-null", requireReview = false)
            .shouldBeInstanceOf<CapturePrepOutcome.Ready>()
        ready.candidate.ledgerId shouldBe 10L

        val overrideCalls = AtomicInteger(0)
        val ignoredPort = LedgerOverrideCapturePort(StubDelegatePort(CapturePrepOutcome.Ignored)) {
            overrideCalls.incrementAndGet()
            20L
        }
        ignoredPort.prepareCandidate(sampleCapture(), sampleBill(), eventKey = "ev-ign", requireReview = false) shouldBe
            CapturePrepOutcome.Ignored
        overrideCalls.get() shouldBe 0
    }
}

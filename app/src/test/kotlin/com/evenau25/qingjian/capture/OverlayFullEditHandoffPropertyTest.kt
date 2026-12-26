/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.buildCaptureAddPrefill
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toTransactionSource
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.add.buildAddSheetTransactionDraft
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Property & regression tests for P0-3:
 * 1. Full-edit overlay handoff (`buildCaptureAddPrefill` -> `buildAddSheetTransactionDraft`) preserves
 *    full provenance (`source`, `origin`, `externalTxId`, `externalRefundId`, `timeExplicit`, `identities`)
 *    so subsequent bank/merchant arrivals still deduplicate cleanly.
 * 2. `CaptureProcessor` explicit `onHandoffToFullEdit` marks the task terminal (`DISMISSED`, `"已转入完整编辑"`)
 *    without calling `dismissCandidate`, without emitting `"已忽略，未记账"`, and without swallowing a
 *    concurrent second bill's terminal notice.
 */
class OverlayFullEditHandoffPropertyTest {

    private data class OverlayCall(
        val taskId: Long,
        val candidate: PendingCaptureCandidate,
        val onCommit: (CaptureUserOverrides?) -> Unit,
        val onDismiss: () -> Unit,
        val onHandoffToFullEdit: () -> Unit,
    )

    private data class TerminalRecord(
        val taskId: Long,
        val status: RecognitionTaskStatus,
        val message: String,
        val decisionJson: String?,
    )

    private class RecordingFeedback : CaptureFeedbackPort {
        val overlayCalls = CopyOnWriteArrayList<OverlayCall>()
        val terminalNotices = CopyOnWriteArrayList<String>()

        override fun showLoading(taskId: Long, message: String) = Unit

        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) {
            overlayCalls += OverlayCall(taskId, candidate, onCommit, onDismiss, onHandoffToFullEdit)
        }

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit

        override fun showTerminalNotice(message: String) {
            terminalNotices += message
        }

        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private class RecordingLedgerPort : CaptureLedgerPort {
        val dismissCalls = CopyOnWriteArrayList<Pair<String?, Long>>()
        val commitCount = AtomicInteger(0)

        override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
        override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null

        override suspend fun prepareCandidate(
            capture: Capture,
            bill: ParsedBill,
            eventKey: String?,
            requireReview: Boolean,
        ): CapturePrepOutcome = CapturePrepOutcome.Ready(
            PendingCaptureCandidate(
                eventKey = eventKey,
                capture = capture,
                bill = bill,
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = bill.amountCents ?: 2850L,
                categoryId = 1L,
                categoryName = "餐饮美食",
                accountId = 1L,
                accountName = "微信零钱",
                merchant = bill.merchant.ifBlank { "瑞幸咖啡" },
                note = "",
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = TransactionReviewState.POSTED,
                identities = listOf(TransactionIdentity("wechat", "wx-tx-${eventKey ?: "0"}")),
            ),
        )

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult {
            commitCount.incrementAndGet()
            return CaptureIngestResult.Saved(
                CapturedTxSummary(
                    transactionId = 100L,
                    uid = "tx-100",
                    type = candidate.type,
                    amountCents = candidate.amountCents,
                    merchant = candidate.merchant,
                    categoryName = candidate.categoryName,
                    accountName = candidate.accountName,
                    occurredAtMs = candidate.occurredAtMs,
                    reviewState = candidate.reviewState,
                    createdAtMs = candidate.occurredAtMs,
                    origin = candidate.capture.origin,
                ),
            )
        }

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) {
            dismissCalls += eventKey to receivedAtMs
        }

        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = true
    }

    private class RecordingTaskPort : RecognitionTaskPort {
        val terminalRecords = CopyOnWriteArrayList<TerminalRecord>()
        private val signals = HashMap<Long, CompletableDeferred<TerminalRecord>>()

        @Synchronized
        fun signalFor(taskId: Long): CompletableDeferred<TerminalRecord> =
            signals.getOrPut(taskId) { CompletableDeferred() }

        override suspend fun create(
            source: Source,
            origin: String,
            allowIncome: Boolean,
            paymentIdentity: String?,
            livePaymentAtMs: Long?,
        ): Long = 1L

        override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = true
        override suspend fun markRecognizing(taskId: Long) = Unit
        override suspend fun markPendingOverlay(taskId: Long, message: String) = Unit

        override suspend fun markTerminal(
            taskId: Long,
            status: RecognitionTaskStatus,
            message: String,
            transactionId: Long?,
            decisionJson: String?,
        ) {
            val rec = TerminalRecord(taskId, status, message, decisionJson)
            terminalRecords += rec
            synchronized(this) { signals[taskId]?.complete(rec) }
        }

        override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
        override suspend fun readImage(taskId: Long): ByteArray? = null
        override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
    }

    private fun stubOcrClient(): OcrClient = OcrClient(
        object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray,
                onPrepared: (ByteArray) -> Unit,
                stillAllowed: () -> Boolean,
                livePaymentAt: Long?,
                expenseOnly: Boolean,
                origin: String,
            ): RecognitionResult = RecognitionResult(
                rawText = "支付成功\n¥28.50\n瑞幸咖啡",
                bill = ParsedBill(
                    amountCents = 2850L,
                    direction = Direction.EXPENSE,
                    merchant = "瑞幸咖啡",
                    category = "餐饮美食",
                    occurredAt = 1_760_000_000_000L,
                    transactionId = "420000202612260001",
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                ),
            )
        },
    )

    @Test
    fun `P0-3 buildCaptureAddPrefill and buildAddSheetTransactionDraft preserve provenance across sources and kinds`() =
        runBugProperty(
            bugId = "P0-3",
            testName = "prefill_and_draft_preserve_capture_provenance",
        ) { config ->
            val sourceArb = Arb.element(Source.OCR, Source.NOTIFICATION, Source.IMAGE, Source.SMS)
            val originArb = Arb.element(
                "payment_auto:${PaymentApps.WECHAT}",
                "payment_auto:${PaymentApps.ALIPAY}",
                "${ParsedBankNotification.ORIGIN_PREFIX}cmb.pb",
                "gallery_image",
            )
            val kindArb = Arb.element(
                TransactionKind.EXPENSE,
                TransactionKind.INCOME,
                TransactionKind.REFUND,
            )

            checkAll(
                config,
                sourceArb,
                originArb,
                kindArb,
                Arb.boolean(),
                Arb.boolean(),
                Arb.long(100L..50_000L),
            ) { coreSource, origin, kind, candidateTimeExplicit, timeEditedByUser, amountCents ->
                val now = 1_760_000_000_000L
                val txId = "ext-tx-${coreSource.name}-$amountCents"
                val refundId = "ext-ref-$amountCents"
                val identities = listOf(
                    TransactionIdentity("wechat", txId),
                    TransactionIdentity("merchant", "m-$amountCents"),
                )
                val isRefund = kind == TransactionKind.REFUND
                val candidate = PendingCaptureCandidate(
                    eventKey = "ev-$amountCents",
                    capture = Capture(coreSource, origin, "raw", now),
                    bill = ParsedBill(
                        amountCents = amountCents,
                        direction = if (kind == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE,
                        merchant = "测试商户",
                        category = "餐饮美食",
                        occurredAt = now,
                        transactionId = txId,
                        reliable = true,
                        reason = "ok",
                        timeExplicit = candidateTimeExplicit,
                    ),
                    ledgerId = 2L,
                    type = kind,
                    amountCents = amountCents,
                    categoryId = 3L,
                    categoryName = "餐饮美食",
                    accountId = 4L,
                    accountName = "招商银行",
                    merchant = "测试商户",
                    note = "",
                    occurredAtMs = now,
                    timeExplicit = candidateTimeExplicit,
                    reviewState = TransactionReviewState.POSTED,
                    refundOfId = if (isRefund) 88L else null,
                    externalRefundId = refundId,
                    identities = identities,
                )

                val prefill = buildCaptureAddPrefill(candidate, overrides = null)
                prefill.source shouldBe coreSource.toTransactionSource()
                prefill.origin shouldBe origin
                prefill.externalTxId shouldBe txId
                prefill.timeExplicit shouldBe candidateTimeExplicit
                if (isRefund) {
                    prefill.externalRefundId shouldBe refundId
                    prefill.identities.shouldBeEmpty()
                } else {
                    prefill.externalRefundId.shouldBeNull()
                    prefill.identities shouldContainExactly identities
                }

                val refundOrig = if (isRefund) {
                    Transaction(
                        id = 88L,
                        uid = "orig-88",
                        ledgerId = 2L,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountCents + 100L,
                        categoryId = 3L,
                        accountId = 4L,
                        merchant = "测试商户",
                        occurredAtMs = now - 60_000L,
                    )
                } else {
                    null
                }
                val draft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = 2L,
                    kind = kind,
                    amountCents = amountCents,
                    categoryId = 3L,
                    accountId = 4L,
                    toAccountId = null,
                    refundOfId = if (isRefund) 88L else null,
                    merchantInput = "测试商户",
                    noteInput = "完整编辑补充",
                    occurredAtMs = if (timeEditedByUser) now + 60_000L else now,
                    timeWasEditedByUser = timeEditedByUser,
                    prefill = prefill,
                    refundOrig = refundOrig,
                )

                draft.source shouldBe coreSource.toTransactionSource()
                draft.origin shouldBe origin
                draft.externalTxId shouldBe txId
                draft.timeExplicit shouldBe (if (timeEditedByUser) true else candidateTimeExplicit)
                if (isRefund) {
                    draft.externalRefundId shouldBe refundId
                    draft.identities.shouldBeEmpty()
                } else {
                    draft.externalRefundId.shouldBeNull()
                    draft.identities shouldContainExactly identities
                }

                // Switching from REFUND to EXPENSE in full edit strips externalRefundId.
                if (isRefund) {
                    val switchedDraft = buildAddSheetTransactionDraft(
                        editingTx = null,
                        ledgerId = 2L,
                        kind = TransactionKind.EXPENSE,
                        amountCents = amountCents,
                        categoryId = 3L,
                        accountId = 4L,
                        toAccountId = null,
                        refundOfId = null,
                        merchantInput = "测试商户",
                        noteInput = "",
                        occurredAtMs = now,
                        timeWasEditedByUser = false,
                        prefill = prefill,
                    )
                    switchedDraft.source shouldBe coreSource.toTransactionSource()
                    switchedDraft.origin shouldBe origin
                    switchedDraft.externalTxId shouldBe txId
                    switchedDraft.externalRefundId.shouldBeNull()
                    switchedDraft.identities.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `P0-3 full-edit handoff marks task terminal without dismissCandidate, without ignored notice, and never swallows concurrent bill notice`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val feedback = RecordingFeedback()
            val ledger = RecordingLedgerPort()
            val tasks = RecordingTaskPort()
            val settledSignal = AtomicReference<CompletableDeferred<Unit>?>(null)
            val settings = CaptureSettingsSnapshot(
                autoBookkeepingEnabled = true,
                overlayEnabled = true,
                overlayCountdownSec = 0,
            )
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { settings },
                runtimeScope = scope,
                onStateChanged = { settledSignal.get()?.complete(Unit) },
                nowMs = { 1_760_000_000_000L },
            )

            try {
                // Bill 1 (OCR overlay) enters PendingOverlay.
                val task1 = QueuedTaskDescriptor(
                    taskId = 21L,
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.WECHAT}",
                    allowIncome = false,
                    paymentIdentity = "ocr-handoff-21",
                    livePaymentAtMs = 1_760_000_000_000L,
                    createdAtMs = 1_760_000_000_000L,
                )
                processor.processPrepared(byteArrayOf(1, 2, 3), task1, allowed = { true })
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()

                // Bill 2 (concurrent bank notification overlay) also enters PendingOverlay.
                val bankNotification = ParsedBankNotification(
                    packageName = "cmb.pb",
                    bankId = "cmb",
                    bankName = "招商银行",
                    channelKey = "bank:cmb",
                    cardTail = "8899",
                    cardKind = BankCardKind.DEBIT,
                    direction = Direction.EXPENSE,
                    amountCents = 4500L,
                    merchant = "盒马鲜生",
                    occurredAtMs = 1_760_000_001_000L,
                    timeExplicit = true,
                    eventIdentity = "bank-concurrent-22",
                    rawTitle = "招商银行动账通知",
                    rawBody = "尾号8899借记卡支出45.00元",
                )
                processor.processBankNotification(bankNotification)
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()

                feedback.overlayCalls.size shouldBe 2
                val call1 = feedback.overlayCalls[0]
                val call2 = feedback.overlayCalls[1]

                // User taps "完整编辑" on Bill 1.
                val handoffDone = CompletableDeferred<Unit>()
                settledSignal.set(handoffDone)
                val task1Terminal = tasks.signalFor(21L)
                call1.onHandoffToFullEdit()

                withTimeout(3_000L) {
                    val rec = task1Terminal.await()
                    handoffDone.await()
                    rec.status shouldBe RecognitionTaskStatus.DISMISSED
                    rec.message shouldBe "已转入完整编辑"
                }

                // Must NOT call dismissCandidate (no capture_events poisoning) and must NOT emit "已忽略，未记账".
                ledger.dismissCalls.shouldBeEmpty()
                ledger.commitCount.get() shouldBe 0
                feedback.terminalNotices.shouldBeEmpty()

                // Duplicate/late dismiss or commit after handoff is blocked by settled CAS guard.
                call1.onDismiss()
                call1.onCommit(null)
                ledger.dismissCalls.shouldBeEmpty()
                ledger.commitCount.get() shouldBe 0
                feedback.terminalNotices.shouldBeEmpty()

                // Concurrent Bill 2 is dismissed by user -> its notice MUST still arrive unswallowed!
                val bill2Done = CompletableDeferred<Unit>()
                settledSignal.set(bill2Done)
                call2.onDismiss()
                withTimeout(3_000L) { bill2Done.await() }

                ledger.dismissCalls.map { it.first } shouldContainExactly listOf("bank-concurrent-22")
                feedback.terminalNotices shouldContainExactly listOf("已忽略，未记账")
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `P0-3 OverlayFeedbackController removes racy suppressNextNotice global flag`() {
        val projectRoot = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main/java/com/evenau25/qingjian/ui/overlay/OverlayFeedbackController.kt").isFile }
            ?: error("Could not locate project root from ${System.getProperty("user.dir")}")
        val controllerSrc = File(
            projectRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/overlay/OverlayFeedbackController.kt",
        ).readText()
        controllerSrc shouldNotContain "suppressNextNotice"
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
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
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Property-based tests for [CaptureProcessor] overlay dispatch policy covering `BUG-013`:
 * - Manual mode (`overlayEnabled = true && overlayCountdownSec = 0`) MUST route to
 *   [CaptureFeedbackPort.showPendingOverlay] with `countdownSec == 0` instead of committing directly.
 * - Both OCR (`processPrepared`) and bank notification (`processBankNotification`) paths honor this.
 * - Only explicit user confirmation commits in manual mode; dismiss leaves DB untouched.
 */
class CaptureProcessorOverlayModePropertyTest {

    private class RecordingOverlayFeedback : CaptureFeedbackPort {
        data class OverlayCall(
            val taskId: Long,
            val candidate: PendingCaptureCandidate,
            val countdownSec: Int,
            val onCommit: (CaptureUserOverrides?) -> Unit,
            val onDismiss: () -> Unit,
            val onHandoffToFullEdit: () -> Unit,
        )

        val overlayCalls = CopyOnWriteArrayList<OverlayCall>()
        val savedFeedbacks = CopyOnWriteArrayList<CaptureIngestResult.Saved>()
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
            overlayCalls += OverlayCall(taskId, candidate, countdownSec, onCommit, onDismiss, onHandoffToFullEdit)
        }

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) {
            savedFeedbacks += saved
        }

        override fun showTerminalNotice(message: String) {
            terminalNotices += message
        }

        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private class RecordingLedgerPort : CaptureLedgerPort {
        val commitCount = AtomicInteger(0)
        val dismissCount = AtomicInteger(0)
        @Volatile
        var lastOverrides: CaptureUserOverrides? = null

        override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
        override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null

        override suspend fun prepareCandidate(
            capture: Capture,
            bill: ParsedBill,
            eventKey: String?,
            requireReview: Boolean,
        ): CapturePrepOutcome {
            val candidate = PendingCaptureCandidate(
                eventKey = eventKey,
                capture = capture,
                bill = bill,
                ledgerId = 1L,
                type = TransactionKind.EXPENSE,
                amountCents = bill.amountCents ?: 1880L,
                categoryId = 1L,
                categoryName = "餐饮美食",
                accountId = 1L,
                accountName = "微信零钱",
                merchant = bill.merchant.ifBlank { "测试商户" },
                note = "",
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = if (requireReview) TransactionReviewState.REVIEW else TransactionReviewState.POSTED,
            )
            return CapturePrepOutcome.Ready(candidate)
        }

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult {
            commitCount.incrementAndGet()
            lastOverrides = overrides
            return CaptureIngestResult.Saved(
                CapturedTxSummary(
                    transactionId = 42L,
                    uid = "tx-42",
                    type = overrides?.type ?: candidate.type,
                    amountCents = overrides?.amountCents ?: candidate.amountCents,
                    merchant = overrides?.merchant ?: candidate.merchant,
                    categoryName = candidate.categoryName,
                    accountName = candidate.accountName,
                    occurredAtMs = candidate.occurredAtMs,
                    reviewState = if (overrides?.confirmPosted == true) TransactionReviewState.POSTED else candidate.reviewState,
                    createdAtMs = candidate.occurredAtMs,
                ),
            )
        }

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) {
            dismissCount.incrementAndGet()
        }

        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = true
    }

    private class RecordingTaskPort(
        private val throwOnCreate: Boolean = false,
    ) : RecognitionTaskPort {
        data class CreatedRecord(
            val taskId: Long,
            val source: Source,
            val origin: String,
            val allowIncome: Boolean,
            val paymentIdentity: String?,
        )

        data class TerminalRecord(
            val taskId: Long,
            val status: RecognitionTaskStatus,
            val message: String,
            val transactionId: Long?,
        )

        private val nextTaskId = AtomicInteger(100)
        val createdRecords = CopyOnWriteArrayList<CreatedRecord>()
        val pendingOverlayTaskIds = CopyOnWriteArrayList<Long>()
        val terminalStatuses = CopyOnWriteArrayList<Pair<Long, RecognitionTaskStatus>>()
        val terminalRecords = CopyOnWriteArrayList<TerminalRecord>()
        val terminalSignal = CompletableDeferred<Pair<Long, RecognitionTaskStatus>>()

        override suspend fun create(
            source: Source,
            origin: String,
            allowIncome: Boolean,
            paymentIdentity: String?,
            livePaymentAtMs: Long?,
        ): Long {
            if (throwOnCreate) error("simulated task log write failure")
            val id = nextTaskId.getAndIncrement().toLong()
            createdRecords += CreatedRecord(id, source, origin, allowIncome, paymentIdentity)
            return id
        }

        override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = true
        override suspend fun markRecognizing(taskId: Long) = Unit
        override suspend fun markPendingOverlay(taskId: Long, message: String) {
            pendingOverlayTaskIds += taskId
        }

        override suspend fun markTerminal(
            taskId: Long,
            status: RecognitionTaskStatus,
            message: String,
            transactionId: Long?,
            decisionJson: String?,
        ) {
            val entry = taskId to status
            terminalStatuses += entry
            terminalRecords += TerminalRecord(taskId, status, message, transactionId)
            terminalSignal.complete(entry)
        }

        override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
        override suspend fun readImage(taskId: Long): ByteArray? = null
        override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
    }

    private fun stubOcrClient(): OcrClient {
        val backend = object : RecognitionBackend {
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
                    transactionId = null,
                    reliable = true,
                    reason = "ok",
                    timeExplicit = true,
                ),
            )
        }
        return OcrClient(backend)
    }

    private fun sampleBankNotification(idSuffix: Int): ParsedBankNotification = ParsedBankNotification(
        packageName = "cmb.pb",
        bankId = "cmb",
        bankName = "招商银行",
        channelKey = "bank:cmb",
        cardTail = "1234",
        cardKind = BankCardKind.DEBIT,
        direction = Direction.EXPENSE,
        amountCents = 2850L,
        merchant = "瑞幸咖啡",
        occurredAtMs = 1_760_000_000_000L,
        timeExplicit = true,
        eventIdentity = "bank-ev-$idSuffix",
        rawTitle = "招商银行动账通知",
        rawBody = "尾号1234借记卡支出28.50元",
    )

    @Test
    fun `BUG-013 overlayEnabled with zero countdown routes both OCR and bank notifications to manual pending overlay`() = runBugProperty(
        bugId = "BUG-013",
        testName = "manual_overlay_mode_routes_to_pending_overlay",
    ) { config ->
        val countdownArb = Arb.int(-2..10).withEdgecases(0, 3, 5, 8, -1)
        val seq = AtomicInteger(0)

        checkAll(config, Arb.boolean(), countdownArb, Arb.boolean()) { overlayEnabled, rawCountdown, useBankPath ->
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val feedback = RecordingOverlayFeedback()
            val ledger = RecordingLedgerPort()
            val tasks = RecordingTaskPort()
            val settings = CaptureSettingsSnapshot(
                autoBookkeepingEnabled = true,
                overlayEnabled = overlayEnabled,
                overlayCountdownSec = rawCountdown,
            )
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { settings },
                runtimeScope = scope,
                nowMs = { 1_760_000_000_000L },
            )
            val id = seq.incrementAndGet()
            try {
                val outcome = if (useBankPath) {
                    processor.processBankNotification(sampleBankNotification(id))
                } else {
                    val descriptor = QueuedTaskDescriptor(
                        taskId = id.toLong(),
                        source = Source.OCR,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                        allowIncome = false,
                        paymentIdentity = "ocr-ev-$id",
                        livePaymentAtMs = 1_760_000_000_000L,
                        createdAtMs = 1_760_000_000_000L,
                    )
                    processor.processPrepared(byteArrayOf(1, 2, 3), descriptor, allowed = { true })
                }

                if (overlayEnabled) {
                    outcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                    feedback.overlayCalls.size shouldBe 1
                    feedback.overlayCalls.single().countdownSec shouldBe rawCountdown.coerceAtLeast(0)
                    // Must NEVER commit directly when overlayEnabled == true (even when countdown == 0)!
                    ledger.commitCount.get() shouldBe 0
                    if (!useBankPath) {
                        tasks.pendingOverlayTaskIds shouldBe listOf(id.toLong())
                    }
                } else {
                    outcome.shouldBeInstanceOf<CaptureProcessOutcome.Finalized>()
                    feedback.overlayCalls.isEmpty().shouldBeTrue()
                    ledger.commitCount.get() shouldBe 1
                }
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }
    }

    @Test
    fun `BUG-013 manual mode zero countdown commits only on explicit confirm and leaves DB clean on dismiss`() = runBugProperty(
        bugId = "BUG-013",
        testName = "manual_mode_explicit_confirm_vs_dismiss",
        iterations = 2,
    ) { _ ->
        // Verify AppPreferences preserves manual 0-second countdown without coercing to 5.
        AppPreferences.normalizeCountdownSec(0) shouldBe 0

        for (confirm in listOf(false, true)) {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val feedback = RecordingOverlayFeedback()
            val ledger = RecordingLedgerPort()
            val tasks = RecordingTaskPort()
            val settings = CaptureSettingsSnapshot(
                autoBookkeepingEnabled = true,
                overlayEnabled = true,
                overlayCountdownSec = 0,
            )
            val stateChangedAfterSettlement = AtomicReference<CompletableDeferred<Unit>?>(null)
            val processor = CaptureProcessor(
                ledger = ledger,
                tasks = tasks,
                feedback = feedback,
                client = stubOcrClient(),
                settingsProvider = { settings },
                runtimeScope = scope,
                onStateChanged = { stateChangedAfterSettlement.get()?.complete(Unit) },
                nowMs = { 1_760_000_000_000L },
            )
            try {
                val descriptor = QueuedTaskDescriptor(
                    taskId = 7L,
                    source = Source.OCR,
                    origin = "payment_auto:${PaymentApps.ALIPAY}",
                    allowIncome = false,
                    paymentIdentity = "manual-$confirm",
                    livePaymentAtMs = 1_760_000_000_000L,
                    createdAtMs = 1_760_000_000_000L,
                )
                val outcome = processor.processPrepared(byteArrayOf(7, 8, 9), descriptor, allowed = { true })
                outcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                val call = feedback.overlayCalls.single()
                call.countdownSec shouldBe 0
                ledger.commitCount.get() shouldBe 0

                val settlementStateChanged = CompletableDeferred<Unit>()
                stateChangedAfterSettlement.set(settlementStateChanged)

                if (confirm) {
                    call.onCommit(CaptureUserOverrides(confirmPosted = true))
                    withTimeout(3_000L) {
                        tasks.terminalSignal.await()
                        settlementStateChanged.await()
                    }
                    ledger.commitCount.get() shouldBe 1
                    ledger.dismissCount.get() shouldBe 0
                    ledger.lastOverrides shouldBe CaptureUserOverrides(confirmPosted = true)
                    tasks.terminalStatuses.any { it.second == RecognitionTaskStatus.SUCCEEDED }.shouldBeTrue()
                    feedback.savedFeedbacks.size shouldBe 1
                    // Subsequent duplicate callback must be ignored by AtomicBoolean guard.
                    call.onDismiss()
                    ledger.dismissCount.get() shouldBe 0
                } else {
                    call.onDismiss()
                    withTimeout(3_000L) {
                        tasks.terminalSignal.await()
                        settlementStateChanged.await()
                    }
                    ledger.commitCount.get() shouldBe 0
                    ledger.dismissCount.get() shouldBe 1
                    // Subsequent duplicate commit must be ignored.
                    call.onCommit(CaptureUserOverrides(confirmPosted = true))
                    ledger.commitCount.get() shouldBe 0
                    tasks.terminalStatuses.any { it.second == RecognitionTaskStatus.DISMISSED }.shouldBeTrue()
                    feedback.terminalNotices.isEmpty().shouldBeFalse()
                }
                feedback.overlayCalls.isEmpty().shouldBeFalse()
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }
    }

    @Test
    fun `BUG-NFC-DISCOUNT-01 duplicateTaskMessage surfaces explicit discount correction notice without faking fresh save`() {
        val msg = CaptureProcessor.duplicateTaskMessage(correctedAmountCents = 1394L)
        msg shouldBe "已按实付修正为 ¥13.94"
        msg.startsWith("已记账").shouldBeFalse()
        (msg.length <= 20).shouldBeTrue()

        val discOnly = CaptureProcessor.duplicateTaskMessage(enrichedDiscountCents = 106L)
        discOnly shouldBe "已补全优惠 ¥1.06"
        discOnly.startsWith("已记账").shouldBeFalse()
        (discOnly.length <= 20).shouldBeTrue()

        val both = CaptureProcessor.duplicateTaskMessage(enrichedMerchant = "瑞幸咖啡", enrichedDiscountCents = 106L)
        both shouldBe "已补全商户与优惠"
        both.startsWith("已记账").shouldBeFalse()
        (both.length <= 20).shouldBeTrue()
    }

    @Test
    fun `U-3 processBankNotification pops floating overlay for matched refund and stays completely silent on dual-path dedup`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val feedback = RecordingOverlayFeedback()
        val tasks = RecordingTaskPort()
        val settings = CaptureSettingsSnapshot(
            autoBookkeepingEnabled = true,
            bankNotifyEnabled = true,
            overlayEnabled = true,
            overlayCountdownSec = 5,
        )
        var callIndex = 0
        val dualPathLedger = object : CaptureLedgerPort {
            override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
            override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
            override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null
            override suspend fun prepareCandidate(
                capture: Capture,
                bill: ParsedBill,
                eventKey: String?,
                requireReview: Boolean,
            ): CapturePrepOutcome {
                callIndex += 1
                val amt = bill.amountCents ?: 1967L
                val existingSummary = CapturedTxSummary(
                    transactionId = 88L,
                    uid = "refund-88",
                    type = TransactionKind.REFUND,
                    amountCents = amt,
                    merchant = "示例药品名称",
                    categoryName = "日用购物",
                    accountName = "农业银行信用卡 8888",
                    occurredAtMs = bill.occurredAt,
                    reviewState = TransactionReviewState.POSTED,
                    createdAtMs = bill.occurredAt,
                    origin = "bank_notify:${PaymentApps.JD}",
                )
                return if (callIndex == 1) {
                    CapturePrepOutcome.Ready(
                        PendingCaptureCandidate(
                            eventKey = eventKey,
                            capture = capture,
                            bill = bill,
                            ledgerId = 1L,
                            type = TransactionKind.REFUND,
                            amountCents = amt,
                            categoryId = 2L,
                            categoryName = "日用购物",
                            accountId = 3L,
                            accountName = "农业银行信用卡 8888",
                            merchant = "示例药品名称",
                            note = "自动关联退款",
                            occurredAtMs = bill.occurredAt,
                            timeExplicit = false,
                            reviewState = TransactionReviewState.REVIEW,
                            refundOfId = 10L,
                            externalRefundId = bill.refund?.refundId,
                        ),
                    )
                } else {
                    CapturePrepOutcome.DuplicateSkipped(existing = existingSummary, silentMerge = true)
                }
            }

            override suspend fun commitCandidate(
                candidate: PendingCaptureCandidate,
                overrides: CaptureUserOverrides?,
            ): CaptureIngestResult = CaptureIngestResult.Skipped("unused")

            override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
            override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
        }

        val processor = CaptureProcessor(
            ledger = dualPathLedger,
            tasks = tasks,
            feedback = feedback,
            client = stubOcrClient(),
            settingsProvider = { settings },
            runtimeScope = scope,
            nowMs = { 1_760_000_000_000L },
        )
        try {
            val jdRefund = ParsedBankNotification(
                packageName = PaymentApps.JD,
                bankId = "notify_jd",
                bankName = "京东",
                channelKey = "jd",
                cardTail = "8888",
                cardKind = BankCardKind.CREDIT,
                direction = Direction.EXPENSE,
                amountCents = 1967L,
                merchant = "示例药品名称",
                occurredAtMs = 1_760_000_000_000L,
                timeExplicit = false,
                eventIdentity = "jd-ref-1",
                rawTitle = "退款成功提醒",
                rawBody = "您的订单【退款-示例药品名称...】已退款19.67元至农业银行信用卡*8888",
                isRefund = true,
            )
            val abcRefund = ParsedBankNotification(
                packageName = "com.android.bankabc",
                bankId = "bank_abc",
                bankName = "中国农业银行",
                channelKey = "abc",
                cardTail = "8888",
                cardKind = BankCardKind.CREDIT,
                direction = Direction.EXPENSE,
                amountCents = 1967L,
                merchant = "农业银行信用卡退款",
                occurredAtMs = 1_760_000_120_000L,
                timeExplicit = false,
                eventIdentity = "abc-ref-2",
                rawTitle = "中国农业银行",
                rawBody = "您尾号为8888的农行信用卡消费退款19.67元",
                isRefund = true,
            )

            // 1. First refund notification matching original expense -> pops floating confirmation overlay!
            val firstOutcome = kotlinx.coroutines.runBlocking { processor.processBankNotification(jdRefund) }
            firstOutcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
            feedback.overlayCalls.size shouldBe 1
            feedback.overlayCalls.single().candidate.type shouldBe TransactionKind.REFUND
            feedback.overlayCalls.single().candidate.refundOfId shouldBe 10L
            feedback.terminalNotices.isEmpty().shouldBeTrue()

            // 2. Second dual-path bank refund -> silent dedup: ZERO extra overlay, ZERO terminal notice!
            val secondOutcome = kotlinx.coroutines.runBlocking { processor.processBankNotification(abcRefund) }
            val dupResult = secondOutcome.shouldBeInstanceOf<CaptureProcessOutcome.Finalized>().result
                .shouldBeInstanceOf<CaptureIngestResult.DuplicateSkipped>()
            dupResult.silentMerge.shouldBeTrue()
            feedback.overlayCalls.size shouldBe 1
            feedback.terminalNotices.isEmpty().shouldBeTrue()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `P2-7 processBankNotification records terminal Source NOTIFICATION tasks on save and merge without breaking on dismiss or log error`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // 1. Direct commit (overlay disabled) -> records Source.NOTIFICATION SUCCEEDED task.
            val directTasks = RecordingTaskPort()
            val directProcessor = CaptureProcessor(
                ledger = RecordingLedgerPort(),
                tasks = directTasks,
                feedback = RecordingOverlayFeedback(),
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = false, bankNotifyEnabled = true, overlayEnabled = false) },
                runtimeScope = scope,
                nowMs = { 1_760_000_000_000L },
            )
            kotlinx.coroutines.runBlocking { directProcessor.processBankNotification(sampleBankNotification(1)) }
                .shouldBeInstanceOf<CaptureProcessOutcome.Finalized>()
            directTasks.createdRecords.size shouldBe 1
            directTasks.createdRecords.single().source shouldBe Source.NOTIFICATION
            directTasks.createdRecords.single().origin shouldBe "bank_notify:cmb.pb"
            directTasks.terminalRecords.size shouldBe 1
            directTasks.terminalRecords.single().status shouldBe RecognitionTaskStatus.SUCCEEDED
            directTasks.terminalRecords.single().transactionId shouldBe 42L

            // 2. Overlay enabled: confirm records terminal task; dismiss does NOT create a task row.
            val overlayFeedback = RecordingOverlayFeedback()
            val overlayTasks = RecordingTaskPort()
            val stateDone = AtomicReference<CompletableDeferred<Unit>?>(null)
            val overlayProcessor = CaptureProcessor(
                ledger = RecordingLedgerPort(),
                tasks = overlayTasks,
                feedback = overlayFeedback,
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = false, bankNotifyEnabled = true, overlayEnabled = true, overlayCountdownSec = 0) },
                runtimeScope = scope,
                onStateChanged = { stateDone.get()?.complete(Unit) },
                nowMs = { 1_760_000_000_000L },
            )
            kotlinx.coroutines.runBlocking {
                overlayProcessor.processBankNotification(sampleBankNotification(2))
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                overlayTasks.createdRecords.isEmpty().shouldBeTrue()
                val dismissWait = CompletableDeferred<Unit>()
                stateDone.set(dismissWait)
                overlayFeedback.overlayCalls.last().onDismiss()
                withTimeout(3_000L) { dismissWait.await() }
                overlayTasks.createdRecords.isEmpty().shouldBeTrue()

                overlayProcessor.processBankNotification(sampleBankNotification(3).copy(amountCents = 5100L))
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                val commitWait = CompletableDeferred<Unit>()
                stateDone.set(commitWait)
                overlayFeedback.overlayCalls.last().onCommit(null)
                withTimeout(3_000L) { commitWait.await() }
            }
            overlayTasks.createdRecords.size shouldBe 1
            overlayTasks.createdRecords.single().source shouldBe Source.NOTIFICATION
            overlayTasks.terminalRecords.size shouldBe 1
            overlayTasks.terminalRecords.single().status shouldBe RecognitionTaskStatus.SUCCEEDED

            // 3. Immediate cross-source DuplicateSkipped merge records DUPLICATE Source.NOTIFICATION task.
            val mergeTasks = RecordingTaskPort()
            val mergeLedger = object : CaptureLedgerPort {
                override suspend fun hasCaptureEvent(eventKey: String): Boolean = false
                override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
                override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null
                override suspend fun prepareCandidate(
                    capture: Capture,
                    bill: ParsedBill,
                    eventKey: String?,
                    requireReview: Boolean,
                ): CapturePrepOutcome = CapturePrepOutcome.DuplicateSkipped(
                    existing = CapturedTxSummary(
                        transactionId = 77L,
                        uid = "tx-77",
                        type = TransactionKind.EXPENSE,
                        amountCents = bill.amountCents ?: 2850L,
                        merchant = "瑞幸咖啡",
                        categoryName = "餐饮美食",
                        accountName = "招商银行 1234",
                        occurredAtMs = bill.occurredAt,
                        reviewState = TransactionReviewState.POSTED,
                        createdAtMs = bill.occurredAt,
                        origin = "payment_auto:${PaymentApps.WECHAT}",
                    ),
                    silentMerge = true,
                    upgradedAccountName = "招商银行 1234",
                )
                override suspend fun commitCandidate(candidate: PendingCaptureCandidate, overrides: CaptureUserOverrides?) =
                    CaptureIngestResult.Skipped("unused")
                override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
                override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
            }
            val mergeProcessor = CaptureProcessor(
                ledger = mergeLedger,
                tasks = mergeTasks,
                feedback = RecordingOverlayFeedback(),
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = true, bankNotifyEnabled = true, overlayEnabled = true) },
                runtimeScope = scope,
                nowMs = { 1_760_000_000_000L },
            )
            kotlinx.coroutines.runBlocking { mergeProcessor.processBankNotification(sampleBankNotification(4)) }
                .shouldBeInstanceOf<CaptureProcessOutcome.Finalized>()
            mergeTasks.createdRecords.size shouldBe 1
            mergeTasks.createdRecords.single().source shouldBe Source.NOTIFICATION
            mergeTasks.createdRecords.single().origin shouldBe "bank_notify:cmb.pb"
            mergeTasks.terminalRecords.size shouldBe 1
            mergeTasks.terminalRecords.single().status shouldBe RecognitionTaskStatus.DUPLICATE
            mergeTasks.terminalRecords.single().transactionId shouldBe 77L

            // 3b. Deferred follow-up notification replay merging into a committed bill also records DUPLICATE task.
            val deferredTasks = RecordingTaskPort()
            val coordinator = PendingOverlayDedupCoordinator()
            val deferredNotif = sampleBankNotification(6)
            val deferredCapture = deferredNotif.toCapture(1_760_000_001_000L)
            val deferredBill = deferredNotif.toParsedBill()
            kotlinx.coroutines.runBlocking {
                coordinator.replayFollowUp(
                    fu = DeferredOverlayFollowUp(
                        taskId = null,
                        capture = deferredCapture,
                        bill = deferredBill,
                        eventKey = deferredNotif.eventIdentity,
                        requireReview = false,
                        decisionMeta = "{}",
                    ),
                    ledger = mergeLedger,
                    tasks = deferredTasks,
                    feedback = RecordingOverlayFeedback(),
                    nowMs = 1_760_000_002_000L,
                    zone = java.time.ZoneId.of("Asia/Shanghai"),
                    parentSaved = true,
                    onReadyFallback = { CaptureProcessOutcome.Ignored },
                )
            }.shouldBeInstanceOf<CaptureProcessOutcome.Finalized>()
            deferredTasks.createdRecords.size shouldBe 1
            deferredTasks.createdRecords.single().source shouldBe Source.NOTIFICATION
            deferredTasks.createdRecords.single().origin shouldBe "bank_notify:cmb.pb"
            deferredTasks.terminalRecords.size shouldBe 1
            deferredTasks.terminalRecords.single().status shouldBe RecognitionTaskStatus.DUPLICATE
            deferredTasks.terminalRecords.single().transactionId shouldBe 77L

            // 4. Secondary task-port failure during notification logging MUST NOT fail the committed bill.
            val failingTaskPort = RecordingTaskPort(throwOnCreate = true)
            val resilientFeedback = RecordingOverlayFeedback()
            val resilientProcessor = CaptureProcessor(
                ledger = RecordingLedgerPort(),
                tasks = failingTaskPort,
                feedback = resilientFeedback,
                client = stubOcrClient(),
                settingsProvider = { CaptureSettingsSnapshot(autoBookkeepingEnabled = false, bankNotifyEnabled = true, overlayEnabled = false) },
                runtimeScope = scope,
                nowMs = { 1_760_000_000_000L },
            )
            val savedOutcome = kotlinx.coroutines.runBlocking {
                resilientProcessor.processBankNotification(sampleBankNotification(5))
            }
            savedOutcome.shouldBeInstanceOf<CaptureProcessOutcome.Finalized>()
                .result.shouldBeInstanceOf<CaptureIngestResult.Saved>()
            resilientFeedback.savedFeedbacks.size shouldBe 1
        } finally {
            scope.cancel()
        }
    }
}

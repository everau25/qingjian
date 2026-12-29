/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.BankCrossSourceDecision
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ConfirmedExternalPayment
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.CrossAppDedupDecision
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.IncomingPostCashierDetection
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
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
import com.evenau25.qingjian.root.RootHealthWatchdog
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Regression & property-based tests for `P0-5`:
 * Phase-1 deferred-commit pending overlay candidates (and recently dismissed overlay candidates)
 * must coordinate cleanly with concurrent bank notifications, cross-app post-cashier OCR, and
 * dual-path refund notifications without interrupting countdowns, popping duplicate cards,
 * losing bank-card/discount upgrades, or re-prompting after explicit user dismissal.
 */
class PendingOverlayDedupPropertyTest {

    private data class SavedRow(
        val id: Long,
        var type: TransactionKind,
        var amountCents: Long,
        var discountCents: Long,
        var merchant: String,
        var categoryId: Long?,
        var categoryName: String,
        var accountId: Long?,
        var accountName: String,
        val origin: String,
        val occurredAtMs: Long,
        val createdAtMs: Long,
        var reviewState: TransactionReviewState,
        val refundOfId: Long? = null,
        val cardTail: String? = null,
        val bankId: String? = null,
    ) {
        fun toSummary(): CapturedTxSummary = CapturedTxSummary(
            transactionId = id,
            uid = "tx-$id",
            type = type,
            amountCents = amountCents,
            merchant = merchant,
            categoryName = categoryName,
            accountName = accountName,
            occurredAtMs = occurredAtMs,
            reviewState = reviewState,
            createdAtMs = createdAtMs,
            origin = origin,
            discountCents = discountCents,
        )
    }

    /**
     * Stateful in-memory [CaptureLedgerPort] replicating Phase-1 read-only DB dedup (via the real
     * `:core` [CrossAppDedupCoordinator]) + Phase-2 atomic commit so tests expose genuine Phase-1
     * visibility gaps while cards are pending in the floating overlay.
     */
    private class StatefulSsotLedgerPort : CaptureLedgerPort {
        private val lock = Any()
        private var nextId = 1L
        val savedRows = CopyOnWriteArrayList<SavedRow>()
        val rememberedEvents = CopyOnWriteArrayList<String>()
        val dismissedEvents = CopyOnWriteArrayList<String>()

        override suspend fun hasCaptureEvent(eventKey: String): Boolean = eventKey in rememberedEvents

        override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) {
            if (eventKey !in rememberedEvents) rememberedEvents += eventKey
        }

        override suspend fun findSummary(transactionId: Long): CapturedTxSummary? =
            savedRows.firstOrNull { it.id == transactionId }?.toSummary()

        override suspend fun prepareCandidate(
            capture: Capture,
            bill: ParsedBill,
            eventKey: String?,
            requireReview: Boolean,
        ): CapturePrepOutcome = synchronized(lock) {
            if (eventKey != null && eventKey in rememberedEvents) return@synchronized CapturePrepOutcome.Ignored
            val amount = bill.amountCents ?: return@synchronized CapturePrepOutcome.Skipped("无金额")
            val dir = bill.direction ?: return@synchronized CapturePrepOutcome.Skipped("无方向")

            // Dual-path refund dedup against already-committed refunds on the same original expense.
            if (bill.refund != null) {
                val origId = 900L
                val existingDup = savedRows.firstOrNull { row ->
                    row.type == TransactionKind.REFUND &&
                        row.refundOfId == origId &&
                        row.amountCents == bill.refund!!.refundedCents &&
                        row.origin != capture.origin
                }
                if (existingDup != null) {
                    eventKey?.let { if (it !in rememberedEvents) rememberedEvents += it }
                    return@synchronized CapturePrepOutcome.DuplicateSkipped(
                        existing = existingDup.toSummary(),
                        silentMerge = true,
                    )
                }
                return@synchronized CapturePrepOutcome.Ready(
                    PendingCaptureCandidate(
                        eventKey = eventKey,
                        capture = capture,
                        bill = bill,
                        ledgerId = 1L,
                        type = TransactionKind.REFUND,
                        amountCents = bill.refund!!.refundedCents,
                        categoryId = 1L,
                        categoryName = "日用购物",
                        accountId = 2L,
                        accountName = "农业银行信用卡 8888",
                        merchant = bill.merchant,
                        note = "自动关联退款",
                        occurredAtMs = bill.occurredAt,
                        timeExplicit = bill.timeExplicit,
                        reviewState = TransactionReviewState.POSTED,
                        refundOfId = origId,
                        externalRefundId = bill.refund!!.refundId,
                    ),
                )
            }

            // Cross-app dedup against committed rows.
            val crossCandidates = savedRows
                .filter { it.type == TransactionKind.EXPENSE && !it.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX) }
                .map { row ->
                    ConfirmedExternalPayment(
                        txId = row.id,
                        provider = row.origin,
                        amountCents = row.amountCents,
                        occurredAtMs = row.occurredAtMs,
                        merchant = row.merchant,
                        direction = Direction.EXPENSE,
                        discountCents = row.discountCents,
                    )
                }
            when (
                val cross = CrossAppDedupCoordinator.evaluate(
                    incoming = IncomingPostCashierDetection(
                        provider = capture.origin,
                        amountCents = amount,
                        occurredAtMs = bill.occurredAt,
                        merchant = bill.merchant,
                        direction = dir,
                        discountCents = bill.discountCents,
                    ),
                    recentExternalPayments = crossCandidates,
                )
            ) {
                is CrossAppDedupDecision.SuppressDuplicate -> {
                    val target = savedRows.first { it.id == cross.existingTxId }
                    if (!cross.enrichedMerchantIfBetter.isNullOrBlank()) {
                        target.merchant = cross.enrichedMerchantIfBetter!!
                    }
                    if (cross.correctedAmountCents != null) {
                        target.amountCents = cross.correctedAmountCents!!
                    }
                    if (cross.enrichedDiscountCents != null) {
                        target.discountCents = cross.enrichedDiscountCents!!
                    }
                    eventKey?.let { if (it !in rememberedEvents) rememberedEvents += it }
                    return@synchronized CapturePrepOutcome.DuplicateSkipped(
                        existing = target.toSummary(),
                        enrichedMerchant = cross.enrichedMerchantIfBetter,
                        correctedAmountCents = cross.correctedAmountCents,
                        enrichedDiscountCents = cross.enrichedDiscountCents,
                    )
                }
                CrossAppDedupDecision.AllowNew -> Unit
            }

            // Bank cross-source dedup + 30s forward discount reconciliation against committed rows.
            val incomingIsBank = capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
            val incomingPkg = capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX).takeIf { incomingIsBank }
            val incomingHint = BankCardHintExtractor.extract(capture.text, originPackage = incomingPkg)
            val incomingBankId = incomingHint?.bankId
                ?: incomingPkg?.let(BankNotificationApp::byPackage)?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
            val recentBankComparable = savedRows.map { row ->
                ConfirmedExternalPayment(
                    txId = row.id,
                    provider = row.origin,
                    amountCents = row.amountCents,
                    occurredAtMs = row.occurredAtMs,
                    merchant = row.merchant,
                    direction = if (row.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE,
                    cardTail = row.cardTail,
                    bankId = row.bankId,
                    capturedAtMs = row.createdAtMs,
                    discountCents = row.discountCents,
                )
            }
            when (
                val bankMerge = CrossAppDedupCoordinator.evaluateBankCrossSource(
                    incomingIsBankNotification = incomingIsBank,
                    incomingOrigin = capture.origin,
                    incomingDirection = dir,
                    incomingAmountCents = amount,
                    incomingOccurredAtMs = bill.occurredAt,
                    incomingMerchant = bill.merchant,
                    recentTransactions = recentBankComparable,
                    incomingCardTail = incomingHint?.cardTail,
                    incomingBankId = incomingBankId,
                    incomingReceivedAtMs = capture.receivedAt,
                    incomingDiscountCents = bill.discountCents,
                )
            ) {
                is BankCrossSourceDecision.MergeIntoExisting -> {
                    val target = savedRows.first { it.id == bankMerge.existingTxId }
                    var upgradedAccount: String? = null
                    if (!bankMerge.enrichedMerchantIfBetter.isNullOrBlank()) {
                        target.merchant = bankMerge.enrichedMerchantIfBetter!!
                    }
                    if (bankMerge.upgradeAccountFromIncoming) {
                        val newAccName = when {
                            incomingHint?.cardTail != null -> "银行卡 ${incomingHint.cardTail}"
                            incomingBankId != null -> "银行卡 $incomingBankId"
                            else -> target.accountName
                        }
                        if (newAccName != target.accountName) {
                            target.accountId = 99L
                            target.accountName = newAccName
                            upgradedAccount = newAccName
                        }
                    }
                    if (bankMerge.correctedAmountCents != null) {
                        target.amountCents = bankMerge.correctedAmountCents!!
                    }
                    if (bankMerge.newDiscountCents != null) {
                        target.discountCents = bankMerge.newDiscountCents!!
                    }
                    eventKey?.let { if (it !in rememberedEvents) rememberedEvents += it }
                    return@synchronized CapturePrepOutcome.DuplicateSkipped(
                        existing = target.toSummary(),
                        enrichedMerchant = bankMerge.enrichedMerchantIfBetter,
                        silentMerge = bankMerge.silent,
                        upgradedAccountName = upgradedAccount,
                        correctedAmountCents = bankMerge.correctedAmountCents,
                        enrichedDiscountCents = bankMerge.newDiscountCents?.takeIf { bankMerge.correctedAmountCents == null },
                    )
                }
                BankCrossSourceDecision.AllowNew -> Unit
            }

            val accName = when {
                incomingHint?.cardTail != null -> "银行卡 ${incomingHint.cardTail}"
                capture.origin.contains(PaymentApps.ALIPAY) -> "支付宝"
                else -> "微信零钱"
            }
            val accId = if (incomingHint?.cardTail != null) 99L else 1L
            CapturePrepOutcome.Ready(
                PendingCaptureCandidate(
                    eventKey = eventKey,
                    capture = capture,
                    bill = bill,
                    ledgerId = 1L,
                    type = if (dir == Direction.INCOME) TransactionKind.INCOME else TransactionKind.EXPENSE,
                    amountCents = amount,
                    categoryId = 1L,
                    categoryName = bill.category.ifBlank { "餐饮美食" },
                    accountId = accId,
                    accountName = accName,
                    merchant = bill.merchant,
                    note = "",
                    occurredAtMs = bill.occurredAt,
                    timeExplicit = bill.timeExplicit,
                    reviewState = if (requireReview) TransactionReviewState.REVIEW else TransactionReviewState.POSTED,
                    identities = TransactionIdentities.from(capture, bill),
                    discountCents = bill.discountCents,
                ),
            )
        }

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult = synchronized(lock) {
            if (candidate.eventKey != null && candidate.eventKey in rememberedEvents) {
                return@synchronized CaptureIngestResult.Skipped("识别事件已处理")
            }
            val finalAmount = overrides?.amountCents ?: candidate.amountCents
            val finalMerchant = overrides?.merchant ?: candidate.merchant
            val finalCatId = overrides?.categoryId ?: candidate.categoryId
            val finalCatName = if (finalCatId == 2L) "办公用品" else candidate.categoryName
            val finalAccId = overrides?.accountId ?: candidate.accountId
            val finalAccName = candidate.accountName
            val hint = BankCardHintExtractor.extract(
                "${candidate.accountName}\n${candidate.capture.text}",
                originPackage = candidate.capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
                    .takeIf { candidate.capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX) },
            )
            val row = SavedRow(
                id = nextId++,
                type = overrides?.type ?: candidate.type,
                amountCents = finalAmount,
                discountCents = overrides?.discountCents ?: candidate.discountCents,
                merchant = finalMerchant,
                categoryId = finalCatId,
                categoryName = finalCatName,
                accountId = finalAccId,
                accountName = finalAccName,
                origin = candidate.capture.origin,
                occurredAtMs = candidate.occurredAtMs,
                createdAtMs = candidate.capture.receivedAt,
                reviewState = if (overrides?.confirmPosted == true) TransactionReviewState.POSTED else candidate.reviewState,
                refundOfId = candidate.refundOfId,
                cardTail = hint?.cardTail,
                bankId = hint?.bankId,
            )
            savedRows += row
            candidate.eventKey?.let { if (it !in rememberedEvents) rememberedEvents += it }
            CaptureIngestResult.Saved(row.toSummary(), isRefundDelta = candidate.refundOfId != null)
        }

        override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) {
            if (!eventKey.isNullOrBlank()) {
                if (eventKey !in rememberedEvents) rememberedEvents += eventKey
                dismissedEvents += eventKey
            }
        }

        override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
    }

    private data class OverlayCall(
        val taskId: Long,
        val candidate: PendingCaptureCandidate,
        val countdownSec: Int,
        val onCommit: (CaptureUserOverrides?) -> Unit,
        val onDismiss: () -> Unit,
        val onHandoffToFullEdit: () -> Unit,
    )

    private class RecordingOverlayFeedback : CaptureFeedbackPort {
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

    private class RecordingTaskPort : RecognitionTaskPort {
        val terminals = CopyOnWriteArrayList<Triple<Long, RecognitionTaskStatus, String>>()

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
            terminals += Triple(taskId, status, message)
        }

        override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
        override suspend fun readImage(taskId: Long): ByteArray? = null
        override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
    }

    private inner class TestCaptureFixture(
        val scope: CoroutineScope,
        val nowMs: AtomicLong,
        countdownSec: Int = 5,
    ) {
        val ledger = StatefulSsotLedgerPort()
        val feedback = RecordingOverlayFeedback()
        val tasks = RecordingTaskPort()
        @Volatile var nextOcrResult: RecognitionResult = ocrResult(2850L, "瑞幸咖啡", nowMs.get())
        val settings = CaptureSettingsSnapshot(
            autoBookkeepingEnabled = true,
            bankNotifyEnabled = true,
            overlayEnabled = true,
            overlayCountdownSec = countdownSec,
        )
        val ocrClient = OcrClient(
            object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult = nextOcrResult
            },
        )
        val stateChanges = AtomicLong(0L)

        // Single CaptureRuntimeHost with shared PendingOverlayDedupCoordinator across OCR and Bank processors.
        val sharedDedup = PendingOverlayDedupCoordinator()
        val host = object : CaptureRuntimeHost {
            override val applicationScope = scope
            override val captureLedger = ledger
            override val recognitionTasks = tasks
            override val captureFeedback = feedback
            override val ocrClient = this@TestCaptureFixture.ocrClient
            override val captureQueue: PaymentRecognitionQueue get() = error("unused")
            override val rootHealthWatchdog: RootHealthWatchdog get() = error("unused")
            override val liveUpdate: RecognitionLiveUpdate get() = error("unused")
            override val alarmRescheduler = AlarmRescheduleCallback {}
            override val diagnostics = CaptureDiagnosticSink.NoOp
            override val taskRecovery = CompletableDeferred(Unit)
            override val pendingOverlayDedup = sharedDedup
            override fun settingsSnapshot(): CaptureSettingsSnapshot = settings
            override fun onCaptureStateChanged() {
                stateChanges.incrementAndGet()
            }
            override fun createMainActivityIntent() = error("unused")
            override fun createEditTransactionIntent(transactionId: Long) = error("unused")
            override fun createRootCenterIntent() = error("unused")
        }

        val ocrProcessor: CaptureProcessor = CaptureProcessor(host)
        val bankProcessor: CaptureProcessor = CaptureProcessor(host)

        fun newClockProcessor(): CaptureProcessor = CaptureProcessor(
            ledger = ledger,
            tasks = tasks,
            feedback = feedback,
            client = ocrClient,
            settingsProvider = { settings },
            runtimeScope = scope,
            diagnostics = CaptureDiagnosticSink.NoOp,
            onStateChanged = { stateChanges.incrementAndGet() },
            nowMs = { this.nowMs.get() },
            pendingOverlayDedup = sharedDedup,
        )

        suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
            withTimeout(timeoutMs) {
                while (!predicate()) {
                    delay(10L)
                }
            }
        }
    }

    private fun ocrResult(
        amountCents: Long,
        merchant: String,
        occurredAtMs: Long,
        rawText: String = "支付成功\n¥${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}\n$merchant",
    ): RecognitionResult = RecognitionResult(
        rawText = rawText,
        bill = ParsedBill(
            amountCents = amountCents,
            direction = Direction.EXPENSE,
            merchant = merchant,
            category = "餐饮美食",
            occurredAt = occurredAtMs,
            transactionId = null,
            reliable = true,
            reason = "ok",
            timeExplicit = true,
        ),
    )

    private fun bankNotification(
        amountCents: Long,
        occurredAtMs: Long,
        eventId: String,
        pkg: String = "cmb.pb",
        bankId: String = "cmb",
        bankName: String = "招商银行",
        cardTail: String = "1234",
        merchant: String = "招商银行消费",
        isRefund: Boolean = false,
        rawBody: String = "您尾号$cardTail${if (isRefund) "退款" else "支出"}${amountCents / 100}.${(amountCents % 100).toString().padStart(2, '0')}元",
    ): ParsedBankNotification = ParsedBankNotification(
        packageName = pkg,
        bankId = bankId,
        bankName = bankName,
        channelKey = "bank:$bankId",
        cardTail = cardTail,
        cardKind = BankCardKind.DEBIT,
        direction = Direction.EXPENSE,
        amountCents = amountCents,
        merchant = merchant,
        occurredAtMs = occurredAtMs,
        timeExplicit = true,
        eventIdentity = eventId,
        rawTitle = "${bankName}动账通知",
        rawBody = rawBody,
        isRefund = isRefund,
    )

    private fun ocrTask(taskId: Long, pkg: String, eventKey: String, nowMs: Long): QueuedTaskDescriptor =
        QueuedTaskDescriptor(
            taskId = taskId,
            source = Source.OCR,
            origin = "payment_auto:$pkg",
            allowIncome = false,
            paymentIdentity = eventKey,
            livePaymentAtMs = nowMs,
            createdAtMs = nowMs,
        )

    @Test
    fun `P0-5 Scenario A and B1 bank notification during active overlay countdown or editing defers silently and upgrades account on commit`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val now = AtomicLong(1_760_000_000_000L)
            val f = TestCaptureFixture(scope, now, countdownSec = 5)
            try {
                // 1. WeChat OCR shows Card 1 (not yet committed).
                f.nextOcrResult = ocrResult(2850L, "瑞幸咖啡", now.get())
                f.ocrProcessor.processPrepared(byteArrayOf(1), ocrTask(10L, PaymentApps.WECHAT, "wx-1", now.get())) { true }
                    .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                f.feedback.overlayCalls shouldHaveSize 1

                // 2. 1s later CMB bank notification arrives while Card 1 is still pending -> MUST NOT pop a 2nd overlay!
                now.addAndGet(1_000L)
                f.bankProcessor.processBankNotification(bankNotification(2850L, now.get(), "cmb-1", cardTail = "1234"))
                f.feedback.overlayCalls shouldHaveSize 1
                f.ledger.savedRows.shouldBeEmpty()

                // 3. User finishes editing category on Card 1 and taps save -> commits Card 1 AND replays CMB upgrade silently!
                val card1 = f.feedback.overlayCalls.single()
                card1.onCommit(CaptureUserOverrides(categoryId = 2L, confirmPosted = true))

                f.awaitCondition {
                    f.ledger.savedRows.size == 1 && f.ledger.savedRows.single().accountName == "银行卡 1234"
                }
                f.feedback.overlayCalls shouldHaveSize 1
                val saved = f.ledger.savedRows.single()
                saved.merchant shouldBe "瑞幸咖啡"
                saved.categoryId shouldBe 2L
                saved.accountName shouldBe "银行卡 1234"
                // Live Update refreshed with upgraded account name.
                f.feedback.savedFeedbacks.last().summary.accountName shouldBe "银行卡 1234"
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `P0-5 Scenario A2 NFC instant discount bank notification during overlay reconciles actual paid amount after commit`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val now = AtomicLong(1_760_000_000_000L)
            val f = TestCaptureFixture(scope, now, countdownSec = 5)
            try {
                // Alipay OCR shows ¥15.00 with card tail 4321.
                f.nextOcrResult = ocrResult(
                    amountCents = 1500L,
                    merchant = "全家便利店",
                    occurredAtMs = now.get(),
                    rawText = "支付成功\n¥15.00\n全家便利店\n付款方式\n农业银行储蓄卡(4321)",
                )
                f.ocrProcessor.processPrepared(byteArrayOf(2), ocrTask(11L, PaymentApps.ALIPAY, "ali-1", now.get())) { true }
                f.feedback.overlayCalls shouldHaveSize 1

                // 1s later ABC bank notification arrives with actual discounted debit ¥13.94.
                now.addAndGet(1_000L)
                f.bankProcessor.processBankNotification(
                    bankNotification(
                        amountCents = 1394L,
                        occurredAtMs = now.get(),
                        eventId = "abc-disc-1",
                        pkg = "com.android.bankabc",
                        bankId = "abc",
                        bankName = "中国农业银行",
                        cardTail = "4321",
                    ),
                )
                f.feedback.overlayCalls shouldHaveSize 1

                // Countdown expires -> Card 1 commits, then deferred ABC notification reconciles ¥15.00 -> ¥13.94.
                f.feedback.overlayCalls.single().onCommit(null)
                f.awaitCondition {
                    f.ledger.savedRows.size == 1 && f.ledger.savedRows.single().amountCents == 1394L
                }
                f.feedback.overlayCalls shouldHaveSize 1
                f.ledger.savedRows.single().discountCents shouldBe 106L
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `P0-5 Scenario B2 dismissing Card 1 suppresses both pending and post-dismiss 120s cross-source arrivals`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val now = AtomicLong(1_760_000_000_000L)
            val f = TestCaptureFixture(scope, now, countdownSec = 0)
            try {
                // 1. WeChat OCR shows Card 1; CMB notification arrives BEFORE user dismisses Card 1.
                f.nextOcrResult = ocrResult(2850L, "瑞幸咖啡", now.get())
                f.ocrProcessor.processPrepared(byteArrayOf(3), ocrTask(20L, PaymentApps.WECHAT, "wx-ign", now.get())) { true }
                f.feedback.overlayCalls shouldHaveSize 1

                now.addAndGet(1_000L)
                f.bankProcessor.processBankNotification(bankNotification(2850L, now.get(), "cmb-ign-before"))
                f.feedback.overlayCalls shouldHaveSize 1

                // 2. User taps "忽略" on Card 1 -> Card 1 AND deferred CMB notification MUST both dismiss with ZERO 2nd card!
                f.feedback.overlayCalls.single().onDismiss()
                f.awaitCondition { "cmb-ign-before" in f.ledger.dismissedEvents }
                f.feedback.overlayCalls shouldHaveSize 1
                f.ledger.savedRows.shouldBeEmpty()

                // 3. 2s AFTER dismissal, Meituan return OCR arrives for the same ¥28.50 -> suppressed within 120s!
                now.addAndGet(2_000L)
                f.nextOcrResult = ocrResult(2850L, "瑞幸咖啡(国贸店)", now.get())
                f.ocrProcessor.processPrepared(byteArrayOf(4), ocrTask(21L, PaymentApps.MEITUAN, "mt-ign-after", now.get())) { true }
                f.feedback.overlayCalls shouldHaveSize 1
                f.ledger.savedRows.shouldBeEmpty()
                f.tasks.terminals.any { it.first == 21L && it.second == RecognitionTaskStatus.DISMISSED }.shouldBeTrue()

                // 4. After 125s (> 120s TTL), a new genuine ¥28.50 bank payment MUST pop normally!
                now.addAndGet(125_000L)
                f.bankProcessor.processBankNotification(bankNotification(2850L, now.get(), "cmb-after-ttl"))
                f.feedback.overlayCalls shouldHaveSize 2
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `P0-5 Scenario C and D cross-app OCR enriches merchant, dual-path refunds deduplicate, and unrelated bills stay independent`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val now = AtomicLong(1_760_000_000_000L)
            val f = TestCaptureFixture(scope, now, countdownSec = 5)
            try {
                // Scenario C: WeChat OCR generic "美团商户" + Meituan return OCR concrete "星巴克(软件园店)" 2s later.
                f.nextOcrResult = ocrResult(3200L, "美团商户", now.get())
                f.ocrProcessor.processPrepared(byteArrayOf(5), ocrTask(30L, PaymentApps.WECHAT, "wx-mt-1", now.get())) { true }
                f.feedback.overlayCalls shouldHaveSize 1

                now.addAndGet(2_000L)
                f.nextOcrResult = ocrResult(3200L, "星巴克(软件园店)", now.get())
                f.ocrProcessor.processPrepared(byteArrayOf(6), ocrTask(31L, PaymentApps.MEITUAN, "mt-return-1", now.get())) { true }
                f.feedback.overlayCalls shouldHaveSize 1

                // Unrelated bill arriving concurrently (different amount & merchant) MUST still get its own overlay!
                f.bankProcessor.processBankNotification(bankNotification(4500L, now.get(), "cmb-other-1", merchant = "盒马鲜生"))
                f.feedback.overlayCalls shouldHaveSize 2

                // Commit Card 1 -> Meituan follow-up enriches merchant & marks task 31 DUPLICATE without popping another card.
                f.feedback.overlayCalls[0].onCommit(null)
                f.awaitCondition {
                    f.ledger.savedRows.any { it.merchant == "星巴克(软件园店)" } &&
                        f.tasks.terminals.any { it.first == 31L && it.second == RecognitionTaskStatus.DUPLICATE }
                }
                f.feedback.overlayCalls shouldHaveSize 2

                // Scenario D: Dual-path JD refund + ABC refund while JD refund overlay is pending -> ONLY 1 refund card!
                val beforeRefundCalls = f.feedback.overlayCalls.size
                f.bankProcessor.processBankNotification(
                    bankNotification(
                        amountCents = 1967L,
                        occurredAtMs = now.get(),
                        eventId = "jd-ref-pending",
                        pkg = PaymentApps.JD,
                        bankId = "notify_jd",
                        bankName = "京东",
                        cardTail = "8888",
                        merchant = "京东自营商品",
                        isRefund = true,
                    ),
                )
                f.feedback.overlayCalls shouldHaveSize (beforeRefundCalls + 1)

                now.addAndGet(2_000L)
                f.bankProcessor.processBankNotification(
                    bankNotification(
                        amountCents = 1967L,
                        occurredAtMs = now.get(),
                        eventId = "abc-ref-pending",
                        pkg = "com.android.bankabc",
                        bankId = "abc",
                        bankName = "中国农业银行",
                        cardTail = "8888",
                        merchant = "农行退款",
                        isRefund = true,
                    ),
                )
                f.feedback.overlayCalls shouldHaveSize (beforeRefundCalls + 1)
                f.feedback.overlayCalls.last().onCommit(null)
                f.awaitCondition { "abc-ref-pending" in f.ledger.rememberedEvents }
                f.ledger.savedRows.count { it.type == TransactionKind.REFUND } shouldBe 1
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    @Test
    fun `P0-5 property invariant same-bill cross-source never double-pops while distinct bills never falsely suppress`() =
        runBugProperty(
            bugId = "P0-5",
            testName = "pending_overlay_dedup_conservation_invariant",
            iterations = 40,
        ) { config ->
            checkAll(
                config,
                Arb.long(100L..50_000L).withEdgecases(2850L, 100L),
                Arb.long(100L..50_000L).withEdgecases(2850L, 4500L),
                Arb.boolean(),
                Arb.boolean(),
            ) { amount1, amount2, sameBill, userConfirms ->
                val effectiveAmount2 = if (sameBill) amount1 else if (amount2 == amount1) amount1 + 100L else amount2
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val now = AtomicLong(1_760_000_000_000L)
                val f = TestCaptureFixture(scope, now, countdownSec = 5)
                try {
                    f.nextOcrResult = ocrResult(amount1, "瑞幸咖啡", now.get())
                    f.ocrProcessor.processPrepared(byteArrayOf(7), ocrTask(40L, PaymentApps.WECHAT, "p-wx", now.get())) { true }
                    f.feedback.overlayCalls shouldHaveSize 1

                    now.addAndGet(1_500L)
                    val secondMerchant = if (sameBill) "招商银行消费" else "盒马鲜生"
                    f.bankProcessor.processBankNotification(bankNotification(effectiveAmount2, now.get(), "p-cmb", merchant = secondMerchant))

                    if (sameBill) {
                        f.feedback.overlayCalls shouldHaveSize 1
                        val card = f.feedback.overlayCalls.single()
                        if (userConfirms) {
                            card.onCommit(null)
                            f.awaitCondition { f.ledger.savedRows.size == 1 && f.ledger.savedRows.single().accountName == "银行卡 1234" }
                            f.feedback.overlayCalls shouldHaveSize 1
                        } else {
                            card.onDismiss()
                            f.awaitCondition { "p-cmb" in f.ledger.dismissedEvents }
                            f.ledger.savedRows.shouldBeEmpty()
                            f.feedback.overlayCalls shouldHaveSize 1
                        }
                    } else {
                        // Distinct bill MUST pop its own overlay without false suppression.
                        f.feedback.overlayCalls shouldHaveSize 2
                    }
                } finally {
                    scope.cancel()
                    LocalOcrResultCache.clear()
                }
            }
        }

    @Test
    fun `P0-5 editing Card 1 amount so deferred bank notification no longer matches cleanly falls back to showing Card 2 without losing bills`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val now = AtomicLong(1_760_000_000_000L)
            val f = TestCaptureFixture(scope, now, countdownSec = 0)
            try {
                f.nextOcrResult = ocrResult(2850L, "瑞幸咖啡", now.get())
                f.ocrProcessor.processPrepared(byteArrayOf(8), ocrTask(50L, PaymentApps.WECHAT, "wx-edit-amt", now.get())) { true }
                f.feedback.overlayCalls shouldHaveSize 1

                now.addAndGet(1_000L)
                f.bankProcessor.processBankNotification(bankNotification(2850L, now.get(), "cmb-edit-amt"))
                f.feedback.overlayCalls shouldHaveSize 1

                // User edits Card 1's amount from ¥28.50 to ¥99.00 -> after Card 1 commits, CMB ¥28.50 no longer matches
                // and MUST fall back to popping Card 2 instead of silently dropping!
                f.feedback.overlayCalls.single().onCommit(CaptureUserOverrides(amountCents = 9900L, confirmPosted = true))
                f.awaitCondition { f.feedback.overlayCalls.size == 2 }
                f.ledger.savedRows.single().amountCents shouldBe 9900L
                f.feedback.overlayCalls[1].candidate.amountCents shouldBe 2850L
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }

    private fun icbcStarbucksNotification(
        occurredAtMs: Long,
        eventId: String,
        rawBody: String = "您尾号1234支出20.00元",
    ): ParsedBankNotification = bankNotification(
        amountCents = 2000L,
        occurredAtMs = occurredAtMs,
        eventId = eventId,
        pkg = "com.icbc",
        bankId = "bank_icbc",
        bankName = "中国工商银行",
        cardTail = "1234",
        merchant = "星巴克",
        rawBody = rawBody,
    )

    @Test
    fun `A07 bank dismissed then explicit wallet balance or sub-channel screenshot pops independent overlay at 119s and 121s`(): Unit =
        runBlocking {
            val variants = listOf(
                Triple(PaymentApps.ALIPAY, "付款方式：余额", "ali-balance"),
                Triple(PaymentApps.WECHAT, "支付方式：零钱", "wx-lingqian"),
                Triple(PaymentApps.ALIPAY, "付款方式：花呗", "ali-huabei"),
            )
            val delaysMs = listOf(119_000L, 121_000L)

            for ((pkg, methodLine, label) in variants) {
                for (delayMs in delaysMs) {
                    LocalOcrResultCache.clear()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val now = AtomicLong(1_760_000_000_000L)
                    val f = TestCaptureFixture(scope, now, countdownSec = 0)
                    val ocrProc = f.newClockProcessor()
                    val bankProc = f.newClockProcessor()
                    try {
                        val bankEventId = "icbc-dismiss-$label-$delayMs"
                        bankProc.processBankNotification(icbcStarbucksNotification(now.get(), bankEventId))
                            .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 1

                        val beforeDismiss = f.stateChanges.get()
                        f.feedback.overlayCalls.single().onDismiss()
                        f.awaitCondition {
                            bankEventId in f.ledger.dismissedEvents && f.stateChanges.get() > beforeDismiss
                        }

                        now.addAndGet(delayMs)
                        val ocrEventId = "ocr-$label-$delayMs"
                        val taskId = 100L + delayMs / 1_000L
                        f.nextOcrResult = ocrResult(
                            amountCents = 2000L,
                            merchant = "星巴克",
                            occurredAtMs = now.get(),
                            rawText = "支付成功\n¥20.00\n星巴克\n$methodLine",
                        )
                        val outcome = ocrProc.processPrepared(
                            byteArrayOf(11),
                            ocrTask(taskId, pkg, ocrEventId, now.get()),
                        ) { true }

                        outcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 2
                        f.feedback.overlayCalls[1].candidate.eventKey shouldBe ocrEventId
                        f.feedback.overlayCalls[1].candidate.merchant shouldBe "星巴克"
                        f.feedback.overlayCalls[1].candidate.amountCents shouldBe 2000L
                        f.tasks.terminals.none { it.first == taskId && it.second == RecognitionTaskStatus.DISMISSED }
                            .shouldBeTrue()
                    } finally {
                        scope.cancel()
                        LocalOcrResultCache.clear()
                    }
                }
            }
        }

    @Test
    fun `A07 bank still pending then explicit wallet balance or sub-channel screenshot pops independent overlay without attaching`(): Unit =
        runBlocking {
            val variants = listOf(
                Triple(PaymentApps.ALIPAY, "付款方式：余额", "ali-balance"),
                Triple(PaymentApps.WECHAT, "支付方式：零钱", "wx-lingqian"),
                Triple(PaymentApps.ALIPAY, "付款方式：花呗", "ali-huabei"),
            )

            for ((pkg, methodLine, label) in variants) {
                LocalOcrResultCache.clear()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val now = AtomicLong(1_760_000_000_000L)
                val f = TestCaptureFixture(scope, now, countdownSec = 5)
                val ocrProc = f.newClockProcessor()
                val bankProc = f.newClockProcessor()
                try {
                    val bankEventId = "icbc-pending-$label"
                    bankProc.processBankNotification(icbcStarbucksNotification(now.get(), bankEventId))
                        .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                    f.feedback.overlayCalls shouldHaveSize 1

                    now.addAndGet(15_000L)
                    val ocrEventId = "ocr-pending-$label"
                    f.nextOcrResult = ocrResult(
                        amountCents = 2000L,
                        merchant = "星巴克",
                        occurredAtMs = now.get(),
                        rawText = "支付成功\n¥20.00\n星巴克\n$methodLine",
                    )
                    val outcome = ocrProc.processPrepared(
                        byteArrayOf(12),
                        ocrTask(120L, pkg, ocrEventId, now.get()),
                    ) { true }

                    val pending = outcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                    pending.candidate.eventKey shouldBe ocrEventId
                    f.feedback.overlayCalls shouldHaveSize 2
                    f.feedback.overlayCalls[1].candidate.eventKey shouldBe ocrEventId

                    // Dismissing Card 1 (bank) MUST NOT dismiss independent Card 2 (wallet balance/sub-channel).
                    val beforeDismiss = f.stateChanges.get()
                    f.feedback.overlayCalls[0].onDismiss()
                    f.awaitCondition {
                        bankEventId in f.ledger.dismissedEvents && f.stateChanges.get() > beforeDismiss
                    }
                    (ocrEventId in f.ledger.dismissedEvents) shouldBe false

                    // Committing Card 2 saves the independent wallet payment cleanly.
                    f.feedback.overlayCalls[1].onCommit(null)
                    f.awaitCondition { f.ledger.savedRows.size == 1 }
                    f.ledger.savedRows.single().merchant shouldBe "星巴克"
                    f.ledger.savedRows.single().amountCents shouldBe 2000L
                } finally {
                    scope.cancel()
                    LocalOcrResultCache.clear()
                }
            }
        }

    @Test
    fun `A07 reverse order explicit wallet balance or sub-channel dismissed then bank notification pops independent overlay at 119s and 121s`(): Unit =
        runBlocking {
            val variants = listOf(
                Triple(PaymentApps.ALIPAY, "付款方式：余额", "ali-balance"),
                Triple(PaymentApps.WECHAT, "支付方式：零钱", "wx-lingqian"),
                Triple(PaymentApps.ALIPAY, "付款方式：花呗", "ali-huabei"),
            )
            val delaysMs = listOf(119_000L, 121_000L)

            for ((pkg, methodLine, label) in variants) {
                for (delayMs in delaysMs) {
                    LocalOcrResultCache.clear()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val now = AtomicLong(1_760_000_000_000L)
                    val f = TestCaptureFixture(scope, now, countdownSec = 0)
                    val ocrProc = f.newClockProcessor()
                    val bankProc = f.newClockProcessor()
                    try {
                        val ocrEventId = "ocr-dismiss-first-$label-$delayMs"
                        f.nextOcrResult = ocrResult(
                            amountCents = 2000L,
                            merchant = "星巴克",
                            occurredAtMs = now.get(),
                            rawText = "支付成功\n¥20.00\n星巴克\n$methodLine",
                        )
                        ocrProc.processPrepared(
                            byteArrayOf(13),
                            ocrTask(130L, pkg, ocrEventId, now.get()),
                        ) { true }.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 1

                        val beforeDismiss = f.stateChanges.get()
                        f.feedback.overlayCalls.single().onDismiss()
                        f.awaitCondition {
                            ocrEventId in f.ledger.dismissedEvents && f.stateChanges.get() > beforeDismiss
                        }

                        now.addAndGet(delayMs)
                        val bankEventId = "icbc-after-$label-$delayMs"
                        val outcome = bankProc.processBankNotification(
                            icbcStarbucksNotification(now.get(), bankEventId),
                        )

                        outcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 2
                        f.feedback.overlayCalls[1].candidate.eventKey shouldBe bankEventId
                        f.feedback.overlayCalls[1].candidate.merchant shouldBe "星巴克"
                        f.feedback.overlayCalls[1].candidate.amountCents shouldBe 2000L
                    } finally {
                        scope.cancel()
                        LocalOcrResultCache.clear()
                    }
                }
            }
        }

    @Test
    fun `A07 bound-card regression bank dismissed suppresses screenshot without explicit non-bank method at 119s and allows at 121s`(): Unit =
        runBlocking {
            val variants = listOf(
                Pair("支付成功\n¥20.00\n星巴克\n付款方式：支付宝", "generic-alipay"),
                Pair("支付成功\n¥20.00\n星巴克", "no-method-row"),
            )

            for ((rawText, label) in variants) {
                // 119s: MUST still be suppressed (bound-card regression protection).
                run {
                    LocalOcrResultCache.clear()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val now = AtomicLong(1_760_000_000_000L)
                    val f = TestCaptureFixture(scope, now, countdownSec = 0)
                    val ocrProc = f.newClockProcessor()
                    val bankProc = f.newClockProcessor()
                    try {
                        val bankEventId = "icbc-reg-119-$label"
                        bankProc.processBankNotification(icbcStarbucksNotification(now.get(), bankEventId))
                            .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 1

                        val beforeDismiss = f.stateChanges.get()
                        f.feedback.overlayCalls.single().onDismiss()
                        f.awaitCondition {
                            bankEventId in f.ledger.dismissedEvents && f.stateChanges.get() > beforeDismiss
                        }

                        now.addAndGet(119_000L)
                        val ocrEventId = "ocr-reg-119-$label"
                        f.nextOcrResult = ocrResult(
                            amountCents = 2000L,
                            merchant = "星巴克",
                            occurredAtMs = now.get(),
                            rawText = rawText,
                        )
                        val outcome = ocrProc.processPrepared(
                            byteArrayOf(14),
                            ocrTask(140L, PaymentApps.ALIPAY, ocrEventId, now.get()),
                        ) { true }

                        outcome shouldBe CaptureProcessOutcome.Ignored
                        f.feedback.overlayCalls shouldHaveSize 1
                        (ocrEventId in f.ledger.dismissedEvents).shouldBeTrue()
                        f.tasks.terminals.any { it.first == 140L && it.second == RecognitionTaskStatus.DISMISSED }
                            .shouldBeTrue()
                    } finally {
                        scope.cancel()
                        LocalOcrResultCache.clear()
                    }
                }

                // 121s: past 120s TTL -> MUST pop Card 2!
                run {
                    LocalOcrResultCache.clear()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val now = AtomicLong(1_760_000_000_000L)
                    val f = TestCaptureFixture(scope, now, countdownSec = 0)
                    val ocrProc = f.newClockProcessor()
                    val bankProc = f.newClockProcessor()
                    try {
                        val bankEventId = "icbc-reg-121-$label"
                        bankProc.processBankNotification(icbcStarbucksNotification(now.get(), bankEventId))
                            .shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 1

                        val beforeDismiss = f.stateChanges.get()
                        f.feedback.overlayCalls.single().onDismiss()
                        f.awaitCondition {
                            bankEventId in f.ledger.dismissedEvents && f.stateChanges.get() > beforeDismiss
                        }

                        now.addAndGet(121_000L)
                        val ocrEventId = "ocr-reg-121-$label"
                        f.nextOcrResult = ocrResult(
                            amountCents = 2000L,
                            merchant = "星巴克",
                            occurredAtMs = now.get(),
                            rawText = rawText,
                        )
                        val outcome = ocrProc.processPrepared(
                            byteArrayOf(15),
                            ocrTask(141L, PaymentApps.ALIPAY, ocrEventId, now.get()),
                        ) { true }

                        outcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                        f.feedback.overlayCalls shouldHaveSize 2
                        f.feedback.overlayCalls[1].candidate.eventKey shouldBe ocrEventId
                    } finally {
                        scope.cancel()
                        LocalOcrResultCache.clear()
                    }
                }
            }
        }

    @Test
    fun `A07 strong external order ID still suppresses explicit wallet balance screenshot after bank dismissal`(): Unit =
        runBlocking {
            LocalOcrResultCache.clear()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val now = AtomicLong(1_760_000_000_000L)
            val f = TestCaptureFixture(scope, now, countdownSec = 0)
            val ocrProc = f.newClockProcessor()
            val bankProc = f.newClockProcessor()
            try {
                val sharedOrderId = "20261229000088889999"
                val bankEventId = "icbc-strong-id"
                bankProc.processBankNotification(
                    icbcStarbucksNotification(
                        occurredAtMs = now.get(),
                        eventId = bankEventId,
                        rawBody = "您尾号1234支出20.00元\n支付宝交易号：$sharedOrderId",
                    ),
                ).shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                f.feedback.overlayCalls shouldHaveSize 1
                f.feedback.overlayCalls.single().candidate.identities shouldBe listOf(
                    TransactionIdentity("alipay", sharedOrderId),
                )

                val beforeDismiss = f.stateChanges.get()
                f.feedback.overlayCalls.single().onDismiss()
                f.awaitCondition {
                    bankEventId in f.ledger.dismissedEvents && f.stateChanges.get() > beforeDismiss
                }

                now.addAndGet(119_000L)
                val ocrEventId = "ocr-balance-strong-id"
                f.nextOcrResult = ocrResult(
                    amountCents = 2000L,
                    merchant = "星巴克",
                    occurredAtMs = now.get(),
                    rawText = "支付成功\n¥20.00\n星巴克\n付款方式：余额\n支付宝交易号：$sharedOrderId",
                )
                val outcome = ocrProc.processPrepared(
                    byteArrayOf(16),
                    ocrTask(150L, PaymentApps.ALIPAY, ocrEventId, now.get()),
                ) { true }

                outcome shouldBe CaptureProcessOutcome.Ignored
                f.feedback.overlayCalls shouldHaveSize 1
                (ocrEventId in f.ledger.dismissedEvents).shouldBeTrue()
                f.tasks.terminals.any { it.first == 150L && it.second == RecognitionTaskStatus.DISMISSED }
                    .shouldBeTrue()
            } finally {
                scope.cancel()
                LocalOcrResultCache.clear()
            }
        }
}

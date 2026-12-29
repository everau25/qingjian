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
import com.evenau25.qingjian.core.Duplicate
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.ExistingBill
import com.evenau25.qingjian.core.IncomingPostCashierDetection
import com.evenau25.qingjian.core.IncomingTransferLeg
import com.evenau25.qingjian.core.InternalTransferMatcher
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RecentTransferLeg
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransferMatchDecision
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import java.time.ZoneId
import kotlin.math.abs

/** Incoming capture attached to an uncommitted overlay candidate so it replays right after settlement. */
internal data class DeferredOverlayFollowUp(
    val taskId: Long?,
    val capture: Capture,
    val bill: ParsedBill,
    val eventKey: String?,
    val requireReview: Boolean,
    val decisionMeta: String,
    val samePayment: Boolean = true,
)

/** Decision returned by [PendingOverlayDedupCoordinator.claimOrDefer]. */
internal sealed class OverlayClaimDecision {
    data class Claimed(val token: Long) : OverlayClaimDecision()
    data class AttachedToPending(
        val matchedCandidate: PendingCaptureCandidate,
        val samePayment: Boolean,
    ) : OverlayClaimDecision()
    data class SuppressedByDismissed(val dismissedCandidate: PendingCaptureCandidate) : OverlayClaimDecision()
    data object ReCheckCommitted : OverlayClaimDecision()
}

/**
 * Host-scoped thread-safe coordinator bridging the Phase-1 deferred-commit overlay gap (`P0-5`):
 * - Tracks live uncommitted overlay candidates (active + queued + committing) across OCR and
 *   bank-notification [CaptureProcessor] instances.
 * - Tracks recently user-dismissed candidates for 120s so a second channel for the same payment
 *   never re-prompts after explicit dismissal.
 * - Delegates all matching strictly to `:core` SSOT rules ([CrossAppDedupCoordinator],
 *   [DuplicateDetector], [InternalTransferMatcher], [TransactionIdentities]).
 */
class PendingOverlayDedupCoordinator {
    private enum class MatchKind { SAME_PAYMENT, TRANSFER_PAIR }

    private class PendingEntry(
        val token: Long,
        val candidate: PendingCaptureCandidate,
        val createdAtMs: Long,
        val followUps: ArrayDeque<DeferredOverlayFollowUp> = ArrayDeque(),
    )

    private data class DismissedEntry(
        val candidate: PendingCaptureCandidate,
        val dismissedAtMs: Long,
    )

    private data class RecentCommittedEntry(
        val candidate: PendingCaptureCandidate,
        val committedAtMs: Long,
    )

    private val lock = Any()
    private var tokenSeq: Long = 0L
    private val pendingEntries = LinkedHashMap<Long, PendingEntry>()
    private val dismissedEntries = ArrayDeque<DismissedEntry>()
    private val recentCommitted = ArrayDeque<RecentCommittedEntry>()

    internal fun claimOrDefer(
        candidate: PendingCaptureCandidate,
        followUp: DeferredOverlayFollowUp,
        nowMs: Long,
        checkRecentCommitted: Boolean = true,
    ): OverlayClaimDecision = synchronized(lock) {
        pruneExpiredLocked(nowMs)

        for (entry in pendingEntries.values) {
            val match = matchCandidates(entry.candidate, candidate, includeTransfer = true) ?: continue
            val isSamePayment = match == MatchKind.SAME_PAYMENT
            entry.followUps.addLast(followUp.copy(samePayment = isSamePayment))
            return@synchronized OverlayClaimDecision.AttachedToPending(entry.candidate, isSamePayment)
        }

        if (checkRecentCommitted) {
            for (committed in recentCommitted) {
                if (matchCandidates(committed.candidate, candidate, includeTransfer = true) != null) {
                    return@synchronized OverlayClaimDecision.ReCheckCommitted
                }
            }
        }

        for (dismissed in dismissedEntries) {
            if (matchCandidates(dismissed.candidate, candidate, includeTransfer = false) == MatchKind.SAME_PAYMENT) {
                return@synchronized OverlayClaimDecision.SuppressedByDismissed(dismissed.candidate)
            }
        }

        while (pendingEntries.size >= MAX_PENDING_ENTRIES) {
            val oldestKey = pendingEntries.keys.firstOrNull() ?: break
            pendingEntries.remove(oldestKey)
        }
        val token = ++tokenSeq
        pendingEntries[token] = PendingEntry(token = token, candidate = candidate, createdAtMs = nowMs)
        OverlayClaimDecision.Claimed(token)
    }

    internal fun finishCommitted(token: Long, nowMs: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        recentCommitted.addLast(RecentCommittedEntry(entry.candidate, nowMs))
        while (recentCommitted.size > MAX_RECENT_COMMITTED) {
            recentCommitted.removeFirst()
        }
        entry.followUps.toList()
    }

    internal fun finishFailedCommit(token: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        entry.followUps.toList()
    }

    internal fun finishDismissed(token: Long, nowMs: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        dismissedEntries.addLast(DismissedEntry(entry.candidate, nowMs))
        while (dismissedEntries.size > MAX_DISMISSED_ENTRIES) {
            dismissedEntries.removeFirst()
        }
        entry.followUps.toList()
    }

    internal fun finishHandedOff(token: Long): List<DeferredOverlayFollowUp> = synchronized(lock) {
        val entry = pendingEntries.remove(token) ?: return@synchronized emptyList()
        entry.followUps.toList()
    }

    internal suspend fun replayFollowUp(
        fu: DeferredOverlayFollowUp,
        ledger: CaptureLedgerPort,
        tasks: RecognitionTaskPort,
        feedback: CaptureFeedbackPort,
        nowMs: Long,
        zone: ZoneId,
        parentSaved: Boolean,
        onReadyFallback: suspend (PendingCaptureCandidate) -> CaptureProcessOutcome,
    ): CaptureProcessOutcome = when (
        val prep = ledger.prepareCandidate(fu.capture, fu.bill, eventKey = fu.eventKey, requireReview = fu.requireReview)
    ) {
        CapturePrepOutcome.Ignored -> {
            fu.taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.NO_BILL, CaptureNoticeFormatter.NO_BILL_MESSAGE, decisionJson = fu.decisionMeta) }
            CaptureProcessOutcome.Ignored
        }
        is CapturePrepOutcome.Skipped -> {
            fu.taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.SKIPPED, prep.reason, decisionJson = fu.decisionMeta) }
            CaptureProcessOutcome.Skipped(prep.reason)
        }
        is CapturePrepOutcome.DuplicateSkipped -> {
            val msg = CaptureNoticeFormatter.formatPrepDuplicateMessage(prep, nowMs, zone)
            CaptureNoticeFormatter.recordOrMarkTerminalTask(
                tasks = tasks,
                taskId = fu.taskId,
                capture = fu.capture,
                allowIncome = fu.bill.direction == Direction.INCOME,
                paymentIdentity = fu.eventKey,
                occurredAtMs = fu.bill.occurredAt,
                status = RecognitionTaskStatus.DUPLICATE,
                message = msg,
                transactionId = prep.existing.transactionId,
                decisionJson = fu.decisionMeta,
            )
            val enriched = prep.upgradedAccountName != null || prep.enrichedMerchant != null ||
                prep.correctedAmountCents != null || prep.mergedAsTransfer
            if (parentSaved && enriched) {
                feedback.showSavedFeedback(CaptureIngestResult.Saved(prep.existing))
            }
            if (!prep.silentMerge) feedback.showTerminalNotice(msg)
            CaptureProcessOutcome.Finalized(CaptureNoticeFormatter.toDuplicateIngestResult(prep))
        }
        is CapturePrepOutcome.Ready -> onReadyFallback(prep.candidate)
    }

    internal suspend fun settleAfterDismissOrHandoff(
        followUps: List<DeferredOverlayFollowUp>,
        dismissedByUser: Boolean,
        ledger: CaptureLedgerPort,
        tasks: RecognitionTaskPort,
        onReplayIndependent: suspend (DeferredOverlayFollowUp) -> Unit,
    ) {
        val label = if (dismissedByUser) "关联账单已忽略，未记账" else "已转入完整编辑"
        for (fu in followUps) {
            if (fu.samePayment) {
                if (dismissedByUser) ledger.dismissCandidate(fu.eventKey, fu.capture.receivedAt)
                fu.taskId?.let { tasks.markTerminal(it, RecognitionTaskStatus.DISMISSED, label, decisionJson = fu.decisionMeta) }
            } else {
                onReplayIndependent(fu)
            }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        while (dismissedEntries.isNotEmpty() && nowMs - dismissedEntries.first().dismissedAtMs > DISMISSED_TTL_MS) {
            dismissedEntries.removeFirst()
        }
        while (recentCommitted.isNotEmpty() && nowMs - recentCommitted.first().committedAtMs > RECENT_COMMIT_RACE_TTL_MS) {
            recentCommitted.removeFirst()
        }
    }

    private fun matchCandidates(
        existing: PendingCaptureCandidate,
        incoming: PendingCaptureCandidate,
        includeTransfer: Boolean,
    ): MatchKind? {
        if (!incoming.eventKey.isNullOrBlank() && incoming.eventKey == existing.eventKey) {
            return MatchKind.SAME_PAYMENT
        }
        if (hasOverlappingScopedIdentity(existing, incoming)) {
            return MatchKind.SAME_PAYMENT
        }
        if (existing.type == TransactionKind.REFUND || incoming.type == TransactionKind.REFUND) {
            return if (matchesDualPathRefund(existing, incoming)) MatchKind.SAME_PAYMENT else null
        }
        if (existing.type == TransactionKind.TRANSFER || incoming.type == TransactionKind.TRANSFER) {
            return null
        }

        val existingDir = if (existing.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
        val incomingDir = if (incoming.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
        val existingPayment = toConfirmedExternalPayment(existing, existingDir)

        // 1. Cross-app post-cashier dedup ({meituan/taobao/jd/pdd/douyin} <-> {wechat/alipay}).
        val existingIsBank = existing.capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
        val incomingIsBank = incoming.capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
        if (existing.type == TransactionKind.EXPENSE && incoming.type == TransactionKind.EXPENSE &&
            !existingIsBank && !incomingIsBank
        ) {
            val cross = CrossAppDedupCoordinator.evaluate(
                incoming = IncomingPostCashierDetection(
                    provider = incoming.capture.origin,
                    amountCents = incoming.amountCents,
                    occurredAtMs = incoming.occurredAtMs,
                    merchant = incoming.merchant,
                    direction = incomingDir,
                    isInternalWalletPayment = MeituanFamilySupport.hasMeituanInternalPaymentHint(incoming.capture.text),
                    discountCents = incoming.discountCents.coerceAtLeast(0L),
                ),
                recentExternalPayments = listOf(existingPayment),
            )
            if (cross is CrossAppDedupDecision.SuppressDuplicate) return MatchKind.SAME_PAYMENT
        }

        // 2. Bidirectional bank/wallet/SMS <-> screen-capture cross-source dedup & 30s forward discount reconciliation.
        val incomingPkg = incoming.capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
            .takeIf { incomingIsBank }
        val incomingHint = BankCardHintExtractor.extract(incoming.capture.text, originPackage = incomingPkg)
        val incomingBankId = incomingHint?.bankId
            ?: incomingPkg?.let(BankNotificationApp::byPackage)
                ?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
        val incomingExplicitTransfer = InternalTransferMatcher.detectExplicitLabel(
            "${incoming.merchant} ${incoming.capture.text}",
        ) != null
        val bankDecision = CrossAppDedupCoordinator.evaluateBankCrossSource(
            incomingIsBankNotification = incomingIsBank,
            incomingOrigin = incoming.capture.origin,
            incomingDirection = incomingDir,
            incomingAmountCents = incoming.amountCents,
            incomingOccurredAtMs = incoming.occurredAtMs,
            incomingMerchant = incoming.merchant,
            recentTransactions = listOf(existingPayment),
            incomingCardTail = incomingHint?.cardTail,
            incomingBankId = incomingBankId,
            incomingReceivedAtMs = incoming.capture.receivedAt,
            incomingDiscountCents = if (incomingDir == Direction.EXPENSE) incoming.discountCents.coerceAtLeast(0L) else 0L,
            incomingIsExplicitTransfer = incomingExplicitTransfer,
            incomingHasExplicitNonBankMethod = hasExplicitNonBankMethod(incoming),
        )
        if (bankDecision is BankCrossSourceDecision.MergeIntoExisting) return MatchKind.SAME_PAYMENT

        // 3. Same-channel exact duplicate detector.
        val existingBill = ExistingBill(
            id = 1L,
            source = existing.capture.source,
            origin = existing.capture.origin,
            text = "",
            amountCents = existing.amountCents,
            direction = existingDir,
            merchant = existing.merchant,
            occurredAt = existing.occurredAtMs,
            transactionId = existing.bill.transactionId,
            timeExplicit = existing.timeExplicit,
        )
        if (DuplicateDetector.find(incoming.capture, incoming.bill, listOf(existingBill)) is Duplicate.Exact) {
            return MatchKind.SAME_PAYMENT
        }

        // 4. Optional 5-minute opposite-leg internal transfer pair (pending only; never suppressed on dismiss).
        if (includeTransfer && existing.accountId != null && incoming.accountId != null &&
            existing.accountId != incoming.accountId && existingDir != incomingDir &&
            existing.amountCents == incoming.amountCents
        ) {
            val transfer = InternalTransferMatcher.evaluate(
                incoming = IncomingTransferLeg(
                    direction = incomingDir,
                    amountCents = incoming.amountCents,
                    accountId = incoming.accountId,
                    isLiabilityAccount = false,
                    occurredAtMs = incoming.occurredAtMs,
                    merchant = incoming.merchant,
                    rawText = incoming.capture.text,
                    origin = incoming.capture.origin,
                    discountCents = incoming.discountCents,
                ),
                recentLegs = listOf(
                    RecentTransferLeg(
                        txId = 1L,
                        direction = existingDir,
                        amountCents = existing.amountCents,
                        accountId = existing.accountId,
                        isLiabilityAccount = false,
                        occurredAtMs = existing.occurredAtMs,
                        merchant = existing.merchant,
                        note = existing.note,
                        origin = existing.capture.origin,
                        discountCents = existing.discountCents,
                    ),
                ),
            )
            if (transfer is TransferMatchDecision.MergeIntoTransfer) return MatchKind.TRANSFER_PAIR
        }

        return null
    }

    private fun hasOverlappingScopedIdentity(
        existing: PendingCaptureCandidate,
        incoming: PendingCaptureCandidate,
    ): Boolean {
        if (existing.identities.isEmpty() || incoming.identities.isEmpty()) return false
        if (TransactionIdentities.hasSameScopeConflict(existing.identities, incoming.identities)) return false
        return incoming.identities.any { inc ->
            val scopes = TransactionIdentities.lookupScopes(inc.scope)
            existing.identities.any { ex -> ex.value == inc.value && ex.scope in scopes }
        }
    }

    private fun matchesDualPathRefund(
        existing: PendingCaptureCandidate,
        incoming: PendingCaptureCandidate,
    ): Boolean {
        if (existing.type != TransactionKind.REFUND || incoming.type != TransactionKind.REFUND) return false
        if (existing.refundOfId == null || existing.refundOfId != incoming.refundOfId) return false
        if (!incoming.externalRefundId.isNullOrBlank() && incoming.externalRefundId == existing.externalRefundId) {
            return true
        }
        return existing.amountCents == incoming.amountCents &&
            existing.capture.origin != incoming.capture.origin &&
            (
                abs(incoming.occurredAtMs - existing.occurredAtMs) <= DUAL_PATH_REFUND_WINDOW_MS ||
                    abs(incoming.capture.receivedAt - existing.capture.receivedAt) <= DUAL_PATH_REFUND_WINDOW_MS
                )
    }

    private fun toConfirmedExternalPayment(
        existing: PendingCaptureCandidate,
        direction: Direction,
    ): ConfirmedExternalPayment {
        val isBank = existing.capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
        val pkg = existing.capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX).takeIf { isBank }
        val hintText = listOf(existing.accountName, existing.merchant, existing.note, existing.capture.text)
            .filter(String::isNotBlank)
            .joinToString("\n")
        val hint = BankCardHintExtractor.extract(hintText, originPackage = pkg)
        val bankId = hint?.bankId
            ?: pkg?.let(BankNotificationApp::byPackage)
                ?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
        val explicitNonBank = hasExplicitNonBankMethod(existing)
        val explicitTransfer = InternalTransferMatcher.detectExplicitLabel(
            "${existing.merchant} ${existing.note}",
        ) != null
        return ConfirmedExternalPayment(
            txId = 1L,
            provider = existing.capture.origin,
            amountCents = existing.amountCents,
            occurredAtMs = existing.occurredAtMs,
            merchant = existing.merchant,
            direction = direction,
            cardTail = hint?.cardTail,
            bankId = bankId,
            capturedAtMs = existing.capture.receivedAt,
            hasExplicitNonBankMethod = explicitNonBank,
            discountCents = existing.discountCents,
            isExplicitTransfer = explicitTransfer,
        )
    }

    private fun hasExplicitNonBankMethod(candidate: PendingCaptureCandidate): Boolean =
        SubChannelResolver.hasExplicitNonBankMethod(
            rawText = candidate.capture.text,
            accountName = candidate.accountName,
            accountNote = candidate.note,
        )

    companion object {
        const val DISMISSED_TTL_MS: Long = CrossAppDedupCoordinator.CROSS_APP_DEDUP_WINDOW_MS
        private const val RECENT_COMMIT_RACE_TTL_MS: Long = 15_000L
        private const val DUAL_PATH_REFUND_WINDOW_MS: Long = 10L * 60L * 1_000L
        private const val MAX_PENDING_ENTRIES: Int = 16
        private const val MAX_DISMISSED_ENTRIES: Int = 32
        private const val MAX_RECENT_COMMITTED: Int = 16
    }
}

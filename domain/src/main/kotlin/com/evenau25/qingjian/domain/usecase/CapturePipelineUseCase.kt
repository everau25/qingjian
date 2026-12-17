/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CrossAppDedupDecision
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Duplicate
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.TransactionRejection
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toTransactionSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner

/**
 * Pure-JVM implementation of [CaptureLedgerPort]:
 * - Phase 1 (`prepareCandidate`): read-only dedup ([DuplicateDetector] + scoped identities +
 *   [CrossAppDedupCoordinator] merchant enrichment + [TransactionRejection] + refund delta calculation),
 *   returning a [PendingCaptureCandidate] without writing to `transactions`.
 * - Phase 2 (`commitCandidate`): atomic transaction re-checking dedup under DB lock, inserting
 *   `EXPENSE`/`INCOME` or linked `REFUND` (`refundOfId`), updating account balances, and recording
 *   non-conflicting identities + `capture_events`.
 * - `dismissCandidate` & `undoTransaction`: clean overlay dismissal and atomic Live Update undo.
 */
class CapturePipelineUseCase(
    private val txRunner: TransactionRunner,
    private val ledgerRepo: LedgerRepositoryPort,
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val channelDefaultRepo: ChannelDefaultRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val captureEventRepo: CaptureEventRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val clock: ClockPort = SystemClockPort,
) : CaptureLedgerPort {

    override suspend fun hasCaptureEvent(eventKey: String): Boolean =
        captureEventRepo.exists(eventKey)

    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) {
        captureEventRepo.remember(eventKey, receivedAtMs)
    }

    override suspend fun findSummary(transactionId: Long): CapturedTxSummary? {
        val tx = txRepo.getById(transactionId) ?: return null
        return CapturePipelineSupport.buildSummary(tx, categoryRepo, accountRepo)
    }

    override suspend fun findByScopedIdentity(capture: Capture, bill: ParsedBill): CapturedTxSummary? {
        val identities = TransactionIdentities.from(capture, bill)
        val matched = CapturePipelineSupport.findExistingByScopedIdentity(identities, identityRepo, txRepo)
            ?: return null
        return CapturePipelineSupport.buildSummary(matched, categoryRepo, accountRepo)
    }

    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome {
        if (eventKey != null && captureEventRepo.exists(eventKey)) {
            return CapturePrepOutcome.Ignored
        }
        val refund = bill.refund
        if (refund == null) {
            val rejectReason = TransactionRejection.reason(
                raw = capture.text,
                manualCapture = capture.source == Source.IMAGE,
            )
            if (rejectReason != null) {
                return CapturePrepOutcome.Skipped(rejectReason)
            }
        }

        val identities = TransactionIdentities.from(capture, bill)
        if (refund != null) {
            return prepareRefundCandidate(capture, bill, refund, identities, eventKey, requireReview)
        }

        val amountCents = bill.amountCents
        val direction = bill.direction
        if (amountCents == null || amountCents !in 1L..Money.MAX_CENTS || direction == null) {
            return CapturePrepOutcome.Skipped(bill.reason.ifBlank { "未识别到有效金额" })
        }

        CapturePipelineSupport.findExistingByScopedIdentity(identities, identityRepo, txRepo)?.let { existing ->
            return CapturePrepOutcome.DuplicateSkipped(
                CapturePipelineSupport.buildSummary(existing, categoryRepo, accountRepo),
            )
        }

        val recentTxs = loadRecentTransactions(capture, bill)
        when (val cross = CapturePipelineSupport.evaluateCrossAppDedup(capture, bill, amountCents, direction, recentTxs)) {
            is CrossAppDedupDecision.SuppressDuplicate -> {
                val enriched = applyMerchantEnrichment(cross.existingTxId, cross.enrichedMerchantIfBetter)
                if (eventKey != null) {
                    captureEventRepo.remember(eventKey, capture.receivedAt)
                }
                val summary = findSummary(cross.existingTxId)
                    ?: return CapturePrepOutcome.Skipped("重复账单已被删除")
                return CapturePrepOutcome.DuplicateSkipped(summary, enrichedMerchant = enriched)
            }
            CrossAppDedupDecision.AllowNew -> Unit
        }

        val duplicate = DuplicateDetector.find(capture, bill, CapturePipelineSupport.toExistingBills(recentTxs))
        val possibleDupId = when (duplicate) {
            is Duplicate.Exact -> {
                val summary = findSummary(duplicate.id)
                return if (summary != null) {
                    CapturePrepOutcome.DuplicateSkipped(summary)
                } else {
                    CapturePrepOutcome.Skipped("检测到重复账单")
                }
            }
            is Duplicate.Possible -> duplicate.id
            Duplicate.None -> null
        }

        val ledger = ledgerRepo.getDefault() ?: ledgerRepo.getAll().firstOrNull()
            ?: return CapturePrepOutcome.Skipped("未找到默认账本")
        val txKind = if (direction == Direction.INCOME) TransactionKind.INCOME else TransactionKind.EXPENSE
        val category = resolveCategory(direction, bill.category)
        val channelAccount = AccountChannelResolver.resolve(
            origin = capture.origin,
            rawText = capture.text,
            channelDefaultRepo = channelDefaultRepo,
            accountRepo = accountRepo,
        )
        val reviewState = if (requireReview || !bill.reliable || possibleDupId != null) {
            TransactionReviewState.REVIEW
        } else {
            TransactionReviewState.POSTED
        }

        return CapturePrepOutcome.Ready(
            PendingCaptureCandidate(
                eventKey = eventKey,
                capture = capture,
                bill = bill,
                ledgerId = ledger.id,
                type = txKind,
                amountCents = amountCents,
                categoryId = category?.id,
                categoryName = category?.name ?: bill.category.ifBlank { "其他" },
                accountId = channelAccount.account?.id,
                accountName = channelAccount.account?.name.orEmpty(),
                merchant = bill.merchant.trim(),
                note = "",
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = reviewState,
                duplicateOfId = possibleDupId,
                identities = identities,
                providerChannel = channelAccount.channel,
            ),
        )
    }

    override suspend fun commitCandidate(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
    ): CaptureIngestResult = txRunner.inTransaction {
        if (candidate.eventKey != null && captureEventRepo.exists(candidate.eventKey)) {
            return@inTransaction CaptureIngestResult.Skipped("识别事件已处理")
        }

        val isRefund = candidate.refundOfId != null
        if (isRefund) {
            val orig = txRepo.getById(candidate.refundOfId!!)
                ?: return@inTransaction CaptureIngestResult.Skipped("原支出账单已不存在")
            val existingRefunds = txRepo.getLinkedRefunds(orig.id)
            if (candidate.externalRefundId != null &&
                existingRefunds.any { it.externalRefundId == candidate.externalRefundId }
            ) {
                candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
                return@inTransaction CaptureIngestResult.DuplicateSkipped(
                    CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                )
            }
            val existingSum = existingRefunds.sumOf { it.amountCents }
            val refundAmount = overrides?.amountCents ?: candidate.amountCents
            if (refundAmount <= 0L || existingSum + refundAmount > orig.amountCents) {
                return@inTransaction CaptureIngestResult.DuplicateSkipped(
                    CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                )
            }
        } else {
            CapturePipelineSupport.findExistingByScopedIdentity(candidate.identities, identityRepo, txRepo)
                ?.let { existing ->
                    CapturePipelineSupport.mergeIdentitiesSafely(existing.id, candidate.identities, identityRepo)
                    candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
                    return@inTransaction CaptureIngestResult.DuplicateSkipped(
                        CapturePipelineSupport.buildSummary(existing, categoryRepo, accountRepo),
                    )
                }

            val recentTxs = loadRecentTransactions(candidate.capture, candidate.bill)
            val effectiveAmount = overrides?.amountCents ?: candidate.amountCents
            val effectiveType = overrides?.type ?: candidate.type
            val effectiveDir = if (effectiveType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE

            when (val cross = CapturePipelineSupport.evaluateCrossAppDedup(
                candidate.capture,
                candidate.bill,
                effectiveAmount,
                effectiveDir,
                recentTxs,
            )) {
                is CrossAppDedupDecision.SuppressDuplicate -> {
                    val enriched = applyMerchantEnrichment(cross.existingTxId, cross.enrichedMerchantIfBetter)
                    candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
                    val summary = findSummary(cross.existingTxId)
                        ?: return@inTransaction CaptureIngestResult.Skipped("重复账单已被删除")
                    return@inTransaction CaptureIngestResult.DuplicateSkipped(summary, enrichedMerchant = enriched)
                }
                CrossAppDedupDecision.AllowNew -> Unit
            }

            val duplicate = DuplicateDetector.find(
                candidate.capture,
                candidate.bill,
                CapturePipelineSupport.toExistingBills(recentTxs),
            )
            if (duplicate is Duplicate.Exact) {
                CapturePipelineSupport.mergeIdentitiesSafely(duplicate.id, candidate.identities, identityRepo)
                candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
                val summary = findSummary(duplicate.id)
                    ?: return@inTransaction CaptureIngestResult.Skipped("重复账单已被删除")
                return@inTransaction CaptureIngestResult.DuplicateSkipped(summary)
            }
        }

        val finalType = if (isRefund) TransactionKind.REFUND else (overrides?.type ?: candidate.type)
        val finalAmount = overrides?.amountCents ?: candidate.amountCents
        val finalCategoryId = overrides?.categoryId ?: candidate.categoryId
        val finalAccountId = overrides?.accountId ?: candidate.accountId
        val finalMerchant = (overrides?.merchant ?: candidate.merchant).trim()
        val finalNote = (overrides?.note ?: candidate.note).trim()
        val finalReviewState = if (overrides != null && overrides.confirmPosted) {
            TransactionReviewState.POSTED
        } else {
            candidate.reviewState
        }

        val saved = commitTransaction.addInTransaction(
            TransactionDraft(
                ledgerId = candidate.ledgerId,
                type = finalType,
                amountCents = finalAmount,
                categoryId = finalCategoryId,
                accountId = finalAccountId,
                refundOfId = candidate.refundOfId,
                merchant = finalMerchant,
                note = finalNote,
                occurredAtMs = candidate.occurredAtMs,
                timeExplicit = candidate.timeExplicit,
                source = candidate.capture.source.toTransactionSource(),
                origin = candidate.capture.origin,
                externalTxId = candidate.bill.transactionId,
                externalRefundId = candidate.externalRefundId,
                reviewState = finalReviewState,
                duplicateOfId = candidate.duplicateOfId,
                identities = if (isRefund) emptyList() else candidate.identities,
            ),
        )
        candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
        CaptureIngestResult.Saved(
            summary = CapturePipelineSupport.buildSummary(saved, categoryRepo, accountRepo),
            isRefundDelta = isRefund,
        )
    }

    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) {
        if (!eventKey.isNullOrBlank()) {
            captureEventRepo.remember(eventKey, receivedAtMs)
        }
    }

    override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean =
        commitTransaction.undo(transactionId = transactionId, expectedUid = expectedUid, cascadeRefunds = false)

    private suspend fun prepareRefundCandidate(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        identities: List<TransactionIdentity>,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome {
        if (refund.originalAmountCents !in 1L..Money.MAX_CENTS ||
            refund.refundedCents !in 1L..refund.originalAmountCents
        ) {
            return CapturePrepOutcome.Skipped("退款金额数据无效")
        }
        val orig = CapturePipelineSupport.findOriginalExpenseForRefund(
            capture = capture,
            bill = bill,
            refund = refund,
            identities = identities,
            identityRepo = identityRepo,
            txRepo = txRepo,
        ) ?: return CapturePrepOutcome.Skipped("未找到对应的原支出账单")
        val existingRefunds = txRepo.getLinkedRefunds(orig.id)
        val existingSum = existingRefunds.sumOf { it.amountCents }

        val delta = when (refund.mode) {
            "single" -> {
                if (refund.refundId != null && existingRefunds.any { it.externalRefundId == refund.refundId }) {
                    return CapturePrepOutcome.DuplicateSkipped(
                        CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                    )
                }
                refund.refundedCents
            }
            else -> {
                val computed = refund.refundedCents - existingSum
                if (computed <= 0L) {
                    return CapturePrepOutcome.DuplicateSkipped(
                        CapturePipelineSupport.buildSummary(orig, categoryRepo, accountRepo),
                    )
                }
                computed
            }
        }
        if (existingSum + delta > orig.amountCents) {
            return CapturePrepOutcome.Skipped("累计退款超过原支出金额")
        }

        val catName = orig.categoryId?.let { categoryRepo.getById(it)?.name } ?: "其他"
        val accName = orig.accountId?.let { accountRepo.getById(it)?.name }.orEmpty()
        return CapturePrepOutcome.Ready(
            PendingCaptureCandidate(
                eventKey = eventKey,
                capture = capture,
                bill = bill,
                ledgerId = orig.ledgerId,
                type = TransactionKind.REFUND,
                amountCents = delta,
                categoryId = orig.categoryId,
                categoryName = catName,
                accountId = orig.accountId,
                accountName = accName,
                merchant = bill.merchant.ifBlank { orig.merchant },
                note = "自动关联退款",
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = if (requireReview) TransactionReviewState.REVIEW else TransactionReviewState.POSTED,
                refundOfId = orig.id,
                refundDeltaCents = delta,
                externalRefundId = refund.refundId,
                identities = identities,
                providerChannel = refund.provider,
            ),
        )
    }

    private suspend fun loadRecentTransactions(capture: Capture, bill: ParsedBill): List<Transaction> {
        val anchor = minOf(capture.receivedAt, bill.occurredAt)
        val sinceMs = (anchor - CapturePipelineSupport.RECENT_DEDUP_LOOKBACK_MS).coerceAtLeast(0L)
        return txRepo.getRecent(sinceMs = sinceMs, limit = 200)
    }

    private suspend fun applyMerchantEnrichment(txId: Long, enrichedMerchant: String?): String? {
        if (enrichedMerchant.isNullOrBlank()) return null
        txRepo.updateMerchant(txId, enrichedMerchant, clock.nowMillis())
        return enrichedMerchant
    }

    private suspend fun resolveCategory(direction: Direction, categoryName: String) =
        categoryName.trim().takeIf { it.isNotEmpty() }?.let {
            categoryRepo.findByDirectionAndName(direction, it)
        } ?: categoryRepo.getFallbackCategory(direction)
}

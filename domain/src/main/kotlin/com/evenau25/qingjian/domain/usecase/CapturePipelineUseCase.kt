/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionRejection
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toTransactionSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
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
import com.evenau25.qingjian.domain.port.MerchantRuleRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.SystemClockPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.port.TrashedTransactionRepositoryPort

/**
 * Pure-JVM implementation of [CaptureLedgerPort]:
 * - Phase 1 (`prepareCandidate`): read-only dedup ([CaptureDedupResolver] + scoped identities +
 *   cross-app/bank enrichment + [TransactionRejection] + refund delta calculation),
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
    private val merchantRuleRepo: MerchantRuleRepositoryPort? = null,
    private val trashRepo: TrashedTransactionRepositoryPort? = null,
    private val captureGenerationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
) : CaptureLedgerPort {

    private val merchantSupport = CaptureMerchantSupport(accountRepo, categoryRepo, clock, merchantRuleRepo)

    private val dedupResolver = CaptureDedupResolver(
        txRunner, accountRepo, categoryRepo, channelDefaultRepo,
        txRepo, identityRepo, captureEventRepo, commitTransaction, clock,
    )

    private val fullEditCommitter = FullEditCaptureCommitter(
        txRunner, accountRepo, txRepo, identityRepo, captureEventRepo, commitTransaction,
        dedupResolver, merchantSupport, clock, captureGenerationPort,
    )

    fun clearInMemoryDedupCaches() = dedupResolver.clearInMemoryCaches()

    override suspend fun hasCaptureEvent(eventKey: String): Boolean =
        captureEventRepo.exists(eventKey)

    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) {
        captureEventRepo.remember(eventKey, receivedAtMs)
    }

    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long, expectedGeneration: Long) {
        txRunner.inTransaction {
            if (!captureGenerationPort.isGenerationStale(expectedGeneration)) {
                captureEventRepo.remember(eventKey, receivedAtMs)
            }
        }
    }

    override suspend fun findSummary(transactionId: Long): CapturedTxSummary? =
        dedupResolver.findSummary(transactionId)

    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome = prepareCandidate(
        capture, bill, eventKey, requireReview, captureGenerationPort.currentGeneration(),
    )

    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
        expectedGeneration: Long,
    ): CapturePrepOutcome {
        if (captureGenerationPort.isGenerationStale(expectedGeneration)) {
            return CapturePrepOutcome.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
        }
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
            val refundOutcome = CapturePipelineSupport.prepareRefundCandidate(
                capture, bill, refund, identities, eventKey, requireReview,
                identityRepo, txRepo, categoryRepo, accountRepo, channelDefaultRepo, captureEventRepo,
                runFencedWriteInTx = { write ->
                    txRunner.inTransaction {
                        if (captureGenerationPort.isGenerationStale(expectedGeneration)) false else { write(); true }
                    }
                },
            )
            return if (refundOutcome is CapturePrepOutcome.Ready) {
                refundOutcome.copy(candidate = refundOutcome.candidate.copy(captureGeneration = expectedGeneration))
            } else {
                refundOutcome
            }
        }

        val amountCents = bill.amountCents
        val direction = bill.direction
        if (amountCents == null || amountCents !in 1L..Money.MAX_CENTS || direction == null) {
            return CapturePrepOutcome.Skipped(bill.reason.ifBlank { "未识别到有效金额" })
        }

        val preDedup = when (
            val check = dedupResolver.checkPreAccountDedup(
                capture = capture,
                bill = bill,
                amountCents = amountCents,
                direction = direction,
                identities = identities,
                eventKey = eventKey,
                alreadyInTransaction = false,
                persistSimpleDuplicateSideEffects = false,
                exactDupMissingSummaryReason = "检测到重复账单",
                beforeWriteInTx = { !captureGenerationPort.isGenerationStale(expectedGeneration) },
            )
        ) {
            is DedupCheckResult.Duplicate -> return check.toPrepOutcome()
            is DedupCheckResult.Skipped -> return CapturePrepOutcome.Skipped(check.reason)
            is DedupCheckResult.Continue -> check
        }

        val ledger = ledgerRepo.getDefault() ?: ledgerRepo.getAll().firstOrNull()
            ?: return CapturePrepOutcome.Skipped("未找到默认账本")
        val txKind = if (direction == Direction.INCOME) TransactionKind.INCOME else TransactionKind.EXPENSE
        val channelAccount = AccountChannelResolver.resolve(
            origin = capture.origin,
            rawText = capture.text,
            channelDefaultRepo = channelDefaultRepo,
            accountRepo = accountRepo,
        )
        val learnedMatch = merchantSupport.resolveMerchantRule(direction, bill.merchant)
        val category = learnedMatch?.categoryId
            ?.let { categoryRepo.getById(it) }
            ?.takeUnless { it.isArchived || it.direction != direction }
            ?: merchantSupport.resolveCategory(direction, bill.category)
        // Explicit 4-digit bank card tail & explicit sub-channel ALWAYS take precedence over merchant memory.
        val resolvedAccount = if (!channelAccount.matchedByCardTail && !channelAccount.isSpecificBankCard) {
            learnedMatch?.accountId
                ?.let { accountRepo.getById(it) }
                ?.takeUnless { it.isArchived }
                ?: channelAccount.account
        } else {
            channelAccount.account
        }

        val transferHintLabel = when (
            val transfer = dedupResolver.evaluateAndMergeTransfer(
                capture = capture,
                bill = bill,
                amountCents = amountCents,
                direction = direction,
                resolvedAccount = resolvedAccount,
                recentTxs = preDedup.recentTxs,
                identities = identities,
                eventKey = eventKey,
                alreadyInTransaction = false,
                beforeWriteInTx = { !captureGenerationPort.isGenerationStale(expectedGeneration) },
            )
        ) {
            is TransferCheckResult.Merged -> return CapturePrepOutcome.DuplicateSkipped(
                existing = transfer.existing,
                mergedAsTransfer = true,
            )
            is TransferCheckResult.Skipped -> return CapturePrepOutcome.Skipped(transfer.reason)
            is TransferCheckResult.NotMerged -> transfer.singleLegHintLabel
        }

        val possibleDupId = preDedup.possibleDuplicateId
        val reviewState = if (requireReview || !bill.reliable || possibleDupId != null || transferHintLabel != null) {
            TransactionReviewState.REVIEW
        } else {
            TransactionReviewState.POSTED
        }

        val autoNote = listOfNotNull(
            channelAccount.unmatchedCardTail?.let { "尾号$it" },
            transferHintLabel?.let { "疑似$it" },
        ).joinToString(" · ")

        val candidateDiscount = if (txKind == TransactionKind.EXPENSE) {
            bill.discountCents.coerceIn(0L, (Money.MAX_CENTS - amountCents).coerceAtLeast(0L))
        } else {
            0L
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
                accountId = resolvedAccount?.id,
                accountName = resolvedAccount?.name.orEmpty(),
                merchant = bill.merchant.trim(),
                note = autoNote,
                occurredAtMs = bill.occurredAt,
                timeExplicit = bill.timeExplicit,
                reviewState = reviewState,
                duplicateOfId = possibleDupId,
                identities = identities,
                discountCents = candidateDiscount,
                captureGeneration = expectedGeneration,
            ),
        )
    }

    override suspend fun commitCandidate(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
    ): CaptureIngestResult = txRunner.inTransaction {
        if (captureGenerationPort.isGenerationStale(candidate.captureGeneration)) {
            return@inTransaction CaptureIngestResult.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
        }
        if (candidate.eventKey != null && captureEventRepo.exists(candidate.eventKey)) {
            return@inTransaction CaptureIngestResult.Skipped("识别事件已处理")
        }

        val isRefund = candidate.refundOfId != null
        var resolvedRefundAmount = overrides?.amountCents ?: candidate.amountCents
        var refundParentIsReview = false
        var refundOriginalCategoryId: Long? = null
        var resolvedDuplicateOfId = candidate.duplicateOfId
        if (isRefund) {
            val refundDecision = CapturePipelineSupport.resolveRefundCommitInTx(
                candidate = candidate,
                overrides = overrides,
                txRepo = txRepo,
                categoryRepo = categoryRepo,
                accountRepo = accountRepo,
                captureEventRepo = captureEventRepo,
            )
            when (refundDecision) {
                is RefundCommitDecision.EarlyReturn -> return@inTransaction refundDecision.result
                is RefundCommitDecision.Proceed -> {
                    resolvedRefundAmount = refundDecision.amountCents
                    refundParentIsReview = refundDecision.parentIsReview
                    refundOriginalCategoryId = refundDecision.originalCategoryId
                }
            }
        } else {
            val effectiveAmount = overrides?.amountCents ?: candidate.amountCents
            val effectiveType = overrides?.type ?: candidate.type
            if (effectiveType == TransactionKind.EXPENSE || effectiveType == TransactionKind.INCOME) {
                val effectiveDir = if (effectiveType == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                val effectiveMerchant = (overrides?.merchant ?: candidate.merchant).trim()
                val effectiveDiscount = if (effectiveType == TransactionKind.EXPENSE) {
                    (overrides?.discountCents ?: candidate.discountCents)
                        .coerceIn(0L, (Money.MAX_CENTS - effectiveAmount).coerceAtLeast(0L))
                } else {
                    0L
                }
                val effectiveBill = candidate.bill.copy(
                    amountCents = effectiveAmount,
                    direction = effectiveDir,
                    merchant = effectiveMerchant,
                    discountCents = effectiveDiscount,
                )

                val preDedup = when (
                    val check = dedupResolver.checkPreAccountDedup(
                        capture = candidate.capture,
                        bill = effectiveBill,
                        amountCents = effectiveAmount,
                        direction = effectiveDir,
                        identities = candidate.identities,
                        eventKey = candidate.eventKey,
                        alreadyInTransaction = true,
                        persistSimpleDuplicateSideEffects = true,
                        exactDupMissingSummaryReason = "重复账单已被删除",
                    )
                ) {
                    is DedupCheckResult.Duplicate -> return@inTransaction check.toIngestResult()
                    is DedupCheckResult.Skipped -> return@inTransaction CaptureIngestResult.Skipped(check.reason)
                    is DedupCheckResult.Continue -> check
                }
                resolvedDuplicateOfId = preDedup.possibleDuplicateId

                val resolvedAcc = (overrides?.accountId ?: candidate.accountId)?.let { accountRepo.getById(it) }
                when (
                    val transfer = dedupResolver.evaluateAndMergeTransfer(
                        capture = candidate.capture,
                        bill = effectiveBill,
                        amountCents = effectiveAmount,
                        direction = effectiveDir,
                        resolvedAccount = resolvedAcc,
                        recentTxs = preDedup.recentTxs,
                        identities = candidate.identities,
                        eventKey = candidate.eventKey,
                        alreadyInTransaction = true,
                    )
                ) {
                    is TransferCheckResult.Merged -> return@inTransaction CaptureIngestResult.DuplicateSkipped(
                        existing = transfer.existing,
                        mergedAsTransfer = true,
                    )
                    is TransferCheckResult.Skipped -> return@inTransaction CaptureIngestResult.Skipped(transfer.reason)
                    is TransferCheckResult.NotMerged -> Unit
                }
            }
        }

        val finalType = if (isRefund) TransactionKind.REFUND else (overrides?.type ?: candidate.type)
        val finalAmount = if (isRefund) resolvedRefundAmount else (overrides?.amountCents ?: candidate.amountCents)
        val finalDiscount = if (finalType == TransactionKind.EXPENSE) {
            (overrides?.discountCents ?: candidate.discountCents)
                .coerceIn(0L, (Money.MAX_CENTS - finalAmount).coerceAtLeast(0L))
        } else {
            0L
        }
        val finalMerchant = (overrides?.merchant ?: candidate.merchant).trim()
        val finalCategoryId = merchantSupport.resolveCommitCategoryId(
            finalType = finalType,
            candidate = candidate,
            overrides = overrides,
            finalMerchant = finalMerchant,
            fallbackSameTypeCategoryId = refundOriginalCategoryId,
        )
        val finalAccountId = overrides?.accountId ?: candidate.accountId
        val finalNote = (overrides?.note ?: candidate.note).trim()
        val finalReviewState = when {
            refundParentIsReview -> TransactionReviewState.REVIEW
            overrides != null && overrides.confirmPosted -> TransactionReviewState.POSTED
            else -> candidate.reviewState
        }

        val isExplicitNonBank = !isRefund && CaptureDedupMarkerSupport.isExplicitNonBankCapture(
            finalType, candidate.capture.origin, candidate.capture.text,
        )
        val persistedIdentities = if (isRefund) {
            emptyList()
        } else {
            CaptureDedupMarkerSupport.withInternalMarkers(candidate.identities, explicitNonBank = isExplicitNonBank)
        }

        val saved = commitTransaction.addInTransaction(
            TransactionDraft(
                ledgerId = candidate.ledgerId,
                type = finalType,
                amountCents = finalAmount,
                discountCents = finalDiscount,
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
                duplicateOfId = resolvedDuplicateOfId,
                identities = persistedIdentities,
            ),
        )
        if (isExplicitNonBank) {
            dedupResolver.markExplicitWalletBalanceTx(saved.id)
        }
        candidate.eventKey?.let { captureEventRepo.remember(it, candidate.capture.receivedAt) }
        merchantSupport.maybeLearnFromOverrides(
            isRefund = isRefund,
            finalType = finalType,
            finalMerchant = finalMerchant,
            finalCategoryId = finalCategoryId,
            finalAccountId = finalAccountId,
            candidate = candidate,
            overrides = overrides,
        )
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

    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long, expectedGeneration: Long) {
        if (!eventKey.isNullOrBlank()) {
            rememberCaptureEvent(eventKey, receivedAtMs, expectedGeneration)
        }
    }

    override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean =
        txRunner.inTransaction {
            undoTransactionToTrashInTx(
                transactionId = transactionId,
                expectedUid = expectedUid,
                nowMs = clock.nowMillis(),
                ledgerRepo = ledgerRepo,
                accountRepo = accountRepo,
                categoryRepo = categoryRepo,
                txRepo = txRepo,
                identityRepo = identityRepo,
                trashRepo = trashRepo,
                commitTransaction = commitTransaction,
            )
        }

    /** Atomically commits or reconciles an overlay full-edit handoff inside a single DB transaction. */
    suspend fun commitFullEditHandoff(
        draft: TransactionDraft,
        context: FullEditCaptureContext,
    ): FullEditCommitOutcome = fullEditCommitter.commitFullEditHandoff(draft, context)

    /** Absorbs an attached `samePayment` follow-up onto a full-edit saved transaction without double-booking. */
    suspend fun absorbFullEditFollowUp(
        savedTxId: Long,
        context: FullEditCaptureContext,
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
    ): FullEditFollowUpResult? = fullEditCommitter.absorbFullEditFollowUp(
        savedTxId = savedTxId,
        context = context,
        capture = capture,
        bill = bill,
        eventKey = eventKey,
    )

    /** Silently records a user override for a concrete non-generic merchant without overwriting manual rules. */
    suspend fun learnMerchantPreference(
        direction: Direction,
        merchant: String,
        categoryId: Long?,
        accountId: Long?,
    ) {
        merchantSupport.learnMerchantPreference(
            direction = direction,
            merchant = merchant,
            categoryId = categoryId,
            accountId = accountId,
        )
    }
}

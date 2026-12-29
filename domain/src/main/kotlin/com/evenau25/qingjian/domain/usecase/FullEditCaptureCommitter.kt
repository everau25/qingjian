/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.BankCrossSourceDecision
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ConfirmedExternalPayment
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.CrossAppDedupDecision
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Duplicate
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.InternalTransferMatcher
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.toTransactionSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.util.runSuspendCatching

/** Provenance & user-edit flags carried from overlay "完整编辑" into atomic DB commit/reconciliation. */
data class FullEditCaptureContext(
    val originCandidate: PendingCaptureCandidate,
    val userEditedAmount: Boolean = false,
    val userEditedAccount: Boolean = false,
    val userEditedMerchant: Boolean = false,
    val userEditedType: Boolean = false,
    val userEditedTime: Boolean = false,
)

/** Outcome of committing an overlay full-edit handoff atomically inside a DB transaction. */
data class FullEditCommitOutcome(
    val transaction: Transaction,
    val reconciledExistingTxId: Long? = null,
    val mergedExistingWasBankTier: Boolean = false,
)

/** Outcome of absorbing an already-attached `samePayment` follow-up onto a full-edit saved transaction. */
data class FullEditFollowUpResult(
    val transaction: Transaction,
    val upgradedAccountName: String? = null,
    val enrichedMerchant: String? = null,
    val correctedAmountCents: Long? = null,
    val enrichedDiscountCents: Long? = null,
    val bankConfirmed: Boolean = false,
)

/**
 * Pure-JVM atomic DB committer & cross-source reconciler for overlay -> full-edit handoff saves.
 * Reconciles concurrent persisted bank/wallet/cross-app captures in-place instead of double-booking,
 * while strictly enforcing A04 bank-tier confirmation gating and A07 bidirectional non-bank guards.
 */
internal class FullEditCaptureCommitter(
    private val txRunner: TransactionRunner,
    private val accountRepo: AccountRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val captureEventRepo: CaptureEventRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val dedupResolver: CaptureDedupResolver,
    private val merchantSupport: CaptureMerchantSupport,
    private val clock: ClockPort,
) {
    private data class ExistingMatch(val tx: Transaction, val forwardDiscountActualCents: Long? = null, val forwardDiscountCents: Long? = null)
    private data class DedupLookupContext(val accountsById: Map<Long, Account>, val bankConfirmedIds: Set<Long>, val explicitWalletIds: Set<Long>)

    suspend fun commitFullEditHandoff(
        draft: TransactionDraft,
        context: FullEditCaptureContext,
    ): FullEditCommitOutcome {
        val origin = context.originCandidate
        val outcome = txRunner.inTransaction {
            val match = findMatchingExistingInTx(draft, context)
            if (match != null) {
                reconcileExistingInTx(draft, context, match)
            } else {
                val effectiveOrigin = draft.origin.ifBlank { origin.capture.origin }
                val isExplicitNonBank = CaptureDedupMarkerSupport.isExplicitNonBankCapture(
                    draft.type, effectiveOrigin, origin.capture.text,
                )
                val persistedIds = if (draft.type == TransactionKind.REFUND) {
                    emptyList()
                } else {
                    CaptureDedupMarkerSupport.withInternalMarkers(
                        draft.identities + origin.identities, explicitNonBank = isExplicitNonBank,
                    )
                }
                val effectiveDraft = draft.copy(
                    source = if (draft.source == TransactionSource.MANUAL) origin.capture.source.toTransactionSource() else draft.source,
                    origin = effectiveOrigin,
                    externalTxId = draft.externalTxId ?: origin.bill.transactionId,
                    externalRefundId = if (draft.type == TransactionKind.REFUND) draft.externalRefundId ?: origin.externalRefundId else null,
                    identities = persistedIds,
                )
                val saved = commitTransaction.addInTransaction(effectiveDraft)
                if (isExplicitNonBank) dedupResolver.markExplicitWalletBalanceTx(saved.id)
                origin.eventKey?.let { captureEventRepo.remember(it, origin.capture.receivedAt) }
                FullEditCommitOutcome(transaction = saved)
            }
        }
        val saved = outcome.transaction
        val learnedCatId = saved.categoryId
        if (learnedCatId != null && (saved.type == TransactionKind.EXPENSE || saved.type == TransactionKind.INCOME) &&
            saved.merchant.isNotBlank() && (learnedCatId != origin.categoryId || saved.type != origin.type)
        ) {
            val dir = if (saved.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
            runSuspendCatching { merchantSupport.learnMerchantPreference(dir, saved.merchant, learnedCatId, accountId = null) }
        }
        return outcome
    }

    /**
     * Absorbs a follow-up that ALREADY matched `context.originCandidate` as `samePayment` during the
     * active overlay/full-edit reservation, without clobbering user edits or violating A04 gating.
     */
    suspend fun absorbFullEditFollowUp(
        savedTxId: Long,
        context: FullEditCaptureContext,
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
    ): FullEditFollowUpResult? = txRunner.inTransaction {
        val existing = txRepo.getById(savedTxId) ?: return@inTransaction null
        val markers = dedupResolver.loadPersistedMarkers(listOf(existing))
        val alreadyConfirmedBefore = markers.bankConfirmedIds
        val explicitWalletIds = markers.explicitNonBankIds
        val accountsById = accountRepo.getAll(includeArchived = true).associateBy { it.id }

        val incomingIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(capture.origin)
        val bankConfirmed = incomingIsBankTier || CrossAppDedupCoordinator.isBankTierOrigin(existing.origin)
        val markExplicitNonBank = !bankConfirmed && existing.id !in alreadyConfirmedBefore &&
            CaptureDedupMarkerSupport.isExplicitNonBankCapture(existing.type, capture.origin, capture.text)

        val (correctedAmountCents, newDiscountCents) = resolveFollowUpDiscountAdjustment(
            existing, context, capture, bill, accountsById, alreadyConfirmedBefore, explicitWalletIds,
        )

        val mergedIds = CaptureDedupMarkerSupport.withInternalMarkers(
            TransactionIdentities.from(capture, bill), bankConfirmed, markExplicitNonBank,
        )
        CapturePipelineSupport.mergeIdentitiesSafely(existing.id, mergedIds, identityRepo)
        if (bankConfirmed) dedupResolver.markBankConfirmedTx(existing.id)
        else if (markExplicitNonBank) dedupResolver.markExplicitWalletBalanceTx(existing.id)

        val enrichedMerchant = if (!context.userEditedMerchant && existing.type != TransactionKind.TRANSFER &&
            CrossAppDedupCoordinator.isGenericExternalMerchant(existing.merchant) &&
            !CrossAppDedupCoordinator.isGenericExternalMerchant(bill.merchant) && bill.merchant.trim().length >= 2
        ) {
            val clean = bill.merchant.trim()
            txRepo.updateMerchant(existing.id, clean, clock.nowMillis())
            clean
        } else {
            null
        }

        val canUpgradeAccount = !context.userEditedAccount && incomingIsBankTier &&
            (existing.type == TransactionKind.EXPENSE || existing.type == TransactionKind.INCOME)
        val upgradedAccountName = if (canUpgradeAccount || correctedAmountCents != null ||
            (newDiscountCents != null && newDiscountCents != existing.discountCents)
        ) {
            dedupResolver.mergeMutator.applyEnrichmentInTx(
                existing.id, capture, canUpgradeAccount, correctedAmountCents, newDiscountCents,
            )
        } else {
            null
        }

        eventKey?.let { captureEventRepo.remember(it, capture.receivedAt) }
        val latest = txRepo.getById(existing.id) ?: existing
        FullEditFollowUpResult(
            transaction = latest, upgradedAccountName = upgradedAccountName, enrichedMerchant = enrichedMerchant,
            correctedAmountCents = correctedAmountCents,
            enrichedDiscountCents = newDiscountCents?.takeIf { it > 0L && correctedAmountCents == null },
            bankConfirmed = bankConfirmed,
        )
    }

    private suspend fun resolveFollowUpDiscountAdjustment(
        existing: Transaction,
        context: FullEditCaptureContext,
        capture: Capture,
        bill: ParsedBill,
        accountsById: Map<Long, Account>,
        alreadyConfirmedBefore: Set<Long>,
        explicitWalletIds: Set<Long>,
    ): Pair<Long?, Long?> {
        val billAmount = bill.amountCents
        if (context.userEditedAmount || context.userEditedType ||
            existing.type != TransactionKind.EXPENSE || bill.direction != Direction.EXPENSE ||
            billAmount == null || billAmount !in 1L..Money.MAX_CENTS
        ) {
            return null to null
        }
        val origin = context.originCandidate
        val existingOrigin = existing.origin.ifBlank { origin.capture.origin }
        val acc = existing.accountId?.let(accountsById::get)
        val (existingTail, existingBankId) = extractCardHint(existingOrigin, acc?.name, acc?.note, existing.merchant, existing.note, origin.capture.text)
        val hasRefunds = existing.amountCents > billAmount && txRepo.getLinkedRefunds(existing.id).isNotEmpty()
        val existingPayment = ConfirmedExternalPayment(
            txId = existing.id, provider = existingOrigin, amountCents = existing.amountCents,
            occurredAtMs = existing.occurredAtMs, merchant = existing.merchant, direction = Direction.EXPENSE,
            cardTail = existingTail, bankId = existingBankId, capturedAtMs = origin.capture.receivedAt,
            hasExplicitNonBankMethod = existing.id in explicitWalletIds || SubChannelResolver.hasExplicitNonBankMethod(
                origin.capture.text, acc?.name.orEmpty(), acc?.note.orEmpty(),
            ),
            alreadyBankConfirmed = existing.id in alreadyConfirmedBefore ||
                existing.note.contains(CaptureDedupResolver.DISCOUNT_RECONCILE_NOTE_MARKER),
            hasLinkedRefunds = hasRefunds, discountCents = existing.discountCents,
            isExplicitTransfer = InternalTransferMatcher.detectExplicitLabel("${existing.merchant} ${existing.note}") != null,
        )
        val (incomingTail, incomingBankId) = extractCardHint(capture.origin, capture.text)
        val bankDec = CrossAppDedupCoordinator.evaluateBankCrossSource(
            incomingIsBankNotification = capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX),
            incomingOrigin = capture.origin, incomingDirection = Direction.EXPENSE, incomingAmountCents = billAmount,
            incomingOccurredAtMs = bill.occurredAt, incomingMerchant = bill.merchant,
            recentTransactions = listOf(existingPayment), incomingCardTail = incomingTail, incomingBankId = incomingBankId,
            incomingReceivedAtMs = capture.receivedAt, incomingDiscountCents = bill.discountCents.coerceAtLeast(0L),
            incomingIsExplicitTransfer = InternalTransferMatcher.detectExplicitLabel("${bill.merchant} ${capture.text}") != null,
            incomingHasExplicitNonBankMethod = SubChannelResolver.hasExplicitNonBankMethod(capture.text),
        )
        if (bankDec is BankCrossSourceDecision.MergeIntoExisting && bankDec.existingTxId == existing.id) {
            val safeCorrect = bankDec.correctedAmountCents?.takeIf { amt ->
                amt in 1L until existing.amountCents && existing.id !in alreadyConfirmedBefore &&
                    !existing.note.contains(CaptureDedupResolver.DISCOUNT_RECONCILE_NOTE_MARKER) && !hasRefunds
            }
            val disc = if (safeCorrect != null) bankDec.newDiscountCents
            else bankDec.newDiscountCents?.takeIf { bankDec.correctedAmountCents == null && it > existing.discountCents }
            return safeCorrect to disc
        }
        val crossDec = CapturePipelineSupport.evaluateCrossAppDedup(
            capture, bill, billAmount, Direction.EXPENSE, listOf(existing), alreadyConfirmedBefore, txRepo,
        )
        if (crossDec is CrossAppDedupDecision.SuppressDuplicate && crossDec.existingTxId == existing.id) {
            val safeCorrect = crossDec.correctedAmountCents?.takeIf { amt -> amt in 1L until existing.amountCents && !hasRefunds }
            val disc = if (safeCorrect != null) crossDec.enrichedDiscountCents
            else crossDec.enrichedDiscountCents?.takeIf { crossDec.correctedAmountCents == null && it > existing.discountCents }
            return safeCorrect to disc
        }
        return null to null
    }

    private suspend fun findMatchingExistingInTx(
        draft: TransactionDraft,
        context: FullEditCaptureContext,
    ): ExistingMatch? {
        val origin = context.originCandidate
        if (draft.type == TransactionKind.REFUND) return findMatchingRefundInTx(draft, context)

        val anchorMs = minOf(origin.capture.receivedAt, origin.occurredAtMs, draft.occurredAtMs)
        val recentTxs = txRepo.getRecent(
            sinceMs = (anchorMs - CapturePipelineSupport.RECENT_DEDUP_LOOKBACK_MS).coerceAtLeast(0L),
            limit = 200,
        )
        val combinedIds = (draft.identities + origin.identities).distinct()
        CapturePipelineSupport.findExistingByScopedIdentity(combinedIds, identityRepo, txRepo)
            ?.takeIf { it.type != TransactionKind.REFUND }
            ?.let { return ExistingMatch(it) }

        val captureRecentTxs = recentTxs.filter(::isCapturedTransaction)
        if (captureRecentTxs.isEmpty()) return null
        val markers = dedupResolver.loadPersistedMarkers(captureRecentTxs)
        val lookup = DedupLookupContext(
            accountsById = accountRepo.getAll(includeArchived = true).associateBy { it.id },
            bankConfirmedIds = markers.bankConfirmedIds,
            explicitWalletIds = markers.explicitNonBankIds,
        )
        val allowForwardDiscount = !context.userEditedAmount && !context.userEditedType

        if (draft.type == TransactionKind.EXPENSE || draft.type == TransactionKind.INCOME) {
            val finalDir = if (draft.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
            val finalBill = origin.bill.copy(
                amountCents = draft.amountCents, direction = finalDir, merchant = draft.merchant.trim(),
                occurredAt = draft.occurredAtMs, timeExplicit = draft.timeExplicit,
                discountCents = if (draft.type == TransactionKind.EXPENSE) draft.discountCents else 0L,
            )
            matchStandardCandidate(
                origin.capture, finalBill, draft.amountCents, finalDir, captureRecentTxs,
                lookup, allowForwardDiscount, origin,
            )?.let { return it }
        }

        val originChanged = context.userEditedAmount || context.userEditedMerchant ||
            context.userEditedType || context.userEditedTime
        if (originChanged && (origin.type == TransactionKind.EXPENSE || origin.type == TransactionKind.INCOME)) {
            val concurrent = captureRecentTxs.filter { it.createdAtMs >= origin.capture.receivedAt - CONCURRENT_CAPTURE_SKEW_MS }
            if (concurrent.isNotEmpty()) {
                val originDir = if (origin.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                matchStandardCandidate(
                    origin.capture, origin.bill, origin.amountCents, originDir, concurrent, lookup, allowForwardDiscount, origin,
                )?.let { return it }
            }
        }
        return null
    }

    private suspend fun findMatchingRefundInTx(
        draft: TransactionDraft,
        context: FullEditCaptureContext,
    ): ExistingMatch? {
        val origin = context.originCandidate
        val targetOrigId = draft.refundOfId ?: origin.refundOfId ?: return null
        val linkedRefunds = txRepo.getLinkedRefunds(targetOrigId).filter(::isCapturedTransaction)
        if (linkedRefunds.isEmpty()) return null
        BankRefundOriginalMatcher.findDualPathDuplicateInLinked(
            linkedRefunds, draft.amountCents, origin.capture.origin,
            draft.externalRefundId ?: origin.externalRefundId, draft.occurredAtMs, origin.capture.receivedAt,
        )?.let { return ExistingMatch(it) }

        if ((context.userEditedAmount || context.userEditedTime) && origin.type == TransactionKind.REFUND) {
            val concurrent = linkedRefunds.filter { it.createdAtMs >= origin.capture.receivedAt - CONCURRENT_CAPTURE_SKEW_MS }
            BankRefundOriginalMatcher.findDualPathDuplicateInLinked(
                concurrent, origin.amountCents, origin.capture.origin,
                origin.externalRefundId, origin.occurredAtMs, origin.capture.receivedAt,
            )?.let { return ExistingMatch(it) }
        }
        return null
    }

    private suspend fun matchStandardCandidate(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        candidateTxs: List<Transaction>,
        lookup: DedupLookupContext,
        allowConcurrentForwardDiscount: Boolean,
        originCandidate: PendingCaptureCandidate,
    ): ExistingMatch? {
        val cross = CapturePipelineSupport.evaluateCrossAppDedup(
            capture, bill, amountCents, direction, candidateTxs, lookup.bankConfirmedIds, txRepo,
        )
        if (cross is CrossAppDedupDecision.SuppressDuplicate) {
            txRepo.getById(cross.existingTxId)?.let {
                return ExistingMatch(it, cross.correctedAmountCents, cross.enrichedDiscountCents)
            }
        }
        val bank = CapturePipelineSupport.evaluateBankCrossSource(
            capture, bill, amountCents, direction, candidateTxs,
            lookup.accountsById, lookup.bankConfirmedIds, lookup.explicitWalletIds, txRepo,
        )
        if (bank is BankCrossSourceDecision.MergeIntoExisting) {
            txRepo.getById(bank.existingTxId)?.let {
                return ExistingMatch(it, bank.correctedAmountCents, bank.newDiscountCents)
            }
        }
        if (allowConcurrentForwardDiscount && direction == Direction.EXPENSE &&
            !CrossAppDedupCoordinator.isBankTierOrigin(capture.origin)
        ) {
            findConcurrentForwardDiscountBankTx(
                originCandidate, amountCents, bill.merchant, bill.occurredAt, candidateTxs, lookup,
            )?.let { return it }
        }
        val exact = DuplicateDetector.find(capture, bill, CapturePipelineSupport.toExistingBills(candidateTxs))
        if (exact is Duplicate.Exact) txRepo.getById(exact.id)?.let { return ExistingMatch(it) }
        return null
    }

    private fun findConcurrentForwardDiscountBankTx(
        originCandidate: PendingCaptureCandidate,
        amountCents: Long,
        merchant: String,
        occurredAtMs: Long,
        candidateTxs: List<Transaction>,
        lookup: DedupLookupContext,
    ): ExistingMatch? {
        val originAcc = originCandidate.accountId?.let(lookup.accountsById::get)
        val originExplicitNonBank = SubChannelResolver.hasExplicitNonBankMethod(
            rawText = originCandidate.capture.text,
            accountName = originAcc?.name.orEmpty().ifBlank { originCandidate.accountName },
            accountNote = originAcc?.note.orEmpty().ifBlank { originCandidate.note },
        )
        if (originExplicitNonBank) return null
        val (originTail, originBankId) = extractCardHint(
            originCandidate.capture.origin, originCandidate.accountName, merchant, originCandidate.note, originCandidate.capture.text,
        )
        val originPayment = ConfirmedExternalPayment(
            txId = 1L, provider = originCandidate.capture.origin, amountCents = amountCents,
            occurredAtMs = occurredAtMs, merchant = merchant, direction = Direction.EXPENSE,
            cardTail = originTail, bankId = originBankId,
            capturedAtMs = originCandidate.capture.receivedAt, hasExplicitNonBankMethod = false,
            discountCents = originCandidate.discountCents,
        )
        for (tx in candidateTxs) {
            if (tx.type != TransactionKind.EXPENSE || tx.amountCents >= amountCents) continue
            if (tx.id in lookup.bankConfirmedIds || !CrossAppDedupCoordinator.isBankTierOrigin(tx.origin)) continue
            if (tx.createdAtMs < originCandidate.capture.receivedAt - CONCURRENT_CAPTURE_SKEW_MS) continue
            val acc = tx.accountId?.let(lookup.accountsById::get)
            val (txTail, txBankId) = extractCardHint(tx.origin, acc?.name, acc?.note, tx.merchant, tx.note)
            val decision = CrossAppDedupCoordinator.evaluateBankCrossSource(
                incomingIsBankNotification = true, incomingOrigin = tx.origin,
                incomingDirection = Direction.EXPENSE, incomingAmountCents = tx.amountCents,
                incomingOccurredAtMs = tx.occurredAtMs, incomingMerchant = tx.merchant,
                recentTransactions = listOf(originPayment), incomingCardTail = txTail,
                incomingBankId = txBankId, incomingReceivedAtMs = tx.createdAtMs, incomingDiscountCents = tx.discountCents,
            )
            if (decision is BankCrossSourceDecision.MergeIntoExisting && decision.correctedAmountCents != null) {
                return ExistingMatch(tx, decision.correctedAmountCents, decision.newDiscountCents)
            }
        }
        return null
    }

    private fun extractCardHint(origin: String, vararg textParts: String?): Pair<String?, String?> {
        val pkg = origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
            .takeIf { origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX) }
        val text = textParts.asSequence().filterNotNull().filter(String::isNotBlank).joinToString("\n")
        val hint = BankCardHintExtractor.extract(text, originPackage = pkg)
        val bankId = hint?.bankId ?: pkg?.let(BankNotificationApp::byPackage)
            ?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
        return hint?.cardTail to bankId
    }

    private suspend fun reconcileExistingInTx(
        draft: TransactionDraft,
        context: FullEditCaptureContext,
        match: ExistingMatch,
    ): FullEditCommitOutcome {
        val origin = context.originCandidate
        val existing = match.tx
        val existingIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(existing.origin)
        val originIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(origin.capture.origin)
        val bankConfirmed = existingIsBankTier || originIsBankTier

        val resolvedAccountId = when {
            draft.type == TransactionKind.TRANSFER -> draft.accountId
            context.userEditedAccount -> draft.accountId
            existingIsBankTier && !originIsBankTier && existing.accountId != null -> existing.accountId
            else -> draft.accountId ?: existing.accountId
        }
        val useForwardDiscount = !context.userEditedAmount && !context.userEditedType &&
            draft.type == TransactionKind.EXPENSE && match.forwardDiscountActualCents != null
        val resolvedAmount = if (useForwardDiscount) match.forwardDiscountActualCents ?: draft.amountCents else draft.amountCents
        val resolvedDiscount = when {
            draft.type != TransactionKind.EXPENSE -> 0L
            useForwardDiscount -> (match.forwardDiscountCents ?: draft.discountCents).coerceAtLeast(0L)
            !context.userEditedAmount && !context.userEditedType ->
                maxOf(draft.discountCents, existing.discountCents, match.forwardDiscountCents ?: 0L).coerceAtLeast(0L)
            else -> draft.discountCents.coerceAtLeast(0L)
        }
        val resolvedMerchant = when {
            draft.type == TransactionKind.TRANSFER -> ""
            context.userEditedMerchant -> draft.merchant.trim()
            !CrossAppDedupCoordinator.isGenericExternalMerchant(draft.merchant) -> draft.merchant.trim()
            !CrossAppDedupCoordinator.isGenericExternalMerchant(existing.merchant) -> existing.merchant.trim()
            else -> draft.merchant.trim().ifBlank { existing.merchant.trim() }
        }
        val effectiveOrigin = draft.origin.ifBlank { origin.capture.origin }
        val effectiveSource = if (draft.source == TransactionSource.MANUAL) origin.capture.source.toTransactionSource() else draft.source
        val reconciledDraft = draft.copy(
            uid = existing.uid, amountCents = resolvedAmount, discountCents = resolvedDiscount,
            categoryId = if (draft.type == TransactionKind.TRANSFER) null else (draft.categoryId ?: existing.categoryId),
            accountId = resolvedAccountId, toAccountId = if (draft.type == TransactionKind.TRANSFER) draft.toAccountId else null,
            refundOfId = if (draft.type == TransactionKind.REFUND) (draft.refundOfId ?: existing.refundOfId) else null,
            merchant = resolvedMerchant, note = draft.note.trim().ifBlank { existing.note.trim() },
            source = if (existingIsBankTier) existing.source else if (originIsBankTier) effectiveSource else existing.source,
            origin = if (existingIsBankTier) existing.origin else if (originIsBankTier) effectiveOrigin else effectiveOrigin.ifBlank { existing.origin },
            externalTxId = draft.externalTxId ?: origin.bill.transactionId ?: existing.externalTxId,
            externalRefundId = if (draft.type == TransactionKind.REFUND) draft.externalRefundId ?: origin.externalRefundId ?: existing.externalRefundId else null,
            recurringRuleId = existing.recurringRuleId, recurringDueDay = existing.recurringDueDay,
            importBatchId = existing.importBatchId, identities = emptyList(),
        )
        val updated = commitTransaction.updateInTransaction(existing.id, reconciledDraft)
        val isExplicitNonBank = !bankConfirmed &&
            CaptureDedupMarkerSupport.isExplicitNonBankCapture(updated.type, origin.capture.origin, origin.capture.text)
        val mergedIds = CaptureDedupMarkerSupport.withInternalMarkers(
            draft.identities + origin.identities, bankConfirmed, isExplicitNonBank,
        )
        CapturePipelineSupport.mergeIdentitiesSafely(updated.id, mergedIds, identityRepo)
        if (bankConfirmed) dedupResolver.markBankConfirmedTx(updated.id)
        else if (isExplicitNonBank) dedupResolver.markExplicitWalletBalanceTx(updated.id)
        origin.eventKey?.let { captureEventRepo.remember(it, origin.capture.receivedAt) }
        return FullEditCommitOutcome(updated, existing.id, existingIsBankTier)
    }

    private fun isCapturedTransaction(tx: Transaction): Boolean =
        tx.source != TransactionSource.MANUAL && tx.origin.isNotBlank() && !tx.origin.equals("MANUAL", ignoreCase = true)

    companion object {
        private const val CONCURRENT_CAPTURE_SKEW_MS: Long = 10_000L
    }
}

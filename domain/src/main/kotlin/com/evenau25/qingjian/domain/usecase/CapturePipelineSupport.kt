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
import com.evenau25.qingjian.core.ExistingBill
import com.evenau25.qingjian.core.IncomingPostCashierDetection
import com.evenau25.qingjian.core.IncomingTransferLeg
import com.evenau25.qingjian.core.InternalTransferMatcher
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RecentTransferLeg
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.TransferMatchDecision
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort

internal sealed class RefundCommitDecision {
    data class EarlyReturn(val result: CaptureIngestResult) : RefundCommitDecision()
    data class Proceed(
        val amountCents: Long,
        val parentIsReview: Boolean,
        val originalCategoryId: Long?,
    ) : RefundCommitDecision()
}

/** Internal dedup, refund-matching, and summary helpers shared by [CapturePipelineUseCase]. */
internal object CapturePipelineSupport {
    const val RECENT_DEDUP_LOOKBACK_MS: Long = 24L * 60L * 60L * 1_000L
    const val REFUND_LOOKBACK_MS: Long = 30L * 24L * 60L * 60L * 1_000L
    const val REFUND_FUTURE_SKEW_MS: Long = 5L * 60L * 1_000L

    suspend fun findExistingByScopedIdentity(
        identities: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
    ): Transaction? {
        for (id in TransactionIdentities.dedupIdentities(identities)) {
            val txId = TransactionIdentities.lookupScopes(id.scope).firstNotNullOfOrNull { scope ->
                identityRepo.findTransactionIdByIdentity(scope, id.value)
            } ?: continue
            val existingIds = identityRepo.getByTransactionId(txId)
            if (TransactionIdentities.hasSameScopeConflict(existingIds, identities)) continue
            txRepo.getById(txId)?.let { return it }
        }
        return null
    }

    suspend fun findOriginalExpenseForRefund(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        identities: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
    ): Transaction? {
        findExistingByScopedIdentity(identities, identityRepo, txRepo)
            ?.takeIf { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
            ?.let { return it }
        bill.transactionId?.let { txId ->
            txRepo.findByExternalTxId(txId)
                .firstOrNull { it.type == TransactionKind.EXPENSE && it.refundOfId == null }
                ?.let { return it }
        }
        val recent = txRepo.getRecent(
            sinceMs = (bill.occurredAt - REFUND_LOOKBACK_MS).coerceAtLeast(0L),
            limit = 300,
        )
        val incomingProvider = Money.resolveProvider(capture.origin)
        val maxOccurredAtMs = bill.occurredAt + REFUND_FUTURE_SKEW_MS
        val candidates = recent.filter { tx ->
            tx.type == TransactionKind.EXPENSE &&
                tx.refundOfId == null &&
                tx.occurredAtMs <= maxOccurredAtMs &&
                tx.amountCents == refund.originalAmountCents &&
                Money.resolveProvider(tx.origin) == incomingProvider
        }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()

        val refundedById = txRepo.sumLinkedRefundsByOriginalIds(candidates.map { it.id })
        fun remainingCents(tx: Transaction): Long =
            (tx.amountCents - (refundedById[tx.id] ?: 0L)).coerceAtLeast(0L)

        return candidates.firstOrNull { remainingCents(it) >= refund.refundedCents }
            ?: candidates.firstOrNull { remainingCents(it) > 0L }
            ?: candidates.first()
    }

    suspend fun mergeIdentitiesSafely(
        txId: Long,
        incoming: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
    ) {
        if (incoming.isEmpty()) return
        val existing = identityRepo.getByTransactionId(txId)
        val merged = TransactionIdentities.mergeNonConflictingIdentities(existing, incoming)
        if (merged.size > existing.size) {
            identityRepo.upsertAll(txId, merged)
        }
    }

    suspend fun evaluateCrossAppDedup(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        recentTxs: List<Transaction>,
        alreadyBankConfirmedIds: Set<Long> = emptySet(),
        txRepo: TransactionRepositoryPort? = null,
    ): CrossAppDedupDecision {
        val comparableProviders = CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS +
            CrossAppDedupCoordinator.POST_CASHIER_MERCHANT_PROVIDERS
        val externalPayments = recentTxs
            .filter { tx ->
                tx.type == TransactionKind.EXPENSE &&
                    !tx.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX) &&
                    Money.resolveProvider(tx.origin) in comparableProviders
            }
            .map { tx ->
                val hasRefunds = txRepo != null &&
                    tx.amountCents > amountCents &&
                    txRepo.getLinkedRefunds(tx.id).isNotEmpty()
                ConfirmedExternalPayment(
                    txId = tx.id,
                    provider = tx.origin,
                    amountCents = tx.amountCents,
                    occurredAtMs = tx.occurredAtMs,
                    merchant = tx.merchant,
                    direction = Direction.EXPENSE,
                    alreadyBankConfirmed = tx.id in alreadyBankConfirmedIds ||
                        tx.note.contains(CaptureDedupResolver.DISCOUNT_RECONCILE_NOTE_MARKER),
                    hasLinkedRefunds = hasRefunds,
                    discountCents = tx.discountCents,
                )
            }
        val incoming = IncomingPostCashierDetection(
            provider = capture.origin,
            amountCents = amountCents,
            occurredAtMs = bill.occurredAt,
            merchant = bill.merchant,
            direction = direction,
            isInternalWalletPayment = MeituanFamilySupport.hasMeituanInternalPaymentHint(capture.text),
            discountCents = if (direction == Direction.EXPENSE) bill.discountCents.coerceAtLeast(0L) else 0L,
        )
        return CrossAppDedupCoordinator.evaluate(incoming, externalPayments)
    }

    suspend fun evaluateBankCrossSource(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        recentTxs: List<Transaction>,
        accountsById: Map<Long, Account> = emptyMap(),
        alreadyBankConfirmedIds: Set<Long> = emptySet(),
        explicitWalletBalanceTxIds: Set<Long> = emptySet(),
        txRepo: TransactionRepositoryPort? = null,
    ): BankCrossSourceDecision {
        val incomingIsBank = capture.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
        val incomingPkg = capture.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX).takeIf { incomingIsBank }
        val incomingHint = BankCardHintExtractor.extract(capture.text, originPackage = incomingPkg)
        val incomingBankId = incomingHint?.bankId
            ?: incomingPkg?.let(BankNotificationApp::byPackage)?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
        val incomingIsExplicitTransfer = InternalTransferMatcher.detectExplicitLabel("${bill.merchant} ${capture.text}") != null
        val incomingHasExplicitNonBankMethod = SubChannelResolver.hasExplicitNonBankMethod(capture.text)

        val recentComparable = recentTxs
            .filter { tx ->
                tx.type == TransactionKind.EXPENSE || tx.type == TransactionKind.INCOME
            }
            .map { tx ->
                val txIsBank = tx.origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX)
                val txPkg = tx.origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX).takeIf { txIsBank }
                val acc = tx.accountId?.let { accountsById[it] }
                val accName = acc?.name.orEmpty()
                val accNote = acc?.note.orEmpty()
                val hintText = listOf(accName, tx.merchant, tx.note).filter(String::isNotBlank).joinToString("\n")
                val txHint = BankCardHintExtractor.extract(hintText, originPackage = txPkg)
                val txBankId = txHint?.bankId
                    ?: txPkg?.let(BankNotificationApp::byPackage)?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
                val explicitNonBankMethod = tx.id in explicitWalletBalanceTxIds ||
                    SubChannelResolver.hasSubChannelAlias(accName, accNote)
                val capturedAtMs = if (tx.timeExplicit) {
                    maxOf(tx.occurredAtMs, minOf(tx.createdAtMs, tx.occurredAtMs + 60_000L))
                } else {
                    tx.occurredAtMs
                }
                val hasRefunds = txRepo != null &&
                    tx.type == TransactionKind.EXPENSE &&
                    tx.amountCents > amountCents &&
                    txRepo.getLinkedRefunds(tx.id).isNotEmpty()
                val txExplicitTransfer = InternalTransferMatcher.detectExplicitLabel("${tx.merchant} ${tx.note}") != null
                ConfirmedExternalPayment(
                    txId = tx.id,
                    provider = tx.origin,
                    amountCents = tx.amountCents,
                    occurredAtMs = tx.occurredAtMs,
                    merchant = tx.merchant,
                    direction = if (tx.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE,
                    cardTail = txHint?.cardTail,
                    bankId = txBankId,
                    capturedAtMs = capturedAtMs,
                    hasExplicitNonBankMethod = explicitNonBankMethod,
                    alreadyBankConfirmed = tx.id in alreadyBankConfirmedIds ||
                        tx.note.contains(CaptureDedupResolver.DISCOUNT_RECONCILE_NOTE_MARKER),
                    hasLinkedRefunds = hasRefunds,
                    discountCents = tx.discountCents,
                    isExplicitTransfer = txExplicitTransfer,
                )
            }
        return CrossAppDedupCoordinator.evaluateBankCrossSource(
            incomingIsBankNotification = incomingIsBank,
            incomingOrigin = capture.origin,
            incomingDirection = direction,
            incomingAmountCents = amountCents,
            incomingOccurredAtMs = bill.occurredAt,
            incomingMerchant = bill.merchant,
            recentTransactions = recentComparable,
            incomingCardTail = incomingHint?.cardTail,
            incomingBankId = incomingBankId,
            incomingReceivedAtMs = capture.receivedAt,
            incomingDiscountCents = if (direction == Direction.EXPENSE) bill.discountCents.coerceAtLeast(0L) else 0L,
            incomingIsExplicitTransfer = incomingIsExplicitTransfer,
            incomingHasExplicitNonBankMethod = incomingHasExplicitNonBankMethod,
        )
    }

    suspend fun evaluateInternalTransfer(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        resolvedAccount: Account?,
        recentTxs: List<Transaction>,
        accountRepo: AccountRepositoryPort,
        txRepo: TransactionRepositoryPort? = null,
    ): TransferMatchDecision {
        val accountsById = accountRepo.getAll(includeArchived = true).associateBy { it.id }
        val recentLegs = recentTxs
            .filter { it.type == TransactionKind.EXPENSE || it.type == TransactionKind.INCOME }
            .map { tx ->
                val acc = tx.accountId?.let(accountsById::get)
                val txDir = if (tx.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE
                val couldPair = tx.type == TransactionKind.EXPENSE &&
                    txDir != direction &&
                    tx.amountCents == amountCents &&
                    resolvedAccount != null &&
                    tx.accountId != null &&
                    tx.accountId != resolvedAccount.id
                val hasRefunds = couldPair && txRepo != null && txRepo.getLinkedRefunds(tx.id).isNotEmpty()
                RecentTransferLeg(
                    txId = tx.id,
                    direction = txDir,
                    amountCents = tx.amountCents,
                    accountId = tx.accountId,
                    isLiabilityAccount = acc?.accountType == AccountType.LIABILITY,
                    occurredAtMs = tx.occurredAtMs,
                    merchant = tx.merchant,
                    note = tx.note,
                    origin = tx.origin,
                    hasLinkedRefunds = hasRefunds,
                    discountCents = tx.discountCents,
                )
            }
        val incoming = IncomingTransferLeg(
            direction = direction,
            amountCents = amountCents,
            accountId = resolvedAccount?.id,
            isLiabilityAccount = resolvedAccount?.accountType == AccountType.LIABILITY,
            occurredAtMs = bill.occurredAt,
            merchant = bill.merchant,
            rawText = capture.text,
            origin = capture.origin,
            discountCents = if (direction == Direction.EXPENSE) bill.discountCents.coerceAtLeast(0L) else 0L,
        )
        return InternalTransferMatcher.evaluate(incoming, recentLegs)
    }

    fun toExistingBills(transactions: List<Transaction>): List<ExistingBill> =
        transactions
            .asSequence()
            .filter { it.type == TransactionKind.EXPENSE || it.type == TransactionKind.INCOME }
            .map { tx ->
                ExistingBill(
                    id = tx.id,
                    source = tx.source.toCoreSource(),
                    origin = tx.origin,
                    text = "",
                    amountCents = tx.amountCents,
                    direction = if (tx.type == TransactionKind.INCOME) Direction.INCOME else Direction.EXPENSE,
                    merchant = tx.merchant,
                    occurredAt = tx.occurredAtMs,
                    transactionId = tx.externalTxId,
                    timeExplicit = tx.timeExplicit,
                )
            }
            .toList()

    suspend fun buildSummary(
        tx: Transaction,
        categoryRepo: CategoryRepositoryPort,
        accountRepo: AccountRepositoryPort,
    ): CapturedTxSummary {
        val categoryName = tx.categoryId?.let { categoryRepo.getById(it)?.name }
            ?: if (tx.type == TransactionKind.TRANSFER) "转账" else ComputeStatsUseCase.UNKNOWN_CATEGORY_NAME
        val accountName = tx.accountId?.let { accountRepo.getById(it)?.name }.orEmpty()
        return CapturedTxSummary(
            transactionId = tx.id,
            uid = tx.uid,
            type = tx.type,
            amountCents = tx.amountCents,
            merchant = tx.merchant,
            categoryName = categoryName,
            accountName = accountName,
            occurredAtMs = tx.occurredAtMs,
            reviewState = tx.reviewState,
            createdAtMs = tx.createdAtMs,
            origin = tx.origin,
            discountCents = tx.discountCents,
        )
    }

    suspend fun prepareRefundCandidate(
        capture: Capture,
        bill: ParsedBill,
        refund: RefundInfo,
        identities: List<TransactionIdentity>,
        eventKey: String?,
        requireReview: Boolean,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
        categoryRepo: CategoryRepositoryPort,
        accountRepo: AccountRepositoryPort,
        channelDefaultRepo: ChannelDefaultRepositoryPort? = null,
        captureEventRepo: CaptureEventRepositoryPort? = null,
        runFencedWriteInTx: suspend (suspend () -> Unit) -> Boolean = { block -> block(); true },
    ): CapturePrepOutcome = BankRefundOriginalMatcher.prepareRefundCandidate(
        capture = capture,
        bill = bill,
        refund = refund,
        identities = identities,
        eventKey = eventKey,
        requireReview = requireReview,
        identityRepo = identityRepo,
        txRepo = txRepo,
        categoryRepo = categoryRepo,
        accountRepo = accountRepo,
        channelDefaultRepo = channelDefaultRepo,
        captureEventRepo = captureEventRepo,
        runFencedWriteInTx = runFencedWriteInTx,
    )

    suspend fun resolveRefundCommitInTx(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
        txRepo: TransactionRepositoryPort,
        categoryRepo: CategoryRepositoryPort,
        accountRepo: AccountRepositoryPort,
        captureEventRepo: CaptureEventRepositoryPort,
    ): RefundCommitDecision = BankRefundOriginalMatcher.resolveRefundCommitInTx(
        candidate = candidate,
        overrides = overrides,
        txRepo = txRepo,
        categoryRepo = categoryRepo,
        accountRepo = accountRepo,
        captureEventRepo = captureEventRepo,
    )
}

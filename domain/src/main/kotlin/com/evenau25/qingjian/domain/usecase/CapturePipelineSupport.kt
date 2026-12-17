/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ConfirmedExternalPayment
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.CrossAppDedupDecision
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ExistingBill
import com.evenau25.qingjian.core.IncomingPostCashierDetection
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.core.platforms.PaymentPlatformRegistry
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort

/**
 * Pure-JVM channel-to-account resolver honoring [PaymentPlatformRegistry.resolveDefaultChannel]:
 * explicit ABC card / payment-method hints route to `"abc"` only when configured, while bare
 * `"农行"` in merchant or memo NEVER hijacks WeChat/Alipay channel routing.
 */
object AccountChannelResolver {
    const val CHANNEL_DEFAULT: String = "default"

    data class ResolvedChannelAccount(
        val channel: String?,
        val account: Account?,
    )

    suspend fun resolve(
        origin: String,
        rawText: String,
        channelDefaultRepo: ChannelDefaultRepositoryPort,
        accountRepo: AccountRepositoryPort,
    ): ResolvedChannelAccount {
        val allDefaults = channelDefaultRepo.getAll()
        val channelMap = allDefaults.associate { it.channel to it.accountId }
        val configuredChannels = channelMap.keys - CHANNEL_DEFAULT
        val resolvedChannel = PaymentPlatformRegistry.resolveDefaultChannel(
            origin = origin,
            rawText = rawText,
            configuredChannels = configuredChannels,
        )
        val preferredAccountId = resolvedChannel?.let(channelMap::get) ?: channelMap[CHANNEL_DEFAULT]
        val account = preferredAccountId?.let { accountRepo.getById(it) }?.takeUnless { it.isArchived }
            ?: channelMap[CHANNEL_DEFAULT]?.let { accountRepo.getById(it) }?.takeUnless { it.isArchived }
        return ResolvedChannelAccount(channel = resolvedChannel, account = account)
    }
}

/** Internal dedup, refund-matching, and summary helpers shared by [CapturePipelineUseCase]. */
internal object CapturePipelineSupport {
    const val RECENT_DEDUP_LOOKBACK_MS: Long = 24L * 60L * 60L * 1_000L
    const val REFUND_LOOKBACK_MS: Long = 30L * 24L * 60L * 60L * 1_000L

    suspend fun findExistingByScopedIdentity(
        identities: List<TransactionIdentity>,
        identityRepo: IdentityRepositoryPort,
        txRepo: TransactionRepositoryPort,
    ): Transaction? {
        for (id in identities) {
            val txId = identityRepo.findTransactionIdByIdentity(id.scope, id.value) ?: continue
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
        return recent.firstOrNull { tx ->
            tx.type == TransactionKind.EXPENSE &&
                tx.refundOfId == null &&
                tx.amountCents == refund.originalAmountCents &&
                Money.resolveProvider(tx.origin) == Money.resolveProvider(capture.origin)
        }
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

    fun evaluateCrossAppDedup(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        recentTxs: List<Transaction>,
    ): CrossAppDedupDecision {
        val externalPayments = recentTxs
            .asSequence()
            .filter { tx ->
                tx.reviewState == TransactionReviewState.POSTED &&
                    tx.type == TransactionKind.EXPENSE &&
                    Money.resolveProvider(tx.origin) in CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS
            }
            .map { tx ->
                ConfirmedExternalPayment(
                    txId = tx.id,
                    provider = tx.origin,
                    amountCents = tx.amountCents,
                    occurredAtMs = tx.occurredAtMs,
                    merchant = tx.merchant,
                    direction = Direction.EXPENSE,
                )
            }
            .toList()
        val incoming = IncomingPostCashierDetection(
            provider = capture.origin,
            amountCents = amountCents,
            occurredAtMs = bill.occurredAt,
            merchant = bill.merchant,
            direction = direction,
            isInternalWalletPayment = MeituanFamilySupport.hasMeituanInternalPaymentHint(capture.text),
        )
        return CrossAppDedupCoordinator.evaluate(incoming, externalPayments)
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
        )
    }
}

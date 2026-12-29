/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.BankCrossSourceDecision
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.CrossAppDedupDecision
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Duplicate
import com.evenau25.qingjian.core.DuplicateDetector
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.TransferMatchDecision
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureEventRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.ChannelDefaultRepositoryPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import java.util.concurrent.ConcurrentHashMap

internal sealed class DedupCheckResult {
    data class Continue(
        val recentTxs: List<Transaction>,
        val possibleDuplicateId: Long?,
    ) : DedupCheckResult()

    data class Duplicate(
        val existing: CapturedTxSummary,
        val enrichedMerchant: String? = null,
        val silentMerge: Boolean = false,
        val upgradedAccountName: String? = null,
        val mergedAsTransfer: Boolean = false,
        val correctedAmountCents: Long? = null,
        val enrichedDiscountCents: Long? = null,
    ) : DedupCheckResult() {
        fun toPrepOutcome(): CapturePrepOutcome.DuplicateSkipped = CapturePrepOutcome.DuplicateSkipped(
            existing = existing,
            enrichedMerchant = enrichedMerchant,
            silentMerge = silentMerge,
            upgradedAccountName = upgradedAccountName,
            mergedAsTransfer = mergedAsTransfer,
            correctedAmountCents = correctedAmountCents,
            enrichedDiscountCents = enrichedDiscountCents,
        )

        fun toIngestResult(): CaptureIngestResult.DuplicateSkipped = CaptureIngestResult.DuplicateSkipped(
            existing = existing,
            enrichedMerchant = enrichedMerchant,
            silentMerge = silentMerge,
            upgradedAccountName = upgradedAccountName,
            mergedAsTransfer = mergedAsTransfer,
            correctedAmountCents = correctedAmountCents,
            enrichedDiscountCents = enrichedDiscountCents,
        )
    }

    data class Skipped(val reason: String) : DedupCheckResult()
}

internal sealed class TransferCheckResult {
    data class Merged(val existing: CapturedTxSummary) : TransferCheckResult()
    data class Skipped(val reason: String) : TransferCheckResult()
    data class NotMerged(val singleLegHintLabel: String?) : TransferCheckResult()
}

/**
 * Shared Phase-1 / Phase-2 dedup, cross-app enrichment, bank cross-source account upgrade,
 * and bidirectional internal-transfer merge coordinator for [CapturePipelineUseCase].
 *
 * Preserves exact transaction-scope semantics: Phase 1 keeps read-only checks outside
 * [TransactionRunner.inTransaction] and opens an atomic transaction only for mutating merges;
 * Phase 2 already holds the outer transaction and never nests [TransactionRunner.inTransaction].
 */
internal class CaptureDedupResolver(
    private val txRunner: TransactionRunner,
    private val accountRepo: AccountRepositoryPort,
    private val categoryRepo: CategoryRepositoryPort,
    private val channelDefaultRepo: ChannelDefaultRepositoryPort,
    private val txRepo: TransactionRepositoryPort,
    private val identityRepo: IdentityRepositoryPort,
    private val captureEventRepo: CaptureEventRepositoryPort,
    private val commitTransaction: CommitTransactionUseCase,
    private val clock: ClockPort,
) {
    private val bankConfirmedTxAtMs = ConcurrentHashMap<Long, Long>()
    private val explicitWalletBalanceTxAtMs = ConcurrentHashMap<Long, Long>()
    internal val mergeMutator = CaptureMergeMutator(
        accountRepo = accountRepo,
        channelDefaultRepo = channelDefaultRepo,
        txRepo = txRepo,
        commitTransaction = commitTransaction,
    )

    companion object {
        /** Legacy pre-v4 note marker read-only guard; new discount reconciliations use structured `discountCents`. */
        const val DISCOUNT_RECONCILE_NOTE_MARKER: String = "·立减¥"
        private const val TRACKED_TX_TTL_MS: Long = 10 * 60_000L
    }

    internal suspend fun loadPersistedMarkers(recentTxs: List<Transaction>): PersistedDedupMarkers =
        CaptureDedupMarkerSupport.loadPersistedMarkers(
            recentTxs = recentTxs,
            inMemoryBankConfirmedIds = snapshotTrackedIds(bankConfirmedTxAtMs),
            inMemoryExplicitNonBankIds = snapshotTrackedIds(explicitWalletBalanceTxAtMs),
            identityRepo = identityRepo,
        )

    private fun snapshotTrackedIds(map: ConcurrentHashMap<Long, Long>): Set<Long> {
        val cutoff = clock.nowMillis() - TRACKED_TX_TTL_MS
        map.entries.removeIf { it.value < cutoff }
        return map.keys.toSet()
    }

    private fun markTracked(map: ConcurrentHashMap<Long, Long>, txId: Long) {
        val now = clock.nowMillis()
        map[txId] = now
        if (map.size > 128) {
            val cutoff = now - TRACKED_TX_TTL_MS
            map.entries.removeIf { it.value < cutoff }
        }
    }

    fun markExplicitWalletBalanceTx(txId: Long) {
        markTracked(explicitWalletBalanceTxAtMs, txId)
    }

    internal fun markBankConfirmedTx(txId: Long) {
        markTracked(bankConfirmedTxAtMs, txId)
    }

    internal fun clearInMemoryCaches() {
        bankConfirmedTxAtMs.clear()
        explicitWalletBalanceTxAtMs.clear()
    }

    suspend fun findSummary(transactionId: Long): CapturedTxSummary? {
        val tx = txRepo.getById(transactionId) ?: return null
        return CapturePipelineSupport.buildSummary(tx, categoryRepo, accountRepo)
    }

    suspend fun checkPreAccountDedup(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        identities: List<TransactionIdentity>,
        eventKey: String?,
        alreadyInTransaction: Boolean,
        persistSimpleDuplicateSideEffects: Boolean,
        exactDupMissingSummaryReason: String,
        beforeWriteInTx: () -> Boolean = { true },
    ): DedupCheckResult {
        CapturePipelineSupport.findExistingByScopedIdentity(identities, identityRepo, txRepo)?.let { existing ->
            if (persistSimpleDuplicateSideEffects) {
                CapturePipelineSupport.mergeIdentitiesSafely(existing.id, identities, identityRepo)
                eventKey?.let { captureEventRepo.remember(it, capture.receivedAt) }
            }
            return DedupCheckResult.Duplicate(
                CapturePipelineSupport.buildSummary(existing, categoryRepo, accountRepo),
            )
        }

        val recentTxs = loadRecentTransactions(capture, bill)
        val markers = loadPersistedMarkers(recentTxs)
        when (
            val cross = CapturePipelineSupport.evaluateCrossAppDedup(
                capture = capture,
                bill = bill,
                amountCents = amountCents,
                direction = direction,
                recentTxs = recentTxs,
                alreadyBankConfirmedIds = markers.bankConfirmedIds,
                txRepo = txRepo,
            )
        ) {
            is CrossAppDedupDecision.SuppressDuplicate -> {
                val merged = runWriteTx(alreadyInTransaction) {
                    if (!beforeWriteInTx()) return@runWriteTx MergeAttempt.StaleGeneration
                    mergeCrossAppInTx(
                        existingTxId = cross.existingTxId,
                        enrichedMerchant = cross.enrichedMerchantIfBetter,
                        correctedAmountCents = cross.correctedAmountCents,
                        enrichedDiscountCents = cross.enrichedDiscountCents,
                        incomingCapture = capture,
                        identities = identities,
                        eventKey = eventKey,
                        receivedAtMs = capture.receivedAt,
                    )
                }
                when (merged) {
                    is MergeAttempt.Merged -> return merged.duplicate
                    MergeAttempt.TargetDeleted -> return DedupCheckResult.Skipped("重复账单已被删除")
                    MergeAttempt.StaleGeneration -> return DedupCheckResult.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                    MergeAttempt.RejectedAllowNew -> Unit
                }
            }
            CrossAppDedupDecision.AllowNew -> Unit
        }

        val accountsById = accountRepo.getAll(includeArchived = true).associateBy { it.id }
        when (
            val bankMerge = CapturePipelineSupport.evaluateBankCrossSource(
                capture = capture,
                bill = bill,
                amountCents = amountCents,
                direction = direction,
                recentTxs = recentTxs,
                accountsById = accountsById,
                alreadyBankConfirmedIds = markers.bankConfirmedIds,
                explicitWalletBalanceTxIds = markers.explicitNonBankIds,
                txRepo = txRepo,
            )
        ) {
            is BankCrossSourceDecision.MergeIntoExisting -> {
                val merged = runWriteTx(alreadyInTransaction) {
                    if (!beforeWriteInTx()) return@runWriteTx MergeAttempt.StaleGeneration
                    mergeBankCrossSourceInTx(
                        existingTxId = bankMerge.existingTxId,
                        enrichedMerchant = bankMerge.enrichedMerchantIfBetter,
                        upgradeAccountFromIncoming = bankMerge.upgradeAccountFromIncoming,
                        silent = bankMerge.silent,
                        bankConfirmed = bankMerge.bankConfirmed,
                        correctedAmountCents = bankMerge.correctedAmountCents,
                        newDiscountCents = bankMerge.newDiscountCents,
                        bankCapture = capture,
                        identities = identities,
                        eventKey = eventKey,
                    )
                }
                when (merged) {
                    is MergeAttempt.Merged -> return merged.duplicate
                    MergeAttempt.TargetDeleted -> return DedupCheckResult.Skipped("重复账单已被删除")
                    MergeAttempt.StaleGeneration -> return DedupCheckResult.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                    MergeAttempt.RejectedAllowNew -> Unit
                }
            }
            BankCrossSourceDecision.AllowNew -> Unit
        }

        val duplicate = DuplicateDetector.find(capture, bill, CapturePipelineSupport.toExistingBills(recentTxs))
        val possibleDupId = when (duplicate) {
            is Duplicate.Exact -> {
                if (persistSimpleDuplicateSideEffects) {
                    CapturePipelineSupport.mergeIdentitiesSafely(duplicate.id, identities, identityRepo)
                    eventKey?.let { captureEventRepo.remember(it, capture.receivedAt) }
                }
                val summary = findSummary(duplicate.id)
                return if (summary != null) {
                    DedupCheckResult.Duplicate(summary)
                } else {
                    DedupCheckResult.Skipped(exactDupMissingSummaryReason)
                }
            }
            is Duplicate.Possible -> duplicate.id
            Duplicate.None -> null
        }

        return DedupCheckResult.Continue(
            recentTxs = recentTxs,
            possibleDuplicateId = possibleDupId,
        )
    }

    suspend fun evaluateAndMergeTransfer(
        capture: Capture,
        bill: ParsedBill,
        amountCents: Long,
        direction: Direction,
        resolvedAccount: Account?,
        recentTxs: List<Transaction>,
        identities: List<TransactionIdentity> = emptyList(),
        eventKey: String?,
        alreadyInTransaction: Boolean,
        beforeWriteInTx: () -> Boolean = { true },
    ): TransferCheckResult {
        val transferDecision = CapturePipelineSupport.evaluateInternalTransfer(
            capture = capture,
            bill = bill,
            amountCents = amountCents,
            direction = direction,
            resolvedAccount = resolvedAccount,
            recentTxs = recentTxs,
            accountRepo = accountRepo,
            txRepo = txRepo,
        )
        return when (transferDecision) {
            is TransferMatchDecision.MergeIntoTransfer -> {
                var stale = false
                val merged = runWriteTx(alreadyInTransaction) {
                    if (!beforeWriteInTx()) {
                        stale = true
                        return@runWriteTx false
                    }
                    val applied = mergeMutator.applyTransferMergeInTx(
                        existingTxId = transferDecision.existingTxId,
                        fromAccountId = transferDecision.fromAccountId,
                        toAccountId = transferDecision.toAccountId,
                        label = transferDecision.label,
                    )
                    if (applied) {
                        CapturePipelineSupport.mergeIdentitiesSafely(
                            txId = transferDecision.existingTxId,
                            incoming = identities,
                            identityRepo = identityRepo,
                        )
                        if (eventKey != null) captureEventRepo.remember(eventKey, capture.receivedAt)
                    }
                    applied
                }
                if (stale) {
                    TransferCheckResult.Skipped(CaptureGenerationPort.RESTORE_FENCE_MESSAGE)
                } else if (merged) {
                    val summary = findSummary(transferDecision.existingTxId)
                        ?: return TransferCheckResult.Skipped("互转原账单已被删除")
                    TransferCheckResult.Merged(summary)
                } else {
                    TransferCheckResult.NotMerged(singleLegHintLabel = null)
                }
            }
            is TransferMatchDecision.SingleLegTransferHint ->
                TransferCheckResult.NotMerged(singleLegHintLabel = transferDecision.label)
            TransferMatchDecision.None ->
                TransferCheckResult.NotMerged(singleLegHintLabel = null)
        }
    }

    private suspend fun <T> runWriteTx(alreadyInTransaction: Boolean, block: suspend () -> T): T =
        if (alreadyInTransaction) block() else txRunner.inTransaction(block)

    private suspend fun loadRecentTransactions(capture: Capture, bill: ParsedBill): List<Transaction> {
        val anchor = minOf(capture.receivedAt, bill.occurredAt)
        val sinceMs = (anchor - CapturePipelineSupport.RECENT_DEDUP_LOOKBACK_MS).coerceAtLeast(0L)
        return txRepo.getRecent(sinceMs = sinceMs, limit = 200)
    }

    private sealed class MergeAttempt {
        data class Merged(val duplicate: DedupCheckResult.Duplicate) : MergeAttempt()
        data object TargetDeleted : MergeAttempt()
        data object RejectedAllowNew : MergeAttempt()
        data object StaleGeneration : MergeAttempt()
    }

    private suspend fun mergeCrossAppInTx(
        existingTxId: Long,
        enrichedMerchant: String?,
        correctedAmountCents: Long?,
        enrichedDiscountCents: Long?,
        incomingCapture: Capture,
        identities: List<TransactionIdentity>,
        eventKey: String?,
        receivedAtMs: Long,
    ): MergeAttempt {
        val existing = txRepo.getById(existingTxId) ?: return MergeAttempt.TargetDeleted
        if (correctedAmountCents != null) {
            if (existing.type != TransactionKind.EXPENSE ||
                correctedAmountCents !in 1L until existing.amountCents ||
                txRepo.getLinkedRefunds(existing.id).isNotEmpty()
            ) {
                return MergeAttempt.RejectedAllowNew
            }
        }
        val isIncomingExplicitNonBank = CaptureDedupMarkerSupport.isExplicitNonBankCapture(
            existing.type, incomingCapture.origin, incomingCapture.text,
        ) && !CaptureDedupMarkerSupport.hasBankConfirmedMarker(identityRepo.getByTransactionId(existing.id))
        val mergedIdentities = CaptureDedupMarkerSupport.withInternalMarkers(
            identities, explicitNonBank = isIncomingExplicitNonBank,
        )
        CapturePipelineSupport.mergeIdentitiesSafely(existingTxId, mergedIdentities, identityRepo)
        if (isIncomingExplicitNonBank) markTracked(explicitWalletBalanceTxAtMs, existingTxId)
        val enriched = applyMerchantEnrichment(existingTxId, enrichedMerchant)
        val upgradeAccount = correctedAmountCents != null && existing.accountId == null
        val upgradedAccount = if (upgradeAccount ||
            correctedAmountCents != null ||
            (enrichedDiscountCents != null && enrichedDiscountCents != existing.discountCents)
        ) {
            mergeMutator.applyEnrichmentInTx(
                txId = existingTxId,
                incomingCapture = incomingCapture,
                upgradeAccount = upgradeAccount,
                correctedAmountCents = correctedAmountCents,
                newDiscountCents = enrichedDiscountCents,
            )
        } else {
            null
        }
        if (eventKey != null) {
            captureEventRepo.remember(eventKey, receivedAtMs)
        }
        val summary = findSummary(existingTxId) ?: return MergeAttempt.TargetDeleted
        return MergeAttempt.Merged(
            DedupCheckResult.Duplicate(
                existing = summary,
                enrichedMerchant = enriched,
                upgradedAccountName = upgradedAccount,
                correctedAmountCents = correctedAmountCents,
                enrichedDiscountCents = enrichedDiscountCents?.takeIf { it > 0L && correctedAmountCents == null },
            ),
        )
    }

    private suspend fun mergeBankCrossSourceInTx(
        existingTxId: Long,
        enrichedMerchant: String?,
        upgradeAccountFromIncoming: Boolean,
        silent: Boolean,
        bankConfirmed: Boolean,
        correctedAmountCents: Long?,
        newDiscountCents: Long?,
        bankCapture: Capture,
        identities: List<TransactionIdentity>,
        eventKey: String?,
    ): MergeAttempt {
        val existing = txRepo.getById(existingTxId) ?: return MergeAttempt.TargetDeleted
        val existingIds = identityRepo.getByTransactionId(existing.id)
        val alreadyConfirmedInDb = CaptureDedupMarkerSupport.hasBankConfirmedMarker(existingIds)
        if (CrossAppDedupCoordinator.isBankTierOrigin(bankCapture.origin) &&
            !CrossAppDedupCoordinator.isBankTierOrigin(existing.origin) &&
            CaptureDedupMarkerSupport.hasExplicitNonBankMarker(existingIds)
        ) {
            return MergeAttempt.RejectedAllowNew
        }
        if (correctedAmountCents != null) {
            if (existing.type != TransactionKind.EXPENSE ||
                correctedAmountCents !in 1L until existing.amountCents ||
                alreadyConfirmedInDb ||
                existing.note.contains(DISCOUNT_RECONCILE_NOTE_MARKER) ||
                txRepo.getLinkedRefunds(existing.id).isNotEmpty()
            ) {
                return MergeAttempt.RejectedAllowNew
            }
        }
        val markExplicitNonBank = !bankConfirmed && !alreadyConfirmedInDb &&
            CaptureDedupMarkerSupport.isExplicitNonBankCapture(existing.type, bankCapture.origin, bankCapture.text)
        val mergedIdentities = CaptureDedupMarkerSupport.withInternalMarkers(
            identities, bankConfirmed = bankConfirmed, explicitNonBank = markExplicitNonBank,
        )
        CapturePipelineSupport.mergeIdentitiesSafely(
            txId = existingTxId,
            incoming = mergedIdentities,
            identityRepo = identityRepo,
        )
        val enriched = applyMerchantEnrichment(existingTxId, enrichedMerchant)
        val upgradedAccount = if (upgradeAccountFromIncoming ||
            correctedAmountCents != null ||
            (newDiscountCents != null && newDiscountCents != existing.discountCents)
        ) {
            mergeMutator.applyEnrichmentInTx(
                txId = existingTxId,
                incomingCapture = bankCapture,
                upgradeAccount = upgradeAccountFromIncoming,
                correctedAmountCents = correctedAmountCents,
                newDiscountCents = newDiscountCents,
            )
        } else {
            null
        }
        if (bankConfirmed) {
            markTracked(bankConfirmedTxAtMs, existingTxId)
        } else if (markExplicitNonBank) {
            markTracked(explicitWalletBalanceTxAtMs, existingTxId)
        }
        if (eventKey != null) {
            captureEventRepo.remember(eventKey, bankCapture.receivedAt)
        }
        val summary = findSummary(existingTxId) ?: return MergeAttempt.TargetDeleted
        return MergeAttempt.Merged(
            DedupCheckResult.Duplicate(
                existing = summary,
                enrichedMerchant = enriched,
                silentMerge = silent,
                upgradedAccountName = upgradedAccount,
                correctedAmountCents = correctedAmountCents,
                enrichedDiscountCents = newDiscountCents?.takeIf { it > 0L && correctedAmountCents == null },
            ),
        )
    }

    private suspend fun applyMerchantEnrichment(txId: Long, enrichedMerchant: String?): String? {
        if (enrichedMerchant.isNullOrBlank()) return null
        txRepo.updateMerchant(txId, enrichedMerchant, clock.nowMillis())
        return enrichedMerchant
    }
}

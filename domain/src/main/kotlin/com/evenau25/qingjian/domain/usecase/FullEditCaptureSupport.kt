/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain.usecase

import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.CrossAppDedupCoordinator
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate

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

/** Shared card-hint extraction and Layer-2 follow-up absorption guards for [FullEditCaptureCommitter]. */
internal object FullEditCaptureSupport {
    fun extractCardHint(origin: String, vararg textParts: String?): Pair<String?, String?> {
        val pkg = origin.removePrefix(ParsedBankNotification.ORIGIN_PREFIX)
            .takeIf { origin.startsWith(ParsedBankNotification.ORIGIN_PREFIX) }
        val text = textParts.asSequence().filterNotNull().filter(String::isNotBlank).joinToString("\n")
        val hint = BankCardHintExtractor.extract(text, originPackage = pkg)
        val bankId = hint?.bankId ?: pkg?.let(BankNotificationApp::byPackage)
            ?.takeUnless { it.isSmsCarrier || it.isWalletNotify }?.id
        return hint?.cardTail to bankId
    }

    /**
     * Layer-2 DB-backed absorption guard (`R01` + `A04` + `A07`):
     * Refuses to absorb a follow-up into [existing] whenever:
     * - scoped identities conflict in the same namespace;
     * - an incoming bank-tier alert targets an already bank-confirmed transaction (or a same-channel
     *   bank alert without a shared scoped identity);
     * - either side carries explicit non-bank evidence opposing a bank-tier alert;
     * - explicit 4-digit card tails or concrete issuing banks disagree.
     */
    fun canAbsorbFollowUp(
        existing: Transaction,
        existingIds: List<TransactionIdentity>,
        incomingIds: List<TransactionIdentity>,
        capture: Capture,
        existingAccount: Account?,
        alreadyConfirmedBefore: Set<Long>,
        explicitWalletIds: Set<Long>,
    ): Boolean {
        if (TransactionIdentities.hasSameScopeConflict(existingIds, incomingIds)) return false
        val sharesScopedIdentity = TransactionIdentities.dedupIdentities(incomingIds).any { inc ->
            val scopes = TransactionIdentities.lookupScopes(inc.scope)
            existingIds.any { ex -> ex.value == inc.value && ex.scope in scopes }
        }
        if (sharesScopedIdentity) return true

        val incomingChannel = CrossAppDedupCoordinator.classifySourceChannel(capture.origin)
        val existingChannel = CrossAppDedupCoordinator.classifySourceChannel(existing.origin)
        val incomingIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(capture.origin)
        val existingIsBankTier = CrossAppDedupCoordinator.isBankTierOrigin(existing.origin)

        if (incomingIsBankTier && existing.id in alreadyConfirmedBefore) return false
        if (incomingIsBankTier && existingIsBankTier && incomingChannel == existingChannel) return false
        if (existing.type == TransactionKind.REFUND && incomingIsBankTier && existingIsBankTier) return false

        val existingExplicitNonBank = existing.id in explicitWalletIds ||
            SubChannelResolver.hasSubChannelAlias(existingAccount?.name.orEmpty(), existingAccount?.note.orEmpty())
        val incomingExplicitNonBank = SubChannelResolver.hasExplicitNonBankMethod(capture.text)
        if (incomingIsBankTier && !existingIsBankTier && existingExplicitNonBank) return false
        if (existingIsBankTier && !incomingIsBankTier && incomingExplicitNonBank) return false

        val (existingTail, existingBankRaw) = extractCardHint(
            existing.origin, existingAccount?.name, existingAccount?.note, existing.merchant, existing.note,
        )
        val (incomingTail, incomingBankRaw) = extractCardHint(capture.origin, capture.text)
        if (existingTail != null && incomingTail != null && existingTail != incomingTail) return false
        val existingBankId = CrossAppDedupCoordinator.resolveConcreteBankId(existingBankRaw, existing.origin, existing.merchant)
        val incomingBankId = CrossAppDedupCoordinator.resolveConcreteBankId(incomingBankRaw, capture.origin, capture.text)
        if (existingBankId != null && incomingBankId != null && existingBankId != incomingBankId) return false

        return true
    }
}

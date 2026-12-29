/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import com.evenau25.qingjian.core.BankCrossSourceDecision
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
import com.evenau25.qingjian.core.RecentTransferLeg
import com.evenau25.qingjian.core.SubChannelResolver
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.TransferMatchDecision
import com.evenau25.qingjian.core.bank.BankCardHintExtractor
import com.evenau25.qingjian.core.bank.BankNotificationApp
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.core.platforms.MeituanFamilySupport
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import kotlin.math.abs

internal enum class OverlayMatchKind { SAME_PAYMENT, TRANSFER_PAIR }

/**
 * Pure `:core`-SSOT candidate matching helpers extracted from [PendingOverlayDedupCoordinator]
 * so both files remain cleanly under the 500 LOC cap with zero behavioral divergence.
 */
internal object PendingOverlayMatchSupport {
    private const val DUAL_PATH_REFUND_WINDOW_MS: Long = 10L * 60L * 1_000L

    fun matchCandidates(
        existing: PendingCaptureCandidate,
        incoming: PendingCaptureCandidate,
        includeTransfer: Boolean,
    ): OverlayMatchKind? {
        if (!incoming.eventKey.isNullOrBlank() && incoming.eventKey == existing.eventKey) {
            return OverlayMatchKind.SAME_PAYMENT
        }
        if (hasOverlappingScopedIdentity(existing, incoming)) {
            return OverlayMatchKind.SAME_PAYMENT
        }
        if (existing.type == TransactionKind.REFUND || incoming.type == TransactionKind.REFUND) {
            return if (matchesDualPathRefund(existing, incoming)) OverlayMatchKind.SAME_PAYMENT else null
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
            if (cross is CrossAppDedupDecision.SuppressDuplicate) return OverlayMatchKind.SAME_PAYMENT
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
        if (bankDecision is BankCrossSourceDecision.MergeIntoExisting) return OverlayMatchKind.SAME_PAYMENT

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
            return OverlayMatchKind.SAME_PAYMENT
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
            if (transfer is TransferMatchDecision.MergeIntoTransfer) return OverlayMatchKind.TRANSFER_PAIR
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
}

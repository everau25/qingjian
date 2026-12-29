/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import kotlin.math.abs

/**
 * Pure-JVM discount reconciliation & stacked cross-app exact-gross arithmetic rules
 * shared by [CrossAppDedupCoordinator].
 *
 * Strict anti-false-merge boundaries (Q6 稳健防串单版):
 * - Forward 30s reconciliation ONLY (`existing.amountCents > incoming.amountCents`) from
 *   `BANK_APP` / `BANK_SMS` / same-wallet `WALLET_NOTIFY` onto an unconfirmed `EXPENSE`.
 * - NEVER performs reverse guessing when a larger screen capture arrives after a smaller bank debit.
 * - Stacked two-app dedup is allowed ONLY with exact cent-for-cent gross arithmetic proof
 *   (`lowSide.discountCents > 0L && lowSide.amountCents + lowSide.discountCents == highSide.amountCents`).
 */
internal object DiscountReconciliationRules {
    /**
     * Evaluates two-app cross-app dedup (`{meituan, taobao, jd, pdd, douyin}` <-> `{wechat, alipay}`),
     * supporting:
     * - (d1) Exact same actual amount within [windowMs] (propagates `discountCents` when existing == 0).
     * - (d2) Exact-gross stacked discount within [windowMs] in BOTH arrival orders:
     *   - Wallet booked first `(A_low, D_wallet > 0)` and Merchant returns with `A_high == A_low + D_wallet`
     *     -> keep `A_low`, stack `newDiscountCents = D_wallet + incoming.discountCents`.
     *   - Merchant booked first `(A_high, D_merchant)` and Wallet arrives with `A_low < A_high`, `D_wallet > 0`,
     *     `A_low + D_wallet == A_high` -> correct `amountCents = A_low`, stack `newDiscountCents = D_merchant + D_wallet`.
     */
    fun evaluateCrossApp(
        incoming: IncomingPostCashierDetection,
        recentExternalPayments: List<ConfirmedExternalPayment>,
        windowMs: Long,
        normalizeProvider: (String) -> String?,
        selectBetterMerchant: (String, String) -> String?,
    ): CrossAppDedupDecision {
        if (incoming.isInternalWalletPayment) return CrossAppDedupDecision.AllowNew
        if (incoming.direction != Direction.EXPENSE || incoming.amountCents <= 0L) {
            return CrossAppDedupDecision.AllowNew
        }
        val incomingProvider = normalizeProvider(incoming.provider) ?: return CrossAppDedupDecision.AllowNew
        val incomingIsPostCashier = incomingProvider in CrossAppDedupCoordinator.POST_CASHIER_MERCHANT_PROVIDERS
        val incomingIsExternalWallet = incomingProvider in CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS
        if (!incomingIsPostCashier && !incomingIsExternalWallet) {
            return CrossAppDedupDecision.AllowNew
        }

        val effectiveWindow = windowMs.coerceAtLeast(0L)
        val incomingDiscount = incoming.discountCents.coerceAtLeast(0L)

        // (d1) Exact actual-amount match (Merchant after External Wallet).
        if (incomingIsPostCashier) {
            val exact = recentExternalPayments
                .asSequence()
                .filter { existing ->
                    normalizeProvider(existing.provider) in CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS &&
                        existing.direction == Direction.EXPENSE &&
                        existing.amountCents == incoming.amountCents &&
                        abs(incoming.occurredAtMs - existing.occurredAtMs) <= effectiveWindow
                }
                .minWithOrNull(
                    compareBy<ConfirmedExternalPayment> { abs(incoming.occurredAtMs - it.occurredAtMs) }
                        .thenByDescending { it.occurredAtMs }
                        .thenByDescending { it.txId },
                )
            if (exact != null) {
                val enrichedDiscount = if (exact.discountCents == 0L && incomingDiscount > 0L) {
                    incomingDiscount.takeIf { it <= Money.MAX_CENTS - exact.amountCents }
                } else {
                    null
                }
                return CrossAppDedupDecision.SuppressDuplicate(
                    existingTxId = exact.txId,
                    enrichedMerchantIfBetter = selectBetterMerchant(exact.merchant, incoming.merchant),
                    enrichedDiscountCents = enrichedDiscount,
                )
            }

            // (d2a) Wallet arrived first (A_low, D_wallet > 0); Merchant returns with exact gross A_high == A_low + D_wallet.
            val stackedWalletFirst = recentExternalPayments
                .asSequence()
                .filter { existing ->
                    normalizeProvider(existing.provider) in CrossAppDedupCoordinator.EXTERNAL_WALLET_PROVIDERS &&
                        existing.direction == Direction.EXPENSE &&
                        existing.discountCents > 0L &&
                        existing.amountCents < incoming.amountCents &&
                        safeSumEquals(existing.amountCents, existing.discountCents, incoming.amountCents) &&
                        abs(incoming.occurredAtMs - existing.occurredAtMs) <= effectiveWindow
                }
                .minWithOrNull(
                    compareBy<ConfirmedExternalPayment> { abs(incoming.occurredAtMs - it.occurredAtMs) }
                        .thenByDescending { it.occurredAtMs }
                        .thenByDescending { it.txId },
                )
            if (stackedWalletFirst != null) {
                val stackedDiscount = safeAddDiscount(
                    baseCents = stackedWalletFirst.discountCents,
                    extraCents = incomingDiscount,
                    actualCents = stackedWalletFirst.amountCents,
                )
                return CrossAppDedupDecision.SuppressDuplicate(
                    existingTxId = stackedWalletFirst.txId,
                    enrichedMerchantIfBetter = selectBetterMerchant(stackedWalletFirst.merchant, incoming.merchant),
                    enrichedDiscountCents = stackedDiscount?.takeIf { it > stackedWalletFirst.discountCents },
                )
            }
        }

        // (d1b) Exact actual-amount match (External Wallet after Merchant — symmetric to d1).
        if (incomingIsExternalWallet) {
            val exactMerchantFirst = recentExternalPayments
                .asSequence()
                .filter { existing ->
                    normalizeProvider(existing.provider) in CrossAppDedupCoordinator.POST_CASHIER_MERCHANT_PROVIDERS &&
                        existing.direction == Direction.EXPENSE &&
                        existing.amountCents == incoming.amountCents &&
                        abs(incoming.occurredAtMs - existing.occurredAtMs) <= effectiveWindow &&
                        !hasConflictingConcreteMerchants(existing.merchant, incoming.merchant)
                }
                .minWithOrNull(
                    compareBy<ConfirmedExternalPayment> { abs(incoming.occurredAtMs - it.occurredAtMs) }
                        .thenByDescending { it.occurredAtMs }
                        .thenByDescending { it.txId },
                )
            if (exactMerchantFirst != null) {
                val enrichedDiscount = if (exactMerchantFirst.discountCents == 0L && incomingDiscount > 0L) {
                    incomingDiscount.takeIf { it <= Money.MAX_CENTS - exactMerchantFirst.amountCents }
                } else {
                    null
                }
                return CrossAppDedupDecision.SuppressDuplicate(
                    existingTxId = exactMerchantFirst.txId,
                    enrichedMerchantIfBetter = selectBetterMerchant(exactMerchantFirst.merchant, incoming.merchant),
                    enrichedDiscountCents = enrichedDiscount,
                )
            }
        }

        // (d2b) Merchant arrived first (A_high, D_merchant >= 0); External Wallet arrives with A_low + D_wallet == A_high.
        if (incomingIsExternalWallet && incomingDiscount > 0L) {
            val stackedMerchantFirst = recentExternalPayments
                .asSequence()
                .filter { existing ->
                    normalizeProvider(existing.provider) in CrossAppDedupCoordinator.POST_CASHIER_MERCHANT_PROVIDERS &&
                        existing.direction == Direction.EXPENSE &&
                        !existing.hasLinkedRefunds &&
                        !existing.alreadyBankConfirmed &&
                        incoming.amountCents < existing.amountCents &&
                        safeSumEquals(incoming.amountCents, incomingDiscount, existing.amountCents) &&
                        abs(incoming.occurredAtMs - existing.occurredAtMs) <= effectiveWindow &&
                        !hasConflictingConcreteMerchants(existing.merchant, incoming.merchant)
                }
                .minWithOrNull(
                    compareBy<ConfirmedExternalPayment> { abs(incoming.occurredAtMs - it.occurredAtMs) }
                        .thenByDescending { it.occurredAtMs }
                        .thenByDescending { it.txId },
                )
            if (stackedMerchantFirst != null) {
                val stackedDiscount = safeAddDiscount(
                    baseCents = stackedMerchantFirst.discountCents,
                    extraCents = incomingDiscount,
                    actualCents = incoming.amountCents,
                ) ?: return CrossAppDedupDecision.AllowNew
                return CrossAppDedupDecision.SuppressDuplicate(
                    existingTxId = stackedMerchantFirst.txId,
                    enrichedMerchantIfBetter = selectBetterMerchant(stackedMerchantFirst.merchant, incoming.merchant),
                    correctedAmountCents = incoming.amountCents,
                    enrichedDiscountCents = stackedDiscount,
                )
            }
        }

        return CrossAppDedupDecision.AllowNew
    }

    /**
     * Strict 30s one-directional forward discount reconciliation for NFC / instant-discount payments
     * (e.g. Alipay NFC pre-discount ¥15.00 -> ABC bank or Alipay actual debit ¥13.94).
     *
     * Guardrails:
     * - Strictly one-directional: incoming must be `BANK_APP`, `BANK_SMS`, or same-wallet `WALLET_NOTIFY`.
     *   Larger incoming `SCREEN_CAPTURE` after a smaller bank debit ALWAYS returns `AllowNew`.
     * - Rejects non-EXPENSE, higher/equal amounts, transfer-labeled transactions, linked refunds,
     *   already bank-confirmed transactions, explicit non-bank sub-channels / explicit 余额/零钱 OCR rows,
     *   conflicting card tails / banks, conflicting concrete merchants, and same-wallet stacking onto
     *   an already-discounted screen capture.
     * - Bank-tier alerts MUST carry at least one positive anchor (matching 4-digit card tail,
     *   matching concrete bank ID, matching concrete merchant, or exact explicit notification discount
     *   `incomingAmountCents + incomingDiscountCents == existing.amountCents`).
     * - Without exact explicit discount proof, refuses absurd wipeouts (> 50% off AND > ¥5.00 drop).
     */
    fun evaluateForwardDiscountReconciliation(
        incomingChannel: CrossSourceChannel,
        incomingOrigin: String,
        incomingDirection: Direction,
        incomingAmountCents: Long,
        incomingOccurredAtMs: Long,
        incomingReceivedAtMs: Long?,
        incomingMerchant: String,
        incomingDiscountCents: Long,
        incomingIsExplicitTransfer: Boolean,
        normIncomingTail: String?,
        resolvedIncomingBankId: String?,
        recentTransactions: List<ConfirmedExternalPayment>,
        discountWindowMs: Long,
        classifyChannel: (String, Boolean?) -> CrossSourceChannel,
        isBankTier: (CrossSourceChannel) -> Boolean,
        normalizeCardTail: (String?) -> String?,
        resolveConcreteBankId: (String?, String, String) -> String?,
        normalizeProvider: (String) -> String?,
        selectBetterMerchant: (String, String) -> String?,
    ): BankCrossSourceDecision {
        if (incomingDirection != Direction.EXPENSE || incomingAmountCents <= 0L) {
            return BankCrossSourceDecision.AllowNew
        }
        if (incomingIsExplicitTransfer) return BankCrossSourceDecision.AllowNew
        val incomingIsBankTier = isBankTier(incomingChannel)
        val incomingIsWalletNotify = incomingChannel == CrossSourceChannel.WALLET_NOTIFY
        if (!incomingIsBankTier && !incomingIsWalletNotify) return BankCrossSourceDecision.AllowNew

        val effectiveWindow = discountWindowMs.coerceAtLeast(0L)
        val arrivalNow = incomingReceivedAtMs ?: incomingOccurredAtMs
        val incomingProviderKey = normalizeProvider(incomingOrigin)
        val normalizedIncomingDiscount = incomingDiscountCents.coerceAtLeast(0L)

        val matched = recentTransactions
            .asSequence()
            .filter { existing ->
                val existingChannel = classifyChannel(existing.provider, null)
                val channelEligible = if (incomingIsBankTier) {
                    existingChannel == CrossSourceChannel.SCREEN_CAPTURE ||
                        existingChannel == CrossSourceChannel.WALLET_NOTIFY
                } else {
                    existingChannel == CrossSourceChannel.SCREEN_CAPTURE &&
                        existing.discountCents == 0L &&
                        incomingProviderKey != null &&
                        normalizeProvider(existing.provider) == incomingProviderKey
                }
                if (!channelEligible) return@filter false
                if (existing.direction != Direction.EXPENSE || incomingAmountCents >= existing.amountCents) {
                    return@filter false
                }
                if (existing.alreadyBankConfirmed || existing.hasLinkedRefunds || existing.isExplicitTransfer) {
                    return@filter false
                }
                if (hasConflictingConcreteMerchants(existing.merchant, incomingMerchant)) {
                    return@filter false
                }

                val deltaDiscount = existing.amountCents - incomingAmountCents
                val hasExactExplicitDiscount = normalizedIncomingDiscount > 0L &&
                    normalizedIncomingDiscount == deltaDiscount
                if (normalizedIncomingDiscount > 0L && !hasExactExplicitDiscount) {
                    return@filter false
                }

                if (incomingIsBankTier) {
                    if (existing.hasExplicitNonBankMethod) return@filter false
                    val normExistingTail = normalizeCardTail(existing.cardTail)
                    if (normIncomingTail != null && normExistingTail != null && normIncomingTail != normExistingTail) {
                        return@filter false
                    }
                    val resolvedExistingBankId = resolveConcreteBankId(existing.bankId, existing.provider, existing.merchant)
                    if (resolvedIncomingBankId != null && resolvedExistingBankId != null &&
                        resolvedIncomingBankId != resolvedExistingBankId
                    ) {
                        return@filter false
                    }
                    val sameCardTail = normIncomingTail != null && normExistingTail != null &&
                        normIncomingTail == normExistingTail
                    val sameBank = resolvedIncomingBankId != null && resolvedExistingBankId != null &&
                        resolvedIncomingBankId == resolvedExistingBankId
                    val sameConcreteMerchant = hasMatchingConcreteMerchants(existing.merchant, incomingMerchant)
                    if (!sameCardTail && !sameBank && !sameConcreteMerchant && !hasExactExplicitDiscount) {
                        return@filter false
                    }
                }

                if (!hasExactExplicitDiscount && isAbsurdUnverifiedDiscount(existing.amountCents, deltaDiscount)) {
                    return@filter false
                }

                val existingArrival = existing.capturedAtMs ?: existing.occurredAtMs
                val arrivalDelta = arrivalNow - existingArrival
                if (arrivalDelta < -CrossAppDedupCoordinator.DISCOUNT_RECONCILE_ARRIVAL_SLACK_MS ||
                    arrivalDelta > effectiveWindow
                ) {
                    return@filter false
                }
                val occurredDelta = incomingOccurredAtMs - existing.occurredAtMs
                occurredDelta in -CrossAppDedupCoordinator.DISCOUNT_RECONCILE_MAX_PAST_DRIFT_MS..effectiveWindow
            }
            .minWithOrNull(
                compareBy<ConfirmedExternalPayment> { abs(arrivalNow - (it.capturedAtMs ?: it.occurredAtMs)) }
                    .thenByDescending { it.occurredAtMs }
                    .thenByDescending { it.txId },
            ) ?: return BankCrossSourceDecision.AllowNew

        val deltaDiscount = matched.amountCents - incomingAmountCents
        val totalDiscount = safeAddDiscount(
            baseCents = matched.discountCents,
            extraCents = deltaDiscount,
            actualCents = incomingAmountCents,
        ) ?: return BankCrossSourceDecision.AllowNew

        val existingChannel = classifyChannel(matched.provider, null)
        val existingTail = normalizeCardTail(matched.cardTail)
        val enrichedMerchant = selectBetterMerchant(matched.merchant, incomingMerchant)
        val upgradeAccount = incomingIsBankTier &&
            (!isBankTier(existingChannel) || (existingTail == null && normIncomingTail != null))
        return BankCrossSourceDecision.MergeIntoExisting(
            existingTxId = matched.txId,
            enrichedMerchantIfBetter = enrichedMerchant,
            upgradeAccountFromIncoming = upgradeAccount,
            silent = false,
            bankConfirmed = incomingIsBankTier || isBankTier(existingChannel),
            correctedAmountCents = incomingAmountCents,
            originalAmountCents = matched.amountCents,
            newDiscountCents = totalDiscount,
        )
    }

    /**
     * Returns true ONLY when BOTH merchants are concrete, non-generic store names that match
     * or contain each other (e.g. `"星巴克"` and `"星巴克(软件园店)"`).
     */
    fun hasMatchingConcreteMerchants(existingMerchant: String, incomingMerchant: String): Boolean {
        if (CrossAppDedupCoordinator.isGenericExternalMerchant(existingMerchant) ||
            CrossAppDedupCoordinator.isGenericExternalMerchant(incomingMerchant)
        ) {
            return false
        }
        val left = CrossAppDedupCoordinator.normalizeMerchantKey(existingMerchant)
        val right = CrossAppDedupCoordinator.normalizeMerchantKey(incomingMerchant)
        if (left.length < 2 || right.length < 2) return false
        return left == right || left.contains(right) || right.contains(left)
    }

    /**
     * Returns true ONLY when BOTH merchants are concrete, non-generic store names that neither match
     * nor contain each other (e.g. `"星巴克"` vs `"中国移动"`). Generic wallet/bank labels never conflict.
     */
    fun hasConflictingConcreteMerchants(existingMerchant: String, incomingMerchant: String): Boolean {
        if (CrossAppDedupCoordinator.isGenericExternalMerchant(existingMerchant) ||
            CrossAppDedupCoordinator.isGenericExternalMerchant(incomingMerchant)
        ) {
            return false
        }
        val left = CrossAppDedupCoordinator.normalizeMerchantKey(existingMerchant)
        val right = CrossAppDedupCoordinator.normalizeMerchantKey(incomingMerchant)
        if (left.length < 2 || right.length < 2) return false
        if (left == right || left.contains(right) || right.contains(left)) return false
        return true
    }

    private const val UNVERIFIED_SMALL_DISCOUNT_CENTS: Long = 500L

    private fun isAbsurdUnverifiedDiscount(existingAmountCents: Long, deltaDiscount: Long): Boolean {
        if (deltaDiscount <= UNVERIFIED_SMALL_DISCOUNT_CENTS) return false
        return deltaDiscount > existingAmountCents / 2L
    }

    private fun safeSumEquals(a: Long, b: Long, expected: Long): Boolean {
        if (a < 0L || b < 0L || expected < 0L) return false
        return expected >= a && (expected - a) == b
    }

    private fun safeAddDiscount(baseCents: Long, extraCents: Long, actualCents: Long): Long? {
        if (baseCents < 0L || extraCents < 0L || actualCents <= 0L) return null
        val maxAllowed = Money.MAX_CENTS - actualCents
        if (baseCents > maxAllowed || extraCents > maxAllowed - baseCents) return null
        return baseCents + extraCents
    }
}

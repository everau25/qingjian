/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import kotlin.math.abs

/** Existing single-leg expense or income transaction candidate for internal-transfer pairing. */
data class RecentTransferLeg(
    val txId: Long,
    val direction: Direction,
    val amountCents: Long,
    val accountId: Long?,
    val isLiabilityAccount: Boolean,
    val occurredAtMs: Long,
    val merchant: String,
    val note: String,
    val origin: String,
    val hasLinkedRefunds: Boolean = false,
    val discountCents: Long = 0L,
)

/** Incoming single-leg capture candidate evaluated for internal transfer / repayment detection. */
data class IncomingTransferLeg(
    val direction: Direction,
    val amountCents: Long,
    val accountId: Long?,
    val isLiabilityAccount: Boolean,
    val occurredAtMs: Long,
    val merchant: String,
    val rawText: String,
    val origin: String,
    val discountCents: Long = 0L,
)

/** Outcome of internal-transfer / credit-card repayment detection. */
sealed class TransferMatchDecision {
    data object None : TransferMatchDecision()

    /**
     * Matched an opposite-direction leg on a DIFFERENT account within 5 minutes ->
     * upgrade existing transaction atomically into a `TRANSFER` from [fromAccountId] to [toAccountId].
     */
    data class MergeIntoTransfer(
        val existingTxId: Long,
        val fromAccountId: Long,
        val toAccountId: Long,
        val label: String,
    ) : TransferMatchDecision()

    /**
     * Single-leg explicit repayment/withdrawal/recharge cue detected with no matching counterpart yet ->
     * mark `REVIEW` with [label] so monthly expense/income reports are not silently polluted.
     */
    data class SingleLegTransferHint(
        val label: String,
    ) : TransferMatchDecision()
}

/**
 * Pure-JVM detector for credit card repayments, wallet withdrawals/recharges, and self-transfers
 * across two accounts so they become clean `TRANSFER` records instead of double-counting both
 * expense and income.
 */
object InternalTransferMatcher {
    const val TRANSFER_PAIR_WINDOW_MS: Long = 5 * 60_000L

    private val explicitRepaymentCue = Regex(
        "信用卡还款|还信用卡|信用卡自动还款|花呗还款|还花呗|白条还款|还白条|月付还款|分付还款|还款成功|还款入账",
    )
    private val explicitWithdrawalOrRechargeCue = Regex(
        "零钱提现|提现到银行卡|余额提现|银行卡提现|零钱充值|充值到零钱|转入余额宝|转出余额宝|转入零钱通|转出零钱通|本人账户互转|自有账户互转",
    )
    private val bankSelfTransferCue = Regex(
        "跨行转[入出]|网银转[入出]|手机银行转[入出]|他行转[入出]|转账|汇款|提现|充值|还款|银联入账",
    )
    private val repaymentEvidenceCue = Regex(
        "还款|还信用卡|还花呗|还白条|跨行转[入出]|网银转[入出]|手机银行转[入出]|他行转[入出]|转账|汇款|转出|转入|银联入账|云闪付|本人账户|自有账户|账单还款|欠款",
    )
    private val nonTransferLegCue = Regex(
        "退款|退货|退回|撤消|撤销|冲正|返现|利息|结息|代发工资|工资(?!卡)|薪资|奖金|补贴|红包|理财收益|分红",
    )
    private val transferMerchantCue = Regex(
        "还款|还信用卡|还花呗|还白条|转账|转出|转入|汇出|汇入|提现|充值|银行|信用卡|储蓄卡|借记卡|花呗|白条|月付|分付|云闪付|银联|自有账户|本人账户|零钱通|余额宝",
    )

    fun evaluate(
        incoming: IncomingTransferLeg,
        recentLegs: List<RecentTransferLeg>,
        windowMs: Long = TRANSFER_PAIR_WINDOW_MS,
    ): TransferMatchDecision {
        if (incoming.amountCents <= 0L || incoming.discountCents > 0L) return TransferMatchDecision.None
        val effectiveWindow = windowMs.coerceAtLeast(0L)
        val incomingText = "${incoming.merchant} ${incoming.rawText}"
        val incomingExplicitLabel = if (nonTransferLegCue.containsMatchIn(normalize(incomingText))) {
            null
        } else {
            detectExplicitLabel(incomingText)
        }

        if (incoming.accountId != null) {
            val paired = recentLegs
                .asSequence()
                .filter { existing ->
                    !existing.hasLinkedRefunds &&
                        existing.discountCents == 0L &&
                        existing.accountId != null &&
                        existing.accountId != incoming.accountId &&
                        existing.direction != incoming.direction &&
                        existing.amountCents == incoming.amountCents &&
                        abs(incoming.occurredAtMs - existing.occurredAtMs) <= effectiveWindow &&
                        hasTransferEvidence(incoming, incomingText, incomingExplicitLabel, existing)
                }
                .minWithOrNull(
                    compareBy<RecentTransferLeg> { abs(incoming.occurredAtMs - it.occurredAtMs) }
                        .thenByDescending { it.occurredAtMs }
                        .thenByDescending { it.txId },
                )

            val existingAccId = paired?.accountId
            if (paired != null && existingAccId != null) {
                val (fromId, toId) = if (incoming.direction == Direction.EXPENSE) {
                    incoming.accountId to existingAccId
                } else {
                    existingAccId to incoming.accountId
                }
                val existingLabel = detectExplicitLabel("${paired.merchant} ${paired.note}")
                val isRepayment = (incoming.direction == Direction.INCOME && incoming.isLiabilityAccount) ||
                    (paired.direction == Direction.INCOME && paired.isLiabilityAccount) ||
                    incomingExplicitLabel == LABEL_REPAYMENT ||
                    existingLabel == LABEL_REPAYMENT
                val label = when {
                    isRepayment -> LABEL_REPAYMENT
                    incomingExplicitLabel != null -> incomingExplicitLabel
                    existingLabel != null -> existingLabel
                    else -> LABEL_INTERNAL_TRANSFER
                }
                return TransferMatchDecision.MergeIntoTransfer(
                    existingTxId = paired.txId,
                    fromAccountId = fromId,
                    toAccountId = toId,
                    label = label,
                )
            }
        }

        if (incomingExplicitLabel != null) {
            return TransferMatchDecision.SingleLegTransferHint(incomingExplicitLabel)
        }
        return TransferMatchDecision.None
    }

    fun detectExplicitLabel(text: String): String? {
        if (text.isBlank()) return null
        val norm = normalize(text)
        return when {
            explicitRepaymentCue.containsMatchIn(norm) -> LABEL_REPAYMENT
            explicitWithdrawalOrRechargeCue.containsMatchIn(norm) -> LABEL_INTERNAL_TRANSFER
            else -> null
        }
    }

    private fun hasTransferEvidence(
        incoming: IncomingTransferLeg,
        incomingText: String,
        incomingExplicitLabel: String?,
        existing: RecentTransferLeg,
    ): Boolean {
        val normIncomingText = normalize(incomingText)
        val existingText = "${existing.merchant} ${existing.note}"
        val normExistingText = normalize(existingText)

        // Refunds, cashback, interest, salary, or reversals MUST NEVER merge as internal transfers/repayments.
        if (nonTransferLegCue.containsMatchIn(normIncomingText) ||
            nonTransferLegCue.containsMatchIn(normExistingText)
        ) {
            return false
        }

        val existingExplicitLabel = detectExplicitLabel(normExistingText)
        val incomingMerchantOk = isTransferCompatibleMerchant(incoming.merchant) || incomingExplicitLabel != null
        val existingMerchantOk = isTransferCompatibleMerchant(existing.merchant) || existingExplicitLabel != null
        if (!incomingMerchantOk || !existingMerchantOk) {
            return false
        }

        if (incomingExplicitLabel != null || existingExplicitLabel != null) return true

        // Asset outflow + Liability inflow within 5 min requires positive repayment/transfer evidence
        // on at least one leg (never unconditionally merge unrelated retail spend + credit inflow).
        val incomingPaysExistingLiability = incoming.direction == Direction.EXPENSE &&
            !incoming.isLiabilityAccount &&
            existing.direction == Direction.INCOME &&
            existing.isLiabilityAccount
        val existingPaysIncomingLiability = existing.direction == Direction.EXPENSE &&
            !existing.isLiabilityAccount &&
            incoming.direction == Direction.INCOME &&
            incoming.isLiabilityAccount
        if ((incomingPaysExistingLiability || existingPaysIncomingLiability) &&
            (repaymentEvidenceCue.containsMatchIn(normIncomingText) || repaymentEvidenceCue.containsMatchIn(normExistingText))
        ) {
            return true
        }

        // Both legs are bank / bank-card transfers and carry explicit bank-transfer phrasing.
        val incomingBankOrigin = incoming.origin.startsWith("bank_notify:") ||
            incoming.origin.endsWith(PaymentApps.ABC_BANK)
        val existingBankOrigin = existing.origin.startsWith("bank_notify:") ||
            existing.origin.endsWith(PaymentApps.ABC_BANK)
        if (incomingBankOrigin && existingBankOrigin &&
            (bankSelfTransferCue.containsMatchIn(normIncomingText) || bankSelfTransferCue.containsMatchIn(normExistingText))
        ) {
            return true
        }
        return false
    }

    private fun isTransferCompatibleMerchant(merchant: String): Boolean {
        val trimmed = normalize(merchant).trim()
        if (trimmed.isEmpty()) return true
        if (CrossAppDedupCoordinator.isGenericExternalMerchant(trimmed)) return true
        return transferMerchantCue.containsMatchIn(trimmed)
    }

    const val LABEL_REPAYMENT: String = "信用卡/信用还款"
    const val LABEL_INTERNAL_TRANSFER: String = "账户互转"
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core.bookkeeping

import com.evenau25.qingjian.core.Money
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

enum class AccountType { ASSET, LIABILITY }

enum class TransactionKind { EXPENSE, INCOME, TRANSFER, REFUND }

/** Signed balance deltas applied to source and optional destination accounts. */
data class AccountEffect(
    val fromAccountDeltaCents: Long,
    val toAccountDeltaCents: Long = 0L,
)

data class AccountBalanceSnapshot(
    val type: AccountType,
    val balanceCents: Long,
    val includedInAssets: Boolean = true,
)

data class BudgetProgress(
    val spentCents: Long,
    val limitCents: Long,
    val remainingCents: Long,
    val ratio: Double,
    val overBudget: Boolean,
)

/**
 * Pure-JVM integer-cent bookkeeping math.
 * Never uses Double/Float for currency representation or rounding, and always formats with `Locale.ROOT`.
 */
object BookkeepingMath {
    fun parseCents(input: String): Long? = Money.parseCents(input)

    fun formatCents(cents: Long, includeSymbol: Boolean = false): String {
        val raw = BigDecimal.valueOf(cents, 2).setScale(2).toPlainString()
        if (!includeSymbol) return raw
        return if (raw.startsWith("-")) "-¥${raw.substring(1)}" else "¥$raw"
    }

    /**
     * Formats signed cents cleanly and NEVER emits `"--"`.
     * Positive -> `"+12.34"` / `"+¥12.34"`, Zero -> `"0.00"` / `"¥0.00"`, Negative -> `"-12.34"` / `"-¥12.34"`.
     */
    fun formatSignedCents(cents: Long, includeSymbol: Boolean = false): String {
        val symbol = if (includeSymbol) "¥" else ""
        if (cents == 0L) return "${symbol}0.00"
        val magnitude = BigDecimal.valueOf(cents, 2).abs().setScale(2).toPlainString()
        return if (cents > 0L) "+$symbol$magnitude" else "-$symbol$magnitude"
    }

    /**
     * Computes exact signed account balance deltas for every combination of
     * [AccountType] × [TransactionKind].
     *
     * Accounting sign convention:
     * - For [AccountType.ASSET]: balance represents owned funds (expense `-`, income/refund `+`).
     * - For [AccountType.LIABILITY]: balance represents debt owed (expense `+`, income/refund `-`).
     * - For [TransactionKind.TRANSFER]: `from == to` ([sameAccount]) strictly yields `(0L, 0L)`;
     *   otherwise net worth (`assets - liabilities`) is invariant across all 4 account-type pairs.
     */
    fun computeAccountEffect(
        kind: TransactionKind,
        amountCents: Long,
        fromType: AccountType,
        toType: AccountType? = null,
        sameAccount: Boolean = false,
    ): AccountEffect {
        require(amountCents in 0L..Money.MAX_CENTS) { "金额超出允许范围：$amountCents" }
        if (amountCents == 0L) return AccountEffect(0L, 0L)
        return when (kind) {
            TransactionKind.EXPENSE -> AccountEffect(
                fromAccountDeltaCents = singleAccountDelta(fromType, amountCents, isOutflow = true),
            )
            TransactionKind.INCOME,
            TransactionKind.REFUND,
            -> AccountEffect(
                fromAccountDeltaCents = singleAccountDelta(fromType, amountCents, isOutflow = false),
            )
            TransactionKind.TRANSFER -> {
                if (sameAccount) return AccountEffect(0L, 0L)
                val destType = requireNotNull(toType) { "转账必须指定转入账户类型" }
                AccountEffect(
                    fromAccountDeltaCents = singleAccountDelta(fromType, amountCents, isOutflow = true),
                    toAccountDeltaCents = singleAccountDelta(destType, amountCents, isOutflow = false),
                )
            }
        }
    }

    fun safeAddBalance(currentCents: Long, deltaCents: Long): Long {
        val next = Math.addExact(currentCents, deltaCents)
        require(next in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户余额超出范围" }
        return next
    }

    /**
     * Single Source of Truth validating transaction `discountCents`:
     * - Always non-negative (`>= 0L`).
     * - Strictly `0L` for `INCOME`, `TRANSFER`, and `REFUND`.
     * - For `EXPENSE`, allows `discountCents > amountCents` (e.g. heavy coupons) while keeping
     *   derived `originalAmountCents = amountCents + discountCents <= Money.MAX_CENTS`.
     */
    fun validateDiscountCents(
        kind: TransactionKind,
        amountCents: Long,
        discountCents: Long,
    ) {
        require(discountCents >= 0L) { "优惠金额不能为负数" }
        if (kind != TransactionKind.EXPENSE) {
            require(discountCents == 0L) { "仅支出账单支持记录优惠金额" }
        }
        require(amountCents in 0L..Money.MAX_CENTS) { "金额超出允许范围：$amountCents" }
        require(discountCents <= Money.MAX_CENTS - amountCents) { "原价金额超出支持上限" }
    }

    /** Derives pre-discount original amount (`amountCents + discountCents`) via overflow-checked [Math.addExact]. */
    fun originalAmountCents(amountCents: Long, discountCents: Long): Long {
        require(amountCents >= 0L && discountCents >= 0L) { "金额与优惠不可为负" }
        return Math.addExact(amountCents, discountCents)
    }

    /** Net expense after subtracting refunded cents, clamped at `>= 0L`. */
    fun netExpenseCents(grossExpenseCents: Long, refundedCents: Long): Long {
        require(grossExpenseCents >= 0L && refundedCents >= 0L) { "支出与退款金额不可为负" }
        return (grossExpenseCents - refundedCents).coerceAtLeast(0L)
    }

    /** Overflow-safe net expense across collections of expense and refund amounts (ignoring transfers). */
    fun netExpenseCents(expenseCents: Iterable<Long>, refundCents: Iterable<Long>): Long {
        var gross = BigInteger.ZERO
        for (value in expenseCents) {
            require(value >= 0L) { "支出金额不可为负" }
            gross = gross.add(BigInteger.valueOf(value))
        }
        var refunded = BigInteger.ZERO
        for (value in refundCents) {
            require(value >= 0L) { "退款金额不可为负" }
            refunded = refunded.add(BigInteger.valueOf(value))
        }
        val net = gross.subtract(refunded).max(BigInteger.ZERO)
        return net.min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact()
    }

    /**
     * Computes budget progress safely:
     * - Never divides by zero (`limitCents <= 0L` yields `ratio = 0.0`, `overBudget = false`).
     * - Clamps negative spent amounts to `0L`.
     * - Overflow-safe even near `Long.MAX_VALUE`.
     */
    fun budgetProgress(spentCents: Long, limitCents: Long): BudgetProgress {
        val safeSpent = spentCents.coerceAtLeast(0L)
        if (limitCents <= 0L) {
            return BudgetProgress(
                spentCents = safeSpent,
                limitCents = limitCents.coerceAtLeast(0L),
                remainingCents = 0L,
                ratio = 0.0,
                overBudget = false,
            )
        }
        val ratio = BigDecimal.valueOf(safeSpent)
            .divide(BigDecimal.valueOf(limitCents), 6, RoundingMode.HALF_UP)
            .toDouble()
            .coerceAtLeast(0.0)
        val remaining = BigInteger.valueOf(limitCents)
            .subtract(BigInteger.valueOf(safeSpent))
            .max(BigInteger.valueOf(Long.MIN_VALUE))
            .min(BigInteger.valueOf(Long.MAX_VALUE))
            .longValueExact()
        return BudgetProgress(
            spentCents = safeSpent,
            limitCents = limitCents,
            remainingCents = remaining,
            ratio = ratio,
            overBudget = safeSpent > limitCents,
        )
    }

    /** Computes net worth (`sum(ASSET) - sum(LIABILITY)`) for accounts included in assets. */
    fun netWorthCents(accounts: Iterable<AccountBalanceSnapshot>): Long {
        var total = BigInteger.ZERO
        for (account in accounts) {
            if (!account.includedInAssets) continue
            val value = BigInteger.valueOf(account.balanceCents)
            total = when (account.type) {
                AccountType.ASSET -> total.add(value)
                AccountType.LIABILITY -> total.subtract(value)
            }
        }
        return total
            .max(BigInteger.valueOf(Long.MIN_VALUE))
            .min(BigInteger.valueOf(Long.MAX_VALUE))
            .longValueExact()
    }

    private fun singleAccountDelta(type: AccountType, amountCents: Long, isOutflow: Boolean): Long {
        val assetDelta = if (isOutflow) -amountCents else amountCents
        return if (type == AccountType.LIABILITY) -assetDelta else assetDelta
    }
}

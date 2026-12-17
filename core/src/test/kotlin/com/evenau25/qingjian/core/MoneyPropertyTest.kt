/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

import com.evenau25.qingjian.core.bookkeeping.AccountBalanceSnapshot
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.enum
import org.junit.Test
import java.util.Locale
import kotlin.math.abs

class MoneyPropertyTest {
    private val fixedDecimalRegex = Regex("^\\d+\\.\\d{2}$")

    @Test
    fun `BUG-CORE-01 cent format display and parseCents round-trip across locales`() = runBugProperty(
        bugId = "BUG-CORE-01",
        testName = "money_round_trip_across_locales",
    ) { config ->
        checkAll(config, SyntheticArbs.nonNegativeCents(), SyntheticArbs.locale()) { cents, locale ->
            val previous = Locale.getDefault()
            try {
                Locale.setDefault(locale)
                val formatted = Money.format(cents)
                formatted shouldMatch fixedDecimalRegex
                Money.parseCents(formatted) shouldBe cents

                val displayed = Money.display(cents)
                Money.parseCents(displayed) shouldBe cents

                BookkeepingMath.formatCents(cents, includeSymbol = false) shouldBe formatted
                val withSymbol = BookkeepingMath.formatCents(cents, includeSymbol = true)
                withSymbol shouldBe "¥$formatted"
                BookkeepingMath.parseCents(withSymbol) shouldBe cents
            } finally {
                Locale.setDefault(previous)
            }
        }
    }

    @Test
    fun `BUG-CORE-01 currency prefixes suffixes and grouped thousands parse cleanly`() = runBugProperty(
        bugId = "BUG-CORE-01",
        testName = "money_prefixes_suffixes_grouped",
    ) { config ->
        val prefixes = Arb.element("", "¥", "￥", "RMB", "CNY", "人民币", "RMB ¥", "人民币￥")
        val suffixes = Arb.element("", "元", " 元")
        checkAll(config, SyntheticArbs.nonNegativeCents(), prefixes, suffixes, Arb.boolean()) { cents, prefix, suffix, grouped ->
            val raw = Money.format(cents)
            val body = if (grouped) groupThousands(raw) else raw
            val decorated = " $prefix$body$suffix "
            Money.parseCents(decorated) shouldBe cents
        }
    }

    @Test
    fun `BUG-CORE-01 malformed amount strings are always rejected`() = runBugProperty(
        bugId = "BUG-CORE-01",
        testName = "money_rejects_malformed_inputs",
    ) { config ->
        checkAll(config, SyntheticArbs.malformedAmountString()) { bad ->
            Money.parseCents(bad).shouldBeNull()
            BookkeepingMath.parseCents(bad).shouldBeNull()
        }
    }

    @Test
    fun `BUG-CORE-01 BookkeepingMath signed formatting never emits double minus and preserves magnitude`() = runBugProperty(
        bugId = "BUG-CORE-01",
        testName = "signed_cents_formatting_invariants",
    ) { config ->
        val signedCents = Arb.long(-Money.MAX_CENTS..Money.MAX_CENTS)
            .withEdgecases(-Money.MAX_CENTS, -1990L, -100L, -1L, 0L, 1L, 100L, 1990L, Money.MAX_CENTS)
        checkAll(config, signedCents, Arb.boolean(), SyntheticArbs.locale()) { cents, withSymbol, locale ->
            val previous = Locale.getDefault()
            try {
                Locale.setDefault(locale)
                val formatted = BookkeepingMath.formatSignedCents(cents, includeSymbol = withSymbol)
                formatted shouldNotContain "--"
                formatted shouldNotContain "++"
                formatted shouldNotContain ","
                when {
                    cents == 0L -> formatted shouldBe if (withSymbol) "¥0.00" else "0.00"
                    cents > 0L -> {
                        formatted.startsWith("+").shouldBeTrue()
                        Money.parseCents(formatted.removePrefix("+")) shouldBe cents
                    }
                    else -> {
                        formatted.startsWith("-").shouldBeTrue()
                        Money.parseCents(formatted.removePrefix("-")) shouldBe abs(cents)
                    }
                }
            } finally {
                Locale.setDefault(previous)
            }
        }
    }

    @Test
    fun `BUG-CORE-01 BookkeepingMath computeAccountEffect conserves net worth across all account pairs`() = runBugProperty(
        bugId = "BUG-CORE-01",
        testName = "account_effect_net_worth_conservation",
    ) { config ->
        checkAll(
            config,
            Exhaustive.enum<AccountType>(),
            Exhaustive.enum<AccountType>(),
            Exhaustive.enum<TransactionKind>(),
            SyntheticArbs.nonNegativeCents(),
        ) { fromType, toType, kind, amount ->
            val initFrom = 1_000_000L
            val initTo = 500_000L
            val beforeNet = BookkeepingMath.netWorthCents(
                listOf(
                    AccountBalanceSnapshot(fromType, initFrom),
                    AccountBalanceSnapshot(toType, initTo),
                ),
            )
            if (kind == TransactionKind.TRANSFER) {
                val same = BookkeepingMath.computeAccountEffect(kind, amount, fromType, toType, sameAccount = true)
                same.fromAccountDeltaCents shouldBe 0L
                same.toAccountDeltaCents shouldBe 0L

                val effect = BookkeepingMath.computeAccountEffect(kind, amount, fromType, toType, sameAccount = false)
                val afterNet = BookkeepingMath.netWorthCents(
                    listOf(
                        AccountBalanceSnapshot(fromType, initFrom + effect.fromAccountDeltaCents),
                        AccountBalanceSnapshot(toType, initTo + effect.toAccountDeltaCents),
                    ),
                )
                afterNet shouldBe beforeNet
            } else {
                val effect = BookkeepingMath.computeAccountEffect(kind, amount, fromType)
                effect.toAccountDeltaCents shouldBe 0L
                val afterNet = BookkeepingMath.netWorthCents(
                    listOf(
                        AccountBalanceSnapshot(fromType, initFrom + effect.fromAccountDeltaCents),
                        AccountBalanceSnapshot(toType, initTo),
                    ),
                )
                val expectedDelta = if (kind == TransactionKind.EXPENSE) -amount else amount
                afterNet shouldBe (beforeNet + expectedDelta)
            }
        }
    }

    @Test
    fun `BUG-CORE-01 BookkeepingMath netExpenseCents and budgetProgress are monotonic and overflow-safe`() = runBugProperty(
        bugId = "BUG-CORE-01",
        testName = "net_expense_and_budget_progress_safety",
    ) { config ->
        val bigSpent = Arb.long(-1000L..Money.MAX_CENTS)
            .withEdgecases(-100L, 0L, 1L, 5000L, Money.MAX_CENTS, Long.MAX_VALUE)
        val bigLimit = Arb.long(-1000L..Money.MAX_CENTS)
            .withEdgecases(-100L, 0L, 1L, 5000L, Money.MAX_CENTS, Long.MAX_VALUE)
        checkAll(config, bigSpent, bigLimit) { spent, limit ->
            val progress = BookkeepingMath.budgetProgress(spent, limit)
            progress.ratio.isFinite().shouldBeTrue()
            progress.ratio.isNaN().shouldBeFalse()
            progress.ratio shouldBeGreaterThanOrEqual 0.0
            if (limit <= 0L) {
                progress.ratio shouldBe 0.0
                progress.overBudget.shouldBeFalse()
            } else {
                val clampedSpent = spent.coerceAtLeast(0L)
                progress.overBudget shouldBe (clampedSpent > limit)
                if (clampedSpent < Long.MAX_VALUE - 100L) {
                    val higher = BookkeepingMath.budgetProgress(clampedSpent + 100L, limit)
                    higher.ratio shouldBeGreaterThanOrEqual progress.ratio
                }
            }
        }

        val expenseList = Arb.list(Arb.long(0L..Money.MAX_CENTS), 0..10)
        val refundList = Arb.list(Arb.long(0L..Money.MAX_CENTS), 0..10)
        checkAll(config, expenseList, refundList) { expenses, refunds ->
            val net = BookkeepingMath.netExpenseCents(expenses, refunds)
            (net >= 0L).shouldBeTrue()
        }
    }

    private fun groupThousands(fixedDecimal: String): String {
        val parts = fixedDecimal.split('.')
        val digits = parts[0]
        val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
        return "$grouped.${parts[1]}"
    }
}

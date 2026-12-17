/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.AccountBalanceSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test

/**
 * `BUG-DOM-03`: Refund net-expense & transfer isolation property tests.
 * - Multiple partial/full/excess refunds `R_1..R_k` on original expense `E`: `ΣR_i > E` rejected.
 * - Editing `E` below `ΣR_i` (or changing `E.type` while refunds exist) rejected.
 * - Refunds NEVER inflate `totalIncomeCents`; `netExpenseCents == E - ΣR_i >= 0`.
 * - Transfers change income, expense, and category stats by exact `0L` and preserve net worth.
 */
class RefundAndTransferMathPropertyTest {

    @Test
    fun `BUG-DOM-03 partial full excess refunds and original expense edits obey exact cap and never inflate income`() = runBugProperty(
        bugId = "BUG-DOM-03",
        testName = "refund_cap_edit_guard_and_net_expense",
    ) { config ->
        checkAll(
            config,
            Arb.long(1L..1_000_000L),
            Arb.list(Arb.long(1L..500_000L), 1..15),
            Arb.enum<AccountType>(),
            Arb.long(1L..1_500_000L),
            Arb.boolean(),
        ) { origAmount, refundAttempts, accType, candidateEditAmount, cascadeDeleteAtEnd ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val initBalance = 2_000_000L
            val acc = db.seedAccount("a", "主账户", accType, initBalance)

            val orig = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmount,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = clock.nowMillis(),
                ),
            )

            var acceptedRefundSum = 0L
            for (rAmt in refundAttempts) {
                clock.advanceMillis(100L)
                val before = db.snapshot()
                val draft = TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = rAmt,
                    refundOfId = orig.id,
                    occurredAtMs = clock.nowMillis(),
                )
                if (acceptedRefundSum + rAmt > origAmount) {
                    shouldThrow<DomainValidationException> { fixture.commit.add(draft) }
                    db.snapshot() shouldBe before
                } else {
                    val saved = fixture.commit.add(draft)
                    saved.refundOfId shouldBe orig.id
                    saved.accountId shouldBe orig.accountId
                    saved.categoryId shouldBe orig.categoryId
                    acceptedRefundSum += rAmt
                }
            }

            // Refund-of-refund must always be rejected.
            db.txRepo.getLinkedRefunds(orig.id).firstOrNull()?.let { firstRefund ->
                val before = db.snapshot()
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.REFUND,
                            amountCents = 1L,
                            refundOfId = firstRefund.id,
                            occurredAtMs = clock.nowMillis(),
                        ),
                    )
                }
                db.snapshot() shouldBe before
            }

            // Check stats before edit: totalIncome == 0, netExpense == origAmount - acceptedRefundSum >= 0.
            val stats = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, clock.today())
            stats.totalIncomeCents shouldBe 0L
            stats.grossExpenseCents shouldBe origAmount
            stats.refundedCents shouldBe acceptedRefundSum
            stats.netExpenseCents shouldBe (origAmount - acceptedRefundSum)
            stats.netExpenseCents shouldBeGreaterThanOrEqual 0L
            stats.categoryBreakdown.sumOf { it.amountCents } shouldBe stats.netExpenseCents

            // Editing original expense below ΣR_i or changing type while refunds exist must be rejected.
            val beforeEdit = db.snapshot()
            val editDraft = TransactionDraft(
                uid = orig.uid,
                ledgerId = basics.ledgerId,
                type = TransactionKind.EXPENSE,
                amountCents = candidateEditAmount,
                categoryId = basics.foodCategoryId,
                accountId = acc.id,
                occurredAtMs = clock.nowMillis(),
            )
            var currentOrigAmount = origAmount
            if (acceptedRefundSum > 0L && candidateEditAmount < acceptedRefundSum) {
                shouldThrow<DomainValidationException> { fixture.commit.update(orig.id, editDraft) }
                db.snapshot() shouldBe beforeEdit
            } else {
                fixture.commit.update(orig.id, editDraft)
                currentOrigAmount = candidateEditAmount
            }

            if (acceptedRefundSum > 0L) {
                val beforeTypeChange = db.snapshot()
                shouldThrow<DomainValidationException> {
                    fixture.commit.update(
                        orig.id,
                        editDraft.copy(type = TransactionKind.INCOME, amountCents = currentOrigAmount),
                    )
                }
                db.snapshot() shouldBe beforeTypeChange
            }

            // Verify stats & exact account balance after edit.
            val statsAfter = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, clock.today())
            statsAfter.totalIncomeCents shouldBe 0L
            statsAfter.netExpenseCents shouldBe (currentOrigAmount - acceptedRefundSum)
            val expectedBalance = if (accType == AccountType.ASSET) {
                initBalance - (currentOrigAmount - acceptedRefundSum)
            } else {
                initBalance + (currentOrigAmount - acceptedRefundSum)
            }
            db.accountRepo.getById(acc.id)!!.balanceCents shouldBe expectedBalance

            // Deleting original expense with refunds must reject without cascade, and restore init balance with cascade.
            if (acceptedRefundSum > 0L) {
                val beforeDel = db.snapshot()
                shouldThrow<DomainValidationException> { fixture.commit.delete(orig.id, cascadeRefunds = false) }
                db.snapshot() shouldBe beforeDel
            }
            if (cascadeDeleteAtEnd || acceptedRefundSum == 0L) {
                fixture.commit.delete(orig.id, cascadeRefunds = true).shouldBeTrue()
                db.txRepo.getAll() shouldBe emptyList()
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe initBalance
            }
        }
    }

    @Test
    fun `BUG-DOM-03 random transfers across ASSET and LIABILITY leave income expense category stats and net worth invariant`() = runBugProperty(
        bugId = "BUG-DOM-03",
        testName = "transfers_zero_stats_effect_and_net_worth_invariant",
    ) { config ->
        val transferArb = Arb.bind(Arb.int(0..3), Arb.int(0..3), SyntheticArbs.realisticBillCents()) { f, t, amt ->
            Triple(f, t, amt)
        }
        checkAll(
            config,
            SyntheticArbs.realisticBillCents(),
            SyntheticArbs.realisticBillCents(),
            Arb.list(transferArb, 1..30),
        ) { baseExpense, baseIncome, transfers ->
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()

            val accounts = listOf(
                db.seedAccount("a0", "资产0", AccountType.ASSET, 5_000_000L, includeInNetWorth = true),
                db.seedAccount("a1", "资产1", AccountType.ASSET, 3_000_000L, includeInNetWorth = true),
                db.seedAccount("l0", "负债0", AccountType.LIABILITY, 1_000_000L, includeInNetWorth = true),
                db.seedAccount("l1", "负债1", AccountType.LIABILITY, 500_000L, includeInNetWorth = true),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = baseExpense,
                    categoryId = basics.foodCategoryId,
                    accountId = accounts[0].id,
                    occurredAtMs = clock.nowMillis(),
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.INCOME,
                    amountCents = baseIncome,
                    categoryId = basics.fallbackIncomeCategoryId,
                    accountId = accounts[1].id,
                    occurredAtMs = clock.nowMillis(),
                ),
            )

            suspend fun currentNetWorth(): Long = BookkeepingMath.netWorthCents(
                db.accountRepo.getAll(true).map { AccountBalanceSnapshot(it.accountType, it.balanceCents, it.includeInNetWorth) },
            )

            val statsBefore = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, clock.today())
            val netWorthBefore = currentNetWorth()

            for ((f, t, amt) in transfers) {
                clock.advanceMillis(100L)
                if (f == t) continue
                val saved = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = amt,
                        categoryId = basics.foodCategoryId, // must be cleared to null
                        accountId = accounts[f].id,
                        toAccountId = accounts[t].id,
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
                saved.categoryId shouldBe null
            }

            val statsAfter = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, clock.today())
            statsAfter.grossExpenseCents shouldBe statsBefore.grossExpenseCents
            statsAfter.refundedCents shouldBe statsBefore.refundedCents
            statsAfter.netExpenseCents shouldBe statsBefore.netExpenseCents
            statsAfter.totalIncomeCents shouldBe statsBefore.totalIncomeCents
            statsAfter.netBalanceCents shouldBe statsBefore.netBalanceCents
            statsAfter.categoryBreakdown shouldBe statsBefore.categoryBreakdown
            statsAfter.incomeCategoryBreakdown shouldBe statsBefore.incomeCategoryBreakdown
            statsAfter.trendPoints shouldBe statsBefore.trendPoints
            currentNetWorth() shouldBe netWorthBefore
        }
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.AccountBalanceSnapshot
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.usecase.RefundCategoryPolicy
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.Exhaustive
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import io.kotest.property.exhaustive.boolean
import io.kotest.property.exhaustive.enum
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

    @Test
    fun `BUG-003 refund rejects cross-ledger linkage and POSTED refund on REVIEW parent while enforcing update invariants`() = runBugProperty(
        bugId = "BUG-003",
        testName = "refund_same_ledger_and_review_parent_guards",
    ) { config ->
        checkAll(
            config,
            Arb.long(2L..500_000L),
            Arb.enum<AccountType>(),
        ) { origAmount, accType ->
            val refundAmount = (origAmount / 2L).coerceAtLeast(1L)
            val clock = TestClockPort()
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val otherLedgerId = db.ledgerRepo.upsert(
                Ledger(id = 0L, uid = "ledger-b", name = "副账本", isDefault = false, sortOrder = 2),
            )
            val initBalance = 2_000_000L
            val acc = db.seedAccount("a", "主账户", accType, initBalance)

            val postedExpense = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmount,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = clock.nowMillis(),
                    reviewState = TransactionReviewState.POSTED,
                ),
            )
            val reviewExpense = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = origAmount,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = clock.nowMillis() + 10L,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )

            // 1. Cross-ledger refund MUST be rejected without mutating DB or balance.
            val beforeCrossLedger = db.snapshot()
            shouldThrow<DomainValidationException> {
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = otherLedgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundAmount,
                        refundOfId = postedExpense.id,
                        occurredAtMs = clock.nowMillis() + 20L,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
            }
            db.snapshot() shouldBe beforeCrossLedger

            // 2. POSTED refund on REVIEW parent MUST be rejected (prevents inflating balance out of thin air).
            val beforeReviewParentPosted = db.snapshot()
            shouldThrow<DomainValidationException> {
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundAmount,
                        refundOfId = reviewExpense.id,
                        occurredAtMs = clock.nowMillis() + 30L,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
            }
            db.snapshot() shouldBe beforeReviewParentPosted

            // 3. REVIEW refund on REVIEW parent is allowed with zero balance effect.
            val balanceBeforeReviewRefund = db.accountRepo.getById(acc.id)!!.balanceCents
            val reviewRefund = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmount,
                    refundOfId = reviewExpense.id,
                    occurredAtMs = clock.nowMillis() + 40L,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )
            reviewRefund.accountEffectCents shouldBe 0L
            db.accountRepo.getById(acc.id)!!.balanceCents shouldBe balanceBeforeReviewRefund

            // 4. Updating REVIEW refund to POSTED while parent is still REVIEW MUST be rejected.
            val beforePromote = db.snapshot()
            shouldThrow<DomainValidationException> {
                fixture.commit.update(
                    reviewRefund.id,
                    TransactionDraft(
                        uid = reviewRefund.uid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundAmount,
                        refundOfId = reviewExpense.id,
                        occurredAtMs = reviewRefund.occurredAtMs,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
            }
            db.snapshot() shouldBe beforePromote

            // 5. Same-ledger POSTED refund on POSTED expense succeeds; thereafter parent cannot move ledger or downgrade to REVIEW.
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = refundAmount,
                    refundOfId = postedExpense.id,
                    occurredAtMs = clock.nowMillis() + 50L,
                    reviewState = TransactionReviewState.POSTED,
                ),
            )
            val beforeParentMut = db.snapshot()
            shouldThrow<DomainValidationException> {
                fixture.commit.update(
                    postedExpense.id,
                    TransactionDraft(
                        uid = postedExpense.uid,
                        ledgerId = otherLedgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        occurredAtMs = postedExpense.occurredAtMs,
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
            }
            shouldThrow<DomainValidationException> {
                fixture.commit.update(
                    postedExpense.id,
                    TransactionDraft(
                        uid = postedExpense.uid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = origAmount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        occurredAtMs = postedExpense.occurredAtMs,
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
            }
            db.snapshot() shouldBe beforeParentMut
        }
    }

    @Test
    fun `REG-19 CommitTransactionUseCase resolveRefund sanitizes INCOME categoryId to original EXPENSE and preserves stats breakdown`() =
        runBugProperty(
            bugId = "REG-19",
            testName = "resolve_refund_category_direction_fallback_and_stats_integrity",
        ) { config ->
            checkAll(
                config,
                Arb.long(5_000L..80_000L),
                Arb.long(100L..4_000L),
                Arb.long(10_000L..50_000L),
            ) { foodCents, refundCents, rentCents ->
                val clock = TestClockPort()
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val rentCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_exp_rent", name = "房租", direction = Direction.EXPENSE, isSystem = false),
                )
                val archivedExpCatId = db.categoryRepo.upsert(
                    Category(uid = "cat_exp_old", name = "旧消费分类", direction = Direction.EXPENSE, isArchived = true),
                )
                val acc = db.seedAccount("a_reg19", "主账户", AccountType.ASSET, 500_000L)

                val foodExp = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = foodCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = rentCents,
                        categoryId = rentCatId,
                        accountId = acc.id,
                        occurredAtMs = clock.nowMillis() + 10L,
                    ),
                )

                // 1. Adding a REFUND with an INCOME categoryId MUST fall back to orig.categoryId (foodCategoryId).
                val saved = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = basics.fallbackIncomeCategoryId,
                        accountId = acc.id,
                        refundOfId = foodExp.id,
                        occurredAtMs = clock.nowMillis() + 20L,
                    ),
                )
                saved.categoryId shouldBe basics.foodCategoryId

                // Stats breakdown MUST deduct refund from 餐饮美食 (not bleed into 房租!).
                val stats = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, clock.today())
                stats.categoryBreakdown.first { it.categoryId == basics.foodCategoryId }.amountCents shouldBe (foodCents - refundCents)
                stats.categoryBreakdown.first { it.categoryId == rentCatId }.amountCents shouldBe rentCents

                // 2. Updating a REFUND with an INCOME categoryId also falls back to orig.categoryId.
                val updatedIncome = fixture.commit.update(
                    saved.id,
                    TransactionDraft(
                        uid = saved.uid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = basics.fallbackIncomeCategoryId,
                        accountId = acc.id,
                        refundOfId = foodExp.id,
                        occurredAtMs = saved.occurredAtMs,
                    ),
                )
                updatedIncome.categoryId shouldBe basics.foodCategoryId

                // 3. Valid EXPENSE categories (including archived historical EXPENSE categories) are preserved.
                val updatedArchivedExp = fixture.commit.update(
                    saved.id,
                    TransactionDraft(
                        uid = saved.uid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = archivedExpCatId,
                        accountId = acc.id,
                        refundOfId = foodExp.id,
                        occurredAtMs = saved.occurredAtMs,
                    ),
                )
                updatedArchivedExp.categoryId shouldBe archivedExpCatId

                // 4. Unknown/deleted draft category heals to valid EXPENSE original when present.
                val updatedDeletedCat = fixture.commit.update(
                    saved.id,
                    TransactionDraft(
                        uid = saved.uid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = 999_999L,
                        accountId = acc.id,
                        refundOfId = foodExp.id,
                        occurredAtMs = saved.occurredAtMs,
                    ),
                )
                updatedDeletedCat.categoryId shouldBe basics.foodCategoryId

                // 5. Uncategorized original + INCOME draft category falls back to null (never writes INCOME).
                val uncategorizedExp = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = foodCents,
                        categoryId = null,
                        accountId = acc.id,
                        occurredAtMs = clock.nowMillis() + 30L,
                    ),
                )
                val uncatRefund = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = basics.fallbackIncomeCategoryId,
                        accountId = acc.id,
                        refundOfId = uncategorizedExp.id,
                        occurredAtMs = clock.nowMillis() + 40L,
                    ),
                )
                uncatRefund.categoryId shouldBe null

                // 6. Legacy original with corrupted INCOME categoryId + null/INCOME refund draft falls back to null.
                val legacyCorruptedOrig = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = foodCents,
                        categoryId = basics.fallbackIncomeCategoryId,
                        accountId = acc.id,
                        occurredAtMs = clock.nowMillis() + 50L,
                    ),
                )
                val healedRefund = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = null,
                        accountId = acc.id,
                        refundOfId = legacyCorruptedOrig.id,
                        occurredAtMs = clock.nowMillis() + 60L,
                    ),
                )
                healedRefund.categoryId shouldBe null
            }
        }

    private enum class PolicyCategoryState {
        NULL,
        ACTIVE_EXPENSE,
        ARCHIVED_EXPENSE,
        INCOME,
        UNKNOWN,
        ;

        val isExpense: Boolean
            get() = this == ACTIVE_EXPENSE || this == ARCHIVED_EXPENSE
    }

    private data class PolicyFlags(
        val hasCategoryDirectory: Boolean,
        val preferOriginal: Boolean,
        val preserveUnknownLegacyId: Boolean,
        val shareIdWhenSameState: Boolean,
        val archivedIncome: Boolean,
    )

    @Test
    fun `REG-19 RefundCategoryPolicy SSOT contract holds across all category states flags and overloads`() =
        runBugProperty(
            bugId = "REG-19",
            testName = "refund_category_policy_ssot_matrix_and_overloads",
        ) { config ->
            suspend fun seedPolicyDirectory(
                baseId: Long,
                archivedIncome: Boolean,
            ): Pair<FakeDomainDatabase, Map<Long, Category>> {
                val db = FakeDomainDatabase()
                val seeded = listOf(
                    Category(id = baseId + 1L, uid = "cat_cand_exp_$baseId", name = "餐饮美食", direction = Direction.EXPENSE, isArchived = false),
                    Category(id = baseId + 2L, uid = "cat_orig_exp_$baseId", name = "交通出行", direction = Direction.EXPENSE, isArchived = false),
                    Category(id = baseId + 3L, uid = "cat_cand_arch_exp_$baseId", name = "旧餐饮", direction = Direction.EXPENSE, isArchived = true),
                    Category(id = baseId + 4L, uid = "cat_orig_arch_exp_$baseId", name = "旧交通", direction = Direction.EXPENSE, isArchived = true),
                    Category(id = baseId + 5L, uid = "cat_cand_inc_$baseId", name = "工资薪酬", direction = Direction.INCOME, isArchived = archivedIncome),
                    Category(id = baseId + 6L, uid = "cat_orig_inc_$baseId", name = "理财收益", direction = Direction.INCOME, isArchived = archivedIncome),
                )
                for (category in seeded) {
                    db.categoryRepo.upsert(category)
                }
                return db to seeded.associateBy { it.id }
            }

            suspend fun verifyPolicyCase(
                baseId: Long,
                candState: PolicyCategoryState,
                origState: PolicyCategoryState,
                flags: PolicyFlags,
                seeded: Pair<FakeDomainDatabase, Map<Long, Category>>? = null,
            ) {
                val (db, fullMap) = seeded ?: seedPolicyDirectory(baseId, flags.archivedIncome)
                val candActiveExpId = baseId + 1L
                val origActiveExpId = baseId + 2L
                val candArchivedExpId = baseId + 3L
                val origArchivedExpId = baseId + 4L
                val candIncomeId = baseId + 5L
                val origIncomeId = baseId + 6L
                val candUnknownId = baseId + 7L
                val origUnknownId = baseId + 8L

                val useSharedId = flags.shareIdWhenSameState && candState == origState
                fun idFor(state: PolicyCategoryState, isCandidate: Boolean): Long? = when (state) {
                    PolicyCategoryState.NULL -> null
                    PolicyCategoryState.ACTIVE_EXPENSE -> if (isCandidate || useSharedId) candActiveExpId else origActiveExpId
                    PolicyCategoryState.ARCHIVED_EXPENSE -> if (isCandidate || useSharedId) candArchivedExpId else origArchivedExpId
                    PolicyCategoryState.INCOME -> if (isCandidate || useSharedId) candIncomeId else origIncomeId
                    PolicyCategoryState.UNKNOWN -> if (isCandidate || useSharedId) candUnknownId else origUnknownId
                }

                val candId = idFor(candState, isCandidate = true)
                val origId = idFor(origState, isCandidate = false)
                val categoriesById = if (flags.hasCategoryDirectory) fullMap else emptyMap()
                val categoryRepo = if (flags.hasCategoryDirectory) db.categoryRepo else null

                val expected: Long? = when {
                    !flags.hasCategoryDirectory -> if (flags.preferOriginal) origId ?: candId else candId ?: origId
                    flags.preferOriginal && origState.isExpense -> origId
                    candState.isExpense -> candId
                    origState.isExpense -> origId
                    !flags.preserveUnknownLegacyId -> null
                    candState == PolicyCategoryState.UNKNOWN -> candId
                    origState == PolicyCategoryState.UNKNOWN -> origId
                    else -> null
                }

                val mapResult = RefundCategoryPolicy.resolve(
                    candidateCategoryId = candId,
                    originalCategoryId = origId,
                    categoriesById = categoriesById,
                    preferOriginal = flags.preferOriginal,
                    preserveUnknownLegacyId = flags.preserveUnknownLegacyId,
                )
                val repoResult = RefundCategoryPolicy.resolve(
                    candidateCategoryId = candId,
                    originalCategoryId = origId,
                    categoryRepo = categoryRepo,
                    preferOriginal = flags.preferOriginal,
                    preserveUnknownLegacyId = flags.preserveUnknownLegacyId,
                )
                val resolvedResult = RefundCategoryPolicy.resolveResolved(
                    candidateCategoryId = candId,
                    candidateDirection = candId?.let { categoriesById[it]?.direction },
                    originalCategoryId = origId,
                    originalDirection = origId?.let { categoriesById[it]?.direction },
                    hasCategoryDirectory = flags.hasCategoryDirectory,
                    preferOriginal = flags.preferOriginal,
                    preserveUnknownLegacyId = flags.preserveUnknownLegacyId,
                )

                mapResult shouldBe expected
                repoResult shouldBe expected
                resolvedResult shouldBe expected

                if (!flags.preferOriginal && !flags.preserveUnknownLegacyId) {
                    RefundCategoryPolicy.resolve(
                        candidateCategoryId = candId,
                        originalCategoryId = origId,
                        categoriesById = categoriesById,
                    ) shouldBe mapResult
                }
                if (!flags.preferOriginal && flags.preserveUnknownLegacyId) {
                    RefundCategoryPolicy.resolve(
                        candidateCategoryId = candId,
                        originalCategoryId = origId,
                        categoryRepo = categoryRepo,
                    ) shouldBe repoResult
                }

                // Core REG-19 invariant: when a category directory is available, an INCOME category is NEVER returned.
                if (flags.hasCategoryDirectory) {
                    val incomeIds = setOf(candIncomeId, origIncomeId)
                    (mapResult in incomeIds).shouldBeFalse()
                    (repoResult in incomeIds).shouldBeFalse()
                    (resolvedResult in incomeIds).shouldBeFalse()
                    mapResult?.let { fullMap[it]?.direction } shouldNotBe Direction.INCOME
                    repoResult?.let { fullMap[it]?.direction } shouldNotBe Direction.INCOME
                    resolvedResult?.let { fullMap[it]?.direction } shouldNotBe Direction.INCOME
                }
            }

            // 1. Exhaustive Cartesian check over all 5 * 5 * 2 * 2 * 2 = 200 state/flag combinations
            //    (plus same-ID equality fast-path when candidate & original share a state).
            val fixedBaseId = 100L
            val fixedSeeded = seedPolicyDirectory(fixedBaseId, archivedIncome = false)
            checkAll(
                Exhaustive.enum<PolicyCategoryState>(),
                Exhaustive.enum<PolicyCategoryState>(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
                Exhaustive.boolean(),
            ) { candState, origState, hasDirectory, preferOriginal, preserveUnknownLegacyId ->
                verifyPolicyCase(
                    baseId = fixedBaseId,
                    candState = candState,
                    origState = origState,
                    flags = PolicyFlags(
                        hasCategoryDirectory = hasDirectory,
                        preferOriginal = preferOriginal,
                        preserveUnknownLegacyId = preserveUnknownLegacyId,
                        shareIdWhenSameState = false,
                        archivedIncome = false,
                    ),
                    seeded = fixedSeeded,
                )
                if (candState == origState) {
                    verifyPolicyCase(
                        baseId = fixedBaseId,
                        candState = candState,
                        origState = origState,
                        flags = PolicyFlags(
                            hasCategoryDirectory = hasDirectory,
                            preferOriginal = preferOriginal,
                            preserveUnknownLegacyId = preserveUnknownLegacyId,
                            shareIdWhenSameState = true,
                            archivedIncome = false,
                        ),
                        seeded = fixedSeeded,
                    )
                }
            }

            // 2. Randomized property fuzzing across arbitrary ID ranges, same/distinct IDs, and active/archived INCOME.
            val flagsArb = Arb.bind(
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
            ) { hasDir, prefOrig, preserveUnknown, shareSameId, archivedInc ->
                PolicyFlags(
                    hasCategoryDirectory = hasDir,
                    preferOriginal = prefOrig,
                    preserveUnknownLegacyId = preserveUnknown,
                    shareIdWhenSameState = shareSameId,
                    archivedIncome = archivedInc,
                )
            }
            checkAll(
                config,
                Arb.long(1L..50_000L),
                Arb.enum<PolicyCategoryState>(),
                Arb.enum<PolicyCategoryState>(),
                flagsArb,
            ) { baseId, candState, origState, flags ->
                verifyPolicyCase(
                    baseId = baseId,
                    candState = candState,
                    origState = origState,
                    flags = flags,
                )
            }
        }
}

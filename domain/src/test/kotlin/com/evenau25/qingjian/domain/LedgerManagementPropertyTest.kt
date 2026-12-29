/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.MerchantMatchMode
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.RecurrenceFrequency
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecurringRule
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.domain.usecase.saveAccountValidated
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM unit & property-based suite verifying [LedgerManagementUseCase] and
 * `LedgerManagementRules` across accounts, categories, ledgers, budgets, recurring rules,
 * merchant rules, batch-delete ordering/atomicity, undo-restore, and edit-time learning.
 */
class LedgerManagementPropertyTest {

    private val baseMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
    private val baseEpochDay = LocalDate.of(2026, 6, 15).toEpochDay()

    private fun sampleRecurring(
        ledgerId: Long,
        accountId: Long,
        categoryId: Long?,
        name: String = "月租",
        amountCents: Long = 200_000L,
        toAccountId: Long? = null,
    ) = RecurringRule(
        uid = "",
        name = name,
        ledgerId = ledgerId,
        type = if (toAccountId != null) TransactionKind.TRANSFER else TransactionKind.EXPENSE,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = accountId,
        toAccountId = toAccountId,
        frequency = RecurrenceFrequency.MONTHLY,
        startEpochDay = baseEpochDay,
        nextDueEpochDay = baseEpochDay,
    )

    @Test
    fun `account save conserves balance delta strips ASSET liability fields enforces BUG-024 and handles delete-or-archive`() =
        runBugProperty(
            bugId = "PLAN-3A",
            testName = "accountLifecycleBalanceDeltaTypeGuardAndArchiveFallback",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                Arb.enum<AccountType>(),
                Arb.long(-500_000L..500_000L),
                Arb.long(-500_000L..500_000L),
                Arb.long(100L..100_000L),
                Arb.boolean(),
            ) { origType, initialCents, editedInitialCents, spendCents, useAsToAccount ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()

                // Blank name rejected
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveAccount(
                        Account(uid = "", name = "   ", nameNormalized = "", accountType = origType),
                    )
                }.message shouldBe "请输入账户名称"

                // Create strips liability-only fields when ASSET
                val id = fixture.manage.saveAccount(
                    Account(
                        uid = "",
                        name = "  主力账户  ",
                        nameNormalized = "",
                        accountType = origType,
                        iconKey = "card",
                        colorHex = "#112233",
                        initialBalanceCents = initialCents,
                        creditLimitCents = 800_000L,
                        billDay = 12,
                        repayDay = 28,
                        note = "  备注  ",
                    ),
                )
                val created = db.accountRepo.getById(id).shouldNotBeNull()
                created.name shouldBe "主力账户"
                created.note shouldBe "备注"
                created.balanceCents shouldBe initialCents
                created.uid.startsWith("acc_").shouldBeTrue()
                if (origType == AccountType.ASSET) {
                    created.creditLimitCents.shouldBeNull()
                    created.billDay.shouldBeNull()
                    created.repayDay.shouldBeNull()
                } else {
                    created.creditLimitCents shouldBe 800_000L
                    created.billDay shouldBe 12
                    created.repayDay shouldBe 28
                }

                // Duplicate normalized name rejected (active hint)
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveAccount(
                        Account(uid = "", name = " 主力账户 ", nameNormalized = "", accountType = AccountType.ASSET),
                    )
                }.message.shouldNotBeNull().shouldContain("已存在同名账户")

                // Post a transaction referencing this account (either accountId or toAccountId)
                val other = db.seedAccount("acc_other", "备用卡", AccountType.ASSET, 500_000L)
                if (useAsToAccount) {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.TRANSFER,
                            amountCents = spendCents,
                            accountId = other.id,
                            toAccountId = id,
                            occurredAtMs = baseMs,
                        ),
                    )
                } else {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = spendCents,
                            categoryId = basics.foodCategoryId,
                            accountId = id,
                            occurredAtMs = baseMs,
                        ),
                    )
                }
                val afterTx = db.accountRepo.getById(id).shouldNotBeNull()

                // Edit initial balance preserves exact diff on balanceCents and keeps blank icon/color fallback
                clock.advanceMillis(1_000L)
                fixture.manage.saveAccount(
                    afterTx.copy(
                        iconKey = "",
                        colorHex = "",
                        initialBalanceCents = editedInitialCents,
                    ),
                )
                val edited = db.accountRepo.getById(id).shouldNotBeNull()
                edited.balanceCents shouldBe afterTx.balanceCents + (editedInitialCents - initialCents)
                edited.iconKey shouldBe "card"
                edited.colorHex shouldBe "#112233"

                // BUG-024: switching ASSET <-> LIABILITY with history MUST fail
                val flippedType = if (origType == AccountType.ASSET) AccountType.LIABILITY else AccountType.ASSET
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveAccount(edited.copy(accountType = flippedType))
                }.message.shouldNotBeNull().shouldContain("历史流水")

                // deleteOrArchiveAccount auto-archives referenced account (returns false)
                clock.advanceMillis(1_000L)
                fixture.manage.deleteOrArchiveAccount(id).shouldBeFalse()
                val archived = db.accountRepo.getById(id).shouldNotBeNull()
                archived.isArchived.shouldBeTrue()
                archived.updatedAtMs shouldBe clock.nowMillis()

                // Archived duplicate collision mentions recovery
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveAccount(
                        Account(uid = "", name = "主力账户", nameNormalized = "", accountType = AccountType.ASSET),
                    )
                }.message.shouldNotBeNull().shouldContain("已归档")

                // restoreAccount restores and is idempotent on already active account
                clock.advanceMillis(1_000L)
                val restored = fixture.manage.restoreAccount(id)
                restored.isArchived.shouldBeFalse()
                restored.updatedAtMs shouldBe clock.nowMillis()
                val restoredAgain = fixture.manage.restoreAccount(id)
                restoredAgain shouldBe restored

                // Unreferenced account hard-deletes (returns true); recurring-referenced auto-archives
                val freeAcc = db.seedAccount("acc_free", "临时钱包", AccountType.ASSET, 0L)
                fixture.manage.deleteOrArchiveAccount(freeAcc.id).shouldBeTrue()
                db.accountRepo.getById(freeAcc.id).shouldBeNull()

                val recAcc = db.seedAccount("acc_rec", "周期扣款卡", AccountType.ASSET, 0L)
                fixture.manage.saveRecurringRule(sampleRecurring(basics.ledgerId, recAcc.id, basics.foodCategoryId))
                fixture.manage.deleteOrArchiveAccount(recAcc.id).shouldBeFalse()
                db.accountRepo.getById(recAcc.id).shouldNotBeNull().isArchived.shouldBeTrue()
            }
        }

    @Test
    fun `category save uniqueness opposite-direction allowance system guard FK auto-archive and restore`() =
        runBugProperty(
            bugId = "PLAN-3A",
            testName = "categoryLifecycleUniquenessSystemGuardAndArchive",
            iterations = 40,
        ) { config ->
            checkAll(config, Arb.enum<Direction>()) { dir ->
                val opposite = if (dir == Direction.EXPENSE) Direction.INCOME else Direction.EXPENSE
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("acc_1", "钱包", AccountType.ASSET, 100_000L)

                shouldThrow<DomainValidationException> {
                    fixture.manage.saveCategory(Category(uid = "", name = "  ", direction = dir))
                }.message shouldBe "请输入分类名称"

                val catId = fixture.manage.saveCategory(Category(uid = "", name = "  咖啡  ", direction = dir))
                db.categoryRepo.getById(catId).shouldNotBeNull().name shouldBe "咖啡"

                // Same name in same direction rejected
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveCategory(Category(uid = "", name = "咖啡", direction = dir))
                }.message.shouldNotBeNull().shouldContain("已存在分类")

                // Same name in opposite direction allowed
                val oppId = fixture.manage.saveCategory(Category(uid = "", name = "咖啡", direction = opposite))
                db.categoryRepo.getById(oppId).shouldNotBeNull().direction shouldBe opposite

                // System category cannot be deleted
                shouldThrow<DomainValidationException> {
                    fixture.manage.deleteCategory(basics.fallbackExpenseCategoryId)
                }.message shouldBe "系统默认兜底分类不可删除"

                // Unreferenced custom category hard-deletes (returns true)
                fixture.manage.deleteCategory(oppId).shouldBeTrue()
                db.categoryRepo.getById(oppId).shouldBeNull()

                // Category with child category (parentId) auto-archives (returns false)
                val childId = fixture.manage.saveCategory(
                    Category(uid = "", name = "手冲咖啡", direction = dir, parentId = catId),
                )
                fixture.manage.deleteCategory(catId).shouldBeFalse()
                db.categoryRepo.getById(catId).shouldNotBeNull().isArchived.shouldBeTrue()

                // Archived duplicate collision hints recovery
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveCategory(Category(uid = "", name = "咖啡", direction = dir))
                }.message.shouldNotBeNull().shouldContain("已归档分类")

                // Restore works and is idempotent
                fixture.manage.restoreCategory(catId).isArchived.shouldBeFalse()
                fixture.manage.restoreCategory(catId).isArchived.shouldBeFalse()

                // Category referenced by transaction auto-archives
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = if (dir == Direction.INCOME) TransactionKind.INCOME else TransactionKind.EXPENSE,
                        amountCents = 1_500L,
                        categoryId = childId,
                        accountId = acc.id,
                        occurredAtMs = baseMs,
                    ),
                )
                fixture.manage.deleteCategory(childId).shouldBeFalse()
                db.categoryRepo.getById(childId).shouldNotBeNull().isArchived.shouldBeTrue()
            }
        }

    @Test
    fun `ledger save and delete enforce last-ledger default missing FK-restricted guards and return sorted fallback`() =
        runTest {
            val clock = TestClockPort(baseMs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("acc_1", "钱包", AccountType.ASSET, 50_000L)

            shouldThrow<DomainValidationException> {
                fixture.manage.saveLedger(Ledger(uid = "", name = "   "))
            }.message shouldBe "请输入账本名称"

            // Only 1 ledger -> blocked
            shouldThrow<DomainValidationException> {
                fixture.manage.deleteLedger(basics.ledgerId)
            }.message shouldBe "至少保留一个账本"

            val travelId = fixture.manage.saveLedger(Ledger(uid = "", name = "  差旅账本 ", sortOrder = 2))
            val workId = fixture.manage.saveLedger(Ledger(uid = "", name = "工作账本", sortOrder = 1))
            db.ledgerRepo.getById(travelId).shouldNotBeNull().let {
                it.name shouldBe "差旅账本"
                it.createdAtMs shouldBe baseMs
                it.uid.startsWith("ledger_").shouldBeTrue()
            }

            // Missing ID -> blocked
            shouldThrow<DomainValidationException> {
                fixture.manage.deleteLedger(999_999L)
            }.message shouldBe "账本不存在"

            // Default ledger -> blocked
            shouldThrow<DomainValidationException> {
                fixture.manage.deleteLedger(basics.ledgerId)
            }.message shouldBe "默认账本不可删除"

            // Ledger with recurring rule -> FK restricted error
            val ruleId = fixture.manage.saveRecurringRule(sampleRecurring(travelId, acc.id, basics.foodCategoryId))
            shouldThrow<DomainValidationException> {
                fixture.manage.deleteLedger(travelId)
            }.message shouldBe "该账本下仍有账单或规则，请先清空后再删除"
            db.ledgerRepo.getById(travelId).shouldNotBeNull()

            // Remove rule, delete ledger -> succeeds and returns first remaining ledger by sortOrder
            fixture.manage.deleteRecurringRule(ruleId)
            val fallbackId = fixture.manage.deleteLedger(travelId)
            fallbackId shouldBe basics.ledgerId
            db.ledgerRepo.getById(travelId).shouldBeNull()
            db.ledgerRepo.getById(workId).shouldNotBeNull()
        }

    @Test
    fun `budget and recurring rule validation toggle and delete enforce exact guards`() = runTest {
        val clock = TestClockPort(baseMs)
        val db = FakeDomainDatabase()
        val fixture = db.useCases(clock)
        val basics = db.seedBasicLedgerAndCategories()
        val acc = db.seedAccount("acc_1", "现金", AccountType.ASSET, 10_000L)

        // Budget guard
        shouldThrow<DomainValidationException> {
            fixture.manage.saveBudget(Budget(ledgerId = basics.ledgerId, limitCents = 0L))
        }.message shouldBe "预算金额必须大于 0"
        val budgetId = fixture.manage.saveBudget(Budget(ledgerId = basics.ledgerId, limitCents = 100_000L))
        db.budgetRepo.getByLedger(basics.ledgerId).single().let {
            it.id shouldBe budgetId
            it.updatedAtMs shouldBe baseMs
        }
        fixture.manage.deleteBudget(budgetId)
        db.budgetRepo.getByLedger(basics.ledgerId).shouldBeEmpty()

        // Recurring rule guards
        shouldThrow<DomainValidationException> {
            fixture.manage.saveRecurringRule(sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId, name = "  "))
        }.message shouldBe "请输入规则名称"
        shouldThrow<DomainValidationException> {
            fixture.manage.saveRecurringRule(sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId, amountCents = 0L))
        }.message shouldBe "金额必须大于 0"
        shouldThrow<DomainValidationException> {
            fixture.manage.toggleRecurringRule(999L, false)
        }.message shouldBe "周期规则不存在"

        val recId = fixture.manage.saveRecurringRule(
            sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId, name = "  房租  ", amountCents = 250_000L),
        )
        db.recurringRepo.getById(recId).shouldNotBeNull().let {
            it.name shouldBe "房租"
            it.uid.startsWith("rec_").shouldBeTrue()
            it.isEnabled.shouldBeTrue()
        }
        fixture.manage.toggleRecurringRule(recId, false)
        db.recurringRepo.getById(recId).shouldNotBeNull().isEnabled.shouldBeFalse()
        fixture.manage.deleteRecurringRule(recId)
        db.recurringRepo.getById(recId).shouldBeNull()
    }

    @Test
    fun `P1-6 saveRecurringRule clears toAccountId on non-TRANSFER and validates REFUND, TRANSFER accounts, foreign keys, and category direction`() =
        runTest {
            val clock = TestClockPort(baseMs)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc1 = db.seedAccount("acc_1", "微信零钱", AccountType.ASSET, 50_000L)
            val acc2 = db.seedAccount("acc_2", "招行卡", AccountType.ASSET, 50_000L)
            val incomeCatId = fixture.manage.saveCategory(Category(uid = "", name = "工资", direction = Direction.INCOME))

            // 1. Non-TRANSFER rule carrying stale toAccountId MUST forcibly clear toAccountId = null.
            val staleExpenseId = fixture.manage.saveRecurringRule(
                RecurringRule(
                    uid = "",
                    name = "房租支出",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 200_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc1.id,
                    toAccountId = acc2.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    startEpochDay = baseEpochDay,
                    nextDueEpochDay = baseEpochDay,
                ),
            )
            db.recurringRepo.getById(staleExpenseId).shouldNotBeNull().toAccountId.shouldBeNull()

            // 2. TRANSFER rule enforces distinct valid accounts and clears categoryId = null.
            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "",
                        name = "缺转入账户",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = 10_000L,
                        accountId = acc1.id,
                        toAccountId = null,
                        frequency = RecurrenceFrequency.MONTHLY,
                        startEpochDay = baseEpochDay,
                        nextDueEpochDay = baseEpochDay,
                    ),
                )
            }.message.shouldNotBeNull() shouldContain "转入账户"

            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "",
                        name = "同账户互转",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = 10_000L,
                        accountId = acc1.id,
                        toAccountId = acc1.id,
                        frequency = RecurrenceFrequency.MONTHLY,
                        startEpochDay = baseEpochDay,
                        nextDueEpochDay = baseEpochDay,
                    ),
                )
            }.message.shouldNotBeNull() shouldContain "不能相同"

            val validTransferId = fixture.manage.saveRecurringRule(
                RecurringRule(
                    uid = "",
                    name = "每月定投转账",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.TRANSFER,
                    amountCents = 100_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc1.id,
                    toAccountId = acc2.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    startEpochDay = baseEpochDay,
                    nextDueEpochDay = baseEpochDay,
                ),
            )
            val savedTransfer = db.recurringRepo.getById(validTransferId).shouldNotBeNull()
            savedTransfer.toAccountId shouldBe acc2.id
            savedTransfer.categoryId.shouldBeNull()

            // 3. REFUND recurring rule, mismatched category direction, and missing foreign keys MUST be rejected.
            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc1.id, basics.foodCategoryId).copy(type = TransactionKind.REFUND),
                )
            }.message.shouldNotBeNull() shouldContain "退款"

            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc1.id, incomeCatId),
                )
            }.message.shouldNotBeNull() shouldContain "方向"

            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    sampleRecurring(999_999L, acc1.id, basics.foodCategoryId),
                )
            }.message.shouldNotBeNull() shouldContain "账本"

            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, 999_999L, basics.foodCategoryId),
                )
            }.message.shouldNotBeNull() shouldContain "账户"

            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc1.id, basics.foodCategoryId)
                        .copy(endEpochDay = baseEpochDay - 1L),
                )
            }.message.shouldNotBeNull() shouldContain "结束日期"
        }

    @Test
    fun `batch delete orders REFUND first rolls back atomically and snapshot-restore preserves all fields and balance`() =
        runBugProperty(
            bugId = "PLAN-3A",
            testName = "batchDeleteRefundFirstAtomicRollbackAndSnapshotRestore",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.long(5_000L..200_000L),
                Arb.long(100L..4_999L),
                Arb.long(100L..50_000L),
            ) { expenseCents, refundCents, siblingCents ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initialBalance = 1_000_000L
                val acc = db.seedAccount("acc_1", "招行卡", AccountType.ASSET, initialBalance)

                fixture.manage.deleteTransactionsBatch(emptySet()) shouldBe 0

                val exp = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expenseCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "盒马鲜生",
                        note = "买菜",
                        occurredAtMs = baseMs,
                        source = TransactionSource.OCR,
                        origin = "wechat",
                        externalTxId = "ext-tx-1",
                        reviewState = TransactionReviewState.POSTED,
                    ),
                )
                val refund = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        refundOfId = exp.id,
                        merchant = "盒马鲜生",
                        occurredAtMs = baseMs + 60_000L,
                    ),
                )
                val sibling = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = siblingCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "便利店",
                        occurredAtMs = baseMs + 120_000L,
                    ),
                )
                val snapBeforeFailedBatch = db.snapshot()

                // Batch deleting sibling + parent WITHOUT refund MUST fail and roll back sibling too!
                shouldThrow<DomainValidationException> {
                    fixture.manage.deleteTransactionsBatch(linkedSetOf(sibling.id, exp.id))
                }.message.shouldNotBeNull().shouldContain("关联退款")
                db.snapshot() shouldBe snapBeforeFailedBatch

                // Batch deleting parent BEFORE refund in set order MUST succeed (REFUND-first) and conserve balance!
                val deletedCount = fixture.manage.deleteTransactionsBatch(linkedSetOf(exp.id, refund.id))
                deletedCount shouldBe 2
                db.txRepo.getById(exp.id).shouldBeNull()
                db.txRepo.getById(refund.id).shouldBeNull()
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance - siblingCents)

                // deleteTransactionWithSnapshot + restoreTransaction round-trip preserves fields & balance
                shouldThrow<DomainValidationException> {
                    fixture.manage.deleteTransactionWithSnapshot(999_999L)
                }.message shouldBe "账单不存在或已被删除"

                val snapshot = fixture.manage.deleteTransactionWithSnapshot(sibling.id)
                snapshot.id shouldBe sibling.id
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe initialBalance

                val restored = fixture.manage.restoreTransaction(snapshot)
                restored.uid shouldBe snapshot.uid
                restored.amountCents shouldBe snapshot.amountCents
                restored.merchant shouldBe snapshot.merchant
                restored.categoryId shouldBe snapshot.categoryId
                restored.accountId shouldBe snapshot.accountId
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance - siblingCents)
            }
        }

    @Test
    fun `saveTransaction edit-learning and saveMerchantRule collision protection work end-to-end in pure domain`() =
        runBugProperty(
            bugId = "PLAN-3A",
            testName = "endToEndEditLearningAndMerchantRuleCollisionGuard",
            iterations = 40,
        ) { config ->
            val modeArb = Arb.element(MerchantMatchMode.EXACT_MERCHANT, MerchantMatchMode.CONTAINS_KEYWORD)
            checkAll(config, Arb.enum<Direction>(), modeArb) { dir, mode ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val altCatId = fixture.manage.saveCategory(Category(uid = "", name = "饮品甜点", direction = Direction.EXPENSE))
                val acc1 = db.seedAccount("acc_1", "微信零钱", AccountType.ASSET, 500_000L)
                val acc2 = db.seedAccount("acc_2", "招行卡", AccountType.ASSET, 500_000L)

                // 1. Adding a new transaction does NOT trigger edit-learning
                val added = fixture.manage.saveTransaction(
                    draft = TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 2_800L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc1.id,
                        merchant = "瑞幸咖啡",
                        occurredAtMs = baseMs,
                    ),
                    editTransactionId = null,
                )
                db.merchantRuleRepo.getAll().shouldBeEmpty()

                // 2. Editing only note/amount/account does NOT learn
                fixture.manage.saveTransaction(
                    draft = TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 3_200L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc2.id,
                        merchant = "瑞幸咖啡",
                        note = "改备注",
                        occurredAtMs = baseMs,
                    ),
                    editTransactionId = added.id,
                )
                db.merchantRuleRepo.getAll().shouldBeEmpty()

                // 3. Changing category learns exact-merchant preference with accountId = null
                fixture.manage.saveTransaction(
                    draft = TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 3_200L,
                        categoryId = altCatId,
                        accountId = acc2.id,
                        merchant = "瑞幸咖啡",
                        occurredAtMs = baseMs,
                    ),
                    editTransactionId = added.id,
                )
                val learned = db.merchantRuleRepo.getAll()
                learned shouldHaveSize 1
                learned.single().categoryId shouldBe altCatId
                learned.single().accountId.shouldBeNull()
                learned.single().isAutoLearned.shouldBeTrue()

                // 4. Merchant rule CRUD: pure account rule succeeds; colliding edit fails & keeps both intact
                val r1Id = fixture.manage.saveMerchantRule(
                    id = 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "国家电网",
                    categoryId = null,
                    accountId = acc1.id,
                )
                val r2Id = fixture.manage.saveMerchantRule(
                    id = 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "南方电网",
                    categoryId = null,
                    accountId = acc2.id,
                )
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveMerchantRule(
                        id = r2Id,
                        direction = dir,
                        matchMode = mode,
                        pattern = " 国家电网 ",
                        categoryId = null,
                        accountId = acc2.id,
                    )
                }.message.shouldNotBeNull().shouldContain("已存在相同")
                db.merchantRuleRepo.getAll().first { it.id == r1Id }.pattern shouldBe "国家电网"
                db.merchantRuleRepo.getAll().first { it.id == r2Id }.pattern shouldBe "南方电网"

                shouldThrow<DomainValidationException> {
                    fixture.manage.saveMerchantRule(
                        id = 999_999L,
                        direction = dir,
                        matchMode = mode,
                        pattern = "新商户",
                        categoryId = null,
                        accountId = acc1.id,
                    )
                }.message shouldBe "待编辑的商户规则不存在或已被删除"

                fixture.manage.deleteMerchantRule(r1Id)
                db.merchantRuleRepo.getAll().none { it.id == r1Id }.shouldBeTrue()
            }
        }

    @Test
    fun `P1-1b saveAccountValidated checks hasAnyForAccount without getAll across zero-tx accountId and toAccountId legs`() =
        runBugProperty(
            bugId = "P1-1b",
            testName = "saveAccountValidatedUsesSqlExistsHasAnyForAccountWithoutGetAll",
            iterations = 40,
        ) { config ->
            checkAll(
                config,
                Arb.enum<AccountType>(),
                Arb.boolean(),
            ) { origType, useToAccountLeg ->
                val flippedType = if (origType == AccountType.ASSET) AccountType.LIABILITY else AccountType.ASSET
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val target = db.seedAccount("acc_target", "目标卡", origType, 100_000L)
                val other = db.seedAccount("acc_other", "关联卡", AccountType.ASSET, 500_000L)
                val third = db.seedAccount("acc_third", "无关卡", AccountType.ASSET, 300_000L)

                // Unrelated transaction exists in table so non-empty DB still permits switching target with zero history.
                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 1_200L,
                        categoryId = basics.foodCategoryId,
                        accountId = third.id,
                        occurredAtMs = baseMs,
                    ),
                )

                val hasAnyCalls = mutableListOf<Long>()
                val getAllCalls = AtomicInteger(0)
                val spyTxRepo = object : TransactionRepositoryPort by db.txRepo {
                    override suspend fun getAll(): List<Transaction> {
                        getAllCalls.incrementAndGet()
                        throw AssertionError("saveAccountValidated must not call TransactionRepositoryPort.getAll()")
                    }

                    override suspend fun hasAnyForAccount(accountId: Long): Boolean {
                        hasAnyCalls += accountId
                        return db.txRepo.hasAnyForAccount(accountId)
                    }
                }

                // 1. Account with zero transactions can switch ASSET <-> LIABILITY freely via hasAnyForAccount.
                saveAccountValidated(
                    account = target.copy(accountType = flippedType),
                    txRunner = db.txRunner,
                    accountRepository = db.accountRepo,
                    transactionRepository = spyTxRepo,
                    nowMs = baseMs + 1_000L,
                )
                db.accountRepo.getById(target.id).shouldNotBeNull().accountType shouldBe flippedType
                hasAnyCalls shouldBe listOf(target.id)
                getAllCalls.get() shouldBe 0

                // 2. Post a transaction referencing target as accountId OR toAccountId (transfer leg).
                if (useToAccountLeg) {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.TRANSFER,
                            amountCents = 5_000L,
                            accountId = other.id,
                            toAccountId = target.id,
                            occurredAtMs = baseMs + 2_000L,
                        ),
                    )
                } else {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = 5_000L,
                            categoryId = basics.foodCategoryId,
                            accountId = target.id,
                            occurredAtMs = baseMs + 2_000L,
                        ),
                    )
                }

                // 3. Switching back MUST be rejected via hasAnyForAccount without ever invoking getAll().
                hasAnyCalls.clear()
                val current = db.accountRepo.getById(target.id).shouldNotBeNull()
                shouldThrow<DomainValidationException> {
                    saveAccountValidated(
                        account = current.copy(accountType = origType),
                        txRunner = db.txRunner,
                        accountRepository = db.accountRepo,
                        transactionRepository = spyTxRepo,
                        nowMs = baseMs + 3_000L,
                    )
                }.message.shouldNotBeNull().shouldContain("历史流水")
                db.accountRepo.getById(target.id).shouldNotBeNull().accountType shouldBe flippedType
                hasAnyCalls shouldBe listOf(target.id)
                getAllCalls.get() shouldBe 0

                // 4. Same-type edit skips hasAnyForAccount and getAll completely.
                hasAnyCalls.clear()
                saveAccountValidated(
                    account = current.copy(name = "重命名目标卡"),
                    txRunner = db.txRunner,
                    accountRepository = db.accountRepo,
                    transactionRepository = spyTxRepo,
                    nowMs = baseMs + 4_000L,
                )
                db.accountRepo.getById(target.id).shouldNotBeNull().name shouldBe "重命名目标卡"
                hasAnyCalls.shouldBeEmpty()
                getAllCalls.get() shouldBe 0
            }
        }

    @Test
    fun `U-5 updateTransactionReviewState and confirmTransactionsPostedBatch enforce balance conservation and refund invariants`() =
        runBugProperty(
            bugId = "U-5",
            testName = "reviewStateConfirmationAndBatchPostingInvariants",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.enum<AccountType>(),
                Arb.long(5_000L..100_000L),
                Arb.long(100L..4_999L),
                Arb.long(100L..20_000L),
            ) { accType, expenseCents, refundCents, incomeCents ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val salaryCatId = fixture.manage.saveCategory(
                    Category(uid = "", name = "转账收款", direction = Direction.INCOME),
                )
                val initialBalance = 500_000L
                val acc = db.seedAccount("acc_1", "主力账户", accType, initialBalance)
                val otherAcc = db.seedAccount("acc_2", "备用卡", AccountType.ASSET, 300_000L)

                // Missing transaction id throws validation error.
                shouldThrow<DomainValidationException> {
                    fixture.manage.updateTransactionReviewState(999_999L, TransactionReviewState.POSTED)
                }.message shouldBe "账单不存在或已被删除"
                fixture.manage.confirmTransactionsPostedBatch(emptySet()) shouldBe 0

                // Create REVIEW income + REVIEW expense (with discount) + REVIEW linked refund + REVIEW transfer.
                val reviewIncome = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.INCOME,
                        amountCents = incomeCents,
                        categoryId = salaryCatId,
                        accountId = acc.id,
                        merchant = "微信转账收款",
                        note = "疑似账户互转",
                        occurredAtMs = baseMs,
                        source = TransactionSource.OCR,
                        origin = "wechat",
                        externalTxId = "ext-inc-1",
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
                val reviewExpense = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expenseCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "美团外卖",
                        note = "午餐",
                        occurredAtMs = baseMs + 10_000L,
                        source = TransactionSource.OCR,
                        reviewState = TransactionReviewState.REVIEW,
                        discountCents = 300L,
                    ),
                )
                val reviewRefund = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        refundOfId = reviewExpense.id,
                        merchant = "美团外卖",
                        occurredAtMs = baseMs + 20_000L,
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )
                val reviewTransfer = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.TRANSFER,
                        amountCents = 2_500L,
                        accountId = acc.id,
                        toAccountId = otherAcc.id,
                        occurredAtMs = baseMs + 30_000L,
                        reviewState = TransactionReviewState.REVIEW,
                    ),
                )

                // While all are REVIEW, balances MUST remain completely unchanged.
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe initialBalance
                db.accountRepo.getById(otherAcc.id).shouldNotBeNull().balanceCents shouldBe 300_000L

                // Confirming REVIEW refund before its REVIEW parent expense MUST be rejected.
                shouldThrow<DomainValidationException> {
                    fixture.manage.updateTransactionReviewState(reviewRefund.id, TransactionReviewState.POSTED)
                }.message.shouldNotBeNull().shouldContain("待核对的原支出")

                // Confirming REVIEW income updates balance accurately and preserves all metadata.
                val postedIncome = fixture.manage.updateTransactionReviewState(
                    reviewIncome.id,
                    TransactionReviewState.POSTED,
                )
                postedIncome.reviewState shouldBe TransactionReviewState.POSTED
                postedIncome.uid shouldBe reviewIncome.uid
                postedIncome.source shouldBe TransactionSource.OCR
                postedIncome.origin shouldBe "wechat"
                postedIncome.externalTxId shouldBe "ext-inc-1"
                postedIncome.note shouldBe "疑似账户互转"

                val incomeDelta = if (accType == AccountType.ASSET) incomeCents else -incomeCents
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance + incomeDelta)

                // Idempotent confirm on already-POSTED transaction keeps balance intact.
                fixture.manage.updateTransactionReviewState(reviewIncome.id, TransactionReviewState.POSTED)
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance + incomeDelta)

                // Downgrading POSTED income back to REVIEW reverses exact balance delta.
                val backToReview = fixture.manage.updateTransactionReviewState(
                    reviewIncome.id,
                    TransactionReviewState.REVIEW,
                )
                backToReview.reviewState shouldBe TransactionReviewState.REVIEW
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe initialBalance

                // Batch confirm with refund listed BEFORE parent expense + already-posted item succeeds atomically.
                val confirmedCount = fixture.manage.confirmTransactionsPostedBatch(
                    linkedSetOf(reviewRefund.id, reviewExpense.id, reviewTransfer.id, reviewIncome.id),
                )
                confirmedCount shouldBe 4
                // Re-running batch on now-POSTED items confirms 0.
                fixture.manage.confirmTransactionsPostedBatch(linkedSetOf(reviewExpense.id, reviewRefund.id)) shouldBe 0

                val expAfter = db.txRepo.getById(reviewExpense.id).shouldNotBeNull()
                expAfter.reviewState shouldBe TransactionReviewState.POSTED
                expAfter.discountCents shouldBe 300L
                db.txRepo.getById(reviewRefund.id).shouldNotBeNull().reviewState shouldBe TransactionReviewState.POSTED
                db.txRepo.getById(reviewTransfer.id).shouldNotBeNull().reviewState shouldBe TransactionReviewState.POSTED

                val expectedAccDelta = if (accType == AccountType.ASSET) {
                    incomeCents - expenseCents + refundCents - 2_500L
                } else {
                    -incomeCents + expenseCents - refundCents + 2_500L
                }
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance + expectedAccDelta)
                db.accountRepo.getById(otherAcc.id).shouldNotBeNull().balanceCents shouldBe 302_500L

                // Downgrading POSTED expense with POSTED linked refund MUST be rejected.
                shouldThrow<DomainValidationException> {
                    fixture.manage.updateTransactionReviewState(reviewExpense.id, TransactionReviewState.REVIEW)
                }.message.shouldNotBeNull().shouldContain("关联退款")
            }
        }

    @Test
    fun `P0-2 re-enabling a paused recurring rule advances stale nextDueEpochDay to today or next phase and never backfills paused periods`() =
        runBugProperty(
            bugId = "P0-2",
            testName = "toggle_recurring_rule_reenable_advances_stale_due_without_backfill",
            iterations = 80,
        ) { config ->
            val shanghai = ZoneId.of("Asia/Shanghai")
            val startDates = listOf(
                LocalDate.of(2026, 1, 10),
                LocalDate.of(2024, 1, 31),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2026, 3, 1),
            )
            checkAll(
                config,
                Arb.element(startDates),
                Arb.enum<RecurrenceFrequency>(),
                Arb.int(1..3).withEdgecases(1, 2),
                Arb.int(1..400).withEdgecases(1, 7, 30, 60, 120, 366),
            ) { startDate, freq, interval, pauseDays ->
                val resumeDate = startDate.plusDays(pauseDays.toLong())
                val resumeMs = resumeDate.atTime(23, 0).atZone(shanghai).toInstant().toEpochMilli()
                val clock = TestClockPort(resumeMs, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initialBalance = 1_000_000L
                val amountCents = 1_500L
                val acc = db.seedAccount("acc_rec", "日常卡", AccountType.ASSET, initialBalance)

                val ruleId = fixture.manage.saveRecurringRule(
                    RecurringRule(
                        uid = "",
                        name = "定时支出",
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        frequency = freq,
                        intervalCount = interval,
                        dayOfMonth = startDate.dayOfMonth,
                        timeOfDayMinutes = 9 * 60,
                        startEpochDay = startDate.toEpochDay(),
                        nextDueEpochDay = startDate.toEpochDay(),
                        isEnabled = false,
                    ),
                )

                // Re-enable rule after being disabled for pauseDays.
                fixture.manage.toggleRecurringRule(ruleId, true)
                val updated = db.recurringRepo.getById(ruleId).shouldNotBeNull()
                updated.isEnabled.shouldBeTrue()

                // Compute exact expected next due date by iterative RecurringSchedule.advanceDueDate.
                var expectedNext = startDate
                while (expectedNext.isBefore(resumeDate)) {
                    expectedNext = com.evenau25.qingjian.core.bookkeeping.RecurringSchedule.advanceDueDate(
                        anchorDay = startDate.dayOfMonth,
                        currentDue = expectedNext,
                        freq = freq,
                        interval = interval,
                    )
                }
                updated.nextDueEpochDay shouldBe expectedNext.toEpochDay()

                // Triggering runDue() MUST NEVER backfill any paused date before resumeDate!
                val summary = fixture.recurring.runDue()
                val expectedCreated = if (expectedNext == resumeDate) 1 else 0
                summary.createdCount shouldBe expectedCreated
                val createdTxs = db.txRepo.getAll()
                createdTxs.size shouldBe expectedCreated
                createdTxs.forEach { tx ->
                    (tx.recurringDueDay!! >= resumeDate.toEpochDay()).shouldBeTrue()
                }
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe (initialBalance - expectedCreated * amountCents)
            }

            // Edge invariants: already-enabled idempotent toggle, future nextDue preserved, and expired endEpochDay creates 0.
            run {
                val today = LocalDate.of(2026, 3, 11)
                val todayMs = today.atTime(23, 0).atZone(shanghai).toInstant().toEpochMilli()
                val clock = TestClockPort(todayMs, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("acc_edge", "招行卡", AccountType.ASSET, 500_000L)

                // 1. Already-enabled rule with overdue nextDue MUST NOT be skipped by idempotent toggle(true).
                val activeOverdueId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId).copy(
                        frequency = RecurrenceFrequency.DAILY,
                        startEpochDay = today.minusDays(2).toEpochDay(),
                        nextDueEpochDay = today.minusDays(2).toEpochDay(),
                        isEnabled = true,
                    ),
                )
                fixture.manage.toggleRecurringRule(activeOverdueId, true)
                db.recurringRepo.getById(activeOverdueId)!!.nextDueEpochDay shouldBe today.minusDays(2).toEpochDay()

                // 2. Disabled rule with future nextDue keeps its exact future date on re-enable.
                val futureId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId).copy(
                        frequency = RecurrenceFrequency.MONTHLY,
                        startEpochDay = today.plusDays(10).toEpochDay(),
                        nextDueEpochDay = today.plusDays(10).toEpochDay(),
                        isEnabled = false,
                    ),
                )
                fixture.manage.toggleRecurringRule(futureId, true)
                db.recurringRepo.getById(futureId)!!.nextDueEpochDay shouldBe today.plusDays(10).toEpochDay()

                // 3. Disabled rule whose endEpochDay already passed advances past endEpochDay and creates 0 bills.
                val endedId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId).copy(
                        frequency = RecurrenceFrequency.DAILY,
                        startEpochDay = today.minusDays(30).toEpochDay(),
                        endEpochDay = today.minusDays(5).toEpochDay(),
                        nextDueEpochDay = today.minusDays(30).toEpochDay(),
                        isEnabled = false,
                    ),
                )
                fixture.manage.toggleRecurringRule(endedId, true)
                (db.recurringRepo.getById(endedId)!!.nextDueEpochDay > today.minusDays(5).toEpochDay()).shouldBeTrue()
                // Disable activeOverdueId so runDue only inspects futureId & endedId.
                fixture.manage.toggleRecurringRule(activeOverdueId, false)
                fixture.recurring.runDue().createdCount shouldBe 0
            }
        }

    @Test
    fun `P1-12 hard-deleting unreferenced category or account prunes empty-shell merchant rules atomically`() =
        runBugProperty(
            bugId = "P1-12",
            testName = "hardDeletePrunesOrphanedEmptyShellMerchantRules",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.enum<Direction>(),
                Arb.enum<MerchantMatchMode>(),
            ) { dir, mode ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()

                val freeCatId = fixture.manage.saveCategory(
                    Category(uid = "", name = "临时手冲", direction = dir),
                )
                val refCatId = fixture.manage.saveCategory(
                    Category(uid = "", name = "常用历史分类", direction = dir),
                )
                val freeAccA = db.seedAccount("acc_free_a", "临时副卡A", AccountType.ASSET, 0L)
                val freeAccB = db.seedAccount("acc_free_b", "临时副卡B", AccountType.ASSET, 0L)
                val refAcc = db.seedAccount("acc_ref", "常用主卡", AccountType.ASSET, 50_000L)

                fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = if (dir == Direction.INCOME) TransactionKind.INCOME else TransactionKind.EXPENSE,
                        amountCents = 2_000L,
                        categoryId = refCatId,
                        accountId = refAcc.id,
                        occurredAtMs = baseMs,
                    ),
                )

                val catOnlyRuleId = fixture.manage.saveMerchantRule(
                    id = 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "仅绑分类店",
                    categoryId = freeCatId,
                    accountId = null,
                )
                val accOnlyRuleId = fixture.manage.saveMerchantRule(
                    id = 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "仅绑账户店",
                    categoryId = null,
                    accountId = freeAccA.id,
                )
                val bothRuleId = fixture.manage.saveMerchantRule(
                    id = 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "双目标商户",
                    categoryId = freeCatId,
                    accountId = freeAccB.id,
                )
                val archivedRefRuleId = fixture.manage.saveMerchantRule(
                    id = 0L,
                    direction = dir,
                    matchMode = mode,
                    pattern = "历史归档商户",
                    categoryId = refCatId,
                    accountId = refAcc.id,
                )

                // 1. Hard-deleting freeCatId prunes catOnlyRule, preserves bothRule (account still valid).
                fixture.manage.deleteCategory(freeCatId).shouldBeTrue()
                db.merchantRuleRepo.getAll().none { it.id == catOnlyRuleId }.shouldBeTrue()
                val bothAfterCatDelete = db.merchantRuleRepo.getAll().firstOrNull { it.id == bothRuleId }
                bothAfterCatDelete.shouldNotBeNull()
                bothAfterCatDelete.categoryId.shouldBeNull()
                bothAfterCatDelete.accountId shouldBe freeAccB.id
                db.merchantRuleRepo.getAll().any { it.id == accOnlyRuleId }.shouldBeTrue()

                // 2. Hard-deleting freeAccA prunes accOnlyRule.
                fixture.manage.deleteOrArchiveAccount(freeAccA.id).shouldBeTrue()
                db.merchantRuleRepo.getAll().none { it.id == accOnlyRuleId }.shouldBeTrue()
                db.merchantRuleRepo.getAll().any { it.id == bothRuleId }.shouldBeTrue()

                // 3. Hard-deleting freeAccB makes bothRule empty-shell -> pruned atomically!
                fixture.manage.deleteOrArchiveAccount(freeAccB.id).shouldBeTrue()
                db.merchantRuleRepo.getAll().none { it.id == bothRuleId }.shouldBeTrue()

                // 4. Archiving referenced category & account keeps archivedRefRule intact for user reassignment.
                fixture.manage.deleteCategory(refCatId).shouldBeFalse()
                fixture.manage.deleteOrArchiveAccount(refAcc.id).shouldBeFalse()
                val keptArchived = db.merchantRuleRepo.getAll().firstOrNull { it.id == archivedRefRuleId }
                keptArchived.shouldNotBeNull()
                keptArchived.categoryId shouldBe refCatId
                keptArchived.accountId shouldBe refAcc.id
            }
        }

    @Test
    fun `P1-13 archiving an account auto-pauses enabled bound recurring rules and blocks re-enabling until active`() =
        runBugProperty(
            bugId = "P1-13",
            testName = "archivingAccountAutoPausesBoundRecurringRulesAndBlocksReenable",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.enum<AccountType>(),
                Arb.enum<RecurrenceFrequency>(),
            ) { accType, freq ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val targetAcc = db.seedAccount("acc_target", "旧房租卡", accType, 100_000L)
                val siblingAcc = db.seedAccount("acc_sibling", "正常卡", AccountType.ASSET, 200_000L)
                val sourceAcc = db.seedAccount("acc_source", "工资卡", AccountType.ASSET, 300_000L)

                val directRuleId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, targetAcc.id, basics.foodCategoryId).copy(
                        name = "自动房租",
                        frequency = freq,
                        isEnabled = true,
                    ),
                )
                val alreadyDisabledId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, targetAcc.id, basics.foodCategoryId).copy(
                        name = "手动已停规则",
                        frequency = freq,
                        isEnabled = false,
                    ),
                )
                val transferInRuleId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, sourceAcc.id, null).copy(
                        name = "自动还旧卡",
                        type = TransactionKind.TRANSFER,
                        categoryId = null,
                        toAccountId = targetAcc.id,
                        frequency = freq,
                        isEnabled = true,
                    ),
                )
                val siblingRuleId = fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, siblingAcc.id, basics.foodCategoryId).copy(
                        name = "正常会员",
                        frequency = freq,
                        isEnabled = true,
                    ),
                )

                // Archiving targetAcc MUST pause enabled direct & transfer-in rules, keeping sibling untouched.
                val deleteOutcome = fixture.manage.deleteOrArchiveAccountDetailed(targetAcc.id)
                deleteOutcome.deleted.shouldBeFalse()
                deleteOutcome.pausedRecurringCount shouldBe 2
                deleteOutcome.hasTransactions.shouldBeFalse()
                db.accountRepo.getById(targetAcc.id).shouldNotBeNull().isArchived.shouldBeTrue()
                db.recurringRepo.getById(directRuleId).shouldNotBeNull().isEnabled.shouldBeFalse()
                db.recurringRepo.getById(transferInRuleId).shouldNotBeNull().isEnabled.shouldBeFalse()
                db.recurringRepo.getById(alreadyDisabledId).shouldNotBeNull().isEnabled.shouldBeFalse()
                db.recurringRepo.getById(siblingRuleId).shouldNotBeNull().isEnabled.shouldBeTrue()

                // Attempting to toggle ON a rule bound to archived account MUST fail cleanly.
                shouldThrow<DomainValidationException> {
                    fixture.manage.toggleRecurringRule(directRuleId, true)
                }.message.shouldNotBeNull().shouldContain("已归档")
                shouldThrow<DomainValidationException> {
                    fixture.manage.toggleRecurringRule(transferInRuleId, true)
                }.message.shouldNotBeNull().shouldContain("已归档")

                // Attempting to save an ENABLED rule bound to archived account MUST fail; disabled edit still allowed.
                val pausedDirect = db.recurringRepo.getById(directRuleId).shouldNotBeNull()
                shouldThrow<DomainValidationException> {
                    fixture.manage.saveRecurringRule(pausedDirect.copy(isEnabled = true))
                }.message.shouldNotBeNull().shouldContain("已归档")
                fixture.manage.saveRecurringRule(pausedDirect.copy(name = "待更换账户房租"))
                db.recurringRepo.getById(directRuleId).shouldNotBeNull().name shouldBe "待更换账户房租"

                // Restoring targetAcc does NOT silently auto-re-enable paused rules; user can re-enable explicitly.
                fixture.manage.restoreAccount(targetAcc.id)
                db.recurringRepo.getById(directRuleId).shouldNotBeNull().isEnabled.shouldBeFalse()
                fixture.manage.toggleRecurringRule(directRuleId, true)
                db.recurringRepo.getById(directRuleId).shouldNotBeNull().isEnabled.shouldBeTrue()
            }
        }

    @Test
    fun `B07 saveRecurringRule rejects nextDue before startEpochDay while allowing completed rules and toggleRecurringRule clamps legacy rows`() =
        runTest {
            val shanghai = ZoneId.of("Asia/Shanghai")
            val today = LocalDate.of(2026, 6, 15)
            val tomorrow = today.plusDays(1)
            val clock = TestClockPort(today.atTime(9, 0).atZone(shanghai).toInstant().toEpochMilli(), shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("acc_b07", "主力卡", AccountType.ASSET, 200_000L)

            // 1. saveRecurringRule rejects nextDueEpochDay < startEpochDay.
            shouldThrow<DomainValidationException> {
                fixture.manage.saveRecurringRule(
                    sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId).copy(
                        startEpochDay = tomorrow.toEpochDay(),
                        nextDueEpochDay = today.toEpochDay(),
                    ),
                )
            }.message.shouldNotBeNull().shouldContain("开始日期")

            // 2. saveRecurringRule ALLOWS normally completed historical rule (nextDue > end >= start).
            val completedId = fixture.manage.saveRecurringRule(
                sampleRecurring(basics.ledgerId, acc.id, basics.foodCategoryId).copy(
                    startEpochDay = today.minusDays(30).toEpochDay(),
                    endEpochDay = today.minusDays(1).toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                ),
            )
            db.recurringRepo.getById(completedId).shouldNotBeNull().nextDueEpochDay shouldBe today.toEpochDay()

            // 3. Re-enabling a legacy on-disk disabled rule with start = tomorrow, nextDue = today
            //    clamps nextDueEpochDay to tomorrow (never stays < start and never skips start to next month!).
            val legacyRuleId = db.recurringRepo.upsert(
                RecurringRule(
                    uid = "rec_legacy_b07",
                    name = "旧库规则",
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    frequency = RecurrenceFrequency.MONTHLY,
                    dayOfMonth = tomorrow.dayOfMonth,
                    startEpochDay = tomorrow.toEpochDay(),
                    nextDueEpochDay = today.toEpochDay(),
                    isEnabled = false,
                ),
            )
            fixture.manage.toggleRecurringRule(legacyRuleId, true)
            val reenabled = db.recurringRepo.getById(legacyRuleId).shouldNotBeNull()
            reenabled.isEnabled.shouldBeTrue()
            reenabled.nextDueEpochDay shouldBe tomorrow.toEpochDay()
        }
}

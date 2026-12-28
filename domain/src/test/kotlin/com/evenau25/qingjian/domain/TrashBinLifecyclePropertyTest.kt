/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.TRASH_RETENTION_DAYS
import com.evenau25.qingjian.domain.model.TRASH_RETENTION_MS
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.decodeTrashedIdentities
import com.evenau25.qingjian.domain.model.encodeTrashedIdentities
import com.evenau25.qingjian.domain.model.remainingTrashDays
import com.evenau25.qingjian.domain.usecase.TransactionDraft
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
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.time.Instant

/**
 * Pure-JVM property & lifecycle tests for `U-7` (30-day isolated Recycle Bin):
 * 1. Single & batch deletes atomically archive snapshots (including identities, discount, refundOfUid)
 *    into the trash repository while rolling back account balances; failed deletes leave zero trash.
 * 2. Snackbar undo (`restoreTransaction`) restores both the bill and its dedup identities while
 *    removing the corresponding trash entry (zero ghost duplicates).
 * 3. Batch-deleted parent expense + linked refund enforce parent-first restore and re-link via
 *    `refundOfUid` even though the restored parent gets a new database row ID.
 * 4. 30-day retention pruning (`purgeExpiredTrash`), `remainingTrashDays`, permanent delete,
 *    and empty trash preserve live balance conservation.
 */
class TrashBinLifecyclePropertyTest {

    private val baseMs = Instant.parse("2026-12-01T10:00:00Z").toEpochMilli()

    @Test
    fun `U-7 delete archives to trash undo cleans trash and parent-refund batch restore relinks via uid`() =
        runBugProperty(
            bugId = "U-7",
            testName = "trashBinAtomicArchiveUndoAndRefundRelinkInvariants",
            iterations = 50,
        ) { config ->
            checkAll(
                config,
                Arb.enum<AccountType>(),
                Arb.long(5_000L..120_000L),
                Arb.long(100L..4_999L),
                Arb.long(100L..30_000L),
            ) { accType, expenseCents, refundCents, singleCents ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val initialBalance = 800_000L
                val acc = db.seedAccount("acc_1", "农业银行", accType, initialBalance)

                val singleIds = listOf(
                    TransactionIdentity(scope = "alipay", value = "202612010001"),
                    TransactionIdentity(scope = "meituan", value = "mt-9981"),
                )
                decodeTrashedIdentities(encodeTrashedIdentities(singleIds)) shouldBe singleIds

                val single = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = singleCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "肯德基",
                        note = "早餐",
                        occurredAtMs = baseMs,
                        source = TransactionSource.OCR,
                        reviewState = TransactionReviewState.POSTED,
                        identities = singleIds,
                        discountCents = 250L,
                    ),
                )
                val parent = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = expenseCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "京东自营",
                        occurredAtMs = baseMs + 60_000L,
                        discountCents = 500L,
                    ),
                )
                val refund = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        refundOfId = parent.id,
                        merchant = "京东自营",
                        occurredAtMs = baseMs + 120_000L,
                    ),
                )

                val expectedAllDelta = if (accType == AccountType.ASSET) {
                    -singleCents - expenseCents + refundCents
                } else {
                    singleCents + expenseCents - refundCents
                }
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance + expectedAllDelta)

                // 1. Failing delete (parent without refund) MUST roll back and leave ZERO trash entries!
                shouldThrow<DomainValidationException> {
                    fixture.manage.deleteTransactionWithSnapshot(parent.id)
                }.message.shouldNotBeNull().shouldContain("关联退款")
                db.trashRepo.getAll().shouldBeEmpty()

                // 2. Single delete moves bill into trash and reverses balance.
                val deletedSingle = fixture.manage.deleteTransactionWithSnapshot(single.id)
                val afterSingleTrash = db.trashRepo.getAll()
                afterSingleTrash shouldHaveSize 1
                afterSingleTrash.single().uid shouldBe single.uid
                afterSingleTrash.single().discountCents shouldBe 250L
                afterSingleTrash.single().identities shouldBe singleIds
                afterSingleTrash.single().accountNameSnapshot shouldBe "农业银行"

                // 3. Snackbar undo restores bill + identities AND clears the trash row (no ghost item!).
                val undoneSingle = fixture.manage.restoreTransaction(deletedSingle)
                undoneSingle.uid shouldBe single.uid
                undoneSingle.discountCents shouldBe 250L
                db.identityRepo.getByTransactionId(undoneSingle.id) shouldBe singleIds
                db.trashRepo.getAll().shouldBeEmpty()
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance + expectedAllDelta)

                // 4. Batch delete parent + refund archives both with refundOfUid captured!
                val batchDeleted = fixture.manage.deleteTransactionsBatch(linkedSetOf(parent.id, refund.id))
                batchDeleted shouldBe 2
                val trashedPair = db.trashRepo.getAll()
                trashedPair shouldHaveSize 2
                val trashedParent = trashedPair.first { it.uid == parent.uid }
                val trashedRefund = trashedPair.first { it.uid == refund.uid }
                trashedRefund.refundOfUid shouldBe parent.uid

                // Restoring linked refund before parent is clearly rejected without mutating trash.
                shouldThrow<DomainValidationException> {
                    fixture.manage.restoreFromTrash(trashedRefund.id)
                }.message.shouldNotBeNull().shouldContain("原支出")
                db.trashRepo.getAll() shouldHaveSize 2

                // Restoring parent then refund re-links refund to parent's NEW ID and restores exact balance!
                val restoredParentResult = fixture.manage.restoreFromTrash(trashedParent.id)
                restoredParentResult.hasReferenceFallback.shouldBeFalse()
                restoredParentResult.balanceUpdated.shouldBeTrue()
                val restoredParent = restoredParentResult.transaction
                restoredParent.uid shouldBe parent.uid
                restoredParent.discountCents shouldBe 500L
                val restoredRefundResult = fixture.manage.restoreFromTrash(trashedRefund.id)
                restoredRefundResult.hasReferenceFallback.shouldBeFalse()
                restoredRefundResult.balanceUpdated.shouldBeTrue()
                val restoredRefund = restoredRefundResult.transaction
                restoredRefund.refundOfId shouldBe restoredParent.id
                db.trashRepo.getAll().shouldBeEmpty()
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe (initialBalance + expectedAllDelta)
            }
        }

    @Test
    fun `U-7 30-day expiry pruning remaining days permanent delete and empty trash behave safely`() =
        runBugProperty(
            bugId = "U-7",
            testName = "trashBinExpiryRetentionAndPurgeInvariants",
            iterations = 30,
        ) { config ->
            checkAll(config, Arb.long(100L..50_000L)) { amountCents ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("acc_1", "微信零钱", AccountType.ASSET, 100_000L)

                val tx1 = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "旧删账单",
                        occurredAtMs = baseMs,
                    ),
                )
                fixture.manage.deleteTransactionWithSnapshot(tx1.id)
                remainingTrashDays(deletedAtMs = baseMs, nowMs = baseMs) shouldBe TRASH_RETENTION_DAYS
                remainingTrashDays(deletedAtMs = baseMs, nowMs = baseMs + TRASH_RETENTION_MS) shouldBe 0

                // Advance 20 days and delete a second bill.
                val dayMs = 24L * 60L * 60L * 1_000L
                clock.advanceMillis(20L * dayMs)
                val tx2 = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountCents,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "新删账单",
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
                fixture.manage.deleteTransactionWithSnapshot(tx2.id)
                db.trashRepo.getAll() shouldHaveSize 2

                // Advance another 11 days (tx1 is 31 days old -> expired; tx2 is 11 days old -> 19 days left).
                clock.advanceMillis(11L * dayMs)
                val purged = fixture.manage.purgeExpiredTrash()
                purged shouldBe 1
                val surviving = db.trashRepo.getAll()
                surviving shouldHaveSize 1
                surviving.single().uid shouldBe tx2.uid
                remainingTrashDays(surviving.single().deletedAtMs, clock.nowMillis()) shouldBe 19

                // Permanent delete & empty trash leave live account balance untouched.
                val tx3 = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 500L,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "清空测试",
                        occurredAtMs = clock.nowMillis(),
                    ),
                )
                fixture.manage.deleteTransactionWithSnapshot(tx3.id)
                fixture.manage.deleteTrashedPermanently(surviving.single().id)
                db.trashRepo.getAll() shouldHaveSize 1
                fixture.manage.emptyTrash() shouldBe 1
                db.trashRepo.getAll().shouldBeEmpty()
                db.accountRepo.getById(acc.id).shouldNotBeNull().balanceCents shouldBe 100_000L
            }
        }

    @Test
    fun `P1-14 restoreFromTrash surfaces structured fallback outcome when original account category or ledger was deleted`() =
        runBugProperty(
            bugId = "P1-14",
            testName = "trashRestoreSurfacesStructuredFallbackMetadata",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                Arb.long(100L..50_000L),
                Arb.boolean(),
                Arb.boolean(),
                Arb.boolean(),
                Arb.enum<TransactionReviewState>(),
            ) { amountCents, deleteAccount, deleteCategory, deleteLedger, reviewState ->
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val subLedgerId = fixture.manage.saveLedger(Ledger(uid = "", name = "旅行账本", isDefault = false))
                val customCatId = fixture.manage.saveCategory(Category(uid = "", name = "门票", direction = Direction.EXPENSE))
                val tempAcc = db.seedAccount("acc_temp", "临时卡", AccountType.ASSET, 100_000L)

                val tx = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = subLedgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amountCents,
                        categoryId = customCatId,
                        accountId = tempAcc.id,
                        merchant = "景区门票",
                        occurredAtMs = baseMs,
                        reviewState = reviewState,
                    ),
                )
                fixture.manage.deleteTransactionWithSnapshot(tx.id)
                if (deleteAccount) fixture.manage.deleteOrArchiveAccount(tempAcc.id).shouldBeTrue()
                if (deleteCategory) fixture.manage.deleteCategory(customCatId).shouldBeTrue()
                if (deleteLedger) fixture.manage.deleteLedger(subLedgerId)

                val trashed = db.trashRepo.getAll().single()
                val result = fixture.manage.restoreFromTrash(trashed.id)

                result.accountCleared shouldBe deleteAccount
                result.accountFallback.shouldBeFalse()
                result.categoryFallback shouldBe deleteCategory
                result.ledgerFallback shouldBe deleteLedger
                result.hasReferenceFallback shouldBe (deleteAccount || deleteCategory || deleteLedger)
                val expectedBalanceUpdated = !deleteAccount && reviewState == TransactionReviewState.POSTED
                result.balanceUpdated shouldBe expectedBalanceUpdated

                if (deleteAccount) {
                    result.transaction.accountId.shouldBeNull()
                } else {
                    result.transaction.accountId shouldBe tempAcc.id
                    val expectedBal = if (reviewState == TransactionReviewState.POSTED) 100_000L - amountCents else 100_000L
                    db.accountRepo.getById(tempAcc.id).shouldNotBeNull().balanceCents shouldBe expectedBal
                }
                if (deleteCategory) {
                    result.transaction.categoryId.shouldBeNull()
                } else {
                    result.transaction.categoryId shouldBe customCatId
                }
                if (deleteLedger) {
                    result.transaction.ledgerId shouldBe basics.ledgerId
                    result.restoredLedgerName shouldBe "日常账本"
                } else {
                    result.transaction.ledgerId shouldBe subLedgerId
                    result.restoredLedgerName shouldBe "旅行账本"
                }
            }

            // Refund whose own account and category were deleted falls back to parent expense's account/category.
            run {
                val clock = TestClockPort(baseMs)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val parentAcc = db.seedAccount("acc_parent", "主卡", AccountType.ASSET, 200_000L)
                val refundOnlyAcc = db.seedAccount("acc_refund", "退款临时卡", AccountType.ASSET, 50_000L)
                val refundOnlyCat = fixture.manage.saveCategory(Category(uid = "", name = "临时退款类", direction = Direction.EXPENSE))

                val parent = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = 10_000L,
                        categoryId = basics.foodCategoryId,
                        accountId = parentAcc.id,
                        merchant = "测试店",
                        occurredAtMs = baseMs,
                    ),
                )
                val refund = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = 4_000L,
                        categoryId = refundOnlyCat,
                        accountId = refundOnlyAcc.id,
                        refundOfId = parent.id,
                        merchant = "测试店",
                        occurredAtMs = baseMs + 60_000L,
                    ),
                )
                fixture.manage.deleteTransactionWithSnapshot(refund.id)
                fixture.manage.deleteOrArchiveAccount(refundOnlyAcc.id).shouldBeTrue()
                fixture.manage.deleteCategory(refundOnlyCat).shouldBeTrue()

                val restoredRefund = fixture.manage.restoreFromTrash(db.trashRepo.getAll().single().id)
                restoredRefund.accountCleared.shouldBeFalse()
                restoredRefund.accountFallback.shouldBeTrue()
                restoredRefund.categoryFallback.shouldBeTrue()
                restoredRefund.ledgerFallback.shouldBeFalse()
                restoredRefund.balanceUpdated.shouldBeTrue()
                restoredRefund.transaction.accountId shouldBe parentAcc.id
                restoredRefund.transaction.categoryId shouldBe basics.foodCategoryId
                db.accountRepo.getById(parentAcc.id).shouldNotBeNull().balanceCents shouldBe 194_000L
            }
        }
}

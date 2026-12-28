/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.domain

import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CsvCodecSupport
import com.evenau25.qingjian.core.bookkeeping.CsvExportRow
import com.evenau25.qingjian.core.bookkeeping.CsvExporter
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Budget
import com.evenau25.qingjian.domain.model.BudgetPeriodType
import com.evenau25.qingjian.domain.model.DomainValidationException
import com.evenau25.qingjian.domain.model.ImportBatchFormat
import com.evenau25.qingjian.domain.model.StatsPeriodType
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.toCoreSource
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.pbt.SyntheticArbs
import com.evenau25.qingjian.pbt.runBugProperty
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.withEdgecases
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Domain-level property & contract tests for transaction `discountCents`:
 * - `CommitTransactionUseCase`: strict actual-paid balance conservation across ASSET & LIABILITY,
 *   derived `originalAmountCents`, linked-refund cap strictly on `amountCents`, rejection of invalid
 *   discounts, and `LedgerManagementUseCase.restoreTransaction` preservation.
 * - `ComputeStatsUseCase`: stats & budgets remain strictly actual-paid while `totalDiscountCents`
 *   aggregates only `POSTED` `EXPENSE` rows in window.
 * - `BackupRestoreUseCase` & `ImportBillsUseCase`: full round-trip + backward compatibility.
 */
class DiscountDomainInvariantsPropertyTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val anchorDate: LocalDate = LocalDate.of(2026, 6, 15)
    private val anchorMs: Long = anchorDate.atTime(12, 0).atZone(shanghai).toInstant().toEpochMilli()

    @Test
    fun `CommitTransactionUseCase conserves balances strictly on amountCents across discounts refunds updates and undo restore`() =
        runBugProperty(
            bugId = "DISCOUNT-DOM-01",
            testName = "commit_transaction_discount_conservation_and_invariants",
            iterations = 50,
        ) { config ->
            val amtArb = Arb.long(100L..500_000L).withEdgecases(100L, 500L, 2_334L)
            val discArb = Arb.long(0L..500_000L).withEdgecases(0L, 26L, 2_500L)

            checkAll(config, Arb.element(AccountType.ASSET, AccountType.LIABILITY), amtArb, discArb) { accType, amount, discount ->
                val clock = TestClockPort(anchorMs, shanghai)
                val db = FakeDomainDatabase()
                val fixture = db.useCases(clock)
                val basics = db.seedBasicLedgerAndCategories()
                val acc = db.seedAccount("a1", "主账户", accType, 100_000L)
                val acc2 = db.seedAccount("a2", "副账户", AccountType.ASSET, 50_000L)

                val saved = fixture.commit.add(
                    TransactionDraft(
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "瑞幸咖啡",
                        occurredAtMs = anchorMs,
                        discountCents = discount,
                    ),
                )
                saved.amountCents shouldBe amount
                saved.discountCents shouldBe discount
                saved.hasDiscount shouldBe (discount > 0L)
                saved.originalAmountCents shouldBe (amount + discount)

                val expectedAfterAdd = if (accType == AccountType.ASSET) 100_000L - amount else 100_000L + amount
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe expectedAfterAdd

                // Editing only discountCents MUST NOT touch account balance.
                val updatedDiscount = discount + 100L
                val edited = fixture.commit.update(
                    saved.id,
                    TransactionDraft(
                        uid = saved.uid,
                        ledgerId = saved.ledgerId,
                        type = saved.type,
                        amountCents = amount,
                        categoryId = saved.categoryId,
                        accountId = saved.accountId,
                        merchant = saved.merchant,
                        occurredAtMs = saved.occurredAtMs,
                        discountCents = updatedDiscount,
                    ),
                )
                edited.discountCents shouldBe updatedDiscount
                edited.originalAmountCents shouldBe (amount + updatedDiscount)
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe expectedAfterAdd

                // Linked refund cap is strictly orig.amountCents, NEVER orig.originalAmountCents!
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.REFUND,
                            amountCents = amount + 1L,
                            categoryId = basics.foodCategoryId,
                            accountId = acc.id,
                            refundOfId = saved.id,
                            occurredAtMs = anchorMs + 1_000L,
                        ),
                    )
                }

                // Non-EXPENSE with discountCents > 0 rejected with DomainValidationException.
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.INCOME,
                            amountCents = amount,
                            categoryId = basics.fallbackIncomeCategoryId,
                            accountId = acc.id,
                            occurredAtMs = anchorMs,
                            discountCents = 10L,
                        ),
                    )
                }
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.TRANSFER,
                            amountCents = amount,
                            accountId = acc.id,
                            toAccountId = acc2.id,
                            occurredAtMs = anchorMs,
                            discountCents = 10L,
                        ),
                    )
                }
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.REFUND,
                            amountCents = 50L,
                            categoryId = basics.foodCategoryId,
                            accountId = acc.id,
                            refundOfId = saved.id,
                            occurredAtMs = anchorMs + 1_000L,
                            discountCents = 5L,
                        ),
                    )
                }
                shouldThrow<DomainValidationException> {
                    fixture.commit.add(
                        TransactionDraft(
                            ledgerId = basics.ledgerId,
                            type = TransactionKind.EXPENSE,
                            amountCents = Money.MAX_CENTS,
                            categoryId = basics.foodCategoryId,
                            accountId = acc.id,
                            occurredAtMs = anchorMs,
                            discountCents = 1L,
                        ),
                    )
                }

                // Delete + LedgerManagementUseCase.restoreTransaction preserves discountCents and balances.
                val deletedSnapshot = fixture.manage.deleteTransactionWithSnapshot(saved.id)
                deletedSnapshot.discountCents shouldBe updatedDiscount
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe 100_000L

                val restored = fixture.manage.restoreTransaction(deletedSnapshot)
                restored.discountCents shouldBe updatedDiscount
                restored.amountCents shouldBe amount
                db.accountRepo.getById(acc.id)!!.balanceCents shouldBe expectedAfterAdd
            }
        }

    @Test
    fun `ComputeStatsUseCase sums POSTED EXPENSE totalDiscountCents without altering actual-paid totals or budgets`() =
        runTest {
            val clock = TestClockPort(anchorMs, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("a1", "微信零钱", AccountType.ASSET, 200_000L)

            db.budgetRepo.upsert(
                Budget(
                    ledgerId = basics.ledgerId,
                    categoryId = null,
                    periodType = BudgetPeriodType.MONTHLY,
                    yearMonth = 202606,
                    limitCents = 50_000L,
                ),
            )
            val exp1 = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_334L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = anchorMs,
                    discountCents = 26L,
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 500L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = anchorMs + 1_000L,
                    discountCents = 2_500L,
                ),
            )
            // REVIEW discounted expense must NOT inflate totalDiscountCents or netExpenseCents.
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 1_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = anchorMs + 2_000L,
                    reviewState = TransactionReviewState.REVIEW,
                    discountCents = 400L,
                ),
            )
            // Partial refund reduces netExpenseCents without inflating income.
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 334L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    refundOfId = exp1.id,
                    occurredAtMs = anchorMs + 3_000L,
                ),
            )

            val stats = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, anchorDate)
            stats.grossExpenseCents shouldBe 2_834L
            stats.refundedCents shouldBe 334L
            stats.netExpenseCents shouldBe 2_500L
            stats.totalIncomeCents shouldBe 0L
            stats.totalDiscountCents shouldBe 2_522L
            stats.categoryBreakdown.sumOf { it.amountCents } shouldBe 2_500L
            stats.budgetStatuses.single().spentCents shouldBe 2_500L
        }

    @Test
    fun `P2-6 ComputeStatsUseCase deducts discountCents on full and partial posted refunds and ignores REVIEW refunds`() =
        runTest {
            val clock = TestClockPort(anchorMs, shanghai)
            val db = FakeDomainDatabase()
            val fixture = db.useCases(clock)
            val basics = db.seedBasicLedgerAndCategories()
            val acc = db.seedAccount("a1", "微信零钱", AccountType.ASSET, 200_000L)

            // 1. Fully refunded expense (¥100 paid, ¥20 discount, ¥100 posted refund) -> effective discount = 0.
            val fullExp = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = anchorMs,
                    discountCents = 2_000L,
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 10_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    refundOfId = fullExp.id,
                    occurredAtMs = anchorMs + 1_000L,
                ),
            )

            // 2. Partially refunded expense (¥100 paid, ¥20 discount, ¥25 posted refund -> 75% net -> ¥15 discount).
            val partExp = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = anchorMs + 2_000L,
                    discountCents = 2_000L,
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 2_500L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    refundOfId = partExp.id,
                    occurredAtMs = anchorMs + 3_000L,
                ),
            )

            // 3. Expense with REVIEW refund (¥100 paid, ¥10 discount, ¥100 REVIEW refund) -> keeps full ¥10 until posted.
            val reviewRefExp = fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 10_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    occurredAtMs = anchorMs + 4_000L,
                    discountCents = 1_000L,
                ),
            )
            fixture.commit.add(
                TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.REFUND,
                    amountCents = 10_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    refundOfId = reviewRefExp.id,
                    occurredAtMs = anchorMs + 5_000L,
                    reviewState = TransactionReviewState.REVIEW,
                ),
            )

            val stats = fixture.stats.loadForPeriod(basics.ledgerId, StatsPeriodType.MONTH, anchorDate)
            stats.totalDiscountCents shouldBe 2_500L // 0 + 1_500 + 1_000
        }

    @Test
    fun `P2-6 suspend helpers never swallow CancellationException during merchant learning`() = runTest {
        val clock = TestClockPort(anchorMs, shanghai)
        val db = FakeDomainDatabase()
        val fixture = db.useCases(clock)
        val basics = db.seedBasicLedgerAndCategories()
        val acc = db.seedAccount("a1", "微信零钱", AccountType.ASSET, 200_000L)
        val otherCatId = db.categoryRepo.getAll()
            .first { it.direction == com.evenau25.qingjian.core.Direction.EXPENSE && it.id != basics.foodCategoryId }.id

        val initial = fixture.commit.add(
            TransactionDraft(
                ledgerId = basics.ledgerId,
                type = TransactionKind.EXPENSE,
                amountCents = 2_000L,
                categoryId = otherCatId,
                accountId = acc.id,
                merchant = "瑞幸咖啡",
                occurredAtMs = anchorMs,
            ),
        )

        var threwCancel = false
        try {
            com.evenau25.qingjian.domain.usecase.saveTransactionWithLearning(
                draft = TransactionDraft(
                    ledgerId = basics.ledgerId,
                    type = TransactionKind.EXPENSE,
                    amountCents = 2_000L,
                    categoryId = basics.foodCategoryId,
                    accountId = acc.id,
                    merchant = "瑞幸咖啡",
                    occurredAtMs = anchorMs,
                ),
                editTransactionId = initial.id,
                transactionRepository = db.txRepo,
                commitAdd = fixture.commit::add,
                commitUpdate = fixture.commit::update,
                learnMerchantCategory = { _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") },
            )
        } catch (_: kotlinx.coroutines.CancellationException) {
            threwCancel = true
        }
        threwCancel shouldBe true
    }

    @Test
    fun `BackupRestoreUseCase and ImportBillsUseCase preserve discountCents across JSON and CSV round-trips and legacy imports`() =
        runBugProperty(
            bugId = "DISCOUNT-DOM-02",
            testName = "backup_and_import_discount_round_trip_and_legacy_compat",
            iterations = 30,
        ) { config ->
            val amtArb = Arb.long(100L..200_000L).withEdgecases(500L, 2_334L)
            val discArb = Arb.long(0L..200_000L).withEdgecases(0L, 26L, 2_500L)

            checkAll(config, SyntheticArbs.wholeSecondEpochMs(), amtArb, discArb) { ts, amount, discount ->
                val clock = TestClockPort(ts, shanghai)
                val srcDb = FakeDomainDatabase()
                val src = srcDb.useCases(clock)
                val basics = srcDb.seedBasicLedgerAndCategories()
                val acc = srcDb.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val expUid = UUID.nameUUIDFromBytes("exp-$ts-$amount-$discount".toByteArray()).toString()
                val savedExp = src.commit.add(
                    TransactionDraft(
                        uid = expUid,
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.EXPENSE,
                        amountCents = amount,
                        categoryId = basics.foodCategoryId,
                        accountId = acc.id,
                        merchant = "瑞幸咖啡",
                        occurredAtMs = ts,
                        discountCents = discount,
                    ),
                )
                val refundAmt = (amount / 2L).coerceAtLeast(1L)
                val savedRef = src.commit.add(
                    TransactionDraft(
                        uid = UUID.nameUUIDFromBytes("ref-$ts-$amount".toByteArray()).toString(),
                        ledgerId = basics.ledgerId,
                        type = TransactionKind.REFUND,
                        amountCents = refundAmt,
                        accountId = acc.id,
                        refundOfId = savedExp.id,
                        occurredAtMs = ts + 1_000L,
                    ),
                )

                // 1. PlainBackup JSON export -> full restore preserves discountCents and exact balances.
                val json = src.backup.exportJson("1.2.0")
                val expectedBalance = srcDb.accountRepo.getById(acc.id)!!.balanceCents

                val restoredDb = FakeDomainDatabase().apply { nextId = 500L }
                val restored = restoredDb.useCases(clock)
                restored.backup.restoreFromJson(json)
                restoredDb.txRepo.getByUid(expUid).shouldNotBeNull().discountCents shouldBe discount
                restoredDb.txRepo.getByUid(savedRef.uid).shouldNotBeNull().discountCents shouldBe 0L
                restoredDb.accountRepo.getByUid("a_wx")!!.balanceCents shouldBe expectedBalance

                // 2. ImportBillsUseCase via JSON backup preserves discountCents.
                val jsonImportDb = FakeDomainDatabase()
                val jsonImporter = jsonImportDb.useCases(clock)
                val importBasics = jsonImportDb.seedBasicLedgerAndCategories()
                val jsonPreview = jsonImporter.importer.preview(json.toByteArray(Charsets.UTF_8), "backup.json")
                jsonPreview.format shouldBe ImportBatchFormat.QINGJIAN_BACKUP_JSON
                val jsonCommit = jsonImporter.importer.commit(jsonPreview, importBasics.ledgerId)
                jsonCommit.batch.importedCount shouldBe 2
                jsonImportDb.txRepo.getByUid(expUid).shouldNotBeNull().discountCents shouldBe discount

                // 3. QingJian 22-col CSV export -> import -> undo preserves discountCents & balances.
                val csvRows = listOf(
                    CsvExportRow(
                        uid = savedExp.uid,
                        occurredAtMs = savedExp.occurredAtMs,
                        kind = savedExp.type,
                        amountCents = savedExp.amountCents,
                        category = "餐饮美食",
                        accountName = "微信零钱",
                        merchant = savedExp.merchant,
                        source = savedExp.source.toCoreSource(),
                        origin = savedExp.origin,
                        recordedAtMs = savedExp.createdAtMs,
                        discountCents = savedExp.discountCents,
                    ),
                )
                val csvBytes = CsvExporter.exportToBytes(csvRows, shanghai)
                val csvDb = FakeDomainDatabase()
                val csvFixture = csvDb.useCases(clock)
                val csvBasics = csvDb.seedBasicLedgerAndCategories()
                val csvAcc = csvDb.seedAccount("a_wx", "微信零钱", AccountType.ASSET, 500_000L)

                val csvPreview = csvFixture.importer.preview(csvBytes, "qingjian_v22.csv")
                csvPreview.format shouldBe ImportBatchFormat.QINGJIAN_CSV
                csvPreview.errorCount shouldBe 0
                val csvCommit = csvFixture.importer.commit(csvPreview, csvBasics.ledgerId)
                csvCommit.batch.importedCount shouldBe 1
                csvDb.txRepo.getByUid(savedExp.uid).shouldNotBeNull().discountCents shouldBe discount
                csvDb.accountRepo.getById(csvAcc.id)!!.balanceCents shouldBe (500_000L - amount)

                val undo = csvFixture.importer.undoBatch(csvCommit.batch.id)
                undo.deletedTransactionCount shouldBe 1
                csvDb.accountRepo.getById(csvAcc.id)!!.balanceCents shouldBe 500_000L
            }

            // 4. Legacy 21-col QingJian CSV imports cleanly into ImportBillsUseCase with discountCents == 0L.
            val clock = TestClockPort(anchorMs, shanghai)
            val legacyDb = FakeDomainDatabase()
            val legacyFixture = legacyDb.useCases(clock)
            val basics = legacyDb.seedBasicLedgerAndCategories()
            val legacy21 = buildString {
                append(CsvCodecSupport.formatCsvRow(CsvCodecSupport.QINGJIAN_REQUIRED_HEADER)).append("\r\n")
                append(
                    CsvCodecSupport.formatCsvRow(
                        listOf(
                            "2026-06-15 12:00:00", "默认账本", "支出", "餐饮美食", "23.34", "CNY",
                            "微信零钱", "", "老账单", "", "uid-legacy-dom-21", "",
                            "手动记账", "manual", "2026-06-15 12:00:00", "交易时间",
                            "", "", "", "", "",
                        ),
                    ),
                ).append("\r\n")
            }.toByteArray(Charsets.UTF_8)
            val legacyPreview = legacyFixture.importer.preview(legacy21, "legacy21.csv")
            legacyPreview.errorCount shouldBe 0
            legacyFixture.importer.commit(legacyPreview, basics.ledgerId).batch.importedCount shouldBe 1
            legacyDb.txRepo.getByUid("uid-legacy-dom-21").shouldNotBeNull().discountCents shouldBe 0L
        }
}

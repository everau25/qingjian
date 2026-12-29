/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.home

import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.prefs.AppPreferences
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.BudgetRepositoryPort
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.usecase.ComputeStatsUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.add.AddSheetDraftStorage
import com.evenau25.qingjian.ui.add.AddSheetRequest
import com.evenau25.qingjian.ui.add.VersionedAddDraft
import com.evenau25.qingjian.ui.add.AddSheetStateController
import com.evenau25.qingjian.ui.add.AddSheetSubmitDecision
import com.evenau25.qingjian.ui.add.SavedAddDraft
import com.evenau25.qingjian.ui.state.GlobalSnapshot
import com.evenau25.qingjian.ui.state.LedgerScopedSnapshot
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.TransactionFilter
import com.evenau25.qingjian.ui.state.UiControls
import com.evenau25.qingjian.ui.state.buildMainUiState
import com.evenau25.qingjian.ui.state.filterTransactions
import com.evenau25.qingjian.ui.state.resolvePendingReviewJumpMonth
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.checkAll
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Property & unit tests for `U-5` (confirming `REVIEW` bills across detail sheet, edit sheet, and home filter):
 * 1. [canConfirmReviewTransaction] cleanly distinguishes posted bills, ready review bills, and review refunds blocked by a review parent.
 * 2. [AddSheetStateController] preserves `BUG-023b` (no silent state flip on edit), while allowing explicit toggle between `REVIEW` and `POSTED` with refund guard validation.
 * 3. [TransactionFilter] / [filterTransactions] / [buildMainUiState] / [resolvePendingReviewJumpMonth] surface pending-review counts and cross-month focus cleanly.
 */
class ReviewStateConfirmationPropertyTest {

    private class NoopDraftStorage : AddSheetDraftStorage {
        override fun peekVersioned(): VersionedAddDraft? = null
        override fun save(draft: SavedAddDraft?): Long? = null
        override fun saveIfAbsent(draft: SavedAddDraft): Long? = null
        override fun clearIfVersion(expectedVersion: Long): Boolean = false
        override fun clear() = Unit
    }

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected port call: ${method.name}") } as T

    private val computeStats = ComputeStatsUseCase(
        txRepo = unusedPort<TransactionRepositoryPort>(),
        categoryRepo = unusedPort<CategoryRepositoryPort>(),
        budgetRepo = unusedPort<BudgetRepositoryPort>(),
    )
    private val ledger = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
    private val food = Category(id = 1L, uid = "c-1", name = "餐饮", direction = Direction.EXPENSE)
    private val transferIncome = Category(id = 2L, uid = "c-2", name = "转账收款", direction = Direction.INCOME)
    private val wechat = Account(
        id = 1L,
        uid = "a-1",
        name = "微信零钱",
        nameNormalized = normalizeAccountName("微信零钱"),
        accountType = AccountType.ASSET,
        balanceCents = 100_000L,
    )
    private val bank = Account(
        id = 2L,
        uid = "a-2",
        name = "农业银行",
        nameNormalized = normalizeAccountName("农业银行"),
        accountType = AccountType.ASSET,
        balanceCents = 200_000L,
    )

    private fun tx(
        id: Long,
        type: TransactionKind = TransactionKind.INCOME,
        amountCents: Long = 100L,
        reviewState: TransactionReviewState = TransactionReviewState.REVIEW,
        refundOfId: Long? = null,
        date: LocalDate = LocalDate.of(2026, 12, 27),
    ): Transaction {
        val ms = date.atTime(10, 29).atZone(zone).toInstant().toEpochMilli()
        return Transaction(
            id = id,
            uid = "tx-$id",
            ledgerId = ledger.id,
            type = type,
            amountCents = amountCents,
            categoryId = if (type == TransactionKind.INCOME) transferIncome.id else if (type == TransactionKind.TRANSFER) null else food.id,
            accountId = wechat.id,
            toAccountId = if (type == TransactionKind.TRANSFER) bank.id else null,
            accountEffectCents = if (reviewState == TransactionReviewState.POSTED) amountCents else 0L,
            refundOfId = refundOfId,
            merchant = "微信转账收款",
            note = "疑似账户互转",
            occurredAtMs = ms,
            source = TransactionSource.OCR,
            reviewState = reviewState,
        )
    }

    @Test
    fun `U-5 canConfirmReviewTransaction enforces review eligibility and parent-before-refund order`() =
        runBugProperty(
            bugId = "U-5",
            testName = "detail_sheet_confirm_review_eligibility",
            iterations = 60,
        ) { config ->
            checkAll(
                config,
                Arb.enum<TransactionKind>(),
                Arb.enum<TransactionReviewState>(),
                Arb.enum<TransactionReviewState>(),
            ) { kind, txState, origState ->
                val orig = tx(id = 10L, type = TransactionKind.EXPENSE, amountCents = 5_000L, reviewState = origState)
                val target = tx(
                    id = 20L,
                    type = kind,
                    amountCents = 1_000L,
                    reviewState = txState,
                    refundOfId = if (kind == TransactionKind.REFUND) orig.id else null,
                )
                val eligibility = canConfirmReviewTransaction(
                    transaction = target,
                    originalTransaction = if (kind == TransactionKind.REFUND) orig else null,
                )
                val expected = when {
                    txState != TransactionReviewState.REVIEW -> ReviewConfirmEligibility.NOT_REVIEW
                    kind == TransactionKind.REFUND && origState == TransactionReviewState.REVIEW ->
                        ReviewConfirmEligibility.BLOCKED_BY_REVIEW_ORIGINAL
                    else -> ReviewConfirmEligibility.READY
                }
                eligibility shouldBe expected
            }
        }

    @Test
    fun `U-5 AddSheetStateController keeps BUG-023b default while supporting explicit review toggle and refund guards`() {
        val reviewIncome = tx(id = 1L, type = TransactionKind.INCOME, amountCents = 100L, reviewState = TransactionReviewState.REVIEW)
        val reviewExpense = tx(id = 2L, type = TransactionKind.EXPENSE, amountCents = 5_000L, reviewState = TransactionReviewState.REVIEW)
        val reviewRefund = tx(id = 3L, type = TransactionKind.REFUND, amountCents = 1_000L, reviewState = TransactionReviewState.REVIEW, refundOfId = reviewExpense.id)
        val postedExpense = tx(id = 4L, type = TransactionKind.EXPENSE, amountCents = 8_000L, reviewState = TransactionReviewState.POSTED)
        val postedRefund = tx(id = 5L, type = TransactionKind.REFUND, amountCents = 2_000L, reviewState = TransactionReviewState.POSTED, refundOfId = postedExpense.id)
        val allTxs = listOf(reviewIncome, reviewExpense, reviewRefund, postedExpense, postedRefund)
        val mainState = MainUiState(
            ledgers = listOf(ledger),
            activeLedger = ledger,
            accounts = listOf(wechat, bank),
            allAccounts = listOf(wechat, bank),
            categories = listOf(food, transferIncome),
            allCategories = listOf(food, transferIncome),
            allLedgerTransactions = allTxs,
            accountsById = mapOf(wechat.id to wechat, bank.id to bank),
            categoriesById = mapOf(food.id to food, transferIncome.id to transferIncome),
        )

        // 1. Default edit of REVIEW income preserves REVIEW (BUG-023b).
        val ctrl1 = AddSheetStateController.create(
            request = AddSheetRequest(key = 1L, editTxId = reviewIncome.id),
            mainState = mainState,
            zoneId = zone,
            draftStorage = NoopDraftStorage(),
        )
        ctrl1.state.effectiveEditReviewState shouldBe TransactionReviewState.REVIEW
        val d1 = ctrl1.prepareSubmit(effectiveLedgerTxs = allTxs, categoriesById = mainState.categoriesById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        d1.draft.reviewState shouldBe TransactionReviewState.REVIEW

        // 2. Explicit toggle to POSTED promotes REVIEW -> POSTED on submit.
        val ctrl2 = AddSheetStateController.create(
            request = AddSheetRequest(key = 2L, editTxId = reviewIncome.id),
            mainState = mainState,
            zoneId = zone,
            draftStorage = NoopDraftStorage(),
        )
        ctrl2.onToggleEditReviewState(TransactionReviewState.POSTED)
        ctrl2.state.effectiveEditReviewState shouldBe TransactionReviewState.POSTED
        val d2 = ctrl2.prepareSubmit(effectiveLedgerTxs = allTxs, categoriesById = mainState.categoriesById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        d2.draft.reviewState shouldBe TransactionReviewState.POSTED

        // 3. Toggling a REVIEW refund linked to a REVIEW original to POSTED is blocked with clear message.
        val ctrl3 = AddSheetStateController.create(
            request = AddSheetRequest(key = 3L, editTxId = reviewRefund.id),
            mainState = mainState,
            zoneId = zone,
            draftStorage = NoopDraftStorage(),
        )
        ctrl3.onToggleEditReviewState(TransactionReviewState.POSTED)
        val err3 = ctrl3.prepareSubmit(
            selectedRefundOrig = reviewExpense,
            effectiveLedgerTxs = allTxs,
            categoriesById = mainState.categoriesById,
        ).shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        err3.message shouldContain "待核对"

        // 4. Downgrading a POSTED expense that has a POSTED linked refund to REVIEW is blocked.
        val ctrl4 = AddSheetStateController.create(
            request = AddSheetRequest(key = 4L, editTxId = postedExpense.id),
            mainState = mainState,
            zoneId = zone,
            draftStorage = NoopDraftStorage(),
        )
        ctrl4.onToggleEditReviewState(TransactionReviewState.REVIEW)
        val err4 = ctrl4.prepareSubmit(
            effectiveLedgerTxs = allTxs,
            categoriesById = mainState.categoriesById,
        ).shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        err4.message shouldContain "关联退款"
    }

    @Test
    fun `U-5 Home reviewState filter, pending count across months, and jump target work consistently`() {
        val novReview = tx(id = 1L, reviewState = TransactionReviewState.REVIEW, date = LocalDate.of(2026, 11, 20))
        val decPosted = tx(id = 2L, reviewState = TransactionReviewState.POSTED, date = LocalDate.of(2026, 12, 10))
        val decReview = tx(id = 3L, reviewState = TransactionReviewState.REVIEW, date = LocalDate.of(2026, 12, 27))
        val allTxs = listOf(decReview, decPosted, novReview)

        val reviewOnlyFilter = TransactionFilter(reviewState = TransactionReviewState.REVIEW)
        reviewOnlyFilter.isActive.shouldBeTrue()
        TransactionFilter().isActive.shouldBeFalse()

        val filteredDec = filterTransactions(
            transactions = listOf(decReview, decPosted),
            filter = reviewOnlyFilter,
            categoriesById = mapOf(food.id to food, transferIncome.id to transferIncome),
            accountsById = mapOf(wechat.id to wechat),
        )
        filteredDec.map { it.id } shouldContainExactly listOf(decReview.id)

        val built = buildMainUiState(
            global = GlobalSnapshot(
                ledgers = listOf(ledger),
                allAccounts = listOf(wechat, bank),
                allCategories = listOf(food, transferIncome),
                recurringRules = emptyList(),
                importBatches = emptyList(),
            ),
            prefs = AppPreferences(),
            prefsLoaded = true,
            scoped = LedgerScopedSnapshot(ledger.id, allTxs, emptyList()),
            ctrl = UiControls(
                selectedMonth = YearMonth.of(2026, 12),
                selectedDate = LocalDate.of(2026, 12, 27),
                filterReviewState = TransactionReviewState.REVIEW,
                statsAnchorDate = LocalDate.of(2026, 12, 27),
            ),
            rev = 1L,
            err = null,
            nowMs = LocalDate.of(2026, 12, 27).atTime(14, 0).atZone(zone).toInstant().toEpochMilli(),
            zone = zone,
            computeStatsUseCase = computeStats,
        )
        built.pendingReviewCount shouldBe 2
        built.latestPendingReviewMonth shouldBe YearMonth.of(2026, 12)
        built.filteredMonthTransactions.map { it.id } shouldContainExactly listOf(decReview.id)

        // When current month has a REVIEW bill, stay on current month.
        resolvePendingReviewJumpMonth(
            selectedMonth = YearMonth.of(2026, 12),
            monthTransactions = listOf(decReview, decPosted),
            latestPendingReviewMonth = YearMonth.of(2026, 12),
        ) shouldBe YearMonth.of(2026, 12)

        // When current month has NO REVIEW bills, jump to latestPendingReviewMonth.
        resolvePendingReviewJumpMonth(
            selectedMonth = YearMonth.of(2026, 12),
            monthTransactions = listOf(decPosted),
            latestPendingReviewMonth = YearMonth.of(2026, 11),
        ) shouldBe YearMonth.of(2026, 11)
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.Money
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.overlay.buildOverlayOverrides
import com.evenau25.qingjian.ui.overlay.formatOverlayDiscountBadge
import com.evenau25.qingjian.ui.state.MainUiState
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import org.junit.Test
import java.time.ZoneId

/**
 * Unit & property tests for Phase 4B discount UX across AddSheet and FloatingConfirmOverlay:
 * - Heavy coupon (`discountCents > amountCents`) allowed as long as `amount + discount <= Money.MAX_CENTS`.
 * - Switching away from `EXPENSE` resets `discountCents` to `0L` in both AddSheet and Overlay overrides.
 * - `CaptureAddPrefill.discountCents` and `SavedAddDraft.hasContent` / restore preserve discounts cleanly.
 * - Overlay discount badge strictly redacts digits/symbols when `privacyMaskEnabled == true`.
 */
class AddSheetDiscountPropertyTest {

    private class MemoryDraftStorage(initial: SavedAddDraft? = null) : AddSheetDraftStorage {
        private var stored: SavedAddDraft? = initial?.takeIf { it.hasContent }
        override fun peek(): SavedAddDraft? = stored?.takeIf { it.hasContent }
        override fun save(draft: SavedAddDraft?) { stored = draft?.takeIf { it.hasContent } }
        override fun clear() { stored = null }
    }

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val nowMs: Long = 1_760_000_000_000L
    private val ledger = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
    private val catFood = Category(id = 1L, uid = "c-food", name = "餐饮", direction = Direction.EXPENSE)
    private val catSalary = Category(id = 2L, uid = "c-sal", name = "工资", direction = Direction.INCOME)
    private val allCats = listOf(catFood, catSalary)
    private val catsById = allCats.associateBy { it.id }
    private val acc = Account(
        id = 1L, uid = "a-1", name = "微信零钱", nameNormalized = normalizeAccountName("微信零钱"),
        accountType = AccountType.ASSET, balanceCents = 100_000L, sortOrder = 0,
    )

    private fun sampleState(): MainUiState = MainUiState(
        ledgers = listOf(ledger),
        activeLedger = ledger,
        accounts = listOf(acc),
        allAccounts = listOf(acc),
        categories = allCats,
        allCategories = allCats,
        accountsById = mapOf(acc.id to acc),
        categoriesById = catsById,
    )

    @Test
    fun `heavy coupon discount greater than actual amount validates and submits cleanly`() = runBugProperty(
        bugId = "UI-4B-DISCOUNT",
        testName = "heavy_coupon_discount_and_overflow_bounds",
    ) { config ->
        checkAll(
            config,
            Arb.long(1L..10_000L),
            Arb.long(10_001L..100_000L),
        ) { actualCents, heavyDiscountCents ->
            // Heavy coupon (e.g. 实付 ¥0.01 + 优惠 ¥50.00) must be accepted for EXPENSE.
            validateAddSheetDraft(
                cents = actualCents,
                ledgerId = ledger.id,
                kind = TransactionKind.EXPENSE,
                accountId = acc.id,
                toAccountId = null,
                refundOrig = null,
                allTxs = emptyList(),
                loadedEdit = null,
                calcError = null,
                discountCents = heavyDiscountCents,
            ).shouldBeNull()

            // Non-EXPENSE rejects positive discount.
            validateAddSheetDraft(
                cents = actualCents,
                ledgerId = ledger.id,
                kind = TransactionKind.INCOME,
                accountId = acc.id,
                toAccountId = null,
                refundOrig = null,
                allTxs = emptyList(),
                loadedEdit = null,
                calcError = null,
                discountCents = heavyDiscountCents,
            ).shouldNotBeNull()
        }

        // Overflow bound: actual + discount > Money.MAX_CENTS fails validation cleanly.
        validateAddSheetDraft(
            cents = Money.MAX_CENTS,
            ledgerId = ledger.id,
            kind = TransactionKind.EXPENSE,
            accountId = acc.id,
            toAccountId = null,
            refundOrig = null,
            allTxs = emptyList(),
            loadedEdit = null,
            calcError = null,
            discountCents = 1L,
        ).shouldNotBeNull()

        // Dialog parser: empty clears to 0L; negative/invalid rejected; heavy coupon accepted.
        parseAndValidateDiscountInput("", actualAmountCents = 100L) shouldBe (0L to null)
        parseAndValidateDiscountInput("25.50", actualAmountCents = 100L) shouldBe (2_550L to null)
        parseAndValidateDiscountInput("abc", actualAmountCents = 100L).second.shouldNotBeNull()
    }

    @Test
    fun `switching kind away from EXPENSE resets discount and SavedAddDraft tracks discount content`() {
        val draftOnlyDiscount = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 0L,
            categoryId = catFood.id,
            accountId = acc.id,
            toAccountId = null,
            ledgerId = ledger.id,
            refundOfId = null,
            merchant = "",
            note = "",
            occurredAtMs = nowMs,
            discountCents = 26L,
        )
        draftOnlyDiscount.hasContent.shouldBeTrue()

        val storage = MemoryDraftStorage(draftOnlyDiscount)
        val ctrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 10L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = storage,
        )
        ctrl.state.discountCents shouldBe 26L
        ctrl.state.draftBannerVisible.shouldBeTrue()

        // Switching to INCOME resets discount to 0L.
        ctrl.onSelectKind(TransactionKind.INCOME, null, catsById, allCats)
        ctrl.state.discountCents shouldBe 0L

        // Switching back to EXPENSE stays 0L until explicitly set.
        ctrl.onSelectKind(TransactionKind.EXPENSE, null, catsById, allCats)
        ctrl.onDiscountConfirmed(500L)
        ctrl.state.discountCents shouldBe 500L

        // Enter actual ¥12.00 and submit -> draft carries discountCents = 500L.
        ctrl.onCalcKey(CalcKey.D1)
        ctrl.onCalcKey(CalcKey.D2)
        val decision = ctrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        decision.draft.amountCents shouldBe 1_200L
        decision.draft.discountCents shouldBe 500L

        // Save with keepOpen = true resets discountCents back to 0L for the next entry.
        val fakeSaved = Transaction(
            id = 99L, uid = decision.draft.uid, ledgerId = ledger.id, type = TransactionKind.EXPENSE,
            amountCents = 1_200L, occurredAtMs = nowMs, discountCents = 500L,
        )
        ctrl.onSaveResult(Result.success(fakeSaved), keepOpen = true, privacyMask = false).shouldBeFalse()
        ctrl.state.discountCents shouldBe 0L
    }

    @Test
    fun `prefill and edit load propagate discountCents accurately`() {
        val prefill = CaptureAddPrefill(
            type = TransactionKind.EXPENSE,
            amountCents = 2_334L,
            ledgerId = ledger.id,
            categoryId = catFood.id,
            accountId = acc.id,
            refundOfId = null,
            merchant = "瑞幸咖啡",
            note = "",
            occurredAtMs = nowMs,
            discountCents = 26L,
        )
        val ctrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 20L, prefill = prefill),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = MemoryDraftStorage(),
        )
        ctrl.state.discountCents shouldBe 26L
        val decision = ctrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        decision.draft.discountCents shouldBe 26L

        // Async edit load hydrates existing transaction discountCents.
        val editCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 21L, editTxId = 55L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = MemoryDraftStorage(),
        )
        val loadedTx = Transaction(
            id = 55L, uid = "tx-55", ledgerId = ledger.id, type = TransactionKind.EXPENSE,
            amountCents = 1_980L, categoryId = catFood.id, accountId = acc.id,
            occurredAtMs = nowMs, discountCents = 320L,
        )
        editCtrl.onEditLoaded(55L, LoadedEditTransaction(transaction = loadedTx))
        editCtrl.state.discountCents shouldBe 320L
    }

    @Test
    fun `overlay discount badge and overrides obey expense-only and privacy-mask rules`() = runBugProperty(
        bugId = "UI-4B-OVERLAY",
        testName = "overlay_discount_badge_privacy_and_type_override",
    ) { config ->
        val baseCandidate = PendingCaptureCandidate(
            eventKey = "ev-1",
            capture = Capture(Source.OCR, "payment_auto:com.eg.android.AlipayGphone", "paid", nowMs),
            bill = ParsedBill(2_334L, Direction.EXPENSE, "星巴克", "餐饮", nowMs, null, true, "ok", discountCents = 26L),
            ledgerId = ledger.id,
            type = TransactionKind.EXPENSE,
            amountCents = 2_334L,
            categoryId = catFood.id,
            categoryName = "餐饮",
            accountId = acc.id,
            accountName = "微信零钱",
            merchant = "星巴克",
            note = "",
            occurredAtMs = nowMs,
            timeExplicit = true,
            reviewState = TransactionReviewState.POSTED,
            discountCents = 26L,
        )

        val expOverrides = buildOverlayOverrides(
            candidate = baseCandidate,
            selectedType = TransactionKind.EXPENSE,
            selectedCategoryId = catFood.id,
            selectedAccountId = acc.id,
            currentNote = "星巴克",
            explicitUserConfirm = true,
            categories = allCats,
        )
        expOverrides.discountCents shouldBe 26L

        val incOverrides = buildOverlayOverrides(
            candidate = baseCandidate,
            selectedType = TransactionKind.INCOME,
            selectedCategoryId = catSalary.id,
            selectedAccountId = acc.id,
            currentNote = "星巴克",
            explicitUserConfirm = true,
            categories = allCats,
        )
        incOverrides.discountCents shouldBe 0L

        checkAll(
            config,
            Arb.long(1L..200_000L),
            Arb.long(1L..50_000L),
        ) { amountCents, discountCents ->
            val shown = formatOverlayDiscountBadge(TransactionKind.EXPENSE, amountCents, discountCents, privacyMaskEnabled = false)
                .shouldNotBeNull()
            shown shouldContain "原 ¥"
            shown shouldContain "惠 ¥"

            val masked = formatOverlayDiscountBadge(TransactionKind.EXPENSE, amountCents, discountCents, privacyMaskEnabled = true)
                .shouldNotBeNull()
            masked shouldBe "已含优惠"
            masked.any(Char::isDigit).shouldBeFalse()
            masked shouldNotContain "¥"

            formatOverlayDiscountBadge(TransactionKind.INCOME, amountCents, discountCents, privacyMaskEnabled = false)
                .shouldBeNull()
        }
    }
}

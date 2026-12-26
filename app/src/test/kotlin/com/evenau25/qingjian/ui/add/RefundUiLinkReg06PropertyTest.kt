/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.buildCaptureAddPrefill
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.BookkeepingMath
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.AccountRepositoryPort
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CategoryRepositoryPort
import com.evenau25.qingjian.domain.port.IdentityRepositoryPort
import com.evenau25.qingjian.domain.port.LedgerRepositoryPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.domain.port.TransactionRunner
import com.evenau25.qingjian.domain.usecase.CommitTransactionUseCase
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.home.canRefundTransaction
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.PRIVACY_MASK_TEXT
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import java.time.ZoneId

/**
 * Property-based & regression tests for `REG-06` UI->Domain refund invariants:
 * 1. `canRefundTransaction` and `filterRefundableExpenses` filter out `REVIEW` expenses (and self-links).
 * 2. Selecting an original expense syncs `ledgerId`; switching ledger clears mismatched `refundOfId`;
 *    cross-ledger refundable picker loads strictly the target ledger without leaking active/stale ledgers.
 * 3. `resolveRemainingRefundableForEdit` stays consistent across edit/prefill/picker-switch and
 *    `validateAddSheetDraft` applies `privacyMask` (`****` vs `¥xx.xx`) while preserving `BUG-023b`.
 * 4. Cross-ledger `prefill.refundOfId` / `refundOfTxId` resolves via `txRepo` with strict stale-async guards.
 */
class RefundUiLinkReg06PropertyTest {

    private class FakeMultiLedgerTxRepo(private val rows: Map<Long, Transaction>) : TransactionRepositoryPort {
        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> =
            flowOf(rows.values.filter { it.ledgerId == ledgerId && it.occurredAtMs in startMs until endExclusiveMs })
        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = flowOf(emptyList())
        override suspend fun getAll(): List<Transaction> = rows.values.toList()
        override suspend fun getById(id: Long): Transaction? = rows[id]
        override suspend fun getByUid(uid: String): Transaction? = rows.values.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> =
            rows.values
                .filter { it.ledgerId == ledgerId && it.occurredAtMs >= startMs && it.occurredAtMs < endExclusiveMs }
                .sortedWith(compareByDescending<Transaction> { it.occurredAtMs }.thenByDescending { it.id })
        override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> = emptyList()
        override suspend fun getByImportBatch(batchId: Long): List<Transaction> = emptyList()
        override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> =
            rows.values.filter { it.type == TransactionKind.REFUND && it.refundOfId == originalTxId }
        override suspend fun sumLinkedRefunds(originalTxId: Long): Long = getLinkedRefunds(originalTxId).sumOf { it.amountCents }
        override suspend fun hasAnyForAccount(accountId: Long): Boolean =
            rows.values.any { it.accountId == accountId || it.toAccountId == accountId }
        override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean = false
        override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> = emptyList()
        override suspend fun insert(transaction: Transaction): Long = transaction.id
        override suspend fun update(transaction: Transaction) = Unit
        override suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun clearAll() = Unit
    }

    private fun sampleTx(
        id: Long,
        ledgerId: Long = 1L,
        type: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long = 10_000L,
        refundOfId: Long? = null,
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
        merchant: String = "商户-$id",
        occurredAtMs: Long = 1_760_000_000_000L + id * 1_000L,
    ): Transaction = Transaction(
        id = id,
        uid = "uid-$id",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = 3L,
        accountId = 4L,
        toAccountId = null,
        accountEffectCents = if (reviewState == TransactionReviewState.REVIEW) {
            0L
        } else if (type == TransactionKind.EXPENSE) {
            -amountCents
        } else {
            amountCents
        },
        toAccountEffectCents = 0L,
        refundOfId = refundOfId,
        merchant = merchant,
        note = "备注-$id",
        occurredAtMs = occurredAtMs,
        timeExplicit = true,
        source = TransactionSource.OCR,
        origin = "payment_auto:com.tencent.mm",
        externalTxId = "ext-$id",
        externalRefundId = null,
        reviewState = reviewState,
        duplicateOfId = null,
        recurringRuleId = null,
        recurringDueDay = null,
        importBatchId = null,
        createdAtMs = occurredAtMs,
        updatedAtMs = occurredAtMs,
    )

    @Test
    fun `REG-06 canRefundTransaction and filterRefundableExpenses strictly exclude REVIEW expenses and self-links`() =
        runBugProperty(
            bugId = "REG-06",
            testName = "refund_eligibility_excludes_review_and_self_link",
        ) { config ->
            checkAll(
                config,
                Arb.enum<TransactionKind>(),
                Arb.enum<TransactionReviewState>(),
                Arb.long(100L..100_000L),
                Arb.long(0L..120_000L),
                Arb.boolean(),
            ) { kind, reviewState, amount, refunded, hasParent ->
                val tx = sampleTx(
                    id = 10L,
                    type = kind,
                    amountCents = amount,
                    refundOfId = if (hasParent) 99L else null,
                    reviewState = reviewState,
                )
                val expectedCanRefund = kind == TransactionKind.EXPENSE &&
                    !hasParent &&
                    reviewState == TransactionReviewState.POSTED &&
                    (amount - refunded) > 0L
                canRefundTransaction(tx, refunded) shouldBe expectedCanRefund
            }

            // Concrete multi-transaction filter check: REVIEW, fully-refunded, non-expense, and self-id excluded.
            val postedOpen = sampleTx(id = 1L, amountCents = 5000L, reviewState = TransactionReviewState.POSTED, occurredAtMs = 3000L)
            val reviewExpense = sampleTx(id = 2L, amountCents = 8000L, reviewState = TransactionReviewState.REVIEW, occurredAtMs = 4000L)
            val postedFullByOther = sampleTx(id = 3L, amountCents = 3000L, reviewState = TransactionReviewState.POSTED, occurredAtMs = 5000L)
            val otherRefund = sampleTx(id = 30L, type = TransactionKind.REFUND, amountCents = 3000L, refundOfId = 3L)
            val postedFullByEdited = sampleTx(id = 4L, amountCents = 4000L, reviewState = TransactionReviewState.POSTED, occurredAtMs = 2000L)
            val editedRefund = sampleTx(id = 40L, type = TransactionKind.REFUND, amountCents = 4000L, refundOfId = 4L)
            val income = sampleTx(id = 5L, type = TransactionKind.INCOME, amountCents = 9000L, occurredAtMs = 6000L)
            val all = listOf(postedOpen, reviewExpense, postedFullByOther, otherRefund, postedFullByEdited, editedRefund, income)

            // New refund: only postedOpen is refundable (reviewExpense excluded!).
            filterRefundableExpenses(all, excludeRefundTxId = null) shouldContainExactly listOf(postedOpen)
            filterRefundableExpenses(all, excludeRefundTxId = null) shouldNotContain reviewExpense

            // Editing editedRefund (id=40): postedFullByEdited becomes refundable again, reviewExpense stays excluded.
            filterRefundableExpenses(all, excludeRefundTxId = editedRefund.id) shouldContainExactly listOf(postedOpen, postedFullByEdited)

            // Editing postedOpen itself and switching type to REFUND must NOT offer postedOpen as its own parent.
            filterRefundableExpenses(all, excludeRefundTxId = postedOpen.id).shouldBeEmpty()
        }

    @Test
    fun `REG-06 original selection syncs ledgerId, ledger switch clears mismatched link, and picker isolates target ledger`() =
        runBugProperty(
            bugId = "REG-06",
            testName = "refund_ledger_sync_switch_and_cross_ledger_picker_isolation",
        ) { config ->
            checkAll(config, Arb.long(1L..10L), Arb.long(11L..20L), Arb.long(21L..30L)) { ledgerA, ledgerB, ledgerC ->
                val expA = sampleTx(id = 101L, ledgerId = ledgerA, amountCents = 6000L, merchant = "账本A餐厅")
                val expBPosted = sampleTx(id = 201L, ledgerId = ledgerB, amountCents = 9000L, merchant = "账本B超市")
                val expBReview = sampleTx(id = 202L, ledgerId = ledgerB, amountCents = 7000L, reviewState = TransactionReviewState.REVIEW)
                val refundBPartial = sampleTx(id = 203L, ledgerId = ledgerB, type = TransactionKind.REFUND, amountCents = 2500L, refundOfId = 201L)
                val expC = sampleTx(id = 301L, ledgerId = ledgerC, amountCents = 4000L, merchant = "账本C书店")
                val repo = FakeMultiLedgerTxRepo(
                    listOf(expA, expBPosted, expBReview, refundBPartial, expC).associateBy { it.id },
                )

                // 1. Selecting an original expense syncs ledgerId = orig.ledgerId.
                val picked = applyRefundOriginalSelection(expBPosted, "", "", RefundAutoFillState())
                picked.ledgerId shouldBe ledgerB
                picked.merchant shouldBe "账本B超市"

                // 2. Switching ledger while kind == REFUND clears mismatched refundOfId; keeping same ledger preserves it.
                val sameLedger = applyLedgerSwitchForRefund(ledgerB, ledgerB, TransactionKind.REFUND, expBPosted.id, expBPosted)
                sameLedger shouldBe RefundLedgerSwitchResult(ledgerId = ledgerB, clearedRefundLink = false)

                val switchedLedger = applyLedgerSwitchForRefund(ledgerB, ledgerA, TransactionKind.REFUND, expBPosted.id, expBPosted)
                switchedLedger shouldBe RefundLedgerSwitchResult(ledgerId = ledgerA, clearedRefundLink = true)

                val switchedWhileLoading = applyLedgerSwitchForRefund(ledgerB, ledgerC, TransactionKind.REFUND, expBPosted.id, selectedRefundOrig = null)
                switchedWhileLoading shouldBe RefundLedgerSwitchResult(ledgerId = ledgerC, clearedRefundLink = true)

                val stayedWhileLoading = applyLedgerSwitchForRefund(ledgerB, ledgerB, TransactionKind.REFUND, expBPosted.id, selectedRefundOrig = null)
                stayedWhileLoading shouldBe RefundLedgerSwitchResult(ledgerId = ledgerB, clearedRefundLink = false)

                // 3. Cross-ledger transaction loading & resolution never leaks active ledger A or stale ledger B into C.
                val activeListA = listOf(expA)
                resolveRefundLedgerTransactions(ledgerA, ledgerA, activeListA, RefundLedgerTxsState.UsingActiveLedger) shouldContainExactly activeListA
                resolveRefundLedgerTransactions(ledgerB, ledgerA, activeListA, RefundLedgerTxsState.Loading(ledgerB)).shouldBeEmpty()

                val loadedB = loadLedgerTransactionsFromRepo(repo, ledgerB)
                val stateLoadedB = RefundLedgerTxsState.Loaded(ledgerB, loadedB)
                val effectiveB = resolveRefundLedgerTransactions(ledgerB, ledgerA, activeListA, stateLoadedB)
                filterRefundableExpenses(effectiveB, excludeRefundTxId = null) shouldContainExactly listOf(expBPosted)
                remainingRefundableCents(expBPosted, effectiveB, excludeRefundTxId = null) shouldBe 6500L
                remainingRefundableCents(expBPosted, effectiveB, excludeRefundTxId = refundBPartial.id) shouldBe 9000L

                // Fast switch B -> C: stale Loaded(B) must NEVER be returned for target ledger C.
                resolveRefundLedgerTransactions(ledgerC, ledgerA, activeListA, stateLoadedB).shouldBeEmpty()
                shouldApplyLoadedLedgerTransactions(
                    capturedRequestKey = 1L,
                    currentRequestKey = 1L,
                    capturedLedgerId = ledgerB,
                    currentLedgerId = ledgerC,
                    currentKind = TransactionKind.REFUND,
                    currentActiveLedgerId = ledgerA,
                ).shouldBeFalse()
                shouldApplyLoadedLedgerTransactions(
                    capturedRequestKey = 1L,
                    currentRequestKey = 1L,
                    capturedLedgerId = ledgerC,
                    currentLedgerId = ledgerC,
                    currentKind = TransactionKind.REFUND,
                    currentActiveLedgerId = ledgerA,
                ).shouldBeTrue()
            }
        }

    @Test
    fun `REG-06 edit remaining refundable consistency, privacyMask redaction, and BUG-023b reviewState preservation`() =
        runBugProperty(
            bugId = "REG-06",
            testName = "edit_remaining_consistency_privacy_mask_and_bug023b_preservation",
        ) { config ->
            checkAll(
                config,
                Arb.long(2_000L..80_000L),
                Arb.long(100L..1_500L),
                Arb.boolean(),
            ) { origCents, otherRefundCents, privacyMask ->
                val editedRefundCents = 400L
                val expectedRemain = origCents - otherRefundCents
                val ledgerA = 1L
                val ledgerB = 2L
                val origB = sampleTx(id = 500L, ledgerId = ledgerB, amountCents = origCents)
                val editedRefund = sampleTx(
                    id = 501L,
                    ledgerId = ledgerB,
                    type = TransactionKind.REFUND,
                    amountCents = editedRefundCents,
                    refundOfId = origB.id,
                )
                val otherRefund = sampleTx(
                    id = 502L,
                    ledgerId = ledgerB,
                    type = TransactionKind.REFUND,
                    amountCents = otherRefundCents,
                    refundOfId = origB.id,
                )
                val activeLedgerAMemory = listOf(sampleTx(id = 1L, ledgerId = ledgerA, amountCents = 9999L))
                val loadedEdit = LoadedEditTransaction(
                    transaction = editedRefund,
                    refundOriginal = origB,
                    refundOriginalOtherRefundsCents = otherRefundCents,
                )

                // Both RefundLinkSection and validateAddSheetDraft share resolveRemainingRefundableForEdit.
                resolveRemainingRefundableForEdit(origB, activeLedgerAMemory, loadedEdit) shouldBe expectedRemain
                resolveRemainingRefundableForEdit(origB, listOf(origB, editedRefund, otherRefund), loadedEdit) shouldBe expectedRemain

                // Exact boundary: expectedRemain succeeds; expectedRemain + 1 fails with masked/unmasked amount.
                validateAddSheetDraft(
                    cents = expectedRemain,
                    ledgerId = ledgerB,
                    kind = TransactionKind.REFUND,
                    accountId = 4L,
                    toAccountId = null,
                    refundOrig = origB,
                    allTxs = activeLedgerAMemory,
                    loadedEdit = loadedEdit,
                    calcError = null,
                    privacyMask = privacyMask,
                ).shouldBeNull()

                val overErr = validateAddSheetDraft(
                    cents = expectedRemain + 1L,
                    ledgerId = ledgerB,
                    kind = TransactionKind.REFUND,
                    accountId = 4L,
                    toAccountId = null,
                    refundOrig = origB,
                    allTxs = activeLedgerAMemory,
                    loadedEdit = loadedEdit,
                    calcError = null,
                    privacyMask = privacyMask,
                ).shouldNotBeNull()

                val rawAmount = BookkeepingMath.formatCents(expectedRemain, includeSymbol = true)
                if (privacyMask) {
                    overErr shouldContain PRIVACY_MASK_TEXT
                    overErr shouldNotContain "¥"
                    overErr shouldNotContain "￥"
                    overErr.none(Char::isDigit).shouldBeTrue()
                } else {
                    overErr shouldContain rawAmount
                    overErr shouldNotContain PRIVACY_MASK_TEXT
                }

                // Ledger mismatch is rejected defensively.
                validateAddSheetDraft(
                    cents = editedRefundCents,
                    ledgerId = ledgerA,
                    kind = TransactionKind.REFUND,
                    accountId = 4L,
                    toAccountId = null,
                    refundOrig = origB,
                    allTxs = activeLedgerAMemory,
                    loadedEdit = loadedEdit,
                    calcError = null,
                    privacyMask = privacyMask,
                ).shouldNotBeNull() shouldContain "同一账本"
            }

            // BUG-003 vs BUG-023b: new POSTED refund on REVIEW original is rejected, while editing an existing
            // REVIEW refund on a REVIEW original stays allowed and preserves reviewState verbatim.
            val reviewOrig = sampleTx(id = 600L, ledgerId = 2L, amountCents = 5000L, reviewState = TransactionReviewState.REVIEW)
            val reviewRefund = sampleTx(
                id = 601L,
                ledgerId = 2L,
                type = TransactionKind.REFUND,
                amountCents = 2000L,
                refundOfId = reviewOrig.id,
                reviewState = TransactionReviewState.REVIEW,
            )
            validateAddSheetDraft(
                cents = 1000L,
                ledgerId = 2L,
                kind = TransactionKind.REFUND,
                accountId = 4L,
                toAccountId = null,
                refundOrig = reviewOrig,
                allTxs = listOf(reviewOrig),
                loadedEdit = null,
                calcError = null,
            ).shouldNotBeNull() shouldContain "待核对"

            val loadedReviewEdit = LoadedEditTransaction(
                transaction = reviewRefund,
                refundOriginal = reviewOrig,
                refundOriginalOtherRefundsCents = 0L,
            )
            validateAddSheetDraft(
                cents = 2000L,
                ledgerId = 2L,
                kind = TransactionKind.REFUND,
                accountId = 4L,
                toAccountId = null,
                refundOrig = reviewOrig,
                allTxs = listOf(reviewOrig, reviewRefund),
                loadedEdit = loadedReviewEdit,
                calcError = null,
            ).shouldBeNull()

            val preservedDraft = buildAddSheetTransactionDraft(
                editingTx = reviewRefund,
                hasPrefill = false,
                ledgerId = reviewRefund.ledgerId,
                kind = TransactionKind.REFUND,
                amountCents = 2000L,
                categoryId = reviewRefund.categoryId,
                accountId = reviewRefund.accountId,
                toAccountId = null,
                refundOfId = reviewOrig.id,
                merchantInput = reviewRefund.merchant,
                noteInput = "修正备注",
                occurredAtMs = reviewRefund.occurredAtMs,
                timeWasEditedByUser = false,
            )
            preservedDraft.reviewState shouldBe TransactionReviewState.REVIEW
        }

    @Test
    fun `REG-06 cross-ledger prefill refundOfId resolves via txRepo with stale-async guards and preserves prefill edits`() =
        runBugProperty(
            bugId = "REG-06",
            testName = "cross_ledger_prefill_refund_resolution_and_stale_guards",
        ) { config ->
            checkAll(config, Arb.long(5_000L..50_000L), Arb.long(500L..2_000L)) { origCents, existingRefundCents ->
                val ledgerA = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
                val ledgerB = Ledger(id = 2L, uid = "l-2", name = "差旅账本", isDefault = false)
                val origInB = sampleTx(
                    id = 800L,
                    ledgerId = ledgerB.id,
                    amountCents = origCents,
                    merchant = "航旅纵横",
                )
                val existingRefundInB = sampleTx(
                    id = 801L,
                    ledgerId = ledgerB.id,
                    type = TransactionKind.REFUND,
                    amountCents = existingRefundCents,
                    refundOfId = origInB.id,
                )
                val nonExpense = sampleTx(id = 802L, ledgerId = ledgerB.id, type = TransactionKind.INCOME, amountCents = 1000L)
                val repo = FakeMultiLedgerTxRepo(mapOf(origInB.id to origInB, existingRefundInB.id to existingRefundInB, nonExpense.id to nonExpense))
                val activeLedgerAMemory = listOf(sampleTx(id = 10L, ledgerId = ledgerA.id, amountCents = 1500L))

                // 1. Floating overlay "完整编辑" prefill targeting cross-ledger expense 800 while active ledger is A.
                val prefillAmount = (origCents - existingRefundCents).coerceAtMost(1200L)
                val prefill = CaptureAddPrefill(
                    type = TransactionKind.REFUND,
                    amountCents = prefillAmount,
                    ledgerId = ledgerB.id,
                    categoryId = 7L,
                    accountId = 8L,
                    refundOfId = origInB.id,
                    merchant = "航旅纵横（浮窗改名）",
                    note = "改签退差价",
                    occurredAtMs = 1_760_005_000_000L,
                )
                val state = MainUiState(
                    ledgers = listOf(ledgerA, ledgerB),
                    activeLedger = ledgerA,
                    allLedgerTransactions = activeLedgerAMemory,
                )
                val initForm = resolveInitialAddSheetForm(
                    request = AddSheetRequest(key = 42L, prefill = prefill),
                    state = state,
                    editingTx = null,
                    initialRefundOrig = null,
                    restoredDraft = null,
                    zoneId = ZoneId.of("Asia/Shanghai"),
                    nowMs = 1_760_005_000_000L,
                )
                initForm.kind shouldBe TransactionKind.REFUND
                initForm.ledgerId shouldBe ledgerB.id
                initForm.refundOfId shouldBe origInB.id

                // While async load is still in flight, validation reports loading (not missing-original).
                validateAddSheetDraft(
                    cents = prefillAmount,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = 8L,
                    toAccountId = null,
                    refundOrig = null,
                    allTxs = emptyList(),
                    loadedEdit = null,
                    calcError = null,
                    isLoadingRefundOrig = true,
                ) shouldBe LOADING_REFUND_ORIG_ERROR

                // 2. Repo lookup resolves cross-ledger original + accurate otherRefundsCents; rejects non-expense/missing.
                loadRefundOriginalFromRepo(repo, nonExpense.id).shouldBeNull()
                loadRefundOriginalFromRepo(repo, existingRefundInB.id).shouldBeNull()
                loadRefundOriginalFromRepo(repo, 999_999L).shouldBeNull()

                val loaded = loadRefundOriginalFromRepo(repo, origInB.id).shouldNotBeNull()
                loaded.original.id shouldBe origInB.id
                loaded.otherRefundsCents shouldBe existingRefundCents

                // 3. Merging async original for prefill syncs ledgerId without overwriting prefill merchant/amount/category/account.
                val mergedPrefill = mergeAsyncLoadedRefundOriginal(
                    loaded = loaded,
                    isEditRequest = false,
                    hasPrefill = true,
                    currentCategoryId = initForm.categoryId,
                    currentAccountId = initForm.accountId,
                    currentMerchant = initForm.merchant,
                    currentNote = initForm.note,
                    currentRefundAutoFill = initForm.refundAutoFill,
                    currentAmountCents = initForm.amountCents,
                )
                mergedPrefill.ledgerId shouldBe ledgerB.id
                mergedPrefill.categoryId shouldBe 7L
                mergedPrefill.accountId shouldBe 8L
                mergedPrefill.merchant shouldBe "航旅纵横（浮窗改名）"
                mergedPrefill.amountCentsToReset.shouldBeNull()

                // Direct refundOfTxId (no prefill) fills missing fields & remaining amount cleanly.
                val mergedDirect = mergeAsyncLoadedRefundOriginal(
                    loaded = loaded,
                    isEditRequest = false,
                    hasPrefill = false,
                    currentCategoryId = null,
                    currentAccountId = null,
                    currentMerchant = "",
                    currentNote = "",
                    currentRefundAutoFill = RefundAutoFillState(),
                    currentAmountCents = 0L,
                )
                mergedDirect.ledgerId shouldBe ledgerB.id
                mergedDirect.categoryId shouldBe origInB.categoryId
                mergedDirect.accountId shouldBe origInB.accountId
                mergedDirect.merchant shouldBe "航旅纵横"
                mergedDirect.amountCentsToReset shouldBe (origCents - existingRefundCents)

                // 4. Resolved original unblocks saving & aligns remaining refundable with loaded otherRefundsCents.
                val selected = resolveSelectedRefundOriginal(
                    refundOfId = origInB.id,
                    loadedEdit = null,
                    loadedRefundOriginal = loaded,
                    effectiveLedgerTxs = emptyList(),
                )
                selected shouldBe origInB
                resolveRemainingRefundableForEdit(origInB, emptyList(), null, loaded) shouldBe (origCents - existingRefundCents)
                validateAddSheetDraft(
                    cents = prefillAmount,
                    ledgerId = mergedPrefill.ledgerId,
                    kind = TransactionKind.REFUND,
                    accountId = mergedPrefill.accountId,
                    toAccountId = null,
                    refundOrig = selected,
                    allTxs = emptyList(),
                    loadedEdit = null,
                    calcError = null,
                    loadedRefundOriginal = loaded,
                ).shouldBeNull()

                // 5. Stale async guards reject any completion after request change, ledger switch, picker change, or kind switch.
                shouldApplyLoadedRefundOriginal(42L, 42L, origInB.id, origInB.id, 0L, 0L, TransactionKind.REFUND).shouldBeTrue()
                shouldApplyLoadedRefundOriginal(42L, 43L, origInB.id, origInB.id, 0L, 0L, TransactionKind.REFUND).shouldBeFalse()
                shouldApplyLoadedRefundOriginal(42L, 42L, origInB.id, null, 0L, 0L, TransactionKind.REFUND).shouldBeFalse()
                shouldApplyLoadedRefundOriginal(42L, 42L, origInB.id, 999L, 0L, 0L, TransactionKind.REFUND).shouldBeFalse()
                shouldApplyLoadedRefundOriginal(42L, 42L, origInB.id, origInB.id, 0L, 1L, TransactionKind.REFUND).shouldBeFalse()
                shouldApplyLoadedRefundOriginal(42L, 42L, origInB.id, origInB.id, 0L, 0L, TransactionKind.EXPENSE).shouldBeFalse()
            }

            // If prefill type was changed to EXPENSE in overlay, resolveInitialAddSheetForm does not bind refundOfId.
            val nonRefundPrefill = CaptureAddPrefill(
                type = TransactionKind.EXPENSE,
                amountCents = 1500L,
                ledgerId = 2L,
                categoryId = 3L,
                accountId = 4L,
                refundOfId = 800L,
                merchant = "咖啡",
                note = "",
                occurredAtMs = 1_760_005_000_000L,
            )
            val nonRefundForm = resolveInitialAddSheetForm(
                request = AddSheetRequest(key = 43L, prefill = nonRefundPrefill),
                state = MainUiState(),
                editingTx = null,
                initialRefundOrig = sampleTx(id = 800L, ledgerId = 1L),
                restoredDraft = null,
                zoneId = ZoneId.of("Asia/Shanghai"),
                nowMs = 1_760_005_000_000L,
            )
            nonRefundForm.kind shouldBe TransactionKind.EXPENSE
            nonRefundForm.ledgerId shouldBe 2L
            nonRefundForm.refundOfId.shouldBeNull()
        }

    private class MutableFakeTxRepo(initial: List<Transaction>) : TransactionRepositoryPort {
        private val rows = linkedMapOf<Long, Transaction>().apply { initial.forEach { put(it.id, it) } }
        private var nextId = (initial.maxOfOrNull { it.id } ?: 0L) + 1L
        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> = flowOf(emptyList())
        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = flowOf(emptyList())
        override suspend fun getAll(): List<Transaction> = rows.values.toList()
        override suspend fun getById(id: Long): Transaction? = rows[id]
        override suspend fun getByUid(uid: String): Transaction? = rows.values.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> =
            rows.values.filter { it.ledgerId == ledgerId && it.occurredAtMs in startMs until endExclusiveMs }
        override suspend fun getRecent(sinceMs: Long, limit: Int): List<Transaction> = emptyList()
        override suspend fun getByImportBatch(batchId: Long): List<Transaction> = emptyList()
        override suspend fun getLinkedRefunds(originalTxId: Long): List<Transaction> =
            rows.values.filter { it.type == TransactionKind.REFUND && it.refundOfId == originalTxId }
        override suspend fun sumLinkedRefunds(originalTxId: Long): Long = getLinkedRefunds(originalTxId).sumOf { it.amountCents }
        override suspend fun hasAnyForAccount(accountId: Long): Boolean =
            rows.values.any { it.accountId == accountId || it.toAccountId == accountId }
        override suspend fun existsRecurringOccurrence(ruleId: Long, dueEpochDay: Long): Boolean = false
        override suspend fun findByExternalTxId(externalTxId: String): List<Transaction> = emptyList()
        override suspend fun insert(transaction: Transaction): Long {
            val id = if (transaction.id > 0L) transaction.id else nextId++
            rows[id] = transaction.copy(id = id)
            return id
        }
        override suspend fun update(transaction: Transaction) { rows[transaction.id] = transaction }
        override suspend fun updateMerchant(transactionId: Long, newMerchant: String, updatedAtMs: Long) = Unit
        override suspend fun deleteById(id: Long) { rows.remove(id) }
        override suspend fun clearAll() { rows.clear() }
    }

    private fun newCommitUseCase(
        ledgers: List<Ledger>,
        accounts: MutableMap<Long, Account>,
        txRepo: TransactionRepositoryPort,
        categories: List<Category> = emptyList(),
    ): CommitTransactionUseCase = CommitTransactionUseCase(
        txRunner = object : TransactionRunner {
            override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
        },
        ledgerRepo = object : LedgerRepositoryPort {
            override fun observeAll(): Flow<List<Ledger>> = flowOf(ledgers)
            override suspend fun getAll(): List<Ledger> = ledgers
            override suspend fun getById(id: Long): Ledger? = ledgers.firstOrNull { it.id == id }
            override suspend fun getByUid(uid: String): Ledger? = ledgers.firstOrNull { it.uid == uid }
            override suspend fun getDefault(): Ledger? = ledgers.firstOrNull { it.isDefault }
            override suspend fun upsert(ledger: Ledger): Long = ledger.id
            override suspend fun deleteById(id: Long) = Unit
            override suspend fun clearAll() = Unit
        },
        accountRepo = object : AccountRepositoryPort {
            override fun observeAll(includeArchived: Boolean): Flow<List<Account>> = flowOf(accounts.values.toList())
            override suspend fun getAll(includeArchived: Boolean): List<Account> = accounts.values.toList()
            override suspend fun getById(id: Long): Account? = accounts[id]
            override suspend fun getByUid(uid: String): Account? = accounts.values.firstOrNull { it.uid == uid }
            override suspend fun getByNormalizedName(nameNormalized: String): Account? = null
            override suspend fun upsert(account: Account): Long = account.id
            override suspend fun applyBalanceDelta(accountId: Long, deltaCents: Long, updatedAtMs: Long) {
                val cur = accounts[accountId] ?: return
                accounts[accountId] = cur.copy(balanceCents = cur.balanceCents + deltaCents, updatedAtMs = updatedAtMs)
            }
            override suspend fun updateOpeningAndBalance(
                accountId: Long,
                newInitialBalanceCents: Long,
                newBalanceCents: Long,
                updatedAtMs: Long,
            ) = Unit
            override suspend fun rename(accountId: Long, newName: String, newNameNormalized: String, updatedAtMs: Long) = Unit
            override suspend fun deleteById(id: Long) = Unit
            override suspend fun clearAll() = Unit
        },
        txRepo = txRepo,
        identityRepo = object : IdentityRepositoryPort {
            override suspend fun getByTransactionId(transactionId: Long): List<TransactionIdentity> = emptyList()
            override suspend fun getAllGroupedByTransactionId(): Map<Long, List<TransactionIdentity>> = emptyList<TransactionIdentity>().let { emptyMap() }
            override suspend fun findTransactionIdByIdentity(scope: String, value: String): Long? = null
            override suspend fun upsertAll(transactionId: Long, identities: List<TransactionIdentity>) = Unit
            override suspend fun deleteByTransactionId(transactionId: Long) = Unit
            override suspend fun clearAll() = Unit
        },
        categoryRepo = if (categories.isEmpty()) {
            null
        } else {
            object : CategoryRepositoryPort {
                override fun observeAll(includeArchived: Boolean): Flow<List<Category>> = flowOf(categories)
                override suspend fun getAll(includeArchived: Boolean): List<Category> = categories
                override suspend fun getById(id: Long): Category? = categories.firstOrNull { it.id == id }
                override suspend fun getByUid(uid: String): Category? = categories.firstOrNull { it.uid == uid }
                override suspend fun findByDirectionAndName(direction: Direction, name: String): Category? =
                    categories.firstOrNull { it.direction == direction && it.name == name }
                override suspend fun getFallbackCategory(direction: Direction): Category? =
                    categories.firstOrNull { it.direction == direction }
                override suspend fun upsert(category: Category): Long = category.id
                override suspend fun deleteById(id: Long) = Unit
                override suspend fun clearAll() = Unit
            }
        },
    )

    @Test
    fun `REG-16 overlay full-edit REVIEW refund validates and commits as REVIEW while falling back to POSTED on switch and preserving BUG-003 and BUG-023b`() =
        runBugProperty(
            bugId = "REG-16",
            testName = "overlay_full_edit_review_refund_save_fallback_and_guards",
        ) { config ->
            checkAll(
                config,
                Arb.long(2_000L..60_000L),
                Arb.long(100L..1_500L),
                Arb.enum<TransactionKind>(),
            ) { origCents, refundCents, nonRefundOrAnyKind ->
                val ledgerA = Ledger(id = 1L, uid = "l-1", name = "日常", isDefault = true)
                val ledgerB = Ledger(id = 2L, uid = "l-2", name = "差旅", isDefault = false)
                val reviewOrig = sampleTx(
                    id = 900L,
                    ledgerId = ledgerB.id,
                    amountCents = origCents,
                    reviewState = TransactionReviewState.REVIEW,
                    merchant = "待核对商户",
                )
                val otherReviewOrig = sampleTx(
                    id = 901L,
                    ledgerId = ledgerB.id,
                    amountCents = origCents,
                    reviewState = TransactionReviewState.REVIEW,
                    merchant = "另一笔待核对商户",
                )
                val postedOrig = sampleTx(
                    id = 902L,
                    ledgerId = ledgerB.id,
                    amountCents = origCents,
                    reviewState = TransactionReviewState.POSTED,
                    merchant = "已入账商户",
                )
                val account = Account(
                    id = 4L,
                    uid = "acc-4",
                    name = "微信零钱",
                    nameNormalized = normalizeAccountName("微信零钱"),
                    accountType = AccountType.ASSET,
                    balanceCents = 100_000L,
                )
                val accountMap = mutableMapOf(account.id to account)
                val txRepo = MutableFakeTxRepo(listOf(reviewOrig, otherReviewOrig, postedOrig))
                val commitUseCase = newCommitUseCase(listOf(ledgerA, ledgerB), accountMap, txRepo)

                val now = 1_760_010_000_000L
                val candidate = PendingCaptureCandidate(
                    eventKey = "ev-reg16",
                    capture = Capture(Source.OCR, "payment_auto:com.tencent.mm", "退款", now),
                    bill = ParsedBill(refundCents, Direction.EXPENSE, "待核对商户", "餐饮", now, null, true, "refund"),
                    ledgerId = ledgerB.id,
                    type = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = 3L,
                    categoryName = "餐饮",
                    accountId = account.id,
                    accountName = "微信零钱",
                    merchant = "待核对商户",
                    note = "自动关联退款",
                    occurredAtMs = now,
                    timeExplicit = true,
                    reviewState = TransactionReviewState.REVIEW,
                    refundOfId = reviewOrig.id,
                )
                val prefill = buildCaptureAddPrefill(
                    candidate = candidate,
                    overrides = CaptureUserOverrides(type = TransactionKind.REFUND, confirmPosted = false),
                )
                prefill.type shouldBe TransactionKind.REFUND
                prefill.refundOfId shouldBe reviewOrig.id
                prefill.reviewState shouldBe TransactionReviewState.REVIEW

                // 1. Auto-captured REVIEW refund opened via overlay full-edit (including cross-ledger repo load)
                //    validates cleanly and commits via CommitTransactionUseCase as REVIEW with 0 balance delta.
                val loadedCross = loadRefundOriginalFromRepo(txRepo, reviewOrig.id).shouldNotBeNull()
                resolveAddSheetReviewState(null, prefill, TransactionKind.REFUND, loadedCross.original) shouldBe
                    TransactionReviewState.REVIEW
                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = loadedCross.original,
                    allTxs = emptyList(),
                    loadedEdit = null,
                    calcError = null,
                    loadedRefundOriginal = loadedCross,
                    prefill = prefill,
                ).shouldBeNull()
                // Still enforces refundable balance cap & ledger match on REVIEW prefill refunds.
                validateAddSheetDraft(
                    cents = origCents + 1L,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = loadedCross.original,
                    allTxs = emptyList(),
                    loadedEdit = null,
                    calcError = null,
                    loadedRefundOriginal = loadedCross,
                    prefill = prefill,
                ).shouldNotBeNull() shouldContain "还可退余额"

                val reviewDraft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = 3L,
                    accountId = account.id,
                    toAccountId = null,
                    refundOfId = reviewOrig.id,
                    merchantInput = "待核对商户（完整编辑）",
                    noteInput = "保留待核对",
                    occurredAtMs = now,
                    timeWasEditedByUser = false,
                    prefill = prefill,
                    refundOrig = loadedCross.original,
                )
                reviewDraft.reviewState shouldBe TransactionReviewState.REVIEW
                reviewDraft.source shouldBe TransactionSource.OCR
                reviewDraft.refundOfId shouldBe reviewOrig.id

                val savedReview = commitUseCase.add(reviewDraft)
                savedReview.reviewState shouldBe TransactionReviewState.REVIEW
                savedReview.refundOfId shouldBe reviewOrig.id
                savedReview.accountEffectCents shouldBe 0L
                accountMap[account.id]?.balanceCents shouldBe 100_000L

                // 2a. Switching to a POSTED original expense MUST fall back reviewState to POSTED.
                resolveAddSheetReviewState(null, prefill, TransactionKind.REFUND, postedOrig) shouldBe
                    TransactionReviewState.POSTED
                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = postedOrig,
                    allTxs = listOf(postedOrig),
                    loadedEdit = null,
                    calcError = null,
                    prefill = prefill,
                ).shouldBeNull()
                val switchedPostedDraft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = 3L,
                    accountId = account.id,
                    toAccountId = null,
                    refundOfId = postedOrig.id,
                    merchantInput = postedOrig.merchant,
                    noteInput = "改绑已入账原单",
                    occurredAtMs = now,
                    timeWasEditedByUser = false,
                    prefill = prefill,
                    refundOrig = postedOrig,
                )
                switchedPostedDraft.reviewState shouldBe TransactionReviewState.POSTED
                val savedPosted = commitUseCase.add(switchedPostedDraft)
                savedPosted.reviewState shouldBe TransactionReviewState.POSTED
                savedPosted.accountEffectCents shouldBe refundCents
                accountMap[account.id]?.balanceCents shouldBe (100_000L + refundCents)

                // Even when prefill itself was REVIEW (e.g. unreliable OCR) against a POSTED original, full-edit saves POSTED.
                val unreliableOnPostedPrefill = prefill.copy(refundOfId = postedOrig.id)
                resolveAddSheetReviewState(null, unreliableOnPostedPrefill, TransactionKind.REFUND, postedOrig) shouldBe
                    TransactionReviewState.POSTED

                // 2b. Switching to any non-REFUND kind MUST fall back reviewState to POSTED and clear refundOfId.
                if (nonRefundOrAnyKind != TransactionKind.REFUND) {
                    resolveAddSheetReviewState(null, prefill, nonRefundOrAnyKind, reviewOrig) shouldBe
                        TransactionReviewState.POSTED
                    val switchedKindDraft = buildAddSheetTransactionDraft(
                        editingTx = null,
                        ledgerId = ledgerB.id,
                        kind = nonRefundOrAnyKind,
                        amountCents = refundCents,
                        categoryId = if (nonRefundOrAnyKind == TransactionKind.TRANSFER) null else 3L,
                        accountId = account.id,
                        toAccountId = if (nonRefundOrAnyKind == TransactionKind.TRANSFER) 5L else null,
                        refundOfId = reviewOrig.id,
                        merchantInput = "改类型",
                        noteInput = "",
                        occurredAtMs = now,
                        timeWasEditedByUser = false,
                        prefill = prefill,
                        refundOrig = reviewOrig,
                    )
                    switchedKindDraft.reviewState shouldBe TransactionReviewState.POSTED
                    switchedKindDraft.refundOfId.shouldBeNull()
                }

                // 3. Pure manual new refund (prefill == null, editTxId == null) MUST still be blocked on REVIEW original (BUG-003).
                resolveAddSheetReviewState(null, null, TransactionKind.REFUND, reviewOrig) shouldBe
                    TransactionReviewState.POSTED
                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = reviewOrig,
                    allTxs = listOf(reviewOrig),
                    loadedEdit = null,
                    calcError = null,
                    prefill = null,
                ).shouldNotBeNull() shouldContain "待核对"

                // Negative prefill guards: different REVIEW original, POSTED prefill, or non-refund prefill stay blocked.
                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = otherReviewOrig,
                    allTxs = listOf(otherReviewOrig),
                    loadedEdit = null,
                    calcError = null,
                    prefill = prefill,
                ).shouldNotBeNull() shouldContain "待核对"

                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = reviewOrig,
                    allTxs = listOf(reviewOrig),
                    loadedEdit = null,
                    calcError = null,
                    prefill = prefill.copy(reviewState = TransactionReviewState.POSTED),
                ).shouldNotBeNull() shouldContain "待核对"

                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = reviewOrig,
                    allTxs = listOf(reviewOrig),
                    loadedEdit = null,
                    calcError = null,
                    prefill = prefill.copy(refundOfId = null),
                ).shouldNotBeNull() shouldContain "待核对"

                // Mismatched refundOfId vs refundOrig in buildAddSheetTransactionDraft falls back to POSTED.
                val mismatchedDraft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = 3L,
                    accountId = account.id,
                    toAccountId = null,
                    refundOfId = otherReviewOrig.id,
                    merchantInput = "mismatched",
                    noteInput = "",
                    occurredAtMs = now,
                    timeWasEditedByUser = false,
                    prefill = prefill,
                    refundOrig = reviewOrig,
                )
                mismatchedDraft.reviewState shouldBe TransactionReviewState.POSTED

                // 4. Existing edit mode (editTxId != null, BUG-023b) preserves loadedEdit.transaction.reviewState verbatim.
                val loadedReviewEdit = LoadedEditTransaction(
                    transaction = savedReview,
                    refundOriginal = reviewOrig,
                    refundOriginalOtherRefundsCents = 0L,
                )
                resolveAddSheetReviewState(savedReview, null, TransactionKind.REFUND, postedOrig) shouldBe
                    TransactionReviewState.REVIEW
                resolveAddSheetReviewState(savedReview, null, TransactionKind.EXPENSE, null) shouldBe
                    TransactionReviewState.REVIEW
                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = reviewOrig,
                    allTxs = listOf(reviewOrig, savedReview),
                    loadedEdit = loadedReviewEdit,
                    calcError = null,
                ).shouldBeNull()
                val editedReviewDraft = buildAddSheetTransactionDraft(
                    editingTx = savedReview,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = 3L,
                    accountId = account.id,
                    toAccountId = null,
                    refundOfId = postedOrig.id,
                    merchantInput = "编辑模式不降级",
                    noteInput = "",
                    occurredAtMs = now,
                    timeWasEditedByUser = false,
                    refundOrig = postedOrig,
                )
                editedReviewDraft.reviewState shouldBe TransactionReviewState.REVIEW

                // Editing a POSTED refund still rejects linking to a REVIEW original (BUG-003 + BUG-023b).
                val loadedPostedEdit = LoadedEditTransaction(
                    transaction = savedPosted,
                    refundOriginal = postedOrig,
                    refundOriginalOtherRefundsCents = 0L,
                )
                validateAddSheetDraft(
                    cents = refundCents,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    accountId = account.id,
                    toAccountId = null,
                    refundOrig = reviewOrig,
                    allTxs = listOf(reviewOrig, savedPosted),
                    loadedEdit = loadedPostedEdit,
                    calcError = null,
                ).shouldNotBeNull() shouldContain "待核对"
            }
        }

    @Test
    fun `REG-19 refund kind switches sanitize INCOME category, non-REFUND keepOpen clears stale refundOfId, and cross-ledger direct refund populates unedited category and account`() =
        runBugProperty(
            bugId = "REG-19",
            testName = "refund_category_direction_keep_open_reset_and_cross_ledger_direct_merge",
        ) { config ->
            checkAll(
                config,
                Arb.long(3_000L..50_000L),
                Arb.long(100L..2_000L),
                Arb.enum<TransactionKind>(),
            ) { origCents, refundCents, keepOpenKind ->
                val catFood = Category(id = 1L, uid = "c-food", name = "餐饮", direction = Direction.EXPENSE)
                val catTravel = Category(id = 7L, uid = "c-travel", name = "差旅", direction = Direction.EXPENSE)
                val catOldExp = Category(id = 8L, uid = "c-old", name = "旧消费", direction = Direction.EXPENSE, isArchived = true)
                val catSalary = Category(id = 11L, uid = "c-sal", name = "工资", direction = Direction.INCOME)
                val allCats = listOf(catFood, catTravel, catOldExp, catSalary)
                val activeCats = allCats.filterNot { it.isArchived }
                val catsById = allCats.associateBy { it.id }

                val accDefault = Account(id = 1L, uid = "a-1", name = "默认钱包", nameNormalized = normalizeAccountName("默认钱包"), accountType = AccountType.ASSET, balanceCents = 100_000L)
                val accOrig = Account(id = 9L, uid = "a-9", name = "差旅卡", nameNormalized = normalizeAccountName("差旅卡"), accountType = AccountType.ASSET, balanceCents = 100_000L)
                val accManual = Account(id = 4L, uid = "a-4", name = "手工改选卡", nameNormalized = normalizeAccountName("手工改选卡"), accountType = AccountType.ASSET, balanceCents = 100_000L)
                val ledgerA = Ledger(id = 1L, uid = "l-1", name = "日常", isDefault = true)
                val ledgerB = Ledger(id = 2L, uid = "l-2", name = "差旅", isDefault = false)

                val origInB = sampleTx(
                    id = 950L,
                    ledgerId = ledgerB.id,
                    amountCents = origCents,
                    merchant = "国航机票",
                ).copy(categoryId = catTravel.id, accountId = accOrig.id)
                val uncatOrigInB = sampleTx(
                    id = 951L,
                    ledgerId = ledgerB.id,
                    amountCents = origCents,
                    merchant = "未分类消费",
                ).copy(categoryId = null, accountId = accOrig.id)

                // 1a. Same-ledger REFUND -> INCOME -> REFUND and REFUND -> EXPENSE(changed) -> REFUND restore orig.categoryId.
                val afterToIncome = resolveCategoryIdAfterKindSwitch(
                    nextKind = TransactionKind.INCOME,
                    currentCategoryId = catTravel.id,
                    refundOfId = origInB.id,
                    selectedRefundOrig = origInB,
                    categoriesById = catsById,
                    activeCategories = activeCats,
                )
                afterToIncome shouldBe catSalary.id

                val afterIncomeBackToRefundSame = resolveCategoryIdAfterKindSwitch(
                    nextKind = TransactionKind.REFUND,
                    currentCategoryId = catSalary.id,
                    refundOfId = origInB.id,
                    selectedRefundOrig = origInB,
                    categoriesById = catsById,
                    activeCategories = activeCats,
                )
                afterIncomeBackToRefundSame shouldBe catTravel.id

                val afterExpenseChangedBackToRefund = resolveCategoryIdAfterKindSwitch(
                    nextKind = TransactionKind.REFUND,
                    currentCategoryId = catFood.id,
                    refundOfId = origInB.id,
                    selectedRefundOrig = origInB,
                    categoriesById = catsById,
                    activeCategories = activeCats,
                )
                afterExpenseChangedBackToRefund shouldBe catTravel.id

                // Uncategorized original: REFUND -> INCOME -> REFUND clears INCOME category to null (never keeps catSalary).
                resolveCategoryIdAfterKindSwitch(
                    nextKind = TransactionKind.REFUND,
                    currentCategoryId = catSalary.id,
                    refundOfId = uncatOrigInB.id,
                    selectedRefundOrig = uncatOrigInB,
                    categoriesById = catsById,
                    activeCategories = activeCats,
                ).shouldBeNull()

                // 1b. Cross-ledger REFUND -> INCOME -> REFUND (selectedRefundOrig == null during async reload) clears to null
                //     and async merge fills orig.categoryId (even if categoryManuallyEdited == true from INCOME tab!).
                val afterIncomeBackToRefundCross = resolveCategoryIdAfterKindSwitch(
                    nextKind = TransactionKind.REFUND,
                    currentCategoryId = catSalary.id,
                    refundOfId = origInB.id,
                    selectedRefundOrig = null,
                    categoriesById = catsById,
                    activeCategories = activeCats,
                )
                afterIncomeBackToRefundCross.shouldBeNull()

                val loadedCross = LoadedRefundOriginal(original = origInB, otherRefundsCents = 0L)
                val mergedAfterIncomeLeak = mergeAsyncLoadedRefundOriginal(
                    loaded = loadedCross,
                    isEditRequest = false,
                    hasPrefill = true,
                    currentCategoryId = catSalary.id,
                    currentAccountId = accManual.id,
                    currentMerchant = "机票退票",
                    currentNote = "",
                    currentRefundAutoFill = RefundAutoFillState(),
                    currentAmountCents = refundCents,
                    categoryManuallyEdited = true,
                    accountManuallyEdited = true,
                    categoriesById = catsById,
                )
                mergedAfterIncomeLeak.categoryId shouldBe catTravel.id
                mergedAfterIncomeLeak.accountId shouldBe accManual.id

                // 1c. buildAddSheetTransactionDraft + CommitTransactionUseCase defense-in-depth never persist INCOME on REFUND,
                //     while preserving valid EXPENSE (including archived EXPENSE) categories.
                val sanitizedDraft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = catSalary.id,
                    accountId = accOrig.id,
                    toAccountId = null,
                    refundOfId = origInB.id,
                    merchantInput = origInB.merchant,
                    noteInput = "",
                    occurredAtMs = 1_760_020_000_000L,
                    timeWasEditedByUser = false,
                    refundOrig = origInB,
                    categoriesById = catsById,
                )
                sanitizedDraft.categoryId shouldBe catTravel.id

                val archivedDraft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = catOldExp.id,
                    accountId = accOrig.id,
                    toAccountId = null,
                    refundOfId = origInB.id,
                    merchantInput = origInB.merchant,
                    noteInput = "",
                    occurredAtMs = 1_760_020_000_000L,
                    timeWasEditedByUser = false,
                    refundOrig = origInB,
                    categoriesById = catsById,
                )
                archivedDraft.categoryId shouldBe catOldExp.id

                // End-to-end domain fallback even if an INCOME categoryId bypassed UI:
                val accountMap = mutableMapOf(accDefault.id to accDefault, accOrig.id to accOrig, accManual.id to accManual)
                val txRepo = MutableFakeTxRepo(listOf(origInB, uncatOrigInB))
                val commitUseCase = newCommitUseCase(listOf(ledgerA, ledgerB), accountMap, txRepo, allCats)
                val rawBypassDraft = buildAddSheetTransactionDraft(
                    editingTx = null,
                    ledgerId = ledgerB.id,
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = catSalary.id,
                    accountId = accOrig.id,
                    toAccountId = null,
                    refundOfId = origInB.id,
                    merchantInput = origInB.merchant,
                    noteInput = "",
                    occurredAtMs = 1_760_020_000_000L,
                    timeWasEditedByUser = false,
                    refundOrig = origInB,
                    categoriesById = emptyMap(),
                )
                val committed = commitUseCase.add(rawBypassDraft)
                committed.categoryId shouldBe catTravel.id

                // 2. Non-REFUND "再记" (keepOpen = true) clears stale refundOfId and bumps refundSelectionEpoch
                //    so switching back to REFUND never triggers stale auto-fill or applies stale async callbacks.
                val reset = resolveKeepOpenReset(
                    kind = keepOpenKind,
                    currentRefundSelectionEpoch = 3L,
                    currentLedgerTxsReloadSeq = 5L,
                )
                reset.refundOfId.shouldBeNull()
                reset.refundSelectionEpoch shouldBe 4L
                reset.ledgerTxsReloadSeq shouldBe (if (keepOpenKind == TransactionKind.REFUND) 6L else 5L)
                reset.refundAutoFill shouldBe RefundAutoFillState()
                shouldApplyLoadedRefundOriginal(
                    capturedRequestKey = 1L,
                    currentRequestKey = 1L,
                    capturedRefundOfId = origInB.id,
                    currentRefundOfId = reset.refundOfId,
                    capturedSelectionEpoch = 3L,
                    currentSelectionEpoch = reset.refundSelectionEpoch,
                    currentKind = TransactionKind.REFUND,
                ).shouldBeFalse()

                // 3. Cross-ledger direct refundOfTxId (prefill == null, editTxId == null):
                //    resolveInitialAddSheetForm seeds eager default category/account while initialRefundOrig == null,
                //    and async merge populates orig.categoryId & orig.accountId unless manually modified.
                val directState = MainUiState(
                    ledgers = listOf(ledgerA, ledgerB),
                    activeLedger = ledgerA,
                    accounts = listOf(accDefault, accOrig, accManual),
                    allAccounts = listOf(accDefault, accOrig, accManual),
                    categories = activeCats,
                    allCategories = allCats,
                    categoriesById = catsById,
                )
                val directInit = resolveInitialAddSheetForm(
                    request = AddSheetRequest(key = 77L, refundOfTxId = origInB.id),
                    state = directState,
                    editingTx = null,
                    initialRefundOrig = null,
                    restoredDraft = null,
                    zoneId = ZoneId.of("Asia/Shanghai"),
                    nowMs = 1_760_020_000_000L,
                )
                directInit.categoryId shouldBe catFood.id
                directInit.accountId shouldBe accDefault.id

                // 3a. Neither category nor account manually edited -> async merge populates BOTH from origInB.
                val mergedUnedited = mergeAsyncLoadedRefundOriginal(
                    loaded = loadedCross,
                    isEditRequest = false,
                    hasPrefill = false,
                    currentCategoryId = directInit.categoryId,
                    currentAccountId = directInit.accountId,
                    currentMerchant = directInit.merchant,
                    currentNote = directInit.note,
                    currentRefundAutoFill = directInit.refundAutoFill,
                    currentAmountCents = directInit.amountCents,
                    categoryManuallyEdited = false,
                    accountManuallyEdited = false,
                    categoriesById = catsById,
                )
                mergedUnedited.categoryId shouldBe catTravel.id
                mergedUnedited.accountId shouldBe accOrig.id
                mergedUnedited.ledgerId shouldBe ledgerB.id
                mergedUnedited.merchant shouldBe "国航机票"

                // 3b. User manually changed account before async arrival -> account preserved, category still populated.
                val mergedManualAccount = mergeAsyncLoadedRefundOriginal(
                    loaded = loadedCross,
                    isEditRequest = false,
                    hasPrefill = false,
                    currentCategoryId = directInit.categoryId,
                    currentAccountId = accManual.id,
                    currentMerchant = directInit.merchant,
                    currentNote = directInit.note,
                    currentRefundAutoFill = directInit.refundAutoFill,
                    currentAmountCents = directInit.amountCents,
                    categoryManuallyEdited = false,
                    accountManuallyEdited = true,
                    categoriesById = catsById,
                )
                mergedManualAccount.categoryId shouldBe catTravel.id
                mergedManualAccount.accountId shouldBe accManual.id

                // 3c. User manually changed category to another EXPENSE category -> category preserved, account populated.
                val mergedManualExpenseCat = mergeAsyncLoadedRefundOriginal(
                    loaded = loadedCross,
                    isEditRequest = false,
                    hasPrefill = false,
                    currentCategoryId = catFood.id,
                    currentAccountId = directInit.accountId,
                    currentMerchant = directInit.merchant,
                    currentNote = directInit.note,
                    currentRefundAutoFill = directInit.refundAutoFill,
                    currentAmountCents = directInit.amountCents,
                    categoryManuallyEdited = true,
                    accountManuallyEdited = false,
                    categoriesById = catsById,
                )
                mergedManualExpenseCat.categoryId shouldBe catFood.id
                mergedManualExpenseCat.accountId shouldBe accOrig.id

                // 3d. resolveInitialAddSheetForm never preserves a legacy INCOME category on a REFUND draft.
                val corruptedDraft = SavedAddDraft(
                    kind = TransactionKind.REFUND,
                    amountCents = refundCents,
                    categoryId = catSalary.id,
                    accountId = accDefault.id,
                    toAccountId = null,
                    ledgerId = ledgerB.id,
                    refundOfId = origInB.id,
                    merchant = "旧草稿",
                    note = "",
                    occurredAtMs = 1_760_020_000_000L,
                )
                val sanitizedInit = resolveInitialAddSheetForm(
                    request = AddSheetRequest(key = 78L),
                    state = directState,
                    editingTx = null,
                    initialRefundOrig = origInB,
                    restoredDraft = corruptedDraft,
                    zoneId = ZoneId.of("Asia/Shanghai"),
                    nowMs = 1_760_020_000_000L,
                )
                sanitizedInit.categoryId shouldBe catTravel.id
            }
        }
}

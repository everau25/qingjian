/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.TransactionRepositoryPort
import com.evenau25.qingjian.pbt.runBugProperty
import com.evenau25.qingjian.ui.state.MainUiState
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import java.time.ZoneId

/**
 * Property-based tests for `BUG-023a`:
 * - Cold-start or cross-ledger edit requests (`editTxId != null`) start in [EditLoadState.Loading],
 *   never restore stale [AddDraftStore] drafts, never allow create-mode submission before DB load,
 *   and resolve the exact transaction + original ledgerId + cross-ledger refund parent via `txRepo.getById`.
 * - `onDispose` draft persistence saves non-empty new-entry drafts on configuration change, while
 *   NEVER writing back in edit mode, while saving, or after explicit save/dismiss.
 */
class AddTransactionSheetPolicyPropertyTest {

    private class FakeTxRepo(private val rows: Map<Long, Transaction>) : TransactionRepositoryPort {
        override fun observeByLedger(ledgerId: Long, startMs: Long, endExclusiveMs: Long): Flow<List<Transaction>> = flowOf(emptyList())
        override fun observeByAccount(accountId: Long): Flow<List<Transaction>> = flowOf(emptyList())
        override suspend fun getAll(): List<Transaction> = rows.values.toList()
        override suspend fun getById(id: Long): Transaction? = rows[id]
        override suspend fun getByUid(uid: String): Transaction? = rows.values.firstOrNull { it.uid == uid }
        override suspend fun getByLedgerAndPeriod(ledgerId: Long, startMs: Long, endExclusiveMs: Long): List<Transaction> = emptyList()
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
        ledgerId: Long,
        type: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long = 5000L,
        refundOfId: Long? = null,
    ): Transaction = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = 1L,
        accountId = 2L,
        toAccountId = null,
        accountEffectCents = if (type == TransactionKind.EXPENSE) -amountCents else amountCents,
        toAccountEffectCents = 0L,
        refundOfId = refundOfId,
        merchant = "跨账本商户-$id",
        note = "原始备注-$id",
        occurredAtMs = 1_760_000_000_000L,
        timeExplicit = true,
        source = TransactionSource.OCR,
        origin = "payment_auto:com.tencent.mm",
        externalTxId = "ext-$id",
        externalRefundId = null,
        reviewState = TransactionReviewState.REVIEW,
        duplicateOfId = null,
        recurringRuleId = null,
        recurringDueDay = null,
        importBatchId = null,
        createdAtMs = 1_760_000_000_000L,
        updatedAtMs = 1_760_000_000_000L,
    )

    @Test
    fun `BUG-023a cold-start and cross-ledger edit loads via txRepo without falling back to new entry or draft`() = runBugProperty(
        bugId = "BUG-023a",
        testName = "cross_ledger_and_cold_start_edit_load_guards",
    ) { config ->
        checkAll(config, Arb.long(1L..1000L), Arb.long(2L..20L), Arb.long(100L..50_000L)) { txId, otherLedgerId, cents ->
            val crossLedgerExpense = sampleTx(id = txId, ledgerId = otherLedgerId, amountCents = cents)
            val crossLedgerRefund = sampleTx(
                id = txId + 10_000L,
                ledgerId = otherLedgerId,
                type = TransactionKind.REFUND,
                amountCents = cents / 2L,
                refundOfId = txId,
            )
            val repo = FakeTxRepo(mapOf(crossLedgerExpense.id to crossLedgerExpense, crossLedgerRefund.id to crossLedgerRefund))
            val activeLedgerAMemory = listOf(sampleTx(id = 999_999L, ledgerId = 1L))
            val editRequest = AddSheetRequest(key = 1L, editTxId = crossLedgerExpense.id)

            // 1. Edit request NEVER restores saved new-entry draft even when not in active ledger memory.
            shouldRestoreSavedDraft(editRequest).shouldBeFalse()

            // 2. Before DB load completes (cold start empty list or cross-ledger miss), state is Loading and submit is blocked.
            val coldState = initialEditLoadState(crossLedgerExpense.id, emptyList())
            coldState.shouldBeInstanceOf<EditLoadState.Loading>()
            canSubmitAddSheet(editRequest, coldState, isSaving = false).shouldBeFalse()

            val crossState = initialEditLoadState(crossLedgerExpense.id, activeLedgerAMemory)
            crossState.shouldBeInstanceOf<EditLoadState.Loading>()
            canSubmitAddSheet(editRequest, crossState, isSaving = false).shouldBeFalse()

            // 3. Stale loaded result for a different txId cannot enable submission for editRequest.
            val wrongLoaded = EditLoadState.Loaded(LoadedEditTransaction(sampleTx(id = txId + 1L, ledgerId = 1L)))
            canSubmitAddSheet(editRequest, wrongLoaded, isSaving = false).shouldBeFalse()

            // 4. Repository lookup finds the exact cross-ledger transaction and preserves its original ledgerId.
            val loaded = loadEditTransactionFromRepo(repo, crossLedgerExpense.id).shouldNotBeNull()
            loaded.transaction.id shouldBe crossLedgerExpense.id
            loaded.transaction.ledgerId shouldBe otherLedgerId
            canSubmitAddSheet(editRequest, EditLoadState.Loaded(loaded), isSaving = false).shouldBeTrue()

            // 5. Cross-ledger refund lookup also loads parent expense & other-refund sum accurately.
            val loadedRefund = loadEditTransactionFromRepo(repo, crossLedgerRefund.id).shouldNotBeNull()
            loadedRefund.refundOriginal?.id shouldBe crossLedgerExpense.id
            loadedRefund.refundOriginalOtherRefundsCents shouldBe 0L
            resolveRemainingRefundableForEdit(crossLedgerExpense, activeLedgerAMemory, loadedRefund) shouldBe cents

            // 6. Missing transaction returns null -> NotFound blocks submission cleanly.
            loadEditTransactionFromRepo(repo, 777_777L).shouldBeNull()
            canSubmitAddSheet(editRequest, EditLoadState.NotFound(crossLedgerExpense.id), isSaving = false).shouldBeFalse()
        }
    }

    @Test
    fun `BUG-023a onDispose persists draft only for unsettled non-empty new entries and never writes back after save or clear`() = runBugProperty(
        bugId = "BUG-023a",
        testName = "on_dispose_draft_persistence_no_writeback",
    ) { config ->
        checkAll(config, Arb.boolean(), Arb.boolean(), Arb.boolean(), Arb.boolean()) {
            isEditRequest, isSaving, explicitlySettled, hasContent ->
            val draft = SavedAddDraft(
                kind = TransactionKind.EXPENSE,
                amountCents = if (hasContent) 1280L else 0L,
                categoryId = 1L,
                accountId = 1L,
                toAccountId = null,
                ledgerId = 1L,
                refundOfId = null,
                merchant = if (hasContent) "咖啡店" else "",
                note = "",
                occurredAtMs = 1_760_000_000_000L,
            )
            val expected = !isEditRequest && !isSaving && !explicitlySettled && hasContent
            shouldPersistDraftOnDispose(isEditRequest, isSaving, explicitlySettled, draft) shouldBe expected
        }
    }

    @Test
    fun `BUG-023b edit draft preserves all metadata including REVIEW state and edits merchant independently from note`() = runBugProperty(
        bugId = "BUG-023b",
        testName = "edit_draft_metadata_preservation_and_merchant_edit",
    ) { config ->
        checkAll(
            config,
            Arb.enum<TransactionSource>(),
            Arb.enum<TransactionReviewState>(),
            Arb.boolean(),
            Arb.boolean(),
            Arb.long(1L..999L),
        ) { origSource, origReview, origTimeExplicit, timeEdited, batchId ->
            val original = Transaction(
                id = 55L,
                uid = "uid-original-55",
                ledgerId = 3L,
                type = TransactionKind.EXPENSE,
                amountCents = 4200L,
                categoryId = 7L,
                accountId = 2L,
                toAccountId = null,
                accountEffectCents = if (origReview == TransactionReviewState.REVIEW) 0L else -4200L,
                toAccountEffectCents = 0L,
                refundOfId = null,
                merchant = "识别错的商户",
                note = "旧备注",
                occurredAtMs = 1_760_000_000_000L,
                timeExplicit = origTimeExplicit,
                source = origSource,
                origin = "payment_auto:com.eg.android.AlipayGphone",
                externalTxId = "202612250000123456",
                externalRefundId = "ref-999",
                reviewState = origReview,
                duplicateOfId = 12L,
                recurringRuleId = 8L,
                recurringDueDay = 20_400L,
                importBatchId = batchId,
                createdAtMs = 1_760_000_000_000L,
                updatedAtMs = 1_760_000_000_000L,
            )

            val edited = buildAddSheetTransactionDraft(
                editingTx = original,
                hasPrefill = false,
                ledgerId = original.ledgerId,
                kind = TransactionKind.EXPENSE,
                amountCents = 4250L,
                categoryId = 9L,
                accountId = 2L,
                toAccountId = null,
                refundOfId = null,
                merchantInput = "  瑞幸咖啡（修正）  ",
                noteInput = "  生椰拿铁  ",
                occurredAtMs = if (timeEdited) 1_760_003_600_000L else original.occurredAtMs,
                timeWasEditedByUser = timeEdited,
            )

            // All provenance/dedup/batch/recurring/review metadata MUST be preserved verbatim.
            edited.uid shouldBe original.uid
            edited.ledgerId shouldBe original.ledgerId
            edited.source shouldBe origSource
            edited.origin shouldBe original.origin
            edited.externalTxId shouldBe original.externalTxId
            edited.externalRefundId shouldBe original.externalRefundId
            edited.reviewState shouldBe origReview
            edited.duplicateOfId shouldBe original.duplicateOfId
            edited.recurringRuleId shouldBe original.recurringRuleId
            edited.recurringDueDay shouldBe original.recurringDueDay
            edited.importBatchId shouldBe batchId
            edited.timeExplicit shouldBe (if (timeEdited) true else origTimeExplicit)

            // Merchant and note are editable independently.
            edited.merchant shouldBe "瑞幸咖啡（修正）"
            edited.note shouldBe "生椰拿铁"

            // Clearing merchant explicitly on edit does not copy note back into merchant.
            val clearedMerchant = buildAddSheetTransactionDraft(
                editingTx = original,
                hasPrefill = false,
                ledgerId = original.ledgerId,
                kind = TransactionKind.EXPENSE,
                amountCents = 4200L,
                categoryId = 7L,
                accountId = 2L,
                toAccountId = null,
                refundOfId = null,
                merchantInput = "   ",
                noteInput = "仅保留备注",
                occurredAtMs = original.occurredAtMs,
                timeWasEditedByUser = false,
            )
            clearedMerchant.merchant shouldBe ""
            clearedMerchant.note shouldBe "仅保留备注"

            // New entry with empty merchant still falls back cleanly to note for quick-entry convenience.
            val freshWithNoteOnly = buildAddSheetTransactionDraft(
                editingTx = null,
                hasPrefill = false,
                ledgerId = 1L,
                kind = TransactionKind.EXPENSE,
                amountCents = 1500L,
                categoryId = 1L,
                accountId = 1L,
                toAccountId = null,
                refundOfId = null,
                merchantInput = "",
                noteInput = "楼下包子铺",
                occurredAtMs = 1_760_000_000_000L,
                timeWasEditedByUser = false,
                newUidProvider = { "fresh-uid" },
            )
            freshWithNoteOnly.uid shouldBe "fresh-uid"
            freshWithNoteOnly.source shouldBe TransactionSource.MANUAL
            freshWithNoteOnly.reviewState shouldBe TransactionReviewState.POSTED
            freshWithNoteOnly.timeExplicit.shouldBeTrue()
            freshWithNoteOnly.merchant shouldBe "楼下包子铺"
            freshWithNoteOnly.note shouldBe "楼下包子铺"
        }
    }

    private fun sampleAccount(id: Long, name: String, isArchived: Boolean): Account = Account(
        id = id,
        uid = "acc-$id",
        name = name,
        nameNormalized = normalizeAccountName(name),
        accountType = AccountType.ASSET,
        isArchived = isArchived,
        sortOrder = id.toInt(),
    )

    @Test
    fun `BUG-029 archived account display resolves from all accounts with archived tag for primary and transfer`() = runBugProperty(
        bugId = "BUG-029",
        testName = "add_sheet_archived_account_label_primary_and_transfer",
    ) { config ->
        val names = listOf("招商储蓄卡", "工商银行", "微信零钱", "旧支付宝", "花呗旧卡")
        checkAll(
            config,
            Arb.element(names),
            Arb.element(names),
            Arb.boolean(),
            Arb.boolean(),
        ) { fromName, toName, fromArchived, toArchived ->
            val fromAcc = sampleAccount(id = 10L, name = fromName, isArchived = fromArchived)
            val toAcc = sampleAccount(id = 20L, name = toName, isArchived = toArchived)
            val activeOther = sampleAccount(id = 30L, name = "现金钱包", isArchived = false)
            val unrelatedArchived = sampleAccount(id = 40L, name = "已停用旧卡", isArchived = true)
            val allAccounts = listOf(fromAcc, toAcc, activeOther, unrelatedArchived)
            val accountsById = allAccounts.associateBy { it.id }

            // Primary account resolution works even when archived (not in active-only state.accounts).
            val resolvedPrimary = resolveAccountById(fromAcc.id, accountsById, allAccounts).shouldNotBeNull()
            resolvedPrimary.id shouldBe fromAcc.id
            formatAddSheetAccountLabel(resolvedPrimary, fallback = "选择账户") shouldBe
                if (fromArchived) "${fromName}（已归档）" else fromName

            // Transfer destination resolution works even when archived.
            val resolvedTo = resolveAccountById(toAcc.id, accountsById, allAccounts).shouldNotBeNull()
            resolvedTo.id shouldBe toAcc.id
            formatAddSheetAccountLabel(resolvedTo, fallback = "请选择") shouldBe
                if (toArchived) "${toName}（已归档）" else toName

            // Missing / null account falls back cleanly.
            resolveAccountById(null, accountsById, allAccounts).shouldBeNull()
            resolveAccountById(999L, accountsById, allAccounts).shouldBeNull()
            formatAddSheetAccountLabel(null, fallback = "选择账户") shouldBe "选择账户"
            formatAddSheetAccountLabel(null, fallback = "请选择") shouldBe "请选择"

            // Fallback lookup via allAccounts works even when accountsById map is empty.
            resolveAccountById(fromAcc.id, emptyMap(), allAccounts)?.id shouldBe fromAcc.id

            // Picker exposes all active accounts plus ONLY the currently bound archived account.
            val pickerForPrimary = selectableAddSheetAccounts(allAccounts, fromAcc.id)
            pickerForPrimary shouldContain activeOther
            pickerForPrimary shouldContain fromAcc
            pickerForPrimary shouldNotContain unrelatedArchived
            if (toArchived) {
                pickerForPrimary shouldNotContain toAcc
            } else {
                pickerForPrimary shouldContain toAcc
            }
        }
    }

    @Test
    fun `BUG-029 refund A to B switch refreshes auto-filled merchant and note while preserving manual edits`() = runBugProperty(
        bugId = "BUG-029",
        testName = "refund_original_switch_refreshes_autofill_and_preserves_manual_edits",
    ) { config ->
        val merchantPool = listOf("星巴克", "瑞幸咖啡", "麦当劳", "盒马鲜生", "肯德基")
        checkAll(
            config,
            Arb.element(merchantPool),
            Arb.element(merchantPool),
            Arb.element(merchantPool),
        ) { merchantA, merchantB, merchantC ->
            val origA = sampleTx(id = 101L, ledgerId = 1L, amountCents = 3500L).copy(merchant = merchantA)
            val origB = sampleTx(id = 102L, ledgerId = 1L, amountCents = 2800L).copy(merchant = merchantB)
            val origBlank = sampleTx(id = 103L, ledgerId = 1L, amountCents = 1900L).copy(merchant = "   ")
            val origC = sampleTx(id = 104L, ledgerId = 1L, amountCents = 4200L).copy(merchant = merchantC)

            // 1. Fresh pick A -> switch to B -> switch to blank-merchant original -> switch to C.
            val pickA = applyRefundOriginalSelection(origA, "", "", RefundAutoFillState())
            pickA.merchant shouldBe merchantA
            pickA.note shouldBe "$merchantA 退款"
            pickA.autoFillState shouldBe RefundAutoFillState(merchant = merchantA, note = "$merchantA 退款")

            val pickB = applyRefundOriginalSelection(origB, pickA.merchant, pickA.note, pickA.autoFillState)
            pickB.merchant shouldBe merchantB
            pickB.note shouldBe "$merchantB 退款"
            pickB.autoFillState shouldBe RefundAutoFillState(merchant = merchantB, note = "$merchantB 退款")

            val pickBlank = applyRefundOriginalSelection(origBlank, pickB.merchant, pickB.note, pickB.autoFillState)
            pickBlank.merchant shouldBe ""
            pickBlank.note shouldBe ""
            pickBlank.autoFillState shouldBe RefundAutoFillState(merchant = null, note = null)

            val pickC = applyRefundOriginalSelection(origC, pickBlank.merchant, pickBlank.note, pickBlank.autoFillState)
            pickC.merchant shouldBe merchantC
            pickC.note shouldBe "$merchantC 退款"

            // 2. Manual edit to note only -> switching A -> B refreshes merchant and preserves manual note.
            val manualNote = "商家漏发餐品退差价"
            val afterManualNote = applyRefundOriginalSelection(origB, pickA.merchant, manualNote, pickA.autoFillState)
            afterManualNote.merchant shouldBe merchantB
            afterManualNote.note shouldBe manualNote
            afterManualNote.autoFillState.merchant shouldBe merchantB
            afterManualNote.autoFillState.note.shouldBeNull()

            // 3. Manual edit to merchant only -> switching A -> B preserves manual merchant and refreshes note.
            val manualMerchant = "自定义商户名"
            val afterManualMerchant = applyRefundOriginalSelection(origB, manualMerchant, pickA.note, pickA.autoFillState)
            afterManualMerchant.merchant shouldBe manualMerchant
            afterManualMerchant.note shouldBe "$merchantB 退款"
            afterManualMerchant.autoFillState.merchant.shouldBeNull()
            afterManualMerchant.autoFillState.note shouldBe "$merchantB 退款"

            // 4. Manual edit to BOTH -> switching preserves both verbatim.
            val afterBothManual = applyRefundOriginalSelection(origC, manualMerchant, manualNote, pickA.autoFillState)
            afterBothManual.merchant shouldBe manualMerchant
            afterBothManual.note shouldBe manualNote

            // 5. Direct refund entry (request.refundOfTxId = A.id) seeds auto-fill so immediate A -> B switch works.
            val initForm = resolveInitialAddSheetForm(
                request = AddSheetRequest(key = 1L, refundOfTxId = origA.id),
                state = MainUiState(allLedgerTransactions = listOf(origA, origB)),
                editingTx = null,
                initialRefundOrig = origA,
                restoredDraft = null,
                zoneId = ZoneId.of("Asia/Shanghai"),
                nowMs = 1_760_000_000_000L,
            )
            initForm.merchant shouldBe merchantA
            initForm.note shouldBe ""
            initForm.refundAutoFill shouldBe RefundAutoFillState(merchant = merchantA, note = null)

            val switchFromDirect = applyRefundOriginalSelection(origB, initForm.merchant, initForm.note, initForm.refundAutoFill)
            switchFromDirect.merchant shouldBe merchantB
            switchFromDirect.note shouldBe "$merchantB 退款"
        }
    }
}

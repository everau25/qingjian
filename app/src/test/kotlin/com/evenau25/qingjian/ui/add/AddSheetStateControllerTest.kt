/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.TransactionIdentity
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.CalcKey
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.PRIVACY_MASK_TEXT
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure-JVM tests for [AddSheetStateController] (zero Compose runtime, zero Robolectric).
 * Covers initial resolution, async edit loading, calculator + submit pipeline, save outcomes
 * (`keepOpen` vs dismiss vs masked errors), draft persistence / no double-save, and refund/transfer/dialog flows.
 */
class AddSheetStateControllerTest {

    private class FakeDraftStorage(initial: SavedAddDraft? = null) : AddSheetDraftStorage {
        private val delegate = InMemoryAddSheetDraftStorage(initial)
        var saveCalls: Int = 0
            private set
        var clearCalls: Int = 0
            private set

        override fun peekVersioned(): VersionedAddDraft? = delegate.peekVersioned()

        override fun save(draft: SavedAddDraft?): Long? {
            saveCalls += 1
            return delegate.save(draft)
        }

        override fun saveIfAbsent(draft: SavedAddDraft): Long? {
            val ver = delegate.saveIfAbsent(draft)
            if (ver != null) saveCalls += 1
            return ver
        }

        override fun clearIfVersion(expectedVersion: Long): Boolean {
            val cleared = delegate.clearIfVersion(expectedVersion)
            if (cleared) clearCalls += 1
            return cleared
        }

        override fun clear() {
            clearCalls += 1
            delegate.clear()
        }
    }

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val nowMs: Long = 1_760_000_000_000L

    private val ledgerA = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
    private val ledgerB = Ledger(id = 2L, uid = "l-2", name = "差旅账本", isDefault = false)
    private val catFood = Category(id = 1L, uid = "c-food", name = "餐饮", direction = Direction.EXPENSE)
    private val catTravel = Category(id = 7L, uid = "c-travel", name = "差旅", direction = Direction.EXPENSE)
    private val catSalary = Category(id = 11L, uid = "c-sal", name = "工资", direction = Direction.INCOME)
    private val allCats = listOf(catFood, catTravel, catSalary)
    private val catsById = allCats.associateBy { it.id }

    private val accCash = Account(
        id = 1L, uid = "a-1", name = "微信零钱", nameNormalized = normalizeAccountName("微信零钱"),
        accountType = AccountType.ASSET, balanceCents = 100_000L, sortOrder = 1,
    )
    private val accCard = Account(
        id = 2L, uid = "a-2", name = "招商银行", nameNormalized = normalizeAccountName("招商银行"),
        accountType = AccountType.ASSET, balanceCents = 200_000L, sortOrder = 2,
    )
    private val accTravel = Account(
        id = 9L, uid = "a-9", name = "差旅卡", nameNormalized = normalizeAccountName("差旅卡"),
        accountType = AccountType.ASSET, balanceCents = 50_000L, sortOrder = 3,
    )
    private val allAccounts = listOf(accCash, accCard, accTravel)

    private fun sampleState(txs: List<Transaction> = emptyList()): MainUiState = MainUiState(
        ledgers = listOf(ledgerA, ledgerB),
        activeLedger = ledgerA,
        accounts = allAccounts,
        allAccounts = allAccounts,
        categories = allCats,
        allCategories = allCats,
        allLedgerTransactions = txs,
        accountsById = allAccounts.associateBy { it.id },
        categoriesById = catsById,
    )

    private fun sampleTx(
        id: Long,
        ledgerId: Long = ledgerA.id,
        type: TransactionKind = TransactionKind.EXPENSE,
        amountCents: Long = 5_000L,
        categoryId: Long? = catFood.id,
        accountId: Long? = accCash.id,
        toAccountId: Long? = null,
        refundOfId: Long? = null,
        merchant: String = "星巴克",
        note: String = "拿铁",
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
        timeExplicit: Boolean = true,
    ): Transaction = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = categoryId,
        accountId = accountId,
        toAccountId = toAccountId,
        accountEffectCents = if (type == TransactionKind.EXPENSE) -amountCents else amountCents,
        toAccountEffectCents = 0L,
        refundOfId = refundOfId,
        merchant = merchant,
        note = note,
        occurredAtMs = nowMs - 10_000L,
        timeExplicit = timeExplicit,
        source = TransactionSource.MANUAL,
        origin = "",
        externalTxId = null,
        externalRefundId = null,
        reviewState = reviewState,
        duplicateOfId = null,
        recurringRuleId = null,
        recurringDueDay = null,
        importBatchId = null,
        createdAtMs = nowMs - 10_000L,
        updatedAtMs = nowMs - 10_000L,
    )

    @Test
    fun `initial state handles create, draft restore, prefill, in-memory edit, and cold-start edit load races`() {
        // 1. Fresh create without draft.
        val emptyDraftStore = FakeDraftStorage()
        val fresh = AddSheetStateController.create(
            request = AddSheetRequest(key = 1L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = emptyDraftStore,
        )
        fresh.isEditRequest.shouldBeFalse()
        fresh.state.editLoadState shouldBe EditLoadState.NotEditing
        fresh.state.kind shouldBe TransactionKind.EXPENSE
        fresh.state.calcState.valueCents shouldBe 0L
        fresh.state.categoryId shouldBe catFood.id
        fresh.state.accountId shouldBe accCash.id
        fresh.state.toAccountId shouldBe accCard.id
        fresh.state.ledgerId shouldBe ledgerA.id
        fresh.state.draftBannerVisible.shouldBeFalse()
        fresh.state.categoryEdited.shouldBeFalse()
        fresh.state.accountEdited.shouldBeFalse()

        // 2. Restored draft populates form and marks edited/banner flags.
        val savedDraft = SavedAddDraft(
            kind = TransactionKind.INCOME,
            amountCents = 8_800L,
            categoryId = catSalary.id,
            accountId = accCard.id,
            toAccountId = null,
            ledgerId = ledgerB.id,
            refundOfId = null,
            merchant = "稿费",
            note = "四月结算",
            occurredAtMs = nowMs - 60_000L,
        )
        val restored = AddSheetStateController.create(
            request = AddSheetRequest(key = 2L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(savedDraft),
        )
        restored.state.kind shouldBe TransactionKind.INCOME
        restored.state.calcState.valueCents shouldBe 8_800L
        restored.state.merchant shouldBe "稿费"
        restored.state.draftBannerVisible.shouldBeTrue()
        restored.state.categoryEdited.shouldBeTrue()
        restored.state.accountEdited.shouldBeTrue()

        // 3. Prefill request NEVER restores draft.
        val prefill = CaptureAddPrefill(
            type = TransactionKind.EXPENSE,
            amountCents = 2_350L,
            ledgerId = ledgerB.id,
            categoryId = catTravel.id,
            accountId = accTravel.id,
            refundOfId = null,
            merchant = "滴滴出行",
            note = "",
            occurredAtMs = nowMs,
        )
        val fromPrefill = AddSheetStateController.create(
            request = AddSheetRequest(key = 3L, prefill = prefill),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(savedDraft),
        )
        fromPrefill.state.calcState.valueCents shouldBe 2_350L
        fromPrefill.state.merchant shouldBe "滴滴出行"
        fromPrefill.state.draftBannerVisible.shouldBeFalse()

        // 4. In-memory edit starts Loaded and does not require async load.
        val inMemTx = sampleTx(id = 42L, amountCents = 3_600L, merchant = "盒马")
        val inMemEdit = AddSheetStateController.create(
            request = AddSheetRequest(key = 4L, editTxId = inMemTx.id),
            mainState = sampleState(listOf(inMemTx)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(savedDraft),
        )
        inMemEdit.isEditRequest.shouldBeTrue()
        inMemEdit.needsEditLoad(inMemTx.id).shouldBeFalse()
        inMemEdit.state.calcState.valueCents shouldBe 3_600L
        inMemEdit.state.draftBannerVisible.shouldBeFalse()

        // 5. Cold-start / cross-ledger edit starts Loading, ignores stale targetId, applies Loaded, handles NotFound.
        val coldEdit = AddSheetStateController.create(
            request = AddSheetRequest(key = 5L, editTxId = 500L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(savedDraft),
        )
        coldEdit.needsEditLoad(500L).shouldBeTrue()
        coldEdit.state.editLoadState shouldBe EditLoadState.Loading(500L)
        coldEdit.prepareSubmit() shouldBe AddSheetSubmitDecision.Ignored

        // Stale targetId is ignored completely.
        val wrongTx = sampleTx(id = 501L, ledgerId = ledgerB.id, amountCents = 9_999L)
        coldEdit.onEditLoaded(501L, LoadedEditTransaction(wrongTx))
        coldEdit.state.editLoadState shouldBe EditLoadState.Loading(500L)

        // Matching loaded transaction resets calculator & metadata flags cleanly.
        val crossOrig = sampleTx(id = 499L, ledgerId = ledgerB.id, amountCents = 9_000L, merchant = "国航")
        val crossRefund = sampleTx(
            id = 500L, ledgerId = ledgerB.id, type = TransactionKind.REFUND, amountCents = 4_500L,
            categoryId = catTravel.id, accountId = accTravel.id, refundOfId = crossOrig.id,
            merchant = "国航", note = "国航 退款", timeExplicit = false,
        )
        coldEdit.onEditLoaded(500L, LoadedEditTransaction(crossRefund, crossOrig, 0L))
        coldEdit.needsEditLoad(500L).shouldBeFalse()
        coldEdit.state.editLoadState.shouldBeInstanceOf<EditLoadState.Loaded>()
        coldEdit.state.kind shouldBe TransactionKind.REFUND
        coldEdit.state.calcState.valueCents shouldBe 4_500L
        coldEdit.state.ledgerId shouldBe ledgerB.id
        coldEdit.state.refundAutoFill shouldBe RefundAutoFillState(merchant = "国航", note = "国航 退款")
        coldEdit.state.timeEdited.shouldBeFalse()
        coldEdit.state.categoryEdited.shouldBeFalse()
        coldEdit.state.accountEdited.shouldBeFalse()
        coldEdit.state.validationError.shouldBeNull()

        // Missing edit resolves to NotFound and blocks submit.
        val missingEdit = AddSheetStateController.create(
            request = AddSheetRequest(key = 6L, editTxId = 777L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = emptyDraftStore,
        )
        missingEdit.markEditLoading(777L)
        missingEdit.onEditLoaded(777L, null)
        missingEdit.state.editLoadState shouldBe EditLoadState.NotFound(777L)
        missingEdit.prepareSubmit() shouldBe AddSheetSubmitDecision.Ignored
    }

    @Test
    fun `calculator sync and prepareSubmit handle pending operator, validation errors, and double-submit guard`() {
        val observed = mutableListOf<AddSheetFormState>()
        val ctrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 10L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
            onStateChanged = { observed += it },
        )

        // Zero amount fails validation.
        val zeroFail = ctrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        zeroFail.message shouldContain "大于 0"
        ctrl.state.validationError shouldBe zeroFail.message

        // Typing expression 10 + 5 clears previous validation error and keeps pending operator.
        listOf(CalcKey.D1, CalcKey.D0, CalcKey.ADD, CalcKey.D5).forEach(ctrl::onCalcKey)
        ctrl.state.validationError.shouldBeNull()
        ctrl.state.calcState.hasPendingOperator.shouldBeTrue()
        ctrl.state.calcState.valueCents shouldBe 1_500L

        // Submitting while pending operator is active evaluates expression without starting save.
        ctrl.prepareSubmit(categoriesById = catsById) shouldBe AddSheetSubmitDecision.EvaluatedPendingOperator
        ctrl.state.calcState.hasPendingOperator.shouldBeFalse()
        ctrl.state.calcState.valueCents shouldBe 1_500L
        ctrl.state.saving.shouldBeFalse()

        // Next submit builds TransactionDraft, sets saving=true, and blocks re-entrant double-submit.
        ctrl.onMerchantChange("  瑞幸咖啡  ")
        ctrl.onNoteChange("  生椰拿铁  ")
        val ready = ctrl.prepareSubmit(categoriesById = catsById, newUidProvider = { "uid-fixed-1" })
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        ready.editTxId.shouldBeNull()
        ready.draft.uid shouldBe "uid-fixed-1"
        ready.draft.amountCents shouldBe 1_500L
        ready.draft.merchant shouldBe "瑞幸咖啡"
        ready.draft.note shouldBe "生椰拿铁"
        ctrl.state.saving.shouldBeTrue()
        ctrl.state.validationError.shouldBeNull()
        ctrl.prepareSubmit(categoriesById = catsById) shouldBe AddSheetSubmitDecision.Ignored
        observed.last() shouldBe ctrl.state
    }

    @Test
    fun `onSaveResult handles dismiss, keepOpen reset, and privacy-masked failures`() {
        val draftStore = FakeDraftStorage(
            SavedAddDraft(TransactionKind.EXPENSE, 900L, catFood.id, accCash.id, null, ledgerA.id, null, "旧草稿", "", nowMs),
        )
        val savedTx = sampleTx(id = 88L, amountCents = 2_000L)

        // 1. keepOpen = false: clears draft, marks skipDraftSaveOnDispose=true, returns true, and onDispose does not write back.
        val ctrlDismiss = AddSheetStateController.create(
            request = AddSheetRequest(key = 20L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = draftStore,
        )
        ctrlDismiss.prepareSubmit(categoriesById = catsById).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        val shouldDismiss = ctrlDismiss.onSaveResult(Result.success(savedTx), keepOpen = false, privacyMask = false)
        shouldDismiss.shouldBeTrue()
        ctrlDismiss.state.saving.shouldBeFalse()
        ctrlDismiss.state.skipDraftSaveOnDispose.shouldBeTrue()
        draftStore.clearCalls shouldBe 1
        draftStore.peek().shouldBeNull()

        val savesBeforeDispose = draftStore.saveCalls
        ctrlDismiss.onDispose()
        draftStore.saveCalls shouldBe savesBeforeDispose
        draftStore.peek().shouldBeNull()

        // 2. Failure masks monetary amounts when privacyMask = true, leaves saving=false, returns false.
        val ctrlFail = AddSheetStateController.create(
            request = AddSheetRequest(key = 21L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        listOf(CalcKey.D5, CalcKey.D0).forEach(ctrlFail::onCalcKey)
        ctrlFail.prepareSubmit(categoriesById = catsById).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        ctrlFail.onSaveResult(
            Result.failure(IllegalStateException("余额不足，当前可用 ¥12.34")),
            keepOpen = false,
            privacyMask = true,
        ).shouldBeFalse()
        ctrlFail.state.saving.shouldBeFalse()
        ctrlFail.state.validationError.shouldNotBeNull().shouldContain(PRIVACY_MASK_TEXT)
        ctrlFail.state.validationError.shouldNotBeNull().shouldNotContain("12.34")

        // 3. keepOpen = true on REFUND resets transient fields & bumps BOTH epoch and ledgerTxsReloadSeq while retaining context.
        val origInB = sampleTx(id = 300L, ledgerId = ledgerB.id, amountCents = 5_000L, categoryId = catTravel.id, accountId = accTravel.id, merchant = "航旅")
        val keepDraftStore = FakeDraftStorage()
        val ctrlKeep = AddSheetStateController.create(
            request = AddSheetRequest(key = 22L, refundOfTxId = origInB.id),
            mainState = sampleState(listOf(origInB)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = keepDraftStore,
        )
        ctrlKeep.onSelectCategory(catTravel.id)
        ctrlKeep.onSelectAccount(accTravel.id)
        ctrlKeep.onTimeSettled(nowMs + 60_000L)
        ctrlKeep.prepareSubmit(
            selectedRefundOrig = origInB,
            effectiveLedgerTxs = listOf(origInB),
            categoriesById = catsById,
        ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        val epochBefore = ctrlKeep.state.refundSelectionEpoch
        val reloadBefore = ctrlKeep.state.ledgerTxsReloadSeq

        ctrlKeep.onSaveResult(Result.success(savedTx), keepOpen = true, privacyMask = false).shouldBeFalse()
        ctrlKeep.state.saving.shouldBeFalse()
        ctrlKeep.state.calcState.valueCents shouldBe 0L
        ctrlKeep.state.merchant shouldBe ""
        ctrlKeep.state.note shouldBe ""
        ctrlKeep.state.refundOfId.shouldBeNull()
        ctrlKeep.state.refundSelectionEpoch shouldBe epochBefore + 1L
        ctrlKeep.state.ledgerTxsReloadSeq shouldBe reloadBefore + 1L
        ctrlKeep.state.refundAutoFill shouldBe RefundAutoFillState()
        ctrlKeep.state.draftBannerVisible.shouldBeFalse()
        ctrlKeep.state.categoryEdited.shouldBeFalse()
        ctrlKeep.state.accountEdited.shouldBeFalse()
        // Retained context for quick continuous entry:
        ctrlKeep.state.kind shouldBe TransactionKind.REFUND
        ctrlKeep.state.categoryId shouldBe catTravel.id
        ctrlKeep.state.accountId shouldBe accTravel.id
        ctrlKeep.state.ledgerId shouldBe ledgerB.id
        ctrlKeep.state.occurredAtMs shouldBe nowMs + 60_000L
        ctrlKeep.state.timeEdited.shouldBeTrue()
        ctrlKeep.state.skipDraftSaveOnDispose.shouldBeFalse()

        // Entering a second draft after keepOpen=true CAN still persist on dispose.
        ctrlKeep.onMerchantChange("第二笔")
        ctrlKeep.onDispose()
        keepDraftStore.peek().shouldNotBeNull().merchant shouldBe "第二笔"

        // 4. keepOpen = true on EXPENSE bumps refundSelectionEpoch but NOT ledgerTxsReloadSeq.
        val ctrlKeepExp = AddSheetStateController.create(
            request = AddSheetRequest(key = 23L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        listOf(CalcKey.D8).forEach(ctrlKeepExp::onCalcKey)
        ctrlKeepExp.prepareSubmit(categoriesById = catsById).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        ctrlKeepExp.onSaveResult(Result.success(savedTx), keepOpen = true, privacyMask = false).shouldBeFalse()
        ctrlKeepExp.state.refundSelectionEpoch shouldBe 1L
        ctrlKeepExp.state.ledgerTxsReloadSeq shouldBe 0L
    }

    @Test
    fun `P1-5 keepOpen clears OCR prefill provenance so subsequent manual entry never inherits previous source, identities, or reviewState`() {
        val ocrPrefill = CaptureAddPrefill(
            type = TransactionKind.EXPENSE,
            amountCents = 3_800L,
            ledgerId = ledgerA.id,
            categoryId = catFood.id,
            accountId = accCash.id,
            refundOfId = null,
            merchant = "星巴克",
            note = "自动识别",
            occurredAtMs = nowMs,
            reviewState = TransactionReviewState.POSTED,
            source = TransactionSource.OCR,
            origin = "payment_auto:com.tencent.mm",
            externalTxId = "wx-420000123456",
            externalRefundId = null,
            timeExplicit = false,
            identities = listOf(TransactionIdentity("wechat", "wx-420000123456")),
            discountCents = 500L,
        )
        val ctrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 25L, prefill = ocrPrefill),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )

        // First submission retains OCR prefill provenance faithfully.
        val firstReady = ctrl.prepareSubmit(categoriesById = catsById, newUidProvider = { "uid-ocr-1" })
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        firstReady.draft.source shouldBe TransactionSource.OCR
        firstReady.draft.origin shouldBe "payment_auto:com.tencent.mm"
        firstReady.draft.externalTxId shouldBe "wx-420000123456"
        firstReady.draft.identities shouldBe listOf(TransactionIdentity("wechat", "wx-420000123456"))
        firstReady.draft.timeExplicit.shouldBeFalse()
        firstReady.draft.discountCents shouldBe 500L

        // User taps "保存并再记一笔" (keepOpen = true) -> MUST clear previous OCR prefill completely.
        val savedFirst = sampleTx(id = 201L, amountCents = 3_800L)
        ctrl.onSaveResult(Result.success(savedFirst), keepOpen = true, privacyMask = false).shouldBeFalse()
        ctrl.state.calcState.valueCents shouldBe 0L
        ctrl.state.merchant shouldBe ""
        ctrl.state.note shouldBe ""
        ctrl.state.discountCents shouldBe 0L

        // Second entry is a fresh manual expense -> MUST NOT inherit OCR source/origin/txId/identities/timeExplicit=false.
        listOf(CalcKey.D1, CalcKey.D2).forEach(ctrl::onCalcKey)
        ctrl.onMerchantChange("楼下包子铺")
        val secondReady = ctrl.prepareSubmit(categoriesById = catsById, newUidProvider = { "uid-manual-2" })
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        secondReady.draft.source shouldBe TransactionSource.MANUAL
        secondReady.draft.origin shouldBe ""
        secondReady.draft.externalTxId.shouldBeNull()
        secondReady.draft.externalRefundId.shouldBeNull()
        secondReady.draft.identities shouldBe emptyList()
        secondReady.draft.timeExplicit.shouldBeTrue()
        secondReady.draft.reviewState shouldBe TransactionReviewState.POSTED
        secondReady.draft.discountCents shouldBe 0L

        // Also verify REFUND OCR prefill (REVIEW + externalRefundId) clears on keepOpen = true.
        val reviewOrig = sampleTx(id = 310L, amountCents = 5_000L, reviewState = TransactionReviewState.REVIEW)
        val postedOrig = sampleTx(id = 311L, amountCents = 5_000L, reviewState = TransactionReviewState.POSTED)
        val refundPrefill = CaptureAddPrefill(
            type = TransactionKind.REFUND,
            amountCents = 2_000L,
            ledgerId = ledgerA.id,
            categoryId = catFood.id,
            accountId = accCash.id,
            refundOfId = reviewOrig.id,
            merchant = "星巴克",
            note = "退款",
            occurredAtMs = nowMs,
            reviewState = TransactionReviewState.REVIEW,
            source = TransactionSource.NOTIFICATION,
            origin = "bank_notify:cmb.pb",
            externalTxId = "bank-tx-1",
            externalRefundId = "bank-ref-1",
            timeExplicit = false,
        )
        val refundCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 26L, prefill = refundPrefill),
            mainState = sampleState(listOf(reviewOrig, postedOrig)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        val ref1 = refundCtrl.prepareSubmit(
            selectedRefundOrig = reviewOrig,
            effectiveLedgerTxs = listOf(reviewOrig, postedOrig),
            categoriesById = catsById,
            newUidProvider = { "uid-ref-1" },
        ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        ref1.draft.reviewState shouldBe TransactionReviewState.REVIEW
        ref1.draft.externalRefundId shouldBe "bank-ref-1"

        refundCtrl.onSaveResult(Result.success(sampleTx(id = 202L, type = TransactionKind.REFUND)), keepOpen = true, privacyMask = false)
            .shouldBeFalse()
        refundCtrl.onSelectRefundOriginal(postedOrig, remainingCents = 1_500L)
        val ref2 = refundCtrl.prepareSubmit(
            selectedRefundOrig = postedOrig,
            effectiveLedgerTxs = listOf(reviewOrig, postedOrig),
            categoriesById = catsById,
            newUidProvider = { "uid-ref-2" },
        ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        ref2.draft.source shouldBe TransactionSource.MANUAL
        ref2.draft.origin shouldBe ""
        ref2.draft.externalTxId.shouldBeNull()
        ref2.draft.externalRefundId.shouldBeNull()
        ref2.draft.reviewState shouldBe TransactionReviewState.POSTED
        ref2.draft.timeExplicit.shouldBeTrue()
    }

    @Test
    fun `draft lifecycle prevents double-save on closeWithDraftCheck, persists on unsettled dispose, and clears banner cleanly`() {
        // 1. closeWithDraftCheck saves once and marks skipDraftSaveOnDispose so onDispose is a no-op.
        val store1 = FakeDraftStorage()
        val ctrl1 = AddSheetStateController.create(
            request = AddSheetRequest(key = 30L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = store1,
        )
        ctrl1.onCalcKey(CalcKey.D9)
        ctrl1.onMerchantChange("  全家便利店 ")
        ctrl1.closeWithDraftCheck().shouldBeTrue()
        store1.saveCalls shouldBe 1
        store1.peek().shouldNotBeNull().amountCents shouldBe 900L
        store1.peek().shouldNotBeNull().merchant shouldBe "全家便利店"

        ctrl1.onDispose()
        store1.saveCalls shouldBe 1

        // 2. Unsettled onDispose (e.g. BackHandler / rotation / app-lock) saves non-empty new draft.
        val store2 = FakeDraftStorage()
        val ctrl2 = AddSheetStateController.create(
            request = AddSheetRequest(key = 31L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = store2,
        )
        ctrl2.onNoteChange("路边水果摊")
        ctrl2.onDispose()
        store2.saveCalls shouldBe 1
        store2.peek().shouldNotBeNull().note shouldBe "路边水果摊"

        // 3. Empty entry or edit mode or saving state NEVER persists draft on dispose.
        val store3 = FakeDraftStorage()
        val emptyCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 32L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = store3,
        )
        emptyCtrl.onDispose()
        store3.saveCalls shouldBe 0

        val editTx = sampleTx(id = 99L, amountCents = 4_200L)
        val editCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 33L, editTxId = editTx.id),
            mainState = sampleState(listOf(editTx)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = store3,
        )
        editCtrl.onMerchantChange("编辑中")
        editCtrl.onDispose()
        editCtrl.closeWithDraftCheck().shouldBeFalse()
        store3.saveCalls shouldBe 0

        // 4. onClearDraftBanner clears draft store, resets amount/merchant/note/refund link, bumps epoch, hides banner.
        val initialDraft = SavedAddDraft(
            kind = TransactionKind.REFUND, amountCents = 1_200L, categoryId = catTravel.id,
            accountId = accTravel.id, toAccountId = null, ledgerId = ledgerB.id, refundOfId = 400L,
            merchant = "旧退款商户", note = "旧退款备注", occurredAtMs = nowMs,
        )
        val store4 = FakeDraftStorage(initialDraft)
        val ctrl4 = AddSheetStateController.create(
            request = AddSheetRequest(key = 34L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = store4,
        )
        ctrl4.state.draftBannerVisible.shouldBeTrue()
        ctrl4.onClearDraftBanner()
        store4.clearCalls shouldBe 1
        store4.peek().shouldBeNull()
        ctrl4.state.draftBannerVisible.shouldBeFalse()
        ctrl4.state.calcState.valueCents shouldBe 0L
        ctrl4.state.merchant shouldBe ""
        ctrl4.state.note shouldBe ""
        ctrl4.state.refundOfId.shouldBeNull()
        ctrl4.state.refundSelectionEpoch shouldBe 1L
        ctrl4.state.refundAutoFill shouldBe RefundAutoFillState()
        // Preserves kind / category / account / ledger / edited flags identically to legacy sheet.
        ctrl4.state.kind shouldBe TransactionKind.REFUND
        ctrl4.state.categoryId shouldBe catTravel.id
        ctrl4.state.accountId shouldBe accTravel.id
        ctrl4.state.ledgerId shouldBe ledgerB.id
        ctrl4.state.categoryEdited.shouldBeTrue()
        ctrl4.state.accountEdited.shouldBeTrue()
    }

    @Test
    fun `kind switch, cross-ledger refund merge, ledger switch, transfer swap, dialog flow, and cold ledger sync work identically`() {
        // 1. Cold-start ledger backfill works only for non-edit requests when ledgerId <= 0.
        val coldState = MainUiState(accounts = allAccounts, allAccounts = allAccounts, categories = allCats, allCategories = allCats, categoriesById = catsById)
        val ctrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 40L),
            mainState = coldState,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        ctrl.state.ledgerId shouldBe 0L
        ctrl.syncInitialLedgerIfUnset(activeLedgerId = null, firstLedgerId = ledgerA.id)
        ctrl.state.ledgerId shouldBe ledgerA.id
        // Once set (> 0), later emissions do not overwrite user's ledger.
        ctrl.syncInitialLedgerIfUnset(activeLedgerId = ledgerB.id, firstLedgerId = ledgerB.id)
        ctrl.state.ledgerId shouldBe ledgerA.id

        // 2. Kind switch: EXPENSE -> INCOME does not bump epoch; INCOME -> REFUND bumps epoch & sanitizes INCOME category.
        ctrl.onSelectKind(TransactionKind.INCOME, null, catsById, allCats)
        ctrl.state.kind shouldBe TransactionKind.INCOME
        ctrl.state.categoryId shouldBe catSalary.id
        ctrl.state.refundSelectionEpoch shouldBe 0L

        ctrl.onSelectKind(TransactionKind.REFUND, null, catsById, allCats)
        ctrl.state.kind shouldBe TransactionKind.REFUND
        ctrl.state.categoryId.shouldBeNull()
        ctrl.state.refundSelectionEpoch shouldBe 1L

        // 3. Selecting a refund original fills empty amount with remainingCents, syncs ledger/category/account/autofill, closes dialog.
        val origB = sampleTx(id = 600L, ledgerId = ledgerB.id, amountCents = 6_000L, categoryId = catTravel.id, accountId = accTravel.id, merchant = "东航")
        ctrl.openDialog(ActiveSheetDialog.REFUND)
        ctrl.state.activeDialog shouldBe ActiveSheetDialog.REFUND
        ctrl.onSelectRefundOriginal(origB, remainingCents = 4_000L)
        ctrl.state.activeDialog shouldBe ActiveSheetDialog.NONE
        ctrl.state.refundOfId shouldBe origB.id
        ctrl.state.ledgerId shouldBe ledgerB.id
        ctrl.state.categoryId shouldBe catTravel.id
        ctrl.state.accountId shouldBe accTravel.id
        ctrl.state.merchant shouldBe "东航"
        ctrl.state.note shouldBe "东航 退款"
        ctrl.state.calcState.valueCents shouldBe 4_000L
        ctrl.state.refundSelectionEpoch shouldBe 2L

        // Selecting another original when amount > 0 preserves user's typed amount.
        val origB2 = sampleTx(id = 601L, ledgerId = ledgerB.id, amountCents = 9_000L, categoryId = catFood.id, accountId = accCard.id, merchant = "南航")
        ctrl.onSelectRefundOriginal(origB2, remainingCents = 9_000L)
        ctrl.state.calcState.valueCents shouldBe 4_000L
        ctrl.state.merchant shouldBe "南航"
        ctrl.state.note shouldBe "南航 退款"
        ctrl.state.refundSelectionEpoch shouldBe 3L

        // 4. Switching to mismatched ledger clears refundOfId & bumps epoch; switching to same ledger keeps it.
        ctrl.onSelectLedger(ledgerB.id, origB2)
        ctrl.state.refundOfId shouldBe origB2.id
        ctrl.state.refundSelectionEpoch shouldBe 3L

        ctrl.onSelectLedger(ledgerA.id, origB2)
        ctrl.state.ledgerId shouldBe ledgerA.id
        ctrl.state.refundOfId.shouldBeNull()
        ctrl.state.refundSelectionEpoch shouldBe 4L

        // 5. Async cross-ledger refund original resolution clears LOADING_REFUND_ORIG_ERROR and respects accountEdited.
        val directCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 41L, refundOfTxId = origB.id),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        directCtrl.onSelectAccount(accCard.id)
        directCtrl.onCalcKey(CalcKey.D5)
        directCtrl.prepareSubmit(
            selectedRefundOrig = null,
            effectiveLedgerTxs = emptyList(),
            isLoadingRefundOrig = true,
            categoriesById = catsById,
        ) shouldBe AddSheetSubmitDecision.ValidationFailed(LOADING_REFUND_ORIG_ERROR)

        directCtrl.onRefundOriginalResolved(LoadedRefundOriginal(origB, otherRefundsCents = 1_000L), catsById)
        directCtrl.state.validationError.shouldBeNull()
        directCtrl.state.ledgerId shouldBe ledgerB.id
        directCtrl.state.categoryId shouldBe catTravel.id
        directCtrl.state.accountId shouldBe accCard.id // manual edit preserved
        directCtrl.state.merchant shouldBe "东航"
        directCtrl.state.calcState.valueCents shouldBe 500L // user-typed amount > 0 preserved

        // 6. Transfer swap & date/time dialog flow track edited flags accurately.
        ctrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats)
        ctrl.onSelectAccount(accCash.id)
        ctrl.onSelectToAccount(accCard.id)
        ctrl.onSwapTransferAccounts()
        ctrl.state.accountId shouldBe accCard.id
        ctrl.state.toAccountId shouldBe accCash.id
        ctrl.state.accountEdited.shouldBeTrue()

        val pickedDate = LocalDate.of(2026, 4, 15)
        ctrl.openDialog(ActiveSheetDialog.DATE)
        ctrl.onDatePicked(pickedDate)
        ctrl.state.pendingPickedDate shouldBe pickedDate
        ctrl.state.activeDialog shouldBe ActiveSheetDialog.TIME
        val settledMs = combineDateAndTime(pickedDate, 14, 30, zone)
        ctrl.onTimeSettled(settledMs)
        ctrl.state.occurredAtMs shouldBe settledMs
        ctrl.state.timeEdited.shouldBeTrue()
        ctrl.state.activeDialog shouldBe ActiveSheetDialog.NONE
    }

    @Test
    fun `P1-1 prepareSubmit surfaces negative, overflow, and divide-by-zero errors on first equals and never zeroes formula on repeat equals`() {
        // 1. Negative expression: 10 - 20
        val negCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 50L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        listOf(CalcKey.D1, CalcKey.D0, CalcKey.SUB, CalcKey.D2, CalcKey.D0).forEach(negCtrl::onCalcKey)
        negCtrl.state.calcState.expression shouldBe "10-20"
        negCtrl.state.calcState.hasPendingOperator.shouldBeTrue()

        val firstNeg = negCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        firstNeg.message shouldContain "负数"
        negCtrl.state.validationError shouldBe firstNeg.message
        negCtrl.state.calcState.expression shouldBe "10-20"

        // Second press of '=' must NOT silently clear the formula to "0".
        val secondNeg = negCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        secondNeg.message shouldBe firstNeg.message
        negCtrl.state.validationError shouldBe firstNeg.message
        negCtrl.state.calcState.expression shouldBe "10-20"

        // Pressing Backspace edits "10-20" -> "10-2", clears error, and '=' evaluates cleanly to 800 cents.
        negCtrl.onCalcKey(CalcKey.BACKSPACE)
        negCtrl.state.validationError.shouldBeNull()
        negCtrl.state.calcState.expression shouldBe "10-2"
        negCtrl.prepareSubmit(categoriesById = catsById) shouldBe AddSheetSubmitDecision.EvaluatedPendingOperator
        negCtrl.state.calcState.valueCents shouldBe 800L
        negCtrl.state.validationError.shouldBeNull()

        // 2. Overflow expression: 999999999 + 999999999
        val ovfCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 51L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        val nineDigits = List(9) { CalcKey.D9 }
        (nineDigits + CalcKey.ADD + nineDigits).forEach(ovfCtrl::onCalcKey)
        val firstOvf = ovfCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        firstOvf.message shouldContain "超出范围"
        ovfCtrl.state.validationError shouldBe firstOvf.message
        ovfCtrl.state.calcState.expression shouldBe "999999999+999999999"

        val secondOvf = ovfCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        secondOvf.message shouldBe firstOvf.message
        ovfCtrl.state.calcState.expression shouldBe "999999999+999999999"

        // 3. Divide-by-zero expression: 10 ÷ 0
        val divCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 52L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        listOf(CalcKey.D1, CalcKey.D0, CalcKey.DIV, CalcKey.D0).forEach(divCtrl::onCalcKey)
        val firstDiv = divCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        firstDiv.message shouldContain "除数不能为零"
        divCtrl.state.validationError shouldBe firstDiv.message
        divCtrl.state.calcState.expression shouldBe "10÷0"

        divCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ValidationFailed>()
        divCtrl.state.calcState.expression shouldBe "10÷0"
    }

    @Test
    fun `P1-9 calendar presetEpochDay does not restore stale draft and preserves selected date`() {
        val staleDraftDate = LocalDate.of(2026, 12, 27)
        val targetCalendarDate = LocalDate.of(2026, 12, 5)
        val staleDraftMs = combineDateAndTime(staleDraftDate, 14, 30, zone)
        val currentNowMs = combineDateAndTime(LocalDate.of(2026, 12, 28), 9, 15, zone)
        val staleDraft = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 5_000L,
            categoryId = catTravel.id,
            accountId = accCard.id,
            toAccountId = null,
            ledgerId = ledgerB.id,
            refundOfId = null,
            merchant = "昨天旧草稿",
            note = "未保存备注",
            occurredAtMs = staleDraftMs,
        )
        val presetRequest = AddSheetRequest(key = 60L, presetEpochDay = targetCalendarDate.toEpochDay())

        // 1. Policy guard: presetEpochDay requests must never restore saved drafts.
        shouldRestoreSavedDraft(presetRequest).shouldBeFalse()
        shouldRestoreSavedDraft(AddSheetRequest(key = 61L)).shouldBeTrue()

        // 2. Controller created from calendar "补记当日" keeps selected date and clean fields.
        val draftStore = FakeDraftStorage(staleDraft)
        val ctrl = AddSheetStateController.create(
            request = presetRequest,
            mainState = sampleState(),
            zoneId = zone,
            nowMs = currentNowMs,
            draftStorage = draftStore,
        )
        ctrl.state.draftBannerVisible.shouldBeFalse()
        ctrl.state.calcState.valueCents shouldBe 0L
        ctrl.state.merchant shouldBe ""
        ctrl.state.note shouldBe ""
        ctrl.state.ledgerId shouldBe ledgerA.id
        java.time.Instant.ofEpochMilli(ctrl.state.occurredAtMs).atZone(zone).toLocalDate() shouldBe targetCalendarDate
        // Existing unrelated draft in storage remains intact until user saves or explicitly clears.
        draftStore.peek() shouldBe staleDraft

        // 3. Defense-in-depth: even direct resolveInitialAddSheetForm honors presetEpochDay over draft timestamp.
        val resolved = resolveInitialAddSheetForm(
            request = presetRequest,
            state = sampleState(),
            editingTx = null,
            initialRefundOrig = null,
            restoredDraft = staleDraft,
            zoneId = zone,
            nowMs = currentNowMs,
        )
        java.time.Instant.ofEpochMilli(resolved.occurredAtMs).atZone(zone).toLocalDate() shouldBe targetCalendarDate
    }

    @Test
    fun `P1-3 restored draft validates deleted or archived ledger, accounts, and category with safe fallbacks`() {
        val archivedAcc = accTravel.copy(isArchived = true)
        val archivedCat = catTravel.copy(isArchived = true)
        val remainingAccounts = listOf(accCash, accCard)
        val allAccsWithArchived = remainingAccounts + archivedAcc
        val remainingCats = listOf(catFood, catSalary)
        val allCatsWithArchived = remainingCats + archivedCat
        val singleLedgerState = MainUiState(
            ledgers = listOf(ledgerA),
            activeLedger = ledgerA,
            accounts = remainingAccounts,
            allAccounts = allAccsWithArchived,
            categories = remainingCats,
            allCategories = allCatsWithArchived,
            accountsById = allAccsWithArchived.associateBy { it.id },
            categoriesById = allCatsWithArchived.associateBy { it.id },
        )

        // 1. Deleted ledgerId, deleted accountId, deleted categoryId all fall back cleanly and allow submit.
        val deletedRefsDraft = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 5_000L,
            categoryId = 999L,
            accountId = 888L,
            toAccountId = 777L,
            ledgerId = ledgerB.id, // deleted ledger
            refundOfId = null,
            merchant = "路边小店",
            note = "午饭",
            occurredAtMs = nowMs,
        )
        val ctrlDeleted = AddSheetStateController.create(
            request = AddSheetRequest(key = 70L),
            mainState = singleLedgerState,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(deletedRefsDraft),
        )
        ctrlDeleted.state.draftBannerVisible.shouldBeTrue()
        ctrlDeleted.state.ledgerId shouldBe ledgerA.id
        ctrlDeleted.state.accountId shouldBe accCash.id
        ctrlDeleted.state.toAccountId shouldBe accCard.id
        ctrlDeleted.state.categoryId shouldBe catFood.id
        val ready = ctrlDeleted.prepareSubmit(categoriesById = singleLedgerState.categoriesById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        ready.draft.ledgerId shouldBe ledgerA.id
        ready.draft.accountId shouldBe accCash.id
        ready.draft.categoryId shouldBe catFood.id

        // 2. Archived accountId / archived categoryId in a new draft also fall back to active defaults.
        val archivedRefsDraft = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 3_200L,
            categoryId = archivedCat.id,
            accountId = archivedAcc.id,
            toAccountId = null,
            ledgerId = ledgerA.id,
            refundOfId = null,
            merchant = "书店",
            note = "",
            occurredAtMs = nowMs,
        )
        val ctrlArchived = AddSheetStateController.create(
            request = AddSheetRequest(key = 71L),
            mainState = singleLedgerState,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(archivedRefsDraft),
        )
        ctrlArchived.state.accountId shouldBe accCash.id
        ctrlArchived.state.categoryId shouldBe catFood.id

        // 3. Transfer draft with valid accountId=accCard and deleted toAccountId falls back to distinct account.
        val transferDraft = SavedAddDraft(
            kind = TransactionKind.TRANSFER,
            amountCents = 10_000L,
            categoryId = null,
            accountId = accCard.id,
            toAccountId = 777L, // deleted
            ledgerId = ledgerA.id,
            refundOfId = null,
            merchant = "",
            note = "互转",
            occurredAtMs = nowMs,
        )
        val ctrlTransfer = AddSheetStateController.create(
            request = AddSheetRequest(key = 72L),
            mainState = singleLedgerState,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(transferDraft),
        )
        ctrlTransfer.state.accountId shouldBe accCard.id
        ctrlTransfer.state.toAccountId shouldBe accCash.id
        ctrlTransfer.prepareSubmit(categoriesById = singleLedgerState.categoriesById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
    }

    @Test
    fun `P1-2 transfer never persists hidden merchant from expense switch, draft, or legacy transfer edit while keeping round-trip expense merchant`() {
        // 1. New entry: type merchant in EXPENSE -> switch to TRANSFER -> hidden merchant must NOT leak into draft.
        val newCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 80L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        newCtrl.onMerchantChange("星巴克")
        newCtrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats)
        newCtrl.onNoteChange("还招行信用卡")
        listOf(CalcKey.D5, CalcKey.D0, CalcKey.D0).forEach(newCtrl::onCalcKey)
        val newReady = newCtrl.prepareSubmit(categoriesById = catsById, newUidProvider = { "uid-transfer-1" })
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        newReady.draft.type shouldBe TransactionKind.TRANSFER
        newReady.draft.merchant shouldBe ""
        newReady.draft.note shouldBe "还招行信用卡"

        // 2. Closing a blank TRANSFER after switching from EXPENSE with merchant only must NOT save a ghost draft.
        val ghostDraftStore = FakeDraftStorage()
        val blankTransferCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 81L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = ghostDraftStore,
        )
        blankTransferCtrl.onMerchantChange("星巴克")
        blankTransferCtrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats)
        blankTransferCtrl.state.toSavedAddDraft().merchant shouldBe ""
        blankTransferCtrl.closeWithDraftCheck().shouldBeFalse()
        ghostDraftStore.peek().shouldBeNull()

        // 3. Switching EXPENSE -> TRANSFER -> back to EXPENSE before saving keeps typed merchant intact.
        val roundTripCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 82L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        roundTripCtrl.onMerchantChange("星巴克")
        roundTripCtrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats)
        roundTripCtrl.onSelectKind(TransactionKind.EXPENSE, null, catsById, allCats)
        listOf(CalcKey.D3, CalcKey.D5).forEach(roundTripCtrl::onCalcKey)
        val roundTripReady = roundTripCtrl.prepareSubmit(categoriesById = catsById, newUidProvider = { "uid-exp-rt" })
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        roundTripReady.draft.type shouldBe TransactionKind.EXPENSE
        roundTripReady.draft.merchant shouldBe "星巴克"

        // 4. Editing an existing EXPENSE and converting it to TRANSFER clears hidden merchant.
        val existingExp = sampleTx(
            id = 830L,
            type = TransactionKind.EXPENSE,
            amountCents = 8_000L,
            merchant = "星巴克",
            note = "信用卡还款",
        )
        val convertCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 83L, editTxId = existingExp.id),
            mainState = sampleState(listOf(existingExp)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        convertCtrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats)
        convertCtrl.onSelectToAccount(accCard.id)
        val convertReady = convertCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        convertReady.draft.type shouldBe TransactionKind.TRANSFER
        convertReady.draft.merchant shouldBe ""
        convertReady.draft.note shouldBe "信用卡还款"

        // 5. Editing an existing TRANSFER with a stuck ghost merchant clears it on save since transfer hides merchant input.
        val legacyGhostTransfer = sampleTx(
            id = 840L,
            type = TransactionKind.TRANSFER,
            amountCents = 12_000L,
            categoryId = null,
            accountId = accCash.id,
            toAccountId = accCard.id,
            merchant = "星巴克",
            note = "账户互转",
        )
        val editTransferCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 84L, editTxId = legacyGhostTransfer.id),
            mainState = sampleState(listOf(legacyGhostTransfer)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        val editTransferReady = editTransferCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        editTransferReady.draft.type shouldBe TransactionKind.TRANSFER
        editTransferReady.draft.merchant shouldBe ""
        editTransferReady.draft.note shouldBe "账户互转"
    }

    @Test
    fun `P1-4 contextual requests never pollute AddDraftStore on dispose or close while preserving existing plain draft`() {
        val existingPlainDraft = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 1_800L,
            categoryId = catFood.id,
            accountId = accCash.id,
            toAccountId = null,
            ledgerId = ledgerA.id,
            refundOfId = null,
            merchant = "正常草稿商户",
            note = "正常草稿备注",
            occurredAtMs = nowMs,
        )
        val origExpense = sampleTx(id = 901L, amountCents = 9_000L, merchant = "盒马")
        val prefill = CaptureAddPrefill(
            type = TransactionKind.EXPENSE,
            amountCents = 3_500L,
            ledgerId = ledgerA.id,
            categoryId = catFood.id,
            accountId = accCash.id,
            refundOfId = null,
            merchant = "浮窗预填商户",
            note = "浮窗预填",
            occurredAtMs = nowMs,
        )
        val transferPrefill = CaptureAddPrefill(
            type = TransactionKind.TRANSFER,
            amountCents = 0L,
            ledgerId = ledgerA.id,
            categoryId = null,
            accountId = accCash.id,
            refundOfId = null,
            merchant = "",
            note = "",
            occurredAtMs = nowMs,
            source = TransactionSource.MANUAL,
        )
        val contextualRequests = listOf(
            AddSheetRequest(key = 90L, prefill = prefill),
            AddSheetRequest(key = 91L, prefill = transferPrefill),
            AddSheetRequest(key = 92L, refundOfTxId = origExpense.id),
            AddSheetRequest(key = 93L, presetEpochDay = LocalDate.of(2026, 12, 5).toEpochDay()),
        )

        for (req in contextualRequests) {
            // 1. Unsettled onDispose (e.g. rotation/app-lock/back) MUST NOT pollute or overwrite existing plain draft.
            val storeForDispose = FakeDraftStorage(existingPlainDraft)
            val ctrlDispose = AddSheetStateController.create(
                request = req,
                mainState = sampleState(listOf(origExpense)),
                zoneId = zone,
                nowMs = nowMs,
                draftStorage = storeForDispose,
            )
            ctrlDispose.onNoteChange("中途编辑内容")
            ctrlDispose.onDispose()
            storeForDispose.saveCalls shouldBe 0
            storeForDispose.peek() shouldBe existingPlainDraft

            // 2. Explicit closeWithDraftCheck() MUST return false and leave existing plain draft untouched.
            val storeForClose = FakeDraftStorage(existingPlainDraft)
            val ctrlClose = AddSheetStateController.create(
                request = req,
                mainState = sampleState(listOf(origExpense)),
                zoneId = zone,
                nowMs = nowMs,
                draftStorage = storeForClose,
            )
            ctrlClose.onNoteChange("主动取消前的编辑")
            ctrlClose.closeWithDraftCheck().shouldBeFalse()
            storeForClose.saveCalls shouldBe 0
            storeForClose.peek() shouldBe existingPlainDraft
        }
    }

    @Test
    fun `P1-4 AddSheetSessionCache preserves in-flight edits across rotation, theme toggle, and app-lock without leaking or polluting drafts`() {
        val existingPlainDraft = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 1_500L,
            categoryId = catFood.id,
            accountId = accCash.id,
            toAccountId = null,
            ledgerId = ledgerA.id,
            refundOfId = null,
            merchant = "已有草稿",
            note = "",
            occurredAtMs = nowMs,
        )

        // 1. Edit existing transaction: edits & pending calculator expression survive rotation/app-lock intact.
        val editTx = sampleTx(
            id = 910L,
            amountCents = 5_000L,
            merchant = "旧商户",
            note = "旧备注",
            reviewState = TransactionReviewState.REVIEW,
        )
        val editDraftStore = FakeDraftStorage(existingPlainDraft)
        val session = AddSheetSessionCache()
        val editReq = AddSheetRequest(key = 100L, editTxId = editTx.id)
        val editCtrl1 = session.getOrCreate(editReq, sampleState(listOf(editTx)), zone, nowMs, editDraftStore)
        var oldObserverFired = 0
        editCtrl1.setStateObserver { oldObserverFired += 1 }
        listOf(CalcKey.ADD, CalcKey.D2, CalcKey.D5).forEach(editCtrl1::onCalcKey) // 50 + 25 pending
        editCtrl1.onMerchantChange("改到一半的商户")
        editCtrl1.onNoteChange("改到一半的长备注")
        editCtrl1.onDiscountConfirmed(300L)
        editCtrl1.onToggleEditReviewState(TransactionReviewState.POSTED)

        // Simulate rotation / theme switch / app-lock unmount while request remains active in ViewModel.
        val firesBeforeDetach = oldObserverFired
        editCtrl1.clearStateObserver()
        editCtrl1.onDispose(retainInSession = true)
        editDraftStore.saveCalls shouldBe 0
        editDraftStore.peek() shouldBe existingPlainDraft

        // Re-mount after rotation / unlock with the SAME request.key -> exact same controller & edits restored.
        val editCtrl2 = session.getOrCreate(editReq, sampleState(listOf(editTx)), zone, nowMs, editDraftStore)
        (editCtrl2 === editCtrl1).shouldBeTrue()
        editCtrl2.needsEditLoad(editTx.id).shouldBeFalse()
        editCtrl2.state.calcState.expression shouldBe "50+25"
        editCtrl2.state.calcState.hasPendingOperator.shouldBeTrue()
        editCtrl2.state.merchant shouldBe "改到一半的商户"
        editCtrl2.state.note shouldBe "改到一半的长备注"
        editCtrl2.state.discountCents shouldBe 300L
        editCtrl2.state.effectiveEditReviewState shouldBe TransactionReviewState.POSTED
        // Detached observer is never invoked after clearStateObserver().
        editCtrl2.onNoteChange("解锁后继续编辑")
        oldObserverFired shouldBe firesBeforeDetach

        // Dismissing the sheet clears session cache without touching AddDraftStore.
        session.clear()
        val freshEditCtrl = session.getOrCreate(AddSheetRequest(key = 101L, editTxId = editTx.id), sampleState(listOf(editTx)), zone, nowMs, editDraftStore)
        freshEditCtrl.state.merchant shouldBe "旧商户"
        editDraftStore.saveCalls shouldBe 0

        // 2. Prefill / overlay full-edit: edits survive rotation/app-lock and flushAndClear never pollutes AddDraftStore.
        val prefillStore = FakeDraftStorage(existingPlainDraft)
        val prefillReq = AddSheetRequest(
            key = 102L,
            prefill = CaptureAddPrefill(
                type = TransactionKind.EXPENSE,
                amountCents = 2_850L,
                ledgerId = ledgerA.id,
                categoryId = catFood.id,
                accountId = accCash.id,
                refundOfId = null,
                merchant = "瑞幸咖啡",
                note = "浮窗识别",
                occurredAtMs = nowMs,
            ),
        )
        val prefillCtrl1 = session.getOrCreate(prefillReq, sampleState(), zone, nowMs, prefillStore)
        prefillCtrl1.onMerchantChange("瑞幸（完整编辑修改）")
        prefillCtrl1.onNoteChange("加一份燕麦奶")
        prefillCtrl1.clearStateObserver()
        prefillCtrl1.onDispose(retainInSession = true)
        prefillStore.saveCalls shouldBe 0
        prefillStore.peek() shouldBe existingPlainDraft

        val prefillCtrl2 = session.getOrCreate(prefillReq, sampleState(), zone, nowMs, prefillStore)
        prefillCtrl2.state.merchant shouldBe "瑞幸（完整编辑修改）"
        prefillCtrl2.state.note shouldBe "加一份燕麦奶"
        prefillCtrl2.state.draftBannerVisible.shouldBeFalse()
        session.flushAndClear()
        prefillStore.saveCalls shouldBe 0
        prefillStore.peek() shouldBe existingPlainDraft

        // 3. Cross-ledger direct refund: post-rotation re-delivery of onRefundOriginalResolved must not clobber cleared fields.
        val origB = sampleTx(id = 920L, ledgerId = ledgerB.id, amountCents = 6_000L, categoryId = catTravel.id, accountId = accTravel.id, merchant = "东航")
        val refundReq = AddSheetRequest(key = 103L, refundOfTxId = origB.id)
        val refundCtrl = session.getOrCreate(refundReq, sampleState(), zone, nowMs, prefillStore)
        val loadedOrig = LoadedRefundOriginal(origB, otherRefundsCents = 1_000L)
        refundCtrl.onRefundOriginalResolved(loadedOrig, catsById)
        refundCtrl.state.merchant shouldBe "东航"
        refundCtrl.state.calcState.valueCents shouldBe 5_000L
        // User intentionally clears merchant & changes amount, then rotates.
        refundCtrl.onMerchantChange("")
        refundCtrl.onCalcKey(CalcKey.CLEAR)
        refundCtrl.onCalcKey(CalcKey.D1)
        refundCtrl.onCalcKey(CalcKey.D2)
        refundCtrl.onDispose(retainInSession = true)
        val refundCtrlAfter = session.getOrCreate(refundReq, sampleState(), zone, nowMs, prefillStore)
        refundCtrlAfter.onRefundOriginalResolved(loadedOrig, catsById)
        refundCtrlAfter.state.merchant shouldBe ""
        refundCtrlAfter.state.calcState.valueCents shouldBe 1_200L
        session.clear()

        // 4. Plain new entry: rotation preserves pending expression without spurious draft banner; flushAndClear saves draft on exit.
        val plainStore = FakeDraftStorage()
        val plainReq = AddSheetRequest(key = 104L)
        val plainCtrl1 = session.getOrCreate(plainReq, sampleState(), zone, nowMs, plainStore)
        listOf(CalcKey.D1, CalcKey.D2, CalcKey.ADD, CalcKey.D8).forEach(plainCtrl1::onCalcKey)
        plainCtrl1.onMerchantChange("楼下水果店")
        plainCtrl1.onDispose(retainInSession = true)
        plainStore.saveCalls shouldBe 0
        plainStore.peek().shouldBeNull()

        val plainCtrl2 = session.getOrCreate(plainReq, sampleState(), zone, nowMs, plainStore)
        plainCtrl2.state.calcState.expression shouldBe "12+8"
        plainCtrl2.state.merchant shouldBe "楼下水果店"
        plainCtrl2.state.draftBannerVisible.shouldBeFalse()

        // ViewModel.onCleared() (e.g. exiting app while locked) flushes plain new draft safely.
        session.flushAndClear()
        plainStore.saveCalls shouldBe 1
        plainStore.peek().shouldNotBeNull().merchant shouldBe "楼下水果店"
        plainStore.peek().shouldNotBeNull().amountCents shouldBe 2_000L
    }

    @Test
    fun `P1-4 LedgerViewModel, AddTransactionSheet, and AppRoot wire session-scoped controller retention`() {
        val start = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val repoRoot = generateSequence(start) { it.parentFile }.firstNotNullOfOrNull { dir ->
            when {
                File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile -> dir
                File(dir, "qingjian/settings.gradle.kts").isFile &&
                    File(dir, "qingjian/app/build.gradle.kts").isFile -> File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")

        val vmSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/state/LedgerViewModel.kt").readText(Charsets.UTF_8)
        vmSrc shouldContain "AddSheetHostCoordinator("
        vmSrc shouldContain "acquireAddSheetController"
        vmSrc shouldContain "isAddSheetRequestActive"
        vmSrc shouldContain "addSheetHost.dismiss("
        vmSrc shouldContain "addSheetHost.clearOnHostCleared()"

        val storeSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/add/AddSheetDraftStore.kt").readText(Charsets.UTF_8)
        storeSrc shouldContain "AddSheetSessionCache"
        storeSrc shouldContain "session.clear()"
        storeSrc shouldContain "session.flushAndClear()"

        val sheetSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/add/AddTransactionSheet.kt").readText(Charsets.UTF_8)
        sheetSrc shouldContain "acquireController"
        sheetSrc shouldContain "clearStateObserver()"
        sheetSrc shouldContain "retainInSession = latestIsRequestActive()"

        val rootSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt").readText(Charsets.UTF_8)
        rootSrc shouldContain "acquireController = viewModel::acquireAddSheetController"
        rootSrc shouldContain "isRequestActive = { viewModel.isAddSheetRequestActive(req.key) }"
        rootSrc shouldContain "key(req.key)"
    }

    @Test
    fun `P2-1 switching out of REFUND strips refundOfId from saved draft while keeping round-trip, and transfer avoids same-account collision`() {
        val origExp = sampleTx(id = 950L, amountCents = 4_500L, merchant = "瑞幸咖啡")

        // 1. Pick a refund original, switch out to EXPENSE/INCOME/TRANSFER and clear visible inputs ->
        //    toSavedAddDraft MUST strip refundOfId so blank sheet never triggers a ghost draft.
        for (targetKind in listOf(TransactionKind.EXPENSE, TransactionKind.INCOME, TransactionKind.TRANSFER)) {
            val draftStore = FakeDraftStorage()
            val ctrl = AddSheetStateController.create(
                request = AddSheetRequest(key = 110L + targetKind.ordinal),
                mainState = sampleState(listOf(origExp)),
                zoneId = zone,
                nowMs = nowMs,
                draftStorage = draftStore,
            )
            ctrl.onSelectKind(TransactionKind.REFUND, null, catsById, allCats)
            ctrl.onSelectRefundOriginal(origExp, remainingCents = 4_500L)
            ctrl.onSelectKind(targetKind, origExp, catsById, allCats)
            ctrl.onCalcKey(CalcKey.CLEAR)
            ctrl.onMerchantChange("")
            ctrl.onNoteChange("")

            val draft = ctrl.state.toSavedAddDraft()
            draft.refundOfId.shouldBeNull()
            draft.hasContent.shouldBeFalse()
            ctrl.closeWithDraftCheck().shouldBeFalse()
            draftStore.peek().shouldBeNull()
        }

        // 2. Unsettled onDispose after REFUND -> EXPENSE with blank fields also does NOT persist ghost draft.
        val disposeStore = FakeDraftStorage()
        val disposeCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 115L),
            mainState = sampleState(listOf(origExp)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = disposeStore,
        )
        disposeCtrl.onSelectKind(TransactionKind.REFUND, null, catsById, allCats)
        disposeCtrl.onSelectRefundOriginal(origExp, remainingCents = 4_500L)
        disposeCtrl.onSelectKind(TransactionKind.EXPENSE, origExp, catsById, allCats)
        disposeCtrl.onCalcKey(CalcKey.CLEAR)
        disposeCtrl.onMerchantChange("")
        disposeCtrl.onNoteChange("")
        disposeCtrl.onDispose()
        disposeStore.peek().shouldBeNull()

        // 3. Round-trip REFUND -> EXPENSE -> REFUND inside the same open sheet preserves refundOfId & draft.
        val rtStore = FakeDraftStorage()
        val rtCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 116L),
            mainState = sampleState(listOf(origExp)),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = rtStore,
        )
        rtCtrl.onSelectKind(TransactionKind.REFUND, null, catsById, allCats)
        rtCtrl.onSelectRefundOriginal(origExp, remainingCents = 4_500L)
        rtCtrl.onSelectKind(TransactionKind.EXPENSE, origExp, catsById, allCats)
        rtCtrl.onSelectKind(TransactionKind.REFUND, origExp, catsById, allCats)
        rtCtrl.state.refundOfId shouldBe origExp.id
        rtCtrl.state.toSavedAddDraft().refundOfId shouldBe origExp.id

        // 4. Restored draft whose toAccountId collides with accountId MUST pick a distinct active toAccountId.
        val collidingDraft = SavedAddDraft(
            kind = TransactionKind.EXPENSE,
            amountCents = 1_200L,
            categoryId = catFood.id,
            accountId = accCard.id,
            toAccountId = accCard.id,
            ledgerId = ledgerA.id,
            refundOfId = null,
            merchant = "便利店",
            note = "",
            occurredAtMs = nowMs,
        )
        val restoredCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 117L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(collidingDraft),
        )
        restoredCtrl.state.accountId shouldBe accCard.id
        restoredCtrl.state.toAccountId shouldBe accCash.id

        // 5. Selecting the 2nd account (which equals default toAccountId) then switching to TRANSFER
        //    MUST pick a distinct active account instead of colliding from == to.
        val switchCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 118L),
            mainState = sampleState(),
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        switchCtrl.state.accountId shouldBe accCash.id
        switchCtrl.state.toAccountId shouldBe accCard.id
        switchCtrl.onSelectAccount(accCard.id)
        switchCtrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats, allAccounts)
        switchCtrl.state.accountId shouldBe accCard.id
        switchCtrl.state.toAccountId shouldBe accCash.id

        // 6. Single-account ledger switching to TRANSFER clears colliding toAccountId to null.
        val singleAccState = sampleState().copy(
            accounts = listOf(accCash),
            allAccounts = listOf(accCash),
            accountsById = mapOf(accCash.id to accCash),
        )
        val singleCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 119L),
            mainState = singleAccState,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = FakeDraftStorage(),
        )
        singleCtrl.onSelectKind(TransactionKind.TRANSFER, null, catsById, allCats, listOf(accCash))
        singleCtrl.state.accountId shouldBe accCash.id
        singleCtrl.state.toAccountId.shouldBeNull()

        // 7. Structural guard: AddTransactionSheet passes state.accounts to controller.onSelectKind.
        val start = File(System.getProperty("user.dir") ?: ".").canonicalFile
        val repoRoot = generateSequence(start) { it.parentFile }.firstNotNullOfOrNull { dir ->
            when {
                File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile -> dir
                File(dir, "qingjian/settings.gradle.kts").isFile &&
                    File(dir, "qingjian/app/build.gradle.kts").isFile -> File(dir, "qingjian")
                else -> null
            }
        } ?: error("Unable to locate qingjian repository root")
        val sheetSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/add/AddTransactionSheet.kt").readText(Charsets.UTF_8)
        sheetSrc shouldContain "state.accounts,"
    }
}

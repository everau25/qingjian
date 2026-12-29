/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import com.evenau25.qingjian.CaptureAddPrefill
import com.evenau25.qingjian.core.Direction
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
import com.evenau25.qingjian.ui.nav.buildTransferPrefill
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.PRIVACY_MASK_TEXT
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure-JVM Red -> Green regression suite for Batch 6 item A08:
 * 1) Standalone manual draft ownership & version safety (non-draft entries must NEVER clear or clobber it).
 * 2) Stale async save callbacks must NEVER dismiss or corrupt a newly opened sheet.
 * 3) Request-key-scoped coordinator lifecycle hooks cleanly separate user-cancel, abandonment, and save completion.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddSheetDraftOwnershipAndStaleCallbackTest {

    private class CountingDraftStorage(initial: SavedAddDraft? = null) : AddSheetDraftStorage {
        private val delegate = InMemoryAddSheetDraftStorage(initial)
        var saveCalls: Int = 0
            private set
        var clearIfVersionCalls: Int = 0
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
            clearIfVersionCalls += 1
            return delegate.clearIfVersion(expectedVersion)
        }

        override fun clear() = delegate.clear()
    }

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val nowMs: Long = 1_760_000_000_000L

    private val ledgerA = Ledger(id = 1L, uid = "l-1", name = "日常账本", isDefault = true)
    private val ledgerB = Ledger(id = 2L, uid = "l-2", name = "差旅账本", isDefault = false)
    private val catFood = Category(id = 1L, uid = "c-food", name = "餐饮", direction = Direction.EXPENSE)
    private val catSalary = Category(id = 2L, uid = "c-sal", name = "工资", direction = Direction.INCOME)
    private val allCats = listOf(catFood, catSalary)
    private val catsById = allCats.associateBy { it.id }

    private val accCash = Account(
        id = 1L, uid = "a-1", name = "微信零钱", nameNormalized = normalizeAccountName("微信零钱"),
        accountType = AccountType.ASSET, balanceCents = 100_000L, sortOrder = 1,
    )
    private val accCard = Account(
        id = 2L, uid = "a-2", name = "招商银行", nameNormalized = normalizeAccountName("招商银行"),
        accountType = AccountType.ASSET, balanceCents = 200_000L, sortOrder = 2,
    )
    private val allAccounts = listOf(accCash, accCard)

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
        merchant: String = "星巴克",
        reviewState: TransactionReviewState = TransactionReviewState.POSTED,
    ): Transaction = Transaction(
        id = id,
        uid = "tx-$id",
        ledgerId = ledgerId,
        type = type,
        amountCents = amountCents,
        categoryId = if (type == TransactionKind.TRANSFER) null else catFood.id,
        accountId = accCash.id,
        toAccountId = if (type == TransactionKind.TRANSFER) accCard.id else null,
        accountEffectCents = -amountCents,
        toAccountEffectCents = 0L,
        refundOfId = null,
        merchant = merchant,
        note = "",
        occurredAtMs = nowMs - 10_000L,
        timeExplicit = true,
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

    private fun draftA(): SavedAddDraft = SavedAddDraft(
        kind = TransactionKind.EXPENSE,
        amountCents = 3_500L,
        categoryId = catFood.id,
        accountId = accCash.id,
        toAccountId = null,
        ledgerId = ledgerA.id,
        refundOfId = null,
        merchant = "独立手工草稿A",
        note = "午饭未提交",
        occurredAtMs = nowMs - 60_000L,
    )

    @Test
    fun `A08-1 saving an edited existing transaction (in-memory and cold cross-ledger) preserves standalone manual draft A`() {
        val draftStorage = CountingDraftStorage(draftA())
        val initialVersion = draftStorage.peekVersioned().shouldNotBeNull().version
        val existingTx = sampleTx(id = 42L, amountCents = 8_800L, merchant = "旧账单B")
        val crossLedgerTx = sampleTx(id = 43L, ledgerId = ledgerB.id, amountCents = 6_600L, merchant = "跨账本账单")
        val state = sampleState(listOf(existingTx))

        // 1. In-memory edit & save.
        val editCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 2L, editTxId = existingTx.id),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
        editCtrl.state.consumedDraftVersion.shouldBeNull()
        editCtrl.onMerchantChange("旧账单B-已改")
        editCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        editCtrl.onSaveResult(Result.success(existingTx.copy(merchant = "旧账单B-已改")), keepOpen = false, privacyMask = false)
            .shouldBeTrue()

        // 2. Async cold-loaded cross-ledger edit & save.
        val coldCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 3L, editTxId = crossLedgerTx.id),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
        coldCtrl.onEditLoaded(crossLedgerTx.id, LoadedEditTransaction(crossLedgerTx))
        coldCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        coldCtrl.onSaveResult(Result.success(crossLedgerTx), keepOpen = false, privacyMask = false)
            .shouldBeTrue()

        // Draft A MUST remain intact with original version and restore on reopening standalone manual sheet.
        draftStorage.peekVersioned() shouldBe VersionedAddDraft(initialVersion, draftA())
        val reopened = AddSheetStateController.create(
            request = AddSheetRequest(key = 4L),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
        reopened.state.draftBannerVisible.shouldBeTrue()
        reopened.state.consumedDraftVersion shouldBe initialVersion
        reopened.state.merchant shouldBe "独立手工草稿A"
        reopened.state.calcState.valueCents shouldBe 3_500L
    }

    @Test
    fun `A08-2 saving a calendar preset-date entry preserves standalone manual draft A and original draft timestamp`() {
        val draftStorage = CountingDraftStorage(draftA())
        val initialVersion = draftStorage.peekVersioned().shouldNotBeNull().version
        val state = sampleState()
        val calendarDay = LocalDate.of(2026, 12, 5)

        val calCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 10L, presetEpochDay = calendarDay.toEpochDay()),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
        calCtrl.state.consumedDraftVersion.shouldBeNull()
        listOf(CalcKey.D2, CalcKey.D0).forEach(calCtrl::onCalcKey)
        calCtrl.onMerchantChange("日历补记")
        calCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        calCtrl.onSaveResult(Result.success(sampleTx(id = 101L, amountCents = 2_000L)), keepOpen = false, privacyMask = false)
            .shouldBeTrue()

        draftStorage.peekVersioned() shouldBe VersionedAddDraft(initialVersion, draftA())
        val reopened = AddSheetStateController.create(
            request = AddSheetRequest(key = 11L),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = draftStorage,
        )
        reopened.state.draftBannerVisible.shouldBeTrue()
        reopened.state.occurredAtMs shouldBe draftA().occurredAtMs
        Instant.ofEpochMilli(reopened.state.occurredAtMs).atZone(zone).toLocalDate() shouldBe
            Instant.ofEpochMilli(draftA().occurredAtMs).atZone(zone).toLocalDate()
    }

    @Test
    fun `A08-3 saving overlay OCR prefill, review-refund prefill, transfer prefill, and direct refund all preserve draft A`() {
        val postedOrig = sampleTx(id = 200L, amountCents = 9_000L, merchant = "盒马")
        val reviewOrig = sampleTx(id = 201L, amountCents = 6_000L, merchant = "美团", reviewState = TransactionReviewState.REVIEW)
        val state = sampleState(listOf(postedOrig, reviewOrig))

        val ocrExpensePrefill = CaptureAddPrefill(
            type = TransactionKind.EXPENSE,
            amountCents = 2_850L,
            ledgerId = ledgerA.id,
            categoryId = catFood.id,
            accountId = accCash.id,
            refundOfId = null,
            merchant = "浮窗完整编辑",
            note = "OCR",
            occurredAtMs = nowMs,
            source = TransactionSource.OCR,
        )
        val ocrRefundPrefill = CaptureAddPrefill(
            type = TransactionKind.REFUND,
            amountCents = 1_500L,
            ledgerId = ledgerA.id,
            categoryId = catFood.id,
            accountId = accCash.id,
            refundOfId = reviewOrig.id,
            merchant = "美团",
            note = "退款",
            occurredAtMs = nowMs,
            reviewState = TransactionReviewState.REVIEW,
            source = TransactionSource.NOTIFICATION,
        )
        val transferPrefill = buildTransferPrefill(ledgerA.id, accCash.id, nowMs)

        val cases = listOf(
            Triple(AddSheetRequest(key = 20L, prefill = ocrExpensePrefill), null, listOf(postedOrig, reviewOrig)),
            Triple(AddSheetRequest(key = 21L, prefill = ocrRefundPrefill), reviewOrig, listOf(postedOrig, reviewOrig)),
            Triple(AddSheetRequest(key = 22L, prefill = transferPrefill), null, listOf(postedOrig, reviewOrig)),
            Triple(AddSheetRequest(key = 23L, refundOfTxId = postedOrig.id), postedOrig, listOf(postedOrig, reviewOrig)),
        )

        for ((req, refundOrig, txs) in cases) {
            val draftStorage = CountingDraftStorage(draftA())
            val initialVersion = draftStorage.peekVersioned().shouldNotBeNull().version
            val ctrl = AddSheetStateController.create(
                request = req,
                mainState = state,
                zoneId = zone,
                nowMs = nowMs,
                draftStorage = draftStorage,
            )
            ctrl.state.consumedDraftVersion.shouldBeNull()
            if ((ctrl.state.calcState.valueCents ?: 0L) <= 0L) {
                listOf(CalcKey.D1, CalcKey.D5).forEach(ctrl::onCalcKey)
            }
            ctrl.prepareSubmit(
                selectedRefundOrig = refundOrig,
                effectiveLedgerTxs = txs,
                categoriesById = catsById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrl.onSaveResult(Result.success(sampleTx(id = 205L)), keepOpen = false, privacyMask = false)
                .shouldBeTrue()

            draftStorage.peekVersioned() shouldBe VersionedAddDraft(initialVersion, draftA())
        }
    }

    @Test
    fun `A08-4 standalone save and keepOpen clear consumed draft A while contextual keepOpen flows keep draft A intact`() {
        val state = sampleState()

        // 4a. Standalone manual consumes draft A -> normal save clears draft A.
        val storeNormal = CountingDraftStorage(draftA())
        val standaloneNormal = AddSheetStateController.create(
            request = AddSheetRequest(key = 30L),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = storeNormal,
        )
        standaloneNormal.state.consumedDraftVersion.shouldNotBeNull()
        standaloneNormal.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        standaloneNormal.onSaveResult(Result.success(sampleTx(id = 301L)), keepOpen = false, privacyMask = false)
            .shouldBeTrue()
        storeNormal.peek().shouldBeNull()
        val reopenedClean = AddSheetStateController.create(
            request = AddSheetRequest(key = 31L),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = storeNormal,
        )
        reopenedClean.state.draftBannerVisible.shouldBeFalse()
        reopenedClean.state.calcState.valueCents shouldBe 0L

        // 4b. Standalone manual consumes draft A -> keepOpen ("再记一笔") clears draft A; Entry #2 can still save a fresh draft v2.
        val storeKeep = CountingDraftStorage(draftA())
        val standaloneKeep = AddSheetStateController.create(
            request = AddSheetRequest(key = 32L),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = storeKeep,
        )
        standaloneKeep.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        standaloneKeep.onSaveResult(Result.success(sampleTx(id = 302L)), keepOpen = true, privacyMask = false)
            .shouldBeFalse()
        storeKeep.peek().shouldBeNull()
        standaloneKeep.state.consumedDraftVersion.shouldBeNull()
        standaloneKeep.onMerchantChange("再记一笔新草稿")
        standaloneKeep.closeWithDraftCheck().shouldBeTrue()
        storeKeep.peek().shouldNotBeNull().merchant shouldBe "再记一笔新草稿"

        // 4c. Contextual entries (calendar / OCR prefill / transfer / refund) + keepOpen MUST NEVER clear or clobber draft A.
        val orig = sampleTx(id = 310L, amountCents = 8_000L, merchant = "盒马")
        val stateWithOrig = sampleState(listOf(orig))
        val ocrPrefill = CaptureAddPrefill(
            type = TransactionKind.EXPENSE, amountCents = 2_400L, ledgerId = ledgerA.id,
            categoryId = catFood.id, accountId = accCash.id, refundOfId = null,
            merchant = "瑞幸", note = "", occurredAtMs = nowMs, source = TransactionSource.OCR,
        )
        val contextualRequests = listOf(
            AddSheetRequest(key = 33L, presetEpochDay = LocalDate.of(2026, 12, 5).toEpochDay()),
            AddSheetRequest(key = 34L, prefill = ocrPrefill),
            AddSheetRequest(key = 35L, prefill = buildTransferPrefill(ledgerA.id, accCash.id, nowMs)),
            AddSheetRequest(key = 36L, refundOfTxId = orig.id),
        )
        for (req in contextualRequests) {
            // Sub-case 1: keepOpen #1 -> close blank follow-up sheet -> draft A untouched.
            val storeBlank = CountingDraftStorage(draftA())
            val verBlank = storeBlank.peekVersioned().shouldNotBeNull().version
            val ctrlBlank = AddSheetStateController.create(req, stateWithOrig, zone, nowMs, storeBlank)
            if ((ctrlBlank.state.calcState.valueCents ?: 0L) <= 0L) listOf(CalcKey.D1, CalcKey.D8).forEach(ctrlBlank::onCalcKey)
            ctrlBlank.prepareSubmit(
                selectedRefundOrig = orig.takeIf { req.refundOfTxId != null },
                effectiveLedgerTxs = listOf(orig),
                categoriesById = catsById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrlBlank.onSaveResult(Result.success(sampleTx(id = 320L)), keepOpen = true, privacyMask = false)
                .shouldBeFalse()
            storeBlank.peekVersioned() shouldBe VersionedAddDraft(verBlank, draftA())
            ctrlBlank.closeWithDraftCheck().shouldBeFalse()
            ctrlBlank.onDispose(retainInSession = false)
            storeBlank.peekVersioned() shouldBe VersionedAddDraft(verBlank, draftA())

            // Sub-case 2: keepOpen #1 -> type Entry #2 and save -> draft A untouched.
            val storeSecondSave = CountingDraftStorage(draftA())
            val verSave2 = storeSecondSave.peekVersioned().shouldNotBeNull().version
            val ctrlSave2 = AddSheetStateController.create(req, stateWithOrig, zone, nowMs, storeSecondSave)
            if ((ctrlSave2.state.calcState.valueCents ?: 0L) <= 0L) listOf(CalcKey.D1, CalcKey.D8).forEach(ctrlSave2::onCalcKey)
            ctrlSave2.prepareSubmit(
                selectedRefundOrig = orig.takeIf { req.refundOfTxId != null },
                effectiveLedgerTxs = listOf(orig),
                categoriesById = catsById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrlSave2.onSaveResult(Result.success(sampleTx(id = 321L)), keepOpen = true, privacyMask = false)
                .shouldBeFalse()
            if (ctrlSave2.state.kind == TransactionKind.REFUND) {
                ctrlSave2.onSelectRefundOriginal(orig, remainingCents = 1_000L)
            } else {
                listOf(CalcKey.D2, CalcKey.D5).forEach(ctrlSave2::onCalcKey)
            }
            ctrlSave2.prepareSubmit(
                selectedRefundOrig = orig.takeIf { ctrlSave2.state.kind == TransactionKind.REFUND },
                effectiveLedgerTxs = listOf(orig),
                categoriesById = catsById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrlSave2.onSaveResult(Result.success(sampleTx(id = 322L)), keepOpen = false, privacyMask = false)
                .shouldBeTrue()
            storeSecondSave.peekVersioned() shouldBe VersionedAddDraft(verSave2, draftA())

            // Sub-case 3: keepOpen #1 -> type partial Entry #2 and cancel -> saveIfAbsent refuses to clobber draft A!
            val storePartialCancel = CountingDraftStorage(draftA())
            val verPartial = storePartialCancel.peekVersioned().shouldNotBeNull().version
            val ctrlPartial = AddSheetStateController.create(req, stateWithOrig, zone, nowMs, storePartialCancel)
            if ((ctrlPartial.state.calcState.valueCents ?: 0L) <= 0L) listOf(CalcKey.D1, CalcKey.D8).forEach(ctrlPartial::onCalcKey)
            ctrlPartial.prepareSubmit(
                selectedRefundOrig = orig.takeIf { req.refundOfTxId != null },
                effectiveLedgerTxs = listOf(orig),
                categoriesById = catsById,
            ).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrlPartial.onSaveResult(Result.success(sampleTx(id = 323L)), keepOpen = true, privacyMask = false)
                .shouldBeFalse()
            ctrlPartial.onNoteChange("中途放弃的第二笔")
            ctrlPartial.closeWithDraftCheck().shouldBeFalse()
            ctrlPartial.onDispose(retainInSession = false)
            storePartialCancel.peekVersioned() shouldBe VersionedAddDraft(verPartial, draftA())
        }

        // 4d. When draft store IS empty, contextual keepOpen follow-up Entry #2 still saves via saveIfAbsent.
        val emptyStore = CountingDraftStorage()
        val calEmptyCtrl = AddSheetStateController.create(
            request = AddSheetRequest(key = 37L, presetEpochDay = LocalDate.of(2026, 12, 5).toEpochDay()),
            mainState = state,
            zoneId = zone,
            nowMs = nowMs,
            draftStorage = emptyStore,
        )
        listOf(CalcKey.D1, CalcKey.D2).forEach(calEmptyCtrl::onCalcKey)
        calEmptyCtrl.prepareSubmit(categoriesById = catsById)
            .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        calEmptyCtrl.onSaveResult(Result.success(sampleTx(id = 324L)), keepOpen = true, privacyMask = false)
            .shouldBeFalse()
        calEmptyCtrl.onMerchantChange("空箱子后的第二笔")
        calEmptyCtrl.closeWithDraftCheck().shouldBeTrue()
        emptyStore.peek().shouldNotBeNull().merchant shouldBe "空箱子后的第二笔"

        // 4e. Version safety on onClearDraftBanner() & explicit empty close: never clears a newer v2!
        val versionedStore = CountingDraftStorage(draftA())
        val ctrlV1 = AddSheetStateController.create(AddSheetRequest(key = 38L), state, zone, nowMs, versionedStore)
        val draftB = draftA().copy(merchant = "新草稿B", amountCents = 9_900L)
        val v2 = versionedStore.save(draftB).shouldNotBeNull()
        ctrlV1.onClearDraftBanner()
        versionedStore.peekVersioned() shouldBe VersionedAddDraft(v2, draftB)
    }

    @Test
    fun `A08-5 delayed DB write arriving after Sheet B opens keeps Sheet B open, uncorrupted, and respects draft version safety`() =
        runTest {
            val state = sampleState(listOf(sampleTx(id = 42L, amountCents = 8_800L, merchant = "已有账单42")))
            val draftB = draftA().copy(merchant = "SheetB新草稿", amountCents = 6_600L)

            // 5a. Sheet A succeeds AFTER contextual Sheet B opens -> Sheet B stays open & untouched; A's consumed v1 retires cleanly.
            val store5a = CountingDraftStorage(draftA())
            val host5a = AddSheetHostCoordinator(draftStorage = store5a)
            val reqA1 = host5a.open()
            val ctrlA1 = host5a.acquireController(reqA1, state, zone, nowMs)
            ctrlA1.prepareSubmit(categoriesById = catsById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()

            val dbWriteA1 = CompletableDeferred<Result<Transaction>>()
            var dismissedByA1 = false
            val jobA1 = launch(UnconfinedTestDispatcher(testScheduler)) {
                val res = dbWriteA1.await()
                dismissedByA1 = host5a.completeSave(ctrlA1, res, keepOpen = false, privacyMask = false)
            }

            // Before A1 finishes DB write, notification/user opens Sheet B (edit tx 42).
            val reqB1 = host5a.open(editTxId = 42L)
            val ctrlB1 = host5a.acquireController(reqB1, state, zone, nowMs)
            ctrlB1.onMerchantChange("正在编辑42")

            // Now A1's delayed DB write completes with success!
            dbWriteA1.complete(Result.success(sampleTx(id = 501L, amountCents = 3_500L)))
            jobA1.join()

            dismissedByA1.shouldBeFalse()
            host5a.request.value shouldBe reqB1
            host5a.isRequestActive(reqB1.key).shouldBeTrue()
            host5a.isRequestActive(reqA1.key).shouldBeFalse()
            host5a.dismiss(expectedKey = reqA1.key).shouldBeFalse()
            host5a.request.value shouldBe reqB1
            ctrlB1.state.merchant shouldBe "正在编辑42"
            ctrlB1.state.saving.shouldBeFalse()
            ctrlB1.state.validationError.shouldBeNull()
            // Because A1 committed draft A (v1) to DB and no newer draft superseded v1, v1 is cleanly retired.
            store5a.peek().shouldBeNull()

            // 5b. Sheet A FAILS AFTER Sheet B opens -> Sheet B stays open with ZERO error bleed, and draft A is NOT cleared!
            val store5b = CountingDraftStorage(draftA())
            val ver5b = store5b.peekVersioned().shouldNotBeNull().version
            val host5b = AddSheetHostCoordinator(draftStorage = store5b)
            val reqA2 = host5b.open()
            val ctrlA2 = host5b.acquireController(reqA2, state, zone, nowMs)
            ctrlA2.prepareSubmit(categoriesById = catsById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()

            val dbWriteA2 = CompletableDeferred<Result<Transaction>>()
            val jobA2 = launch(UnconfinedTestDispatcher(testScheduler)) {
                val res = dbWriteA2.await()
                host5b.completeSave(ctrlA2, res, keepOpen = false, privacyMask = true)
            }

            val reqB2 = host5b.open(editTxId = 42L)
            val ctrlB2 = host5b.acquireController(reqB2, state, zone, nowMs)
            var b2ObserverUpdates = 0
            ctrlB2.setStateObserver { b2ObserverUpdates += 1 }

            dbWriteA2.complete(Result.failure(IllegalStateException("余额不足 ¥12.34")))
            jobA2.join()

            host5b.request.value shouldBe reqB2
            ctrlB2.state.validationError.shouldBeNull()
            ctrlB2.state.saving.shouldBeFalse()
            b2ObserverUpdates shouldBe 0
            store5b.peekVersioned() shouldBe VersionedAddDraft(ver5b, draftA())

            // 5c. Version race: Sheet A consumes v1 & starts delayed save -> Sheet B writes newer draft v2 -> A succeeds -> v2 MUST NOT be cleared!
            val store5c = CountingDraftStorage(draftA())
            val host5c = AddSheetHostCoordinator(draftStorage = store5c)
            val reqA3 = host5c.open()
            val ctrlA3 = host5c.acquireController(reqA3, state, zone, nowMs)
            ctrlA3.prepareSubmit(categoriesById = catsById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()

            val dbWriteA3 = CompletableDeferred<Result<Transaction>>()
            val jobA3 = launch(UnconfinedTestDispatcher(testScheduler)) {
                val res = dbWriteA3.await()
                host5c.completeSave(ctrlA3, res, keepOpen = false, privacyMask = false)
            }

            // Sheet B (standalone manual) replaces A, writes newer draft B (v2), and closes.
            val reqB3 = host5c.open()
            val ctrlB3 = host5c.acquireController(reqB3, state, zone, nowMs)
            ctrlB3.onCalcKey(CalcKey.CLEAR)
            listOf(CalcKey.D6, CalcKey.D6).forEach(ctrlB3::onCalcKey)
            ctrlB3.onMerchantChange(draftB.merchant)
            ctrlB3.closeWithDraftCheck().shouldBeTrue()
            host5c.dismiss(expectedKey = reqB3.key).shouldBeTrue()
            val v2Entry = store5c.peekVersioned().shouldNotBeNull()
            v2Entry.draft.merchant shouldBe draftB.merchant

            // A3's delayed save now finishes -> clearIfVersion(v1) MUST fail and leave v2 intact!
            dbWriteA3.complete(Result.success(sampleTx(id = 503L)))
            jobA3.join()
            store5c.peekVersioned() shouldBe v2Entry

            // 5d. Unsaved standalone manual Sheet A (NOT saving) replaced by contextual Sheet B -> A's typing flushes once & survives B's save!
            val store5d = CountingDraftStorage()
            val host5d = AddSheetHostCoordinator(draftStorage = store5d)
            val reqA4 = host5d.open()
            val ctrlA4 = host5d.acquireController(reqA4, state, zone, nowMs)
            listOf(CalcKey.D3, CalcKey.D2).forEach(ctrlA4::onCalcKey)
            ctrlA4.onMerchantChange("被打断的手工输入")

            val reqB4 = host5d.open(editTxId = 42L)
            // Idempotency: Compose DisposableEffect calling onDispose(false) after flushAndClear() must NOT double-save.
            ctrlA4.onDispose(retainInSession = false)
            store5d.saveCalls shouldBe 1
            store5d.peek().shouldNotBeNull().merchant shouldBe "被打断的手工输入"

            val ctrlB4 = host5d.acquireController(reqB4, state, zone, nowMs)
            ctrlB4.prepareSubmit(categoriesById = catsById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            host5d.completeSave(ctrlB4, Result.success(sampleTx(id = 42L)), keepOpen = false, privacyMask = false)
                .shouldBeTrue()
            store5d.peek().shouldNotBeNull().merchant shouldBe "被打断的手工输入"

            // 5e. App-lock / rotation while Sheet A is saving (NOT replaced): success dismisses A; failure preserves error for unlock.
            val store5e = CountingDraftStorage(draftA())
            val host5e = AddSheetHostCoordinator(draftStorage = store5e)
            val reqLockOk = host5e.open()
            val ctrlLockOk = host5e.acquireController(reqLockOk, state, zone, nowMs)
            ctrlLockOk.prepareSubmit(categoriesById = catsById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrlLockOk.clearStateObserver()
            ctrlLockOk.onDispose(retainInSession = host5e.isRequestActive(reqLockOk.key))
            host5e.completeSave(ctrlLockOk, Result.success(sampleTx(id = 505L)), keepOpen = false, privacyMask = false)
                .shouldBeTrue()
            host5e.request.value.shouldBeNull()
            store5e.peek().shouldBeNull()

            val reqLockFail = host5e.open()
            val ctrlLockFail = host5e.acquireController(reqLockFail, state, zone, nowMs)
            listOf(CalcKey.D5, CalcKey.D0).forEach(ctrlLockFail::onCalcKey)
            ctrlLockFail.prepareSubmit(categoriesById = catsById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            ctrlLockFail.clearStateObserver()
            ctrlLockFail.onDispose(retainInSession = host5e.isRequestActive(reqLockFail.key))
            host5e.completeSave(
                ctrlLockFail,
                Result.failure(IllegalStateException("余额不足 ¥50.00")),
                keepOpen = false,
                privacyMask = true,
            ).shouldBeFalse()
            host5e.request.value shouldBe reqLockFail
            val remounted = host5e.acquireController(reqLockFail, state, zone, nowMs)
            (remounted === ctrlLockFail).shouldBeTrue()
            remounted.state.saving.shouldBeFalse()
            remounted.state.validationError.shouldNotBeNull().shouldContain(PRIVACY_MASK_TEXT)
            remounted.state.validationError.shouldNotBeNull().shouldNotContain("50.00")
        }

    @Test
    fun `A08-6 AddSheetHostCoordinator lifecycle hooks and UI wiring enforce request-key boundaries for A08 and A02`() {
        val state = sampleState()
        val events = mutableListOf<String>()
        val host = AddSheetHostCoordinator(
            draftStorage = CountingDraftStorage(),
            onRequestOpened = { events += "open:${it.key}" },
            onRequestCancelled = { req, wasSaving -> events += "cancel:${req.key}:$wasSaving" },
            onRequestAbandoned = { req, wasSaving -> events += "abandon:${req.key}:$wasSaving" },
        )

        // 1. Open #1 -> save completes -> SAVE_COMPLETED must NOT fire onRequestCancelled.
        val r1 = host.open()
        val c1 = host.acquireController(r1, state, zone, nowMs)
        listOf(CalcKey.D1, CalcKey.D0).forEach(c1::onCalcKey)
        c1.prepareSubmit(categoriesById = catsById).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        host.completeSave(c1, Result.success(sampleTx(id = 601L)), keepOpen = false, privacyMask = false)
            .shouldBeTrue()

        // 2. Open #2 -> start saving -> displaced by #3 -> abandon:#2:true, then open:#3.
        val r2 = host.open()
        val c2 = host.acquireController(r2, state, zone, nowMs)
        listOf(CalcKey.D2, CalcKey.D0).forEach(c2::onCalcKey)
        c2.prepareSubmit(categoriesById = catsById).shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
        val r3 = host.open()

        // 3. Stale cancel for #2 is ignored; genuine cancel for #3 fires cancel:#3:false.
        host.dismiss(expectedKey = r2.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeFalse()
        host.dismiss(expectedKey = r3.key, reason = AddSheetDismissReason.USER_CANCEL).shouldBeTrue()

        // 4. Open #4 -> host cleared -> abandon:#4:false.
        val r4 = host.open()
        host.clearOnHostCleared()

        events shouldContainExactly listOf(
            "open:${r1.key}",
            "open:${r2.key}",
            "abandon:${r2.key}:true",
            "open:${r3.key}",
            "cancel:${r3.key}:false",
            "open:${r4.key}",
            "abandon:${r4.key}:false",
        )

        // 5. Structural source wiring guards across LedgerViewModel, AddTransactionSheet, and AppRoot.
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
        val sheetSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/add/AddTransactionSheet.kt").readText(Charsets.UTF_8)
        val rootSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt").readText(Charsets.UTF_8)

        vmSrc shouldContain "AddSheetHostCoordinator("
        vmSrc shouldContain "expectedKey: Long? = null"
        sheetSrc shouldContain "isRequestActive = checkStillActive()"
        sheetSrc shouldContain "AddSheetDismissReason.SAVE_COMPLETED"
        sheetSrc shouldContain "AddSheetDismissReason.USER_CANCEL"
        rootSrc shouldContain "key(req.key)"
        rootSrc shouldContain "viewModel.dismissAddSheet(expectedKey = req.key, reason = reason)"
        rootSrc shouldContain "viewModel.dismissAddSheet(expectedKey = addSheetRequest?.key)"
    }
}

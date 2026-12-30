/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.add

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.QingJianApp
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.db.DatabaseSeeder
import com.evenau25.qingjian.domain.model.Transaction
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.ui.state.LedgerViewModel
import com.evenau25.qingjian.ui.state.MainUiState
import com.evenau25.qingjian.ui.state.executeSaveTransactionWithDraftSettlement
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Red -> Green Robolectric + real Room SQLite + real [ViewModelStore.clear] regression suite
 * for F04 (safe settlement of claimed standalone manual drafts when the save coroutine is
 * cancelled by ViewModel clear).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = QingJianApp::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AddSheetDraftCancelSettlementR3Test {

    private fun withBootedLedger(
        block: (QingJianApp, MainUiState, ZoneId, SavedAddDraft) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<QingJianApp>()
        AddDraftStore.clear()
        try {
            val (mainState, zone, draftThreeYuan) = runBlocking {
                app.awaitDatabaseReady().shouldBeTrue()
                app.taskRecovery.await()
                app.awaitPreferencesLoaded()
                val data = app.dataLayer.shouldNotBeNull()
                DatabaseSeeder.seedIfEmpty(data.database, data.clock)
                val ledgers = data.ledgerRepository.getAll()
                val accounts = data.accountRepository.getAll()
                val categories = data.categoryRepository.getAll()
                val activeLedger = ledgers.first()
                val expenseCategory = categories.first { !it.isArchived && it.direction.name == "EXPENSE" }
                val account = accounts.first { !it.isArchived }
                val state = MainUiState(
                    isLoaded = true,
                    ledgers = ledgers,
                    activeLedger = activeLedger,
                    accounts = accounts.filterNot { it.isArchived },
                    allAccounts = accounts,
                    categories = categories.filterNot { it.isArchived },
                    allCategories = categories,
                    accountsById = accounts.associateBy { it.id },
                    categoriesById = categories.associateBy { it.id },
                )
                val draft = SavedAddDraft(
                    kind = TransactionKind.EXPENSE,
                    amountCents = 300L,
                    categoryId = expenseCategory.id,
                    accountId = account.id,
                    toAccountId = null,
                    ledgerId = activeLedger.id,
                    refundOfId = null,
                    merchant = "豆浆油条",
                    note = "3元暂存草稿",
                    occurredAtMs = data.clock.nowMillis() - 60_000L,
                )
                Triple(state, data.clock.zoneId(), draft)
            }
            block(app, mainState, zone, draftThreeYuan)
        } finally {
            AddDraftStore.clear()
            runCatching { app.liveUpdate.cancel() }
            runCatching { app.screenOffRelockMonitor.unregister(app) }
            runCatching { app.applicationScope.cancel() }
            runCatching { app.dataLayer?.database?.close() }
        }
    }

    private fun createViewModel(app: QingJianApp): Pair<ViewModelStore, LedgerViewModel> {
        val data = app.dataLayer.shouldNotBeNull()
        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            LedgerViewModel.Factory(
                data = data,
                prefsRepo = app.preferencesRepository,
                rootHealthy = app.rootHealthy,
                fullEditHandoff = app.fullEditHandoff,
            ),
        )[LedgerViewModel::class.java]
        return store to vm
    }

    @Test
    fun `F04-1 cancelling and clearing ViewModel BEFORE DB commit saves 0 bills and restores draft v1 on reopen`() =
        withBootedLedger { app, mainState, zone, draftThreeYuan ->
            val data = app.dataLayer.shouldNotBeNull()
            val v1 = AddDraftStore.save(draftThreeYuan).shouldNotBeNull()
            val (vmStore1, vm1) = createViewModel(app)
            val lockScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val txLockEntered = CompletableDeferred<Unit>()
            val releaseTxLock = CompletableDeferred<Unit>()
            val lockJob = lockScope.launch {
                data.database.withTransaction {
                    txLockEntered.complete(Unit)
                    releaseTxLock.await()
                }
            }
            try {
                runBlocking(Dispatchers.IO) { withTimeout(5_000L) { txLockEntered.await() } }

                val req1 = vm1.openAddSheet().let { vm1.addSheetRequest.value.shouldNotBeNull() }
                val ctrl1 = vm1.acquireAddSheetController(req1, mainState, zone)
                ctrl1.state.draftBannerVisible.shouldBeTrue()
                ctrl1.state.calcState.valueCents shouldBe 300L
                ctrl1.state.consumedDraftVersion shouldBe v1

                val decision = ctrl1.prepareSubmit(categoriesById = mainState.categoriesById)
                    .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
                AddDraftStore.peekVersioned().shouldBeNull()

                val onResultCalls = AtomicInteger(0)
                vm1.saveTransaction(
                    draft = decision.draft,
                    editTransactionId = decision.editTxId,
                    fullEditSave = decision.fullEditSave,
                    claimedDraft = decision.claimedDraft,
                    isSheetStillActive = { vm1.isAddSheetRequestActive(req1.key) },
                    onResult = { onResultCalls.incrementAndGet() },
                )

                // Let the IO coroutine reach Room's withTransaction barrier (before commit).
                runBlocking(Dispatchers.IO) { delay(120L) }
                runBlocking(Dispatchers.IO) {
                    data.transactionRepository.getByUid(decision.draft.uid)
                }.shouldBeNull()

                // Simulate Activity finishing & ViewModel clearing while save is blocked before DB commit.
                vmStore1.clear()
                ShadowLooper.idleMainLooper()

                // Release Room lock so any unwinding / NonCancellable DB verification can finish cleanly.
                releaseTxLock.complete(Unit)
                runBlocking(Dispatchers.IO) {
                    withTimeout(5_000L) { lockJob.join() }
                    val deadline = System.currentTimeMillis() + 500L
                    while (AddDraftStore.peekVersioned() == null && System.currentTimeMillis() < deadline) {
                        delay(15L)
                    }
                }
                ShadowLooper.idleMainLooper()

                onResultCalls.get() shouldBe 0
                runBlocking(Dispatchers.IO) {
                    data.transactionRepository.getByUid(decision.draft.uid)
                }.shouldBeNull()

                // Draft v1 MUST be restored to AddDraftStore so reopening '+' in same process recovers it.
                AddDraftStore.peekVersioned() shouldBe VersionedAddDraft(v1, draftThreeYuan)

                val (vmStore2, vm2) = createViewModel(app)
                try {
                    val req2 = vm2.openAddSheet().let { vm2.addSheetRequest.value.shouldNotBeNull() }
                    val ctrl2 = vm2.acquireAddSheetController(req2, mainState, zone)
                    ctrl2.state.draftBannerVisible.shouldBeTrue()
                    ctrl2.state.calcState.valueCents shouldBe 300L
                    ctrl2.state.consumedDraftVersion shouldBe v1
                    ctrl2.state.merchant shouldBe draftThreeYuan.merchant
                } finally {
                    vmStore2.clear()
                }
            } finally {
                releaseTxLock.complete(Unit)
                lockScope.cancel()
                vmStore1.clear()
            }
        }

    @Test
    fun `F04-2 cancelling and clearing ViewModel AFTER DB commit but BEFORE Main onResult saves 1 bill and destroys draft v1`() =
        withBootedLedger { app, mainState, zone, draftThreeYuan ->
            val data = app.dataLayer.shouldNotBeNull()
            val v1 = AddDraftStore.save(draftThreeYuan).shouldNotBeNull()
            val (vmStore1, vm1) = createViewModel(app)
            try {
                val req1 = vm1.openAddSheet().let { vm1.addSheetRequest.value.shouldNotBeNull() }
                val ctrl1 = vm1.acquireAddSheetController(req1, mainState, zone)
                ctrl1.state.draftBannerVisible.shouldBeTrue()
                ctrl1.state.consumedDraftVersion shouldBe v1

                val decision = ctrl1.prepareSubmit(categoriesById = mainState.categoriesById)
                    .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
                AddDraftStore.peekVersioned().shouldBeNull()

                val onResultCalls = AtomicInteger(0)
                vm1.saveTransaction(
                    draft = decision.draft,
                    editTransactionId = decision.editTxId,
                    fullEditSave = decision.fullEditSave,
                    claimedDraft = decision.claimedDraft,
                    isSheetStillActive = { vm1.isAddSheetRequestActive(req1.key) },
                    onResult = { onResultCalls.incrementAndGet() },
                )

                // Wait on IO thread until SQLite commit completes while Main Looper stays blocked (onResult NOT run yet).
                val committedTx = runBlocking(Dispatchers.IO) {
                    withTimeout(5_000L) {
                        var found = data.transactionRepository.getByUid(decision.draft.uid)
                        while (found == null) {
                            delay(10L)
                            found = data.transactionRepository.getByUid(decision.draft.uid)
                        }
                        // Give IO continuation a tiny window to finish post-commit settlement before cancel.
                        delay(30L)
                        found
                    }
                }
                committedTx.amountCents shouldBe 300L
                onResultCalls.get() shouldBe 0

                // Clear ViewModel AFTER DB commit succeeded but BEFORE Main-thread onResult executes!
                vmStore1.clear()
                ShadowLooper.idleMainLooper()

                onResultCalls.get() shouldBe 0
                runBlocking(Dispatchers.IO) {
                    data.transactionRepository.getByUid(decision.draft.uid)
                }.shouldNotBeNull().amountCents shouldBe 300L

                // Draft v1 MUST be permanently destroyed (never resurrected, and not leaked in claimed).
                AddDraftStore.peekVersioned().shouldBeNull()
                val (vmStore2, vm2) = createViewModel(app)
                try {
                    val req2 = vm2.openAddSheet().let { vm2.addSheetRequest.value.shouldNotBeNull() }
                    val ctrl2 = vm2.acquireAddSheetController(req2, mainState, zone)
                    ctrl2.state.draftBannerVisible.shouldBeFalse()
                    ctrl2.state.calcState.valueCents shouldBe 0L
                    ctrl2.state.consumedDraftVersion.shouldBeNull()
                } finally {
                    vmStore2.clear()
                }

                // Stranded claimed entry would block saveIfAbsent; settled commitClaim MUST unblock it.
                val freshDraft = draftThreeYuan.copy(amountCents = 900L, merchant = "后续新草稿")
                AddDraftStore.saveIfAbsent(freshDraft).shouldNotBeNull()
            } finally {
                vmStore1.clear()
            }
        }

    @Test
    fun `F04-3 Room withTransaction return-switch cancellation after DB commit destroys draft v1 and never resurrects`() =
        withBootedLedger { app, mainState, zone, draftThreeYuan ->
            val data = app.dataLayer.shouldNotBeNull()
            val storage = InMemoryAddSheetDraftStorage(draftThreeYuan)
            val v1 = storage.peekVersioned().shouldNotBeNull().version
            val ctrl = AddSheetStateController.create(
                request = AddSheetRequest(key = 30L),
                mainState = mainState,
                zoneId = zone,
                draftStorage = storage,
            )
            val decision = ctrl.prepareSubmit(categoriesById = mainState.categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            val claimed = decision.claimedDraft.shouldNotBeNull()
            storage.peekVersioned().shouldBeNull()

            // Simulate Kotlin withContext(transactionContext) prompt cancellation: DB commits row,
            // then withTransaction throws CancellationException while switching back to caller dispatcher.
            val enteredSave = AtomicBoolean(false)
            runBlocking(Dispatchers.IO) {
                shouldThrow<CancellationException> {
                    executeSaveTransactionWithDraftSettlement(
                        draft = decision.draft,
                        editTransactionId = null,
                        claimedDraft = claimed,
                        enteredSave = enteredSave,
                        ioDispatcher = Dispatchers.IO,
                        saveBlock = {
                            data.ledgerManagementUseCase.saveTransaction(decision.draft, editTransactionId = null)
                            throw CancellationException("simulated Room withTransaction return-switch cancel")
                        },
                        isCommittedInDb = { uid -> data.transactionRepository.getByUid(uid) != null },
                    )
                }
            }

            // 1 bill committed in DB, claimed handle settled via commit(), draft v1 permanently destroyed.
            claimed.isSettled.shouldBeTrue()
            runBlocking(Dispatchers.IO) {
                data.transactionRepository.getByUid(decision.draft.uid)
            }.shouldNotBeNull().amountCents shouldBe 300L
            storage.peekVersioned().shouldBeNull()
            storage.saveIfAbsent(draftThreeYuan.copy(amountCents = 888L, merchant = "后续新草稿")).shouldNotBeNull()
        }

    @Test
    fun `F04-4 pre-cancelled ViewModel releases claim, unconfirmed lookup commits safely, and newer v2 or restore clear wins`() =
        withBootedLedger { app, mainState, zone, draftThreeYuan ->
            // 4a. Already-cleared ViewModelScope never starts IO body -> invokeOnCompletion releases v1.
            val v1 = AddDraftStore.save(draftThreeYuan).shouldNotBeNull()
            val (vmStoreCleared, vmCleared) = createViewModel(app)
            val req = vmCleared.openAddSheet().let { vmCleared.addSheetRequest.value.shouldNotBeNull() }
            val ctrl = vmCleared.acquireAddSheetController(req, mainState, zone)
            val decision = ctrl.prepareSubmit(categoriesById = mainState.categoriesById)
                .shouldBeInstanceOf<AddSheetSubmitDecision.ReadyToSave>()
            AddDraftStore.peekVersioned().shouldBeNull()

            vmStoreCleared.clear()
            vmCleared.saveTransaction(
                draft = decision.draft,
                editTransactionId = decision.editTxId,
                fullEditSave = decision.fullEditSave,
                claimedDraft = decision.claimedDraft,
            )
            AddDraftStore.peekVersioned() shouldBe VersionedAddDraft(v1, draftThreeYuan)

            // 4b. Cancellation where DB commit verification fails (unconfirmed) must NOT resurrect draft.
            val storageUnknown = InMemoryAddSheetDraftStorage(draftThreeYuan)
            val vUnknown = storageUnknown.peekVersioned().shouldNotBeNull().version
            val handleUnknown = storageUnknown.claimHandleForCommit(vUnknown).shouldNotBeNull()
            runBlocking(Dispatchers.IO) {
                shouldThrow<CancellationException> {
                    executeSaveTransactionWithDraftSettlement(
                        draft = decision.draft,
                        editTransactionId = null,
                        claimedDraft = handleUnknown,
                        enteredSave = AtomicBoolean(false),
                        ioDispatcher = Dispatchers.IO,
                        saveBlock = { throw CancellationException("cancelled mid-save") },
                        isCommittedInDb = { throw IllegalStateException("db closed during verification") },
                    )
                }
            }
            handleUnknown.isSettled.shouldBeTrue()
            storageUnknown.peekVersioned().shouldBeNull()
            storageUnknown.saveIfAbsent(draftThreeYuan.copy(amountCents = 600L)).shouldNotBeNull()

            // 4c. Cancellation before commit after newer v2 (or restore clear) never clobbers v2 or resurrects v1.
            val storageV2 = InMemoryAddSheetDraftStorage(draftThreeYuan)
            val v1Old = storageV2.peekVersioned().shouldNotBeNull().version
            val handleV1 = storageV2.claimHandleForCommit(v1Old).shouldNotBeNull()
            val newerDraft = draftThreeYuan.copy(amountCents = 1_500L, merchant = "新草稿v2")
            val v2 = storageV2.save(newerDraft).shouldNotBeNull()
            runBlocking(Dispatchers.IO) {
                shouldThrow<CancellationException> {
                    executeSaveTransactionWithDraftSettlement(
                        draft = decision.draft,
                        editTransactionId = null,
                        claimedDraft = handleV1,
                        enteredSave = AtomicBoolean(false),
                        ioDispatcher = Dispatchers.IO,
                        saveBlock = { throw CancellationException("cancelled before commit") },
                        isCommittedInDb = { false },
                    )
                }
            }
            storageV2.peekVersioned() shouldBe VersionedAddDraft(v2, newerDraft)

            val storageRestored = InMemoryAddSheetDraftStorage(draftThreeYuan)
            val v1Restored = storageRestored.peekVersioned().shouldNotBeNull().version
            val handleRestored = storageRestored.claimHandleForCommit(v1Restored).shouldNotBeNull()
            storageRestored.clear()
            runBlocking(Dispatchers.IO) {
                shouldThrow<CancellationException> {
                    executeSaveTransactionWithDraftSettlement(
                        draft = decision.draft,
                        editTransactionId = null,
                        claimedDraft = handleRestored,
                        enteredSave = AtomicBoolean(false),
                        ioDispatcher = Dispatchers.IO,
                        saveBlock = { throw CancellationException("cancelled after full restore") },
                        isCommittedInDb = { false },
                    )
                }
            }
            storageRestored.peekVersioned().shouldBeNull()

            // 4d. Structural source wiring guard across AddTransactionSheet, AppRoot, and LedgerViewModel.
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
            val rootSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/nav/AppRoot.kt").readText(Charsets.UTF_8)
            val vmSrc = File(repoRoot, "app/src/main/java/com/evenau25/qingjian/ui/state/LedgerViewModel.kt").readText(Charsets.UTF_8)
            sheetSrc shouldContain "decision.claimedDraft"
            rootSrc shouldContain "claimedDraft = claimedDraft"
            vmSrc shouldContain "executeSaveTransactionWithDraftSettlement("
            vmSrc shouldContain "job.invokeOnCompletion"

            // Also verify normal success/failure idempotency on ClaimedDraftHandle.
            val normalStorage = InMemoryAddSheetDraftStorage(draftThreeYuan)
            val vNorm = normalStorage.peekVersioned().shouldNotBeNull().version
            val normalHandle = normalStorage.claimHandleForCommit(vNorm).shouldNotBeNull()
            val sampleSavedTx = Transaction(
                id = 99L, uid = decision.draft.uid, ledgerId = decision.draft.ledgerId,
                type = TransactionKind.EXPENSE, amountCents = 300L, categoryId = decision.draft.categoryId,
                accountId = decision.draft.accountId, toAccountId = null, accountEffectCents = -300L,
                toAccountEffectCents = 0L, refundOfId = null, merchant = "豆浆油条", note = "",
                occurredAtMs = decision.draft.occurredAtMs, timeExplicit = true,
                source = TransactionSource.MANUAL, origin = "", externalTxId = null, externalRefundId = null,
                reviewState = TransactionReviewState.POSTED, duplicateOfId = null,
                recurringRuleId = null, recurringDueDay = null, importBatchId = null,
                createdAtMs = decision.draft.occurredAtMs, updatedAtMs = decision.draft.occurredAtMs,
            )
            runBlocking(Dispatchers.IO) {
                executeSaveTransactionWithDraftSettlement(
                    draft = decision.draft,
                    editTransactionId = null,
                    claimedDraft = normalHandle,
                    enteredSave = AtomicBoolean(false),
                    ioDispatcher = Dispatchers.IO,
                    saveBlock = { sampleSavedTx },
                    isCommittedInDb = { true },
                )
            } shouldBe sampleSavedTx
            normalHandle.isSettled.shouldBeTrue()
            normalHandle.commit().shouldBeFalse()
            normalHandle.release().shouldBeFalse()
            normalStorage.peekVersioned().shouldBeNull()
        }
}

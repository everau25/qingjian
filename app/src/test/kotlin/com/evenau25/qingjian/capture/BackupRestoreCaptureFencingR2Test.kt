/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.R
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.RefundInfo
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.TransactionIdentities
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.data.repo.TaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.TransactionSource
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.StaleCaptureGenerationException
import com.evenau25.qingjian.domain.usecase.FullEditCaptureContext
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import com.evenau25.qingjian.root.RootBankNotificationWatcher
import com.evenau25.qingjian.root.RootCommandResult
import com.evenau25.qingjian.root.RootNotificationEvent
import com.evenau25.qingjian.root.ShellRunner
import com.evenau25.qingjian.ui.add.AddDraftStore
import com.evenau25.qingjian.ui.add.SavedAddDraft
import com.evenau25.qingjian.ui.mine.DataBackupImportActions
import com.evenau25.qingjian.ui.overlay.OverlayFeedbackController
import com.evenau25.qingjian.ui.state.LedgerMutations
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-SQLite + real-disk dual-coroutine barrier tests for R05:
 * 1. Barrier 1: Stalled after JPEG read / during OCR while full JSON restore commits -> 0 stale writes.
 * 2. Barrier 2: Stalled right before DB commit (`commitCandidate`, `commitFullEditHandoff`,
 *    `absorbFullEditFollowUp`, `processBankNotification`) -> 0 stale writes & graceful error handling.
 * 3. Barrier 3: Stalled between `restoreSnapshot` commit and image cleanup -> fence pauses enqueue AND
 *    `RoomRecognitionTaskPort.purgeImagesAfterRestore()` under `lifecycleMutex` keeps post-restore task image intact.
 * 4. Failed/rolled-back restore releases fence in `finally`, preserves original DB/draft, and allows subsequent captures.
 * 5. Notification watcher baseline reset prevents pre-restore active notification replay while booking post-restore
 *    notifications, and `OverlayFeedbackController.discardAllForRestore()` drops queued cards with 0 commits.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupRestoreCaptureFencingR2Test {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_NOW_MS = 1_786_000_000_000L
        const val ORIGIN_WECHAT = "payment_auto:${PaymentApps.WECHAT}"
        const val ABC_PKG = "com.android.bankabc"
    }

    private class InMemoryDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                val updated = transform(state.value)
                state.value = updated
                updated
            }
    }

    private class MutableClock(initialMs: Long = BASE_NOW_MS) : ClockPort {
        private val now = AtomicLong(initialMs)
        override fun nowMillis(): Long = now.get()
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(now.get()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = 10_000L
        fun advanceMs(delta: Long) { now.addAndGet(delta) }
    }

    private object NoOpFeedback : CaptureFeedbackPort {
        override fun showLoading(taskId: Long, message: String) = Unit
        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) = Unit
        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit
        override fun showTerminalNotice(message: String) = Unit
        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private fun testSettings(): CaptureSettingsSnapshot = CaptureSettingsSnapshot(
        autoBookkeepingEnabled = true,
        enabledPaymentApps = PaymentApps.allPackageNames,
        bankNotifyEnabled = true,
        overlayEnabled = false,
        overlayCountdownSec = 0,
    )

    private fun withRealLayer(
        generationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
        storageFactory: (FileTaskImageStorage) -> TaskImageStorage = { it },
        block: suspend (
            context: Context,
            scope: CoroutineScope,
            clock: MutableClock,
            cacheDir: File,
            fileStorage: FileTaskImageStorage,
            layer: QingJianDataLayer,
        ) -> Unit,
    ) {
        LocalOcrResultCache.clear()
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_r05_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "r05_imgs_$seq").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = MutableClock()
        val prefsRepo = AppPreferencesRepository(dataStore = InMemoryDataStore(), scope = scope)
        val db = QingJianDatabase.open(context, dbName = dbName)
        val fileStorage = FileTaskImageStorage(cacheDir)
        val layer = QingJianDataLayer(
            database = db,
            preferencesRepository = prefsRepo,
            appLockRepository = DataStoreAppLockRepository(
                dataStore = prefsRepo.dataStore,
                corruptionRecoveryGate = prefsRepo.corruptionRecoveryGate,
            ),
            alarmScheduler = AlarmScheduler(context),
            diagnosticExporter = DiagnosticBundleExporter.forContext(context),
            taskImageStorage = storageFactory(fileStorage),
            clock = clock,
            captureGenerationPort = generationPort,
        )
        try {
            runBlocking(Dispatchers.Default) {
                prefsRepo.awaitLoaded()
                block(context, scope, clock, cacheDir, fileStorage, layer)
            }
        } finally {
            scope.cancel()
            LocalOcrResultCache.clear()
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
        }
    }

    private suspend fun seedLedgerAndExportCleanBackup(layer: QingJianDataLayer, accountName: String, balanceCents: Long): DecodedBackup {
        layer.ledgerRepository.upsert(Ledger(uid = "l-restored", name = "恢复账本", isDefault = true, createdAtMs = BASE_NOW_MS))
        layer.categoryRepository.upsert(Category(uid = "c-food", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true))
        layer.categoryRepository.upsert(Category(uid = "c-other", name = "其他", direction = Direction.EXPENSE, isSystem = true))
        val accId = layer.accountRepository.upsert(
            Account(
                uid = "a-restored",
                name = accountName,
                nameNormalized = normalizeAccountName(accountName),
                accountType = AccountType.ASSET,
                initialBalanceCents = balanceCents,
                balanceCents = balanceCents,
                createdAtMs = BASE_NOW_MS,
                updatedAtMs = BASE_NOW_MS,
            ),
        )
        layer.channelDefaultRepository.setChannelDefault("wechat", accId)
        layer.channelDefaultRepository.setChannelDefault("abc", accId)
        layer.channelDefaultRepository.setChannelDefault("default", accId)
        val json = layer.backupRestoreUseCase.exportJson("1.3.0")
        return PlainBackupCodec.decode(json)
    }

    @Test
    fun `R05 Barrier 1 in-flight OCR stalled after JPEG read cannot write stale pre-restore bill into newly restored ledger`() {
        val queueRef = AtomicReference<PaymentRecognitionQueue?>(null)
        val restoreEnteredFence = CompletableDeferred<Unit>()
        val coordinator = RestoreCaptureCoordinator(
            onGenerationBumped = { restoreEnteredFence.complete(Unit) },
            // Short drain timeout simulates native ONNX inference finishing AFTER restore commits!
            onCancelAndDrainQueue = { queueRef.get()?.cancelAndDrainForRestore(drainTimeoutMs = 50L) },
        )
        withRealLayer(generationPort = coordinator) { _, scope, _, _, _, layer ->
            val backupB = seedLedgerAndExportCleanBackup(layer, "恢复后微信", 50_000L)

            val ocrEntered = CompletableDeferred<Unit>()
            val releaseOcr = CompletableDeferred<Unit>()
            val backend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult {
                    ocrEntered.complete(Unit)
                    // NonCancellable simulates native ONNX inference continuing across restore commit.
                    withContext(NonCancellable) { releaseOcr.await() }
                    return RecognitionResult(
                        rawText = "支付成功\n¥28.50\n旧账本咖啡",
                        bill = ParsedBill(2850L, Direction.EXPENSE, "旧账本咖啡", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                    )
                }
            }
            val processor = CaptureProcessor(
                ledger = layer.capturePipelineUseCase,
                tasks = layer.recognitionTaskPort,
                feedback = NoOpFeedback,
                client = OcrClient(backend),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
                captureGeneration = coordinator::currentGeneration,
                isCapturePaused = coordinator::isCapturePaused,
                onTrackSettlementJob = coordinator::trackSettlementJob,
            )
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = layer.recognitionTaskPort,
                feedback = NoOpFeedback,
                taskRecovery = { CompletableDeferred(Unit) },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { coordinator.currentGeneration() },
                processorFactory = { processor },
                ioDispatcher = Dispatchers.IO,
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            queueRef.set(queue)

            val taskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "old-ev-b1", BASE_NOW_MS)
            layer.recognitionTaskPort.markQueued(taskId, byteArrayOf(1, 2, 3, 4)).shouldBeTrue()
            queue.enqueue(QueuedTaskDescriptor(taskId, Source.OCR, ORIGIN_WECHAT, false, "old-ev-b1", BASE_NOW_MS, BASE_NOW_MS)).shouldBeTrue()
            ocrEntered.await()

            // Restore commits backupB completely while native OCR is still blocked after JPEG read!
            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(
                    data = layer,
                    decoded = backupB,
                    restoreCoordinator = coordinator,
                )
            }
            restoreEnteredFence.await()
            restoreJob.await()
            coordinator.isCapturePaused().shouldBeFalse()

            // Now native OCR finishes AFTER restore committed -> MUST write ZERO rows into restored ledger!
            releaseOcr.complete(Unit)
            withTimeout(3_000L) { while (queue.size() > 0) delay(15L) }
            delay(100L)

            // Restored ledger MUST contain zero stale transactions, zero stale events/tasks, and exact backup balance!
            layer.transactionRepository.getAll().shouldBeEmpty()
            layer.accountRepository.getByUid("a-restored").shouldNotBeNull().balanceCents shouldBe 50_000L
            layer.captureEventRepository.exists("old-ev-b1").shouldBeFalse()
            layer.recognitionTaskPort.getRecent(10).shouldBeEmpty()
            coordinator.isCapturePaused().shouldBeFalse()
        }
    }

    @Test
    fun `R05 Barrier 2 candidate prepared before restore stalled right before commitCandidate or fullEdit or bankNotify writes zero rows`() {
        val coordinator = RestoreCaptureCoordinator()
        withRealLayer(generationPort = coordinator) { _, scope, _, _, _, layer ->
            val backupB = seedLedgerAndExportCleanBackup(layer, "恢复后账户", 80_000L)
            val preRestoreGen = coordinator.currentGeneration()

            val prep = layer.capturePipelineUseCase.prepareCandidate(
                capture = Capture(Source.OCR, ORIGIN_WECHAT, "支付成功\n¥19.90\n旧奶茶", BASE_NOW_MS),
                bill = ParsedBill(1990L, Direction.EXPENSE, "旧奶茶", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                eventKey = "old-ev-b2",
                requireReview = false,
                expectedGeneration = preRestoreGen,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
            prep.candidate.captureGeneration shouldBe preRestoreGen

            // Restore commits backupB, advancing captureGeneration (1 -> 2).
            DataBackupImportActions.restoreBackup(
                data = layer,
                decoded = backupB,
                restoreCoordinator = coordinator,
            )
            val newLedgerId = layer.ledgerRepository.getDefault().shouldNotBeNull().id
            val newAccountId = layer.accountRepository.getByUid("a-restored").shouldNotBeNull().id
            val newCatId = layer.categoryRepository.getAll().first().id

            // 2a. Stale candidate remapped to valid new IDs (worst-case ID reuse!) MUST STILL be rejected inside tx!
            val staleCandidateWithValidNewIds = prep.candidate.copy(
                ledgerId = newLedgerId,
                accountId = newAccountId,
                categoryId = newCatId,
            )
            val commitOutcome = layer.capturePipelineUseCase.commitCandidate(staleCandidateWithValidNewIds)
            commitOutcome.shouldBeInstanceOf<CaptureIngestResult.Skipped>().reason shouldBe CaptureGenerationPort.RESTORE_FENCE_MESSAGE

            // 2b. FullEditCaptureCommitter.commitFullEditHandoff MUST throw StaleCaptureGenerationException inside tx
            //     so LedgerMutations.saveTransaction never falls through to ledgerManagementUseCase.saveTransaction!
            val fullEditCtx = FullEditCaptureContext(
                originCandidate = staleCandidateWithValidNewIds,
                userEditedAmount = false,
                userEditedAccount = false,
                userEditedMerchant = false,
                userEditedType = false,
                userEditedTime = false,
            )
            val staleDraft = TransactionDraft(
                ledgerId = newLedgerId,
                type = TransactionKind.EXPENSE,
                amountCents = 1990L,
                categoryId = newCatId,
                accountId = newAccountId,
                merchant = "旧奶茶",
                occurredAtMs = BASE_NOW_MS,
            )
            val staleErr = shouldThrow<StaleCaptureGenerationException> {
                layer.capturePipelineUseCase.commitFullEditHandoff(staleDraft, fullEditCtx)
            }
            val mutations = LedgerMutations(layer, layer.preferencesRepository)
            mutations.friendlyErrorMessage(staleErr) shouldContain "恢复"

            // 2c. Stale absorbFullEditFollowUp returns null (0 writes).
            layer.capturePipelineUseCase.absorbFullEditFollowUp(
                savedTxId = 1L,
                context = fullEditCtx,
                capture = Capture(Source.NOTIFICATION, "bank_notify:abc", "尾号4321支出19.90元", BASE_NOW_MS),
                bill = ParsedBill(1990L, Direction.EXPENSE, "农行", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                eventKey = "old-bank-followup",
            ).shouldBeNull()

            // 2d. Stale bank notification with pre-restore expectedGeneration is skipped with 0 writes.
            val processor = CaptureProcessor(
                ledger = layer.capturePipelineUseCase,
                tasks = layer.recognitionTaskPort,
                feedback = NoOpFeedback,
                client = OcrClient(
                    object : RecognitionBackend {
                        override suspend fun recognize(
                            image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                            livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                        ): RecognitionResult = error("unused")
                    },
                ),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
                captureGeneration = coordinator::currentGeneration,
                isCapturePaused = coordinator::isCapturePaused,
            )
            val staleNotifyOutcome = processor.processBankNotification(
                parsed = ParsedBankNotification(
                    packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                    cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 1990L, merchant = "农业银行消费", occurredAtMs = BASE_NOW_MS,
                    timeExplicit = true, eventIdentity = "old-bank-b2", rawTitle = "农业银行",
                    rawBody = "您尾号4321支出19.90元",
                ),
                expectedGeneration = preRestoreGen,
            )
            staleNotifyOutcome.shouldBeInstanceOf<CaptureProcessOutcome.Skipped>()

            // Zero rows written across ALL 4 stale commit paths!
            layer.transactionRepository.getAll().shouldBeEmpty()
            layer.accountRepository.getByUid("a-restored").shouldNotBeNull().balanceCents shouldBe 80_000L
            layer.captureEventRepository.exists("old-ev-b2").shouldBeFalse()
            layer.captureEventRepository.exists("old-bank-b2").shouldBeFalse()
        }
    }

    @Test
    fun `R05 Barrier 3 post-restore task image created between restore commit and image purge MUST NOT be deleted`() {
        val beforePurge = CompletableDeferred<Unit>()
        val allowPurge = CompletableDeferred<Unit>()
        var armBarrier = false
        val coordinator = RestoreCaptureCoordinator()
        withRealLayer(
            generationPort = coordinator,
            storageFactory = { delegate ->
                object : TaskImageStorage by delegate {
                    override fun purgeExcept(keepTaskIds: Set<Long>) {
                        if (armBarrier) {
                            beforePurge.complete(Unit)
                            runBlocking { allowPurge.await() }
                        }
                        delegate.purgeExcept(keepTaskIds)
                    }
                }
            },
        ) { _, scope, _, _, fileStorage, layer ->
            val backupB = seedLedgerAndExportCleanBackup(layer, "新账本账户", 60_000L)

            val oldTaskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "old-img", BASE_NOW_MS)
            layer.recognitionTaskPort.markQueued(oldTaskId, byteArrayOf(9, 9, 9)).shouldBeTrue()
            fileStorage.exists(oldTaskId).shouldBeTrue()

            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = layer.recognitionTaskPort,
                feedback = NoOpFeedback,
                taskRecovery = { CompletableDeferred(Unit) },
                settingsProvider = ::testSettings,
                hasCapturePermission = { true },
                autoGeneration = { coordinator.currentGeneration() },
                processorFactory = { error("unused") },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )

            armBarrier = true
            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(
                    data = layer,
                    decoded = backupB,
                    restoreCoordinator = coordinator,
                )
            }
            beforePurge.await()

            // While paused inside restore fence, PaymentRecognitionQueue refuses premature enqueues.
            coordinator.isCapturePaused().shouldBeTrue()
            queue.enqueue(QueuedTaskDescriptor(999L, Source.OCR, ORIGIN_WECHAT, false, "fenced", BASE_NOW_MS, BASE_NOW_MS)).shouldBeFalse()

            // Even if a task is created directly right after restoreSnapshot commit and before purge runs,
            // RoomRecognitionTaskPort.purgeImagesAfterRestore() holds lifecycleMutex and preserves dao.getNonTerminal()!
            allowPurge.complete(Unit)
            restoreJob.await()
            coordinator.isCapturePaused().shouldBeFalse()
            fileStorage.exists(oldTaskId).shouldBeFalse()

            // Direct barrier test WITHOUT fence: create + markQueued right before purgeImagesAfterRestore()!
            armBarrier = false
            val oldOrphanId = 77777L
            fileStorage.write(oldOrphanId, byteArrayOf(8, 8, 8)).shouldBeTrue()
            val newTaskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "new-post-restore-img", BASE_NOW_MS + 1000L)
            layer.recognitionTaskPort.markQueued(newTaskId, byteArrayOf(4, 5, 6, 7)).shouldBeTrue()

            layer.recognitionTaskPort.purgeImagesAfterRestore()

            fileStorage.exists(oldOrphanId).shouldBeFalse()
            fileStorage.exists(newTaskId).shouldBeTrue()
            layer.recognitionTaskPort.readImage(newTaskId).shouldNotBeNull().contentEquals(byteArrayOf(4, 5, 6, 7)).shouldBeTrue()
        }
    }

    @Test
    fun `R05 failed restore rolls back cleanly, releases restore fence, preserves draft, and keeps subsequent capture operational`() {
        val failedNotifResetCalled = AtomicBoolean(false)
        val coordinator = RestoreCaptureCoordinator(
            onRestoreFailedNotifications = { failedNotifResetCalled.set(true) },
        )
        withRealLayer(generationPort = coordinator) { _, scope, _, _, _, layer ->
            seedLedgerAndExportCleanBackup(layer, "原账本微信", 100_000L)
            val savedDraft = SavedAddDraft(
                kind = TransactionKind.EXPENSE, amountCents = 1500L, categoryId = null,
                accountId = null, toAccountId = null, ledgerId = null, refundOfId = null,
                merchant = "草稿商户", note = "", occurredAtMs = BASE_NOW_MS,
            )
            AddDraftStore.save(savedDraft)
            try {
                // Inject a runtime failure inside restoreDb -> coordinator MUST release fence in finally!
                shouldThrow<IllegalStateException> {
                    coordinator.runFencedRestore(
                        restoreDb = { throw IllegalStateException("synthetic disk full rollback") },
                    )
                }
                coordinator.isCapturePaused().shouldBeFalse()
                failedNotifResetCalled.get().shouldBeTrue()
                AddDraftStore.peek().shouldNotBeNull() shouldBe savedDraft

                // Subsequent post-failure capture commits cleanly at the new generation!
                val postFailGen = coordinator.currentGeneration()
                val prep = layer.capturePipelineUseCase.prepareCandidate(
                    capture = Capture(Source.OCR, ORIGIN_WECHAT, "支付成功\n¥12.00\n正常新消费", BASE_NOW_MS + 5_000L),
                    bill = ParsedBill(1200L, Direction.EXPENSE, "正常新消费", "餐饮美食", BASE_NOW_MS + 5_000L, null, true, "ok", true),
                    eventKey = "post-fail-ev",
                    requireReview = false,
                    expectedGeneration = postFailGen,
                ).shouldBeInstanceOf<CapturePrepOutcome.Ready>()
                val saved = layer.capturePipelineUseCase.commitCandidate(prep.candidate)
                    .shouldBeInstanceOf<CaptureIngestResult.Saved>()
                saved.summary.amountCents shouldBe 1200L
                layer.accountRepository.getByUid("a-restored").shouldNotBeNull().balanceCents shouldBe 98_800L

                // Also verify a subsequent bank notification works after failed restore!
                val processor = CaptureProcessor(
                    ledger = layer.capturePipelineUseCase,
                    tasks = layer.recognitionTaskPort,
                    feedback = NoOpFeedback,
                    client = OcrClient(
                        object : RecognitionBackend {
                            override suspend fun recognize(
                                image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                                livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                            ): RecognitionResult = error("unused")
                        },
                    ),
                    settingsProvider = ::testSettings,
                    runtimeScope = scope,
                    nowMs = { BASE_NOW_MS + 10_000L },
                    captureGeneration = coordinator::currentGeneration,
                    isCapturePaused = coordinator::isCapturePaused,
                )
                val notifyRes = processor.processBankNotification(
                    ParsedBankNotification(
                        packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                        cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                        amountCents = 800L, merchant = "农行新消费", occurredAtMs = BASE_NOW_MS + 10_000L,
                        timeExplicit = true, eventIdentity = "post-fail-bank", rawTitle = "农业银行",
                        rawBody = "您尾号4321支出8.00元",
                    ),
                )
                notifyRes.shouldBeInstanceOf<CaptureProcessOutcome.Finalized>()
                layer.transactionRepository.getAll() shouldHaveSize 2
            } finally {
                AddDraftStore.clear()
            }
        }
    }

    @Test
    fun `R05 notification baseline reset prevents pre-restore replay and overlay discardAllForRestore commits zero queued cards`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clockRef = AtomicReference<MutableClock?>(null)
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = { watcherRef.get()?.pauseAndDrainForRestore() },
            onRestoreSucceededNotifications = { floorMs -> watcherRef.get()?.resumeAfterRestoreSuccess(floorMs) },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = { clockRef.get()?.nowMillis() ?: BASE_NOW_MS },
        )
        withRealLayer(generationPort = coordinator) { context, scope, clock, _, _, layer ->
            clockRef.set(clock)
            val backupB = seedLedgerAndExportCleanBackup(layer, "恢复账户", 50_000L)

            val dumpOutput = AtomicReference("")
            val fakeShell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, dumpOutput.get(), "")
            }
            val ingested = CopyOnWriteArrayList<ParsedBankNotification>()
            val watcher = RootBankNotificationWatcher(
                settingsProvider = ::testSettings,
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested.add(parsed) },
                shell = fakeShell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            fun singleNotifDump(postTime: Long, creationTime: Long, body: String, id: Int = 100): String = """
                Notification List:
                  NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=$id tag=null key=0|$ABC_PKG|$id|null|10001)
                    mCreationTimeMs=$creationTime
                    postTime=$postTime
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String ($body)
                    }
            """.trimIndent()

            // 1. Pre-restore active notification #1 is seen before restore -> ingested once pre-restore.
            val preRestoreTs = clock.nowMillis()
            dumpOutput.set(singleNotifDump(preRestoreTs, preRestoreTs, "您尾号4321借记卡支出28.50元", id = 100))
            watcher.inspectPackageNotifications(ABC_PKG)
            ingested shouldHaveSize 1
            ingested.clear()

            // 2. Run full backup restore at T+10s -> advances restoreBaselineFloorMs = T+10s while preserving seen baseline.
            clock.advanceMs(10_000L)
            DataBackupImportActions.restoreBackup(data = layer, decoded = backupB, restoreCoordinator = coordinator)

            // 3. Same pre-restore notification #1 AND an unseen pre-restore notification #2 (postTime <= restoreFloor)
            //    MUST NOT replay into the newly restored ledger!
            watcher.inspectPackageNotifications(ABC_PKG)
            ingested.shouldBeEmpty()

            dumpOutput.set(singleNotifDump(preRestoreTs + 5_000L, preRestoreTs + 5_000L, "您尾号4321借记卡支出15.00元", id = 101))
            watcher.inspectPackageNotifications(ABC_PKG)
            ingested.shouldBeEmpty()

            // 4. Genuine new post-restore notification (postTime > restoreFloor) MUST book normally!
            clock.advanceMs(5_000L)
            val postRestoreTs = clock.nowMillis()
            dumpOutput.set(singleNotifDump(postRestoreTs, postRestoreTs, "您尾号4321借记卡支出42.00元", id = 102))
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 102, isCancel = false, isCancelAll = false, eventEpochMs = postRestoreTs))
            watcher.inspectPackageNotifications(ABC_PKG)
            ingested shouldHaveSize 1
            ingested.single().amountCents shouldBe 4200L
        }

        // 5. OverlayFeedbackController.discardAllForRestore() on Robolectric main thread commits ZERO queued cards!
        val baseContext: Context = ApplicationProvider.getApplicationContext()
        val overlayContext: Context = object : ContextWrapper(baseContext) {
            @Suppress("DEPRECATION")
            private val stubRes = object : Resources(baseContext.assets, baseContext.resources.displayMetrics, baseContext.resources.configuration) {
                override fun getString(id: Int): String = when (id) {
                    R.string.overlay_account_chip_format -> "%1\$s · %2\$s"
                    R.string.overlay_countdown_format -> "%d秒"
                    R.string.overlay_meta_preview_format -> "演示 · %1\$s"
                    R.string.overlay_meta_auto_format -> "自动 · %1\$s"
                    else -> runCatching { super.getString(id) }.getOrDefault("")
                }
                override fun getString(id: Int, vararg formatArgs: Any?): String = String.format(getString(id), *formatArgs)
                override fun getDrawable(id: Int, theme: Theme?): Drawable =
                    runCatching { super.getDrawable(id, theme) }.getOrNull() ?: ColorDrawable(Color.TRANSPARENT)
                @Deprecated("Deprecated in Java")
                override fun getDrawable(id: Int): Drawable = getDrawable(id, null)
            }
            override fun getApplicationContext(): Context = this
            override fun getResources(): Resources = stubRes
        }
        val overlayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            ShadowSettings.setCanDrawOverlays(true)
            val overlayController = OverlayFeedbackController(
                context = overlayContext,
                scope = overlayScope,
                liveUpdate = RecognitionLiveUpdate(overlayContext),
                themeModeProvider = { ThemeMode.LIGHT },
                feedbackStyleProvider = { FeedbackStyle.OVERLAY_ONLY },
                categoriesProvider = { emptyList() },
                accountsProvider = { emptyList() },
                onOpenFullEdit = { _, _ -> },
            )
            val commitCalls = AtomicInteger(0)
            val dismissCalls = AtomicInteger(0)
            val cand = PendingCaptureCandidate(
                eventKey = "ov-restore-1",
                capture = Capture(Source.OCR, ORIGIN_WECHAT, "支付成功\n¥10.00\n店A", BASE_NOW_MS),
                bill = ParsedBill(1000L, Direction.EXPENSE, "店A", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                ledgerId = 1L, type = TransactionKind.EXPENSE, amountCents = 1000L,
                categoryId = null, categoryName = "餐饮美食", accountId = null, accountName = "微信零钱",
                merchant = "店A", note = "", occurredAtMs = BASE_NOW_MS, timeExplicit = true,
                reviewState = TransactionReviewState.POSTED,
            )
            overlayController.showPendingOverlay(
                taskId = 1L, candidate = cand, countdownSec = 0,
                onCommit = { commitCalls.incrementAndGet() },
                onDismiss = { dismissCalls.incrementAndGet() },
            )
            overlayController.showPendingOverlay(
                taskId = 2L, candidate = cand.copy(eventKey = "ov-restore-2", amountCents = 2000L), countdownSec = 0,
                onCommit = { commitCalls.incrementAndGet() },
                onDismiss = { dismissCalls.incrementAndGet() },
            )
            ShadowLooper.idleMainLooper()
            overlayController.discardAllForRestore()
            ShadowLooper.idleMainLooper()
            commitCalls.get() shouldBe 0
            dismissCalls.get() shouldBe 0
        } finally {
            overlayScope.cancel()
        }
    }

    @Test
    fun `R05 Findings 1 and 4 bank notification arriving during failing restore including pre-beginPause window is re-scheduled and ingested after rollback`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val enteredBeforeWatcherPause = CompletableDeferred<Unit>()
        val proceedToWatcherPause = CompletableDeferred<Unit>()
        val enteredRestoreDb = CompletableDeferred<Unit>()
        val failRestoreDb = CompletableDeferred<Unit>()

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                // Window #4: coordinator.isCapturePaused() is ALREADY true, but watcher.pauseAndDrainForRestore() hasn't run yet!
                enteredBeforeWatcherPause.complete(Unit)
                proceedToWatcherPause.await()
                watcherRef.get()?.pauseAndDrainForRestore()
            },
            onRestoreSucceededNotifications = { floorMs -> watcherRef.get()?.resumeAfterRestoreSuccess(floorMs) },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
        )
        withRealLayer(generationPort = coordinator) { _, scope, clock, _, _, layer ->
            seedLedgerAndExportCleanBackup(layer, "原账户", 50_000L)
            val ingested = CopyOnWriteArrayList<ParsedBankNotification>()
            val ts = clock.nowMillis()
            val cmbPkg = "cmb.pb"
            val fakeShell2 = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    val text = if (command.contains(cmbPkg)) {
                        """
                        Notification List:
                          NotificationRecord(0x0002: pkg=$cmbPkg user=UserHandle{0} id=202 tag=null key=0|$cmbPkg|202|null|10002)
                            mCreationTimeMs=$ts
                            postTime=$ts
                            extras={
                              android.title=String (招商银行)
                              android.text=String (您尾号1234借记卡消费18.00元)
                            }
                        """.trimIndent()
                    } else {
                        """
                        Notification List:
                          NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=201 tag=null key=0|$ABC_PKG|201|null|10001)
                            mCreationTimeMs=$ts
                            postTime=$ts
                            extras={
                              android.title=String (中国农业银行)
                              android.text=String (您尾号4321借记卡支出36.80元)
                            }
                        """.trimIndent()
                    }
                    return RootCommandResult(0, text, "")
                }
            }
            val watcher2 = RootBankNotificationWatcher(
                settingsProvider = ::testSettings,
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, _ -> ingested.add(parsed) },
                shell = fakeShell2,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher2)

            // Launch a failing restore in background
            val failingRestore = scope.async(Dispatchers.IO) {
                shouldThrow<IllegalStateException> {
                    coordinator.runFencedRestore(
                        restoreDb = {
                            enteredRestoreDb.complete(Unit)
                            failRestoreDb.await()
                            throw IllegalStateException("synthetic restore failure")
                        },
                    )
                }
            }

            // Finding #4 (isolated on ABC_PKG): fire ONLY while coordinator.isCapturePaused()==true BEFORE watcher.beginPause()!
            enteredBeforeWatcherPause.await()
            coordinator.isCapturePaused().shouldBeTrue()
            watcher2.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 201, isCancel = false, isCancelAll = false, eventEpochMs = ts))
            proceedToWatcherPause.complete(Unit)

            // Finding #1 (isolated on cmb.pb): fire after watcher.beginPause() while restoreDb is active, then fail restore!
            enteredRestoreDb.await()
            watcher2.onNotificationEvent(RootNotificationEvent(0, cmbPkg, 202, isCancel = false, isCancelAll = false, eventEpochMs = ts))
            failRestoreDb.complete(Unit)
            failingRestore.await()
            coordinator.isCapturePaused().shouldBeFalse()

            // After rollback, BOTH ABC_PKG (Finding #4) and cmb.pb (Finding #1) MUST be re-scheduled & ingested!
            withTimeout(3_000L) {
                while (ingested.size < 2) delay(15L)
            }
            ingested.map { it.amountCents }.sorted() shouldBe listOf(1800L, 3680L)
        }
    }

    @Test
    fun `R05 Finding 2 stale DeferredOverlayFollowUp replay and dismiss preserve captureGeneration and write zero rows to restored ledger`() {
        val coordinator = RestoreCaptureCoordinator()
        withRealLayer(generationPort = coordinator) { _, scope, _, _, _, layer ->
            val backupB = seedLedgerAndExportCleanBackup(layer, "恢复账户F2", 70_000L)
            val preRestoreGen = coordinator.currentGeneration()

            val dedup = PendingOverlayDedupCoordinator()
            val processor = CaptureProcessor(
                ledger = layer.capturePipelineUseCase,
                tasks = layer.recognitionTaskPort,
                feedback = NoOpFeedback,
                client = OcrClient(
                    object : RecognitionBackend {
                        override suspend fun recognize(
                            image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                            livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                        ): RecognitionResult = error("unused")
                    },
                ),
                settingsProvider = ::testSettings,
                runtimeScope = scope,
                nowMs = { BASE_NOW_MS },
                pendingOverlayDedup = dedup,
                captureGeneration = coordinator::currentGeneration,
                isCapturePaused = coordinator::isCapturePaused,
            )

            // Simulate a follow-up that was attached at preRestoreGen (e.g. during full-edit or overlay countdown)
            val staleFollowUp = DeferredOverlayFollowUp(
                taskId = null,
                capture = Capture(Source.NOTIFICATION, "bank_notify:abc", "您尾号4321借记卡支出22.00元", BASE_NOW_MS),
                bill = ParsedBill(2200L, Direction.EXPENSE, "农业银行消费", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                eventKey = "stale-fu-ev-f2",
                requireReview = false,
                decisionMeta = "{}",
            )
            // Also verify capture-attached path via pendingOverlayDedup directly:
            val preCand = layer.capturePipelineUseCase.prepareCandidate(
                capture = Capture(Source.OCR, ORIGIN_WECHAT, "支付成功\n¥22.00\n旧咖啡", BASE_NOW_MS),
                bill = ParsedBill(2200L, Direction.EXPENSE, "旧咖啡", "餐饮美食", BASE_NOW_MS, null, true, "ok", true),
                eventKey = "stale-orig-f2",
                requireReview = false,
                expectedGeneration = preRestoreGen,
            ).shouldBeInstanceOf<CapturePrepOutcome.Ready>().candidate
            val tok = dedup.claimHandoffDirectly(preCand, BASE_NOW_MS)
            // Attach incoming bank notification while full edit is active (overlay disabled -> tryAttachToPending in processor!)
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                    cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2200L, merchant = "农业银行消费", occurredAtMs = BASE_NOW_MS,
                    timeExplicit = true, eventIdentity = "stale-attached-f2", rawTitle = "农业银行",
                    rawBody = "您尾号4321支出22.00元",
                ),
                expectedGeneration = preRestoreGen,
            ).shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
            val attachedFollowUps = dedup.finishFullEditCommitted(tok, BASE_NOW_MS)
            attachedFollowUps shouldHaveSize 1

            // Now full backup restore runs, bumping generation (1 -> 2).
            DataBackupImportActions.restoreBackup(data = layer, decoded = backupB, restoreCoordinator = coordinator)

            // Replaying the attached pre-restore follow-up MUST be skipped (NOT re-stamped with post-restore gen 2!)
            val replayOutcome = processor.replayDeferredFollowUp(attachedFollowUps.single(), parentSaved = true, allowAttach = false)
            replayOutcome.shouldBeInstanceOf<CaptureProcessOutcome.Skipped>().reason shouldBe CaptureGenerationPort.RESTORE_FENCE_MESSAGE

            // Dismissing the attached pre-restore follow-up MUST NOT pollute capture_events in the restored DB!
            dedup.settleAfterDismissOrHandoff(
                followUps = attachedFollowUps,
                dismissedByUser = true,
                ledger = layer.capturePipelineUseCase,
                tasks = layer.recognitionTaskPort,
                onReplayIndependent = {},
            )

            // Restored DB MUST have 0 transactions, 0 capture_events, 0 recognition_tasks, and untouched balance!
            layer.transactionRepository.getAll().shouldBeEmpty()
            layer.accountRepository.getByUid("a-restored").shouldNotBeNull().balanceCents shouldBe 70_000L
            layer.captureEventRepository.exists("stale-attached-f2").shouldBeFalse()
            layer.captureEventRepository.exists(staleFollowUp.eventKey!!).shouldBeFalse()
            layer.recognitionTaskPort.getRecent(10).shouldBeEmpty()
        }
    }

    @Test
    fun `R05 Finding 3 refund prep side-effect writes check captureGeneration inside DB transaction`() {
        val generation = AtomicLong(1L)
        val genPort = object : CaptureGenerationPort {
            override fun currentGeneration(): Long = generation.get()
        }
        withRealLayer(generationPort = genPort) { _, _, _, _, _, layer ->
            seedLedgerAndExportCleanBackup(layer, "农业银行 4321", 50_000L)
            val ledgerId = layer.ledgerRepository.getDefault().shouldNotBeNull().id
            val accId = layer.accountRepository.getByUid("a-restored").shouldNotBeNull().id
            val catId = layer.categoryRepository.getAll().first().id

            // Seed original JD expense + existing JD refund so an incoming bank refund hits NotificationRefundMatchResult.Duplicate
            val orig = layer.commitTransactionUseCase.add(
                TransactionDraft(
                    ledgerId = ledgerId, type = TransactionKind.EXPENSE, amountCents = 5_000L,
                    categoryId = catId, accountId = accId, merchant = "京东自营",
                    occurredAtMs = BASE_NOW_MS - 60_000L, source = TransactionSource.OCR,
                    origin = "payment_auto:${PaymentApps.JD}",
                ),
            )
            val existingRefund = layer.commitTransactionUseCase.add(
                TransactionDraft(
                    ledgerId = ledgerId, type = TransactionKind.REFUND, amountCents = 5_000L,
                    categoryId = catId, accountId = accId, refundOfId = orig.id, merchant = "京东自营",
                    occurredAtMs = BASE_NOW_MS - 1_000L, source = TransactionSource.NOTIFICATION,
                    origin = "bank_notify:jd",
                ),
            )

            // Bump generation right when getRecent is read (simulating restore completing mid-prepareRefundCandidate before its side-effect write!)
            val txRepoSpy = object : com.evenau25.qingjian.domain.port.TransactionRepositoryPort by layer.transactionRepository {
                override suspend fun getRecent(sinceMs: Long, limit: Int): List<com.evenau25.qingjian.domain.model.Transaction> {
                    val res = layer.transactionRepository.getRecent(sinceMs, limit)
                    generation.set(2L) // Restore advanced generation mid-prepare!
                    return res
                }
            }
            val pipeline = com.evenau25.qingjian.domain.usecase.CapturePipelineUseCase(
                txRunner = layer.txRunner,
                ledgerRepo = layer.ledgerRepository,
                accountRepo = layer.accountRepository,
                categoryRepo = layer.categoryRepository,
                channelDefaultRepo = layer.channelDefaultRepository,
                txRepo = txRepoSpy,
                identityRepo = layer.identityRepository,
                captureEventRepo = layer.captureEventRepository,
                commitTransaction = layer.commitTransactionUseCase,
                clock = layer.clock,
                captureGenerationPort = genPort,
            )

            val bankRefundOutcome = pipeline.prepareCandidate(
                capture = Capture(Source.NOTIFICATION, "bank_notify:abc", "您尾号4321退货入账50.00元", BASE_NOW_MS),
                bill = ParsedBill(
                    amountCents = 5_000L, direction = Direction.INCOME, merchant = "农行退款",
                    category = "餐饮美食", occurredAt = BASE_NOW_MS, transactionId = null,
                    reliable = true, reason = "ok", timeExplicit = true,
                    refund = RefundInfo(
                        provider = "bank_abc", originalAmountCents = 5_000L, refundedCents = 5_000L,
                        mode = "single", refundId = null,
                    ),
                ),
                eventKey = "stale-bank-refund-f3",
                requireReview = false,
                expectedGeneration = 1L,
            )
            // MUST abort with RESTORE_FENCE_MESSAGE and write ZERO BANK_CONFIRMED_IDENTITY or capture_events!
            bankRefundOutcome.shouldBeInstanceOf<CapturePrepOutcome.Skipped>().reason shouldBe CaptureGenerationPort.RESTORE_FENCE_MESSAGE
            layer.identityRepository.getByTransactionId(existingRefund.id)
                .none { it.scope == TransactionIdentities.BANK_CONFIRMED_SCOPE }.shouldBeTrue()
            layer.captureEventRepository.exists("stale-bank-refund-f3").shouldBeFalse()
        }
    }
}

/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.capture

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.data.repo.TaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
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
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Round-3 P0 regression tests for R05 findings F01, F02, and F03 using real Room SQLite,
 * real `RestoreCaptureCoordinator`, `RootBankNotificationWatcher`, `CaptureProcessor`,
 * `PendingOverlayDedupCoordinator`, `PaymentRecognitionQueue`, and `RoomRecognitionTaskPort`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupRestoreR3RegressionTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_NOW_MS = 1_786_500_000_000L
        const val ORIGIN_WECHAT = "payment_auto:${PaymentApps.WECHAT}"
        const val ABC_PKG = "com.android.bankabc"
        const val CMB_PKG = "cmb.pb"
        const val PARTIAL_SUCCESS_TEXT = "恢复已完成，但部分后续清理未完成（建议重试或检查配置）"
    }

    private class FaultableDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(emptyPreferences())
        @Volatile var onUpdateData: (suspend () -> Unit)? = null
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                onUpdateData?.invoke()
                val updated = transform(state.value)
                state.value = updated
                updated
            }
    }

    private class FaultableClock(initialMs: Long = BASE_NOW_MS) : ClockPort {
        private val now = AtomicLong(initialMs)
        @Volatile var onZoneId: (() -> Unit)? = null
        override fun nowMillis(): Long = now.get()
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(now.get()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId {
            onZoneId?.invoke()
            return ZoneId.of("Asia/Shanghai")
        }
        override fun elapsedRealtimeMs(): Long = 10_000L
        fun advanceMs(delta: Long) { now.addAndGet(delta) }
    }

    private data class ShownOverlayCard(
        val taskId: Long,
        val candidate: PendingCaptureCandidate,
        val countdownSec: Int,
        val onCommit: (CaptureUserOverrides?) -> Unit,
        val onDismiss: () -> Unit,
        val onProgrammaticDismiss: () -> Unit,
        val onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
    )

    private class RecordingOverlayFeedback : CaptureFeedbackPort {
        val visibleCards = CopyOnWriteArrayList<ShownOverlayCard>()
        val allShownHistory = CopyOnWriteArrayList<ShownOverlayCard>()
        val notices = CopyOnWriteArrayList<String>()

        override fun showLoading(taskId: Long, message: String) = Unit

        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) {
            showPendingOverlayWithFullEdit(
                taskId = taskId,
                candidate = candidate,
                countdownSec = countdownSec,
                onCommit = onCommit,
                onDismiss = onDismiss,
                onProgrammaticDismiss = onHandoffToFullEdit,
                onRequestFullEdit = { onHandoffToFullEdit() },
            )
        }

        override fun showPendingOverlayWithFullEdit(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onProgrammaticDismiss: () -> Unit,
            onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
        ) {
            val card = ShownOverlayCard(
                taskId = taskId,
                candidate = candidate,
                countdownSec = countdownSec,
                onCommit = onCommit,
                onDismiss = onDismiss,
                onProgrammaticDismiss = onProgrammaticDismiss,
                onRequestFullEdit = onRequestFullEdit,
            )
            visibleCards.add(card)
            allShownHistory.add(card)
        }

        fun suspendVisibleOnly() {
            visibleCards.clear()
        }

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit
        override fun showTerminalNotice(message: String) { notices.add(message) }
        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private fun testSettings(overlayEnabled: Boolean = false, countdownSec: Int = 0): CaptureSettingsSnapshot =
        CaptureSettingsSnapshot(
            autoBookkeepingEnabled = true,
            enabledPaymentApps = PaymentApps.allPackageNames,
            bankNotifyEnabled = true,
            overlayEnabled = overlayEnabled,
            overlayCountdownSec = countdownSec,
        )

    private fun singleNotifDump(
        pkg: String,
        id: Int,
        postTime: Long,
        creationTime: Long = postTime,
        title: String,
        body: String,
    ): String = """
        Notification List:
          NotificationRecord(0x0001: pkg=$pkg user=UserHandle{0} id=$id tag=null key=0|$pkg|$id|null|10001)
            mCreationTimeMs=$creationTime
            postTime=$postTime
            extras={
              android.title=String ($title)
              android.text=String ($body)
            }
    """.trimIndent()

    private fun withRealLayer(
        generationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
        dataStore: FaultableDataStore = FaultableDataStore(),
        clock: FaultableClock = FaultableClock(),
        runContext: kotlin.coroutines.CoroutineContext = Dispatchers.Default,
        storageFactory: (FileTaskImageStorage) -> TaskImageStorage = { it },
        block: suspend (
            scope: CoroutineScope,
            clock: FaultableClock,
            dataStore: FaultableDataStore,
            fileStorage: FileTaskImageStorage,
            layer: QingJianDataLayer,
        ) -> Unit,
    ) {
        LocalOcrResultCache.clear()
        AddDraftStore.clear()
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_r05_r3_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "r05_r3_imgs_$seq").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = scope)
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
            runBlocking(runContext) {
                prefsRepo.awaitLoaded()
                block(scope, clock, dataStore, fileStorage, layer)
            }
        } finally {
            scope.cancel()
            LocalOcrResultCache.clear()
            AddDraftStore.clear()
            db.close()
            context.deleteDatabase(dbName)
            cacheDir.deleteRecursively()
        }
    }

    /**
     * Seeds a clean ledger with 2 expenses totaling 20,000 cents and final ABC balance of 100,000 cents
     * (initial 120,000 - 12,000 - 8,000 = 100,000), matching Codex Round 3 F01–F03 baseline.
     */
    private suspend fun seedTwoTxnLedgerAndExportBackup(layer: QingJianDataLayer): DecodedBackup {
        val ledgerId = layer.ledgerRepository.upsert(
            Ledger(uid = "l-backup", name = "备份账本", isDefault = true, createdAtMs = BASE_NOW_MS - 100_000L),
        )
        val foodCatId = layer.categoryRepository.upsert(
            Category(uid = "c-food", name = "餐饮美食", direction = Direction.EXPENSE, isSystem = true),
        )
        layer.categoryRepository.upsert(
            Category(uid = "c-other", name = "其他", direction = Direction.EXPENSE, isSystem = true),
        )
        val abcAccId = layer.accountRepository.upsert(
            Account(
                uid = "a-abc",
                name = "农业银行 4321",
                nameNormalized = normalizeAccountName("农业银行 4321"),
                accountType = AccountType.ASSET,
                initialBalanceCents = 120_000L,
                balanceCents = 120_000L,
                createdAtMs = BASE_NOW_MS - 100_000L,
                updatedAtMs = BASE_NOW_MS - 100_000L,
            ),
        )
        val cmbAccId = layer.accountRepository.upsert(
            Account(
                uid = "a-cmb",
                name = "招商银行 1234",
                nameNormalized = normalizeAccountName("招商银行 1234"),
                accountType = AccountType.ASSET,
                initialBalanceCents = 50_000L,
                balanceCents = 50_000L,
                createdAtMs = BASE_NOW_MS - 100_000L,
                updatedAtMs = BASE_NOW_MS - 100_000L,
            ),
        )
        layer.channelDefaultRepository.setChannelDefault("abc", abcAccId)
        layer.channelDefaultRepository.setChannelDefault("cmb", cmbAccId)
        layer.channelDefaultRepository.setChannelDefault("wechat", abcAccId)
        layer.channelDefaultRepository.setChannelDefault("default", abcAccId)

        layer.commitTransactionUseCase.add(
            TransactionDraft(
                ledgerId = ledgerId, type = TransactionKind.EXPENSE, amountCents = 12_000L,
                categoryId = foodCatId, accountId = abcAccId, merchant = "午餐一",
                occurredAtMs = BASE_NOW_MS - 60_000L,
            ),
        )
        layer.commitTransactionUseCase.add(
            TransactionDraft(
                ledgerId = ledgerId, type = TransactionKind.EXPENSE, amountCents = 8_000L,
                categoryId = foodCatId, accountId = abcAccId, merchant = "晚餐二",
                occurredAtMs = BASE_NOW_MS - 30_000L,
            ),
        )
        layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
        layer.transactionRepository.getAll() shouldHaveSize 2
        val json = layer.backupRestoreUseCase.exportJson("1.3.0")
        return PlainBackupCodec.decode(json)
    }

    private fun buildProcessor(
        layer: QingJianDataLayer,
        scope: CoroutineScope,
        clock: FaultableClock,
        coordinator: RestoreCaptureCoordinator,
        feedback: CaptureFeedbackPort,
        dedup: PendingOverlayDedupCoordinator,
        settings: () -> CaptureSettingsSnapshot,
        ocrBackend: RecognitionBackend = object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
            ): RecognitionResult = error("unused")
        },
    ): CaptureProcessor = CaptureProcessor(
        ledger = layer.capturePipelineUseCase,
        tasks = layer.recognitionTaskPort,
        feedback = feedback,
        client = OcrClient(ocrBackend),
        settingsProvider = settings,
        runtimeScope = scope,
        nowMs = clock::nowMillis,
        pendingOverlayDedup = dedup,
        captureGeneration = coordinator::currentGeneration,
        isCapturePaused = coordinator::isCapturePaused,
        onTrackSettlementJob = coordinator::trackSettlementJob,
    )

    // ============================================================================================
    // F01: DB committed + post-commit cleanup throws OR cancels MUST NOT rollback-rescan old notifs
    // ============================================================================================

    private enum class F01FaultSite { PREF_REMAP, IMAGE_PURGE, ALARM_RESCHEDULE }
    private enum class F01FaultKind { EXCEPTION, CANCELLATION }

    private fun runF01Scenario(site: F01FaultSite, kind: F01FaultKind) {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val dataStore = FaultableDataStore()
        val restoreJobRef = AtomicReference<Job?>(null)
        val failedNotifCalls = AtomicInteger(0)
        val succeededNotifCalls = AtomicInteger(0)
        val injectFaultArmed = AtomicBoolean(false)
        val dumpText = AtomicReference("")
        val oldNotifTs = BASE_NOW_MS - 200L

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                // Simulate an old pre-restore notification arriving/lingering during restore pause (T - 200ms).
                watcherRef.get()?.onNotificationEvent(
                    RootNotificationEvent(0, ABC_PKG, 205, eventEpochMs = oldNotifTs),
                )
            },
            onRestoreSucceededNotifications = { floorMs ->
                succeededNotifCalls.incrementAndGet()
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = {
                failedNotifCalls.incrementAndGet()
                watcherRef.get()?.resumeAfterRestoreFailure()
            },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(
            generationPort = coordinator,
            dataStore = dataStore,
            clock = clock,
            storageFactory = { delegate ->
                object : TaskImageStorage by delegate {
                    override fun purgeExcept(keepTaskIds: Set<Long>) {
                        if (site == F01FaultSite.IMAGE_PURGE && injectFaultArmed.get()) {
                            if (kind == F01FaultKind.EXCEPTION) {
                                throw IOException("synthetic image purge I/O failure")
                            } else {
                                restoreJobRef.get()?.cancel(CancellationException("cancelled during image purge"))
                                throw CancellationException("cancelled during image purge")
                            }
                        }
                        delegate.purgeExcept(keepTaskIds)
                    }
                }
            },
        ) { scope, _, _, _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            // Ensure activeLedgerId differs from restored ledger ID so remapLedgerPreferencesAfterRestore writes DataStore!
            layer.preferencesRepository.setActiveLedgerId(999L)
            AddDraftStore.save(
                SavedAddDraft(
                    kind = TransactionKind.EXPENSE, amountCents = 500L, categoryId = null,
                    accountId = null, toAccountId = null, ledgerId = null, refundOfId = null,
                    merchant = "旧草稿", note = "", occurredAtMs = oldNotifTs,
                ),
            )

            dumpText.set(
                singleNotifDump(
                    pkg = ABC_PKG,
                    id = 205,
                    postTime = oldNotifTs,
                    title = "中国农业银行",
                    body = "您尾号4321借记卡支出28.50元",
                ),
            )
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val fakeShell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, dumpText.get(), "")
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = fakeShell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            if (site == F01FaultSite.PREF_REMAP) {
                dataStore.onUpdateData = {
                    if (injectFaultArmed.get()) {
                        if (kind == F01FaultKind.EXCEPTION) {
                            throw IOException("synthetic datastore preference remap error")
                        } else {
                            restoreJobRef.get()?.cancel(CancellationException("cancelled during pref remap"))
                            throw CancellationException("cancelled during pref remap")
                        }
                    }
                }
            }
            if (site == F01FaultSite.ALARM_RESCHEDULE) {
                clock.onZoneId = {
                    if (injectFaultArmed.get()) {
                        if (kind == F01FaultKind.EXCEPTION) {
                            throw SecurityException("synthetic alarm reschedule failure")
                        } else {
                            restoreJobRef.get()?.cancel(CancellationException("cancelled during alarm reschedule"))
                        }
                    }
                }
            }

            injectFaultArmed.set(true)
            var resultMessage: String? = null
            var caughtCancellation: CancellationException? = null
            val partialNotices = CopyOnWriteArrayList<String>()
            val job = scope.launch(Dispatchers.IO) {
                try {
                    resultMessage = DataBackupImportActions.restoreBackup(
                        data = layer,
                        decoded = backup,
                        restoreCoordinator = coordinator,
                        onPartialCleanupNotice = { partialNotices.add(it) },
                    )
                } catch (ce: CancellationException) {
                    caughtCancellation = ce
                    throw ce
                }
            }
            restoreJobRef.set(job)
            job.join()

            // Give any errantly scheduled rollback notification scan plenty of time to execute if buggy!
            delay(250L)
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            // 1. Fence MUST be released, rollback rescan MUST NOT have fired, new-ledger isolation MUST have run!
            coordinator.isCapturePaused().shouldBeFalse()
            failedNotifCalls.get() shouldBe 0
            succeededNotifCalls.get() shouldBe 1

            // 2. Partial-success feedback surfaced on BOTH exception and cancellation; CancellationException not swallowed.
            partialNotices.shouldHaveSize(1)
            partialNotices.single() shouldContain PARTIAL_SUCCESS_TEXT
            if (kind == F01FaultKind.EXCEPTION) {
                val msg = resultMessage.shouldNotBeNull()
                msg shouldContain PARTIAL_SUCCESS_TEXT
                msg shouldNotContain "恢复失败"
            } else {
                caughtCancellation.shouldNotBeNull()
            }
            AddDraftStore.peek().shouldBeNull()

            // 3. New ledger MUST keep EXACT 2 txns & 100,000 cents balance (0 old notification writes!).
            layer.transactionRepository.getAll() shouldHaveSize 2
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L

            // 4. Subsequent new debit strictly AFTER restore floor MUST post exactly 1 time!
            injectFaultArmed.set(false)
            clock.advanceMs(500L)
            val newDebitTs = clock.nowMillis()
            dumpText.set(
                singleNotifDump(
                    pkg = ABC_PKG,
                    id = 209,
                    postTime = newDebitTs,
                    title = "中国农业银行",
                    body = "您尾号4321借记卡支出36.00元",
                ),
            )
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 209, eventEpochMs = newDebitTs))
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(20L)
            }
            // Active rescan must NOT double-post!
            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 96_400L
        }
    }

    @Test
    fun `F01 pref remap exception keeps 2 txns 100000 cents, 0 old notif writes, partial-success message, and books next debit once`() =
        runF01Scenario(F01FaultSite.PREF_REMAP, F01FaultKind.EXCEPTION)

    @Test
    fun `F01 pref remap cancellation keeps 2 txns 100000 cents, 0 old notif writes, and books next debit once`() =
        runF01Scenario(F01FaultSite.PREF_REMAP, F01FaultKind.CANCELLATION)

    @Test
    fun `F01 image purge exception keeps 2 txns 100000 cents, 0 old notif writes, partial-success message, and books next debit once`() =
        runF01Scenario(F01FaultSite.IMAGE_PURGE, F01FaultKind.EXCEPTION)

    @Test
    fun `F01 image purge cancellation keeps 2 txns 100000 cents, 0 old notif writes, and books next debit once`() =
        runF01Scenario(F01FaultSite.IMAGE_PURGE, F01FaultKind.CANCELLATION)

    @Test
    fun `F01 alarm reschedule exception keeps 2 txns 100000 cents, 0 old notif writes, partial-success message, and books next debit once`() =
        runF01Scenario(F01FaultSite.ALARM_RESCHEDULE, F01FaultKind.EXCEPTION)

    @Test
    fun `F01 alarm reschedule cancellation keeps 2 txns 100000 cents, 0 old notif writes, and books next debit once`() =
        runF01Scenario(F01FaultSite.ALARM_RESCHEDULE, F01FaultKind.CANCELLATION)

    @Test
    fun `F01 cancellation right as restoreDb returns across withContext still records dbCommitted and never triggers rollback rescan`() {
        val succeededCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val coordinator = RestoreCaptureCoordinator(
            onRestoreSucceededNotifications = { succeededCount.incrementAndGet() },
            onRestoreFailedNotifications = { failedCount.incrementAndGet() },
        )
        runBlocking(Dispatchers.Default) {
            val jobRef = AtomicReference<Job?>(null)
            val job = launch(Dispatchers.Default) {
                coordinator.runFencedRestore(
                    restoreDb = {
                        // Simulates Room `withTransaction` (`withContext`) committing SQLite and parent job
                        // getting cancelled before `withContext` resumes back to caller!
                        withContext(Dispatchers.IO) {
                            jobRef.get()?.cancel(CancellationException("cancelled right at DB commit return"))
                            "committed"
                        }
                    },
                )
            }
            jobRef.set(job)
            job.join()

            coordinator.isCapturePaused().shouldBeFalse()
            succeededCount.get() shouldBe 1
            failedCount.get() shouldBe 0
        }
    }

    // ============================================================================================
    // F02: Restore success baseline seeding MUST NOT swallow new debits after boundary T
    // ============================================================================================

    @Test
    fun `F02 Timing A new debit at T+100ms present BEFORE same-package seeding snapshot posts once and old line posts zero times`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val seedingEntered = CompletableDeferred<Unit>()
        val releaseSeeding = CompletableDeferred<Unit>()
        val armSeedingBarrier = AtomicBoolean(false)
        val oldTs = BASE_NOW_MS - 200L
        val boundaryT = BASE_NOW_MS
        val newTs = boundaryT + 100L
        val dumpText = AtomicReference(
            singleNotifDump(ABC_PKG, 205, oldTs, title = "中国农业银行", body = "您尾号4321借记卡支出15.00元"),
        )

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                // Pre-restore event marks ABC_PKG dirty during restore pause.
                watcherRef.get()?.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 205, eventEpochMs = oldTs))
            },
            onRestoreSucceededNotifications = { floorMs ->
                armSeedingBarrier.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    if (armSeedingBarrier.compareAndSet(true, false)) {
                        seedingEntered.complete(Unit)
                        releaseSeeding.await()
                    }
                    return RootCommandResult(0, dumpText.get(), "")
                }
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = shell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { seedingEntered.await() }

            // Timing (a): Inject independent T+100ms debit 202 into the shade BEFORE same-package seeding snapshot returns!
            clock.advanceMs(100L)
            dumpText.set(
                """
                Notification List:
                  NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=205 tag=null key=0|$ABC_PKG|205|null|10001)
                    mCreationTimeMs=$oldTs
                    postTime=$oldTs
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String (您尾号4321借记卡支出15.00元)
                    }
                  NotificationRecord(0x0002: pkg=$ABC_PKG user=UserHandle{0} id=202 tag=null key=0|$ABC_PKG|202|null|10001)
                    mCreationTimeMs=$newTs
                    postTime=$newTs
                    extras={
                      android.title=String (中国农业银行)
                      android.text=String (您尾号4321借记卡支出28.50元)
                    }
                """.trimIndent(),
            )
            releaseSeeding.complete(Unit)
            restoreJob.await()

            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(20L)
            }
            // Active rescan must produce 0 duplicates and old line 205 (15.00) must post 0 times!
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            val txs = layer.transactionRepository.getAll()
            txs shouldHaveSize 3
            txs.count { it.amountCents == 1500L } shouldBe 0
            txs.count { it.amountCents == 2850L } shouldBe 1
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `F02 Timing B new debit at T+100ms arriving AFTER same-package seeding snapshot posts once with zero duplicates on rescan`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val abcSeededCmbBlocked = CompletableDeferred<Unit>()
        val releaseCmbSeeding = CompletableDeferred<Unit>()
        val seedingPhase = AtomicBoolean(false)
        val oldTs = BASE_NOW_MS - 200L
        val newTs = BASE_NOW_MS + 100L
        val abcDump = AtomicReference(
            singleNotifDump(ABC_PKG, 205, oldTs, title = "中国农业银行", body = "您尾号4321借记卡支出15.00元"),
        )
        val cmbDump = AtomicReference(
            singleNotifDump(CMB_PKG, 305, oldTs, title = "招商银行", body = "您尾号1234借记卡消费11.00元"),
        )

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                // ABC_PKG first, CMB_PKG second in LinkedHashSet order!
                watcherRef.get()?.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 205, eventEpochMs = oldTs))
                watcherRef.get()?.onNotificationEvent(RootNotificationEvent(0, CMB_PKG, 305, eventEpochMs = oldTs))
            },
            onRestoreSucceededNotifications = { floorMs ->
                seedingPhase.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    if (command.contains(CMB_PKG)) {
                        if (seedingPhase.compareAndSet(true, false)) {
                            // ABC_PKG snapshot already finished! Pause right here inside CMB_PKG seeding.
                            abcSeededCmbBlocked.complete(Unit)
                            releaseCmbSeeding.await()
                        }
                        return RootCommandResult(0, cmbDump.get(), "")
                    }
                    return RootCommandResult(0, abcDump.get(), "")
                }
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = shell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { abcSeededCmbBlocked.await() }

            // Timing (b): ABC_PKG seeding snapshot ALREADY completed; now ABC_PKG receives new debit 202 at T+100ms!
            clock.advanceMs(100L)
            abcDump.set(
                singleNotifDump(ABC_PKG, 202, newTs, title = "中国农业银行", body = "您尾号4321借记卡支出28.50元"),
            )
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 202, eventEpochMs = newTs))
            releaseCmbSeeding.complete(Unit)
            restoreJob.await()

            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(20L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            watcher.inspectPackageNotifications(CMB_PKG)
            delay(100L)

            val txs = layer.transactionRepository.getAll()
            txs shouldHaveSize 3
            txs.count { it.amountCents == 1500L } shouldBe 0
            txs.count { it.amountCents == 1100L } shouldBe 0
            txs.count { it.amountCents == 2850L } shouldBe 1
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `F02 Timing C new debit for another package arriving DURING seeding posts once with zero duplicates on rescan`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val cmbSeedingBlocked = CompletableDeferred<Unit>()
        val releaseCmbSeeding = CompletableDeferred<Unit>()
        val seedingPhase = AtomicBoolean(false)
        val oldTs = BASE_NOW_MS - 200L
        val newTs = BASE_NOW_MS + 100L
        val cmbDump = AtomicReference(
            singleNotifDump(CMB_PKG, 305, oldTs, title = "招商银行", body = "您尾号1234借记卡消费11.00元"),
        )
        val abcDump = AtomicReference("")

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                // ONLY CMB_PKG was dirty during restore pause; ABC_PKG was NOT dirty yet!
                watcherRef.get()?.onNotificationEvent(RootNotificationEvent(0, CMB_PKG, 305, eventEpochMs = oldTs))
            },
            onRestoreSucceededNotifications = { floorMs ->
                seedingPhase.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    if (command.contains(CMB_PKG)) {
                        if (seedingPhase.compareAndSet(true, false)) {
                            cmbSeedingBlocked.complete(Unit)
                            releaseCmbSeeding.await()
                        }
                        return RootCommandResult(0, cmbDump.get(), "")
                    }
                    return RootCommandResult(0, abcDump.get(), "")
                }
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = shell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { cmbSeedingBlocked.await() }

            // Timing (c): While CMB_PKG is seeding, ABC_PKG receives brand-new debit 202 at T+100ms!
            clock.advanceMs(100L)
            abcDump.set(
                singleNotifDump(ABC_PKG, 202, newTs, title = "中国农业银行", body = "您尾号4321借记卡支出28.50元"),
            )
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 202, eventEpochMs = newTs))
            releaseCmbSeeding.complete(Unit)
            restoreJob.await()

            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(20L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            watcher.inspectPackageNotifications(CMB_PKG)
            delay(100L)

            val txs = layer.transactionRepository.getAll()
            txs shouldHaveSize 3
            txs.count { it.amountCents == 1100L } shouldBe 0
            txs.count { it.amountCents == 2850L } shouldBe 1
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    // ============================================================================================
    // F03: True rollback MUST NOT drop debouncing/scanning notifications, pending cards/attachments,
    //      or interrupted screenshot tasks (RECOGNIZING / PENDING_OVERLAY)
    // ============================================================================================

    @Test
    fun `F03 Timing 1 notification in 280ms debounce before failing restore is preserved and booked once after rollback`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = { watcherRef.get()?.pauseAndDrainForRestore() },
            onRestoreSucceededNotifications = { floorMs -> watcherRef.get()?.resumeAfterRestoreSuccess(floorMs) },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val ts = clock.nowMillis()
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(
                        0,
                        singleNotifDump(ABC_PKG, 401, ts, title = "中国农业银行", body = "您尾号4321借记卡支出28.50元"),
                        "",
                    )
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = shell,
                nowWallMs = clock::nowMillis,
                debounceMs = 280L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            // Fire bank notification -> sits inside 280ms debounce window.
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 401, eventEpochMs = ts))
            delay(50L)
            layer.transactionRepository.getAll() shouldHaveSize 2

            // Restore starts during debounce and rolls back before DB commit!
            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic pre-commit rollback") },
                )
            }

            // After rollback, debouncing notification MUST automatically rescan & book once!
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(25L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `F03 Timing 2 notification mid-scan before failing restore is preserved and booked once after rollback`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val scanEntered = CompletableDeferred<Unit>()
        val firstScanBlocked = AtomicBoolean(true)
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = { watcherRef.get()?.pauseAndDrainForRestore() },
            onRestoreSucceededNotifications = { floorMs -> watcherRef.get()?.resumeAfterRestoreSuccess(floorMs) },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val ts = clock.nowMillis()
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    if (firstScanBlocked.compareAndSet(true, false)) {
                        scanEntered.complete(Unit)
                        CompletableDeferred<Unit>().await() // Wait until cancelled by pauseAndDrainForRestore!
                    }
                    return RootCommandResult(
                        0,
                        singleNotifDump(ABC_PKG, 402, ts, title = "中国农业银行", body = "您尾号4321借记卡支出28.50元"),
                        "",
                    )
                }
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = shell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 402, eventEpochMs = ts))
            withTimeout(3_000L) { scanEntered.await() }

            // Restore interrupts mid-scan and rolls back before DB commit!
            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic mid-scan rollback") },
                )
            }

            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `F03 Timings 3 and 4 pending manual overlay card and attached 2nd debit survive rollback without auto-commit or duplicates`() {
        val clock = FaultableClock(BASE_NOW_MS)
        val feedback = RecordingOverlayFeedback()
        val dedup = PendingOverlayDedupCoordinator()
        val processorRef = AtomicReference<CaptureProcessor?>(null)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val coordinator = RestoreCaptureCoordinator(
            onSuspendOverlaysForRestore = {
                feedback.suspendVisibleOnly()
                dedup.stashForRestore()
            },
            onCommitRestoreState = { dedup.discardRestoreStash() },
            onRollbackRestoreState = {
                val restoredTaskIds = processorRef.get()?.restoreStashedOverlaysAfterRollback().orEmpty()
                layerRef.get()?.recognitionTaskPort?.recoverInterruptedAfterRestoreRollback(restoredTaskIds)
            },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            layerRef.set(layer)
            seedTwoTxnLedgerAndExportBackup(layer)
            val ocrBackend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                    livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                ): RecognitionResult = RecognitionResult(
                    rawText = "微信支付\n支付成功\n¥28.50\n瑞幸咖啡",
                    bill = ParsedBill(2850L, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                )
            }
            val processor = buildProcessor(
                layer, scope, clock, coordinator, feedback, dedup,
                settings = { testSettings(overlayEnabled = true, countdownSec = 0) },
                ocrBackend = ocrBackend,
            )
            processorRef.set(processor)

            // Step 1: Primary WeChat OCR card enters 0s manual confirmation overlay.
            val taskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "wx-f03-primary", clock.nowMillis())
            layer.recognitionTaskPort.markQueued(taskId, byteArrayOf(1, 2, 3)).shouldBeTrue()
            processor.processPrepared(
                image = byteArrayOf(1, 2, 3),
                task = QueuedTaskDescriptor(taskId, Source.OCR, ORIGIN_WECHAT, false, "wx-f03-primary", clock.nowMillis(), clock.nowMillis()),
                expectedGeneration = coordinator.currentGeneration(),
                allowed = { true },
            )
            feedback.visibleCards shouldHaveSize 1
            feedback.visibleCards.single().countdownSec shouldBe 0
            layer.transactionRepository.getAll() shouldHaveSize 2

            // Step 2: 1st bank notification (ABC 4321, same payment) attaches as SAME_PAYMENT.
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                    cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "农业银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "abc-f03-same", rawTitle = "农业银行",
                    rawBody = "您尾号4321借记卡支出28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )
            // Step 3: 2nd independent bank debit (CMB 1234, same amount) attaches as DEFERRED_REPLAY!
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = CMB_PKG, bankId = "bank_cmb", bankName = "招商银行", channelKey = "cmb",
                    cardTail = "1234", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "招商银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "cmb-f03-second", rawTitle = "招商银行",
                    rawBody = "您尾号1234借记卡消费28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )
            dedup.activePendingCount() shouldBe 1
            feedback.visibleCards shouldHaveSize 1

            // Step 4: Restore fails before DB commit -> TRUE ROLLBACK!
            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic overlay rollback") },
                )
            }

            // MUST NOT auto-commit during pause or rollback; card MUST be restored in 0s manual mode,
            // AND screenshot task MUST stay PENDING_OVERLAY (not re-queued or cancelled)!
            layer.transactionRepository.getAll() shouldHaveSize 2
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
            layer.recognitionTaskPort.getRecent(10).first { it.id == taskId }.status shouldBe RecognitionTaskStatus.PENDING_OVERLAY
            feedback.visibleCards shouldHaveSize 1
            val restoredPrimary = feedback.visibleCards.single()
            restoredPrimary.countdownSec shouldBe 0
            restoredPrimary.candidate.eventKey shouldBe "wx-f03-primary"
            restoredPrimary.candidate.captureGeneration shouldBe coordinator.currentGeneration()

            // Step 5: User confirms restored primary card -> books 1st debit (ABC merged cleanly),
            //         AND attached independent 2nd debit (CMB) replays as its own confirmation card!
            feedback.visibleCards.clear()
            restoredPrimary.onCommit(null)
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3 || feedback.visibleCards.isEmpty()) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 3
            val restoredSecond = feedback.visibleCards.single()
            restoredSecond.candidate.eventKey shouldBe "cmb-f03-second"
            restoredSecond.countdownSec shouldBe 0

            // Step 6: User confirms 2nd debit -> books 2nd debit (total 4 txns, exact balances),
            //         and primary screenshot task transitions cleanly to SUCCEEDED!
            restoredSecond.onCommit(null)
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 4) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 4
            layer.recognitionTaskPort.getRecent(10).first { it.id == taskId }.status shouldBe RecognitionTaskStatus.SUCCEEDED
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
            layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 47_150L
        }
    }

    @Test
    fun `F03 interrupted screenshot tasks in RECOGNIZING and PENDING_OVERLAY recover cleanly on rollback with zero zombies`() {
        val queueRef = AtomicReference<PaymentRecognitionQueue?>(null)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val processorRef = AtomicReference<CaptureProcessor?>(null)
        val liveTasksPort = com.evenau25.qingjian.LiveRecognitionTaskPort {
            layerRef.get()?.recognitionTaskPort ?: error("layer not bound")
        }
        val clock = FaultableClock(BASE_NOW_MS)
        val ocrFirstAttemptStarted = CompletableDeferred<Unit>()
        val ocrAttempts = AtomicInteger(0)

        val coordinator = RestoreCaptureCoordinator(
            onCancelAndDrainQueue = { queueRef.get()?.cancelAndDrainForRestore() },
            onRollbackRestoreState = {
                val restoredIds = processorRef.get()?.restoreStashedOverlaysAfterRollback().orEmpty()
                liveTasksPort.recoverInterruptedAfterRestoreRollback(restoredIds)
            },
            onFenceReleased = { succeeded ->
                if (!succeeded) queueRef.get()?.resume()
            },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            layerRef.set(layer)
            seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val ocrBackend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                    livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                ): RecognitionResult {
                    val attempt = ocrAttempts.incrementAndGet()
                    if (attempt == 1) {
                        ocrFirstAttemptStarted.complete(Unit)
                        CompletableDeferred<Unit>().await() // Interrupted mid-RECOGNIZING by restore fence!
                    }
                    val amount = if (image.firstOrNull()?.toInt() == 2) 1900L else 2850L
                    val merchant = if (image.firstOrNull()?.toInt() == 2) "待确认重试店" else "识别中重试店"
                    return RecognitionResult(
                        rawText = "支付成功\n¥${amount / 100.0}\n$merchant",
                        bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                    )
                }
            }
            val processor = buildProcessor(
                layer, scope, clock, coordinator, feedback, dedup,
                settings = { testSettings(overlayEnabled = false) },
                ocrBackend = ocrBackend,
            )
            processorRef.set(processor)
            val queue = PaymentRecognitionQueue(
                scope = scope,
                tasks = layer.recognitionTaskPort,
                feedback = feedback,
                taskRecovery = { CompletableDeferred(Unit) },
                settingsProvider = { testSettings(overlayEnabled = false) },
                hasCapturePermission = { true },
                autoGeneration = { coordinator.currentGeneration() },
                processorFactory = { processor },
                ioDispatcher = Dispatchers.IO,
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            queueRef.set(queue)

            // Task 1: Actively RECOGNIZING when restore starts and fails!
            val taskRecognizingId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "ocr-f03-rec", clock.nowMillis())
            layer.recognitionTaskPort.markQueued(taskRecognizingId, byteArrayOf(1, 2, 3, 4)).shouldBeTrue()
            queue.enqueue(
                QueuedTaskDescriptor(taskRecognizingId, Source.OCR, ORIGIN_WECHAT, false, "ocr-f03-rec", clock.nowMillis(), clock.nowMillis()),
            ).shouldBeTrue()
            withTimeout(3_000L) { ocrFirstAttemptStarted.await() }

            // Task 2: Un-stashed PENDING_OVERLAY task with JPEG still on disk when restore fails!
            val taskPendingWithImgId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "ocr-f03-pend-img", clock.nowMillis())
            layer.recognitionTaskPort.markQueued(taskPendingWithImgId, byteArrayOf(2, 3, 4, 5)).shouldBeTrue()
            layer.recognitionTaskPort.markPendingOverlay(taskPendingWithImgId, "待确认 ¥19.00")

            // Task 3: Un-stashed PENDING_OVERLAY task WITHOUT JPEG (must finalize CANCELLED, not stay zombie)!
            val taskPendingNoImgId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "ocr-f03-pend-noimg", clock.nowMillis())
            layer.recognitionTaskPort.markPendingOverlay(taskPendingNoImgId, "待确认无图")

            // Restore fails before DB commit -> TRUE ROLLBACK!
            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic screenshot task rollback") },
                )
            }

            // Both Task 1 (was RECOGNIZING) and Task 2 (was PENDING_OVERLAY with JPEG) MUST recover & book!
            // Task 3 (PENDING_OVERLAY without JPEG) MUST finalize cleanly (0 zombies)!
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 4) delay(25L)
            }
            val recent = layer.recognitionTaskPort.getRecent(10).associateBy { it.id }
            recent[taskRecognizingId].shouldNotBeNull().status shouldBe RecognitionTaskStatus.SUCCEEDED
            recent[taskPendingWithImgId].shouldNotBeNull().status shouldBe RecognitionTaskStatus.SUCCEEDED
            recent[taskPendingNoImgId].shouldNotBeNull().status shouldBe RecognitionTaskStatus.CANCELLED
            layer.transactionRepository.getAll() shouldHaveSize 4
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 95_250L
        }
    }

    @Test
    fun `F02 folded notification updated at T+100ms preserves pre-restore line history and books only new post-T line once`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = FaultableClock(BASE_NOW_MS)
        val seedingEntered = CompletableDeferred<Unit>()
        val releaseSeeding = CompletableDeferred<Unit>()
        val armSeedingBarrier = AtomicBoolean(false)
        val oldTs = BASE_NOW_MS - 5_000L
        val dumpText = AtomicReference(
            """
            Notification List:
              NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=500 tag=null key=0|$ABC_PKG|500|null|10001)
                mCreationTimeMs=$oldTs
                postTime=$oldTs
                extras={
                  android.title=String (中国农业银行)
                  android.textLines=CharSequence[] ([String (您尾号4321借记卡支出15.00元)])
                }
            """.trimIndent(),
        )

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                watcherRef.get()?.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = oldTs))
            },
            onRestoreSucceededNotifications = { floorMs ->
                armSeedingBarrier.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val feedback = RecordingOverlayFeedback()
            val dedup = PendingOverlayDedupCoordinator()
            val processor = buildProcessor(layer, scope, clock, coordinator, feedback, dedup, { testSettings(overlayEnabled = false) })
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    if (armSeedingBarrier.compareAndSet(true, false)) {
                        seedingEntered.complete(Unit)
                        releaseSeeding.await()
                    }
                    return RootCommandResult(0, dumpText.get(), "")
                }
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = { testSettings(overlayEnabled = false) },
                diagnostics = CaptureDiagnosticSink.NoOp,
                manualDebugRecorderProvider = { null },
                scope = scope,
                shouldStayActive = { true },
                ingestNotification = { parsed, allowed ->
                    processor.processBankNotification(parsed, allowed, coordinator.currentGeneration())
                },
                shell = shell,
                nowWallMs = clock::nowMillis,
                debounceMs = 0L,
                isDatabaseAvailable = { true },
                isCapturePaused = coordinator::isCapturePaused,
                captureGeneration = coordinator::currentGeneration,
            )
            watcherRef.set(watcher)

            // Pre-restore: folded notification already seen & tracked with [OldA=15.00].
            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3

            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { seedingEntered.await() }

            // Folded notification refreshes at T+100ms with [OldA=15.00, NewB=28.50] before seeding snapshot!
            clock.advanceMs(100L)
            val newTs = clock.nowMillis()
            dumpText.set(
                """
                Notification List:
                  NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=500 tag=null key=0|$ABC_PKG|500|null|10001)
                    mCreationTimeMs=$oldTs
                    postTime=$newTs
                    extras={
                      android.title=String (中国农业银行)
                      android.textLines=CharSequence[] ([String (您尾号4321借记卡支出15.00元), String (您尾号4321借记卡支出28.50元)])
                    }
                """.trimIndent(),
            )
            releaseSeeding.complete(Unit)
            restoreJob.await()

            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(20L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            val txs = layer.transactionRepository.getAll()
            txs shouldHaveSize 3
            txs.count { it.amountCents == 1500L } shouldBe 0
            txs.count { it.amountCents == 2850L } shouldBe 1
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `F03 already-recorded overlay candidate produces zero duplicates on rollback while independent attached 2nd debit still replays`() {
        val clock = FaultableClock(BASE_NOW_MS)
        val feedback = RecordingOverlayFeedback()
        val dedup = PendingOverlayDedupCoordinator()
        val processorRef = AtomicReference<CaptureProcessor?>(null)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val coordinator = RestoreCaptureCoordinator(
            onSuspendOverlaysForRestore = {
                feedback.suspendVisibleOnly()
                dedup.stashForRestore()
            },
            onCommitRestoreState = { dedup.discardRestoreStash() },
            onRollbackRestoreState = {
                val restoredIds = processorRef.get()?.restoreStashedOverlaysAfterRollback().orEmpty()
                layerRef.get()?.recognitionTaskPort?.recoverInterruptedAfterRestoreRollback(restoredIds)
            },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, _, layer ->
            layerRef.set(layer)
            seedTwoTxnLedgerAndExportBackup(layer)
            val ocrBackend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                    livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                ): RecognitionResult = RecognitionResult(
                    rawText = "微信支付\n支付成功\n¥28.50\n瑞幸咖啡",
                    bill = ParsedBill(2850L, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                )
            }
            val processor = buildProcessor(
                layer, scope, clock, coordinator, feedback, dedup,
                settings = { testSettings(overlayEnabled = true, countdownSec = 0) },
                ocrBackend = ocrBackend,
            )
            processorRef.set(processor)

            val taskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "wx-already-saved", clock.nowMillis())
            layer.recognitionTaskPort.markQueued(taskId, byteArrayOf(1, 2, 3)).shouldBeTrue()
            processor.processPrepared(
                image = byteArrayOf(1, 2, 3),
                task = QueuedTaskDescriptor(taskId, Source.OCR, ORIGIN_WECHAT, false, "wx-already-saved", clock.nowMillis(), clock.nowMillis()),
                expectedGeneration = coordinator.currentGeneration(),
                allowed = { true },
            )
            val primaryCard = feedback.visibleCards.single()
            // Attach 1st bank same-payment + 2nd independent CMB debit.
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                    cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "农业银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "abc-already-same", rawTitle = "农业银行",
                    rawBody = "您尾号4321借记卡支出28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = CMB_PKG, bankId = "bank_cmb", bankName = "招商银行", channelKey = "cmb",
                    cardTail = "1234", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "招商银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "cmb-independent-2nd", rawTitle = "招商银行",
                    rawBody = "您尾号1234借记卡消费28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )

            // Simulate primary event already committed in DB right before restore started/rolled back!
            layer.capturePipelineUseCase.commitCandidate(primaryCard.candidate)
            layer.transactionRepository.getAll() shouldHaveSize 3

            // Restore fails -> rollback MUST NOT re-show or re-book primary (0 duplicates),
            // AND MUST replay independent 2nd debit (CMB) into a confirmation card!
            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic rollback after commit") },
                )
            }

            layer.transactionRepository.getAll() shouldHaveSize 3
            feedback.visibleCards shouldHaveSize 1
            val replayedSecond = feedback.visibleCards.single()
            replayedSecond.candidate.eventKey shouldBe "cmb-independent-2nd"
            replayedSecond.countdownSec shouldBe 0

            // Confirming 2nd debit books ONLY 2nd debit (total 4 txns; primary never duplicated!).
            replayedSecond.onCommit(null)
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 4) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 4
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
            layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 47_150L
        }
    }

    @Test
    fun `F03 real OverlayFeedbackController suspendAllForRestore pauses without auto-commit and commit permanently discards stash`() {
        val baseContext: Context = ApplicationProvider.getApplicationContext()
        val overlayContext: Context = object : android.content.ContextWrapper(baseContext) {
            @Suppress("DEPRECATION")
            private val stubRes = object : android.content.res.Resources(
                baseContext.assets, baseContext.resources.displayMetrics, baseContext.resources.configuration,
            ) {
                override fun getString(id: Int): String = when (id) {
                    com.evenau25.qingjian.R.string.overlay_account_chip_format -> "%1\$s · %2\$s"
                    com.evenau25.qingjian.R.string.overlay_countdown_format -> "%d秒"
                    com.evenau25.qingjian.R.string.overlay_meta_preview_format -> "演示 · %1\$s"
                    com.evenau25.qingjian.R.string.overlay_meta_auto_format -> "自动 · %1\$s"
                    else -> runCatching { super.getString(id) }.getOrDefault("")
                }
                override fun getString(id: Int, vararg formatArgs: Any?): String = String.format(getString(id), *formatArgs)
                override fun getDrawable(id: Int, theme: Theme?): android.graphics.drawable.Drawable =
                    runCatching { super.getDrawable(id, theme) }.getOrNull()
                        ?: android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                @Deprecated("Deprecated in Java")
                override fun getDrawable(id: Int): android.graphics.drawable.Drawable = getDrawable(id, null)
            }
            override fun getApplicationContext(): Context = this
            override fun getResources(): android.content.res.Resources = stubRes
        }
        val clock = FaultableClock(BASE_NOW_MS)
        val dedup = PendingOverlayDedupCoordinator()
        val processorRef = AtomicReference<CaptureProcessor?>(null)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val overlayControllerRef = AtomicReference<com.evenau25.qingjian.ui.overlay.OverlayFeedbackController?>(null)
        val coordinator = RestoreCaptureCoordinator(
            onSuspendOverlaysForRestore = {
                overlayControllerRef.get()?.suspendAllForRestore()
                dedup.stashForRestore()
            },
            onCommitRestoreState = {
                dedup.discardRestoreStash()
                overlayControllerRef.get()?.discardAllForRestore()
            },
            onRollbackRestoreState = {
                val restoredIds = processorRef.get()?.restoreStashedOverlaysAfterRollback().orEmpty()
                layerRef.get()?.recognitionTaskPort?.recoverInterruptedAfterRestoreRollback(restoredIds)
            },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(
            generationPort = coordinator,
            clock = clock,
            runContext = kotlin.coroutines.EmptyCoroutineContext,
        ) { scope, _, _, _, layer ->
            layerRef.set(layer)
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
            val controller = com.evenau25.qingjian.ui.overlay.OverlayFeedbackController(
                context = overlayContext,
                scope = scope,
                liveUpdate = RecognitionLiveUpdate(overlayContext),
                themeModeProvider = { com.evenau25.qingjian.data.prefs.ThemeMode.LIGHT },
                feedbackStyleProvider = { com.evenau25.qingjian.data.prefs.FeedbackStyle.OVERLAY_ONLY },
                categoriesProvider = { emptyList() },
                accountsProvider = { emptyList() },
                onOpenFullEdit = { _, _ -> },
            )
            overlayControllerRef.set(controller)
            val processor = buildProcessor(
                layer, scope, clock, coordinator, controller, dedup,
                settings = { testSettings(overlayEnabled = true, countdownSec = 0) },
            )
            processorRef.set(processor)

            // Bank notification enters 0s manual overlay card via real OverlayFeedbackController.
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                    cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "农业银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "abc-real-overlay", rawTitle = "农业银行",
                    rawBody = "您尾号4321借记卡支出28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            dedup.activePendingCount() shouldBe 1
            layer.transactionRepository.getAll() shouldHaveSize 2

            // 1. Failed restore suspends overlay without auto-commit, then restores it cleanly on rollback!
            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(restoreDb = { throw IllegalStateException("rollback") })
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            layer.transactionRepository.getAll() shouldHaveSize 2
            dedup.activePendingCount() shouldBe 1

            // 2. Successful restore permanently discards the stashed pre-restore overlay with 0 writes to new ledger!
            DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            dedup.activePendingCount() shouldBe 0
            layer.transactionRepository.getAll() shouldHaveSize 2
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
        }
    }
}

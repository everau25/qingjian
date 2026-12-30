/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureProcessor
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.capture.PendingOverlayDedupCoordinator
import com.evenau25.qingjian.capture.RestoreCaptureCoordinator
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.PaymentGate
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import com.evenau25.qingjian.ui.add.AddDraftStore
import com.evenau25.qingjian.ui.mine.DataBackupImportActions
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Codex R4 regression tests for P0-1 (F02 folded mixed snapshot & missing dump timestamp)
 * and P0-2 (F03 probe drain delay & early-exit worker race losing debouncing/active bank events).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupRestoreNotifyR4RegressionTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_NOW_MS = 1_786_500_000_000L
        const val ABC_PKG = "com.android.bankabc"
    }

    private class MemoryDataStore : DataStore<Preferences> {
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

    private class StepClock(initialMs: Long = BASE_NOW_MS) : ClockPort {
        private val now = AtomicLong(initialMs)
        override fun nowMillis(): Long = now.get()
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(now.get()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = 10_000L
        fun advanceMs(delta: Long) { now.addAndGet(delta) }
    }

    private val noOpFeedback = object : CaptureFeedbackPort {
        override fun showLoading(taskId: Long, message: String) = Unit
        override fun showPendingOverlay(
            taskId: Long,
            candidate: PendingCaptureCandidate,
            countdownSec: Int,
            onCommit: (CaptureUserOverrides?) -> Unit,
            onDismiss: () -> Unit,
            onHandoffToFullEdit: () -> Unit,
        ) = onCommit(null)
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

    private fun foldedAbcDump(
        id: Int,
        creationTime: Long,
        postTime: Long,
        lines: List<String>,
        tag: String = "null",
    ): String {
        val formattedLines = lines.joinToString(", ") { "String ($it)" }
        return """
            Notification List:
              NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=$id tag=$tag key=0|$ABC_PKG|$id|$tag|10001)
                mCreationTimeMs=$creationTime
                postTime=$postTime
                extras={
                  android.title=String (中国农业银行)
                  android.textLines=CharSequence[] ([$formattedLines])
                }
        """.trimIndent()
    }

    private fun sameIdMixedAndReminderDump(
        id: Int,
        oldCreationTime: Long,
        mixedPostTime: Long,
        mixedLines: List<String>,
        reminderTime: Long,
        reminderFirst: Boolean,
    ): String {
        val formattedLines = mixedLines.joinToString(", ") { "String ($it)" }
        val reminderBlock = """
              NotificationRecord(0x0002: pkg=$ABC_PKG user=UserHandle{0} id=$id tag=repay_remind key=0|$ABC_PKG|$id|repay_remind|10001)
                mCreationTimeMs=$reminderTime
                postTime=$reminderTime
                extras={
                  android.title=String (中国农业银行)
                  android.text=String (温馨提示：您的农行信用卡本期账单到期还款日临近，请按时还款)
                }
        """.trimIndent()
        val mixedBlock = """
              NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=$id tag=null key=0|$ABC_PKG|$id|null|10001)
                mCreationTimeMs=$oldCreationTime
                postTime=$mixedPostTime
                extras={
                  android.title=String (中国农业银行)
                  android.textLines=CharSequence[] ([$formattedLines])
                }
        """.trimIndent()
        return buildString {
            appendLine("Notification List:")
            if (reminderFirst) {
                appendLine(reminderBlock)
                appendLine(mixedBlock)
            } else {
                appendLine(mixedBlock)
                appendLine(reminderBlock)
            }
        }.trimEnd()
    }

    private fun singleAbcDump(
        id: Int,
        postTime: Long?,
        body: String,
    ): String {
        val timeLines = if (postTime != null) {
            "    mCreationTimeMs=$postTime\n    postTime=$postTime\n"
        } else {
            ""
        }
        return buildString {
            appendLine("Notification List:")
            appendLine("  NotificationRecord(0x0001: pkg=$ABC_PKG user=UserHandle{0} id=$id tag=null key=0|$ABC_PKG|$id|null|10001)")
            if (timeLines.isNotEmpty()) append(timeLines)
            appendLine("    extras={")
            appendLine("      android.title=String (中国农业银行)")
            appendLine("      android.text=String ($body)")
            appendLine("    }")
        }.trimIndent()
    }

    private fun withRealLayer(
        generationPort: CaptureGenerationPort,
        clock: StepClock,
        block: suspend (scope: CoroutineScope, layer: QingJianDataLayer) -> Unit,
    ) {
        LocalOcrResultCache.clear()
        AddDraftStore.clear()
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_r4_notify_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "r4_notify_imgs_$seq").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dataStore = MemoryDataStore()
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
            taskImageStorage = fileStorage,
            clock = clock,
            captureGenerationPort = generationPort,
        )
        try {
            runBlocking(Dispatchers.Default) {
                prefsRepo.awaitLoaded()
                block(scope, layer)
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
        layer.channelDefaultRepository.setChannelDefault("abc", abcAccId)
        layer.channelDefaultRepository.setChannelDefault("default", abcAccId)

        layer.commitTransactionUseCase.add(
            TransactionDraft(
                ledgerId = ledgerId,
                type = TransactionKind.EXPENSE,
                amountCents = 12_000L,
                categoryId = foodCatId,
                accountId = abcAccId,
                merchant = "午餐一",
                occurredAtMs = BASE_NOW_MS - 60_000L,
            ),
        )
        layer.commitTransactionUseCase.add(
            TransactionDraft(
                ledgerId = ledgerId,
                type = TransactionKind.EXPENSE,
                amountCents = 8_000L,
                categoryId = foodCatId,
                accountId = abcAccId,
                merchant = "晚餐二",
                occurredAtMs = BASE_NOW_MS - 30_000L,
            ),
        )
        layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
        layer.transactionRepository.getAll() shouldHaveSize 2
        return PlainBackupCodec.decode(layer.backupRestoreUseCase.exportJson("1.3.0"))
    }

    private fun buildProcessor(
        layer: QingJianDataLayer,
        scope: CoroutineScope,
        clock: StepClock,
        coordinator: RestoreCaptureCoordinator,
    ): CaptureProcessor = CaptureProcessor(
        ledger = layer.capturePipelineUseCase,
        tasks = layer.recognitionTaskPort,
        feedback = noOpFeedback,
        client = OcrClient(
            object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray,
                    onPrepared: (ByteArray) -> Unit,
                    stillAllowed: () -> Boolean,
                    livePaymentAt: Long?,
                    expenseOnly: Boolean,
                    origin: String,
                ): RecognitionResult = error("unused")
            },
        ),
        settingsProvider = ::testSettings,
        runtimeScope = scope,
        nowMs = clock::nowMillis,
        pendingOverlayDedup = PendingOverlayDedupCoordinator(),
        captureGeneration = coordinator::currentGeneration,
        isCapturePaused = coordinator::isCapturePaused,
        onTrackSettlementJob = coordinator::trackSettlementJob,
    )

    @Test
    fun `P0-1a folded mixed snapshot spanning T never auto-posts unproven pre-restore line B and still books later post-T line D`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = StepClock(BASE_NOW_MS)
        val seedingEntered = CompletableDeferred<Unit>()
        val releaseSeeding = CompletableDeferred<Unit>()
        val armSeedingBarrier = AtomicBoolean(false)

        val oldTs = BASE_NOW_MS - 5_000L
        val pausedPreRestoreTs = BASE_NOW_MS - 200L
        val postRestoreTs = BASE_NOW_MS + 100L
        val laterPostTs = BASE_NOW_MS + 5_000L
        val lineA = "您尾号4321借记卡支出15.00元"
        val lineB = "您尾号4321借记卡支出19.25元"
        val lineC = "您尾号4321借记卡支出28.50元"
        val lineD = "您尾号4321借记卡支出12.00元"

        val dumpText = AtomicReference(foldedAbcDump(500, oldTs, oldTs, listOf(lineA)))
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                // During pause at T-200ms, folded notification 500 adds pre-restore line B=19.25 without being sampled.
                dumpText.set(foldedAbcDump(500, oldTs, pausedPreRestoreTs, listOf(lineA, lineB)))
                watcherRef.get()?.onNotificationEvent(
                    RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = pausedPreRestoreTs),
                )
            },
            onRestoreSucceededNotifications = { floorMs ->
                armSeedingBarrier.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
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
                settingsProvider = ::testSettings,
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

            // Pre-restore: folded notification id=500 already scanned and tracked with [A=15.00].
            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3

            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { seedingEntered.await() }

            // Before seeding snapshot runs, notif 500 updates at T+100ms to [A=15.00, B=19.25, C=28.50].
            clock.advanceMs(100L)
            dumpText.set(foldedAbcDump(500, oldTs, postRestoreTs, listOf(lineA, lineB, lineC)))
            releaseSeeding.complete(Unit)
            restoreJob.await()

            // Wait for automatic post-restore rescan (NO manual inspect trigger!).
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().none { it.amountCents == 2850L }) delay(20L)
            }
            delay(150L)

            val txsAfterRestore = layer.transactionRepository.getAll()
            val balanceAfterRestore = layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents
            txsAfterRestore.none { it.amountCents == 1500L }.shouldBeTrue()
            txsAfterRestore.none { it.amountCents == 1925L && it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()
            balanceAfterRestore shouldBeGreaterThanOrEqual 97_150L
            (balanceAfterRestore == 95_225L).shouldBeFalse()

            // Subsequent post-T update [A, B, C, D=12.00] at T+5000ms MUST still book D once as POSTED.
            clock.advanceMs(4_900L)
            dumpText.set(foldedAbcDump(500, oldTs, laterPostTs, listOf(lineA, lineB, lineC, lineD)))
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = laterPostTs))
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().none { it.amountCents == 1200L }) delay(20L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            val dTxs = layer.transactionRepository.getAll().filter { it.amountCents == 1200L }
            dTxs shouldHaveSize 1
            dTxs.single().reviewState shouldBe TransactionReviewState.POSTED
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe (balanceAfterRestore - 1_200L)
        }
    }

    @Test
    fun `P0-1b missing dump timestamp under restore floor never auto-deducts pre-restore debit and still books valid post-T debit`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = StepClock(BASE_NOW_MS)
        val preRestoreEventTs = BASE_NOW_MS - 200L
        val dumpText = AtomicReference(
            singleAbcDump(id = 205, postTime = null, body = "您尾号4321借记卡支出28.50元"),
        )

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                watcherRef.get()?.onNotificationEvent(
                    RootNotificationEvent(0, ABC_PKG, 205, eventEpochMs = preRestoreEventTs),
                )
            },
            onRestoreSucceededNotifications = { floorMs ->
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(0, dumpText.get(), "")
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = ::testSettings,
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

            DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)

            // Wait for automatic rescan + run an active inspect on ABC_PKG.
            delay(250L)
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            val txsAfterRestore = layer.transactionRepository.getAll()
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
            txsAfterRestore.none { it.amountCents == 2850L && it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()

            // Unseen timestamp-less notification appearing post-restore under active floor MUST NOT auto-deduct either.
            dumpText.set(singleAbcDump(id = 206, postTime = null, body = "您尾号4321借记卡支出18.00元"))
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
            layer.transactionRepository.getAll()
                .none { it.amountCents == 1800L && it.reviewState == TransactionReviewState.POSTED }
                .shouldBeTrue()

            // Genuine post-T notification WITH valid timestamp MUST still post once as POSTED.
            clock.advanceMs(5_000L)
            val validPostTs = clock.nowMillis()
            dumpText.set(singleAbcDump(id = 207, postTime = validPostTs, body = "您尾号4321借记卡支出12.00元"))
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 207, eventEpochMs = validPostTs))
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().none { it.amountCents == 1200L }) delay(20L)
            }
            val dTxs = layer.transactionRepository.getAll().filter { it.amountCents == 1200L }
            dTxs shouldHaveSize 1
            dTxs.single().reviewState shouldBe TransactionReviewState.POSTED
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 98_800L
        }
    }

    @Test
    fun `P0-1a tainted mixed snapshot with explicit body timestamps skips pre-T line and auto-posts proven post-T line`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = StepClock(BASE_NOW_MS)
        val seedingEntered = CompletableDeferred<Unit>()
        val releaseSeeding = CompletableDeferred<Unit>()
        val armSeedingBarrier = AtomicBoolean(false)

        val fmt = DateTimeFormatter.ofPattern("yyyy年MM月dd日HH:mm:ss")
        val sysZone = ZoneId.systemDefault()
        val oldTs = BASE_NOW_MS - 10_000L
        val preExplicitTs = BASE_NOW_MS - 2_000L
        val postExplicitTs = BASE_NOW_MS + 2_000L
        val preTextTime = Instant.ofEpochMilli(preExplicitTs).atZone(sysZone).format(fmt)
        val postTextTime = Instant.ofEpochMilli(postExplicitTs).atZone(sysZone).format(fmt)

        val lineA = "您尾号4321借记卡支出15.00元"
        val lineBPre = "您尾号4321借记卡于${preTextTime}支出19.25元"
        val lineCPost = "您尾号4321借记卡于${postTextTime}支出28.50元"

        val dumpText = AtomicReference(foldedAbcDump(501, oldTs, oldTs, listOf(lineA)))
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                watcherRef.get()?.pauseAndDrainForRestore()
                dumpText.set(foldedAbcDump(501, oldTs, preExplicitTs, listOf(lineA, lineBPre)))
                watcherRef.get()?.onNotificationEvent(
                    RootNotificationEvent(0, ABC_PKG, 501, eventEpochMs = preExplicitTs),
                )
            },
            onRestoreSucceededNotifications = { floorMs ->
                armSeedingBarrier.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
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
                settingsProvider = ::testSettings,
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

            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3

            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { seedingEntered.await() }

            clock.advanceMs(2_000L)
            dumpText.set(foldedAbcDump(501, oldTs, postExplicitTs, listOf(lineA, lineBPre, lineCPost)))
            releaseSeeding.complete(Unit)
            restoreJob.await()

            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().none { it.amountCents == 2850L }) delay(20L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            val txs = layer.transactionRepository.getAll()
            txs shouldHaveSize 3
            txs.none { it.amountCents == 1500L }.shouldBeTrue()
            txs.none { it.amountCents == 1925L }.shouldBeTrue()
            val cTx = txs.single { it.amountCents == 2850L }
            cTx.reviewState shouldBe TransactionReviewState.POSTED
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `P0-1a pre-pause debouncing folded update before restore start still taints mixed post-T snapshot and books later D`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = StepClock(BASE_NOW_MS - 200L)
        val seedingEntered = CompletableDeferred<Unit>()
        val releaseSeeding = CompletableDeferred<Unit>()
        val armSeedingBarrier = AtomicBoolean(false)

        val boundaryT = BASE_NOW_MS
        val oldTs = boundaryT - 5_000L
        val prePauseDebounceTs = boundaryT - 200L
        val postRestoreTs = boundaryT + 100L
        val laterPostTs = boundaryT + 5_000L
        val lineA = "您尾号4321借记卡支出15.00元"
        val lineB = "您尾号4321借记卡支出19.25元"
        val lineC = "您尾号4321借记卡支出28.50元"
        val lineD = "您尾号4321借记卡支出12.00元"

        val dumpText = AtomicReference(foldedAbcDump(500, oldTs, oldTs, listOf(lineA)))
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                pauseAndDrainRootProducersForRestore(
                    bankWatcher = watcherRef.get(),
                    cancelAndDrainProbe = {},
                    resetClaims = {},
                )
            },
            onRestoreSucceededNotifications = { floorMs ->
                armSeedingBarrier.set(true)
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = { boundaryT },
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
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
                settingsProvider = ::testSettings,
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

            // Pre-restore: folded notif 500 tracked with [A=15.00] at T-5000ms.
            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3

            // At T-200ms (BEFORE restore starts!), notif 500 updates to [A, B=19.25] and enters 280ms debounce.
            dumpText.set(foldedAbcDump(500, oldTs, prePauseDebounceTs, listOf(lineA, lineB)))
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = prePauseDebounceTs))
            delay(50L)

            // Restore starts at T-150ms while B=19.25 is still unsampled in the 280ms debounce window; commits at T.
            clock.advanceMs(200L)
            val restoreJob = scope.async(Dispatchers.IO) {
                DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
            }
            withTimeout(3_000L) { seedingEntered.await() }

            // Before seeding snapshot runs, notif 500 updates to [A, B, C=28.50] at T+100ms.
            clock.advanceMs(100L)
            dumpText.set(foldedAbcDump(500, oldTs, postRestoreTs, listOf(lineA, lineB, lineC)))
            releaseSeeding.complete(Unit)
            restoreJob.await()

            // Wait for automatic post-restore rescan (NO manual inspect trigger!).
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().none { it.amountCents == 2850L }) delay(20L)
            }
            delay(150L)

            val txsAfterRestore = layer.transactionRepository.getAll()
            val balanceAfterRestore = layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents
            txsAfterRestore.none { it.amountCents == 1500L }.shouldBeTrue()
            txsAfterRestore.none { it.amountCents == 1925L && it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()
            balanceAfterRestore shouldBeGreaterThanOrEqual 97_150L
            (balanceAfterRestore == 95_225L).shouldBeFalse()

            // Subsequent post-T update [A, B, C, D=12.00] at T+5000ms MUST still book D once as POSTED.
            clock.advanceMs(4_900L)
            dumpText.set(foldedAbcDump(500, oldTs, laterPostTs, listOf(lineA, lineB, lineC, lineD)))
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = laterPostTs))
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().none { it.amountCents == 1200L }) delay(20L)
            }
            watcher.inspectPackageNotifications(ABC_PKG)
            delay(100L)

            val dTxs = layer.transactionRepository.getAll().filter { it.amountCents == 1200L }
            dTxs shouldHaveSize 1
            dTxs.single().reviewState shouldBe TransactionReviewState.POSTED
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe (balanceAfterRestore - 1_200L)
        }
    }

    @Test
    fun `P0-2 probe drain delay during failing restore does not lose debouncing bank notification on rollback`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val probeTracker = ProbeSessionTracker()
        val claims = PaymentGate()
        val claimsResetCalls = AtomicInteger(0)
        val clock = StepClock(BASE_NOW_MS)
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                // Exercises the exact production helper called by RootCaptureService.pauseAndDrainForRestoreInternal().
                pauseAndDrainRootProducersForRestore(
                    bankWatcher = watcherRef.get(),
                    cancelAndDrainProbe = { probeTracker.cancelAndDrain() },
                    resetClaims = {
                        claims.reset()
                        claimsResetCalls.incrementAndGet()
                    },
                )
            },
            onRestoreSucceededNotifications = { floorMs ->
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
            val ts = clock.nowMillis()
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(
                        0,
                        singleAbcDump(id = 401, postTime = ts, body = "您尾号4321借记卡支出28.50元"),
                        "",
                    )
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = ::testSettings,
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

            // Active probe session that takes 450ms to finish cleanup after cancellation.
            val probeStarted = CompletableDeferred<Unit>()
            val probeSession = ActiveProbeSession(windowId = 1)
            probeSession.loopJob = scope.launch(Dispatchers.Default) {
                probeStarted.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    withContext(NonCancellable) { delay(450L) }
                }
            }
            probeTracker.setActive(probeSession)
            withTimeout(3_000L) { probeStarted.await() }

            // Bank event arrives; 50ms later failing restore starts during the 280ms debounce window.
            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 401, eventEpochMs = ts))
            delay(50L)
            layer.transactionRepository.getAll() shouldHaveSize 2

            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic pre-commit rollback during probe drain") },
                )
            }

            claimsResetCalls.get() shouldBe 1

            // Wait up to 3s with NO manual scan -> 28.50 MUST automatically rescan and post once.
            withTimeoutOrNull(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L

            // Subsequent manual inspect must not double-book.
            watcher.inspectPackageNotifications(ABC_PKG)
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `P0-2 debounce early-exit race when capture pauses before watcher freeze hands package back and rescans on rollback`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = StepClock(BASE_NOW_MS)
        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                // Global isCapturePaused() is ALREADY true, delaying watcher freeze past the 280ms debounce window.
                delay(450L)
                watcherRef.get()?.pauseAndDrainForRestore()
            },
            onRestoreSucceededNotifications = { floorMs ->
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
            val ts = clock.nowMillis()
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult =
                    RootCommandResult(
                        0,
                        singleAbcDump(id = 403, postTime = ts, body = "您尾号4321借记卡支出28.50元"),
                        "",
                    )
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = ::testSettings,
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

            watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 403, eventEpochMs = ts))
            delay(50L)

            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic rollback after debounce early exit") },
                )
            }

            withTimeoutOrNull(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `P0-2 early-exit race when capture pauses before watcher freeze hands package back and rescans on rollback`() {
        val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
        val clock = StepClock(BASE_NOW_MS)
        val firstShellEntered = CompletableDeferred<Unit>()
        val releaseFirstShell = CompletableDeferred<Unit>()
        val firstShellArmed = AtomicBoolean(true)

        val coordinator = RestoreCaptureCoordinator(
            onPauseAndDrainProducers = {
                // Global isCapturePaused() is already true; allow in-flight inspect to exit early before watcher freezes.
                releaseFirstShell.complete(Unit)
                delay(300L)
                watcherRef.get()?.pauseAndDrainForRestore()
            },
            onRestoreSucceededNotifications = { floorMs ->
                watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
            },
            onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
            nowWallMs = clock::nowMillis,
        )

        withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
            seedTwoTxnLedgerAndExportBackup(layer)
            val processor = buildProcessor(layer, scope, clock, coordinator)
            val ts = clock.nowMillis()
            val shell = object : ShellRunner {
                override suspend fun run(command: String, timeoutMs: Long): RootCommandResult {
                    if (firstShellArmed.compareAndSet(true, false)) {
                        firstShellEntered.complete(Unit)
                        releaseFirstShell.await()
                    }
                    return RootCommandResult(
                        0,
                        singleAbcDump(id = 402, postTime = ts, body = "您尾号4321借记卡支出28.50元"),
                        "",
                    )
                }
            }
            val watcher = RootBankNotificationWatcher(
                settingsProvider = ::testSettings,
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
            withTimeout(3_000L) { firstShellEntered.await() }

            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic rollback after worker early exit") },
                )
            }

            // Wait up to 3s with NO manual scan -> interrupted inspect MUST hand package back and post once on rollback.
            withTimeoutOrNull(3_000L) {
                while (layer.transactionRepository.getAll().size < 3) delay(25L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 3
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
        }
    }

    @Test
    fun `P0-1 R5 partial-commit interruption before line B never auto-posts B while completed B control auto-posts only C`() {
        val boundaryT = BASE_NOW_MS
        val oldTs = boundaryT - 5_000L
        val preRestoreTs = boundaryT - 200L
        val postRestoreTs = boundaryT + 100L
        val laterPostTs = boundaryT + 5_000L
        val lineA = "您尾号4321借记卡支出15.00元"
        val lineB = "您尾号4321借记卡支出19.25元"
        val lineC = "您尾号4321借记卡支出28.50元"
        val lineD = "您尾号4321借记卡支出12.00元"

        fun runCase(interruptBeforeB: Boolean) {
            val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
            val clock = StepClock(preRestoreTs)
            val bReached = CompletableDeferred<Unit>()
            val armInterruptBeforeB = AtomicBoolean(interruptBeforeB)
            val seedingEntered = CompletableDeferred<Unit>()
            val releaseSeeding = CompletableDeferred<Unit>()
            val armSeedingBarrier = AtomicBoolean(false)

            val dumpText = AtomicReference(foldedAbcDump(500, oldTs, preRestoreTs, listOf(lineA, lineB)))
            val coordinator = RestoreCaptureCoordinator(
                onPauseAndDrainProducers = {
                    watcherRef.get()?.pauseAndDrainForRestore()
                    if (!interruptBeforeB) {
                        // Control case: same T-200ms event re-delivered after B already committed must not over-taint.
                        watcherRef.get()?.onNotificationEvent(
                            RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = preRestoreTs),
                        )
                    }
                },
                onRestoreSucceededNotifications = { floorMs ->
                    armSeedingBarrier.set(true)
                    watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
                },
                onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
                nowWallMs = { boundaryT },
            )

            withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
                val backup = seedTwoTxnLedgerAndExportBackup(layer)
                val processor = buildProcessor(layer, scope, clock, coordinator)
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
                    settingsProvider = ::testSettings,
                    diagnostics = CaptureDiagnosticSink.NoOp,
                    manualDebugRecorderProvider = { null },
                    scope = scope,
                    shouldStayActive = { true },
                    ingestNotification = { parsed, allowed ->
                        if (parsed.amountCents == 1925L && armInterruptBeforeB.compareAndSet(true, false)) {
                            bReached.complete(Unit)
                            CompletableDeferred<Unit>().await()
                        }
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

                // At T-200ms, [A, B] arrives with eventEpochMs = postTime = T-200ms.
                watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = preRestoreTs))
                if (interruptBeforeB) {
                    // Wait until A has committed and B is suspended right before booking.
                    withTimeout(3_000L) { bReached.await() }
                    layer.transactionRepository.getAll() shouldHaveSize 3
                } else {
                    // Control case: let BOTH A and B finish committing before restore starts.
                    withTimeout(3_000L) {
                        while (layer.transactionRepository.getAll().size < 4) delay(20L)
                    }
                    delay(100L)
                }

                // Restore commits at T; pause interrupts B in the fault case.
                clock.advanceMs(200L)
                val restoreJob = scope.async(Dispatchers.IO) {
                    DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
                }
                withTimeout(3_000L) { seedingEntered.await() }

                // At T+100ms, shade updates to [A, B, C] before seeding completes.
                clock.advanceMs(100L)
                dumpText.set(foldedAbcDump(500, oldTs, postRestoreTs, listOf(lineA, lineB, lineC)))
                releaseSeeding.complete(Unit)
                restoreJob.await()

                // Wait for automatic post-restore rescan (NO manual inspect trigger!).
                withTimeout(3_000L) {
                    while (layer.transactionRepository.getAll().none { it.amountCents == 2850L }) delay(20L)
                }
                delay(150L)

                val txsAfterRestore = layer.transactionRepository.getAll()
                val balanceAfterRestore = layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents
                txsAfterRestore.none { it.amountCents == 1500L }.shouldBeTrue()
                txsAfterRestore.none { it.amountCents == 1925L && it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()

                if (interruptBeforeB) {
                    balanceAfterRestore shouldBeGreaterThanOrEqual 97_150L
                    (balanceAfterRestore == 95_225L).shouldBeFalse()
                    txsAfterRestore.single { it.amountCents == 1925L }.reviewState shouldBe TransactionReviewState.REVIEW

                    // Later post-T update [A, B, C, D=12.00] MUST still auto-post D once.
                    clock.advanceMs(4_900L)
                    dumpText.set(foldedAbcDump(500, oldTs, laterPostTs, listOf(lineA, lineB, lineC, lineD)))
                    watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = laterPostTs))
                    withTimeout(3_000L) {
                        while (layer.transactionRepository.getAll().none { it.amountCents == 1200L }) delay(20L)
                    }
                    val dTxs = layer.transactionRepository.getAll().filter { it.amountCents == 1200L }
                    dTxs shouldHaveSize 1
                    dTxs.single().reviewState shouldBe TransactionReviewState.POSTED
                } else {
                    txsAfterRestore shouldHaveSize 3
                    txsAfterRestore.none { it.amountCents == 1925L }.shouldBeTrue()
                    txsAfterRestore.single { it.amountCents == 2850L }.reviewState shouldBe TransactionReviewState.POSTED
                    balanceAfterRestore shouldBe 97_150L
                }
            }
        }

        runCase(interruptBeforeB = true)
        runCase(interruptBeforeB = false)
    }

    @Test
    fun `P0-1 R5 same-id different-tag post-restore reminder never clears old-tag taint in either scan order`() {
        val boundaryT = BASE_NOW_MS
        val oldTs = boundaryT - 5_000L
        val pausedPreRestoreTs = boundaryT - 200L
        val reminderPostTs = boundaryT + 50L
        val mixedPostTs = boundaryT + 100L
        val laterPostTs = boundaryT + 5_000L
        val lineA = "您尾号4321借记卡支出15.00元"
        val lineB = "您尾号4321借记卡支出19.25元"
        val lineC = "您尾号4321借记卡支出28.50元"
        val lineD = "您尾号4321借记卡支出12.00元"

        fun runOrder(reminderFirst: Boolean): Pair<Long, Map<Long, TransactionReviewState>> {
            val watcherRef = AtomicReference<RootBankNotificationWatcher?>(null)
            val clock = StepClock(boundaryT)
            val seedingEntered = CompletableDeferred<Unit>()
            val releaseSeeding = CompletableDeferred<Unit>()
            val armSeedingBarrier = AtomicBoolean(false)

            val dumpText = AtomicReference(foldedAbcDump(500, oldTs, oldTs, listOf(lineA)))
            val coordinator = RestoreCaptureCoordinator(
                onPauseAndDrainProducers = {
                    watcherRef.get()?.pauseAndDrainForRestore()
                    dumpText.set(foldedAbcDump(500, oldTs, pausedPreRestoreTs, listOf(lineA, lineB)))
                    watcherRef.get()?.onNotificationEvent(
                        RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = pausedPreRestoreTs),
                    )
                },
                onRestoreSucceededNotifications = { floorMs ->
                    armSeedingBarrier.set(true)
                    watcherRef.get()?.resumeAfterRestoreSuccess(floorMs)
                },
                onRestoreFailedNotifications = { watcherRef.get()?.resumeAfterRestoreFailure() },
                nowWallMs = clock::nowMillis,
            )

            var outcomeBalance = -1L
            var outcomeStates: Map<Long, TransactionReviewState> = emptyMap()
            withRealLayer(generationPort = coordinator, clock = clock) { scope, layer ->
                val backup = seedTwoTxnLedgerAndExportBackup(layer)
                val processor = buildProcessor(layer, scope, clock, coordinator)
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
                    settingsProvider = ::testSettings,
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

                // Pre-restore: known [A=15.00] on id=500, tag=null.
                watcher.inspectPackageNotifications(ABC_PKG)
                layer.transactionRepository.getAll() shouldHaveSize 3

                val restoreJob = scope.async(Dispatchers.IO) {
                    DataBackupImportActions.restoreBackup(data = layer, decoded = backup, restoreCoordinator = coordinator)
                }
                withTimeout(3_000L) { seedingEntered.await() }

                // Post-restore rescan delivers same-ID 500 different-tag newly created reminder + mixed [A, B, C].
                clock.advanceMs(100L)
                dumpText.set(
                    sameIdMixedAndReminderDump(
                        id = 500,
                        oldCreationTime = oldTs,
                        mixedPostTime = mixedPostTs,
                        mixedLines = listOf(lineA, lineB, lineC),
                        reminderTime = reminderPostTs,
                        reminderFirst = reminderFirst,
                    ),
                )
                releaseSeeding.complete(Unit)
                restoreJob.await()

                withTimeout(3_000L) {
                    while (layer.transactionRepository.getAll().none { it.amountCents == 2850L }) delay(20L)
                }
                delay(150L)

                val txsAfterRestore = layer.transactionRepository.getAll()
                val balanceAfterRestore = layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents
                txsAfterRestore.none { it.amountCents == 1500L }.shouldBeTrue()
                txsAfterRestore.none { it.amountCents == 1925L && it.reviewState == TransactionReviewState.POSTED }.shouldBeTrue()
                balanceAfterRestore shouldBeGreaterThanOrEqual 97_150L
                (balanceAfterRestore == 95_225L).shouldBeFalse()

                outcomeBalance = balanceAfterRestore
                outcomeStates = txsAfterRestore
                    .filter { it.amountCents == 1925L || it.amountCents == 2850L }
                    .associate { it.amountCents to it.reviewState }

                // Subsequent post-T line D=12.00 on mixed record MUST still auto-post once as POSTED.
                clock.advanceMs(4_900L)
                dumpText.set(
                    sameIdMixedAndReminderDump(
                        id = 500,
                        oldCreationTime = oldTs,
                        mixedPostTime = laterPostTs,
                        mixedLines = listOf(lineA, lineB, lineC, lineD),
                        reminderTime = reminderPostTs,
                        reminderFirst = reminderFirst,
                    ),
                )
                watcher.onNotificationEvent(RootNotificationEvent(0, ABC_PKG, 500, eventEpochMs = laterPostTs))
                withTimeout(3_000L) {
                    while (layer.transactionRepository.getAll().none { it.amountCents == 1200L }) delay(20L)
                }
                val dTxs = layer.transactionRepository.getAll().filter { it.amountCents == 1200L }
                dTxs shouldHaveSize 1
                dTxs.single().reviewState shouldBe TransactionReviewState.POSTED
            }
            return outcomeBalance to outcomeStates
        }

        val reminderFirstResult = runOrder(reminderFirst = true)
        val mixedFirstResult = runOrder(reminderFirst = false)
        reminderFirstResult shouldBe mixedFirstResult
        reminderFirstResult.first shouldBe 100_000L
        reminderFirstResult.second shouldBe mapOf(
            1925L to TransactionReviewState.REVIEW,
            2850L to TransactionReviewState.REVIEW,
        )
    }
}

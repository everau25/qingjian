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
import android.database.sqlite.SQLiteDatabaseLockedException
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.LiveRecognitionTaskPort
import com.evenau25.qingjian.R
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.PaymentApps
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bank.BankCardKind
import com.evenau25.qingjian.core.bank.ParsedBankNotification
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.data.prefs.ThemeMode
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.model.TransactionReviewState
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionBackend
import com.evenau25.qingjian.ocr.RecognitionResult
import com.evenau25.qingjian.ui.add.AddDraftStore
import com.evenau25.qingjian.ui.overlay.OverlayFeedbackController
import com.evenau25.qingjian.ui.overlay.OverlayPresentationController
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Round-4 regression tests for Codex R4 findings P0-4, P0-3, and P1-1 using real Room SQLite,
 * real [OverlayFeedbackController], real [RestoreCaptureCoordinator], real [CaptureProcessor],
 * real [PendingOverlayDedupCoordinator], and real [com.evenau25.qingjian.data.repo.RoomRecognitionTaskPort].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupRestoreOverlayAndTaskR4RegressionTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_NOW_MS = 1_786_500_000_000L
        const val ORIGIN_WECHAT = "payment_auto:${PaymentApps.WECHAT}"
        const val ABC_PKG = "com.android.bankabc"
        const val CMB_PKG = "cmb.pb"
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

    private class TestClock(initialMs: Long = BASE_NOW_MS) : ClockPort {
        private val now = AtomicLong(initialMs)
        override fun nowMillis(): Long = now.get()
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(now.get()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = 10_000L
        fun advanceMs(delta: Long) { now.addAndGet(delta) }
    }

    private data class RecordedCard(
        val taskId: Long,
        val candidate: PendingCaptureCandidate,
        val countdownSec: Int,
        val onCommit: (CaptureUserOverrides?) -> Unit,
        val onDismiss: () -> Unit,
        val onProgrammaticDismiss: () -> Unit,
        val onRequestFullEdit: (CaptureUserOverrides?) -> Unit,
    )

    private class RecordingFeedback : CaptureFeedbackPort {
        val visibleCards = CopyOnWriteArrayList<RecordedCard>()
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
            visibleCards.add(
                RecordedCard(taskId, candidate, countdownSec, onCommit, onDismiss, onProgrammaticDismiss, onRequestFullEdit),
            )
        }

        override fun showSavedFeedback(saved: CaptureIngestResult.Saved) = Unit
        override fun showTerminalNotice(message: String) { notices.add(message) }
        override fun setOverlayHiddenForScreenshot(hidden: Boolean): Boolean = false
    }

    private class CountingCommitLedgerPort(
        private val delegate: CaptureLedgerPort,
    ) : CaptureLedgerPort by delegate {
        val commitCalls = AtomicInteger(0)

        override suspend fun commitCandidate(
            candidate: PendingCaptureCandidate,
            overrides: CaptureUserOverrides?,
        ): CaptureIngestResult {
            commitCalls.incrementAndGet()
            return delegate.commitCandidate(candidate, overrides)
        }
    }

    private fun testSettings(overlayEnabled: Boolean = true, countdownSec: Int = 0): CaptureSettingsSnapshot =
        CaptureSettingsSnapshot(
            autoBookkeepingEnabled = true,
            enabledPaymentApps = PaymentApps.allPackageNames,
            bankNotifyEnabled = true,
            overlayEnabled = overlayEnabled,
            overlayCountdownSec = countdownSec,
        )

    private fun withRealLayer(
        generationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
        clock: TestClock = TestClock(),
        runContext: CoroutineContext = Dispatchers.Default,
        block: suspend (
            scope: CoroutineScope,
            clock: TestClock,
            fileStorage: FileTaskImageStorage,
            layer: QingJianDataLayer,
        ) -> Unit,
    ) {
        LocalOcrResultCache.clear()
        AddDraftStore.clear()
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_r4_overlay_task_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "r4_overlay_task_imgs_$seq").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            taskImageStorage = fileStorage,
            clock = clock,
            captureGenerationPort = generationPort,
        )
        try {
            runBlocking(runContext) {
                prefsRepo.awaitLoaded()
                block(scope, clock, fileStorage, layer)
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

    private suspend fun seedTwoTxnLedger(layer: QingJianDataLayer) {
        val ledgerId = layer.ledgerRepository.upsert(
            Ledger(uid = "l-r4", name = "测试账本", isDefault = true, createdAtMs = BASE_NOW_MS - 100_000L),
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
        layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 50_000L
        layer.transactionRepository.getAll() shouldHaveSize 2
    }

    private fun buildProcessor(
        ledger: CaptureLedgerPort,
        layer: QingJianDataLayer,
        scope: CoroutineScope,
        clock: TestClock,
        coordinator: RestoreCaptureCoordinator,
        feedback: CaptureFeedbackPort,
        dedup: PendingOverlayDedupCoordinator,
        settings: () -> CaptureSettingsSnapshot = { testSettings(overlayEnabled = true, countdownSec = 0) },
        ocrBackend: RecognitionBackend = object : RecognitionBackend {
            override suspend fun recognize(
                image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
            ): RecognitionResult = error("unused")
        },
    ): CaptureProcessor = CaptureProcessor(
        ledger = ledger,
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

    private fun createOverlayContext(
        windowManagerProvider: () -> WindowManager?,
    ): Context {
        val baseContext: Context = ApplicationProvider.getApplicationContext()
        return object : ContextWrapper(baseContext) {
            @Suppress("DEPRECATION")
            private val stubRes = object : Resources(
                baseContext.assets,
                baseContext.resources.displayMetrics,
                baseContext.resources.configuration,
            ) {
                override fun getString(id: Int): String = when (id) {
                    R.string.overlay_account_chip_format -> "%1\$s · %2\$s"
                    R.string.overlay_countdown_format -> "%d秒"
                    R.string.overlay_meta_preview_format -> "演示 · %1\$s"
                    R.string.overlay_meta_auto_format -> "自动 · %1\$s"
                    else -> runCatching { super.getString(id) }.getOrDefault("")
                }

                override fun getString(id: Int, vararg formatArgs: Any?): String =
                    String.format(getString(id), *formatArgs)

                override fun getDrawable(id: Int, theme: Theme?): Drawable =
                    runCatching { super.getDrawable(id, theme) }.getOrNull()
                        ?: ColorDrawable(Color.TRANSPARENT)

                @Deprecated("Deprecated in Java")
                override fun getDrawable(id: Int): Drawable = getDrawable(id, null)
            }

            override fun getApplicationContext(): Context = this
            override fun getResources(): Resources = stubRes
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) windowManagerProvider() else super.getSystemService(name)
        }
    }

    private fun createProxyWindowManager(
        mountedViews: CopyOnWriteArrayList<View>,
        throwOnAddView: AtomicBoolean,
        addViewFailureCount: AtomicInteger = AtomicInteger(0),
    ): WindowManager {
        val baseContext: Context = ApplicationProvider.getApplicationContext()
        val realWm = baseContext.getSystemService(WindowManager::class.java)
            ?: error("Robolectric WindowManager unavailable")
        return Proxy.newProxyInstance(
            WindowManager::class.java.classLoader,
            arrayOf(WindowManager::class.java),
        ) { _, method, args ->
            if (method.name == "addView") {
                if (throwOnAddView.get()) {
                    addViewFailureCount.incrementAndGet()
                    throw WindowManager.BadTokenException("synthetic rollback mount failure")
                }
                val added = args?.firstOrNull() as? View
                if (added != null) {
                    mountedViews.add(added)
                }
            }
            try {
                if (args == null) method.invoke(realWm) else method.invoke(realWm, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as WindowManager
    }

    private fun findTextViewByText(view: View, label: String): TextView? {
        if (view is TextView && view.text?.toString() == label) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findTextViewByText(view.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    private suspend fun awaitMainAndIoCondition(timeoutMs: Long = 3_000L, condition: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) {
                ShadowLooper.idleMainLooper()
                delay(15L)
            }
            ShadowLooper.idleMainLooper()
        }
    }

    private suspend fun pumpMainAndIoFor(durationMs: Long = 400L) {
        val steps = (durationMs / 20L).coerceAtLeast(1L)
        repeat(steps.toInt()) {
            ShadowLooper.idleMainLooper()
            delay(20L)
        }
        ShadowLooper.idleMainLooper()
    }

    private fun sampleCandidate(
        eventKey: String,
        origin: String,
        amountCents: Long,
        merchant: String,
        rawText: String,
        occurredAtMs: Long,
        accountId: Long? = 1L,
        accountName: String = "招商银行 1234",
        source: Source = Source.OCR,
    ): PendingCaptureCandidate = PendingCaptureCandidate(
        eventKey = eventKey,
        capture = Capture(source, origin, rawText, receivedAt = occurredAtMs),
        bill = ParsedBill(amountCents, Direction.EXPENSE, merchant, "餐饮美食", occurredAtMs, null, true, "ok", true),
        ledgerId = 1L,
        type = TransactionKind.EXPENSE,
        amountCents = amountCents,
        categoryId = 1L,
        categoryName = "餐饮美食",
        accountId = accountId,
        accountName = accountName,
        merchant = merchant,
        note = "",
        occurredAtMs = occurredAtMs,
        timeExplicit = true,
        reviewState = TransactionReviewState.POSTED,
        captureGeneration = 1L,
    )

    // ============================================================================================
    // P0-4: Standalone replayed overlay must NEVER pollute dismissedEntries, recentCommitted,
    //       or MAX_PENDING_ENTRIES (16) dedup capacity.
    // ============================================================================================

    @Test
    fun `P0-4 dismissing replayed standalone CMB card does not suppress next transaction 45s later`() {
        val clock = TestClock(BASE_NOW_MS)
        val coordinator = RestoreCaptureCoordinator(nowWallMs = clock::nowMillis)
        val feedback = RecordingFeedback()
        val dedup = PendingOverlayDedupCoordinator()

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, _, layer ->
            seedTwoTxnLedger(layer)
            val ocrAttempt = AtomicInteger(0)
            val ocrBackend = object : RecognitionBackend {
                override suspend fun recognize(
                    image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                    livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                ): RecognitionResult = if (ocrAttempt.incrementAndGet() == 1) {
                    RecognitionResult(
                        rawText = "微信支付\n支付成功\n¥28.50\n瑞幸咖啡",
                        bill = ParsedBill(2850L, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                    )
                } else {
                    RecognitionResult(
                        rawText = "微信支付\n支付成功\n¥28.50\n星巴克\n招商银行储蓄卡(1234)",
                        bill = ParsedBill(2850L, Direction.EXPENSE, "星巴克", "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                    )
                }
            }
            val processor = buildProcessor(
                ledger = layer.capturePipelineUseCase,
                layer = layer,
                scope = scope,
                clock = clock,
                coordinator = coordinator,
                feedback = feedback,
                dedup = dedup,
                ocrBackend = ocrBackend,
            )

            // 1. Primary WeChat OCR 28.50 overlay card.
            val primaryTaskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "wx-p04-primary", clock.nowMillis())
            layer.recognitionTaskPort.markQueued(primaryTaskId, byteArrayOf(1, 2, 3)).shouldBeTrue()
            processor.processPrepared(
                image = byteArrayOf(1, 2, 3),
                task = QueuedTaskDescriptor(primaryTaskId, Source.OCR, ORIGIN_WECHAT, false, "wx-p04-primary", clock.nowMillis(), clock.nowMillis()),
                expectedGeneration = coordinator.currentGeneration(),
                allowed = { true },
            ).shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
            feedback.visibleCards shouldHaveSize 1

            // 2. Attach ABC 4321 (same payment) + CMB 1234 (2nd independent debit).
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                    cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "农业银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "abc-p04-same", rawTitle = "农业银行",
                    rawBody = "您尾号4321借记卡支出28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )
            processor.processBankNotification(
                ParsedBankNotification(
                    packageName = CMB_PKG, bankId = "bank_cmb", bankName = "招商银行", channelKey = "cmb",
                    cardTail = "1234", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                    amountCents = 2850L, merchant = "招商银行消费", occurredAtMs = clock.nowMillis(),
                    timeExplicit = true, eventIdentity = "cmb-p04-second", rawTitle = "招商银行",
                    rawBody = "您尾号1234借记卡消费28.50元",
                ),
                expectedGeneration = coordinator.currentGeneration(),
            )

            // 3. Confirm primary card -> books ABC 4321 and replays standalone CMB 1234 card.
            val primaryCard = feedback.visibleCards.single()
            feedback.visibleCards.clear()
            primaryCard.onCommit(null)
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 3 || feedback.visibleCards.isEmpty()) delay(20L)
            }
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
            layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 50_000L
            val replayedCmbCard = feedback.visibleCards.single()
            replayedCmbCard.candidate.eventKey shouldBe "cmb-p04-second"

            // 4. Dismiss replayed standalone CMB card -> records ONLY its own exact eventKey.
            feedback.visibleCards.clear()
            replayedCmbCard.onDismiss()
            withTimeout(3_000L) {
                while (!layer.capturePipelineUseCase.hasCaptureEvent("cmb-p04-second") ||
                    feedback.notices.none { it.contains("已忽略") }
                ) {
                    delay(20L)
                }
            }
            layer.capturePipelineUseCase.hasCaptureEvent("cmb-p04-second").shouldBeTrue()
            layer.transactionRepository.getAll() shouldHaveSize 3

            // 5. Advance 45s and process a brand-new 3rd transaction (new eventKey, different merchant, CMB 1234 28.50).
            clock.advanceMs(45_000L)
            val thirdTaskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "wx-p04-third", clock.nowMillis())
            layer.recognitionTaskPort.markQueued(thirdTaskId, byteArrayOf(4, 5, 6)).shouldBeTrue()
            val thirdOutcome = processor.processPrepared(
                image = byteArrayOf(4, 5, 6),
                task = QueuedTaskDescriptor(thirdTaskId, Source.OCR, ORIGIN_WECHAT, false, "wx-p04-third", clock.nowMillis(), clock.nowMillis()),
                expectedGeneration = coordinator.currentGeneration(),
                allowed = { true },
            )

            thirdOutcome.shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
            layer.capturePipelineUseCase.hasCaptureEvent("wx-p04-third").shouldBeFalse()
            layer.capturePipelineUseCase.hasCaptureEvent("cmb-p04-second").shouldBeTrue()
            layer.recognitionTaskPort.getRecent(10).first { it.id == thirdTaskId }.status shouldBe RecognitionTaskStatus.PENDING_OVERLAY
            feedback.visibleCards shouldHaveSize 1

            // 6. Confirming the 3rd card books normally and deducts CMB 1234.
            val thirdCard = feedback.visibleCards.single()
            thirdCard.candidate.eventKey shouldBe "wx-p04-third"
            thirdCard.onCommit(null)
            withTimeout(3_000L) {
                while (layer.transactionRepository.getAll().size < 4) delay(20L)
            }
            layer.transactionRepository.getAll() shouldHaveSize 4
            layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 47_150L
            layer.capturePipelineUseCase.hasCaptureEvent("wx-p04-third").shouldBeTrue()
            layer.recognitionTaskPort.getRecent(10).first { it.id == thirdTaskId }.status shouldBe RecognitionTaskStatus.SUCCEEDED
        }
    }

    @Test
    fun `P0-4 standalone finishCommitted does not pollute recentCommitted and standalone overlays never evict dedup slots`() {
        val dedup = PendingOverlayDedupCoordinator()
        val now = BASE_NOW_MS

        // Part 1: standalone finishCommitted must NOT insert into recentCommitted.
        val standaloneCmb = sampleCandidate(
            eventKey = "cmb-standalone-commit",
            origin = "${ParsedBankNotification.ORIGIN_PREFIX}$CMB_PKG",
            amountCents = 2850L,
            merchant = "招商银行消费",
            rawText = "招商银行 您尾号1234借记卡消费28.50元",
            occurredAtMs = now,
            source = Source.NOTIFICATION,
        )
        val standaloneToken = dedup.registerStandaloneOverlay(
            candidate = standaloneCmb,
            display = OverlayDisplayMetadata(taskId = null, countdownSec = 0, decisionMeta = "{}", requireReview = false),
            nowMs = now,
        )
        dedup.finishCommitted(standaloneToken, now)

        val nextWechat = sampleCandidate(
            eventKey = "wx-after-standalone-commit",
            origin = ORIGIN_WECHAT,
            amountCents = 2850L,
            merchant = "星巴克",
            rawText = "微信支付\n支付成功\n¥28.50\n星巴克\n招商银行储蓄卡(1234)",
            occurredAtMs = now + 5_000L,
            source = Source.OCR,
        )
        val nextFollowUp = DeferredOverlayFollowUp(null, nextWechat.capture, nextWechat.bill, nextWechat.eventKey, false, "{}")
        val claimDecision = dedup.claimOrDefer(
            candidate = nextWechat,
            followUp = nextFollowUp,
            nowMs = now + 5_000L,
            checkRecentCommitted = true,
        )
        claimDecision.shouldBeInstanceOf<OverlayClaimDecision.Claimed>()

        // Part 2: standalone overlays must NOT count toward or be evicted by MAX_PENDING_ENTRIES (16).
        val capacityDedup = PendingOverlayDedupCoordinator()
        val standaloneTokens = (1..3).map { idx ->
            val cand = sampleCandidate(
                eventKey = "standalone-cap-$idx",
                origin = ORIGIN_WECHAT,
                amountCents = 5000L + idx,
                merchant = "独立商户$idx",
                rawText = "微信支付 ¥50.0$idx 独立商户$idx",
                occurredAtMs = now + idx * 1_000L,
            )
            capacityDedup.registerStandaloneOverlay(
                candidate = cand,
                display = OverlayDisplayMetadata(taskId = null, countdownSec = 0, decisionMeta = "{}", requireReview = false),
                nowMs = now + idx * 1_000L,
            )
        }
        val dedupTokens = (1..16).map { idx ->
            val cand = sampleCandidate(
                eventKey = "dedup-cap-$idx",
                origin = ORIGIN_WECHAT,
                amountCents = 1000L + idx,
                merchant = "去重商户$idx",
                rawText = "微信支付 ¥10.$idx 去重商户$idx",
                occurredAtMs = now + idx * 1_000L,
            )
            val fu = DeferredOverlayFollowUp(null, cand.capture, cand.bill, cand.eventKey, false, "{}")
            val claimed = capacityDedup.claimOrDefer(cand, fu, now + idx * 1_000L)
            claimed.shouldBeInstanceOf<OverlayClaimDecision.Claimed>().token
        }

        capacityDedup.activePendingCount() shouldBe 16
        standaloneTokens.forEach { tok -> capacityDedup.phaseOf(tok) shouldBe PendingEntryPhase.OVERLAY }
        dedupTokens.forEach { tok -> capacityDedup.phaseOf(tok) shouldBe PendingEntryPhase.OVERLAY }

        // Adding a 17th dedup entry must evict ONLY dedupTokens[0], leaving all standalone tokens intact.
        val seventeenth = sampleCandidate(
            eventKey = "dedup-cap-17",
            origin = ORIGIN_WECHAT,
            amountCents = 1017L,
            merchant = "去重商户17",
            rawText = "微信支付 ¥10.17 去重商户17",
            occurredAtMs = now + 17_000L,
        )
        val seventeenthFu = DeferredOverlayFollowUp(null, seventeenth.capture, seventeenth.bill, seventeenth.eventKey, false, "{}")
        val tok17 = capacityDedup.claimOrDefer(seventeenth, seventeenthFu, now + 17_000L)
            .shouldBeInstanceOf<OverlayClaimDecision.Claimed>().token

        capacityDedup.activePendingCount() shouldBe 16
        standaloneTokens.forEach { tok -> capacityDedup.phaseOf(tok) shouldBe PendingEntryPhase.OVERLAY }
        capacityDedup.phaseOf(dedupTokens.first()).shouldBeNull()
        dedupTokens.drop(1).forEach { tok -> capacityDedup.phaseOf(tok) shouldBe PendingEntryPhase.OVERLAY }
        capacityDedup.phaseOf(tok17) shouldBe PendingEntryPhase.OVERLAY
    }

    // ============================================================================================
    // P0-3: 0s manual confirmation card MUST NOT auto-commit when rollback re-show fails
    //       (!canDrawOverlays, WindowManager.BadTokenException ShowFailed, LIVE_ONLY, null WM)
    //       and MUST preserve the pending candidate + attached 2nd debit for retry.
    // ============================================================================================

    private enum class RollbackDisplayFailureMode {
        REVOKED_OVERLAY_PERMISSION,
        WINDOW_MANAGER_BAD_TOKEN,
        FEEDBACK_STYLE_LIVE_ONLY,
        NULL_WINDOW_MANAGER,
    }

    private fun runP03RollbackDisplayFailureScenario(mode: RollbackDisplayFailureMode) {
        val clock = TestClock(BASE_NOW_MS)
        val dedup = PendingOverlayDedupCoordinator()
        val mountedViews = CopyOnWriteArrayList<View>()
        val throwOnAddView = AtomicBoolean(false)
        val feedbackStyleRef = AtomicReference(FeedbackStyle.OVERLAY_ONLY)
        val activeControllerRef = AtomicReference<OverlayFeedbackController?>(null)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val countingLedgerRef = AtomicReference<CountingCommitLedgerPort?>(null)
        val scopeRef = AtomicReference<CoroutineScope?>(null)
        val coordinatorRef = AtomicReference<RestoreCaptureCoordinator?>(null)

        fun processorForCurrentController(): CaptureProcessor {
            val layer = layerRef.get() ?: error("layer not bound")
            val ledger = countingLedgerRef.get() ?: error("ledger not bound")
            val scope = scopeRef.get() ?: error("scope not bound")
            val coordinator = coordinatorRef.get() ?: error("coordinator not bound")
            val controller = activeControllerRef.get() ?: error("controller not bound")
            return buildProcessor(
                ledger = ledger,
                layer = layer,
                scope = scope,
                clock = clock,
                coordinator = coordinator,
                feedback = controller,
                dedup = dedup,
                settings = { testSettings(overlayEnabled = true, countdownSec = 0) },
                ocrBackend = object : RecognitionBackend {
                    override suspend fun recognize(
                        image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                        livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                    ): RecognitionResult = RecognitionResult(
                        rawText = "微信支付\n支付成功\n¥28.50\n瑞幸咖啡",
                        bill = ParsedBill(2850L, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                    )
                },
            )
        }

        val coordinator = RestoreCaptureCoordinator(
            onSuspendOverlaysForRestore = {
                activeControllerRef.get()?.suspendAllForRestore()
                dedup.stashForRestore()
            },
            onCommitRestoreState = {
                dedup.discardRestoreStash()
                activeControllerRef.get()?.discardAllForRestore()
            },
            onRollbackRestoreState = {
                val restoredIds = processorForCurrentController().restoreStashedOverlaysAfterRollback()
                layerRef.get()?.recognitionTaskPort?.recoverInterruptedAfterRestoreRollback(restoredIds)
            },
            nowWallMs = clock::nowMillis,
        )
        coordinatorRef.set(coordinator)

        ShadowSettings.setCanDrawOverlays(true)
        try {
            withRealLayer(
                generationPort = coordinator,
                clock = clock,
                runContext = EmptyCoroutineContext,
            ) { scope, _, _, layer ->
                layerRef.set(layer)
                scopeRef.set(scope)
                seedTwoTxnLedger(layer)
                val countingLedger = CountingCommitLedgerPort(layer.capturePipelineUseCase)
                countingLedgerRef.set(countingLedger)

                val proxyWm = createProxyWindowManager(mountedViews, throwOnAddView)
                val normalContext = createOverlayContext { proxyWm }
                val normalController = OverlayFeedbackController(
                    context = normalContext,
                    scope = scope,
                    liveUpdate = RecognitionLiveUpdate(normalContext),
                    themeModeProvider = { ThemeMode.LIGHT },
                    feedbackStyleProvider = { feedbackStyleRef.get() },
                    categoriesProvider = { emptyList() },
                    accountsProvider = { emptyList() },
                    onOpenFullEdit = { _, _ -> },
                )
                val nullWmContext = createOverlayContext { null }
                val nullWmController = OverlayFeedbackController(
                    context = nullWmContext,
                    scope = scope,
                    liveUpdate = RecognitionLiveUpdate(nullWmContext),
                    themeModeProvider = { ThemeMode.LIGHT },
                    feedbackStyleProvider = { feedbackStyleRef.get() },
                    categoriesProvider = { emptyList() },
                    accountsProvider = { emptyList() },
                    onOpenFullEdit = { _, _ -> },
                )
                activeControllerRef.set(normalController)

                val processor = processorForCurrentController()

                // 1. Show 28.50 0s manual WeChat OCR card on real OverlayFeedbackController.
                val taskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "wx-p03-$mode", clock.nowMillis())
                layer.recognitionTaskPort.markQueued(taskId, byteArrayOf(1, 2, 3)).shouldBeTrue()
                processor.processPrepared(
                    image = byteArrayOf(1, 2, 3),
                    task = QueuedTaskDescriptor(taskId, Source.OCR, ORIGIN_WECHAT, false, "wx-p03-$mode", clock.nowMillis(), clock.nowMillis()),
                    expectedGeneration = coordinator.currentGeneration(),
                    allowed = { true },
                ).shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                awaitMainAndIoCondition { mountedViews.size == 1 }

                // 2. Attach ABC 4321 (same payment) + CMB 1234 (2nd independent debit).
                processor.processBankNotification(
                    ParsedBankNotification(
                        packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                        cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                        amountCents = 2850L, merchant = "农业银行消费", occurredAtMs = clock.nowMillis(),
                        timeExplicit = true, eventIdentity = "abc-p03-same-$mode", rawTitle = "农业银行",
                        rawBody = "您尾号4321借记卡支出28.50元",
                    ),
                    expectedGeneration = coordinator.currentGeneration(),
                )
                processor.processBankNotification(
                    ParsedBankNotification(
                        packageName = CMB_PKG, bankId = "bank_cmb", bankName = "招商银行", channelKey = "cmb",
                        cardTail = "1234", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                        amountCents = 2850L, merchant = "招商银行消费", occurredAtMs = clock.nowMillis(),
                        timeExplicit = true, eventIdentity = "cmb-p03-second-$mode", rawTitle = "招商银行",
                        rawBody = "您尾号1234借记卡消费28.50元",
                    ),
                    expectedGeneration = coordinator.currentGeneration(),
                )
                dedup.activePendingCount() shouldBe 1
                countingLedger.commitCalls.get() shouldBe 0
                layer.transactionRepository.getAll() shouldHaveSize 2

                // 3. Stash on restore start, inject display failure before rollback re-show, and fail restore.
                mountedViews.clear()
                shouldThrow<IllegalStateException> {
                    coordinator.runFencedRestore(
                        restoreDb = {
                            when (mode) {
                                RollbackDisplayFailureMode.REVOKED_OVERLAY_PERMISSION ->
                                    ShadowSettings.setCanDrawOverlays(false)
                                RollbackDisplayFailureMode.WINDOW_MANAGER_BAD_TOKEN ->
                                    throwOnAddView.set(true)
                                RollbackDisplayFailureMode.FEEDBACK_STYLE_LIVE_ONLY ->
                                    feedbackStyleRef.set(FeedbackStyle.LIVE_ONLY)
                                RollbackDisplayFailureMode.NULL_WINDOW_MANAGER ->
                                    activeControllerRef.set(nullWmController)
                            }
                            throw IllegalStateException("synthetic rollback with display failure: $mode")
                        },
                    )
                }

                // 4. Pump main looper & IO coroutines -> MUST NOT auto-commit and MUST preserve state!
                pumpMainAndIoFor(400L)
                countingLedger.commitCalls.get() shouldBe 0
                layer.transactionRepository.getAll() shouldHaveSize 2
                layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
                layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 50_000L
                dedup.activePendingCount() shouldBe 1
                layer.recognitionTaskPort.getRecent(10).first { it.id == taskId }.status shouldBe RecognitionTaskStatus.PENDING_OVERLAY

                // 5. Restore display capability and re-stash/retry -> BOTH primary & attached 2nd CMB debit show and confirm!
                ShadowSettings.setCanDrawOverlays(true)
                throwOnAddView.set(false)
                feedbackStyleRef.set(FeedbackStyle.OVERLAY_ONLY)
                activeControllerRef.set(normalController)
                mountedViews.clear()

                shouldThrow<IllegalStateException> {
                    coordinator.runFencedRestore(
                        restoreDb = { throw IllegalStateException("retry re-show after display restored") },
                    )
                }
                awaitMainAndIoCondition { mountedViews.size == 1 }
                val primarySaveBtn = findTextViewByText(mountedViews[0], "立即保存").shouldNotBeNull()
                primarySaveBtn.performClick()

                // Primary confirms (books ABC) -> replayed 2nd CMB card mounts!
                awaitMainAndIoCondition {
                    layer.transactionRepository.getAll().size == 3 && mountedViews.size == 2
                }
                val secondSaveBtn = findTextViewByText(mountedViews[1], "立即保存").shouldNotBeNull()
                secondSaveBtn.performClick()

                awaitMainAndIoCondition { layer.transactionRepository.getAll().size == 4 }
                layer.transactionRepository.getAll() shouldHaveSize 4
                layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
                layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 47_150L
                layer.recognitionTaskPort.getRecent(10).first { it.id == taskId }.status shouldBe RecognitionTaskStatus.SUCCEEDED
            }
        } finally {
            ShadowSettings.setCanDrawOverlays(true)
        }
    }

    @Test
    fun `P0-3 Case A revoked canDrawOverlays on rollback re-show never auto-commits 0s manual card`() {
        runP03RollbackDisplayFailureScenario(RollbackDisplayFailureMode.REVOKED_OVERLAY_PERMISSION)
    }

    @Test
    fun `P0-3 Case B1 async WindowManager BadTokenException ShowFailed on rollback re-show never auto-commits`() {
        runP03RollbackDisplayFailureScenario(RollbackDisplayFailureMode.WINDOW_MANAGER_BAD_TOKEN)
    }

    @Test
    fun `P0-3 Case B2 FeedbackStyle LIVE_ONLY on rollback re-show never auto-commits`() {
        runP03RollbackDisplayFailureScenario(RollbackDisplayFailureMode.FEEDBACK_STYLE_LIVE_ONLY)
    }

    @Test
    fun `P0-3 Case B3 null WindowManager on rollback re-show never auto-commits`() {
        runP03RollbackDisplayFailureScenario(RollbackDisplayFailureMode.NULL_WINDOW_MANAGER)
    }

    @Test
    fun `P0-3 confirming re-shown primary card after rollback never auto-commits replayed standalone CMB debit on BadTokenException`() {
        val clock = TestClock(BASE_NOW_MS)
        val dedup = PendingOverlayDedupCoordinator()
        val mountedViews = CopyOnWriteArrayList<View>()
        val throwOnAddView = AtomicBoolean(false)
        val addViewFailureCount = AtomicInteger(0)
        val controllerRef = AtomicReference<OverlayFeedbackController?>(null)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val countingLedgerRef = AtomicReference<CountingCommitLedgerPort?>(null)
        val scopeRef = AtomicReference<CoroutineScope?>(null)
        val coordinatorRef = AtomicReference<RestoreCaptureCoordinator?>(null)

        fun processorForController(): CaptureProcessor {
            val layer = layerRef.get() ?: error("layer not bound")
            val ledger = countingLedgerRef.get() ?: error("ledger not bound")
            val scope = scopeRef.get() ?: error("scope not bound")
            val coordinator = coordinatorRef.get() ?: error("coordinator not bound")
            val controller = controllerRef.get() ?: error("controller not bound")
            return buildProcessor(
                ledger = ledger,
                layer = layer,
                scope = scope,
                clock = clock,
                coordinator = coordinator,
                feedback = controller,
                dedup = dedup,
                settings = { testSettings(overlayEnabled = true, countdownSec = 0) },
                ocrBackend = object : RecognitionBackend {
                    override suspend fun recognize(
                        image: ByteArray, onPrepared: (ByteArray) -> Unit, stillAllowed: () -> Boolean,
                        livePaymentAt: Long?, expenseOnly: Boolean, origin: String,
                    ): RecognitionResult = RecognitionResult(
                        rawText = "微信支付\n支付成功\n¥28.50\n瑞幸咖啡",
                        bill = ParsedBill(2850L, Direction.EXPENSE, "瑞幸咖啡", "餐饮美食", clock.nowMillis(), null, true, "ok", true),
                    )
                },
            )
        }

        val coordinator = RestoreCaptureCoordinator(
            onSuspendOverlaysForRestore = {
                controllerRef.get()?.suspendAllForRestore()
                dedup.stashForRestore()
            },
            onCommitRestoreState = {
                dedup.discardRestoreStash()
                controllerRef.get()?.discardAllForRestore()
            },
            onRollbackRestoreState = {
                val restoredIds = processorForController().restoreStashedOverlaysAfterRollback()
                layerRef.get()?.recognitionTaskPort?.recoverInterruptedAfterRestoreRollback(restoredIds)
            },
            nowWallMs = clock::nowMillis,
        )
        coordinatorRef.set(coordinator)

        ShadowSettings.setCanDrawOverlays(true)
        try {
            withRealLayer(
                generationPort = coordinator,
                clock = clock,
                runContext = EmptyCoroutineContext,
            ) { scope, _, _, layer ->
                layerRef.set(layer)
                scopeRef.set(scope)
                seedTwoTxnLedger(layer)
                val countingLedger = CountingCommitLedgerPort(layer.capturePipelineUseCase)
                countingLedgerRef.set(countingLedger)

                val proxyWm = createProxyWindowManager(mountedViews, throwOnAddView, addViewFailureCount)
                val overlayContext = createOverlayContext { proxyWm }
                val controller = OverlayFeedbackController(
                    context = overlayContext,
                    scope = scope,
                    liveUpdate = RecognitionLiveUpdate(overlayContext),
                    themeModeProvider = { ThemeMode.LIGHT },
                    feedbackStyleProvider = { FeedbackStyle.OVERLAY_ONLY },
                    categoriesProvider = { emptyList() },
                    accountsProvider = { emptyList() },
                    onOpenFullEdit = { _, _ -> },
                )
                controllerRef.set(controller)

                val processor = processorForController()

                // 1. Mount 0s manual WeChat OCR main card (28.50).
                val taskId = layer.recognitionTaskPort.create(Source.OCR, ORIGIN_WECHAT, false, "wx-p03-r5-main", clock.nowMillis())
                layer.recognitionTaskPort.markQueued(taskId, byteArrayOf(1, 2, 3)).shouldBeTrue()
                processor.processPrepared(
                    image = byteArrayOf(1, 2, 3),
                    task = QueuedTaskDescriptor(taskId, Source.OCR, ORIGIN_WECHAT, false, "wx-p03-r5-main", clock.nowMillis(), clock.nowMillis()),
                    expectedGeneration = coordinator.currentGeneration(),
                    allowed = { true },
                ).shouldBeInstanceOf<CaptureProcessOutcome.PendingOverlay>()
                awaitMainAndIoCondition { mountedViews.size == 1 }

                // 2. Attach ABC 4321 same-payment evidence + CMB 1234 standalone 28.50 debit.
                processor.processBankNotification(
                    ParsedBankNotification(
                        packageName = ABC_PKG, bankId = "bank_abc", bankName = "中国农业银行", channelKey = "abc",
                        cardTail = "4321", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                        amountCents = 2850L, merchant = "农业银行消费", occurredAtMs = clock.nowMillis(),
                        timeExplicit = true, eventIdentity = "abc-p03-r5-same", rawTitle = "农业银行",
                        rawBody = "您尾号4321借记卡支出28.50元",
                    ),
                    expectedGeneration = coordinator.currentGeneration(),
                )
                processor.processBankNotification(
                    ParsedBankNotification(
                        packageName = CMB_PKG, bankId = "bank_cmb", bankName = "招商银行", channelKey = "cmb",
                        cardTail = "1234", cardKind = BankCardKind.DEBIT, direction = Direction.EXPENSE,
                        amountCents = 2850L, merchant = "招商银行消费", occurredAtMs = clock.nowMillis(),
                        timeExplicit = true, eventIdentity = "cmb-p03-r5-second", rawTitle = "招商银行",
                        rawBody = "您尾号1234借记卡消费28.50元",
                    ),
                    expectedGeneration = coordinator.currentGeneration(),
                )

                // 3. Pre-commit rollback re-shows main card cleanly.
                mountedViews.clear()
                shouldThrow<IllegalStateException> {
                    coordinator.runFencedRestore(
                        restoreDb = { throw IllegalStateException("synthetic pre-commit rollback for P0-3 R5") },
                    )
                }
                awaitMainAndIoCondition { mountedViews.size == 1 }

                // 4. Inject BadTokenException for replayed CMB card and click ONLY main card "立即保存".
                throwOnAddView.set(true)
                val primarySaveBtn = findTextViewByText(mountedViews[0], "立即保存").shouldNotBeNull()
                primarySaveBtn.performClick()

                awaitMainAndIoCondition {
                    layer.transactionRepository.getAll().size >= 3 && addViewFailureCount.get() >= 1
                }
                pumpMainAndIoFor(400L)

                // 5. ONLY ABC is deducted by 28.50 (971.50); CMB stays 500.00 and remains pending!
                mountedViews shouldHaveSize 1
                countingLedger.commitCalls.get() shouldBe 1
                layer.transactionRepository.getAll() shouldHaveSize 3
                layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
                layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 50_000L
                layer.capturePipelineUseCase.hasCaptureEvent("cmb-p03-r5-second").shouldBeFalse()

                // 6. Restoring WindowManager and re-showing proves the standalone CMB debit stayed pending.
                throwOnAddView.set(false)
                mountedViews.clear()
                shouldThrow<IllegalStateException> {
                    coordinator.runFencedRestore(
                        restoreDb = { throw IllegalStateException("retry re-show pending standalone CMB card") },
                    )
                }
                awaitMainAndIoCondition { mountedViews.size == 1 }
                val cmbSaveBtn = findTextViewByText(mountedViews[0], "立即保存").shouldNotBeNull()
                cmbSaveBtn.performClick()

                awaitMainAndIoCondition { layer.transactionRepository.getAll().size == 4 }
                layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 97_150L
                layer.accountRepository.getByUid("a-cmb").shouldNotBeNull().balanceCents shouldBe 47_150L
                layer.capturePipelineUseCase.hasCaptureEvent("cmb-p03-r5-second").shouldBeTrue()
            }
        } finally {
            ShadowSettings.setCanDrawOverlays(true)
        }
    }

    @Test
    fun `P0-3 OverlayPresentationController respects canCommitOnDisplayFailure false on ShowFailed`() {
        data class Req(val id: String, val commitOnFail: Boolean)
        val controller = OverlayPresentationController<Req>(
            isDryRun = { false },
            isManualMode = { true },
            canCommitOnDisplayFailure = { it.commitOnFail },
        )
        val req = Req("rollback-card", commitOnFail = false)
        val start = controller.onPresent(req, activeOverlayUserInteracting = false)
            .shouldBeInstanceOf<OverlayPresentationController.PresentPlan.StartLoad<Req>>()
        val failed = controller.onLoadFinished(req, start.loadToken, showSucceeded = false)
            .shouldBeInstanceOf<OverlayPresentationController.LoadCompleteAction.ShowFailed<Req>>()
        failed.commitFallback.shouldBeFalse()
    }

    @Test
    fun `P0-3 OverlayFeedbackController queue eviction and dismiss drain respect commitOnDisplayFailure false`() {
        val mountedViews = CopyOnWriteArrayList<View>()
        val throwOnAddView = AtomicBoolean(false)
        val proxyWm = createProxyWindowManager(mountedViews, throwOnAddView)
        val overlayContext = createOverlayContext { proxyWm }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ShadowSettings.setCanDrawOverlays(true)
        try {
            runBlocking(EmptyCoroutineContext) {
                val controller = OverlayFeedbackController(
                    context = overlayContext,
                    scope = scope,
                    liveUpdate = RecognitionLiveUpdate(overlayContext),
                    themeModeProvider = { ThemeMode.LIGHT },
                    feedbackStyleProvider = { FeedbackStyle.OVERLAY_ONLY },
                    categoriesProvider = { emptyList() },
                    accountsProvider = { emptyList() },
                    onOpenFullEdit = { _, _ -> },
                )
                val activeCommitCount = AtomicInteger(0)
                val activeFailCount = AtomicInteger(0)
                val queuedCommitCounts = Array(5) { AtomicInteger(0) }
                val queuedFailCounts = Array(5) { AtomicInteger(0) }

                // 1. Mount an active 0s manual card so subsequent items queue FIFO (maxQueued = 4).
                controller.showPendingOverlayWithFullEdit(
                    taskId = 1L,
                    candidate = sampleCandidate("evict-0", ORIGIN_WECHAT, 1000L, "主卡", "微信 ¥10", BASE_NOW_MS),
                    countdownSec = 0,
                    onCommit = { activeCommitCount.incrementAndGet() },
                    onDismiss = {},
                    onProgrammaticDismiss = {},
                    onRequestFullEdit = {},
                    commitOnDisplayFailure = false,
                    onDisplayFailed = { activeFailCount.incrementAndGet() },
                )
                awaitMainAndIoCondition { mountedViews.size == 1 }

                // 2. Enqueue 5 rollback-protected items -> item 0 is evicted from queue (MUST call onDisplayFailed, NOT onCommit!).
                for (i in 0 until 5) {
                    controller.showPendingOverlayWithFullEdit(
                        taskId = 10L + i,
                        candidate = sampleCandidate("evict-q-$i", ORIGIN_WECHAT, 1100L + i, "排队$i", "微信 ¥11", BASE_NOW_MS + i),
                        countdownSec = 0,
                        onCommit = { queuedCommitCounts[i].incrementAndGet() },
                        onDismiss = {},
                        onProgrammaticDismiss = {},
                        onRequestFullEdit = {},
                        commitOnDisplayFailure = false,
                        onDisplayFailed = { queuedFailCounts[i].incrementAndGet() },
                    )
                }
                ShadowLooper.idleMainLooper()
                queuedCommitCounts[0].get() shouldBe 0
                queuedFailCounts[0].get() shouldBe 1

                // 3. dismissImmediate drains remaining queued items -> MUST call onDisplayFailed, NEVER onCommit!
                controller.dismissImmediate(notifyDismiss = true).shouldBeTrue()
                ShadowLooper.idleMainLooper()
                activeCommitCount.get() shouldBe 0
                for (i in 0 until 5) {
                    queuedCommitCounts[i].get() shouldBe 0
                    queuedFailCounts[i].get() shouldBe 1
                }
            }
        } finally {
            scope.cancel()
            ShadowSettings.setCanDrawOverlays(true)
        }
    }

    // ============================================================================================
    // P1-1: Rollback task sweep MUST NOT cancel brand-new post-unpause CAPTURING tasks while
    //       still recovering pre-restore interrupted RECOGNIZING tasks to QUEUED.
    // ============================================================================================

    @Test
    fun `P1-1 rollback task sweep recovers pre-restore RECOGNIZING task without cancelling new post-unpause CAPTURING task`() {
        val clock = TestClock(BASE_NOW_MS)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val coordinatorRef = AtomicReference<RestoreCaptureCoordinator?>(null)
        val liveTasksPort = LiveRecognitionTaskPort {
            layerRef.get()?.recognitionTaskPort ?: error("layer not bound")
        }
        val rollbackObservedUnpaused = CompletableDeferred<Unit>()
        val newTaskCreated = CompletableDeferred<Long>()
        val rollbackSweepDone = CompletableDeferred<Unit>()

        val coordinator = RestoreCaptureCoordinator(
            onSnapshotInterruptedTaskIds = {
                liveTasksPort.snapshotNonTerminalTaskIdsForRestore()
            },
            onRollbackRestoreStateWithSnapshot = { candidateTaskIds ->
                try {
                    coordinatorRef.get().shouldNotBeNull().isCapturePaused().shouldBeFalse()
                    rollbackObservedUnpaused.complete(Unit)
                    withTimeout(3_000L) { newTaskCreated.await() }
                    liveTasksPort.recoverInterruptedAfterRestoreRollback(
                        activeRestoredTaskIds = emptySet(),
                        candidateTaskIds = candidateTaskIds,
                    )
                } finally {
                    rollbackObservedUnpaused.complete(Unit)
                    rollbackSweepDone.complete(Unit)
                }
            },
            nowWallMs = clock::nowMillis,
        )
        coordinatorRef.set(coordinator)

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, fileStorage, layer ->
            layerRef.set(layer)
            seedTwoTxnLedger(layer)

            // Pre-restore old RECOGNIZING task with JPEG on disk.
            val oldTaskId = layer.recognitionTaskPort.create(
                Source.OCR, ORIGIN_WECHAT, false, "wx-p11-old-recognizing", clock.nowMillis(),
            )
            layer.recognitionTaskPort.markQueued(oldTaskId, byteArrayOf(1, 2, 3, 4)).shouldBeTrue()
            layer.recognitionTaskPort.markRecognizing(oldTaskId)
            fileStorage.exists(oldTaskId).shouldBeTrue()

            // Coroutine 2 simulates a brand-new capture arriving as soon as global capture unpauses.
            val newProducer = scope.async(Dispatchers.IO) {
                withTimeout(3_000L) { rollbackObservedUnpaused.await() }
                val newTaskId = layer.recognitionTaskPort.create(
                    Source.OCR, ORIGIN_WECHAT, false, "wx-p11-new-capturing", clock.nowMillis(),
                )
                newTaskCreated.complete(newTaskId)
                withTimeout(3_000L) { rollbackSweepDone.await() }
                val queued = layer.recognitionTaskPort.markQueued(newTaskId, byteArrayOf(9, 8, 7, 6))
                newTaskId to queued
            }

            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { throw IllegalStateException("synthetic rollback for P1-1") },
                )
            }

            val (newTaskId, markQueuedOk) = withTimeout(3_000L) { newProducer.await() }
            markQueuedOk.shouldBeTrue()

            val recent = layer.recognitionTaskPort.getRecent(10).associateBy { it.id }
            recent[newTaskId].shouldNotBeNull().status shouldBe RecognitionTaskStatus.QUEUED
            fileStorage.exists(newTaskId).shouldBeTrue()
            recent[oldTaskId].shouldNotBeNull().status shouldBe RecognitionTaskStatus.QUEUED
            fileStorage.exists(oldTaskId).shouldBeTrue()
        }
    }

    @Test
    fun `P1-1 early pre-DB failure still freezes empty snapshot before unpause so new CAPTURING task survives`() {
        val clock = TestClock(BASE_NOW_MS)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val coordinatorRef = AtomicReference<RestoreCaptureCoordinator?>(null)
        val liveTasksPort = LiveRecognitionTaskPort {
            layerRef.get()?.recognitionTaskPort ?: error("layer not bound")
        }
        val rollbackObservedUnpaused = CompletableDeferred<Unit>()
        val newTaskCreated = CompletableDeferred<Long>()
        val rollbackSweepDone = CompletableDeferred<Unit>()

        val coordinator = RestoreCaptureCoordinator(
            onCancelAndDrainQueue = {
                throw IllegalStateException("synthetic early failure before snapshot step")
            },
            onSnapshotInterruptedTaskIds = {
                liveTasksPort.snapshotNonTerminalTaskIdsForRestore()
            },
            onRollbackRestoreStateWithSnapshot = { candidateTaskIds ->
                try {
                    coordinatorRef.get().shouldNotBeNull().isCapturePaused().shouldBeFalse()
                    candidateTaskIds shouldBe emptySet()
                    rollbackObservedUnpaused.complete(Unit)
                    withTimeout(3_000L) { newTaskCreated.await() }
                    liveTasksPort.recoverInterruptedAfterRestoreRollback(
                        activeRestoredTaskIds = emptySet(),
                        candidateTaskIds = candidateTaskIds,
                    )
                } finally {
                    rollbackObservedUnpaused.complete(Unit)
                    rollbackSweepDone.complete(Unit)
                }
            },
            nowWallMs = clock::nowMillis,
        )
        coordinatorRef.set(coordinator)

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, fileStorage, layer ->
            layerRef.set(layer)
            seedTwoTxnLedger(layer)

            val newProducer = scope.async(Dispatchers.IO) {
                withTimeout(3_000L) { rollbackObservedUnpaused.await() }
                val newTaskId = layer.recognitionTaskPort.create(
                    Source.OCR, ORIGIN_WECHAT, false, "wx-p11-early-fail-new", clock.nowMillis(),
                )
                newTaskCreated.complete(newTaskId)
                withTimeout(3_000L) { rollbackSweepDone.await() }
                val queued = layer.recognitionTaskPort.markQueued(newTaskId, byteArrayOf(5, 4, 3, 2))
                newTaskId to queued
            }

            shouldThrow<IllegalStateException> {
                coordinator.runFencedRestore(
                    restoreDb = { error("should never reach restoreDb") },
                )
            }

            val (newTaskId, markQueuedOk) = withTimeout(3_000L) { newProducer.await() }
            markQueuedOk.shouldBeTrue()
            layer.recognitionTaskPort.getRecent(10).first { it.id == newTaskId }.status shouldBe RecognitionTaskStatus.QUEUED
            fileStorage.exists(newTaskId).shouldBeTrue()
        }
    }

    @Test
    fun `P1-1 double SQLiteDatabaseLockedException in snapshot fails safe to emptySet so post-unpause CAPTURING task survives`() {
        val clock = TestClock(BASE_NOW_MS)
        val layerRef = AtomicReference<QingJianDataLayer?>(null)
        val coordinatorRef = AtomicReference<RestoreCaptureCoordinator?>(null)
        val liveTasksPort = LiveRecognitionTaskPort {
            layerRef.get()?.recognitionTaskPort ?: error("layer not bound")
        }
        val snapshotAttempts = AtomicInteger(0)
        val observedCandidatesRef = AtomicReference<Set<Long>?>(null)
        val rollbackObservedUnpaused = CompletableDeferred<Unit>()
        val newTaskCreated = CompletableDeferred<Long>()
        val rollbackSweepDone = CompletableDeferred<Unit>()

        val coordinator = RestoreCaptureCoordinator(
            onSnapshotInterruptedTaskIds = {
                val attempt = snapshotAttempts.incrementAndGet()
                throw SQLiteDatabaseLockedException("synthetic db lock on snapshot attempt #$attempt")
            },
            onRollbackRestoreStateWithSnapshot = { candidateTaskIds ->
                try {
                    coordinatorRef.get().shouldNotBeNull().isCapturePaused().shouldBeFalse()
                    observedCandidatesRef.set(candidateTaskIds)
                    rollbackObservedUnpaused.complete(Unit)
                    withTimeout(3_000L) { newTaskCreated.await() }
                    liveTasksPort.recoverInterruptedAfterRestoreRollback(
                        activeRestoredTaskIds = emptySet(),
                        candidateTaskIds = candidateTaskIds,
                    )
                } finally {
                    rollbackObservedUnpaused.complete(Unit)
                    rollbackSweepDone.complete(Unit)
                }
            },
            nowWallMs = clock::nowMillis,
        )
        coordinatorRef.set(coordinator)

        withRealLayer(generationPort = coordinator, clock = clock) { scope, _, fileStorage, layer ->
            layerRef.set(layer)
            seedTwoTxnLedger(layer)

            val jpegBytes = byteArrayOf(7, 6, 5, 4)
            val newProducer = scope.async(Dispatchers.IO) {
                withTimeout(3_000L) { rollbackObservedUnpaused.await() }
                val newTaskId = layer.recognitionTaskPort.create(
                    Source.OCR, ORIGIN_WECHAT, false, "wx-p11-r5-double-lock-new", clock.nowMillis(),
                )
                newTaskCreated.complete(newTaskId)
                withTimeout(3_000L) { rollbackSweepDone.await() }
                val queued = layer.recognitionTaskPort.markQueued(newTaskId, jpegBytes)
                newTaskId to queued
            }

            shouldThrow<SQLiteDatabaseLockedException> {
                coordinator.runFencedRestore(
                    restoreDb = { error("should never reach restoreDb") },
                )
            }

            snapshotAttempts.get() shouldBe 2
            val (newTaskId, markQueuedOk) = withTimeout(3_000L) { newProducer.await() }
            markQueuedOk.shouldBeTrue()
            observedCandidatesRef.get() shouldBe emptySet()
            layer.recognitionTaskPort.getRecent(10).first { it.id == newTaskId }.status shouldBe RecognitionTaskStatus.QUEUED
            fileStorage.exists(newTaskId).shouldBeTrue()
            fileStorage.read(newTaskId)?.contentEquals(jpegBytes).shouldBe(true)
        }
    }
}

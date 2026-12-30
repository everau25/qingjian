/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.mine

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.capture.RestoreCaptureCoordinator
import com.evenau25.qingjian.core.Direction
import com.evenau25.qingjian.core.bookkeeping.AccountType
import com.evenau25.qingjian.core.bookkeeping.DecodedBackup
import com.evenau25.qingjian.core.bookkeeping.PlainBackupCodec
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.db.QingJianDatabase
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.repo.DataStoreAppLockRepository
import com.evenau25.qingjian.data.repo.FileTaskImageStorage
import com.evenau25.qingjian.diag.DiagnosticAppVersion
import com.evenau25.qingjian.diag.DiagnosticBundleExporter
import com.evenau25.qingjian.diag.DiagnosticDeviceInfo
import com.evenau25.qingjian.diag.DiagnosticRootStatus
import com.evenau25.qingjian.domain.model.Account
import com.evenau25.qingjian.domain.model.Category
import com.evenau25.qingjian.domain.model.Ledger
import com.evenau25.qingjian.domain.model.normalizeAccountName
import com.evenau25.qingjian.domain.port.CaptureGenerationPort
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.usecase.TransactionDraft
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ui.add.AddDraftStore
import com.evenau25.qingjian.ui.add.SavedAddDraft
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Round-4 regression tests for Codex findings P2-1 and P2-2 using real Room SQLite,
 * real [DataBackupImportActions.gate], real [DataBackupRestoreSupport.runBackupRestoreExclusive],
 * real [RestoreCaptureCoordinator], and real [DiagnosticBundleExporter]:
 * - P2-1: Post-commit cleanup cancellation must still deliver the partial-cleanup notice once to
 *   the alive UI path; ordinary cleanup exceptions must deliver it once without duplicates;
 *   clean success and pre-commit failures must each deliver their own message once; disposed UI
 *   must neither receive callbacks nor leak stale notices to future screens.
 * - P2-2: Post-commit cleanup diagnostic events persisted to Room and exported via default
 *   full-redaction diagnostic bundle must contain only controlled `stage` and `errorType` fields
 *   with zero free-text exception message leakage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupRestoreCleanupR4RegressionTest {

    private companion object {
        val dbSeq = AtomicInteger(0)
        const val BASE_NOW_MS = 1_786_600_000_000L
        const val SYNTHETIC_PII_MESSAGE = "Could not load Alice Smith from Acme Dental"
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

    private class FixedClock(initialMs: Long = BASE_NOW_MS) : ClockPort {
        private val now = AtomicLong(initialMs)
        override fun nowMillis(): Long = now.get()
        override fun today(zoneId: ZoneId): LocalDate = Instant.ofEpochMilli(now.get()).atZone(zoneId).toLocalDate()
        override fun zoneId(): ZoneId = ZoneId.of("Asia/Shanghai")
        override fun elapsedRealtimeMs(): Long = 10_000L
    }

    private fun withRealLayer(
        generationPort: CaptureGenerationPort = CaptureGenerationPort.Unfenced,
        dataStore: FaultableDataStore = FaultableDataStore(),
        clock: FixedClock = FixedClock(),
        block: suspend (
            dataStore: FaultableDataStore,
            layer: QingJianDataLayer,
        ) -> Unit,
    ) {
        LocalOcrResultCache.clear()
        AddDraftStore.clear()
        val context: Context = ApplicationProvider.getApplicationContext()
        val seq = dbSeq.incrementAndGet()
        val dbName = "qj_r4_p2_${System.nanoTime()}_$seq.db"
        val cacheDir = File(context.cacheDir, "r4_p2_imgs_$seq").apply { mkdirs() }
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val prefsRepo = AppPreferencesRepository(dataStore = dataStore, scope = prefsScope)
        val db = QingJianDatabase.open(context, dbName = dbName)
        val layer = QingJianDataLayer(
            database = db,
            preferencesRepository = prefsRepo,
            appLockRepository = DataStoreAppLockRepository(
                dataStore = prefsRepo.dataStore,
                corruptionRecoveryGate = prefsRepo.corruptionRecoveryGate,
            ),
            alarmScheduler = AlarmScheduler(context),
            diagnosticExporter = DiagnosticBundleExporter.forContext(context),
            taskImageStorage = FileTaskImageStorage(cacheDir),
            clock = clock,
            captureGenerationPort = generationPort,
        )
        try {
            runBlocking(Dispatchers.Default) {
                prefsRepo.awaitLoaded()
                block(dataStore, layer)
            }
        } finally {
            prefsScope.cancel()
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
        layer.accountRepository.upsert(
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
        val json = layer.backupRestoreUseCase.exportJson("1.3.0")
        return PlainBackupCodec.decode(json)
    }

    private suspend fun addPostBackupDirtyTransaction(layer: QingJianDataLayer) {
        val ledgerId = layer.ledgerRepository.getDefault().shouldNotBeNull().id
        val foodCatId = layer.categoryRepository.getAll().first().id
        val abcAccId = layer.accountRepository.getByUid("a-abc").shouldNotBeNull().id
        layer.commitTransactionUseCase.add(
            TransactionDraft(
                ledgerId = ledgerId,
                type = TransactionKind.EXPENSE,
                amountCents = 5_000L,
                categoryId = foodCatId,
                accountId = abcAccId,
                merchant = "恢复前临时账单",
                occurredAtMs = BASE_NOW_MS - 10_000L,
            ),
        )
        layer.transactionRepository.getAll() shouldHaveSize 3
        layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 95_000L
    }

    private fun saveStaleDraft() {
        AddDraftStore.save(
            SavedAddDraft(
                kind = TransactionKind.EXPENSE,
                amountCents = 1_500L,
                categoryId = null,
                accountId = null,
                toAccountId = null,
                ledgerId = null,
                refundOfId = null,
                merchant = "旧草稿",
                note = "",
                occurredAtMs = BASE_NOW_MS - 5_000L,
            ),
        )
    }

    @Test
    fun `P2-1 Case A post-commit cleanup CancellationException delivers partial-cleanup notice once while keeping UI alive and 2 bills restored`() {
        for (cancelSite in listOf("clear_transient_ui", "remap_prefs")) {
            val clock = FixedClock(BASE_NOW_MS)
            val dataStore = FaultableDataStore()
            val coordinator = RestoreCaptureCoordinator(nowWallMs = clock::nowMillis)
            withRealLayer(generationPort = coordinator, dataStore = dataStore, clock = clock) { _, layer ->
                val backup = seedTwoTxnLedgerAndExportBackup(layer)
                addPostBackupDirtyTransaction(layer)
                saveStaleDraft()
                if (cancelSite == "remap_prefs") {
                    layer.preferencesRepository.setActiveLedgerId(999L)
                    dataStore.onUpdateData = { throw CancellationException("cancelled during remap_prefs") }
                }

                val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val uiJob = SupervisorJob()
                val uiScope = CoroutineScope(uiJob + Dispatchers.Default)
                try {
                    val uiMessages = CopyOnWriteArrayList<String>()
                    val refreshCount = AtomicInteger(0)

                    // Mirror DataBackupImportScreen's LaunchedEffect collecting partialCleanupNotices.
                    val noticeCollector = uiScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        DataBackupRestoreSupport.partialCleanupNotices.collect { notice ->
                            refreshCount.incrementAndGet()
                            uiMessages.add(notice)
                        }
                    }

                    val deferred = DataBackupRestoreSupport.runBackupRestoreExclusive(
                        appScope = appScope,
                        uiScope = uiScope,
                        data = layer,
                        decoded = backup,
                        restoreCoordinator = coordinator,
                        onClearFilters = {
                            if (cancelSite == "clear_transient_ui") {
                                throw CancellationException("cancelled during clear_transient_ui")
                            }
                        },
                        onRefreshUi = { refreshCount.incrementAndGet() },
                        onUiMessage = { msg -> uiMessages.add(msg) },
                    ).shouldNotBeNull()

                    deferred.join()
                    uiJob.children.filter { it !== noticeCollector }.forEach { it.join() }
                    withTimeoutOrNull(2_000L) {
                        while (uiMessages.isEmpty()) delay(10L)
                    }
                    delay(100L)

                    deferred.isCancelled.shouldBeTrue()
                    DataBackupImportActions.gate.busy.value.shouldBeFalse()
                    coordinator.isCapturePaused().shouldBeFalse()
                    uiScope.isActive.shouldBeTrue()
                    AddDraftStore.peek().shouldBeNull()
                    layer.transactionRepository.getAll() shouldHaveSize 2
                    layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
                    uiMessages shouldContainExactly listOf(DataBackupImportActions.RESTORE_PARTIAL_CLEANUP_MESSAGE)
                    refreshCount.get() shouldBe 1
                } finally {
                    dataStore.onUpdateData = null
                    uiScope.cancel()
                    appScope.cancel()
                }
            }
        }
    }

    @Test
    fun `P2-1 Case B ordinary IOException in onClearFilters or remap_prefs delivers partial-cleanup notice exactly once without duplicates`() {
        for (faultSite in listOf("clear_transient_ui", "remap_prefs", "both")) {
            val clock = FixedClock(BASE_NOW_MS)
            val dataStore = FaultableDataStore()
            val coordinator = RestoreCaptureCoordinator(nowWallMs = clock::nowMillis)
            withRealLayer(generationPort = coordinator, dataStore = dataStore, clock = clock) { _, layer ->
                val backup = seedTwoTxnLedgerAndExportBackup(layer)
                addPostBackupDirtyTransaction(layer)
                saveStaleDraft()
                if (faultSite == "remap_prefs" || faultSite == "both") {
                    layer.preferencesRepository.setActiveLedgerId(999L)
                    dataStore.onUpdateData = { throw IOException("synthetic pref remap IO failure") }
                }

                val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val uiJob = SupervisorJob()
                val uiScope = CoroutineScope(uiJob + Dispatchers.Default)
                try {
                    val uiMessages = CopyOnWriteArrayList<String>()
                    val refreshCount = AtomicInteger(0)

                    val noticeCollector = uiScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        DataBackupRestoreSupport.partialCleanupNotices.collect { notice ->
                            refreshCount.incrementAndGet()
                            uiMessages.add(notice)
                        }
                    }

                    val deferred = DataBackupRestoreSupport.runBackupRestoreExclusive(
                        appScope = appScope,
                        uiScope = uiScope,
                        data = layer,
                        decoded = backup,
                        restoreCoordinator = coordinator,
                        onClearFilters = {
                            if (faultSite == "clear_transient_ui" || faultSite == "both") {
                                throw IOException("synthetic filter clear IO failure")
                            }
                        },
                        onRefreshUi = { refreshCount.incrementAndGet() },
                        onUiMessage = { msg -> uiMessages.add(msg) },
                    ).shouldNotBeNull()

                    deferred.join()
                    uiJob.children.filter { it !== noticeCollector }.forEach { it.join() }
                    withTimeoutOrNull(2_000L) {
                        while (uiMessages.isEmpty()) delay(10L)
                    }
                    delay(100L)

                    DataBackupImportActions.gate.busy.value.shouldBeFalse()
                    coordinator.isCapturePaused().shouldBeFalse()
                    AddDraftStore.peek().shouldBeNull()
                    layer.transactionRepository.getAll() shouldHaveSize 2
                    layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L
                    uiMessages shouldContainExactly listOf(DataBackupImportActions.RESTORE_PARTIAL_CLEANUP_MESSAGE)
                } finally {
                    dataStore.onUpdateData = null
                    uiScope.cancel()
                    appScope.cancel()
                }
            }
        }
    }

    @Test
    fun `P2-1 Case C clean success delivers normal message once, pre-commit failure delivers failure once, and disposed UI receives zero stale notices`() {
        val clock = FixedClock(BASE_NOW_MS)
        val coordinator = RestoreCaptureCoordinator(nowWallMs = clock::nowMillis)
        withRealLayer(generationPort = coordinator, clock = clock) { _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            addPostBackupDirtyTransaction(layer)
            saveStaleDraft()

            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val uiJob = SupervisorJob()
            val uiScope = CoroutineScope(uiJob + Dispatchers.Default)
            try {
                val activeMessages = CopyOnWriteArrayList<String>()
                val noticeCollector = uiScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    DataBackupRestoreSupport.partialCleanupNotices.collect { notice ->
                        activeMessages.add(notice)
                    }
                }

                // 1. Clean success delivers exactly 1 normal completion message.
                val clearFilterCalls = AtomicInteger(0)
                val refreshCalls = AtomicInteger(0)
                val okDeferred = DataBackupRestoreSupport.runBackupRestoreExclusive(
                    appScope = appScope,
                    uiScope = uiScope,
                    data = layer,
                    decoded = backup,
                    restoreCoordinator = coordinator,
                    onClearFilters = { clearFilterCalls.incrementAndGet() },
                    onRefreshUi = { refreshCalls.incrementAndGet() },
                    onUiMessage = { msg -> activeMessages.add(msg) },
                ).shouldNotBeNull()

                okDeferred.join()
                uiJob.children.filter { it !== noticeCollector }.forEach { it.join() }
                delay(80L)

                DataBackupImportActions.gate.busy.value.shouldBeFalse()
                clearFilterCalls.get() shouldBe 1
                refreshCalls.get() shouldBe 1
                AddDraftStore.peek().shouldBeNull()
                layer.transactionRepository.getAll() shouldHaveSize 2
                activeMessages shouldContainExactly listOf("恢复完成：2 笔账单、2 个账户")
                activeMessages.clear()

                // 2. Pre-commit failure (null data layer) delivers exactly 1 failure message and preserves DB.
                val failRefreshCalls = AtomicInteger(0)
                val failDeferred = DataBackupRestoreSupport.runBackupRestoreExclusive(
                    appScope = appScope,
                    uiScope = uiScope,
                    data = null,
                    decoded = backup,
                    restoreCoordinator = coordinator,
                    onClearFilters = { error("must not clear filters on pre-commit failure") },
                    onRefreshUi = { failRefreshCalls.incrementAndGet() },
                    onUiMessage = { msg -> activeMessages.add(msg) },
                ).shouldNotBeNull()

                failDeferred.join()
                uiJob.children.filter { it !== noticeCollector }.forEach { it.join() }
                delay(80L)

                DataBackupImportActions.gate.busy.value.shouldBeFalse()
                failRefreshCalls.get() shouldBe 1
                activeMessages shouldHaveSize 1
                activeMessages.single() shouldContain "恢复失败"
                layer.transactionRepository.getAll() shouldHaveSize 2
                activeMessages.clear()

                // 3. Pre-commit cancellation produces 0 false partial-cleanup notices.
                val preCommitCancelCoordinator = RestoreCaptureCoordinator(
                    onPauseAndDrainProducers = { throw CancellationException("cancelled before commit") },
                    nowWallMs = clock::nowMillis,
                )
                val cancelDeferred = DataBackupRestoreSupport.runBackupRestoreExclusive(
                    appScope = appScope,
                    uiScope = uiScope,
                    data = layer,
                    decoded = backup,
                    restoreCoordinator = preCommitCancelCoordinator,
                    onClearFilters = {},
                    onRefreshUi = {},
                    onUiMessage = { msg -> activeMessages.add(msg) },
                ).shouldNotBeNull()

                cancelDeferred.join()
                uiJob.children.filter { it !== noticeCollector }.forEach { it.join() }
                delay(80L)

                cancelDeferred.isCancelled.shouldBeTrue()
                DataBackupImportActions.gate.busy.value.shouldBeFalse()
                preCommitCancelCoordinator.isCapturePaused().shouldBeFalse()
                activeMessages.shouldBeEmpty()

                // 4. Disposed UI receives 0 callbacks on post-commit cancellation and replay=0 leaks nothing to next screen.
                val disposedMessages = CopyOnWriteArrayList<String>()
                val disposedUiJob = SupervisorJob()
                val disposedUiScope = CoroutineScope(disposedUiJob + Dispatchers.Default)
                disposedUiScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    DataBackupRestoreSupport.partialCleanupNotices.collect { disposedMessages.add(it) }
                }
                noticeCollector.cancelAndJoin()
                disposedUiJob.cancelAndJoin()

                val disposedDeferred = DataBackupRestoreSupport.runBackupRestoreExclusive(
                    appScope = appScope,
                    uiScope = disposedUiScope,
                    data = layer,
                    decoded = backup,
                    restoreCoordinator = coordinator,
                    onClearFilters = { throw CancellationException("cancelled after UI disposed") },
                    onRefreshUi = {},
                    onUiMessage = { disposedMessages.add(it) },
                ).shouldNotBeNull()

                disposedDeferred.join()
                delay(80L)

                disposedDeferred.isCancelled.shouldBeTrue()
                DataBackupImportActions.gate.busy.value.shouldBeFalse()
                disposedMessages.shouldBeEmpty()

                val futureScreenMessages = CopyOnWriteArrayList<String>()
                val futureCollector = uiScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    DataBackupRestoreSupport.partialCleanupNotices.collect { futureScreenMessages.add(it) }
                }
                delay(80L)
                futureScreenMessages.shouldBeEmpty()
                futureCollector.cancel()
            } finally {
                uiScope.cancel()
                appScope.cancel()
            }
        }
    }

    @Test
    fun `P2-1 production DataBackupImportScreen wires independent partial-cleanup notice channel`() {
        val repoRoot = locateRepoRoot()
        val screenSrc = File(
            repoRoot,
            "app/src/main/java/com/evenau25/qingjian/ui/mine/DataBackupImportScreen.kt",
        ).readText(Charsets.UTF_8)

        screenSrc shouldContain "viewModel::clearFilters"
        screenSrc shouldContain "DataBackupRestoreSupport.runBackupRestoreExclusive"
        screenSrc shouldContain "DataBackupRestoreSupport.partialCleanupNotices"
        screenSrc shouldContain "LaunchedEffect("
    }

    @Test
    fun `P2-2 cleanup diagnostics in remap_prefs and clear_transient_ui persist only stage and errorType with zero message leakage in Room and exported bundle`() {
        val clock = FixedClock(BASE_NOW_MS)
        val dataStore = FaultableDataStore()
        val coordinator = RestoreCaptureCoordinator(nowWallMs = clock::nowMillis)
        withRealLayer(generationPort = coordinator, dataStore = dataStore, clock = clock) { _, layer ->
            val backup = seedTwoTxnLedgerAndExportBackup(layer)
            addPostBackupDirtyTransaction(layer)

            // Force remapLedgerPreferencesAfterRestore to invoke DataStore.updateData so remap_prefs fails.
            layer.preferencesRepository.setActiveLedgerId(999L)
            dataStore.onUpdateData = { throw IOException(SYNTHETIC_PII_MESSAGE) }

            val resultMsg = try {
                DataBackupImportActions.restoreBackup(
                    data = layer,
                    decoded = backup,
                    restoreCoordinator = coordinator,
                    onClearFilters = { throw IOException(SYNTHETIC_PII_MESSAGE) },
                )
            } finally {
                dataStore.onUpdateData = null
            }

            resultMsg shouldBe DataBackupImportActions.RESTORE_PARTIAL_CLEANUP_MESSAGE
            layer.transactionRepository.getAll() shouldHaveSize 2
            layer.accountRepository.getByUid("a-abc").shouldNotBeNull().balanceCents shouldBe 100_000L

            // 1. Inspect persisted Room DiagnosticEvent rows directly.
            val recentEvents = layer.diagnosticRepository.getRecent(50)
            val cleanupEvents = recentEvents.filter {
                it.channel == "backup_restore" && it.outcome == "partial_cleanup_error"
            }
            cleanupEvents shouldHaveSize 2
            cleanupEvents.map { it.stage }.toSet() shouldBe setOf("remap_prefs", "clear_transient_ui")

            for (event in cleanupEvents) {
                event.detailsJson shouldNotContain "Alice Smith"
                event.detailsJson shouldNotContain "Acme Dental"
                event.detailsJson shouldNotContain "summary"

                val parsed = Json.parseToJsonElement(event.detailsJson).jsonObject
                parsed.keys shouldBe setOf("stage", "errorType")
                parsed["stage"]?.jsonPrimitive?.contentOrNull shouldBe event.stage
                parsed["errorType"]?.jsonPrimitive?.contentOrNull shouldBe "IOException"
            }

            // 2. Build & serialize default full-redaction diagnostic bundle and assert zero leakage.
            val bundle = layer.diagnosticExporter.buildBundle(
                appVersion = DiagnosticAppVersion(
                    versionName = "1.3.0",
                    versionCode = 130,
                    applicationId = "com.evenau25.qingjian",
                ),
                device = DiagnosticDeviceInfo(
                    manufacturer = "Test",
                    brand = "Test",
                    model = "TestModel",
                    androidVersion = "14",
                    sdkInt = 34,
                ),
                rootStatus = DiagnosticRootStatus(),
                recentTrace = emptyList(),
                diagnosticEvents = recentEvents,
                recentCrashes = emptyList(),
                fullRedaction = true,
            )
            val bundleJson = layer.diagnosticExporter.toJson(bundle)

            bundleJson shouldNotContain "Alice Smith"
            bundleJson shouldNotContain "Acme Dental"
            bundleJson shouldNotContain "summary"

            val exportedCleanupEvents = bundle.diagnosticEvents.filter {
                it.channel == "backup_restore" && it.outcome == "partial_cleanup_error"
            }
            exportedCleanupEvents shouldHaveSize 2
            exportedCleanupEvents.map { it.stage }.toSet() shouldBe setOf("remap_prefs", "clear_transient_ui")
            for (exported in exportedCleanupEvents) {
                val parsed = Json.parseToJsonElement(exported.detailsJson).jsonObject
                parsed.keys shouldBe setOf("stage", "errorType")
                parsed["stage"]?.jsonPrimitive?.contentOrNull shouldBe exported.stage
                parsed["errorType"]?.jsonPrimitive?.contentOrNull shouldBe "IOException"
            }
        }
    }

    @Test
    fun `P2-2 formatBackupRestoreCleanupErrorJson enforces strict stage whitelist and errorType sanitizer`() {
        val whitelistedStages = listOf(
            "purge_images",
            "remap_prefs",
            "reschedule_alarms",
            "clear_transient_ui",
        )
        for (stage in whitelistedStages) {
            val raw = formatBackupRestoreCleanupErrorJson(stage, IOException(SYNTHETIC_PII_MESSAGE))
            raw shouldNotContain "Alice Smith"
            raw shouldNotContain "Acme Dental"
            raw shouldNotContain "summary"
            val parsed = Json.parseToJsonElement(raw).jsonObject
            parsed.keys shouldBe setOf("stage", "errorType")
            parsed["stage"]?.jsonPrimitive?.contentOrNull shouldBe stage
            parsed["errorType"]?.jsonPrimitive?.contentOrNull shouldBe "IOException"
        }

        // Unrecognized/PII stage falls back to "unknown"; anonymous subclass falls back to "Throwable".
        val anonymousErr = object : IOException(SYNTHETIC_PII_MESSAGE) {}
        val fallbackRaw = formatBackupRestoreCleanupErrorJson("Alice Smith \"injected\"", anonymousErr)
        fallbackRaw shouldNotContain "Alice Smith"
        fallbackRaw shouldNotContain "Acme Dental"
        fallbackRaw shouldNotContain "injected"
        fallbackRaw shouldNotContain "summary"
        val fallbackObj = Json.parseToJsonElement(fallbackRaw).jsonObject
        fallbackObj.keys shouldBe setOf("stage", "errorType")
        fallbackObj["stage"]?.jsonPrimitive?.contentOrNull shouldBe "unknown"
        fallbackObj["errorType"]?.jsonPrimitive?.contentOrNull shouldBe "Throwable"
    }

    private fun locateRepoRoot(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "settings.gradle.kts").isFile && File(current, "app/build.gradle.kts").isFile) {
                return current
            }
            val child = File(current, "qingjian")
            if (File(child, "settings.gradle.kts").isFile && File(child, "app/build.gradle.kts").isFile) {
                return child
            }
            current = current.parentFile
        }
        error("Unable to locate qingjian repository root from user.dir=${System.getProperty("user.dir")}")
    }
}

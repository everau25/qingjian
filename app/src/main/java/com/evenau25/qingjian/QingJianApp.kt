/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.alarm.QingJianAppHost
import com.evenau25.qingjian.capture.AlarmRescheduleCallback
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureHealth
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.capture.PaymentRecognitionQueue
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.capture.ShakeRuntime
import com.evenau25.qingjian.capture.TaskImageCache
import com.evenau25.qingjian.core.Capture
import com.evenau25.qingjian.core.ParsedBill
import com.evenau25.qingjian.core.Source
import com.evenau25.qingjian.core.bookkeeping.TransactionKind
import com.evenau25.qingjian.data.AndroidClockPort
import com.evenau25.qingjian.data.DataOpenResult
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.data.repo.RoomTransactionRepository
import com.evenau25.qingjian.diag.CrashBlackboxHandler
import com.evenau25.qingjian.diag.CrashLogStore
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.diag.ManualDebugSessionBundle
import com.evenau25.qingjian.domain.model.DiagnosticEvent
import com.evenau25.qingjian.domain.model.RecognitionTaskStatus
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureIngestResult
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CapturePrepOutcome
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.CapturedTxSummary
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.QueuedTaskDescriptor
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.usecase.RunRecurringUseCase
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.ocr.RecognitionSession
import com.evenau25.qingjian.root.RootCaptureService
import com.evenau25.qingjian.root.RootHealthWatchdog
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.ui.overlay.DebugFloatingPillController
import com.evenau25.qingjian.ui.overlay.OverlayFeedbackController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** In-process handoff payload from the floating overlay "完整编辑" action (never placed in Intent extras). */
data class CaptureAddPrefill(
    val type: TransactionKind,
    val amountCents: Long,
    val ledgerId: Long,
    val categoryId: Long?,
    val accountId: Long?,
    val refundOfId: Long?,
    val merchant: String,
    val note: String,
    val occurredAtMs: Long,
)

/**
 * Application-wide dependency container implementing [CaptureRuntimeHost] and [QingJianAppHost].
 * Installs [CrashBlackboxHandler] first, guards Room opening via [QingJianDataLayer.openGuarded],
 * and halts all DB/Root initialization if a schema downgrade is detected.
 */
class QingJianApp : Application(), CaptureRuntimeHost, QingJianAppHost {

    override val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val clock: ClockPort = AndroidClockPort

    lateinit var crashLogStore: CrashLogStore
        private set

    override lateinit var preferencesRepository: AppPreferencesRepository
        private set

    override lateinit var alarmScheduler: AlarmScheduler
        private set

    private val _dataOpenResult = MutableStateFlow<DataOpenResult?>(null)
    val dataOpenResult: StateFlow<DataOpenResult?> = _dataOpenResult.asStateFlow()

    private val _rootHealthy = MutableStateFlow<Boolean?>(null)
    val rootHealthy: StateFlow<Boolean?> = _rootHealthy.asStateFlow()

    private val _captureRevision = MutableStateFlow(0L)
    val captureRevision: StateFlow<Long> = _captureRevision.asStateFlow()

    @Volatile
    private var readyData: QingJianDataLayer? = null

    val dataLayer: QingJianDataLayer?
        get() = readyData

    override val isDatabaseAvailable: Boolean
        get() = readyData != null

    override val runRecurringUseCase: RunRecurringUseCase?
        get() = readyData?.runRecurringUseCase

    override val recurringRepository: RecurringRepositoryPort?
        get() = readyData?.recurringRepository

    override val transactionRepository: RoomTransactionRepository?
        get() = readyData?.transactionRepository

    override lateinit var captureLedger: CaptureLedgerPort
        private set

    override lateinit var recognitionTasks: RecognitionTaskPort
        private set

    lateinit var overlayController: OverlayFeedbackController
        private set

    override val captureFeedback: CaptureFeedbackPort
        get() = overlayController

    override lateinit var ocrClient: OcrClient
        private set

    override lateinit var recognitionSession: RecognitionSession
        private set

    override lateinit var taskImageCache: TaskImageCache
        private set

    override lateinit var liveUpdate: RecognitionLiveUpdate
        private set

    override lateinit var captureHealth: CaptureHealth
        private set

    override lateinit var shakeRuntime: ShakeRuntime
        private set

    override lateinit var rootHealthWatchdog: RootHealthWatchdog
        private set

    override lateinit var captureQueue: PaymentRecognitionQueue
        private set

    override var alarmRescheduler: AlarmRescheduleCallback = AlarmRescheduleCallback {}
        private set

    override var diagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink.NoOp
        private set

    override var taskRecovery: Deferred<Unit> = CompletableDeferred(Unit)
        private set

    override val manualDebugRecorder: ManualDebugRecorder = ManualDebugRecorder()

    lateinit var debugFloatingPill: DebugFloatingPillController
        private set

    override val notificationSmallIconRes: Int
        get() = R.drawable.ic_stat_qingjian

    private val globalAutoGen = AtomicLong(0L)
    private val pkgAutoGen = ConcurrentHashMap<String, AtomicLong>()
    private val shakeGen = AtomicLong(0L)
    private val prefillSeq = AtomicLong(0L)
    private val pendingPrefill = AtomicReference<Pair<Long, CaptureAddPrefill>?>(null)

    override fun onCreate() {
        super.onCreate()
        crashLogStore = CrashBlackboxHandler.install(this)
        preferencesRepository = AppPreferencesRepository.create(this, applicationScope)
        liveUpdate = RecognitionLiveUpdate(this)
        recognitionSession = RecognitionSession()
        taskImageCache = TaskImageCache(this)
        ocrClient = OcrClient(this)
        shakeRuntime = ShakeRuntime(this)
        rootHealthWatchdog = RootHealthWatchdog(this)
        captureHealth = CaptureHealth(this)
        debugFloatingPill = DebugFloatingPillController(
            context = this,
            scope = applicationScope,
            recorder = manualDebugRecorder,
            onStopRequested = {
                stopManualDebugSession()
                runCatching { startActivity(createRootCenterIntent()) }
            },
        )

        when (val opened = QingJianDataLayer.openGuarded(this, preferencesRepository, crashLogStore = crashLogStore)) {
            is DataOpenResult.DowngradeBlocked -> {
                alarmScheduler = AlarmScheduler(this)
                captureLedger = DisabledCaptureLedgerPort
                recognitionTasks = DisabledRecognitionTaskPort
                overlayController = buildOverlayController(data = null)
                captureQueue = PaymentRecognitionQueue(this) { false }
                taskRecovery = CompletableDeferred(Unit)
                _dataOpenResult.value = opened
            }
            is DataOpenResult.Ready -> {
                val data = opened.data
                readyData = data
                alarmScheduler = data.alarmScheduler
                captureLedger = LedgerOverrideCapturePort(data.capturePipelineUseCase) {
                    val targetId = preferencesRepository.current.autoCaptureLedgerId
                    if (targetId > 0L && data.ledgerRepository.getById(targetId) != null) targetId else null
                }
                recognitionTasks = data.recognitionTaskPort
                diagnostics = CaptureDiagnosticSink { category, stage, outcome, detailJson ->
                    applicationScope.launch(Dispatchers.IO) {
                        runCatching {
                            data.diagnosticRepository.append(
                                DiagnosticEvent(
                                    atMs = clock.nowMillis(),
                                    channel = category,
                                    stage = stage,
                                    outcome = outcome,
                                    detailsJson = detailJson,
                                ),
                            )
                        }
                    }
                }
                alarmRescheduler = AlarmRescheduleCallback { data.rescheduleAllAlarms() }
                overlayController = buildOverlayController(data = data)
                captureQueue = PaymentRecognitionQueue(this) { RootPrivilegeManager.isRootEverAuthorized(this) }
                _dataOpenResult.value = opened
                taskRecovery = applicationScope.async(Dispatchers.IO) {
                    runCatching { data.runStartupHousekeeping() }
                    runCatching { captureQueue.resume() }
                    refreshRootHealth()
                }
            }
        }

        applicationScope.launch {
            preferencesRepository.state.collect { refreshRootHealth() }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            applicationScope.launch(Dispatchers.IO) {
                LocalInferenceGate.shared.releaseWarmEngine()
                LocalOcrResultCache.clear()
            }
        }
    }

    override fun settingsSnapshot(): CaptureSettingsSnapshot {
        if (!isDatabaseAvailable) return CaptureSettingsSnapshot()
        val prefs = preferencesRepository.current
        return CaptureSettingsSnapshot(
            autoBookkeepingEnabled = prefs.autoBookkeepingEnabled,
            enabledPaymentApps = prefs.enabledPaymentApps,
            bankNotifyEnabled = prefs.bankNotifyEnabled,
            enabledBankNotifyIds = prefs.enabledBankNotifyIds,
            shakeEnabled = prefs.shakeEnabled,
            bootAutoRestoreEnabled = prefs.bootAutoRestoreEnabled,
            overlayEnabled = prefs.feedbackStyle != FeedbackStyle.LIVE_ONLY,
            overlayCountdownSec = prefs.overlayCountdownSec,
            liveUpdateEnabled = prefs.feedbackStyle != FeedbackStyle.OVERLAY_ONLY,
        )
    }

    override suspend fun awaitPreferencesLoaded() {
        preferencesRepository.awaitLoaded()
    }

    override fun arePreferencesLoaded(): Boolean = preferencesRepository.isLoaded.value

    override fun setDebugPillTemporarilyHidden(hidden: Boolean) {
        if (::debugFloatingPill.isInitialized) {
            debugFloatingPill.setTemporarilyHidden(hidden)
        }
    }

    fun startManualDebugSession(): Boolean {
        val prefs = preferencesRepository.current
        manualDebugRecorder.start(includeSanitizedText = prefs.debugIncludeSanitizedText)
        return if (prefs.debugShowFloatingPill && ::debugFloatingPill.isInitialized) {
            debugFloatingPill.showIfAllowed()
        } else {
            false
        }
    }

    fun stopManualDebugSession(reason: String = "manual_stop"): ManualDebugSessionBundle? {
        if (::debugFloatingPill.isInitialized) debugFloatingPill.hide()
        return manualDebugRecorder.stop(reason = reason)
    }

    override fun autoGeneration(packageName: String): Long =
        globalAutoGen.get() + (pkgAutoGen[packageName]?.get() ?: 0L)

    override fun shakeGeneration(): Long = shakeGen.get()

    override fun setAutoBookkeepingEnabled(enabled: Boolean) {
        if (!enabled) bumpAutoGeneration()
        applicationScope.launch(Dispatchers.IO) {
            preferencesRepository.setAutoBookkeepingEnabled(enabled)
            if (enabled) syncRootService() else {
                captureQueue.cancelAutomatic()
                stopOrSyncRootService()
            }
        }
    }

    override fun onCaptureStateChanged() {
        _captureRevision.value = _captureRevision.value + 1L
        refreshRootHealth()
    }

    override fun createMainActivityIntent(): Intent =
        CaptureRuntimeHost.defaultMainActivityIntent(this)

    override fun createEditTransactionIntent(transactionId: Long): Intent =
        CaptureRuntimeHost.defaultEditTransactionIntent(this, transactionId)

    override fun createRootCenterIntent(): Intent =
        CaptureRuntimeHost.defaultRootCenterIntent(this)

    fun dismissOverlayBeforeScreenshot(): Boolean = overlayController.dismissImmediate()

    fun bumpAutoGeneration(packageName: String? = null) {
        if (packageName == null) {
            globalAutoGen.incrementAndGet()
        } else {
            pkgAutoGen.computeIfAbsent(packageName) { AtomicLong(0L) }.incrementAndGet()
        }
    }

    fun bumpShakeGeneration() {
        shakeGen.incrementAndGet()
    }

    fun syncRootService(): Boolean {
        if (!isDatabaseAvailable) return false
        val started = RootCaptureService.sync(this)
        refreshRootHealth()
        return started
    }

    fun stopOrSyncRootService() {
        if (!isDatabaseAvailable) return
        if (settingsSnapshot().anyCaptureEnabled) {
            RootCaptureService.sync(this)
        } else {
            RootCaptureService.stop(this)
        }
        refreshRootHealth()
    }

    fun refreshRootHealth() {
        if (!isDatabaseAvailable) {
            _rootHealthy.value = null
            return
        }
        val settings = settingsSnapshot()
        if (!settings.anyCaptureEnabled) {
            _rootHealthy.value = null
            return
        }
        _rootHealthy.value = RootPrivilegeManager.isRootEverAuthorized(this) &&
            RootCaptureService.running &&
            RootCaptureService.isStreamConnected()
    }

    fun consumeCapturePrefill(token: Long): CaptureAddPrefill? {
        val current = pendingPrefill.get() ?: return null
        if (current.first != token) return null
        return if (pendingPrefill.compareAndSet(current, null)) current.second else null
    }

    private fun openFullEditFromOverlay(candidate: PendingCaptureCandidate, overrides: CaptureUserOverrides?) {
        val prefill = CaptureAddPrefill(
            type = overrides?.type ?: candidate.type,
            amountCents = overrides?.amountCents ?: candidate.amountCents,
            ledgerId = candidate.ledgerId,
            categoryId = overrides?.categoryId ?: candidate.categoryId,
            accountId = overrides?.accountId ?: candidate.accountId,
            refundOfId = candidate.refundOfId,
            merchant = overrides?.merchant ?: candidate.merchant,
            note = overrides?.note ?: candidate.note,
            occurredAtMs = candidate.occurredAtMs,
        )
        val token = prefillSeq.incrementAndGet()
        pendingPrefill.set(token to prefill)
        val intent = createMainActivityIntent()
            .putExtra(CaptureRuntimeHost.EXTRA_OPEN_ADD, true)
            .putExtra(EXTRA_PREFILL_TOKEN, token)
        runCatching { startActivity(intent) }
    }

    private fun buildOverlayController(data: QingJianDataLayer?): OverlayFeedbackController =
        OverlayFeedbackController(
            context = this,
            scope = applicationScope,
            liveUpdate = liveUpdate,
            themeModeProvider = { preferencesRepository.current.themeMode },
            feedbackStyleProvider = { preferencesRepository.current.feedbackStyle },
            categoriesProvider = { data?.categoryRepository?.getAll(includeArchived = false).orEmpty() },
            accountsProvider = { data?.accountRepository?.getAll(includeArchived = false).orEmpty() },
            onOpenFullEdit = ::openFullEditFromOverlay,
        )

    companion object {
        const val EXTRA_PREFILL_TOKEN = "com.evenau25.qingjian.extra.PREFILL_TOKEN"
    }
}

private class LedgerOverrideCapturePort(
    private val delegate: CaptureLedgerPort,
    private val overrideLedgerId: suspend () -> Long?,
) : CaptureLedgerPort by delegate {
    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome {
        val outcome = delegate.prepareCandidate(capture, bill, eventKey, requireReview)
        if (outcome !is CapturePrepOutcome.Ready) return outcome
        val targetId = overrideLedgerId() ?: return outcome
        return outcome.copy(candidate = outcome.candidate.copy(ledgerId = targetId))
    }
}

private object DisabledCaptureLedgerPort : CaptureLedgerPort {
    override suspend fun hasCaptureEvent(eventKey: String): Boolean = true
    override suspend fun rememberCaptureEvent(eventKey: String, receivedAtMs: Long) = Unit
    override suspend fun findSummary(transactionId: Long): CapturedTxSummary? = null
    override suspend fun findByScopedIdentity(capture: Capture, bill: ParsedBill): CapturedTxSummary? = null
    override suspend fun prepareCandidate(
        capture: Capture,
        bill: ParsedBill,
        eventKey: String?,
        requireReview: Boolean,
    ): CapturePrepOutcome = CapturePrepOutcome.Ignored
    override suspend fun commitCandidate(
        candidate: PendingCaptureCandidate,
        overrides: CaptureUserOverrides?,
    ): CaptureIngestResult = CaptureIngestResult.Skipped("数据库不可用")
    override suspend fun dismissCandidate(eventKey: String?, receivedAtMs: Long) = Unit
    override suspend fun undoTransaction(transactionId: Long, expectedUid: String): Boolean = false
}

private object DisabledRecognitionTaskPort : RecognitionTaskPort {
    override suspend fun create(
        source: Source,
        origin: String,
        allowIncome: Boolean,
        paymentIdentity: String?,
        livePaymentAtMs: Long?,
    ): Long = -1L
    override suspend fun markQueued(taskId: Long, jpegBytes: ByteArray): Boolean = false
    override suspend fun markRecognizing(taskId: Long) = Unit
    override suspend fun markPendingOverlay(taskId: Long, message: String) = Unit
    override suspend fun markTerminal(
        taskId: Long,
        status: RecognitionTaskStatus,
        message: String,
        transactionId: Long?,
        decisionJson: String?,
    ) = Unit
    override suspend fun pendingQueued(): List<QueuedTaskDescriptor> = emptyList()
    override suspend fun readImage(taskId: Long): ByteArray? = null
    override suspend fun recoverInterrupted(sessionMinTaskId: Long?) = Unit
}

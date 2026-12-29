/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian

import android.app.Application
import android.content.Intent
import android.util.Log
import com.evenau25.qingjian.alarm.AlarmScheduler
import com.evenau25.qingjian.alarm.AlarmServiceHost
import com.evenau25.qingjian.capture.AlarmRescheduleCallback
import com.evenau25.qingjian.capture.CaptureDiagnosticSink
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.CaptureSettingsSnapshot
import com.evenau25.qingjian.capture.FullEditHandoffCoordinator
import com.evenau25.qingjian.capture.NotificationUndoAccess
import com.evenau25.qingjian.capture.PaymentRecognitionQueue
import com.evenau25.qingjian.capture.PendingOverlayDedupCoordinator
import com.evenau25.qingjian.capture.RecognitionLiveUpdate
import com.evenau25.qingjian.capture.RestoreCaptureCoordinator
import com.evenau25.qingjian.capture.createAppRestoreCaptureCoordinator
import com.evenau25.qingjian.capture.evaluateHostNotificationUndoAccess
import com.evenau25.qingjian.capture.isHostNotificationUndoActionAllowed
import com.evenau25.qingjian.data.AndroidClockPort
import com.evenau25.qingjian.data.DataOpenResult
import com.evenau25.qingjian.data.QingJianDataLayer
import com.evenau25.qingjian.data.prefs.AppPreferencesRepository
import com.evenau25.qingjian.data.prefs.FeedbackStyle
import com.evenau25.qingjian.diag.CrashBlackboxHandler
import com.evenau25.qingjian.diag.CrashLogStore
import com.evenau25.qingjian.diag.ManualDebugRecorder
import com.evenau25.qingjian.diag.ManualDebugSessionBundle
import com.evenau25.qingjian.diag.ManualDebugSessionController
import com.evenau25.qingjian.domain.port.CaptureFeedbackPort
import com.evenau25.qingjian.domain.port.CaptureLedgerPort
import com.evenau25.qingjian.domain.port.CaptureUserOverrides
import com.evenau25.qingjian.domain.port.ClockPort
import com.evenau25.qingjian.domain.port.PendingCaptureCandidate
import com.evenau25.qingjian.domain.port.RecognitionTaskPort
import com.evenau25.qingjian.domain.port.RecurringRepositoryPort
import com.evenau25.qingjian.domain.usecase.RunRecurringUseCase
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import com.evenau25.qingjian.ocr.OcrClient
import com.evenau25.qingjian.root.RootCaptureService
import com.evenau25.qingjian.root.RootHealthWatchdog
import com.evenau25.qingjian.root.RootPrivilegeManager
import com.evenau25.qingjian.ui.overlay.DebugFloatingPillController
import com.evenau25.qingjian.ui.overlay.OverlayFeedbackController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Application-wide dependency container implementing [CaptureRuntimeHost] and [AlarmServiceHost].
 * Installs [CrashBlackboxHandler] first, initializes safe host defaults synchronously on the main
 * thread, and opens Room asynchronously on `Dispatchers.IO` via [QingJianDataLayer.openGuarded]
 * so cold pre-upgrade snapshots never block app startup or risk ANR.
 */
class QingJianApp : Application(), CaptureRuntimeHost, AlarmServiceHost {

    override val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val clock: ClockPort = AndroidClockPort
    internal val relockTracker: BackgroundRelockTracker = BackgroundRelockTracker()
    internal val screenOffRelockMonitor: ScreenOffRelockMonitor = ScreenOffRelockMonitor { relockTracker.onScreenOff(readyData?.appLockUseCase) }
    internal val coldStartAutoHeal: ColdStartAutoHealCoordinator = ColdStartAutoHealCoordinator()
    private val rootServiceSyncLock = Any()

    lateinit var crashLogStore: CrashLogStore
        private set

    lateinit var preferencesRepository: AppPreferencesRepository
        private set

    override lateinit var alarmScheduler: AlarmScheduler
        private set

    private val _rootHealthy = MutableStateFlow<Boolean?>(null)
    val rootHealthy: StateFlow<Boolean?> = _rootHealthy.asStateFlow()

    private val _captureRevision = MutableStateFlow(0L)
    val captureRevision: StateFlow<Long> = _captureRevision.asStateFlow()

    @Volatile
    private var readyData: QingJianDataLayer? = null

    @Volatile
    private var activeCaptureLedger: CaptureLedgerPort = DisabledCaptureLedgerPort

    @Volatile
    private var activeRecognitionTasks: RecognitionTaskPort = DisabledRecognitionTaskPort

    @Volatile
    private var activeAlarmRescheduler: AlarmRescheduleCallback = AlarmRescheduleCallback {}

    @Volatile
    private var activeDiagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink.NoOp

    @Volatile
    private var activeTaskRecovery: Deferred<Unit> = CompletableDeferred(Unit)

    private val dbOpenCoordinator = AsyncDatabaseOpenCoordinator.forDataOpen(
        openAction = { withContext(Dispatchers.IO) { QingJianDataLayer.openGuarded(this@QingJianApp, preferencesRepository, captureGenerationPort = restoreCaptureCoordinator) } },
        onReady = ::bindReadyDataLayer,
    )

    val dataOpenResult: StateFlow<DataOpenResult> = dbOpenCoordinator.state

    val dataLayer: QingJianDataLayer?
        get() = readyData

    override val isDatabaseAvailable: Boolean
        get() = readyData != null

    override val isDatabaseStartupBlocked: Boolean
        get() = dataOpenResult.value is DataOpenResult.DowngradeBlocked ||
            dataOpenResult.value is DataOpenResult.BackupFailed

    override val runRecurringUseCase: RunRecurringUseCase?
        get() = readyData?.runRecurringUseCase

    override val recurringRepository: RecurringRepositoryPort?
        get() = readyData?.recurringRepository

    override val captureLedger: CaptureLedgerPort = LiveCaptureLedgerPort { activeCaptureLedger }

    override val recognitionTasks: RecognitionTaskPort = LiveRecognitionTaskPort { activeRecognitionTasks }

    lateinit var overlayController: OverlayFeedbackController
        private set

    override val captureFeedback: CaptureFeedbackPort
        get() = overlayController

    override lateinit var ocrClient: OcrClient
        private set

    override lateinit var liveUpdate: RecognitionLiveUpdate
        private set

    override lateinit var rootHealthWatchdog: RootHealthWatchdog
        private set

    override lateinit var captureQueue: PaymentRecognitionQueue
        private set

    lateinit var restoreCaptureCoordinator: RestoreCaptureCoordinator
        private set

    override val alarmRescheduler: AlarmRescheduleCallback = AlarmRescheduleCallback {
        activeAlarmRescheduler.rescheduleAll()
    }

    override val diagnostics: CaptureDiagnosticSink = CaptureDiagnosticSink { category, stage, outcome, detailJson ->
        activeDiagnostics.recordEvent(category, stage, outcome, detailJson)
    }

    override val taskRecovery: Deferred<Unit>
        get() = activeTaskRecovery

    override val manualDebugRecorder: ManualDebugRecorder = ManualDebugRecorder(
        onSessionStopped = {
            if (::debugSessionController.isInitialized) debugSessionController.onSessionStopped()
        },
    )

    override val pendingOverlayDedup: PendingOverlayDedupCoordinator = PendingOverlayDedupCoordinator()

    override lateinit var fullEditHandoff: FullEditHandoffCoordinator
        private set

    private lateinit var debugSessionController: ManualDebugSessionController

    lateinit var debugFloatingPill: DebugFloatingPillController
        private set

    override val notificationSmallIconRes: Int
        get() = R.drawable.ic_stat_qingjian

    private val globalAutoGen = AtomicLong(0L)
    private val pkgAutoGen = ConcurrentHashMap<String, AtomicLong>()

    override fun onCreate() {
        super.onCreate()
        crashLogStore = CrashBlackboxHandler.install(this)
        screenOffRelockMonitor.register(this)
        preferencesRepository = AppPreferencesRepository.create(this, applicationScope)
        debugSessionController = ManualDebugSessionController(
            recorder = manualDebugRecorder,
            scope = applicationScope,
            awaitPrefsLoaded = preferencesRepository::awaitLoaded,
            readIncludeText = { preferencesRepository.current.debugIncludeSanitizedText },
            writeIncludeText = preferencesRepository::setDebugIncludeSanitizedText,
        )
        debugSessionController.scheduleResetIfIdle()
        alarmScheduler = AlarmScheduler(this)
        liveUpdate = RecognitionLiveUpdate(this, privacyMaskProvider = { preferencesRepository.current.privacyMaskEnabled })
        bindNotificationUndoLifecycle(liveUpdate, relockTracker, { readyData?.appLockUseCase }, clock)
        ocrClient = OcrClient(this)
        rootHealthWatchdog = RootHealthWatchdog(this)
        debugFloatingPill = DebugFloatingPillController(
            context = this,
            scope = applicationScope,
            recorder = manualDebugRecorder,
            onStopRequested = {
                stopManualDebugSession()
                runCatching { startActivity(createRootCenterIntent()) }
            },
        )
        fullEditHandoff = createAppFullEditHandoffCoordinator(this, pendingOverlayDedup, clock, { readyData }, ::launchFullEditIntent)
        relockTracker.addRelockListener { reason -> fullEditHandoff.onAppRelocked(includeHandingOff = reason != RelockReason.BACKGROUND_TIMEOUT) }
        overlayController = buildOverlayController()
        captureQueue = PaymentRecognitionQueue(this) { isDatabaseAvailable && RootPrivilegeManager.isRootEverAuthorized(this) }
        restoreCaptureCoordinator = createAppRestoreCaptureCoordinator(this)
        activeTaskRecovery = CompletableDeferred()

        openDatabaseAsync(forceRetry = false)

        applicationScope.launch {
            preferencesRepository.state.collect { refreshRootHealth() }
        }
    }

    /** Launches or retries guarded database open off the main thread without blocking UI startup. */
    fun openDatabaseAsync(forceRetry: Boolean = false) {
        applicationScope.launch(Dispatchers.IO) {
            val outcome = dbOpenCoordinator.openOrRetry(forceRetry = forceRetry)
            if (outcome !is DataOpenResult.Ready) {
                (activeTaskRecovery as? CompletableDeferred<Unit>)?.complete(Unit)
            }
        }
    }

    /** User-triggered retry after a pre-upgrade cold backup failure (e.g. after freeing storage). */
    fun retryOpenDatabase() = openDatabaseAsync(forceRetry = true)

    suspend fun awaitDatabaseOpen(): DataOpenResult = dbOpenCoordinator.awaitSettled()

    override suspend fun awaitDatabaseReady(): Boolean {
        awaitDatabaseOpen()
        return isDatabaseAvailable
    }

    private fun bindReadyDataLayer(opened: DataOpenResult.Ready) {
        val data = opened.data
        val prevSignal = activeTaskRecovery as? CompletableDeferred<Unit>
        val recoverySignal = CompletableDeferred<Unit>()
        activeTaskRecovery = recoverySignal
        alarmScheduler = data.alarmScheduler
        activeCaptureLedger = LedgerOverrideCapturePort(data.capturePipelineUseCase) {
            val targetId = preferencesRepository.current.autoCaptureLedgerId
            if (targetId > 0L && data.ledgerRepository.getById(targetId) != null) targetId else null
        }
        activeRecognitionTasks = data.recognitionTaskPort
        activeDiagnostics = createAppDiagnosticSink(
            applicationScope = applicationScope,
            clock = clock,
            diagnosticRepository = data.diagnosticRepository,
            onFallbackLog = ::logDiagnosticFallback,
        )
        activeAlarmRescheduler = AlarmRescheduleCallback { data.rescheduleAllAlarms() }
        readyData = data
        relockTracker.onLockUseCaseReady(data.appLockUseCase)
        applicationScope.launch(Dispatchers.IO) {
            runTaskRecoveryGate(recoverySignal, prevSignal) {
                runGuardedStep(diagnostics, "startup", "await_prefs", ::logDiagnosticFallback) {
                    preferencesRepository.awaitLoaded()
                }
                runGuardedStep(diagnostics, "startup", "recover_tasks", ::logDiagnosticFallback) {
                    data.recognitionTaskPort.recoverInterrupted(sessionMinTaskId = null)
                }
            }
            runGuardedStep(diagnostics, "startup", "housekeeping", ::logDiagnosticFallback) {
                data.runStartupHousekeeping(skipTaskRecovery = true)
            }
            if (coldStartAutoHeal.onDatabaseReady()) runResumeAutoHeal() else refreshRootHealth()
        }
        applicationScope.launch(Dispatchers.IO) {
            runGuardedStep(diagnostics, "startup", "resume_capture_queue", ::logDiagnosticFallback) {
                captureQueue.resume(awaitRecovery = true)
            }
        }
    }

    private fun logDiagnosticFallback(message: String, error: Throwable) {
        runCatching { Log.w(DIAG_LOG_TAG, "$message (${error.javaClass.simpleName})") }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (LocalInferenceGate.shared.onTrimMemory(level)) {
            LocalOcrResultCache.clear()
        }
    }

    override fun settingsSnapshot(): CaptureSettingsSnapshot =
        if (!isDatabaseAvailable) CaptureSettingsSnapshot.DISABLED else buildSettingsSnapshot()

    override fun bootPreferencesSnapshot(): CaptureSettingsSnapshot =
        if (isDatabaseStartupBlocked) CaptureSettingsSnapshot.DISABLED else buildSettingsSnapshot()

    private fun buildSettingsSnapshot(): CaptureSettingsSnapshot {
        val prefs = preferencesRepository.current
        return CaptureSettingsSnapshot(
            autoBookkeepingEnabled = prefs.autoBookkeepingEnabled,
            enabledPaymentApps = prefs.enabledPaymentApps,
            bankNotifyEnabled = prefs.bankNotifyEnabled,
            enabledBankNotifyIds = prefs.enabledBankNotifyIds,
            bootAutoRestoreEnabled = prefs.bootAutoRestoreEnabled,
            overlayEnabled = prefs.feedbackStyle != FeedbackStyle.LIVE_ONLY,
            overlayCountdownSec = prefs.overlayCountdownSec,
            liveUpdateEnabled = prefs.feedbackStyle != FeedbackStyle.OVERLAY_ONLY,
        )
    }

    override fun setBootAutoRestoreEnabled(enabled: Boolean) {
        preferencesRepository.setBootAutoRestoreEnabledAsync(enabled)
    }

    override suspend fun cleanupTerminalTaskImage(taskId: Long) {
        readyData?.recognitionTaskPort?.cleanupTerminalImage(taskId)
    }

    override suspend fun awaitPreferencesLoaded() {
        preferencesRepository.awaitLoaded()
    }

    override fun arePreferencesLoaded(): Boolean = preferencesRepository.isLoaded.value

    override fun isNotificationUndoActionAllowed(): Boolean =
        isHostNotificationUndoActionAllowed(preferencesRepository, readyData, relockTracker, clock)

    override suspend fun evaluateNotificationUndoAccess(): NotificationUndoAccess =
        evaluateHostNotificationUndoAccess(preferencesRepository, readyData, relockTracker, clock)
            .also { if (it != NotificationUndoAccess.ALLOWED) liveUpdate.reconcileUndoAction() }

    override fun setDebugPillTemporarilyHidden(hidden: Boolean) {
        if (::debugFloatingPill.isInitialized) {
            debugFloatingPill.setTemporarilyHidden(hidden)
        }
    }

    fun setDebugIncludeSanitizedText(enabled: Boolean) {
        if (::debugSessionController.isInitialized) {
            debugSessionController.setIncludeSanitizedText(enabled)
        }
    }

    fun startManualDebugSession(): Boolean {
        val prefs = preferencesRepository.current
        val state = manualDebugRecorder.start(includeSanitizedText = prefs.debugIncludeSanitizedText)
        if (::debugSessionController.isInitialized) debugSessionController.onSessionStarted(state)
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

    override fun autoGeneration(packageName: String): Long = globalAutoGen.get() + (pkgAutoGen[packageName]?.get() ?: 0L)
    override fun captureGeneration(): Long = if (::restoreCaptureCoordinator.isInitialized) restoreCaptureCoordinator.currentGeneration() else 0L
    override fun isCapturePausedForRestore(): Boolean = ::restoreCaptureCoordinator.isInitialized && restoreCaptureCoordinator.isCapturePaused()
    override fun trackCaptureSettlementJob(job: Job) { if (::restoreCaptureCoordinator.isInitialized) restoreCaptureCoordinator.trackSettlementJob(job) }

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

    fun bumpAutoGeneration(packageName: String? = null) {
        if (packageName == null) {
            globalAutoGen.incrementAndGet()
        } else {
            pkgAutoGen.computeIfAbsent(packageName) { AtomicLong(0L) }.incrementAndGet()
        }
    }

    internal fun onMainActivityResumed(instanceId: Long): Boolean =
        coldStartAutoHeal.onActivityResumed(instanceId)

    internal fun onMainActivityPaused(instanceId: Long) =
        coldStartAutoHeal.onActivityPaused(instanceId)

    internal suspend fun runResumeAutoHeal() {
        if (!isDatabaseAvailable) return
        runGuardedStep(diagnostics, "startup", "resume_await_prefs", ::logDiagnosticFallback) {
            preferencesRepository.awaitLoaded()
        }
        runGuardedStep(diagnostics, "startup", "resume_auto_heal", ::logDiagnosticFallback) {
            RootPrivilegeManager(this).tryAutoHealOnResume()
        }
        refreshRootHealth()
    }

    fun setAutoBookkeepingEnabled(enabled: Boolean) {
        applicationScope.launch(Dispatchers.IO) {
            if (!enabled) {
                bumpAutoGeneration()
                captureQueue.cancelAutomatic()
            }
            preferencesRepository.setAutoBookkeepingEnabled(enabled)
            stopOrSyncRootService()
        }
    }

    fun syncRootService(): Boolean = stopOrSyncRootService()

    fun stopOrSyncRootService(): Boolean = synchronized(rootServiceSyncLock) {
        if (!isDatabaseAvailable) return false
        val started = if (settingsSnapshot().anyCaptureEnabled) {
            RootCaptureService.sync(this).also {
                alarmScheduler.scheduleRootGuardPiggybackCheck()
            }
        } else {
            RootCaptureService.stop(this)
            alarmScheduler.cancelRootGuardPiggybackCheck()
            false
        }
        refreshRootHealth()
        started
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

    fun consumeCapturePrefill(token: Long): CaptureAddPrefill? = fullEditHandoff.consumePrefill(token)

    internal fun discardUnconsumedPrefill(token: Long) { fullEditHandoff.discardUnconsumedPrefill(token) }

    private fun launchFullEditIntent(prefillToken: Long): Boolean {
        val intent = createMainActivityIntent()
            .putExtra(CaptureRuntimeHost.EXTRA_OPEN_ADD, true)
            .putExtra(EXTRA_PREFILL_TOKEN, prefillToken)
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }

    private fun openFullEditFromOverlay(candidate: PendingCaptureCandidate, overrides: CaptureUserOverrides?) {
        fullEditHandoff.startStandaloneHandoff(candidate, overrides)
    }

    private fun buildOverlayController(): OverlayFeedbackController =
        OverlayFeedbackController(
            context = this,
            scope = applicationScope,
            liveUpdate = liveUpdate,
            themeModeProvider = { preferencesRepository.current.themeMode },
            feedbackStyleProvider = { preferencesRepository.current.feedbackStyle },
            privacyMaskProvider = { preferencesRepository.current.privacyMaskEnabled },
            categoriesProvider = { readyData?.categoryRepository?.getAll(includeArchived = false).orEmpty() },
            accountsProvider = { readyData?.accountRepository?.getAll(includeArchived = false).orEmpty() },
            onOpenFullEdit = ::openFullEditFromOverlay,
        )

    companion object {
        const val EXTRA_PREFILL_TOKEN = "com.evenau25.qingjian.extra.PREFILL_TOKEN"
        private const val DIAG_LOG_TAG = "QingJianApp"
    }
}

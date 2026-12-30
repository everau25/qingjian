/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Ported and adapted from AldenHe/huayoupu-ledger (GPL-3.0-or-later).
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.evenau25.qingjian.root

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.PaymentVisits
import com.evenau25.qingjian.core.PaymentGate
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Root ForegroundService (Android 14+ `specialUse`).
 *
 * - Keeps the passive UID-0 `logcat -b events` watcher alive across screen-off / Doze so
 *   ColorOS 16 `OplusHansManager` cannot leave us stranded; `isAwakeAndUnlocked()` is gated
 *   strictly at capture execution.
 * - Delegates active probing, 1.5s sync Binder keepalive, and RAM-only `screencap -p` to
 *   [RootCaptureProbeRunner] and telemetry/notifications to [RootCaptureState].
 */
class RootCaptureService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = RootCaptureState()
    private val foregroundGuard = ForegroundSyncGuard(state)
    private val rootPrefs by lazy {
        applicationContext.getSharedPreferences(RootPrivilegeManager.PREFS_NAME, MODE_PRIVATE)
    }
    private val visits by lazy { PaymentVisits(this, "root_payment_visits") }
    private val claims = PaymentGate()
    private val paymentBoot by lazy { RootCaptureServiceGuards.resolvePaymentBootId(contentResolver) }
    private val syntheticWindowId by lazy { MonotonicWindowIdSequence.withDiagnostics(rootPrefs) { host?.diagnostics } }
    private val captureBusy = AtomicBoolean(false)
    private val stoppingIntentionally = AtomicBoolean(false)
    private val lifecycleGuard = RootCaptureServiceLifecycleGuard()

    @Volatile private var cachedGuardNotification: Notification? = null
    private var receiverRegistered = false
    private var eventStream: RootEventStreamController? = null
    private var bankWatcher: RootBankNotificationWatcher? = null
    private var probeRunner: RootCaptureProbeRunner? = null

    private val host: CaptureRuntimeHost?
        get() = CaptureRuntimeHost.from(this)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> pauseForScreenOff()
                Intent.ACTION_SCREEN_ON -> refreshRuntime()
                Intent.ACTION_USER_PRESENT -> onUserPresentPiggyback()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Zero-PII metadata snapshot for `dumpsys activity service` and `DiagnosticBundleExporter`. */
    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        writer.println(diagnosticsSnapshot().toString())
    }

    override fun onCreate() {
        super.onCreate()
        val runtimeHost = host
        val created = lifecycleGuard.runOnCreate(
            startForeground = ::startGuardForeground,
            hasHost = { runtimeHost != null },
            initializeRuntime = {
                val activeHost = requireNotNull(runtimeHost)
                bankWatcher = RootBankNotificationWatcher(
                    host = activeHost,
                    scope = serviceScope,
                    shouldStayActive = ::shouldStayActive,
                )
                eventStream = RootEventStreamController(
                    ownPackage = packageName,
                    scope = serviceScope,
                    diagnostics = activeHost.diagnostics,
                    shouldStayActive = ::shouldStayActive,
                    desiredTargets = ::desiredStreamTargets,
                    onEvent = ::handleActivityEvent,
                    desiredBankNotificationTargets = ::desiredBankNotificationTargets,
                    onNotificationEvent = { notifEvent -> if (isOperational()) bankWatcher?.onNotificationEvent(notifEvent) },
                    onStreamReady = { isReconnect -> if (isReconnect && isOperational()) syncTopResumedForegroundAsync() },
                    onRootRevoked = {
                        RootPrivilegeManager.clearAuthorizationOnRevocation(this)
                        mainHandler.post { lifecycleGuard.markStoppingIntentionally(); deactivateAndStop() }
                    },
                    healthWatchdog = activeHost.rootHealthWatchdog,
                )
                probeRunner = RootCaptureProbeRunner(
                    context = this,
                    ownPackage = packageName,
                    host = activeHost,
                    scope = serviceScope,
                    visits = visits,
                    claims = claims,
                    state = state,
                    paymentBoot = { paymentBoot },
                    captureBusy = captureBusy,
                    shouldStayActive = ::shouldStayActive,
                    isAwakeAndUnlocked = ::isAwakeAndUnlocked,
                    onCaptured = { pkg, at ->
                        state.recentCashierAtByPkg.remove(pkg)
                        state.recentInitiationAtByPkg.remove(pkg)
                        state.lastCapturedAtByPkg[pkg] = at
                    },
                )
                RootCaptureServiceGuards.registerScreenReceiver(this, screenReceiver)
                receiverRegistered = true
            },
            onStartupFailed = { error ->
                if (error != null) RootCaptureServiceGuards.recordStartupInitFailure(runtimeHost, error)
                deactivateAndStop(unregisterScreenReceiver = true)
            },
        )
        if (!created || runtimeHost == null) return
        current = this
        running = true
        runtimeHost.diagnostics.recordEvent("system", "root_capture_service", "created", "{}")
        runtimeHost.onCaptureStateChanged()
        ensurePrefsThenStart(runtimeHost, stopIfInactive = false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtimeHost = host
        return when (
            lifecycleGuard.evaluateStartCommand(
                action = intent?.action,
                stopAction = ACTION_STOP,
                wakeAction = RootEventCommandBuilder.wakeAction(packageName),
                hasHost = runtimeHost != null,
                preferencesLoaded = runtimeHost?.isDatabaseAvailable == true && runtimeHost.arePreferencesLoaded(),
                shouldStayActive = shouldStayActive(),
                startForeground = ::startGuardForeground,
                onDeactivateAndStop = { failed -> deactivateAndStop(unregisterScreenReceiver = failed) },
            )
        ) {
            StartCommandDecision.REJECTED_FAILED,
            StartCommandDecision.STOP_FAILED,
            StartCommandDecision.STOP_INTENTIONAL,
            -> START_NOT_STICKY
            StartCommandDecision.WAIT_FOR_PREFS -> {
                current = this; running = true; stoppingIntentionally.set(false)
                runtimeHost?.let { ensurePrefsThenStart(it, stopIfInactive = true) }
                START_STICKY
            }
            StartCommandDecision.WAKE_STREAM -> {
                current = this; running = true; stoppingIntentionally.set(false)
                eventStream?.ensureStarted()
                START_STICKY
            }
            StartCommandDecision.RUN_ACTIVE -> {
                current = this; running = true; stoppingIntentionally.set(false)
                refreshRuntime()
                if (!isOperational()) return START_NOT_STICKY
                runtimeHost?.let { h -> serviceScope.launch { runCatching { h.captureQueue.resume() } } }
                runtimeHost?.onCaptureStateChanged()
                START_STICKY
            }
        }
    }

    private fun ensurePrefsThenStart(runtimeHost: CaptureRuntimeHost, stopIfInactive: Boolean) {
        serviceScope.launch {
            val dbReady = try { runtimeHost.awaitDatabaseReady() } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { false }
            if (dbReady) {
                try { runtimeHost.awaitPreferencesLoaded() } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { Unit }
            }
            mainHandler.post {
                if (!lifecycleGuard.isOperational() || current !== this@RootCaptureService || stoppingIntentionally.get()) return@post
                if (dbReady && shouldStayActive()) refreshRuntime() else if (stopIfInactive || !dbReady) {
                    lifecycleGuard.markStoppingIntentionally()
                    deactivateAndStop()
                }
            }
        }
    }

    override fun onDestroy() {
        val unexpected = lifecycleGuard.markDestroyedAndCheckUnexpected(stoppingIntentionally.get(), shouldStayActive())
        deactivateRuntime(unregisterScreenReceiver = true)
        SuShellRunner.closeIdleShell()
        LocalInferenceGate.shared.releaseWarmEngine()
        LocalOcrResultCache.clear()
        serviceScope.cancel()
        RootCaptureServiceGuards.recordServiceDestroyed(host, unexpected)
        super.onDestroy()
    }

    fun refreshRuntime() {
        if (!lifecycleGuard.isOperational() || stoppingIntentionally.get()) return
        if (!shouldStayActive()) {
            lifecycleGuard.markStoppingIntentionally()
            deactivateAndStop()
            return
        }
        // Keep the passive UID-0 logcat watcher alive across screen-off / Doze.
        eventStream?.ensureStarted()
        if (!isAwakeAndUnlocked()) pauseForScreenOff()
        host?.onCaptureStateChanged()
    }

    private fun isOperational(): Boolean = lifecycleGuard.isOperational() && !stoppingIntentionally.get()

    private fun deactivateRuntime(clearClaims: Boolean = false, unregisterScreenReceiver: Boolean = false) {
        running = false
        if (current === this) current = null
        probeRunner?.cancelAll(); bankWatcher?.cancelAll(); eventStream?.stop()
        state.clearSessionMaps()
        if (clearClaims) claims.reset()
        if (unregisterScreenReceiver && receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
    }

    private fun deactivateAndStop(unregisterScreenReceiver: Boolean = false) {
        stoppingIntentionally.set(true)
        deactivateRuntime(unregisterScreenReceiver = unregisterScreenReceiver)
        runCatching { stopSelf() }
        runCatching { host?.onCaptureStateChanged() }
    }

    fun diagnosticsSnapshot(): JSONObject = state.diagnosticsSnapshot(
        context = this,
        running = running && current === this && isOperational(),
        stream = eventStream,
    )

    private fun shouldStayActive(): Boolean =
        host?.settingsSnapshot()?.anyCaptureEnabled == true &&
            rootPrefs.getBoolean(RootPrivilegeManager.KEY_ROOT_EVER_AUTHORIZED, false)

    private fun desiredStreamTargets(): Set<String> {
        val settings = host?.settingsSnapshot() ?: return emptySet()
        return if (settings.autoBookkeepingEnabled) settings.enabledPaymentApps else emptySet()
    }

    private fun desiredBankNotificationTargets(): Set<String> =
        host?.settingsSnapshot()?.enabledBankNotifyPackages().orEmpty()

    private fun isAwakeAndUnlocked(): Boolean = RootCaptureServiceGuards.isAwakeAndUnlocked(this)

    private fun pauseForScreenOff() {
        probeRunner?.cancelForScreenOff()
        host?.liveUpdate?.reconcileUndoAction()
        LocalInferenceGate.shared.releaseWarmEngine()
        SuShellRunner.closeIdleShell()
    }

    /** Zero-Doze-wakeup piggyback check executed only when the user unlocks the phone. */
    private fun onUserPresentPiggyback() {
        refreshRuntime()
        val runtimeHost = host ?: return
        if (!isOperational() || !shouldStayActive()) return
        val stream = eventStream
        if (stream == null || !stream.streamConnected) {
            runtimeHost.rootHealthWatchdog.checkStaleness()
            stream?.ensureStarted()
        } else {
            // Reset heartbeat baseline after Deep Doze sleep so overnight idle never false-alerts.
            runtimeHost.rootHealthWatchdog.recordHealthyHeartbeat()
        }
        syncTopResumedForegroundAsync()
    }

    /** Resyncs foreground package/activity on stream reconnect or unlock via `dumpsys activity activities`. */
    private fun syncTopResumedForegroundAsync() {
        if (!isOperational() || !isAwakeAndUnlocked() || !shouldStayActive()) return
        val (querySeq, queryStartedAt) = foregroundGuard.snapshotQueryToken(SystemClock.elapsedRealtime())
        serviceScope.launch {
            val res = SuShellRunner.run(RootEventCommandBuilder.buildTopResumedQueryCommand(), timeoutMs = 2_000L)
            if (!res.ok) return@launch
            val top = RootEventParser.parseTopResumedFromDumpsys(res.stdout) ?: return@launch
            foregroundGuard.applyDumpsysIfFresh(querySeq, queryStartedAt, top, syntheticWindowId::next)
        }
    }

    private fun handleActivityEvent(event: RootActivityEvent, initialSeed: Boolean) {
        if (!isOperational()) return
        val runtimeHost = host ?: return
        state.eventsReceived.incrementAndGet()
        val nowElapsed = SystemClock.elapsedRealtime()
        var eventLagMs = 0L
        if (!initialSeed && event.eventEpochMs != null) {
            eventLagMs = (System.currentTimeMillis() - event.eventEpochMs).coerceAtLeast(0L)
            state.maxEventLagMs.updateAndGet { prev -> maxOf(prev, eventLagMs) }
            if (RootActivityPolicy.isFreezeLag(eventLagMs)) {
                state.freezeDetectedCount.incrementAndGet()
                state.recordTrace("freeze", event.packageName, event.activity, "lag_${eventLagMs}ms")
                runtimeHost.diagnostics.recordEvent(
                    "system", "root_freeze", "detected",
                    JSONObject().put("lagMs", eventLagMs).put("pkg", event.packageName)
                        .put("activity", event.activity.take(120)).toString(),
                )
            }
        }
        val settings = runtimeHost.settingsSnapshot()
        when (event.kind) {
            RootActivityEventKind.PAUSED -> onActivityPaused(event, initialSeed, nowElapsed, settings.autoAllowed(event.packageName))
            RootActivityEventKind.RESUMED -> onActivityResumed(event, initialSeed, nowElapsed, eventLagMs, settings.autoBookkeepingEnabled, settings::autoAllowed)
        }
    }

    private fun onActivityPaused(event: RootActivityEvent, initialSeed: Boolean, nowElapsed: Long, autoAllowed: Boolean) {
        val bounce = RootActivityPolicy.isRecentPostCaptureBounce(
            event.packageName, event.activity, state.lastCapturedAtByPkg[event.packageName], nowElapsed,
        )
        if (!initialSeed && autoAllowed && RootActivityPolicy.isCashierInitiationActivity(event.packageName, event.activity) && !bounce) {
            state.recentCashierAtByPkg[event.packageName] = nowElapsed
        }
        val active = state.currentForeground
        val elapsedSinceResume = nowElapsed - state.lastResumedAtElapsedMs
        if (active != null && active.first == event.packageName && active.second == event.activity &&
            event.userLeaving && elapsedSinceResume >= RootActivityPolicy.SAME_ACTIVITY_PAUSE_GRACE_MS
        ) {
            if (probeRunner?.activeProbe != null) state.recordTrace("paused", event.packageName, event.activity, "cancel_probe")
            state.lastResumedPair = null
            probeRunner?.stopGracefully()
        }
    }

    private fun onActivityResumed(
        event: RootActivityEvent,
        initialSeed: Boolean,
        nowElapsed: Long,
        eventLagMs: Long,
        autoEnabled: Boolean,
        autoAllowed: (String) -> Boolean,
    ) {
        val prevFg = state.currentForeground
        val resolvedPkg = if (event.packageInferred && prevFg?.second == event.activity &&
            (nowElapsed - state.lastResumedAtElapsedMs) in 0L until RootActivityPolicy.RESUME_DEDUP_WINDOW_MS
        ) prevFg.first else event.packageName

        val pair = resolvedPkg to event.activity
        if (pair == state.lastResumedPair &&
            (nowElapsed - state.lastResumedAtElapsedMs) in 0L until RootActivityPolicy.RESUME_DEDUP_WINDOW_MS &&
            (probeRunner?.hasActiveLoop() == true || event.fromOnResumeCalled)
        ) return

        val hadActiveProbe = probeRunner?.hasActiveLoop() == true
        val windowId = foregroundGuard.onActivityResumed(pair, nowElapsed, syntheticWindowId::next)
        val leavingInitiationForNextPayment = prevFg != null && prevFg.first == resolvedPkg &&
            (RootActivityPolicy.isPaymentSessionInitiationActivity(prevFg.first, prevFg.second) ||
                RootActivityPolicy.isHardSensitiveActivity(prevFg.second)) &&
            (RootActivityPolicy.shouldAutoProbe(resolvedPkg, event.activity) ||
                RootActivityPolicy.isPostCashierResultActivity(resolvedPkg, event.activity))
        if (leavingInitiationForNextPayment) probeRunner?.cancelActiveProbeImmediately() else probeRunner?.stopGracefully()

        if (PaymentVisits.isNavigation(resolvedPkg, event.activity)) {
            if (RootActivityPolicy.shouldClearInitiationOnNavigation(resolvedPkg, event.activity)) state.recentInitiationAtByPkg.remove(resolvedPkg)
            runCatching { visits.detect(PaymentPage(resolvedPkg, windowId, event.activity, emptyList())) }
            if (autoAllowed(resolvedPkg)) recordResumed(resolvedPkg, event.activity, "navigation")
            return
        }
        if (initialSeed || !isAwakeAndUnlocked() || !autoEnabled || host?.isCapturePausedForRestore() == true) return
        if (!autoAllowed(resolvedPkg)) {
            if (hadActiveProbe) recordResumed(resolvedPkg, event.activity, "foreground_changed")
            return
        }
        if (RootActivityPolicy.isStaleEventLag(eventLagMs)) {
            recordResumed(resolvedPkg, event.activity, "stale_backlog", "lag_${eventLagMs}ms")
            return
        }
        val bounce = RootActivityPolicy.isRecentPostCaptureBounce(
            resolvedPkg, event.activity, state.lastCapturedAtByPkg[resolvedPkg], nowElapsed,
        )
        if (!bounce && RootActivityPolicy.isPaymentSessionInitiationActivity(resolvedPkg, event.activity)) {
            visits.beginVisit(resolvedPkg)
            state.recentInitiationAtByPkg[resolvedPkg] = nowElapsed
        }
        if (!bounce && RootActivityPolicy.isCashierInitiationActivity(resolvedPkg, event.activity)) state.recentCashierAtByPkg[resolvedPkg] = nowElapsed
        if (!RootActivityPolicy.shouldAutoProbe(resolvedPkg, event.activity)) {
            val cashierAt = state.recentCashierAtByPkg[resolvedPkg]
            val inWindow = RootActivityPolicy.isWithinPostCashierWindow(resolvedPkg, cashierAt, nowElapsed)
            if (!inWindow && cashierAt != null) state.recentCashierAtByPkg.remove(resolvedPkg, cashierAt)
            if (inWindow && RootActivityPolicy.isPostCashierResultActivity(resolvedPkg, event.activity)) {
                recordResumed(resolvedPkg, event.activity, "probe_scheduled_post_cashier")
                probeRunner?.schedule(resolvedPkg, event.activity, windowId, postCashierMode = true)
                return
            }
            recordResumed(resolvedPkg, event.activity, "not_allowlisted")
            return
        }
        val initAt = state.recentInitiationAtByPkg[resolvedPkg]
        val hasRecentInitiation = initAt != null && (nowElapsed - initAt) in 0L..RootActivityPolicy.POST_CASHIER_RESULT_WINDOW_MS
        if (!hasRecentInitiation && initAt != null) state.recentInitiationAtByPkg.remove(resolvedPkg, initAt)
        recordResumed(resolvedPkg, event.activity, "probe_scheduled")
        probeRunner?.schedule(resolvedPkg, event.activity, windowId, initialActivePaymentFlow = hasRecentInitiation)
    }

    private fun recordResumed(pkg: String, activity: String, outcome: String, reason: String = "") {
        state.recordTrace("resumed", pkg, activity, outcome, detectReason = reason)
        host?.manualDebugRecorder?.record("resumed", pkg, activity, outcome, reason = reason)
    }

    private fun startGuardForeground(): Boolean = RootCaptureServiceGuards.startGuardForegroundOrStop(
        host = host,
        markStoppingIntentionally = { stoppingIntentionally.set(true) },
        stopSelf = { stopSelf() },
    ) {
        val notification = cachedGuardNotification
            ?: RootCaptureState.buildGuardNotification(this, host).also { cachedGuardNotification = it }
        RootCaptureServiceGuards.startForegroundCompat(this, GUARD_NOTIFICATION_ID, notification)
    }

    internal suspend fun pauseAndDrainForRestoreInternal() {
        pauseAndDrainRootProducersForRestore(bankWatcher, { probeRunner?.cancelAndDrainForRestore() }, claims::reset)
    }
    internal suspend fun finishRestoreFenceInternal(succeeded: Boolean, floorMs: Long) {
        if (succeeded) bankWatcher?.resumeAfterRestoreSuccess(floorMs) else bankWatcher?.resumeAfterRestoreFailure()
    }
    companion object {
        const val GUARD_CHANNEL_ID = "qingjian_root_capture_guard"
        const val GUARD_NOTIFICATION_ID = 4720
        const val GUARD_NOTIFICATION_TITLE = "青笺记 · 纯 Root 守卫运行中"
        const val ACTION_SYNC = "sync"
        const val ACTION_STOP = "stop"

        @Volatile var current: RootCaptureService? = null
            private set
        @Volatile var running: Boolean = false
            private set

        fun isStreamConnected(): Boolean = current?.takeIf { it.isOperational() }?.eventStream?.streamConnected == true

        fun sync(context: Context, recordFailure: Boolean = true): Boolean {
            val appContext = context.applicationContext ?: return false
            val runtimeHost = CaptureRuntimeHost.from(appContext) ?: return false
            val shouldRun = runtimeHost.bootPreferencesSnapshot().anyCaptureEnabled &&
                RootPrivilegeManager.isRootEverAuthorized(appContext)
            val active = current
            val outcome = RootCaptureServiceGuards.syncService(
                shouldRun = shouldRun,
                hasOperationalActive = active?.isOperational() == true,
                hasStaleActive = active != null && !active.isOperational(),
                stopService = { stop(appContext) },
                refreshActive = { active?.let { a -> a.mainHandler.post { a.refreshRuntime() } } },
                clearStaleActive = {
                    if (current === active) { current = null; running = false }
                },
                startForegroundService = {
                    appContext.startForegroundService(Intent(appContext, RootCaptureService::class.java).setAction(ACTION_SYNC))
                },
                recordStartFailure = { error ->
                    RootCaptureServiceGuards.recordSyncStartFailure(runtimeHost, recordFailure, error)
                },
            )
            return outcome == SyncDispatchOutcome.REFRESHED_ACTIVE || outcome == SyncDispatchOutcome.STARTED_FOREGROUND
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext ?: return
            current?.let { active ->
                active.lifecycleGuard.markStoppingIntentionally()
                active.stoppingIntentionally.set(true)
                active.deactivateRuntime(clearClaims = true)
            }
            runCatching { appContext.stopService(Intent(appContext, RootCaptureService::class.java)) }
        }

        fun diagnostics(): JSONObject = current?.diagnosticsSnapshot() ?: RootCaptureState.emptyDiagnostics()
        internal suspend fun pauseAndDrainForRestore() { current?.pauseAndDrainForRestoreInternal() }
        internal suspend fun finishRestoreFence(succeeded: Boolean, floorMs: Long) { current?.finishRestoreFenceInternal(succeeded, floorMs) }
    }
}

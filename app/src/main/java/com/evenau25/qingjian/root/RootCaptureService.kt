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

import android.app.KeyguardManager
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import com.evenau25.qingjian.capture.PaymentVisits
import com.evenau25.qingjian.core.PaymentGate
import com.evenau25.qingjian.core.PaymentPage
import com.evenau25.qingjian.ocr.LocalInferenceGate
import com.evenau25.qingjian.ocr.LocalOcrResultCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Root ForegroundService (Android 14+ `specialUse`).
 *
 * - Keeps the passive UID-0 `logcat -b events` watcher alive across screen-off / Doze so
 *   ColorOS 16 `OplusHansManager` cannot leave us stranded; `isAwakeAndUnlocked()` is gated
 *   strictly at capture and accelerometer sensor execution.
 * - Delegates active probing, 1.5s sync Binder keepalive, and RAM-only `screencap -p` to
 *   [RootCaptureProbeRunner], telemetry/notifications to [RootCaptureState], and manual
 *   shake/QS-tile capture to [RootShakeController].
 */
class RootCaptureService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = RootCaptureState()
    private val rootPrefs by lazy {
        applicationContext.getSharedPreferences(RootPrivilegeManager.PREFS_NAME, MODE_PRIVATE)
    }
    private val visits by lazy { PaymentVisits(this, "root_payment_visits") }
    private val claims = PaymentGate()
    private val paymentBoot by lazy {
        runCatching {
            Settings.Global.getString(contentResolver, Settings.Global.BOOT_COUNT)
                ?.toLongOrNull()?.takeIf { it >= 0L }?.toString()
        }.getOrNull() ?: UUID.randomUUID().toString()
    }
    private val syntheticWindowId by lazy { MonotonicWindowIdSequence(rootPrefs) }
    private val captureBusy = AtomicBoolean(false)
    private val stoppingIntentionally = AtomicBoolean(false)

    @Volatile private var cachedGuardNotification: Notification? = null
    private var receiverRegistered = false
    private var eventStream: RootEventStreamController? = null
    private var bankWatcher: RootBankNotificationWatcher? = null
    private var probeRunner: RootCaptureProbeRunner? = null
    private var shakeController: RootShakeController? = null

    private val host: CaptureRuntimeHost?
        get() = CaptureRuntimeHost.from(this)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> pauseForScreenOff()
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> refreshRuntime()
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
        startGuardForeground()
        host?.let { runtimeHost ->
            bankWatcher = RootBankNotificationWatcher(
                host = runtimeHost,
                scope = serviceScope,
                shouldStayActive = ::shouldStayActive,
            )
            eventStream = RootEventStreamController(
                ownPackage = packageName,
                scope = serviceScope,
                diagnostics = runtimeHost.diagnostics,
                shouldStayActive = ::shouldStayActive,
                desiredTargets = ::desiredStreamTargets,
                onEvent = ::handleActivityEvent,
                desiredBankNotificationTargets = ::desiredBankNotificationTargets,
                onNotificationEvent = { notifEvent -> bankWatcher?.onNotificationEvent(notifEvent) },
                healthWatchdog = runtimeHost.rootHealthWatchdog,
            )
            probeRunner = RootCaptureProbeRunner(
                context = this,
                ownPackage = packageName,
                host = runtimeHost,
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
                    state.lastCapturedAtByPkg[pkg] = at
                },
            )
            shakeController = RootShakeController(
                context = this,
                host = runtimeHost,
                scope = serviceScope,
                captureBusy = captureBusy,
                privacySkipped = state.privacySkipped,
                isServiceRunning = { running },
                shouldStayActive = ::shouldStayActive,
                isAwakeAndUnlocked = ::isAwakeAndUnlocked,
                currentForeground = { state.currentForeground },
                currentWindowId = { state.currentWindowId },
                onScreenshotAt = { state.lastScreenshotAt = it },
            )
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, filter)
        }
        receiverRegistered = true
        current = this
        running = true
        host?.diagnostics?.recordEvent("system", "root_capture_service", "created", "{}")
        host?.onCaptureStateChanged()
        host?.let { ensurePrefsThenStart(it, stopIfInactive = false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startGuardForeground()
        val runtimeHost = host
        if (intent?.action == ACTION_STOP || runtimeHost == null) {
            stoppingIntentionally.set(true)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!runtimeHost.arePreferencesLoaded() && !shouldStayActive()) {
            current = this
            running = true
            stoppingIntentionally.set(false)
            ensurePrefsThenStart(runtimeHost, stopIfInactive = true)
            return START_STICKY
        }
        if (!shouldStayActive()) {
            stoppingIntentionally.set(true)
            stopSelf()
            return START_NOT_STICKY
        }
        current = this
        running = true
        stoppingIntentionally.set(false)
        if (intent?.action == RootEventCommandBuilder.wakeAction(packageName)) {
            eventStream?.ensureStarted()
            return START_STICKY
        }
        refreshRuntime()
        serviceScope.launch { runCatching { runtimeHost.captureQueue.resume() } }
        runtimeHost.onCaptureStateChanged()
        return START_STICKY
    }

    private fun ensurePrefsThenStart(runtimeHost: CaptureRuntimeHost, stopIfInactive: Boolean) {
        serviceScope.launch {
            runCatching { runtimeHost.awaitPreferencesLoaded() }
            mainHandler.post {
                if (current !== this@RootCaptureService || stoppingIntentionally.get()) return@post
                if (shouldStayActive()) refreshRuntime() else if (stopIfInactive) {
                    stoppingIntentionally.set(true)
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        val unexpected = !stoppingIntentionally.get() && shouldStayActive()
        running = false
        if (current === this) current = null
        probeRunner?.cancelAll()
        bankWatcher?.cancelAll()
        eventStream?.stop()
        shakeController?.stopSensor()
        shakeController?.cancelShakeJob()
        state.clearSessionMaps()
        LocalInferenceGate.shared.releaseWarmEngine()
        LocalOcrResultCache.clear()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        serviceScope.cancel()
        host?.let { runtimeHost ->
            if (unexpected) {
                runCatching { runtimeHost.rootHealthWatchdog.recordProcessKill("service_destroyed") }
            }
            runCatching { runtimeHost.diagnostics.recordEvent("system", "root_capture_service", "destroyed", "{}") }
            runCatching { runtimeHost.onCaptureStateChanged() }
        }
        super.onDestroy()
    }

    fun refreshRuntime() {
        if (!shouldStayActive()) {
            stoppingIntentionally.set(true)
            stopSelf()
            return
        }
        // Keep the passive UID-0 logcat watcher alive across screen-off / Doze.
        eventStream?.ensureStarted()
        shakeController?.updateSensor()
        if (!isAwakeAndUnlocked()) pauseForScreenOff()
        host?.onCaptureStateChanged()
    }

    fun cancelAllRecognition() {
        probeRunner?.cancelAll()
        shakeController?.cancelShakeJob()
        claims.reset()
        host?.applicationScope?.launch(Dispatchers.IO) { runCatching { host?.captureQueue?.cancelAll() } }
    }

    fun diagnosticsSnapshot(): JSONObject = state.diagnosticsSnapshot(
        context = this,
        running = running && current === this,
        stream = eventStream,
        sensorStatus = shakeController?.currentSensorState() ?: "disconnected",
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

    private fun isAwakeAndUnlocked(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }

    private fun pauseForScreenOff() {
        probeRunner?.cancelAll()
        shakeController?.stopSensor()
        LocalInferenceGate.shared.releaseWarmEngine()
    }

    private fun handleActivityEvent(event: RootActivityEvent, initialSeed: Boolean) {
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
        state.lastResumedPair = pair
        state.lastResumedAtElapsedMs = nowElapsed
        state.currentForeground = pair
        val windowId = syntheticWindowId.next()
        state.currentWindowId = windowId
        val leavingInitiationForNextPayment = prevFg != null && prevFg.first == resolvedPkg &&
            RootActivityPolicy.isPaymentSessionInitiationActivity(prevFg.first, prevFg.second) &&
            (RootActivityPolicy.shouldAutoProbe(resolvedPkg, event.activity) ||
                RootActivityPolicy.isPostCashierResultActivity(resolvedPkg, event.activity))
        if (leavingInitiationForNextPayment) probeRunner?.cancelActiveProbeImmediately() else probeRunner?.stopGracefully()

        if (PaymentVisits.isNavigation(resolvedPkg, event.activity)) {
            runCatching { visits.detect(PaymentPage(resolvedPkg, windowId, event.activity, emptyList())) }
            if (autoAllowed(resolvedPkg)) recordResumed(resolvedPkg, event.activity, "navigation")
            return
        }
        if (initialSeed || !isAwakeAndUnlocked() || !autoEnabled) return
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
        if (!bounce && RootActivityPolicy.isPaymentSessionInitiationActivity(resolvedPkg, event.activity)) visits.beginVisit(resolvedPkg)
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
        recordResumed(resolvedPkg, event.activity, "probe_scheduled")
        probeRunner?.schedule(resolvedPkg, event.activity, windowId)
    }

    private fun recordResumed(pkg: String, activity: String, outcome: String, reason: String = "") {
        state.recordTrace("resumed", pkg, activity, outcome, detectReason = reason)
        host?.manualDebugRecorder?.record("resumed", pkg, activity, outcome, reason = reason)
    }

    private fun startGuardForeground() {
        val notification = cachedGuardNotification
            ?: RootCaptureState.buildGuardNotification(this, host).also { cachedGuardNotification = it }
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(GUARD_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(GUARD_NOTIFICATION_ID, notification)
            }
        }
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

        fun isStreamConnected(): Boolean = current?.eventStream?.streamConnected == true
        fun sensorStatus(): String = current?.shakeController?.currentSensorState() ?: "disconnected"
        internal fun isSensorRegistered(): Boolean = current?.shakeController?.sensorRegistered == true

        fun triggerOneTapCapture() {
            current?.shakeController?.triggerManualCapture(originPrefix = "qs_tile")
        }

        fun sync(context: Context): Boolean {
            val appContext = context.applicationContext ?: return false
            val runtimeHost = CaptureRuntimeHost.from(appContext) ?: return false
            val shouldRun = runtimeHost.settingsSnapshot().anyCaptureEnabled &&
                RootPrivilegeManager.isRootEverAuthorized(appContext)
            if (!shouldRun) {
                stop(appContext)
                return false
            }
            current?.let { active ->
                active.mainHandler.post { active.refreshRuntime() }
                return true
            }
            return runCatching {
                appContext.startForegroundService(Intent(appContext, RootCaptureService::class.java).setAction(ACTION_SYNC))
                true
            }.getOrElse { error ->
                runCatching {
                    runtimeHost.rootHealthWatchdog.recordServiceFailure(error.javaClass.simpleName)
                    runtimeHost.diagnostics.recordEvent(
                        "system", "root_capture_service", "start_failed",
                        JSONObject().put("errorType", error.javaClass.simpleName).toString(),
                    )
                }
                false
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext ?: return
            current?.let { active ->
                active.stoppingIntentionally.set(true)
                active.probeRunner?.cancelAll()
                active.eventStream?.stop()
                active.shakeController?.stopSensor()
                active.shakeController?.cancelShakeJob()
                active.state.clearSessionMaps()
                active.claims.reset()
            }
            val stopIntent = Intent(appContext, RootCaptureService::class.java)
            runCatching { appContext.stopService(stopIntent) }
        }

        fun diagnostics(): JSONObject = current?.diagnosticsSnapshot() ?: RootCaptureState.emptyDiagnostics()
    }
}

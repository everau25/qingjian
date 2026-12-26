/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.app.KeyguardManager
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import org.json.JSONObject
import java.util.UUID

/**
 * Isolated lifecycle & foreground-sync guards extracted from [RootCaptureService] so the
 * service stays below the 500 LOC ceiling and every guard is directly verifiable on JVM.
 */
internal object RootCaptureServiceGuards {
    /**
     * Promotes the guard service to foreground; on any failure (e.g. Android 14–16
     * `ForegroundServiceStartNotAllowedException`), records diagnostics and calls [stopSelf]
     * immediately so the process never crashes 5s later with
     * `ForegroundServiceDidNotStartInTimeException`.
     */
    fun startGuardForegroundOrStop(
        host: CaptureRuntimeHost?,
        markStoppingIntentionally: () -> Unit,
        stopSelf: () -> Unit,
        startForegroundAction: () -> Unit,
    ): Boolean = try {
        startForegroundAction()
        true
    } catch (error: Throwable) {
        markStoppingIntentionally()
        runCatching {
            host?.rootHealthWatchdog?.recordServiceFailure("foreground_${error.javaClass.simpleName}")
            host?.diagnostics?.recordEvent(
                category = "system",
                stage = "root_capture_service",
                outcome = "foreground_start_failed",
                detailJson = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
            )
        }
        runCatching { stopSelf() }
        false
    }

    /** Records a non-foreground startup initialization failure in `onCreate()` without throwing. */
    fun recordStartupInitFailure(host: CaptureRuntimeHost?, error: Throwable) {
        runCatching {
            host?.rootHealthWatchdog?.recordServiceFailure("init_${error.javaClass.simpleName}")
            host?.diagnostics?.recordEvent(
                category = "system",
                stage = "root_capture_service",
                outcome = "init_failed",
                detailJson = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
            )
        }
    }

    fun recordSyncStartFailure(host: CaptureRuntimeHost, recordFailure: Boolean, error: Throwable) {
        runCatching {
            if (recordFailure) host.rootHealthWatchdog.recordServiceFailure(error.javaClass.simpleName)
            host.diagnostics.recordEvent(
                category = "system",
                stage = "root_capture_service",
                outcome = "start_failed",
                detailJson = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
            )
        }
    }

    fun recordServiceDestroyed(host: CaptureRuntimeHost?, unexpected: Boolean) {
        val runtimeHost = host ?: return
        if (unexpected) {
            runCatching { runtimeHost.rootHealthWatchdog.recordProcessKill("service_destroyed") }
        }
        runCatching { runtimeHost.diagnostics.recordEvent("system", "root_capture_service", "destroyed", "{}") }
        runCatching { runtimeHost.onCaptureStateChanged() }
    }

    fun resolvePaymentBootId(contentResolver: ContentResolver): String =
        runCatching {
            Settings.Global.getString(contentResolver, Settings.Global.BOOT_COUNT)
                ?.toLongOrNull()?.takeIf { it >= 0L }?.toString()
        }.getOrNull() ?: UUID.randomUUID().toString()

    fun isAwakeAndUnlocked(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }

    fun startForegroundCompat(service: Service, notificationId: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            service.startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            service.startForeground(notificationId, notification)
        }
    }

    /** Registers the non-exported screen-state receiver for [RootCaptureService]. */
    fun registerScreenReceiver(context: Context, receiver: BroadcastReceiver) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    /**
     * Coordinates `RootCaptureService.sync()` so stale non-operational service instances are
     * cleared instead of reused, inactive/revoked states stop cleanly, and start failures are
     * reported without swallowing exceptions.
     */
    fun syncService(
        shouldRun: Boolean,
        hasOperationalActive: Boolean,
        hasStaleActive: Boolean,
        stopService: () -> Unit,
        refreshActive: () -> Unit,
        clearStaleActive: () -> Unit,
        startForegroundService: () -> Unit,
        recordStartFailure: (Throwable) -> Unit,
    ): SyncDispatchOutcome {
        if (!shouldRun) {
            stopService()
            return SyncDispatchOutcome.STOPPED_INACTIVE
        }
        if (hasOperationalActive) {
            refreshActive()
            return SyncDispatchOutcome.REFRESHED_ACTIVE
        }
        if (hasStaleActive) {
            clearStaleActive()
        }
        return try {
            startForegroundService()
            SyncDispatchOutcome.STARTED_FOREGROUND
        } catch (error: Throwable) {
            recordStartFailure(error)
            SyncDispatchOutcome.START_FAILED
        }
    }
}

internal enum class SyncDispatchOutcome {
    STOPPED_INACTIVE,
    REFRESHED_ACTIVE,
    STARTED_FOREGROUND,
    START_FAILED,
}

internal enum class ServiceLifecycleState {
    NEW,
    READY,
    STOPPING_INTENTIONALLY,
    FAILED_STOPPING,
    DESTROYED,
}

internal enum class StartCommandDecision {
    /** Rejected because `onCreate()` never completed or startup already failed on this instance. */
    REJECTED_FAILED,
    /** Stopped because `ACTION_STOP` or `!shouldStayActive()` after preferences are loaded. */
    STOP_INTENTIONAL,
    /** Stopped because `startGuardForeground()` failed or `host == null` in `onStartCommand()`. */
    STOP_FAILED,
    /** Cold-start wait while DataStore preferences finish loading. */
    WAIT_FOR_PREFS,
    /** Fast UID-0 `ROOT_WAKE` path; ensure stream is running. */
    WAKE_STREAM,
    /** Full active sync; refresh runtime, resume capture queue, and notify host. */
    RUN_ACTIVE,
}

/**
 * Per-instance lifecycle & re-entry guard for [RootCaptureService] (`REG-15`).
 *
 * - Latches [ServiceLifecycleState.FAILED_STOPPING] as an absorbing pre-destroy state whenever
 *   `onCreate()` or `onStartCommand()` fails foreground promotion or startup initialization so
 *   queued/repeated `onStartCommand()` calls on that same instance cannot re-invoke
 *   `startForeground()`, double-count failures, clear `stoppingIntentionally`, or resurrect a
 *   half-initialized zombie service.
 * - Keeps [ServiceLifecycleState.STOPPING_INTENTIONALLY] recoverable ONLY on an already-initialized
 *   instance so a legitimate fast OFF->ON restart before `onDestroy()` still succeeds, while a
 *   fresh service instance created after `onDestroy()` always starts cleanly in `NEW`.
 */
internal class RootCaptureServiceLifecycleGuard {
    private val lock = Any()
    @Volatile var state: ServiceLifecycleState = ServiceLifecycleState.NEW
        private set

    fun isOperational(): Boolean = state == ServiceLifecycleState.READY

    fun canEnterStartCommand(): Boolean = synchronized(lock) {
        state == ServiceLifecycleState.READY || state == ServiceLifecycleState.STOPPING_INTENTIONALLY
    }

    fun markReady(): Boolean = synchronized(lock) {
        when (state) {
            ServiceLifecycleState.NEW,
            ServiceLifecycleState.READY,
            ServiceLifecycleState.STOPPING_INTENTIONALLY,
            -> {
                state = ServiceLifecycleState.READY
                true
            }
            ServiceLifecycleState.FAILED_STOPPING,
            ServiceLifecycleState.DESTROYED,
            -> false
        }
    }

    fun markStoppingIntentionally(): Boolean = synchronized(lock) {
        when (state) {
            ServiceLifecycleState.READY,
            ServiceLifecycleState.STOPPING_INTENTIONALLY,
            -> {
                state = ServiceLifecycleState.STOPPING_INTENTIONALLY
                true
            }
            ServiceLifecycleState.NEW,
            ServiceLifecycleState.FAILED_STOPPING,
            ServiceLifecycleState.DESTROYED,
            -> false
        }
    }

    fun markFailedStopping() = synchronized(lock) {
        if (state != ServiceLifecycleState.DESTROYED) {
            state = ServiceLifecycleState.FAILED_STOPPING
        }
    }

    fun markDestroyedAndCheckUnexpected(
        stoppingIntentionally: Boolean,
        shouldStayActive: Boolean,
    ): Boolean = synchronized(lock) {
        val wasReady = state == ServiceLifecycleState.READY
        state = ServiceLifecycleState.DESTROYED
        wasReady && !stoppingIntentionally && shouldStayActive
    }

    fun runOnCreate(
        startForeground: () -> Boolean,
        hasHost: () -> Boolean,
        initializeRuntime: () -> Unit,
        onStartupFailed: (Throwable?) -> Unit,
    ): Boolean {
        if (!startForeground()) {
            markFailedStopping()
            onStartupFailed(null)
            return false
        }
        if (!hasHost()) {
            markFailedStopping()
            onStartupFailed(null)
            return false
        }
        return try {
            initializeRuntime()
            markReady()
        } catch (error: Throwable) {
            markFailedStopping()
            onStartupFailed(error)
            false
        }
    }

    fun evaluateStartCommand(
        action: String?,
        stopAction: String,
        wakeAction: String,
        hasHost: Boolean,
        preferencesLoaded: Boolean,
        shouldStayActive: Boolean,
        startForeground: () -> Boolean,
        onDeactivateAndStop: (failed: Boolean) -> Unit,
    ): StartCommandDecision {
        if (!canEnterStartCommand()) {
            onDeactivateAndStop(true)
            return StartCommandDecision.REJECTED_FAILED
        }
        if (!startForeground()) {
            markFailedStopping()
            onDeactivateAndStop(true)
            return StartCommandDecision.STOP_FAILED
        }
        if (!hasHost) {
            markFailedStopping()
            onDeactivateAndStop(true)
            return StartCommandDecision.STOP_FAILED
        }
        if (action == stopAction) {
            markStoppingIntentionally()
            onDeactivateAndStop(false)
            return StartCommandDecision.STOP_INTENTIONAL
        }
        if (!preferencesLoaded && !shouldStayActive) {
            markReady()
            return StartCommandDecision.WAIT_FOR_PREFS
        }
        if (!shouldStayActive) {
            markStoppingIntentionally()
            onDeactivateAndStop(false)
            return StartCommandDecision.STOP_INTENTIONAL
        }
        markReady()
        return if (action == wakeAction) {
            StartCommandDecision.WAKE_STREAM
        } else {
            StartCommandDecision.RUN_ACTIVE
        }
    }
}

/**
 * Coordinates foreground Activity updates between real-time `logcat` events and asynchronous
 * `dumpsys activity activities` queries using a monotonic sequence counter + query-start
 * timestamp so a slow `dumpsys` response can never overwrite a newer payment Activity.
 */
internal class ForegroundSyncGuard(
    private val state: RootCaptureState,
) {
    private val lock = Any()

    fun snapshotQueryToken(nowElapsedMs: Long): Pair<Long, Long> = synchronized(lock) {
        state.foregroundSeq.get() to nowElapsedMs
    }

    fun onActivityResumed(
        pair: Pair<String, String>,
        nowElapsedMs: Long,
        nextWindowId: () -> Int,
    ): Int = synchronized(lock) {
        state.foregroundSeq.incrementAndGet()
        state.lastResumedPair = pair
        state.lastResumedAtElapsedMs = nowElapsedMs
        state.currentForeground = pair
        val windowId = nextWindowId()
        state.currentWindowId = windowId
        windowId
    }

    fun applyDumpsysIfFresh(
        querySeq: Long,
        queryStartedAtElapsedMs: Long,
        top: Pair<String, String>,
        nextWindowId: () -> Int,
    ): Boolean = synchronized(lock) {
        if (state.foregroundSeq.get() != querySeq) return false
        if (state.lastResumedAtElapsedMs > queryStartedAtElapsedMs) return false
        if (state.currentForeground == top) return false
        state.foregroundSeq.incrementAndGet()
        state.currentForeground = top
        state.lastResumedPair = top
        state.lastResumedAtElapsedMs = queryStartedAtElapsedMs
        state.currentWindowId = nextWindowId()
        true
    }
}

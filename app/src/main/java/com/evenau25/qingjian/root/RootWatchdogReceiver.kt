/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.root

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.evenau25.qingjian.alarm.AlarmServiceHost
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Outcome of a bounded piggyback watchdog liveness check. */
internal data class WatchdogCheckOutcome(
    val shouldRun: Boolean,
    val alive: Boolean,
    val streamConnected: Boolean,
    val revived: Boolean,
    val usedRootFallback: Boolean,
    val timedOut: Boolean,
)

/**
 * Strictly non-waking (`AlarmManager.ELAPSED_REALTIME`) piggyback liveness check.
 *
 * - Never breaks Deep Doze: executes only when the OS is already awake.
 * - Zero `su` overhead when healthy: returns immediately when `RootCaptureService` is alive.
 * - Bounded by `8_500L` ms `withTimeoutOrNull` inside `goAsync()` to avoid BroadcastReceiver ANR.
 * - When ColorOS killed the service while auto-capture is enabled, records the unexpected kill
 *   exactly once (without double-counting `recordServiceFailure`) and falls back to UID-0
 *   `am start-foreground-service` if background FGS launch is blocked.
 */
class RootWatchdogReceiver internal constructor(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeoutMs: Long = WATCHDOG_TIMEOUT_MS,
    private val shell: ShellRunner = SuShellRunner,
) : BroadcastReceiver() {
    constructor() : this(Dispatchers.IO, WATCHDOG_TIMEOUT_MS, SuShellRunner)

    override fun onReceive(context: Context, intent: Intent?) {
        val appContext = context.applicationContext ?: return
        val captureHost = CaptureRuntimeHost.from(appContext) ?: return
        val alarmHost = AlarmServiceHost.from(appContext)
        val pending = goAsync() ?: return
        captureHost.applicationScope.launch(dispatcher) {
            try {
                val outcome = executeCheck(
                    timeoutMs = timeoutMs,
                    awaitPreferences = {
                        if (captureHost.awaitDatabaseReady()) {
                            captureHost.awaitPreferencesLoaded()
                        }
                    },
                    shouldRunProvider = {
                        captureHost.isDatabaseAvailable &&
                            captureHost.settingsSnapshot().anyCaptureEnabled &&
                            RootPrivilegeManager.isRootEverAuthorized(appContext)
                    },
                    onSchedulePiggyback = { alarmHost?.alarmScheduler?.scheduleRootGuardPiggybackCheck() },
                    onCancelPiggyback = { alarmHost?.alarmScheduler?.cancelRootGuardPiggybackCheck() },
                    isServiceAlive = { RootCaptureService.running && RootCaptureService.current != null },
                    isStreamConnected = { RootCaptureService.isStreamConnected() },
                    onRecordProcessKill = { reason -> captureHost.rootHealthWatchdog.recordProcessKill(reason) },
                    onCheckStaleness = { captureHost.rootHealthWatchdog.checkStaleness() },
                    syncServiceWithoutFailureCount = { RootCaptureService.sync(appContext, recordFailure = false) },
                    fallbackStartViaRoot = {
                        shell.run(
                            RootPrivilegeCommands.buildSyncServiceCommand(appContext.packageName),
                            timeoutMs = minOf(FALLBACK_COMMAND_TIMEOUT_MS, timeoutMs),
                        )
                    },
                )
                if (outcome.timedOut || (outcome.shouldRun && !outcome.alive)) {
                    val outcomeLabel = when {
                        outcome.timedOut -> "timeout"
                        outcome.revived && outcome.usedRootFallback -> "revived_root_fallback"
                        outcome.revived -> "revived"
                        else -> "revive_failed"
                    }
                    runCatching {
                        captureHost.diagnostics.recordEvent(
                            category = "system",
                            stage = "root_piggyback_check",
                            outcome = outcomeLabel,
                            detailJson = JSONObject()
                                .put("revived", outcome.revived)
                                .put("usedRootFallback", outcome.usedRootFallback)
                                .put("timedOut", outcome.timedOut)
                                .toString(),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                runCatching {
                    captureHost.diagnostics.recordEvent(
                        category = "system",
                        stage = "root_piggyback_check",
                        outcome = "error",
                        detailJson = JSONObject().put("errorType", error.javaClass.simpleName).toString(),
                    )
                }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {
        const val WATCHDOG_TIMEOUT_MS = 8_500L
        private const val FALLBACK_COMMAND_TIMEOUT_MS = 4_500L

        /** Pure suspend seam for deterministic unit/PBT verification of timeout, fallback, and single-count invariants. */
        internal suspend fun executeCheck(
            timeoutMs: Long = WATCHDOG_TIMEOUT_MS,
            awaitPreferences: suspend () -> Unit,
            shouldRunProvider: () -> Boolean,
            onSchedulePiggyback: () -> Unit,
            onCancelPiggyback: () -> Unit,
            isServiceAlive: () -> Boolean,
            isStreamConnected: () -> Boolean,
            onRecordProcessKill: (String) -> Unit,
            onCheckStaleness: () -> Unit,
            syncServiceWithoutFailureCount: () -> Boolean,
            fallbackStartViaRoot: suspend () -> RootCommandResult,
        ): WatchdogCheckOutcome {
            var shouldRun = true
            var alive = false
            var connected = false
            var revived = false
            var usedFallback = false
            val completed = withTimeoutOrNull(timeoutMs) {
                try {
                    awaitPreferences()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    Unit
                }
                shouldRun = shouldRunProvider()
                if (!shouldRun) {
                    onCancelPiggyback()
                    return@withTimeoutOrNull true
                }
                onSchedulePiggyback()
                alive = isServiceAlive()
                if (!alive) {
                    onRecordProcessKill("piggyback_detected_dead")
                    revived = syncServiceWithoutFailureCount()
                    if (!revived) {
                        val fallback = fallbackStartViaRoot()
                        if (fallback.ok) {
                            revived = true
                            usedFallback = true
                        }
                    }
                } else {
                    connected = isStreamConnected()
                    if (!connected) {
                        onCheckStaleness()
                        revived = syncServiceWithoutFailureCount()
                        if (!revived) {
                            val fallback = fallbackStartViaRoot()
                            if (fallback.ok) {
                                revived = true
                                usedFallback = true
                            }
                        }
                    }
                }
                true
            }
            return WatchdogCheckOutcome(
                shouldRun = shouldRun,
                alive = alive,
                streamConnected = connected,
                revived = revived,
                usedRootFallback = usedFallback,
                timedOut = completed != true,
            )
        }
    }
}

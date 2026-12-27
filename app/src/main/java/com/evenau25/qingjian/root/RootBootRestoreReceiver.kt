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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.evenau25.qingjian.alarm.AlarmServiceHost
import com.evenau25.qingjian.capture.CaptureRuntimeHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Outcome of bounded DB-open wait at boot / package-replace. */
internal enum class BootDbWaitState {
    READY,
    TIMED_OUT_OPENING,
    FAILED_OR_BLOCKED,
}

/** Outcome of a bounded boot / package-replace restoration pass. */
internal data class BootRestoreOutcome(
    val alarmsRescheduled: Boolean,
    val rootAttempted: Boolean,
    val rootOk: Boolean,
    val timedOut: Boolean,
    val summary: String,
    val dbTimedOutOpening: Boolean = false,
)

/**
 * Restores offline `AlarmManager` schedules and (when enabled) the Pure-Root guard after
 * `BOOT_COMPLETED` or `MY_PACKAGE_REPLACED`.
 * Strictly bounded by `8_500L` ms `withTimeoutOrNull` inside `goAsync()` to stay safely below
 * Android's 10-second BroadcastReceiver ANR window.
 */
class RootBootRestoreReceiver internal constructor(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeoutMs: Long = BOOT_RESTORE_TIMEOUT_MS,
) : BroadcastReceiver() {
    constructor() : this(Dispatchers.IO, BOOT_RESTORE_TIMEOUT_MS)

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val appContext = context.applicationContext ?: return
        val host = CaptureRuntimeHost.from(appContext) ?: return
        val manager = RootPrivilegeManager(appContext)
        val pendingResult = goAsync() ?: return
        host.applicationScope.launch(dispatcher) {
            try {
                val rootAuthorized = RootPrivilegeManager.isRootEverAuthorized(appContext)
                val outcome = executeBootPass(
                    timeoutMs = timeoutMs,
                    nowElapsedMs = SystemClock::elapsedRealtime,
                    awaitDatabaseReady = { host.awaitDatabaseReady() },
                    isDatabaseStartupBlocked = { host.isDatabaseStartupBlocked },
                    awaitPreferencesLoaded = { host.awaitPreferencesLoaded() },
                    shouldRestoreRootProvider = {
                        val settings = host.bootPreferencesSnapshot()
                        settings.bootAutoRestoreEnabled && settings.anyCaptureEnabled
                    },
                    rootEverAuthorized = rootAuthorized,
                    rescheduleAlarms = {
                        host.alarmRescheduler.rescheduleAll()
                        if (!rootAuthorized) {
                            AlarmServiceHost.from(appContext)?.alarmScheduler?.cancelRootGuardPiggybackCheck()
                        }
                    },
                    restoreRoot = { manager.applyPureRootSetup(stage = "root_boot_restore") },
                ) ?: return@launch
                val label = when {
                    outcome.timedOut -> "timeout"
                    !outcome.rootAttempted -> "alarms_only"
                    outcome.rootOk -> "restored"
                    else -> "failed"
                }
                runCatching {
                    host.diagnostics.recordEvent(
                        category = "system",
                        stage = "root_boot_restore",
                        outcome = label,
                        detailJson = JSONObject()
                            .put("action", action)
                            .put("alarmsRescheduled", outcome.alarmsRescheduled)
                            .put("dbTimedOutOpening", outcome.dbTimedOutOpening)
                            .put("rootAuthorized", rootAuthorized)
                            .put("rootAttempted", outcome.rootAttempted)
                            .put("ok", outcome.rootOk)
                            .put("timedOut", outcome.timedOut)
                            .put("summary", outcome.summary.take(200))
                            .toString(),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                runCatching {
                    host.diagnostics.recordEvent(
                        category = "system",
                        stage = "root_boot_restore",
                        outcome = "error",
                        detailJson = JSONObject()
                            .put("action", action)
                            .put("errorType", error.javaClass.simpleName)
                            .toString(),
                    )
                }
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    companion object {
        const val BOOT_RESTORE_TIMEOUT_MS = 8_500L
        internal const val DB_OPEN_BUDGET_MS = 4_000L
        internal const val PREFS_LOAD_BUDGET_MS = 2_000L
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )

        /**
         * Full bounded boot-restore seam distinguishing DB open timeout (`TIMED_OUT_OPENING`, still
         * restores Root guard using loaded preferences) from permanent DB block/failure
         * (`FAILED_OR_BLOCKED`, aborts cleanly to protect `PreUpgradeDbGuard`).
         */
        internal suspend fun executeBootPass(
            timeoutMs: Long = BOOT_RESTORE_TIMEOUT_MS,
            dbOpenBudgetMs: Long = DB_OPEN_BUDGET_MS,
            prefsLoadBudgetMs: Long = PREFS_LOAD_BUDGET_MS,
            nowElapsedMs: () -> Long,
            awaitDatabaseReady: suspend () -> Boolean,
            isDatabaseStartupBlocked: () -> Boolean,
            awaitPreferencesLoaded: suspend () -> Unit,
            shouldRestoreRootProvider: () -> Boolean,
            rootEverAuthorized: Boolean,
            rescheduleAlarms: suspend () -> Unit,
            restoreRoot: suspend () -> RootActionReport,
        ): BootRestoreOutcome? {
            val startedAt = nowElapsedMs()
            val dbWaitResult: Boolean? = withTimeoutOrNull(minOf(dbOpenBudgetMs, timeoutMs)) {
                try {
                    awaitDatabaseReady()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
            }
            val dbState = when {
                isDatabaseStartupBlocked() -> BootDbWaitState.FAILED_OR_BLOCKED
                dbWaitResult == true -> BootDbWaitState.READY
                dbWaitResult == false -> BootDbWaitState.FAILED_OR_BLOCKED
                else -> BootDbWaitState.TIMED_OUT_OPENING
            }
            if (dbState == BootDbWaitState.FAILED_OR_BLOCKED) return null

            val prefsBudget = minOf(
                prefsLoadBudgetMs,
                (timeoutMs - (nowElapsedMs() - startedAt)).coerceAtLeast(100L),
            )
            withTimeoutOrNull(prefsBudget) {
                try {
                    awaitPreferencesLoaded()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    Unit
                }
            }
            if (isDatabaseStartupBlocked()) return null
            val shouldRestoreNow = shouldRestoreRootProvider()
            val remainingMs = (timeoutMs - (nowElapsedMs() - startedAt)).coerceAtLeast(100L)
            return executeRestore(
                timeoutMs = remainingMs,
                shouldRestoreRoot = shouldRestoreNow,
                rootEverAuthorized = rootEverAuthorized,
                dbReady = dbState == BootDbWaitState.READY,
                rescheduleAlarms = rescheduleAlarms,
                restoreRoot = restoreRoot,
            )
        }

        /** Pure suspend seam for deterministic PBT verification of the 8.5s ANR bound and Root gating. */
        internal suspend fun executeRestore(
            timeoutMs: Long = BOOT_RESTORE_TIMEOUT_MS,
            shouldRestoreRoot: Boolean,
            rootEverAuthorized: Boolean = true,
            dbReady: Boolean = true,
            rescheduleAlarms: suspend () -> Unit,
            restoreRoot: suspend () -> RootActionReport,
        ): BootRestoreOutcome {
            val attemptRoot = shouldRestoreRoot && rootEverAuthorized
            var alarmsOk = false
            var report: RootActionReport? = null
            val finished = withTimeoutOrNull(timeoutMs) {
                if (dbReady) {
                    alarmsOk = try {
                        rescheduleAlarms()
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        false
                    }
                }
                if (attemptRoot) {
                    report = restoreRoot()
                }
                true
            }
            val timedOut = finished != true
            val summary = when {
                timedOut -> "开机自恢复超时"
                !shouldRestoreRoot -> "已重排本地闹钟（未开启开机自恢复）"
                !rootEverAuthorized -> "已重排本地闹钟（未曾授权 Root，已跳过 su）"
                report != null -> report.summary
                else -> "开机自恢复完成"
            }
            return BootRestoreOutcome(
                alarmsRescheduled = alarmsOk,
                rootAttempted = attemptRoot,
                rootOk = report?.ok == true,
                timedOut = timedOut,
                summary = summary,
                dbTimedOutOpening = !dbReady,
            )
        }
    }
}
